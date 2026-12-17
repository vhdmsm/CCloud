package com.pira.ccloud.ui.series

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
import com.pira.ccloud.data.model.Series
import com.pira.ccloud.data.repository.GenreRepository
import com.pira.ccloud.data.repository.MovieRanking
import com.pira.ccloud.data.repository.RankedListStore
import com.pira.ccloud.data.repository.RankedMovieRepository
import com.pira.ccloud.data.repository.RecommendationRepository
import com.pira.ccloud.data.repository.SeriesRepository
import com.pira.ccloud.utils.LanguageUtils
import com.pira.ccloud.utils.RecommendationRules
import com.pira.ccloud.utils.NotForMe
import com.pira.ccloud.utils.WatchHistory
import com.pira.ccloud.utils.toDisliked
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class SeriesViewModel(application: Application) : AndroidViewModel(application) {
    companion object {
        // Genres hidden from the series list: Indian, animation + anime. The site's Turkish genre
        // is among these ids too, but Turkish series are shown again, so it's let through by name
        // ("ترکی", or any genre name with "ترک" in it).
        private val HIDDEN_GENRE_IDS = setOf(35, 38, 3)
        private const val TURKISH_GENRE_PART = "ترک"
        // Series that started before this year are hidden (the series ranking scores from it too)
        private const val MIN_START_YEAR = MovieRanking.SERIES_MIN_START_YEAR
        // Genres about older series, where the start year limit doesn't apply (classic, top 250)
        private val ALL_YEARS_GENRE_IDS = setOf(26, 32)
        // Pages fetched at most in one load when the filters leave pages empty
        private const val MAX_PAGES_PER_LOAD = 5
        // After this, the site's newest-first list kept for the ranked sorts is read again in the
        // background (the kept one shows meanwhile)
        private const val SITE_LIST_MAX_AGE_MS = 2L * 60 * 60 * 1000
        // The site's best rated lists read for the suggestions are read again after this
        private const val BEST_RATED_MAX_AGE_MS = 24L * 60 * 60 * 1000
        // Ranked lists whose top series are suggested too
        private val VETTED_SORTS = listOf(FilterType.BEST_OVERALL, FilterType.TOP_RATED, FilterType.MOST_AWARDED, FilterType.TOP_PICKS)
    }
    
    private val repository = SeriesRepository()
    private val genreRepository = GenreRepository()
    
    // The series of the pages read, to turn the ranked list (ranked as movies) back into series
    private val seriesById = ConcurrentHashMap<Int, Series>()
    private val rankedRepository = RankedMovieRepository(
        tasteFit = { movie -> taste?.let { RecommendationRules.tasteFit(movie, it) } ?: 0.0 },
        fetchPage = { page, genreId, filterType ->
            // The ranked sorts read the whole newest-first list (about 240 pages), kept on the device
            // (SiteListCache)
            val pageSeries = if (filterType == FilterType.BY_YEAR) {
                repository.getSeriesCached(page, genreId, filterType, SITE_LIST_MAX_AGE_MS)
            } else {
                repository.getSeries(page, genreId, filterType)
            }
            pageSeries.map { seriesItem ->
                seriesById[seriesItem.id] = seriesItem
                seriesItem.toMovie()
            }
        },
        series = true,
        // Hidden series are dropped before their data is looked up (no Watchmode/OMDb credits spent)
        isWanted = { movie -> seriesById[movie.id]?.let { isShown(it) } ?: true },
        minYear = { if (appliesYearLimit()) MIN_START_YEAR else null }
    )
    
    // The series read for the suggestions, to turn them back into series
    private val suggestedById = ConcurrentHashMap<Int, Series>()
    private val recommendationRepository = RecommendationRepository(
        type = "series",
        fetchPage = { page, genreId ->
            repository.getSeriesCached(page, genreId, FilterType.BY_IMDB, BEST_RATED_MAX_AGE_MS).map { item ->
                suggestedById[item.id] = item
                item.toMovie()
            }
        },
        // The same newest-first list the ranked sorts read (kept on the device)
        fetchNewest = { page, genreId ->
            repository.getSeriesCached(page, genreId, FilterType.BY_YEAR, SITE_LIST_MAX_AGE_MS).map { item ->
                suggestedById[item.id] = item
                item.toMovie()
            }
        },
        savedLists = {
            VETTED_SORTS.flatMap { RankedListStore.series("${it.name}-0")?.series.orEmpty() }.map { item ->
                suggestedById[item.id] = item
                item.toMovie()
            }
        },
        isWanted = { movie ->
            MovieRanking.isCandidate(movie, FilterType.TOP_PICKS) && suggestedById[movie.id]?.let { isSuggestible(it) } == true
        },
        // The series Best Overall quality (its start year is weighed by the suggestions' recency)
        quality = { movie, cachedOnly ->
            RecommendationRepository.Quality.of(rankedRepository.bestOverallFacts(movie, cachedOnly)) {
                MovieRanking.seriesQualityParts(it, java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)).total
            }
        },
        mayFetch = { rankedRepository.mayFetchData() }
    )
    
    // Suggested for the user from their Seen history, shown above the list (empty without history)
    var recommendations by mutableStateOf<List<Pair<Series, String?>>>(emptyList())
        private set
    
    // The genres the user likes most, named under the suggestions
    var recommendationGenres by mutableStateOf<List<String>>(emptyList())
        private set
    
    private var recommendationJob: Job? = null
    
    // Titles marked "Not for me": hidden from the list and the suggestions
    var notForMeIds by mutableStateOf<Set<Int>>(emptySet())
        private set
    
    var series by mutableStateOf<List<Series>>(emptyList())
        private set
    
    // Series the user has seen: each loaded batch shows the ones not seen yet first (small file)
    private var seenIds: Set<Int> = try {
        WatchHistory.load(application, WatchStatus.SEEN).filter { it.item.type == "series" }.map { it.item.id }.toSet()
    } catch (e: Exception) {
        emptySet()
    }
    
    // The user's taste (Seen, Watching, Not for me), which Best Overall leans towards a little;
    // updated with the suggestions
    @Volatile
    private var taste: RecommendationRules.Taste? = try {
        RecommendationRules.taste(WatchHistory.load(application), "series", System.currentTimeMillis(), NotForMe.load(application))
            .takeUnless { it.isEmpty && it.avoidGenres.isEmpty() }
    } catch (e: Exception) {
        null
    }
    
    // Not seen first, each part in the batch's order
    private fun List<Series>.unseenFirst(): List<Series> = sortedBy { it.id in seenIds }
    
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
    
    // Best Overall on opening when its data sources are set up in the build, else the server's order
    var selectedFilterType by mutableStateOf(
        if (MovieRanking.isAvailable(FilterType.BEST_OVERALL)) FilterType.BEST_OVERALL else FilterType.DEFAULT
    )
        private set
    
    // Shown above the list when a ranked sort is missing data
    var rankingNotice by mutableStateOf<String?>(null)
        private set
    
    // Credit for the data source (Watchmode) when its data is used
    var rankingAttribution by mutableStateOf<String?>(null)
        private set
    
    // While a ranked list is still getting data (it's shown and re-ranked meanwhile)
    var rankingProgress by mutableStateOf<String?>(null)
        private set
    
    // Sorts whose data source isn't set up in the build are left out
    val filterTypes: List<FilterType> = FilterType.entries.filter { MovieRanking.isAvailable(it) }
    
    private var loadJob: Job? = null
    // The list shown is the one saved when it was last ranked; it's being ranked again
    private var showingSaved = false
    // Series the ranked sorts already dealt with (shown or skipped), so the next load doesn't take them again
    private var handledIds: Set<Int> = emptySet()
    // Bumped on every load, so only the latest one updates the loading and error state
    private var loadGeneration = 0
    
    init {
        loadGenres()
        loadSeries()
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
        series = emptyList()
        showingSaved = false
        rankingNotice = null
        rankingAttribution = null
        refresh()
    }
    
    private fun Movie.toSeries(): Series? = seriesById[id]?.copy(imdb = imdb)
    
    // [append] adds to the list; otherwise the list is replaced (a ranked list's next load may start
    // on the page before, to read the rest of a page that ran into the next year)
    fun loadSeries(page: Int = 0, append: Boolean = page > 0) {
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
                val filteredSeries: List<Series>
                val listKey = "${selectedFilterType.name}-$selectedGenreId"
                if (selectedFilterType.isRanked) {
                    if (!append) handledIds = emptySet()
                    // The list as last ranked shows at once while it's ranked again (until then it
                    // doesn't load more)
                    val saved = if (!append) RankedListStore.series(listKey) else null
                    if (saved != null && series.isEmpty()) {
                        series = saved.series.filter { isShown(it) }.unseenFirst()
                        rankingNotice = saved.notice
                        rankingAttribution = saved.attribution
                        showingSaved = true
                        canLoadMore = false
                    }
                    val updatesSaved = saved != null
                    // Earlier batches stay above the one loading; a first page replaces the list
                    val shownBefore = if (append) series else emptyList()
                    val ranked = rankedRepository.getRankedMovies(page, selectedGenreId, selectedFilterType, handledIds) { update ->
                        // The batch shows as soon as the server's list is read and is re-ranked as data
                        // comes in (a saved list stays until the new one is done). Ranking runs off the
                        // main thread; the list is updated on it (in order, and not after this load is
                        // cancelled)
                        launch {
                            if (updatesSaved) {
                                rankingProgress = update.progress?.let { tr("Updating the list: %s", it) }
                            } else {
                                series = shownBefore + update.movies.mapNotNull { it.toSeries() }.filter { isShown(it) }.unseenFirst()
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
                    if (append) series = shownBefore
                    filteredSeries = ranked.movies.mapNotNull { it.toSeries() }.filter { isShown(it) }.unseenFirst()
                    // Ranked filters can return an empty batch while the server still has pages
                    canLoadMore = ranked.hasMore
                } else {
                    rankingNotice = null
                    rankingAttribution = null
                    // Keep fetching while the filters leave a page empty, so scrolling doesn't stop early
                    var loadedPage = page
                    var pageSeries = emptyList<Series>()
                    var reachedEnd = false
                    for (attempt in 0 until MAX_PAGES_PER_LOAD) {
                        val newSeries = repository.getSeries(loadedPage, selectedGenreId, selectedFilterType)
                        if (newSeries.isEmpty()) {
                            reachedEnd = true
                            break
                        }
                        pageSeries = newSeries.filter { isShown(it) }
                        // Sorted newest first: once a whole page started before the limit, the rest did too
                        if (selectedFilterType == FilterType.BY_YEAR && appliesYearLimit() &&
                            newSeries.all { it.year in 1 until MIN_START_YEAR }
                        ) {
                            reachedEnd = true
                        }
                        if (pageSeries.isNotEmpty() || reachedEnd) break
                        loadedPage++
                    }
                    lastPage = loadedPage
                    filteredSeries = pageSeries.unseenFirst()
                    canLoadMore = !reachedEnd
                }
                
                if (!append) {
                    series = filteredSeries
                    showingSaved = false
                    // Shown at once the next time the app opens
                    if (selectedFilterType.isRanked && filteredSeries.isNotEmpty()) {
                        val notice = rankingNotice
                        val attribution = rankingAttribution
                        launch { RankedListStore.saveSeries(listKey, filteredSeries, notice, attribution) }
                    }
                } else {
                    series = series + filteredSeries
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
    
    private fun appliesYearLimit(): Boolean = selectedGenreId !in ALL_YEARS_GENRE_IDS
    
    private fun isShown(seriesItem: Series): Boolean {
        // Filter out series with Farsi titles
        if (!LanguageUtils.shouldDisplayTitle(seriesItem.title)) return false
        // A hidden genre picked on purpose (e.g. "Indian") still shows its series
        val hiddenGenreIds = HIDDEN_GENRE_IDS - selectedGenreId
        if (seriesItem.genres.any { it.id in hiddenGenreIds && TURKISH_GENRE_PART !in it.title }) return false
        // Year 0 means unknown, keep those
        if (appliesYearLimit() && seriesItem.year in 1 until MIN_START_YEAR) return false
        return true
    }
    
    // Shown in the list with all genres (Indian and anime series stay out, Turkish ones are in)
    private fun isSuggestible(seriesItem: Series): Boolean {
        if (!LanguageUtils.shouldDisplayTitle(seriesItem.title)) return false
        if (seriesItem.genres.any { it.id in HIDDEN_GENRE_IDS && TURKISH_GENRE_PART !in it.title }) return false
        return seriesItem.year !in 1 until MIN_START_YEAR
    }
    
    // Called when the screen shows, so a series just watched changes the suggestions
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
                notForMeIds = disliked.filter { it.type == "series" }.map { it.id }.toSet()
                seenIds = history.filter { it.status == WatchStatus.SEEN && it.item.type == "series" }.map { it.item.id }.toSet()
                taste = RecommendationRules.taste(history, "series", System.currentTimeMillis(), disliked)
                    .takeUnless { it.isEmpty && it.avoidGenres.isEmpty() }
                val result = recommendationRepository.recommend(history, disliked)
                recommendations = result.items.mapNotNull { pick ->
                    suggestedById[pick.movie.id]?.let { it to pick.because }
                }
                recommendationGenres = result.topGenres
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Only suggestions: the list works without them
            }
        }
    }
    
    /** Hides [item] from the list and suggests titles like it less. */
    fun markNotForMe(context: Context, item: Series) {
        val appContext = context.applicationContext
        notForMeIds = notForMeIds + item.id
        recommendations = recommendations.filterNot { it.first.id == item.id }
        viewModelScope.launch {
            withContext(Dispatchers.IO) { NotForMe.add(appContext, item.toDisliked()) }
            updateRecommendations(appContext, restart = true)
        }
    }
    
    fun loadMoreSeries() {
        if (!isLoading && !isLoadingMore && canLoadMore) {
            loadSeries(currentPage + 1, append = true)
        }
    }
    
    // A failed first load (or one that was updating a saved list) starts over; a failed load-more
    // tries the same pages again
    fun retry() {
        if (series.isEmpty() || showingSaved) refresh() else loadSeries(currentPage + 1, append = true)
    }
    
    fun refresh() {
        loadSeries(0)
    }
}
