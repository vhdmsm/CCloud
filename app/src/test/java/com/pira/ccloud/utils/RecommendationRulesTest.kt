package com.pira.ccloud.utils

import com.pira.ccloud.data.model.Country
import com.pira.ccloud.data.model.FavoriteItem
import com.pira.ccloud.data.model.Genre
import com.pira.ccloud.data.model.Movie
import com.pira.ccloud.data.model.WatchHistoryItem
import com.pira.ccloud.data.model.WatchStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecommendationRulesTest {
    private val drama = Genre(1, "Drama")
    private val crime = Genre(2, "Crime")
    private val comedy = Genre(3, "Comedy")
    private val horror = Genre(4, "Horror")
    private val scifi = Genre(5, "Sci-Fi")
    private val usa = Country(1, "USA", "")
    private val korea = Country(2, "Korea", "")
    private val now = 1_000_000_000_000L

    private fun seen(id: Int, vararg genres: Genre, type: String = "movie", status: WatchStatus = WatchStatus.SEEN, country: Country = usa) =
        WatchHistoryItem(
            item = FavoriteItem(
                id = id, type = type, title = "Seen $id", description = "", year = 2020, imdb = 8.0, rating = 0.0,
                duration = null, image = "", cover = "", genres = genres.toList(), country = listOf(country)
            ),
            status = status,
            updatedAt = now
        )

    private fun movie(id: Int, imdb: Double, vararg genres: Genre, country: Country = usa) = Movie(
        id = id, type = "movie", title = "Movie $id", description = "", year = 2015, imdb = imdb, rating = 0.0,
        duration = null, image = "", cover = "", genres = genres.toList(), sources = emptyList(), country = listOf(country)
    )

    @Test
    fun noHistoryMeansNoSuggestions() {
        val taste = RecommendationRules.taste(emptyList(), "movie", now)
        assertTrue(taste.isEmpty)
        assertTrue(RecommendationRules.recommend(listOf(movie(1, 9.0, drama)), taste, emptySet()).isEmpty())
    }

    @Test
    fun suggestsStrongTitlesOfLikedGenresThatWereNotWatched() {
        val history = listOf(seen(10, crime, drama), seen(11, crime), seen(12, drama))
        val taste = RecommendationRules.taste(history, "movie", now)
        val picks = RecommendationRules.recommend(
            listOf(
                movie(1, 8.8, crime, drama),
                movie(2, 9.2, comedy), // no liked genre
                movie(3, 6.5, crime), // too weak
                movie(10, 9.5, crime), // already seen
                movie(4, 7.6, drama)
            ),
            taste,
            watchedIds = setOf(10, 11, 12)
        ).map { it.movie.id }
        assertEquals(listOf(1, 4), picks)
    }

    @Test
    fun likedGenresBeatAHigherRatingInAnotherGenre() {
        val history = listOf(seen(10, horror), seen(11, horror), seen(12, drama))
        val taste = RecommendationRules.taste(history, "movie", now)
        val picks = RecommendationRules.recommend(
            listOf(movie(1, 8.4, drama), movie(2, 7.8, horror)),
            taste,
            emptySet()
        ).map { it.movie.id }
        assertEquals(listOf(2, 1), picks)
    }

    @Test
    fun seriesTasteCountsLessForMovies() {
        val history = listOf(seen(10, scifi, type = "series"), seen(11, comedy))
        val taste = RecommendationRules.taste(history, "movie", now)
        assertTrue(taste.genres.getValue("Comedy") > taste.genres.getValue("Sci-Fi"))
        // Only titles of the same kind explain a suggestion
        val pick = RecommendationRules.recommend(listOf(movie(1, 8.0, comedy)), taste, emptySet()).single()
        assertEquals("Seen 11", pick.because)
    }

    @Test
    fun recentHistoryCountsMore() {
        val year = 365L * 24 * 60 * 60 * 1000
        val history = listOf(seen(10, comedy).copy(updatedAt = now - 2 * year), seen(11, horror))
        val taste = RecommendationRules.taste(history, "movie", now)
        assertTrue(taste.genres.getValue("Horror") > taste.genres.getValue("Comedy"))
    }

    @Test
    fun theRowMixesGenres() {
        val history = listOf(seen(10, crime), seen(11, crime), seen(12, scifi))
        val taste = RecommendationRules.taste(history, "movie", now)
        val crimes = (1..6).map { movie(it, 8.0, crime) }
        val picks = RecommendationRules.recommend(crimes + movie(50, 8.0, scifi), taste, emptySet(), limit = 4)
            .map { it.movie.id }
        assertTrue(50 in picks)
    }

    @Test
    fun theUsersCountriesCount() {
        val history = listOf(seen(10, drama, country = korea), seen(11, drama, country = korea))
        val taste = RecommendationRules.taste(history, "movie", now)
        val picks = RecommendationRules.recommend(
            listOf(movie(1, 8.0, drama, country = usa), movie(2, 8.0, drama, country = korea)),
            taste,
            emptySet()
        ).map { it.movie.id }
        assertEquals(listOf(2, 1), picks)
    }

    @Test
    fun favouriteGenreIdsComeMostLikedFirst() {
        val history = listOf(seen(10, crime), seen(11, crime, drama))
        val taste = RecommendationRules.taste(history, "movie", now)
        assertEquals(listOf(2, 1), taste.topGenreIds(3))
        assertFalse(taste.isEmpty)
    }

    private fun disliked(id: Int, vararg genres: Genre, country: Country = usa, type: String = "movie") =
        DislikedTitle(id, type, "Disliked $id", genres.toList(), listOf(country), now)

    @Test
    fun dislikedGenresAreSuggestedLess() {
        val history = listOf(seen(10, drama, horror), seen(11, drama, horror))
        val candidates = listOf(movie(1, 8.0, horror), movie(2, 8.0, drama))
        val before = RecommendationRules.recommend(candidates, RecommendationRules.taste(history, "movie", now), emptySet())
        val dislikes = (20..22).map { disliked(it, horror) }
        val taste = RecommendationRules.taste(history, "movie", now, dislikes)
        val after = RecommendationRules.recommend(candidates, taste, emptySet())
        assertEquals(2, after.first().movie.id)
        assertTrue(after.single { it.movie.id == 1 }.score < before.single { it.movie.id == 1 }.score)
    }

    @Test
    fun oneDislikeCountsLessThanSeveral() {
        val history = listOf(seen(10, drama), seen(11, horror))
        val one = RecommendationRules.taste(history, "movie", now, listOf(disliked(20, horror)))
        val three = RecommendationRules.taste(history, "movie", now, (20..22).map { disliked(it, horror) })
        assertTrue(one.avoidStrength < three.avoidStrength)
        assertEquals(1.0, three.avoidStrength, 1e-9)
    }

    @Test
    fun dislikedCountriesAreSuggestedLess() {
        val history = listOf(seen(10, drama, country = usa), seen(11, drama, country = korea))
        val taste = RecommendationRules.taste(history, "movie", now, (20..22).map { disliked(it, comedy, country = korea) })
        val picks = RecommendationRules.recommend(
            listOf(movie(1, 8.0, drama, country = korea), movie(2, 8.0, drama, country = usa)),
            taste,
            emptySet()
        ).map { it.movie.id }
        assertEquals(listOf(2, 1), picks)
    }

    @Test
    fun newerTitlesComeFirst() {
        val history = listOf(seen(10, drama))
        val taste = RecommendationRules.taste(history, "movie", now)
        val picks = RecommendationRules.recommend(
            listOf(movie(1, 8.5, drama).copy(year = 1995), movie(2, 8.2, drama).copy(year = 2024)),
            taste,
            emptySet(),
            currentYear = 2026
        ).map { it.movie.id }
        assertEquals(listOf(2, 1), picks)
    }

    @Test
    fun recencyHalvesEverySixYears() {
        assertEquals(1.0, RecommendationRules.recency(2026, 2026), 1e-9)
        assertEquals(0.5, RecommendationRules.recency(2020, 2026), 1e-9)
        assertEquals(0.0, RecommendationRules.recency(0, 2026), 1e-9)
    }

    @Test
    fun theGivenQualityBeatsTheImdbRating() {
        // The Best Overall quality (popularity, actors, awards...) decides, not the IMDb score alone
        val taste = RecommendationRules.taste(listOf(seen(10, drama)), "movie", now)
        val picks = RecommendationRules.recommend(
            listOf(movie(1, 8.8, drama), movie(2, 7.4, drama)),
            taste,
            emptySet(),
            quality = mapOf(1 to 0.2, 2 to 0.8)
        ).map { it.movie.id }
        assertEquals(listOf(2, 1), picks)
    }

    @Test
    fun actorsAndDirectorsTheUserWatchedCount() {
        val history = listOf(seen(10, drama), seen(11, drama))
        val taste = RecommendationRules.taste(
            history, "movie", now,
            people = mapOf(10 to listOf("Denis Villeneuve" to 1.5), 11 to listOf("Rebecca Ferguson" to 1.0))
        )
        assertTrue(taste.people.getValue("denis villeneuve") > taste.people.getValue("rebecca ferguson"))
        val picks = RecommendationRules.recommend(
            listOf(movie(1, 8.0, drama), movie(2, 8.0, drama)),
            taste,
            emptySet(),
            people = mapOf(2 to listOf("Denis Villeneuve", "Someone Else"))
        ).map { it.movie.id }
        assertEquals(listOf(2, 1), picks)
    }

    @Test
    fun tasteFitRaisesLikedGenresAndLowersDislikedOnes() {
        val noTaste = RecommendationRules.taste(emptyList(), "movie", now)
        assertEquals(0.0, RecommendationRules.tasteFit(movie(1, 8.0, crime), noTaste), 1e-9)

        val history = listOf(seen(10, crime), seen(11, crime, drama), seen(12, crime))
        val disliked = listOf(disliked(20, horror), disliked(21, horror), disliked(22, horror))
        val taste = RecommendationRules.taste(history, "movie", now, disliked)
        val liked = RecommendationRules.tasteFit(movie(1, 8.0, crime), taste)
        val neutral = RecommendationRules.tasteFit(movie(2, 8.0, scifi, country = korea), taste)
        val avoided = RecommendationRules.tasteFit(movie(3, 8.0, horror, country = korea), taste)
        assertTrue(liked > 0.5)
        assertEquals(0.0, neutral, 1e-9)
        assertTrue(avoided < -0.5)
        assertTrue(liked <= 1.0 && avoided >= -1.0)
    }

    @Test
    fun theTrustedCurrentRatingMustReachTheMinimum() {
        // The Bus: the site stored a high score, the trusted current rating is weak
        val taste = RecommendationRules.taste(listOf(seen(10, drama)), "movie", now)
        val picks = RecommendationRules.recommend(
            listOf(movie(1, 7.6, drama), movie(2, 7.4, drama)),
            taste,
            emptySet(),
            ratings = mapOf(1 to 6.3, 2 to 7.2)
        ).map { it.movie.id }
        assertEquals(listOf(2), picks)
    }

    @Test
    fun newnessHelpsOnlyGoodTitles() {
        val taste = RecommendationRules.taste(listOf(seen(10, drama)), "movie", now)
        // A weak new title loses to a strong older one
        val picks = RecommendationRules.recommend(
            listOf(movie(1, 7.2, drama).copy(year = 2026), movie(2, 8.0, drama).copy(year = 2018)),
            taste,
            emptySet(),
            quality = mapOf(1 to 0.15, 2 to 0.6),
            currentYear = 2026
        ).map { it.movie.id }
        assertEquals(listOf(2, 1), picks)
    }
}
