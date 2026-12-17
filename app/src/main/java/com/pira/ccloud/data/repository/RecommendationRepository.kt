package com.pira.ccloud.data.repository

import com.pira.ccloud.data.model.Movie
import com.pira.ccloud.data.model.WatchHistoryItem
import com.pira.ccloud.utils.DislikedTitle
import com.pira.ccloud.utils.RecommendationRules
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * The "Recommended for you" row of the movies or the series: the site's best rated and newest
 * titles (all genres and the user's favourite genres), plus the titles the ranked lists put on
 * top, picked for the user's taste by [RecommendationRules].
 *
 * [fetchPage] reads a page of the site's list sorted by IMDb score for a genre (0 = all);
 * [fetchNewest] a page of its newest-first list (the one the ranked sorts keep on the device);
 * [savedLists] gives the ranked lists kept on the device; [isWanted] leaves out titles the list
 * hides (Indian titles, the site's own posts...). [quality] gives a title's Best Overall quality
 * (null: Best Overall leaves it out), from the data kept on the device when [cachedOnly] (else it
 * may request it), with its lead actors and directors; [mayFetch] says whether one more title may
 * get new data now. The actors and directors of the watched titles are part of the taste.
 */
class RecommendationRepository(
    private val type: String,
    private val fetchPage: suspend (page: Int, genreId: Int) -> List<Movie>,
    private val fetchNewest: suspend (page: Int, genreId: Int) -> List<Movie>,
    private val savedLists: suspend () -> List<Movie>,
    private val isWanted: (Movie) -> Boolean,
    private val quality: suspend (movie: Movie, cachedOnly: Boolean) -> Quality? = { _, _ -> Quality(0.0, hasData = false) },
    private val mayFetch: () -> Boolean = { false }
) {
    /**
     * A title's quality (0..1); [hasData] is false when it's only estimated from the site's score.
     * [people]: its lead actors and directors, each with how much it counts in the taste.
     */
    data class Quality(
        val value: Double,
        val hasData: Boolean,
        val people: List<Pair<String, Double>> = emptyList(),
        // The current IMDb rating pulled towards average by how few voted (null: unknown)
        val trustedRating: Double? = null
    ) {
        companion object {
            // A director says more about a title than one of its lead actors
            private const val ACTOR_WEIGHT = 1.0
            private const val DIRECTOR_WEIGHT = 1.5
            private const val LEAD_ACTORS = 3


            /**
             * The quality of a title from its Best Overall data, scored by [score] (a title without
             * any data is scored like Best Overall does: its site score isn't trusted, so it scores
             * low). Null when Best Overall leaves it out.
             */
            // IMDb votes at which the current rating counts half and the 6.0 average the other half,
            // for the suggestions' minimum (lighter than Top Rated's, so good new titles pass)
            private const val VOTES_PRIOR = 2000.0

            /**
             * The current IMDb rating (OMDb's, else the site's) pulled towards 6.0 by how few voted:
             * 8.0 from 2,000 votes is 7.0, 9.3 from 120 votes about 6.2. Without votes, by how well
             * known Watchmode says it is; null when nothing tells.
             */
            fun trustedRating(facts: RankedMovieRepository.MovieFacts): Double? {
                // A series IMDb has no rating for yet isn't trusted at all
                if (facts.unrated) return -1.0
                val votes = facts.rating?.votes ?: 0
                val confidence = if (votes > 0) votes / (votes + VOTES_PRIOR) else facts.info?.ratingConfidence ?: return null
                return MovieRanking.weightedRating(facts.imdb, confidence)
            }

            // Below these, a title's popularity / reach / votes don't count as real data
            private const val MIN_SIGNAL = 0.05
            private const val MIN_VOTES = 5000

            /**
             * Whether more than the IMDb score is known: some popularity, reach or famous actors
             * (Watchmode), awards, or enough IMDb votes. A title known only by a high score from few
             * voters (e.g. a 9.3 nobody watches) has none.
             */
            fun hasRealData(facts: RankedMovieRepository.MovieFacts): Boolean {
                val info = facts.info
                if (info != null && (info.popularity >= MIN_SIGNAL || info.reach >= MIN_SIGNAL || (info.castPopularity ?: 0.0) >= MIN_SIGNAL)) return true
                if ((facts.rating?.votes ?: 0) >= MIN_VOTES) return true
                val awards = facts.awards
                return awards != null && (awards.wins > 0 || awards.nominations > 0)
            }

            fun of(facts: RankedMovieRepository.MovieFacts?, score: (RankedMovieRepository.MovieFacts) -> Double): Quality? {
                facts ?: return null
                if (!hasRealData(facts)) {
                    return Quality(score(facts).coerceIn(0.0, 1.0), hasData = false)
                }
                val people = facts.info?.actors.orEmpty().take(LEAD_ACTORS).map { it.name to ACTOR_WEIGHT } +
                    facts.directors.map { it to DIRECTOR_WEIGHT }
                return Quality(score(facts).coerceIn(0.0, 1.0), hasData = true, people = people, trustedRating = trustedRating(facts))
            }
        }
    }

    companion object {
        // Pages of the best rated list read for all genres and for each favourite genre
        private const val PAGES_ALL = 3
        private const val PAGES_PER_GENRE = 2
        private const val FAVOURITE_GENRES = 4
        // Pages of the newest-first list read for all genres and for each favourite genre
        private const val NEWEST_PAGES_ALL = 6
        private const val NEWEST_PAGES_PER_GENRE = 2
        // The titles read are kept this long (the history is read again every time)
        private const val POOL_MAX_AGE_MS = 6L * 60 * 60 * 1000
        // The best suggestions without data get it (when allowed), this many at most each time
        private const val MAX_FETCHES = 30
        private const val PARALLEL_FETCHES = 4
        // Watched titles whose actors and directors are read, the most recent first; at most this
        // many get new data each time
        private const val HISTORY_PEOPLE = 60
        private const val HISTORY_FETCHES = 10
    }

    data class Result(val items: List<RecommendationRules.Recommendation>, val topGenres: List<String>)

    private var pool: List<Movie> = emptyList()
    private var vettedIds: Set<Int> = emptySet()
    private var poolGenres: Set<Int> = emptySet()
    private var poolReadAt = 0L
    // Each title's quality; titles Best Overall leaves out are dropped from the pool
    private val qualities = HashMap<Int, Quality>()
    // Actors and directors of watched titles, by id (empty: none known)
    private val historyPeople = HashMap<Int, List<Pair<String, Double>>>()
    // Watched titles new data was already asked for (not asked again while the app runs)
    private val historyAsked = HashSet<Int>()

    suspend fun recommend(
        history: List<WatchHistoryItem>,
        disliked: List<DislikedTitle> = emptyList(),
        now: Long = System.currentTimeMillis()
    ): Result {
        if (RecommendationRules.taste(history, type, now, disliked).isEmpty) return Result(emptyList(), emptyList())
        val taste = RecommendationRules.taste(history, type, now, disliked, peopleOf(history))
        val genreIds = taste.topGenreIds(FAVOURITE_GENRES)
        // Read again when old, or when the favourite genres changed
        if (pool.isEmpty() || now - poolReadAt > POOL_MAX_AGE_MS || !poolGenres.containsAll(genreIds)) {
            readPool(genreIds)
            poolReadAt = now
        }
        // Titles watched or marked "Not for me" aren't suggested
        val watchedIds = history.filter { it.item.type == type }.map { it.item.id }.toSet() +
            disliked.filter { it.type == type }.map { it.id }
        val first = rank(taste, watchedIds)
        // The best ones still judged by the site's score alone get their data, and all is ranked again
        val missing = first.map { it.movie }.filter { qualities[it.id]?.hasData == false }.take(MAX_FETCHES)
        if (missing.isNotEmpty()) fetchQualities(missing)
        // Only titles with real data (popularity, actors, votes...) are suggested: a high site
        // score alone isn't enough. Without any data at all (no keys, no shared data) the site's
        // scores are all there is.
        val anyData = qualities.values.any { it.hasData }
        val noData = if (anyData) qualities.filterValues { !it.hasData }.keys else emptySet()
        val items = rank(taste, watchedIds + noData)
        return Result(items, RecommendationRules.topGenreNames(taste, 3))
    }

    private fun rank(taste: RecommendationRules.Taste, watchedIds: Set<Int>) = RecommendationRules.recommend(
        pool, taste, watchedIds, vettedIds,
        quality = qualities.mapValues { it.value.value },
        people = qualities.mapValues { (_, q) -> q.people.map { it.first } },
        ratings = qualities.mapNotNull { (id, q) -> q.trustedRating?.let { id to it } }.toMap()
    )

    // The actors and directors of the watched titles of this kind: from the data kept on the
    // device, else (a few each time, when allowed) requested
    private suspend fun peopleOf(history: List<WatchHistoryItem>): Map<Int, List<Pair<String, Double>>> {
        val watched = history.filter { it.item.type == type }.sortedByDescending { it.updatedAt }.take(HISTORY_PEOPLE)
        var fetches = 0
        for (entry in watched) {
            val id = entry.item.id
            if (historyPeople[id]?.isNotEmpty() == true) continue
            val movie = entry.item.toMovie()
            val known = try {
                withContext(Dispatchers.IO) { quality(movie, true) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            var people = known?.takeIf { it.hasData }?.people.orEmpty()
            if (people.isEmpty() && known?.hasData != true && id !in historyAsked && fetches < HISTORY_FETCHES && mayFetch()) {
                fetches++
                historyAsked += id
                people = try {
                    quality(movie, false)?.people.orEmpty()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    emptyList()
                }
            }
            historyPeople[id] = people
        }
        return historyPeople
    }

    private fun com.pira.ccloud.data.model.FavoriteItem.toMovie() = Movie(
        id = id, type = type, title = title, description = description, year = year, imdb = imdb,
        rating = rating, duration = duration, image = image, cover = cover, genres = genres,
        sources = emptyList(), country = country
    )

    // True when any title got data
    private suspend fun fetchQualities(movies: List<Movie>): Boolean = coroutineScope {
        val permits = Semaphore(PARALLEL_FETCHES)
        val results = movies.map { movie ->
            async {
                permits.withPermit {
                    // Each title asks (a build without keys, or out of today's allowance, gets none)
                    if (!mayFetch()) return@withPermit null
                    try {
                        movie to quality(movie, false)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        null
                    }
                }
            }
        }.awaitAll().filterNotNull()
        var changed = false
        for ((movie, result) in results) {
            if (result == null) {
                // Best Overall leaves it out (e.g. Indian, or rated too low now)
                pool = pool.filterNot { it.id == movie.id }
                qualities.remove(movie.id)
                changed = true
            } else if (result.hasData) {
                qualities[movie.id] = result
                changed = true
            }
        }
        changed
    }

    private suspend fun readPool(genreIds: List<Int>) = coroutineScope {
        val bestRated = (0 until PAGES_ALL).map { 0 to it } +
            genreIds.flatMap { genre -> (0 until PAGES_PER_GENRE).map { genre to it } }
        val newest = (0 until NEWEST_PAGES_ALL).map { 0 to it } +
            genreIds.flatMap { genre -> (0 until NEWEST_PAGES_PER_GENRE).map { genre to it } }
        val pages = bestRated.map { Triple(false, it.first, it.second) } + newest.map { Triple(true, it.first, it.second) }
        val read = pages.map { (isNewest, genre, page) ->
            async {
                try {
                    if (isNewest) fetchNewest(page, genre) else fetchPage(page, genre)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // A page that fails leaves fewer titles to pick from
                    emptyList()
                }
            }
        }.awaitAll().flatten()
        val saved = try {
            savedLists()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }
        val wanted = (saved + read).filter { isWanted(it) }.distinctBy { it.id }
        // Quality from the data kept on the device (no requests)
        val known = HashMap<Int, Quality>()
        val all = withContext(Dispatchers.IO) { wanted.filter { movie ->
            val q = try {
                quality(movie, true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Quality(0.0, hasData = false)
            }
            if (q != null) known[movie.id] = q
            q != null
        } }
        if (all.isNotEmpty()) {
            qualities.clear()
            qualities.putAll(known)
            pool = all
            vettedIds = saved.map { it.id }.toSet()
            poolGenres = genreIds.toSet()
        }
    }
}
