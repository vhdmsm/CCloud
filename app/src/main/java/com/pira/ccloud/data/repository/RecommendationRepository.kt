package com.pira.ccloud.data.repository

import com.pira.ccloud.data.model.Movie
import com.pira.ccloud.data.model.WatchHistoryItem
import com.pira.ccloud.utils.DislikedTitle
import com.pira.ccloud.utils.RecommendationRules
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * The "Recommended for you" row of the movies or the series: the site's best rated and newest
 * titles (all genres and the user's favourite genres), plus the titles the ranked lists put on
 * top, picked for the user's taste by [RecommendationRules].
 *
 * [fetchPage] reads a page of the site's list sorted by IMDb score for a genre (0 = all);
 * [fetchNewest] a page of its newest-first list (the one the ranked sorts keep on the device);
 * [savedLists] gives the ranked lists kept on the device; [isWanted] leaves out titles the list
 * hides (Indian titles, the site's own posts...).
 */
class RecommendationRepository(
    private val type: String,
    private val fetchPage: suspend (page: Int, genreId: Int) -> List<Movie>,
    private val fetchNewest: suspend (page: Int, genreId: Int) -> List<Movie>,
    private val savedLists: suspend () -> List<Movie>,
    private val isWanted: (Movie) -> Boolean
) {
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
    }

    data class Result(val items: List<RecommendationRules.Recommendation>, val topGenres: List<String>)

    private var pool: List<Movie> = emptyList()
    private var vettedIds: Set<Int> = emptySet()
    private var poolGenres: Set<Int> = emptySet()
    private var poolReadAt = 0L

    suspend fun recommend(
        history: List<WatchHistoryItem>,
        disliked: List<DislikedTitle> = emptyList(),
        now: Long = System.currentTimeMillis()
    ): Result {
        val taste = RecommendationRules.taste(history, type, now, disliked)
        if (taste.isEmpty) return Result(emptyList(), emptyList())
        val genreIds = taste.topGenreIds(FAVOURITE_GENRES)
        // Read again when old, or when the favourite genres changed
        if (pool.isEmpty() || now - poolReadAt > POOL_MAX_AGE_MS || !poolGenres.containsAll(genreIds)) {
            readPool(genreIds)
            poolReadAt = now
        }
        // Titles watched or marked "Not for me" aren't suggested
        val watchedIds = history.filter { it.item.type == type }.map { it.item.id }.toSet() +
            disliked.filter { it.type == type }.map { it.id }
        val items = RecommendationRules.recommend(pool, taste, watchedIds, vettedIds)
        return Result(items, RecommendationRules.topGenreNames(taste, 3))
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
        val all = (saved + read).filter { isWanted(it) }.distinctBy { it.id }
        if (all.isNotEmpty()) {
            pool = all
            vettedIds = saved.map { it.id }.toSet()
            poolGenres = genreIds.toSet()
        }
    }
}
