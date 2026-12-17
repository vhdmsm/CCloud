package com.pira.ccloud.data.repository

import com.pira.ccloud.data.model.Country
import com.pira.ccloud.data.model.FavoriteItem
import com.pira.ccloud.data.model.Genre
import com.pira.ccloud.data.model.Movie
import com.pira.ccloud.data.model.WatchHistoryItem
import com.pira.ccloud.data.model.WatchStatus
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecommendationRepositoryTest {
    private val sport = Genre(1, "Sport")
    private val year = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)

    private fun movie(id: Int, imdb: Double) = Movie(
        id = id, type = "series", title = "Title $id", description = "", year = year - 1, imdb = imdb, rating = 0.0,
        duration = null, image = "", cover = "", genres = listOf(sport), sources = emptyList(), country = listOf(Country(1, "UK", ""))
    )

    private fun info(popularity: Double = 0.0, reach: Double = 0.0, cast: Double? = null) = MovieInfo(
        popularity = popularity, reach = reach, ratingConfidence = 0.75, castPopularity = cast,
        releaseDate = "", imdbId = "", originalLanguage = "en"
    )

    @Test
    fun aHighScoreAloneIsNoRealData() {
        // "99": 9.3 on the site, nothing else known
        val ninetyNine = RankedMovieRepository.MovieFacts(movie(1, 9.3), info(), null)
        assertFalse(RecommendationRepository.Quality.hasRealData(ninetyNine))
        assertFalse(RecommendationRepository.Quality.hasRealData(ninetyNine.copy(info = null)))
        assertFalse(RecommendationRepository.Quality.hasRealData(ninetyNine.copy(rating = OmdbClient.Rating(9.3, 120))))
        // Popularity, many votes or awards are
        assertTrue(RecommendationRepository.Quality.hasRealData(ninetyNine.copy(info = info(popularity = 0.4))))
        assertTrue(RecommendationRepository.Quality.hasRealData(ninetyNine.copy(rating = OmdbClient.Rating(8.1, 50_000))))
        assertTrue(RecommendationRepository.Quality.hasRealData(ninetyNine.copy(awards = OmdbClient.parseAwards("3 wins & 5 nominations total"))))
    }

    @Test
    fun titlesWithoutRealDataAreNotSuggested() = runBlocking {
        val ninetyNine = movie(1, 9.3)
        val known = movie(2, 7.8)
        val repository = RecommendationRepository(
            type = "series",
            fetchPage = { page, _ -> if (page == 0) listOf(ninetyNine, known) else emptyList() },
            fetchNewest = { _, _ -> emptyList() },
            savedLists = { emptyList() },
            isWanted = { true },
            quality = { m, _ ->
                if (m.id == 1) RecommendationRepository.Quality(0.1, hasData = false)
                else RecommendationRepository.Quality(0.5, hasData = true)
            }
        )
        val history = listOf(
            WatchHistoryItem(
                FavoriteItem(10, "series", "Seen", "", year, 8.0, 0.0, null, "", "", listOf(sport), emptyList()),
                WatchStatus.SEEN,
                System.currentTimeMillis()
            )
        )
        assertEquals(listOf(2), repository.recommend(history).items.map { it.movie.id })
    }

    @Test
    fun theTrustedRatingNeedsVotes() {
        val facts = RankedMovieRepository.MovieFacts(movie(1, 9.3), info(popularity = 0.6), null)
        // 9.3 from 120 voters is about 6.2; 8.0 from 2,000 is 7.0; 7.5 from 20,000 stays above 7
        assertEquals(6.19, RecommendationRepository.Quality.trustedRating(facts.copy(rating = OmdbClient.Rating(9.3, 120)))!!, 0.01)
        assertEquals(7.0, RecommendationRepository.Quality.trustedRating(facts.copy(rating = OmdbClient.Rating(8.0, 2000)))!!, 1e-9)
        assertTrue(RecommendationRepository.Quality.trustedRating(facts.copy(rating = OmdbClient.Rating(7.5, 20_000)))!! > 7.0)
        // A series IMDb has no rating for yet never passes
        assertTrue(RecommendationRepository.Quality.trustedRating(facts.copy(unrated = true))!! < 0)
    }
}
