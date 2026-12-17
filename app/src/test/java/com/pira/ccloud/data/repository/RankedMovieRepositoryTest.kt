package com.pira.ccloud.data.repository

import com.pira.ccloud.data.model.Country
import com.pira.ccloud.data.model.FilterType
import com.pira.ccloud.data.model.Genre
import com.pira.ccloud.data.model.Movie
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// Newest-first loading with fake server pages; Newest needs no Watchmode or OMDb requests
class RankedMovieRepositoryTest {
    private fun movie(id: Int, year: Int, genre: String = "درام") = Movie(
        id = id, type = "movie", title = "Movie $id", description = "", year = year, imdb = 7.0, rating = 0.0,
        duration = null, image = "", cover = "", genres = listOf(Genre(1, genre)), sources = emptyList(),
        country = listOf(Country(1, "امریکا", ""))
    )

    private fun repository(pages: List<List<Movie>>, mergeRecentYears: Boolean = false) =
        RankedMovieRepository({ page, _, _ -> pages.getOrElse(page) { emptyList() } }, { mergeRecentYears })

    @Test
    fun ranksOneReleaseYearPerLoad() = runBlocking {
        // 2026 runs from page 0 into page 1, where 2025 starts
        val pages = listOf(
            (1..5).map { movie(it, 2026) },
            (6..8).map { movie(it, 2026) } + (9..10).map { movie(it, 2025) },
            (11..15).map { movie(it, 2025) }
        )
        val repo = repository(pages)
        val first = repo.getRankedMovies(0, 0, FilterType.NEWEST, emptySet())
        assertEquals((1..8).toSet(), first.movies.map { it.id }.toSet())
        assertTrue(first.movies.all { it.year == 2026 })
        // Page 1 is read again next time for its 2025 movies
        assertEquals(0, first.lastPage)
        assertTrue(first.hasMore)

        val second = repo.getRankedMovies(first.lastPage + 1, 0, FilterType.NEWEST, first.handledIds)
        assertEquals((9..15).toSet(), second.movies.map { it.id }.toSet())
        assertFalse(second.hasMore)
    }

    @Test
    fun ranksTheTwoNewestYearsTogetherWhileCreditsLast() = runBlocking {
        val pages = listOf(
            (1..3).map { movie(it, 2026) } + (4..5).map { movie(it, 2025) },
            (6..7).map { movie(it, 2025) } + (8..9).map { movie(it, 2024) },
            (10..12).map { movie(it, 2024) }
        )
        val repo = repository(pages, mergeRecentYears = true)
        val first = repo.getRankedMovies(0, 0, FilterType.NEWEST, emptySet())
        assertEquals((1..7).toSet(), first.movies.map { it.id }.toSet())
        // Later loads take one year at a time
        val second = repo.getRankedMovies(first.lastPage + 1, 0, FilterType.NEWEST, first.handledIds)
        assertEquals((8..12).toSet(), second.movies.map { it.id }.toSet())
    }

    @Test
    fun movesOnWhenAYearHasOnlySkippedMovies() = runBlocking {
        val pages = listOf(
            listOf(movie(1, 2026, "هندی"), movie(2, 2026, "هندی")),
            listOf(movie(3, 2025), movie(4, 2025))
        )
        val result = repository(pages).getRankedMovies(0, 0, FilterType.NEWEST, emptySet())
        assertEquals(setOf(3, 4), result.movies.map { it.id }.toSet())
        assertTrue(result.handledIds.containsAll(listOf(1, 2)))
    }

    @Test
    fun leavesOutUnwantedMoviesButStillCountsThemAsHandled() = runBlocking {
        val pages = listOf(listOf(movie(1, 2026), movie(2, 2026, "انیمیشن + انیمه"), movie(3, 2026)))
        val repo = RankedMovieRepository(
            fetchPage = { page, _, _ -> pages.getOrElse(page) { emptyList() } },
            mayMergeRecentYears = { false },
            isWanted = { it.genres.none { genre -> genre.title == "انیمیشن + انیمه" } }
        )
        val result = repo.getRankedMovies(0, 0, FilterType.NEWEST, emptySet())
        assertEquals(setOf(1, 3), result.movies.map { it.id }.toSet())
        // Not taken again by the next load
        assertTrue(2 in result.handledIds)
    }

    @Test
    fun endsTheListAtTheMinimumYear() = runBlocking {
        val pages = listOf(
            (1..3).map { movie(it, 2020) } + (4..5).map { movie(it, 2019) },
            (6..7).map { movie(it, 2018) },
            (8..9).map { movie(it, 2017) }
        )
        val repo = RankedMovieRepository(
            fetchPage = { page, _, _ -> pages.getOrElse(page) { emptyList() } },
            mayMergeRecentYears = { false },
            minYear = { 2019 }
        )
        val first = repo.getRankedMovies(0, 0, FilterType.NEWEST, emptySet())
        assertEquals((1..3).toSet(), first.movies.map { it.id }.toSet())
        assertTrue(first.hasMore)
        val second = repo.getRankedMovies(first.lastPage + 1, 0, FilterType.NEWEST, first.handledIds)
        assertEquals(setOf(4, 5), second.movies.map { it.id }.toSet())
        // 2018 is below the limit: nothing older is read or shown
        val third = repo.getRankedMovies(second.lastPage + 1, 0, FilterType.NEWEST, second.handledIds)
        assertTrue(third.movies.isEmpty())
        assertFalse(third.hasMore)
    }

    @Test
    fun givesTheTestAllowanceToTheBestRatedAndStillShowsTheRest() = runBlocking {
        val pages = listOf(listOf(
            movie(1, 2026).copy(imdb = 8.0), movie(2, 2026).copy(imdb = 7.0),
            movie(3, 2026).copy(imdb = 6.5), movie(4, 2026).copy(imdb = 9.0)
        ))
        val requested = mutableListOf<Int>()
        var allowance = 2
        val repo = RankedMovieRepository(
            fetchPage = { page, _, _ -> pages.getOrElse(page) { emptyList() } },
            mayMergeRecentYears = { false },
            lookUpFacts = { movie, _, cachedOnly ->
                if (!cachedOnly) synchronized(requested) { requested += movie.id }
                RankedMovieRepository.MovieFacts(movie, null, null)
            },
            mayFetchNewData = { allowance-- > 0 }
        )
        val result = repo.getRankedMovies(0, 0, FilterType.MOST_POPULAR, emptySet())
        // Only the two best rated cost requests
        assertEquals(setOf(4, 1), requested.toSet())
        // The others are still listed, with the data already on the device
        assertEquals(setOf(1, 2, 3, 4), result.movies.map { it.id }.toSet())
    }

    @Test
    fun topRatedStartsWithTheBestRatedMoviesOfEveryYear() = runBlocking {
        // Newest first: this year's movies are average; the server's IMDB list has older classics
        val byYear = listOf(
            (1..4).map { movie(it, 2026).copy(imdb = 6.8) },
            (5..6).map { movie(it, 2025).copy(imdb = 6.6) } + listOf(movie(30, 2025).copy(imdb = 8.1))
        )
        val byImdb = listOf(
            listOf(movie(20, 2008).copy(imdb = 9.0), movie(21, 1994).copy(imdb = 8.8), movie(30, 2025).copy(imdb = 8.1)),
            // Below the all-years minimum: left to its own year
            listOf(movie(22, 2015).copy(imdb = 7.2))
        )
        val readImdb = java.util.Collections.synchronizedSet(mutableSetOf<Int>())
        val repo = RankedMovieRepository(
            fetchPage = { page, _, filterType ->
                if (filterType == FilterType.BY_IMDB) {
                    readImdb += page
                    byImdb.getOrElse(page) { emptyList() }
                } else {
                    byYear.getOrElse(page) { emptyList() }
                }
            },
            mayMergeRecentYears = { false },
            lookUpFacts = { movie, _, _ -> RankedMovieRepository.MovieFacts(movie, null, null) }
        )
        val first = repo.getRankedMovies(0, 0, FilterType.TOP_RATED, emptySet())
        val order = first.movies.map { it.id }
        // The classics lead, then this year's
        assertEquals(listOf(20, 21), order.take(2))
        assertEquals(setOf(20, 21, 30, 1, 2, 3, 4), order.toSet())
        assertTrue(readImdb.isNotEmpty())
        // They aren't shown again with their own year, and the IMDB list isn't read again
        readImdb.clear()
        val second = repo.getRankedMovies(first.lastPage + 1, 0, FilterType.TOP_RATED, first.handledIds)
        assertEquals(setOf(5, 6), second.movies.map { it.id }.toSet())
        assertTrue(readImdb.isEmpty())
        // Best Overall keeps to the newest years first: no classics, the IMDB list isn't read
        val bestOverall = repo.getRankedMovies(0, 0, FilterType.BEST_OVERALL, emptySet())
        assertEquals(setOf(1, 2, 3, 4), bestOverall.movies.map { it.id }.toSet())
        assertTrue(readImdb.isEmpty())
        // Other sorts keep to the newest-first list
        val popular = repo.getRankedMovies(0, 0, FilterType.NEWEST, emptySet())
        assertTrue(popular.movies.none { it.id == 20 })
    }

    @Test
    fun ranksSeriesAcrossStartYearsWithTheStartYearWeighedIn() = runBlocking {
        val year = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)
        // Newest first, as the server lists them: weak shows from this year, a strong one from last
        // year further down (like The Pitt), an excellent one from six years ago
        val pages = listOf(
            (1..5).map { movie(it, year).copy(imdb = 6.5) },
            listOf(movie(10, year - 1).copy(imdb = 8.8), movie(11, year - 1).copy(imdb = 7.0)),
            listOf(movie(20, year - 6).copy(imdb = 9.0))
        )
        val data = mapOf(10 to Triple(0.9, 0.9, 0.6), 11 to Triple(0.4, 0.5, null), 20 to Triple(0.9, 0.95, null))
        val repo = RankedMovieRepository(
            fetchPage = { page, _, _ -> pages.getOrElse(page) { emptyList() } },
            mayMergeRecentYears = { false },
            lookUpFacts = { movie, _, _ ->
                val (popularity, confidence, cast) = data[movie.id] ?: Triple(0.3, 0.4, null)
                RankedMovieRepository.MovieFacts(movie, MovieInfo(popularity, 0.5, confidence, cast, "", "tt${movie.id}", "en"), null)
            },
            series = true,
            minYear = { MovieRanking.SERIES_MIN_START_YEAR },
            seriesPopularity = { null }
        )
        val result = repo.getRankedMovies(0, 0, FilterType.BEST_OVERALL, emptySet())
        val order = result.movies.map { it.id }
        // The strong show from last year leads, though this year's come first in the server's list
        assertEquals(10, order.first())
        // The excellent old one still comes before this year's weak ones: newer only wins among similar ones
        assertTrue(order.indexOf(20) < order.indexOf(1))
        assertFalse(result.hasMore)
    }

    @Test
    fun readsTheSeriesListOnlyAsFarAsAShowCouldStillMakeTheBatch() = runBlocking {
        val year = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)
        // 900 top-rated shows from this year, then older ones that can't score as high
        val pages = (0 until 30).map { p -> (0 until 30).map { movie(p * 30 + it + 1, year).copy(imdb = 9.0) } } +
            (30 until 60).map { p -> (0 until 30).map { movie(p * 30 + it + 1, year - 3).copy(imdb = 9.0) } }
        val requested = java.util.Collections.synchronizedSet(mutableSetOf<Int>())
        val repo = RankedMovieRepository(
            fetchPage = { page, _, _ -> requested += page; pages.getOrElse(page) { emptyList() } },
            mayMergeRecentYears = { false },
            lookUpFacts = { movie, _, _ -> RankedMovieRepository.MovieFacts(movie, null, null) },
            series = true,
            minYear = { MovieRanking.SERIES_MIN_START_YEAR },
            seriesPopularity = { null }
        )
        val first = repo.getRankedMovies(0, 0, FilterType.BEST_OVERALL, emptySet())
        assertEquals(300, first.movies.size)
        assertTrue(first.movies.all { it.year == year })
        // One read of 24 pages was enough: no older page was asked for
        assertEquals((0 until 24).toSet(), requested.toSet())
        assertTrue(first.hasMore)
    }

    @Test
    fun popularSeriesGetDataBeforeLittleKnownOnesTheSiteRatesHigher() = runBlocking {
        val year = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)
        // 400 little-known shows from this year with high site scores, then a famous one from
        // three years ago (like Severance) with a lower site score
        val pages = (0 until 14).map { p ->
            (0 until 30).map { p * 30 + it + 1 }.filter { it <= 400 }.map { movie(it, year).copy(imdb = 8.5) }
        } + listOf(listOf(movie(1000, year - 3).copy(title = "Shōgun", imdb = 7.0)))
        val looked = java.util.Collections.synchronizedSet(mutableSetOf<Int>())
        val repo = RankedMovieRepository(
            fetchPage = { page, _, _ -> pages.getOrElse(page) { emptyList() } },
            mayMergeRecentYears = { false },
            lookUpFacts = { movie, _, cachedOnly ->
                if (!cachedOnly) looked += movie.id
                RankedMovieRepository.MovieFacts(movie, null, null)
            },
            series = true,
            minYear = { MovieRanking.SERIES_MIN_START_YEAR },
            seriesPopularity = { SeriesPopularity(listOf("Shogun" to year - 3, "Other" to year)) }
        )
        val first = repo.getRankedMovies(0, 0, FilterType.BEST_OVERALL, emptySet())
        // The famous show makes the first batch and gets its data; without the list it wouldn't
        assertTrue(1000 in first.movies.map { it.id })
        assertTrue(1000 in looked)
    }

    @Test
    fun aSeriesTheSiteListsTwiceIsRankedOnce() = runBlocking {
        val year = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)
        val pages = listOf(listOf(
            movie(1, year).copy(title = "Duet of Shadows"), movie(2, year).copy(title = "Duet of Shadows"),
            // Same name, another year: another series
            movie(3, year - 1).copy(title = "Duet of Shadows")
        ))
        val repo = RankedMovieRepository(
            fetchPage = { page, _, _ -> pages.getOrElse(page) { emptyList() } },
            mayMergeRecentYears = { false },
            lookUpFacts = { movie, _, _ -> RankedMovieRepository.MovieFacts(movie, null, null) },
            series = true,
            minYear = { MovieRanking.SERIES_MIN_START_YEAR },
            seriesPopularity = { null }
        )
        val result = repo.getRankedMovies(0, 0, FilterType.BEST_OVERALL, emptySet())
        assertEquals(setOf(1, 3), result.movies.map { it.id }.toSet())
    }

    @Test
    fun newestKeepsTheServersOrderWithinAYear() = runBlocking {
        // Same year, no dates known: the server's newest-added-first order stays (not the IMDB order)
        val pages = listOf(listOf(movie(1, 2026).copy(imdb = 6.0), movie(2, 2026).copy(imdb = 9.0), movie(3, 2026).copy(imdb = 7.5)))
        val result = repository(pages).getRankedMovies(0, 0, FilterType.NEWEST, emptySet())
        assertEquals(listOf(1, 2, 3), result.movies.map { it.id })
    }

    @Test
    fun showsTheBatchAtOnceAndRanksItAgainAsDataComesIn() = runBlocking {
        // Movie 3 is known (from the cache) to be Indian, so it's skipped without any request
        val pages = listOf(listOf(movie(1, 2026).copy(imdb = 8.0), movie(2, 2026).copy(imdb = 6.0), movie(3, 2026)))
        val popularity = mapOf(1 to 0.2, 2 to 0.9)
        val requested = mutableListOf<Int>()
        val repo = RankedMovieRepository(
            { page, _, _ -> pages.getOrElse(page) { emptyList() } },
            { false },
            { movie, _, cachedOnly ->
                when {
                    movie.id == 3 -> null
                    cachedOnly -> RankedMovieRepository.MovieFacts(movie, null, null)
                    else -> {
                        synchronized(requested) { requested += movie.id }
                        val info = MovieInfo(popularity.getValue(movie.id), 0.5, 0.5, null, "", "tt1", "en")
                        RankedMovieRepository.MovieFacts(movie, info, null)
                    }
                }
            }
        )
        val updates = mutableListOf<RankedMovieRepository.RankedPage>()
        val result = repo.getRankedMovies(0, 0, FilterType.MOST_POPULAR, emptySet()) { updates += it }
        // First shown by IMDB (no data yet), with the progress
        assertEquals(listOf(1, 2), updates.first().movies.map { it.id })
        assertEquals("Getting data for 2026 movies: 1 of 3…", updates.first().progress)
        // Then by popularity once the data is in; the skipped movie is never asked about
        assertEquals(listOf(2, 1), result.movies.map { it.id })
        assertEquals(null, result.progress)
        assertEquals(setOf(1, 2), requested.toSet())
    }

    @Test
    fun ranksThisYearFirstThenAddsLastYearsMoviesAsTheirDataComesIn() = runBlocking {
        val pages = listOf(
            listOf(movie(1, 2026), movie(2, 2026), movie(3, 2025)),
            listOf(movie(4, 2025), movie(5, 2024))
        )
        val popularity = mapOf(1 to 0.3, 2 to 0.6, 3 to 0.9, 4 to 0.1)
        val asked = mutableListOf<Int>()
        val repo = RankedMovieRepository(
            { page, _, _ -> pages.getOrElse(page) { emptyList() } },
            { true },
            { movie, _, cachedOnly ->
                if (cachedOnly) {
                    RankedMovieRepository.MovieFacts(movie, null, null)
                } else {
                    synchronized(asked) { asked += movie.id }
                    RankedMovieRepository.MovieFacts(movie, MovieInfo(popularity.getValue(movie.id), 0.5, 0.5, null, "", "tt1", "en"), null)
                }
            }
        )
        val updates = mutableListOf<RankedMovieRepository.RankedPage>()
        val result = repo.getRankedMovies(0, 0, FilterType.MOST_POPULAR, emptySet()) { updates += it }
        // 2026 is shown (and asked about) before any 2025 movie
        assertEquals(setOf(1, 2), updates.first().movies.map { it.id }.toSet())
        assertEquals(listOf(1, 2), asked.take(2).sorted())
        // While 2025 loads, its movies only show once their data is in
        assertTrue(updates.all { update -> update.movies.map { it.id }.containsAll(listOf(1, 2)) })
        // Then both years ranked together; 2024 waits for the next load
        assertEquals(listOf(3, 2, 1, 4), result.movies.map { it.id })
        assertEquals(0, result.lastPage)
    }

    @Test
    fun aYearLongerThanOneLoadIsFinishedBeforeAnOlderOne() = runBlocking {
        // 2026 runs past the page limit of one load (60 pages); 2025 comes after it
        val pages = (0 until 62).map { listOf(movie(it + 1, 2026)) } + listOf(listOf(movie(100, 2025)))
        val repo = repository(pages, mergeRecentYears = true)
        val first = repo.getRankedMovies(0, 0, FilterType.NEWEST, emptySet())
        // Only 2026, not the next 2026 pages treated as "last year" nor 2025
        assertEquals((1..60).toSet(), first.movies.map { it.id }.toSet())
        val second = repo.getRankedMovies(first.lastPage + 1, 0, FilterType.NEWEST, first.handledIds)
        assertEquals(setOf(61, 62), second.movies.map { it.id }.toSet())
    }

    @Test
    fun aLongThisYearStillLeavesRoomForLastYearInTheFirstLoad() = runBlocking {
        // About 1,000 movies from this year (45 pages), then last year's: both are ranked together
        val pages = (0 until 45).map { listOf(movie(it + 1, 2026)) } +
            listOf(listOf(movie(100, 2025), movie(101, 2025)), listOf(movie(200, 2024)))
        val first = repository(pages, mergeRecentYears = true).getRankedMovies(0, 0, FilterType.NEWEST, emptySet())
        val ids = first.movies.map { it.id }.toSet()
        assertTrue(ids.containsAll((1..45).toList()))
        assertTrue(ids.containsAll(listOf(100, 101)))
        assertFalse(200 in ids)
    }

    @Test
    fun bestOverallLeansALittleTowardsTheUsersTaste() = runBlocking {
        // Movie 2 is a bit weaker but fits the taste; movie 3 is clearly better and doesn't
        val pages = listOf(listOf(movie(1, 2026), movie(2, 2026), movie(3, 2026)))
        val popularity = mapOf(1 to 0.60, 2 to 0.58, 3 to 0.95)
        val repo = RankedMovieRepository(
            fetchPage = { page, _, _ -> pages.getOrElse(page) { emptyList() } },
            mayMergeRecentYears = { false },
            lookUpFacts = { movie, _, _ ->
                RankedMovieRepository.MovieFacts(movie, MovieInfo(popularity.getValue(movie.id), 0.5, 0.9, 0.5, "", "tt${movie.id}", "en"), null)
            },
            tasteFit = { if (it.id == 2) 1.0 else 0.0 }
        )
        assertEquals(listOf(3, 2, 1), repo.getRankedMovies(0, 0, FilterType.BEST_OVERALL, emptySet()).movies.map { it.id })
        // Other sorts don't use the taste
        assertEquals(listOf(3, 1, 2), repo.getRankedMovies(0, 0, FilterType.MOST_POPULAR, emptySet()).movies.map { it.id })
    }
}
