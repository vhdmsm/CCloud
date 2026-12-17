package com.pira.ccloud.utils

import com.pira.ccloud.data.model.Genre
import com.pira.ccloud.data.model.Movie
import com.pira.ccloud.data.model.WatchHistoryItem
import com.pira.ccloud.data.model.WatchStatus
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Picks strong, well rated titles the user hasn't watched yet, close to their taste. The taste is
 * read from the Seen list (and, less, from what they're watching): the genres and countries of
 * those titles, the newest counting the most. Kept apart from storage and the network so it can
 * be tested.
 */
object RecommendationRules {
    // Only titles rated at least this on IMDb are suggested ("must watch")
    const val MIN_IMDB = 7.0
    // Without a quality given, the IMDb rating is the quality: this or more counts fully
    private const val TOP_IMDB = 9.0
    const val DEFAULT_LIMIT = 20

    // How much a title counts towards the taste
    private const val SEEN_WEIGHT = 1.0
    private const val WATCHING_WEIGHT = 0.5
    // Titles of the other kind (series when suggesting movies) count this much
    private const val OTHER_TYPE_FACTOR = 0.35
    // A title watched this long ago counts half
    private const val HALF_LIFE_MS = 180L * 24 * 60 * 60 * 1000

    // Parts of the score. The quality is the Best Overall score when given (rating, popularity,
    // actors, awards), compared with the best of the titles looked at
    private const val GENRE_SHARE = 0.30
    private const val COUNTRY_SHARE = 0.08
    // Lead actors and directors of the titles the user watched
    private const val PEOPLE_SHARE = 0.12
    private const val QUALITY_SHARE = 0.28
    // A Best Overall score of this counts as full quality (the very best titles reach about it)
    private const val QUALITY_FULL = 0.7
    // Newer titles first: this year's score fully, one RECENCY_HALF_LIFE_YEARS old half
    private const val RECENCY_SHARE = 0.22
    private const val RECENCY_HALF_LIFE_YEARS = 6.0
    // Titles that came out on top of a ranked list (awards, ratings, popularity) get this extra
    private const val VETTED_BONUS = 0.08
    // Each title already picked with the same main genre takes this off, so the row isn't all one genre
    private const val SAME_GENRE_PENALTY = 0.06
    // Most taken off for the genres and countries of titles marked "Not for me" (reached at
    // DISLIKES_FOR_FULL_PENALTY of them; fewer take off less)
    private const val DISLIKED_GENRE_SHARE = 0.4
    private const val DISLIKED_COUNTRY_SHARE = 0.15
    private const val DISLIKES_FOR_FULL_PENALTY = 3.0

    data class Taste(
        // Genre name -> share of the taste (they add up to 1)
        val genres: Map<String, Double>,
        val countries: Map<String, Double>,
        // A genre's id on the site, by name (to read the site's lists for that genre)
        val genreIds: Map<String, Int>,
        // The titles the taste was read from, to say why a title is suggested
        val sources: List<Pair<Movie, Double>>,
        // Genres and countries of the titles marked "Not for me" (they add up to 1 each)
        val avoidGenres: Map<String, Double> = emptyMap(),
        val avoidCountries: Map<String, Double> = emptyMap(),
        // How strongly they count (0 to 1, by how many titles were marked)
        val avoidStrength: Double = 0.0,
        // Actors and directors (lower case) -> share of the taste (they add up to 1)
        val people: Map<String, Double> = emptyMap()
    ) {
        val isEmpty get() = genres.isEmpty()

        /** The site genre ids the user likes most, the most liked first. */
        fun topGenreIds(count: Int): List<Int> =
            genres.entries.sortedByDescending { it.value }.mapNotNull { genreIds[it.key] }.filter { it > 0 }.take(count)
    }

    data class Recommendation(val movie: Movie, val score: Double, val because: String?)

    /**
     * The user's taste for titles of [type] ("movie" or "series"), from the watch history, and
     * what they don't like from the titles they marked "Not for me" ([disliked]). [people] gives
     * the actors and directors of history titles by id, each with how much it counts (a director
     * more than an actor).
     */
    fun taste(
        history: List<WatchHistoryItem>,
        type: String,
        now: Long,
        disliked: List<DislikedTitle> = emptyList(),
        people: Map<Int, List<Pair<String, Double>>> = emptyMap()
    ): Taste {
        val liked = HashMap<String, Double>()
        val genres = HashMap<String, Double>()
        val countries = HashMap<String, Double>()
        val genreIds = HashMap<String, Int>()
        val sources = ArrayList<Pair<Movie, Double>>()
        for (entry in history) {
            val item = entry.item
            var weight = if (entry.status == WatchStatus.SEEN) SEEN_WEIGHT else WATCHING_WEIGHT
            if (item.type != type) weight *= OTHER_TYPE_FACTOR
            val age = (now - entry.updatedAt).coerceAtLeast(0L)
            weight *= 0.5.pow(age.toDouble() / HALF_LIFE_MS)
            val itemGenres = item.genres.map { key(it) }.filter { it.isNotEmpty() }.distinct()
            if (itemGenres.isNotEmpty()) {
                // A title with many genres says less about each one
                val perGenre = weight / sqrt(itemGenres.size.toDouble())
                itemGenres.forEach { genres[it] = (genres[it] ?: 0.0) + perGenre }
                item.genres.forEach { genre -> if (key(genre).isNotEmpty()) genreIds.putIfAbsent(key(genre), genre.id) }
            }
            val itemCountries = item.country.map { it.title.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()
            if (itemCountries.isNotEmpty()) {
                val perCountry = weight / itemCountries.size
                itemCountries.forEach { countries[it] = (countries[it] ?: 0.0) + perCountry }
            }
            if (item.type == type) {
                people[item.id]?.forEach { (name, role) ->
                    val key = name.trim().lowercase()
                    if (key.isNotEmpty()) liked[key] = (liked[key] ?: 0.0) + weight * role
                }
                sources += Movie(
                    id = item.id, type = item.type, title = item.title, description = "", year = item.year,
                    imdb = item.imdb, rating = item.rating, duration = null, image = item.image, cover = item.cover,
                    genres = item.genres, sources = emptyList(), country = item.country
                ) to weight
            }
        }
        val avoidGenres = HashMap<String, Double>()
        val avoidCountries = HashMap<String, Double>()
        var dislikes = 0.0
        for (title in disliked) {
            val weight = if (title.type == type) 1.0 else OTHER_TYPE_FACTOR
            dislikes += weight
            val titleGenres = title.genres.map { key(it) }.filter { it.isNotEmpty() }.distinct()
            titleGenres.forEach { avoidGenres[it] = (avoidGenres[it] ?: 0.0) + weight / sqrt(titleGenres.size.toDouble()) }
            val titleCountries = title.country.map { it.title.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()
            titleCountries.forEach { avoidCountries[it] = (avoidCountries[it] ?: 0.0) + weight / titleCountries.size }
        }
        return Taste(
            normalized(genres), normalized(countries), genreIds, sources,
            normalized(avoidGenres), normalized(avoidCountries),
            (dislikes / DISLIKES_FOR_FULL_PENALTY).coerceAtMost(1.0),
            normalized(liked)
        )
    }

    /**
     * The best [limit] of [candidates] for [taste]: rated at least [MIN_IMDB], sharing a genre the
     * user likes, and not in [watchedIds] (the ids of the same kind in the watch history). [vettedIds] are titles a ranked list put on
     * top; they get a little extra. Titles from near [currentYear] score more. [quality] is each
     * title's quality (0..1, e.g. its Best Overall score); a title without one is judged by its
     * IMDb rating. [people] gives each title's actors and directors. [ratings] is each title's
     * trusted current IMDb rating (pulled towards average when few people voted); when given, it
     * must reach [MIN_IMDB] instead of the site's stored score.
     */
    fun recommend(
        candidates: List<Movie>,
        taste: Taste,
        watchedIds: Set<Int>,
        vettedIds: Set<Int> = emptySet(),
        limit: Int = DEFAULT_LIMIT,
        quality: Map<Int, Double> = emptyMap(),
        people: Map<Int, List<String>> = emptyMap(),
        ratings: Map<Int, Double> = emptyMap(),
        currentYear: Int = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)
    ): List<Recommendation> {
        if (taste.isEmpty) return emptyList()
        val pool = candidates
            .distinctBy { it.id }
            // The trusted current rating when known (popularity or newness can't make up for it)
            .filter { (ratings[it.id] ?: it.imdb) in MIN_IMDB..10.0 }
            .filter { it.id !in watchedIds }
            .filter { movie -> movie.genres.any { (taste.genres[key(it)] ?: 0.0) > 0.0 } }
        if (pool.isEmpty()) return emptyList()

        // Genres most titles have (e.g. drama) say less about the taste than rarer ones
        val counts = HashMap<String, Int>()
        pool.forEach { movie -> movie.genres.map { key(it) }.distinct().forEach { counts[it] = (counts[it] ?: 0) + 1 } }
        val rarity = counts.mapValues { (_, count) -> ln(1.0 + pool.size.toDouble() / count) }

        val genreScores = pool.associate { movie ->
            val keys = movie.genres.map { key(it) }.distinct()
            val sum = keys.sumOf { (taste.genres[it] ?: 0.0) * (rarity[it] ?: 0.0) }
            movie.id to sum / sqrt(max(keys.size, 1).toDouble())
        }
        val countryScores = pool.associate { movie ->
            movie.id to movie.country.map { it.title.trim().lowercase() }.distinct().sumOf { taste.countries[it] ?: 0.0 }
        }
        // Actors and directors the user watched before
        val peopleScores = pool.associate { movie ->
            movie.id to people[movie.id].orEmpty().map { it.trim().lowercase() }.distinct().sumOf { taste.people[it] ?: 0.0 }
        }
        val maxPeople = peopleScores.values.maxOrNull()?.takeIf { it > 0 } ?: 1.0
        val maxGenre = genreScores.values.maxOrNull()?.takeIf { it > 0 } ?: 1.0
        val maxCountry = countryScores.values.maxOrNull()?.takeIf { it > 0 } ?: 1.0
        // Like the titles marked "Not for me": the more alike, the lower
        val avoidGenreScores = pool.associate { movie ->
            val keys = movie.genres.map { key(it) }.distinct()
            movie.id to keys.sumOf { taste.avoidGenres[it] ?: 0.0 } / sqrt(max(keys.size, 1).toDouble())
        }
        val avoidCountryScores = pool.associate { movie ->
            movie.id to movie.country.map { it.title.trim().lowercase() }.distinct().sumOf { taste.avoidCountries[it] ?: 0.0 }
        }
        val maxAvoidGenre = avoidGenreScores.values.maxOrNull()?.takeIf { it > 0 } ?: 1.0
        val maxAvoidCountry = avoidCountryScores.values.maxOrNull()?.takeIf { it > 0 } ?: 1.0

        val qualities = pool.associate { movie ->
            movie.id to (quality[movie.id] ?: ((movie.imdb - MIN_IMDB) / (TOP_IMDB - MIN_IMDB)).coerceIn(0.0, 1.0))
        }

        val base = pool.associate { movie ->
            // A given quality (Best Overall) counts fully from QUALITY_FULL up; it isn't compared
            // with the pool's best, so a weak pool doesn't make a weak title look strong
            val given = movie.id in quality
            val q = qualities[movie.id] ?: 0.0
            val quality = if (given) (q / QUALITY_FULL).coerceIn(0.0, 1.0) else q
            val score = GENRE_SHARE * (genreScores[movie.id] ?: 0.0) / maxGenre +
                COUNTRY_SHARE * (countryScores[movie.id] ?: 0.0) / maxCountry +
                PEOPLE_SHARE * (peopleScores[movie.id] ?: 0.0) / maxPeople +
                QUALITY_SHARE * quality +
                // Newness helps good titles: a weak new title gains little from it
                RECENCY_SHARE * recency(movie.year, currentYear) * quality +
                (if (movie.id in vettedIds) VETTED_BONUS else 0.0) -
                taste.avoidStrength * (
                    DISLIKED_GENRE_SHARE * (avoidGenreScores[movie.id] ?: 0.0) / maxAvoidGenre +
                        DISLIKED_COUNTRY_SHARE * (avoidCountryScores[movie.id] ?: 0.0) / maxAvoidCountry
                    )
            movie.id to score
        }

        // Best first, a little lower for each title already picked with the same main genre
        val picked = ArrayList<Recommendation>()
        val perGenre = HashMap<String, Int>()
        val left = pool.toMutableList()
        while (picked.size < limit && left.isNotEmpty()) {
            val best = left.maxByOrNull { (base[it.id] ?: 0.0) - SAME_GENRE_PENALTY * (perGenre[mainGenre(it, taste)] ?: 0) } ?: break
            left.remove(best)
            val main = mainGenre(best, taste)
            val score = (base[best.id] ?: 0.0) - SAME_GENRE_PENALTY * (perGenre[main] ?: 0)
            perGenre[main] = (perGenre[main] ?: 0) + 1
            picked += Recommendation(best, score, because(best, taste))
        }
        return picked
    }

    /** The genres the user likes most, as named on the site. */
    fun topGenreNames(taste: Taste, count: Int): List<String> =
        taste.genres.entries.sortedByDescending { it.value }.take(count).map { it.key }

    // The watched title most like [movie] (most liked genres in common, then the most weight)
    private fun because(movie: Movie, taste: Taste): String? {
        val keys = movie.genres.map { key(it) }.toSet()
        return taste.sources
            .map { (source, weight) ->
                val shared = source.genres.map { key(it) }.distinct().filter { it in keys }
                source to shared.sumOf { taste.genres[it] ?: 0.0 } * weight
            }
            .filter { it.second > 0.0 }
            .maxByOrNull { it.second }
            ?.first?.title
    }

    /** 1 for a title from [currentYear] (or later), half for one [RECENCY_HALF_LIFE_YEARS] older; 0 when unknown. */
    fun recency(year: Int, currentYear: Int): Double {
        if (year <= 0) return 0.0
        val age = (currentYear - year).coerceAtLeast(0)
        return 0.5.pow(age / RECENCY_HALF_LIFE_YEARS)
    }

    // Taste fit (see tasteFit): genres count more than countries
    private const val FIT_GENRE_SHARE = 0.75
    private const val FIT_COUNTRY_SHARE = 0.25

    /**
     * -1..1: how well [movie] fits the user's taste. Up to 1 for the genres and countries they
     * watch most (the top genre counts 1), down to -1 for those of titles marked "Not for me"
     * (at full strength once a few are marked). 0 without any history.
     */
    fun tasteFit(movie: Movie, taste: Taste): Double {
        fun share(values: Map<String, Double>, keys: List<String>): Double {
            val top = values.values.maxOrNull()?.takeIf { it > 0 } ?: return 0.0
            return (keys.sumOf { values[it] ?: 0.0 } / top).coerceIn(0.0, 1.0)
        }
        val genres = movie.genres.map { key(it) }.filter { it.isNotEmpty() }.distinct()
        val countries = movie.country.map { it.title.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()
        val like = FIT_GENRE_SHARE * share(taste.genres, genres) + FIT_COUNTRY_SHARE * share(taste.countries, countries)
        val avoid = taste.avoidStrength *
            (FIT_GENRE_SHARE * share(taste.avoidGenres, genres) + FIT_COUNTRY_SHARE * share(taste.avoidCountries, countries))
        return (like - avoid).coerceIn(-1.0, 1.0)
    }

    private fun mainGenre(movie: Movie, taste: Taste): String =
        movie.genres.map { key(it) }.maxByOrNull { taste.genres[it] ?: 0.0 } ?: ""

    private fun key(genre: Genre) = genre.title.trim()

    private fun normalized(weights: Map<String, Double>): Map<String, Double> {
        val total = weights.values.sum()
        return if (total <= 0.0) emptyMap() else weights.mapValues { it.value / total }
    }
}
