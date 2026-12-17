package com.pira.ccloud.ui.movies

import com.pira.ccloud.utils.tr

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import android.app.Application
import androidx.lifecycle.AndroidViewModel
import com.pira.ccloud.data.model.WatchStatus
import androidx.lifecycle.viewModelScope
import com.pira.ccloud.data.model.FilterType
import com.pira.ccloud.data.model.Genre
import com.pira.ccloud.data.model.Movie
import com.pira.ccloud.data.repository.GenreRepository
import com.pira.ccloud.data.repository.MovieRanking
import com.pira.ccloud.data.repository.MovieRepository
import com.pira.ccloud.data.repository.RankedListStore
import com.pira.ccloud.data.repository.RankedMovieRepository
import com.pira.ccloud.data.repository.RecommendationRepository
import com.pira.ccloud.data.repository.WatchmodeClient
import com.pira.ccloud.utils.LanguageUtils
import com.pira.ccloud.utils.RecommendationRules
import com.pira.ccloud.utils.NotForMe
import com.pira.ccloud.utils.WatchHistory
import com.pira.ccloud.utils.toDisliked
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class MoviesViewModel(application: Application) : AndroidViewModel(application) {
    companion object {
        // After this, the site's newest-first list kept for the ranked sorts is read again in the
        // background (the kept one shows meanwhile)
        private const val SITE_LIST_MAX_AGE_MS = 60L * 60 * 1000
        // The site's best rated lists read for the suggestions are read again after this
        private const val BEST_RATED_MAX_AGE_MS = 24L * 60 * 60 * 1000
        // Ranked lists whose top titles are suggested too
        private val VETTED_SORTS = listOf(FilterType.BEST_OVERALL, FilterType.TOP_RATED, FilterType.MOST_AWARDED, FilterType.TOP_PICKS)
    }

    private val repository = MovieRepository()
    // The ranked sorts read the newest-first list (many pages), kept on the device (SiteListCache)
    private val rankedRepository = RankedMovieRepository(
        fetchPage = { page, genreId, filterType ->
            if (filterType == FilterType.BY_YEAR) {
                repository.getMoviesCached(page, genreId, filterType, SITE_LIST_MAX_AGE_MS)
            } else {
                repository.getMovies(page, genreId, filterType)
            }
        },
        tasteFit = { movie -> taste?.let { RecommendationRules.tasteFit(movie, it) } ?: 0.0 }
    )
    private val genreRepository = GenreRepository()
    private val recommendationRepository = RecommendationRepository(
        type = "movie",
        fetchPage = { page, genreId -> repository.getMoviesCached(page, genreId, FilterType.BY_IMDB, BEST_RATED_MAX_AGE_MS) },
        // The same newest-first list the ranked sorts read (kept on the device)
        fetchNewest = { page, genreId -> repository.getMoviesCached(page, genreId, FilterType.BY_YEAR, SITE_LIST_MAX_AGE_MS) },
        savedLists = { VETTED_SORTS.flatMap { RankedListStore.movies("${it.name}-0")?.movies.orEmpty() } },
        isWanted = { MovieRanking.isCandidate(it, FilterType.TOP_PICKS) },
        // The Best Overall score is the quality (from the data kept on the device, else fetched for
        // the best suggestions when allowed)
        quality = { movie, cachedOnly ->
            RecommendationRepository.Quality.of(rankedRepository.bestOverallFacts(movie, cachedOnly)) {
                MovieRanking.bestOverallScore(it, java.util.Calendar.getInstance().get(java.util.Calendar.YEAR))
            }
        },
        mayFetch = { rankedRepository.mayFetchData() }
    )
    
    // Suggested for the user from their Seen history, shown above the list (empty without history)
    var recommendations by mutableStateOf<List<RecommendationRules.Recommendation>>(emptyList())
        private set
    
    // The genres the user likes most, named under the suggestions
    var recommendationGenres by mutableStateOf<List<String>>(emptyList())
        private set
    
    private var recommendationJob: Job? = null
    
    // Titles marked "Not for me": hidden from the list and the suggestions
    var notForMeIds by mutableStateOf<Set<Int>>(emptySet())
        private set
    
    var movies by mutableStateOf<List<Movie>>(emptyList())
        private set
    
    // Movies the user has seen: each loaded batch shows the ones not seen yet first (small file)
    private var seenIds: Set<Int> = try {
        WatchHistory.load(application, WatchStatus.SEEN).filter { it.item.type == "movie" }.map { it.item.id }.toSet()
    } catch (e: Exception) {
        emptySet()
    }
    
    // The user's taste (Seen, Watching, Not for me), which Best Overall leans towards a little;
    // updated with the suggestions
    @Volatile
    private var taste: RecommendationRules.Taste? = try {
        RecommendationRules.taste(WatchHistory.load(application), "movie", System.currentTimeMillis(), NotForMe.load(application))
            .takeUnless { it.isEmpty && it.avoidGenres.isEmpty() }
    } catch (e: Exception) {
        null
    }
    
    // Not seen first, each part in the batch's order
    private fun List<Movie>.unseenFirst(): List<Movie> = sortedBy { it.id in seenIds }
    
    var isLoading by mutableStateOf(false)
        private set
    
    var isLoadingMore by mutableStateOf(false)
        private set
    
    var errorMessage by mutableStateOf<String?>(null)
        private set
    
    var currentPage by mutableStateOf(0)
        private set
    
    var canLoadMore by mutableStateOf(true)
        private set
    
    var genres by mutableStateOf<List<Genre>>(emptyList())
        private set
    
    var selectedGenreId by mutableStateOf(0)
        private set
    
    // Best Overall on opening the app when its data sources are set up in the build, else the server's order
    var selectedFilterType by mutableStateOf(
        if (MovieRanking.isAvailable(FilterType.BEST_OVERALL)) FilterType.BEST_OVERALL else FilterType.DEFAULT
    )
        private set
    
    // Shown above the list when a ranked sort is missing movie or award data
    var rankingNotice by mutableStateOf<String?>(null)
        private set
    
    // Credit for the data source (Watchmode) when its data is used
    var rankingAttribution by mutableStateOf<String?>(null)
        private set
    
    // While a ranked list is still getting movie data (it's shown and re-ranked meanwhile)
    var rankingProgress by mutableStateOf<String?>(null)
        private set
    
    // Sorts whose data source isn't set up in the build are left out
    val filterTypes: List<FilterType> = FilterType.entries.filter { MovieRanking.isAvailable(it) }
    
    private var loadJob: Job? = null
    // The list shown is the one saved when it was last ranked; it's being ranked again
    private var showingSaved = false
    // Movies the ranked sorts already dealt with (shown or skipped), so the next load doesn't take them again
    private var handledIds: Set<Int> = emptySet()
    // Bumped on every load, so only the latest one updates the loading and error state
    private var loadGeneration = 0
    
    init {
        loadGenres()
        loadMovies()
        // How much of the month's Watchmode credits is left, shown under the ranked sorts (no credits used)
        if (WatchmodeClient.isConfigured) viewModelScope.launch { WatchmodeClient.refreshQuotas() }
    }
    
    // Called when the screen shows, so a title just watched changes the suggestions
    fun updateRecommendations(context: Context, restart: Boolean = false) {
        val appContext = context.applicationContext
        if (recommendationJob?.isActive == true) {
            if (!restart) return
            recommendationJob?.cancel()
        }
        recommendationJob = viewModelScope.launch {
            try {
                val (history, disliked) = withContext(Dispatchers.IO) {
                    WatchHistory.load(appContext) to NotForMe.load(appContext)
                }
                notForMeIds = disliked.filter { it.type == "movie" }.map { it.id }.toSet()
                seenIds = history.filter { it.status == WatchStatus.SEEN && it.item.type == "movie" }.map { it.item.id }.toSet()
                taste = RecommendationRules.taste(history, "movie", System.currentTimeMillis(), disliked)
                    .takeUnless { it.isEmpty && it.avoidGenres.isEmpty() }
                val result = recommendationRepository.recommend(history, disliked)
                recommendations = result.items
                recommendationGenres = result.topGenres
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Only suggestions: the list works without them
            }
        }
    }
    
    /** Hides [item] from the list and suggests titles like it less. */
    fun markNotForMe(context: Context, item: Movie) {
        val appContext = context.applicationContext
        notForMeIds = notForMeIds + item.id
        recommendations = recommendations.filterNot { it.movie.id == item.id }
        viewModelScope.launch {
            withContext(Dispatchers.IO) { NotForMe.add(appContext, item.toDisliked()) }
            updateRecommendations(appContext, restart = true)
        }
    }
    
    fun loadGenres() {
        viewModelScope.launch {
            try {
                genres = genreRepository.getGenres()
            } catch (e: Exception) {
                errorMessage = e.message
            }
        }
    }
    
    fun selectGenre(genreId: Int) {
        selectedGenreId = genreId
        showNewList()
    }
    
    fun selectFilterType(filterType: FilterType) {
        selectedFilterType = filterType
        showNewList()
    }
    
    // The old list (another sort or genre) mustn't stay up while the new one loads
    private fun showNewList() {
        movies = emptyList()
        showingSaved = false
        rankingNotice = null
        rankingAttribution = null
        refresh()
    }
    
    // [append] adds to the list; otherwise the list is replaced (a ranked list's next load may start
    // on the page before, to read the rest of a page that ran into the next year)
    fun loadMovies(page: Int = 0, append: Boolean = page > 0) {
        // A new first page replaces the list, so a slower load for the old filter must not land on it
        if (!append) loadJob?.cancel()
        val generation = ++loadGeneration
        loadJob = viewModelScope.launch {
            try {
                if (!append) {
                    isLoading = true
                } else {
                    isLoadingMore = true
                }
                errorMessage = null
                rankingProgress = null
                
                val lastPage: Int
                val hasMore: Boolean
                val listKey = "${selectedFilterType.name}-$selectedGenreId"
                val newMovies = if (selectedFilterType.isRanked) {
                    if (!append) handledIds = emptySet()
                    // The list as last ranked shows at once while it's ranked again (until then it
                    // doesn't load more)
                    val saved = if (!append) RankedListStore.movies(listKey) else null
                    if (saved != null && movies.isEmpty()) {
                        movies = saved.movies.unseenFirst()
                        rankingNotice = saved.notice
                        rankingAttribution = saved.attribution
                        showingSaved = true
                        canLoadMore = false
                    }
                    val updatesSaved = saved != null
                    // Earlier batches stay above the one loading; a first page replaces the list
                    val shownBefore = if (append) movies else emptyList()
                    val ranked = rankedRepository.getRankedMovies(page, selectedGenreId, selectedFilterType, handledIds) { update ->
                        // The batch shows as soon as the server's list is read and is re-ranked as data
                        // comes in (a saved list stays until the new one is done). Ranking runs off the
                        // main thread; the list is updated on it (in order, and not after this load is
                        // cancelled)
                        launch {
                            if (updatesSaved) {
                                rankingProgress = update.progress?.let { tr("Updating the list: %s", it) }
                            } else {
                                movies = shownBefore + update.movies.filter { LanguageUtils.shouldDisplayTitle(it.title) }.unseenFirst()
                                rankingNotice = update.notice
                                rankingAttribution = update.attribution
                                rankingProgress = update.progress
                            }
                        }
                    }
                    handledIds = handledIds + ranked.handledIds
                    rankingNotice = ranked.notice
                    rankingAttribution = ranked.attribution
                    rankingProgress = null
                    lastPage = ranked.lastPage
                    hasMore = ranked.hasMore
                    if (append) movies = shownBefore
                    ranked.movies
                } else {
                    val result = repository.getMovies(page, selectedGenreId, selectedFilterType)
                    rankingNotice = null
                    rankingAttribution = null
                    lastPage = page
                    hasMore = result.isNotEmpty()
                    result
                }
                
                // Filter out movies with Farsi titles
                val filteredMovies = newMovies.filter { movie ->
                    LanguageUtils.shouldDisplayTitle(movie.title)
                }.unseenFirst()
                
                // Ranked filters can return an empty batch while the server still has pages
                canLoadMore = if (selectedFilterType.isRanked) {
                    hasMore
                } else {
                    // If we get fewer movies than expected, we've reached the end
                    filteredMovies.isNotEmpty()
                }
                
                if (!append) {
                    movies = filteredMovies
                    showingSaved = false
                    // Shown at once the next time the app opens
                    if (selectedFilterType.isRanked && filteredMovies.isNotEmpty()) {
                        val notice = rankingNotice
                        val attribution = rankingAttribution
                        launch { RankedListStore.saveMovies(listKey, filteredMovies, notice, attribution) }
                    }
                } else {
                    movies = movies + filteredMovies
                }
                
                currentPage = lastPage
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (generation == loadGeneration) errorMessage = e.message
            } finally {
                if (generation == loadGeneration) {
                    isLoading = false
                    isLoadingMore = false
                    rankingProgress = null
                }
            }
        }
    }
    
    fun loadMoreMovies() {
        if (!isLoading && !isLoadingMore && canLoadMore) {
            loadMovies(currentPage + 1, append = true)
        }
    }
    
    // A failed first load (or one that was updating a saved list) starts over; a failed load-more
    // tries the same pages again
    fun retry() {
        if (movies.isEmpty() || showingSaved) refresh() else loadMovies(currentPage + 1, append = true)
    }
    
    fun refresh() {
        loadMovies(0)
    }
}
