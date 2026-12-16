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
    // A rating of this or more counts fully as quality
    private const val TOP_IMDB = 9.0
    const val DEFAULT_LIMIT = 20

    // How much a title counts towards the taste
    private const val SEEN_WEIGHT = 1.0
    private const val WATCHING_WEIGHT = 0.5
    // Titles of the other kind (series when suggesting movies) count this much
    private const val OTHER_TYPE_FACTOR = 0.35
    // A title watched this long ago counts half
    private const val HALF_LIFE_MS = 180L * 24 * 60 * 60 * 1000

    // Parts of the score
    private const val GENRE_SHARE = 0.5
    private const val COUNTRY_SHARE = 0.15
    private const val QUALITY_SHARE = 0.35
    // Titles that came out on top of a ranked list (awards, ratings, popularity) get this extra
    private const val VETTED_BONUS = 0.08
    // Each title already picked with the same main genre takes this off, so the row isn't all one genre
    private const val SAME_GENRE_PENALTY = 0.06

    data class Taste(
        // Genre name -> share of the taste (they add up to 1)
        val genres: Map<String, Double>,
        val countries: Map<String, Double>,
        // A genre's id on the site, by name (to read the site's lists for that genre)
        val genreIds: Map<String, Int>,
        // The titles the taste was read from, to say why a title is suggested
        val sources: List<Pair<Movie, Double>>
    ) {
        val isEmpty get() = genres.isEmpty()

        /** The site genre ids the user likes most, the most liked first. */
        fun topGenreIds(count: Int): List<Int> =
            genres.entries.sortedByDescending { it.value }.mapNotNull { genreIds[it.key] }.filter { it > 0 }.take(count)
    }

    data class Recommendation(val movie: Movie, val score: Double, val because: String?)

    /** The user's taste for titles of [type] ("movie" or "series"), from the watch history. */
    fun taste(history: List<WatchHistoryItem>, type: String, now: Long): Taste {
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
                sources += Movie(
                    id = item.id, type = item.type, title = item.title, description = "", year = item.year,
                    imdb = item.imdb, rating = item.rating, duration = null, image = item.image, cover = item.cover,
                    genres = item.genres, sources = emptyList(), country = item.country
                ) to weight
            }
        }
        return Taste(normalized(genres), normalized(countries), genreIds, sources)
    }

    /**
     * The best [limit] of [candidates] for [taste]: rated at least [MIN_IMDB], sharing a genre the
     * user likes, and not in [watchedIds] (the ids of the same kind in the watch history). [vettedIds] are titles a ranked list put on
     * top; they get a little extra.
     */
    fun recommend(
        candidates: List<Movie>,
        taste: Taste,
        watchedIds: Set<Int>,
        vettedIds: Set<Int> = emptySet(),
        limit: Int = DEFAULT_LIMIT
    ): List<Recommendation> {
        if (taste.isEmpty) return emptyList()
        val pool = candidates
            .distinctBy { it.id }
            .filter { it.imdb >= MIN_IMDB && it.imdb <= 10.0 }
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
        val maxGenre = genreScores.values.maxOrNull()?.takeIf { it > 0 } ?: 1.0
        val maxCountry = countryScores.values.maxOrNull()?.takeIf { it > 0 } ?: 1.0

        val base = pool.associate { movie ->
            val quality = ((movie.imdb - MIN_IMDB) / (TOP_IMDB - MIN_IMDB)).coerceIn(0.0, 1.0)
            val score = GENRE_SHARE * (genreScores[movie.id] ?: 0.0) / maxGenre +
                COUNTRY_SHARE * (countryScores[movie.id] ?: 0.0) / maxCountry +
                QUALITY_SHARE * quality +
                (if (movie.id in vettedIds) VETTED_BONUS else 0.0)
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

    private fun mainGenre(movie: Movie, taste: Taste): String =
        movie.genres.map { key(it) }.maxByOrNull { taste.genres[it] ?: 0.0 } ?: ""

    private fun key(genre: Genre) = genre.title.trim()

    private fun normalized(weights: Map<String, Double>): Map<String, Double> {
        val total = weights.values.sum()
        return if (total <= 0.0) emptyMap() else weights.mapValues { it.value / total }
    }
}
