package com.pira.ccloud.data.repository

import com.pira.ccloud.utils.tr

import com.pira.ccloud.data.model.FilterType
import com.pira.ccloud.data.model.Movie
import com.pira.ccloud.utils.LanguageUtils
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.Calendar
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ln
import kotlin.math.log10

/**
 * Movies for the sorts the server can't do (see [FilterType.isRanked]). Each load reads the
 * server's lists, keeps the movies not shown yet, adds Watchmode and OMDb data where the sort needs
 * it and ranks them in the app, so every loaded batch is ordered best first.
 */
class RankedMovieRepository(
    // A page of the server's list: page, genre, server sort
    private val fetchPage: suspend (Int, Int, FilterType) -> List<Movie> = MovieRepository()::getMovies,
    // Whether the first load may rank the two newest years together (it costs more requests)
    private val mayMergeRecentYears: () -> Boolean = { !WatchmodeClient.isSavingCredits },
    // The data a sort ranks a movie by (null: skip the movie); [cachedOnly] makes no requests
    private val lookUpFacts: (suspend (movie: Movie, filterType: FilterType, cachedOnly: Boolean) -> MovieFacts?)? = null,
    // Ranks series (given as movies) instead: Watchmode is searched for series
    private val series: Boolean = false,
    // Movies left out of the list before any data is looked up for them (e.g. hidden genres)
    private val isWanted: (Movie) -> Boolean = { true },
    // Release years before this aren't shown: lists read newest first end there (null: no limit)
    private val minYear: () -> Int? = { null },
    // Whether one more title may get new (paid) data now; test mode allows a few a day
    // (builds without keys never fetch: they rank with the shared data alone)
    private val mayFetchNewData: () -> Boolean = { WatchmodeClient.isConfigured && DataUsage.tryUseLookup() },
    // Best Overall: how well a title fits the user's taste (-1..1, from Seen, Watching and Not for
    // me; 0 without history), added at MovieRanking.TASTE_WEIGHT
    private val tasteFit: (Movie) -> Double = { 0.0 },
    // Series Best Overall: the most popular series, to pick which series get data first (null: unknown)
    private val seriesPopularity: suspend () -> SeriesPopularity? = {
        if (WatchmodeClient.hasData) WatchmodeClient.popularSeries(MovieRanking.SERIES_MIN_START_YEAR) else null
    }
) {
    data class RankedPage(
        val movies: List<Movie>,
        // Last server page read; the next load starts after it
        val lastPage: Int,
        val hasMore: Boolean,
        // Every movie this load dealt with, shown or skipped, so later loads don't take it again
        val handledIds: Set<Int>,
        // Shown above the list when movie or award data is missing
        val notice: String?,
        // Credit for the data source, shown under the sort when Watchmode data is used (its terms ask for it)
        val attribution: String?,
        // While movie data is still coming in, e.g. "Getting movie data: 40 of 180"; null when done
        val progress: String? = null
    )

    // A movie with the data the sorts rank by; info, awards and rating are null when unknown or not needed
    data class MovieFacts(
        val movie: Movie,
        val info: MovieInfo?,
        val awards: OmdbClient.Awards?,
        // IMDb's current rating from OMDb
        val rating: OmdbClient.Rating? = null,
        // A series OMDb answered for without an IMDb rating (too new to have votes): the site's score
        // isn't trusted then
        val unrated: Boolean = false,
        // Its directors from OMDb (empty when unknown), for the suggestions
        val directors: List<String> = emptyList()
    ) {
        // The current IMDb rating, else the server's (from when the movie was added)
        val imdb: Double get() = rating?.imdb ?: movie.imdb
    }

    // Parallel requests allowed to each service, shared by the loads of this list
    private val watchmodePermits = Semaphore(6)
    private val omdbPermits = Semaphore(6)

    /**
     * [handledIds]: movies earlier loads of this list already dealt with (shown or skipped).
     * [onUpdate] gets the list while movie data comes in (about every second), so it never waits
     * for all of it. When two years are ranked together, this year's movies are ranked and shown
     * first; last year's join them as their data arrives. Runs off the main thread ([onUpdate] is
     * called from a worker thread too).
     */
    suspend fun getRankedMovies(
        page: Int,
        genreId: Int,
        filterType: FilterType,
        handledIds: Set<Int>,
        onUpdate: (RankedPage) -> Unit = {}
    ): RankedPage = withContext(Dispatchers.Default) {
        val startedAt = System.currentTimeMillis()
        rankedMovies(page, genreId, filterType, handledIds, onUpdate).also {
            log("${filterType.name} page $page: ${it.movies.size} ranked in ${System.currentTimeMillis() - startedAt} ms")
        }
    }

    private suspend fun rankedMovies(
        page: Int,
        genreId: Int,
        filterType: FilterType,
        handledIds: Set<Int>,
        onUpdate: (RankedPage) -> Unit
    ): RankedPage {
        val seen = handledIds.toMutableSet()
        // Movies of the years (or pages) already ranked
        val ranked = mutableListOf<MovieFacts>()
        var lastPage = page
        var hasMore = true
        fun result(facts: List<MovieFacts>, progress: String?) =
            rankedPage(facts, filterType, lastPage, hasMore, seen.toSet(), progress)

        if (ranksSeriesAcrossYears(filterType)) {
            val (batch, more) = seriesBatchLock.withLock {
                nextSeriesBatch(genreId, filterType, seen) { progress -> onUpdate(result(emptyList(), progress)) }
            }
            hasMore = more
            val year = Calendar.getInstance().get(Calendar.YEAR)
            ranked += rankGroup(batch, filterType, emptyList(), year = null, priority = { seriesPreScore(it, year) }) { facts, progress ->
                onUpdate(result(facts, progress))
            }
            return result(ranked, null)
        }

        if (!readsNewestFirst(filterType)) {
            // Skipped and weaker movies leave gaps, so read on until the batch fills
            val candidates = mutableListOf<Movie>()
            var currentPage = page
            while (true) {
                val movies = readServerPage(currentPage, genreId, filterType)
                hasMore = movies.isNotEmpty()
                candidates += movies.filter { seen.add(it.id) && isWanted(it) && MovieRanking.isCandidate(it, filterType) }
                lastPage = currentPage
                if (candidates.size >= MIN_BATCH_SIZE || !hasMore || currentPage - page + 1 >= MAX_PAGES_PER_LOAD) break
                currentPage++
            }
            ranked += rankGroup(candidates, filterType, emptyList(), year = null) { facts, progress -> onUpdate(result(facts, progress)) }
            return result(ranked, null)
        }

        // One release year at a time: all of a year's movies are ranked together. The first load
        // takes the two newest years while credits last. A page that runs into an older year is
        // read again for the rest.
        val yearsInBatch = if (handledIds.isEmpty() && mayMergeRecentYears()) 2 else 1
        // The first load of the quality sorts also takes the best rated titles of any year (the
        // server's IMDB list), so the strongest movies lead the list instead of only this year's
        var bestOfAllYears = if (handledIds.isEmpty() && takesBestOfAllYears(filterType)) {
            bestRatedOfAllYears(genreId, filterType, seen)
        } else {
            emptyList()
        }
        // Pages are read a few ahead, in parallel; a failed page only matters if it's needed
        supervisorScope {
            val pages = HashMap<Int, Deferred<List<Movie>>>()
            suspend fun pageAt(index: Int): List<Movie> {
                for (ahead in index until index + PAGES_READ_AHEAD) {
                    pages.getOrPut(ahead) { async { readServerPage(ahead, genreId, filterType) } }
                }
                return pages.getValue(index).await()
            }
            var currentPage = page
            var yearsRead = 0
            var yearsRanked = 0
            // A year whose movies are all skipped (e.g. only Indian ones) gives nothing to show, so go on
            while (hasMore && yearsRanked < yearsInBatch && yearsRead < MAX_YEARS_PER_LOAD + yearsInBatch - 1) {
                yearsRead++
                val candidates = mutableListOf<Movie>()
                var year: Int? = null
                val firstPage = currentPage
                // True when the page limit stopped the year before its end
                var yearCut = false
                while (true) {
                    val movies = pageAt(currentPage)
                    hasMore = movies.isNotEmpty()
                    val unseen = movies.filter { it.id !in seen }
                    if (year == null) year = unseen.maxOfOrNull { it.year }
                    // Read newest first: from a year below the limit on, nothing is shown
                    val limit = minYear()
                    if (year != null && limit != null && year < limit) {
                        hasMore = false
                        break
                    }
                    val (sameYear, older) = year?.let { y -> unseen.partition { it.year >= y } } ?: (emptyList<Movie>() to emptyList())
                    sameYear.forEach { seen.add(it.id) }
                    candidates += sameYear.filter { isWanted(it) && MovieRanking.isCandidate(it, filterType) }
                    lastPage = if (older.isNotEmpty()) currentPage - 1 else currentPage
                    if (older.isNotEmpty() || !hasMore) break
                    if (currentPage - firstPage + 1 >= MAX_PAGES_PER_YEAR) {
                        yearCut = true
                        break
                    }
                    currentPage++
                }
                currentPage = lastPage + 1
                candidates += bestOfAllYears
                bestOfAllYears = emptyList()
                if (candidates.isEmpty()) continue
                yearsRanked++
                val before = ranked.toList()
                ranked += rankGroup(candidates, filterType, before, year) { facts, progress ->
                    onUpdate(result(facts, progress))
                }
                // The rest of a year cut by the page limit comes first on the next load, not an older year now
                if (yearCut) break
                // Shown while the next year's list is read
                if (hasMore && yearsRanked < yearsInBatch) onUpdate(result(ranked, tr("Reading older movies…")))
            }
            pages.values.forEach { it.cancel() }
        }
        return result(ranked, null)
    }

    // Movies' Top Rated starts with the best rated titles of every year. Best Overall keeps the
    // newest years first (that's how it prefers new movies; with all years, classics took the top)
    private fun takesBestOfAllYears(filterType: FilterType) = !series && filterType == FilterType.TOP_RATED

    /**
     * The top of the server's IMDB list (any year) rated at least [MovieRanking.ALL_YEARS_MIN_IMDB],
     * not handled yet; they're marked handled, so the newest-first loads don't take them again.
     * A failed read only leaves them out.
     */
    private suspend fun bestRatedOfAllYears(genreId: Int, filterType: FilterType, seen: MutableSet<Int>): List<Movie> {
        val limit = minYear()
        val pages = try {
            coroutineScope {
                (0 until ALL_YEARS_PAGES).map { async { fetchWithRetry(it, genreId, FilterType.BY_IMDB) } }.awaitAll()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("best rated list failed: $e")
            return emptyList()
        }
        return pages.flatten()
            .filter { it.imdb >= MovieRanking.ALL_YEARS_MIN_IMDB && (limit == null || it.year >= limit) }
            .filter { it.id !in seen && isWanted(it) && MovieRanking.isCandidate(it, filterType) }
            .distinctBy { it.id }
            .onEach { seen += it.id }
    }

    // Series Best Overall is ranked across start years (the year is part of the score), not one year at a time
    private fun ranksSeriesAcrossYears(filterType: FilterType) = series && filterType == FilterType.BEST_OVERALL

    // The server's newest-first series list read so far, kept for the next loads of the same list
    private class SeriesPool(val genreId: Int) {
        val series = mutableListOf<Movie>()
        val ids = HashSet<Int>()
        // Title and year of the series taken: the site lists some series twice
        val titles = HashSet<String>()
        var nextPage = 0
        var exhausted = false
        var oldestYearRead = Int.MAX_VALUE
    }

    @Volatile
    private var seriesPool: SeriesPool? = null

    // Watchmode's most popular series, read with the series list
    @Volatile
    private var popularSeries: SeriesPopularity? = null

    // One series list is read at a time (a new one waits for a cancelled one to stop)
    private val seriesBatchLock = Mutex()

    // Each series' pre-score, worked out once (the list is sorted by it often, and matching the
    // popular list's titles takes a while); cleared when the popular list or the year changes
    private val preScores = ConcurrentHashMap<Int, Double>()
    @Volatile
    private var preScoresFor: Pair<SeriesPopularity?, Int>? = null

    private fun seriesPreScore(movie: Movie, currentYear: Int): Double {
        val key = popularSeries to currentYear
        if (preScoresFor != key) {
            preScores.clear()
            preScoresFor = key
        }
        return preScores.getOrPut(movie.id) {
            MovieRanking.seriesPreScore(movie, currentYear, key.first?.let { it.score(movie.title, movie.year) ?: 0.0 })
        }
    }

    /**
     * The next series to rank: the [SERIES_BATCH_SIZE] likeliest best by the site's data (IMDb score
     * and start year) and Watchmode's popular series list, not shown yet, and whether more are left. The list is read newest first only as
     * far as a series could still make the batch: one that started earlier can't score higher.
     */
    private suspend fun nextSeriesBatch(
        genreId: Int,
        filterType: FilterType,
        seen: MutableSet<Int>,
        onProgress: (String) -> Unit
    ): Pair<List<Movie>, Boolean> {
        val year = Calendar.getInstance().get(Calendar.YEAR)
        // A new list (nothing handled yet) reads the server again; later loads go on with the pool
        val pool = seriesPool?.takeIf { it.genreId == genreId && seen.isNotEmpty() }
            ?: SeriesPool(genreId).also { seriesPool = it }
        if (popularSeries == null) {
            onProgress(tr("Reading the most popular series…"))
            val startedAt = System.currentTimeMillis()
            popularSeries = try {
                seriesPopularity()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("popular series list failed: $e")
                null
            }
            log("popular series list: ${popularSeries?.size ?: "unavailable"} in ${System.currentTimeMillis() - startedAt} ms")
        }
        val readStartedAt = System.currentTimeMillis()
        val pagesBefore = pool.nextPage
        val limit = minYear()
        fun unseen() = pool.series.filter { it.id !in seen }
        while (!pool.exhausted && pool.nextPage < MAX_SERIES_PAGES) {
            val kth = unseen().map { seriesPreScore(it, year) }.sortedDescending().getOrNull(SERIES_BATCH_SIZE - 1)
            if (kth != null && pool.oldestYearRead != Int.MAX_VALUE &&
                kth >= MovieRanking.seriesBestPreScore(pool.oldestYearRead, year)
            ) break
            onProgress(tr("Reading the series list: %d series…", pool.series.size))
            val first = pool.nextPage
            val pages = coroutineScope {
                (first until first + SERIES_PAGES_PER_READ).map { async { fetchWithRetry(it, genreId, FilterType.BY_YEAR) } }.awaitAll()
            }
            pool.nextPage = first + SERIES_PAGES_PER_READ
            for (page in pages) {
                if (page.isEmpty()) {
                    pool.exhausted = true
                    break
                }
                for (movie in page) {
                    if (movie.year > 0) pool.oldestYearRead = minOf(pool.oldestYearRead, movie.year)
                    // Newest first: from a start year below the limit on, nothing more is listed
                    if (limit != null && movie.year in 1 until limit) {
                        pool.exhausted = true
                        continue
                    }
                    if (pool.ids.add(movie.id) && isWanted(movie) && MovieRanking.isCandidate(movie, filterType) &&
                        pool.titles.add("${SeriesPopularity.normalize(movie.title)}|${movie.year}")
                    ) {
                        pool.series += movie
                    }
                }
            }
        }
        if (pool.nextPage > pagesBefore) {
            log("series list: pages $pagesBefore-${pool.nextPage - 1} read, ${pool.series.size} series, in ${System.currentTimeMillis() - readStartedAt} ms")
        }
        val batch = unseen().sortedByDescending { seriesPreScore(it, year) }.take(SERIES_BATCH_SIZE)
        batch.forEach { seen += it.id }
        val hasMore = pool.series.any { it.id !in seen } || (!pool.exhausted && pool.nextPage < MAX_SERIES_PAGES)
        return batch to hasMore
    }

    /**
     * Gets the data of [candidates] (cached first, then asked for, the best rated first) and returns
     * their facts; skipped movies are left out. [emit] gets [before] plus these movies while their
     * data comes in: all of them when nothing was ranked before, else each once its data is in.
     */
    private suspend fun rankGroup(
        candidates: List<Movie>,
        filterType: FilterType,
        before: List<MovieFacts>,
        // The movies' release year, for the progress line
        year: Int?,
        // Which titles get their data first (and the test allowance): the best rated
        priority: (Movie) -> Double = { it.imdb },
        emit: (List<MovieFacts>, String?) -> Unit
    ): List<MovieFacts> {
        // Each movie's best data so far; empty once the movie is skipped (e.g. Indian)
        val slots = ConcurrentHashMap<Int, Optional<MovieFacts>>()
        val ready = ConcurrentHashMap.newKeySet<Int>()
        coroutineScope {
            candidates.indices.map { i ->
                async {
                    val facts = facts(candidates[i], filterType, cachedOnly = true)
                    slots[i] = Optional.ofNullable(facts)
                    if (facts == null || isComplete(facts, filterType)) ready += i
                }
            }.awaitAll()
        }
        fun group(onlyReady: Boolean) = candidates.indices
            .filter { !onlyReady || it in ready }
            .mapNotNull { slots[it]?.orElse(null) }
        val pending = candidates.indices.filter { it !in ready }
        if (pending.isEmpty()) return group(onlyReady = false)

        val showAll = before.isEmpty()
        fun progress() = if (year != null) {
            tr("Getting data for %s movies: %d of %d…", year, ready.size, candidates.size)
        } else {
            tr("Getting movie data: %d of %d…", ready.size, candidates.size)
        }
        emit(before + group(onlyReady = !showAll), progress())
        coroutineScope {
            val ticker = launch {
                while (true) {
                    delay(UPDATE_INTERVAL_MS)
                    emit(before + group(onlyReady = !showAll), progress())
                }
            }
            // The allowance (test mode) goes to the best rated first; the rest keep the data on the device
            val (fetched, notFetched) = pending.sortedByDescending { priority(candidates[it]) }.partition { mayFetchNewData() }
            ready += notFetched
            fetched.map { i ->
                async {
                    slots[i] = Optional.ofNullable(facts(candidates[i], filterType, cachedOnly = false))
                    ready += i
                }
            }.awaitAll()
            ticker.cancel()
        }
        return group(onlyReady = false)
    }

    // Whether the cache already had everything the sort ranks by, so no request is needed
    private fun isComplete(facts: MovieFacts, filterType: FilterType): Boolean {
        if (!filterType.needsMovieData && !filterType.needsOmdb) return true
        val info = facts.info
        if (filterType.needsMovieData && info == null) return false
        if (filterType.needsCast && info != null && info.castPopularity == null) return false
        if (filterType.needsOmdb) {
            // Most Awards with the awards named in the description needs nothing else
            if (info == null) return facts.awards != null
            if (info.imdbId.isNotEmpty() && facts.rating == null && facts.awards?.summary.isNullOrEmpty()) return false
        }
        return true
    }

    private fun rankedPage(
        batch: List<MovieFacts>,
        filterType: FilterType,
        lastPage: Int,
        hasMore: Boolean,
        handledIds: Set<Int>,
        progress: String?
    ): RankedPage {
        val loading = progress != null
        // Without movie data the sorts fall back to IMDB order
        val dataMissing = !loading && filterType.needsMovieData && batch.isNotEmpty() && batch.none { it.info != null }
        // Only Famous Actors depends on the actors alone; the combined sorts do without them
        val castMissing = !loading && filterType == FilterType.STAR_CAST && !dataMissing &&
            batch.isNotEmpty() && batch.none { it.info?.castPopularity != null }
        // Builds without keys have only the shared data: nothing is "out of credits" there
        val omdbMissing = !loading && filterType.needsOmdb && OmdbClient.isConfigured && !OmdbClient.isAvailable && batch.any { it.awards == null }
        val year = Calendar.getInstance().get(Calendar.YEAR)
        fun scoreOf(facts: MovieFacts): Double = when {
            // Series weigh the start year in, with or without data
            ranksSeriesAcrossYears(filterType) && dataMissing -> seriesPreScore(facts.movie, year)
            ranksSeriesAcrossYears(filterType) -> MovieRanking.seriesBestOverallScore(facts, year)
            dataMissing || castMissing -> facts.imdb
            else -> MovieRanking.score(filterType, facts, year)
        }
        // Best Overall leans a little towards the user's taste; the quality stays the main part
        fun tasteOf(facts: MovieFacts): Double =
            if (filterType == FilterType.BEST_OVERALL && !dataMissing) MovieRanking.TASTE_WEIGHT * tasteFit(facts.movie) else 0.0
        // Each score worked out once, not at every comparison (this runs every second while loading)
        val scored = batch.map { it to scoreOf(it) + tasteOf(it) }
        val byScore = compareByDescending<Pair<MovieFacts, Double>> { it.second }
        // Ties go to the better IMDB score (so movies still waiting for data keep the IMDB order);
        // for Newest the server's order (newest added first) stays
        val ranked = scored.sortedWith(if (filterType == FilterType.NEWEST) byScore else byScore.thenByDescending { it.first.imdb })
            .map { it.first }
        val notice = when {
            dataMissing && !WatchmodeClient.isConfigured -> tr("No shared movie data for these yet, showing movies by IMDB score")
            dataMissing -> tr("Movie data from Watchmode isn't available right now (monthly limit or no connection), showing movies by IMDB score")
            castMissing -> tr("Actor data isn't available right now, showing movies by IMDB score")
            omdbMissing -> tr("IMDb ratings and awards from OMDb aren't available right now (daily limit or no connection)")
            filterType.needsMovieData && WatchmodeClient.isSavingCredits ->
                tr("Watchmode credits are low this month: only this year's movies get new data")
            DataUsage.isTestAllowanceUsedUp ->
                tr("Test mode: today's %d titles with new data are used. Choose Unlimited in Settings for all", DataUsage.TEST_TITLES_PER_DAY)
            else -> null
        }
        val attribution = if (batch.any { it.info != null }) {
            listOfNotNull(tr("Movie data from Watchmode"), WatchmodeClient.creditsText).joinToString(" · ")
        } else {
            null
        }
        // The list shows the current IMDb rating where OMDb gave one
        val movies = ranked.map { facts -> facts.rating?.let { facts.movie.copy(imdb = it.imdb) } ?: facts.movie }
        return RankedPage(movies, lastPage, hasMore, handledIds, notice, attribution, progress)
    }

    // Sorts that ask Watchmode or OMDb read only the newest-first list: their limited requests go to
    // this year's movies first, then last year's and so on as the list is scrolled (and cached)
    private fun readsNewestFirst(filterType: FilterType) =
        filterType.needsMovieData || filterType.needsOmdb || filterType == FilterType.NEWEST

    private suspend fun readServerPage(page: Int, genreId: Int, filterType: FilterType): List<Movie> =
        if (readsNewestFirst(filterType)) {
            fetchWithRetry(page, genreId, FilterType.BY_YEAR)
        } else {
            coroutineScope {
                val byImdb = async { fetchWithRetry(page, genreId, FilterType.BY_IMDB) }
                val byYear = async { fetchWithRetry(page, genreId, FilterType.BY_YEAR) }
                byImdb.await() + byYear.await()
            }
        }

    // Many pages are read at once and the site sometimes drops one: it's asked for again a couple
    // of times before the load fails
    private suspend fun fetchWithRetry(page: Int, genreId: Int, filterType: FilterType): List<Movie> {
        repeat(PAGE_RETRIES) { attempt ->
            try {
                return fetchPage(page, genreId, filterType)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The site's repositories report a cancelled read as an error
                currentCoroutineContext().ensureActive()
                log("page $page failed (try ${attempt + 1}): ${e.message}")
                delay(PAGE_RETRY_DELAY_MS * (attempt + 1))
            }
        }
        return fetchPage(page, genreId, filterType)
    }

    private suspend fun facts(movie: Movie, filterType: FilterType, cachedOnly: Boolean): MovieFacts? {
        val custom = lookUpFacts ?: return lookUp(movie, filterType, cachedOnly)
        return custom(movie, filterType, cachedOnly)
    }

    /**
     * The Best Overall data of one title, for the suggestions; [cachedOnly] makes no requests.
     * Null when Best Overall would leave it out (e.g. an Indian title, or rated too low now).
     */
    suspend fun bestOverallFacts(movie: Movie, cachedOnly: Boolean): MovieFacts? =
        facts(movie, FilterType.BEST_OVERALL, cachedOnly)

    /** Whether one more title may get new (paid) data now. */
    fun mayFetchData(): Boolean = mayFetchNewData()

    // Series of the same name are told apart by language (from the site's countries)
    private fun languages(movie: Movie): Set<String> = if (series) MovieRanking.languagesOf(movie.country) else emptySet()

    // Watchmode gives the IMDb id for OMDb (Most Awards skips both when the description names the
    // awards). Movies Watchmode says are Indian are dropped before any OMDb request.
    private suspend fun lookUp(movie: Movie, filterType: FilterType, cachedOnly: Boolean): MovieFacts? {
        val describedAwards = if (filterType.needsOmdb) MovieDescription.awards(movie) else null
        val needsInfo = filterType.needsMovieData || (filterType.needsOmdb && describedAwards == null)
        val info = when {
            // Answers from the cache even when the credits are out
            needsInfo && WatchmodeClient.hasData -> if (cachedOnly) {
                WatchmodeClient.movie(movie.title, movie.year, filterType.needsCast, cachedOnly = true, series = series, languages = languages(movie))
            } else {
                watchmodePermits.withPermit {
                    WatchmodeClient.movie(movie.title, movie.year, filterType.needsCast, series = series, languages = languages(movie))
                }
            }
            // Newest uses a release date Watchmode already gave for another sort, at no cost
            filterType == FilterType.NEWEST && WatchmodeClient.hasData ->
                WatchmodeClient.movie(movie.title, movie.year, withCast = false, cachedOnly = true, series = series, languages = languages(movie))
            else -> null
        }
        if (info != null && MovieRanking.isExcludedOrigin(info)) return null
        val details = if (filterType.needsOmdb && info != null && info.imdbId.isNotEmpty()) {
            if (cachedOnly) {
                OmdbClient.details(info.imdbId, movie.year, cachedOnly = true)
            } else {
                omdbPermits.withPermit { OmdbClient.details(info.imdbId, movie.year) }
            }
        } else {
            null
        }
        // The site's score let it in, but the current one is below the minimum
        if (details?.rating?.let { MovieRanking.isLowRated(it.imdb) } == true) return null
        return MovieFacts(
            movie, info, MovieRanking.pickAwards(details?.awards, describedAwards), details?.rating,
            unrated = series && details != null && details.rating == null,
            directors = details?.directors.orEmpty()
        )
    }

    private fun log(message: String) {
        try {
            Log.i(LOG_TAG, message)
        } catch (e: RuntimeException) {
            // Unit tests (no Android logging)
        }
    }

    private companion object {
        const val LOG_TAG = "CCloudRanking"
        const val MIN_BATCH_SIZE = 12
        const val MAX_PAGES_PER_LOAD = 3
        // A year with more pages than this (about 1,400 movies) is ranked in parts (a limit on the
        // requests of one load). At 30 (about 700) all of 2026 didn't fit, so the first load
        // stopped inside this year and never ranked (or got data for) last year's movies
        const val MAX_PAGES_PER_YEAR = 60
        const val MAX_YEARS_PER_LOAD = 3
        const val UPDATE_INTERVAL_MS = 1_000L
        // The site answers in 1.5 to 2 s a page whatever the number asked for at once
        // (a long year's pages are read 12 at a time)
        const val PAGES_READ_AHEAD = 12
        // Pages of the server's IMDB list read for the best titles of all years (first load only)
        const val ALL_YEARS_PAGES = 3
        const val PAGE_RETRIES = 2
        const val PAGE_RETRY_DELAY_MS = 1_000L
        // Series Best Overall: series that get data in one load, server pages read at a time, and
        // the pages read at most (about 12,000 series)
        const val SERIES_BATCH_SIZE = 300
        const val SERIES_PAGES_PER_READ = 24
        const val MAX_SERIES_PAGES = 400
    }
}

object MovieRanking {
    // Top Picks only shows movies rated at least this on IMDB
    const val TOP_PICKS_MIN_IMDB = 6.5
    // The ranked sorts leave out movies rated below this on IMDB
    const val MIN_IMDB = 6.0
    // Movies from the last RECENCY_YEARS get up to RECENCY_BONUS extra points, newest the most
    private const val RECENCY_YEARS = 25
    private const val RECENCY_BONUS = 1.0
    // Top Rated pulls scores of little-known movies towards this average, so an obscure 9.0 can't win
    private const val PRIOR_RATING = 6.0
    // IMDb votes at which the score counts half and the average the other half
    private const val RATING_VOTES_PRIOR = 10_000.0
    // Top Rated: how far the site's IMDB score is trusted for a title with no data yet (no OMDb
    // votes, no Watchmode data). Best Overall trusts it not at all (see bestOverallParts)
    private const val SITE_RATING_CONFIDENCE = 0.75
    // Top Rated's first load also takes titles of any year rated at least this
    const val ALL_YEARS_MIN_IMDB = 7.5

    // Indian movies and series are left out of the ranked sorts, by the server's country or genre
    // (Turkish ones are shown again since 2.3.2)
    // The site's countries -> the original languages (ISO 639-1, as Watchmode gives them) their
    // series are likely in; countries not listed tell nothing
    private val countryLanguages: Map<String, Set<String>> = mapOf(
        "امریکا" to setOf("en"), "آمریکا" to setOf("en"), "انگلستان" to setOf("en"), "استرالیا" to setOf("en"),
        "کانادا" to setOf("en", "fr"), "ایرلند" to setOf("en"), "نیوزیلند" to setOf("en"),
        "آفریقای جنوبی" to setOf("en"), "نیجریه" to setOf("en"),
        "چین" to setOf("zh", "cn"), "تایوان" to setOf("zh", "cn"), "هنگ کنگ" to setOf("zh", "cn"),
        "ژاپن" to setOf("ja"), "کره جنوبی" to setOf("ko"), "کره" to setOf("ko"), "تایلند" to setOf("th"),
        "ترکیه" to setOf("tr"), "هند" to setOf("hi", "ta", "te", "ml", "kn", "bn", "mr", "pa", "gu"),
        "پاکستان" to setOf("ur"), "فیلیپین" to setOf("tl", "fil", "en"), "اندونزی" to setOf("id"),
        "اسپانیا" to setOf("es", "ca"), "مکزیک" to setOf("es"), "آرژانتین" to setOf("es"), "کلمبیا" to setOf("es"),
        "برزیل" to setOf("pt"), "پرتغال" to setOf("pt"), "فرانسه" to setOf("fr"), "بلژیک" to setOf("fr", "nl"),
        "آلمان" to setOf("de"), "اتریش" to setOf("de"), "سوئیس" to setOf("de", "fr", "it"), "ایتالیا" to setOf("it"),
        "سوئد" to setOf("sv"), "دانمارک" to setOf("da"), "نروژ" to setOf("no", "nb", "nn"), "فنلاند" to setOf("fi"),
        "هلند" to setOf("nl"), "لهستان" to setOf("pl"), "روسیه" to setOf("ru"), "رومانی" to setOf("ro"),
        "لبنان" to setOf("ar"), "سوریه" to setOf("ar"), "مصر" to setOf("ar"), "عربستان" to setOf("ar"),
        "امارات" to setOf("ar"), "اردن" to setOf("ar"), "کویت" to setOf("ar")
    )

    /** The languages a title from these (site) countries is likely in; empty when unknown. */
    fun languagesOf(countries: List<com.pira.ccloud.data.model.Country>): Set<String> {
        val known = countries.map { countryLanguages[it.title.trim()] }
        // One unknown country (a co-production) and any language may be right
        if (known.isEmpty() || known.any { it == null }) return emptySet()
        return known.filterNotNull().flatten().toSet()
    }

    private val excludedCountryNames = setOf("india", "هند", "هندوستان")
    private val excludedGenreNames = setOf("هندی")
    // Hindi, Tamil, Telugu, Malayalam, Kannada, Bengali, Marathi, Punjabi, Gujarati
    private val excludedLanguages = setOf("hi", "ta", "te", "ml", "kn", "bn", "mr", "pa", "gu")
    // Languages many remakes of other countries' series are made in: a series isn't matched to one
    // of these when it's from elsewhere (a Korean series isn't given its Turkish remake's data)
    private val remakeLanguages = excludedLanguages + "tr"

    // Checked before any request, so skipped movies cost nothing
    fun isCandidate(movie: Movie, filterType: FilterType): Boolean {
        if (filterType.isRanked) {
            // Persian titles are the site's own posts (app news, ads), not movies
            if (!LanguageUtils.shouldDisplayTitle(movie.title)) return false
            if (movie.country.any { it.title.trim().lowercase() in excludedCountryNames }) return false
            if (movie.genres.any { it.title.trim() in excludedGenreNames }) return false
            // Weakly rated movies are left out (movies not rated yet stay)
            if (isLowRated(movie.imdb)) return false
        }
        return when (filterType) {
            FilterType.TOP_PICKS -> movie.imdb in TOP_PICKS_MIN_IMDB..10.0 && movie.year > 0
            else -> true
        }
    }

    /** Whether there's data for [filterType]: the build's keys or the shared data (otherwise the sort is hidden). */
    fun isAvailable(filterType: FilterType): Boolean =
        (!filterType.needsMovieData || WatchmodeClient.hasData) && (!filterType.needsOmdb || OmdbClient.hasData)

    /** Rated, and below [MIN_IMDB]; 0 means not rated yet. */
    fun isLowRated(imdb: Double): Boolean = imdb > 0.0 && imdb < MIN_IMDB

    fun isExcludedLanguage(language: String): Boolean = language.lowercase() in excludedLanguages

    fun isRemakeLanguage(language: String): Boolean = language.lowercase() in remakeLanguages

    fun isExcludedOrigin(info: MovieInfo): Boolean = isExcludedLanguage(info.originalLanguage)

    /** Higher is better. Missing data scores lowest, so those movies end up at the bottom of the batch. */
    fun score(filterType: FilterType, facts: RankedMovieRepository.MovieFacts, currentYear: Int): Double {
        val movie = facts.movie
        val info = facts.info
        return when (filterType) {
            FilterType.MOST_POPULAR -> info?.popularity ?: -1.0
            FilterType.TOP_RATED -> weightedRating(facts.imdb, ratingConfidence(facts))
            FilterType.STAR_CAST -> info?.castPopularity ?: -1.0
            FilterType.MOST_AWARDED -> facts.awards?.let { awardsScore(it) } ?: -1.0
            FilterType.NEWEST -> releaseDateValue(MovieDescription.releaseDate(movie) ?: info?.releaseDate.orEmpty(), movie.year)
            FilterType.TOP_PICKS -> topPicksScore(movie.imdb, movie.year, currentYear)
            FilterType.POPULAR_CAST -> info?.let { popularityScore(it) } ?: -1.0
            FilterType.BEST_OVERALL -> bestOverallScore(facts, currentYear)
            FilterType.DEFAULT, FilterType.BY_YEAR, FilterType.BY_IMDB -> 0.0
        }
    }

    /**
     * IMDB score plus a bonus for newer movies: a 7.6 from this year (8.6) ranks above an 8.2 from
     * 25 years ago (8.2), while classics rated 8.7+ stay near the top.
     */
    fun topPicksScore(imdb: Double, year: Int, currentYear: Int): Double = imdb + RECENCY_BONUS * recency(year, currentYear)

    /**
     * 0..1: how far the IMDB score can be trusted. From the number of IMDb votes when OMDb gave it
     * (10,000 votes -> 0.5, 100,000 -> 0.91), else from how well known Watchmode says the movie is,
     * else 0.75 for the site's score (no data yet); none for a series IMDb has no rating for yet.
     */
    fun ratingConfidence(
        facts: RankedMovieRepository.MovieFacts,
        // For a title with no data at all
        noDataConfidence: Double = SITE_RATING_CONFIDENCE
    ): Double {
        if (facts.unrated) return 0.0
        val votes = facts.rating?.votes ?: 0
        if (votes > 0) return votes / (votes + RATING_VOTES_PRIOR)
        return facts.info?.ratingConfidence ?: noDataConfidence
    }

    /** OMDb's awards when it names any, else the ones in the description, else OMDb's "none". */
    fun pickAwards(omdb: OmdbClient.Awards?, described: OmdbClient.Awards?): OmdbClient.Awards? =
        omdb?.takeIf { it.summary.isNotEmpty() } ?: described ?: omdb

    /** IMDB score pulled towards an average for little-known movies (a Bayesian average). */
    fun weightedRating(imdb: Double, confidence: Double): Double {
        if (imdb <= 0.0) return -1.0
        val weight = confidence.coerceIn(0.0, 1.0)
        return weight * imdb + (1 - weight) * PRIOR_RATING
    }

    /**
     * 0..1: current popularity (40%), how widely known the movie is (35%) and how famous the lead
     * actors are (25%, when known).
     */
    fun popularityScore(info: MovieInfo): Double =
        0.40 * info.popularity + 0.35 * info.reach + 0.25 * (info.castPopularity ?: 0.0)

    /** 0..1: an Oscar win counts like 10 other wins, an Oscar nomination like 3, other nominations a quarter. */
    fun awardsScore(awards: OmdbClient.Awards): Double {
        val otherWins = (awards.wins - awards.oscarWins).coerceAtLeast(0)
        val otherNominations = (awards.nominations - awards.oscarNominations).coerceAtLeast(0)
        val points = awards.oscarWins * 10.0 + awards.oscarNominations * 3.0 + otherWins + otherNominations * 0.25
        return logScale(points, 200.0)
    }

    // Best Overall: the most a title's fit with the user's taste adds (or, for disliked genres and
    // countries, takes off). Neighbouring titles differ by about 0.01 to 0.05, so a fitting title
    // moves up a few places, but a clearly better one (0.15+) still comes first
    const val TASTE_WEIGHT = 0.08

    // Best Overall weights; they add up to 1. 2.4.1 raised the rating to 55% (popularity 20%,
    // actors 15%, awards 10%) and the top got worse, so 30/20/30/20 was restored in 2.4.4; 2.4.6
    // gives awards a bit more (20% -> 25%), from popularity (30% -> 27%) and actors (20% -> 18%)
    const val RATING_WEIGHT = 0.30
    const val AWARDS_WEIGHT = 0.25
    const val POPULARITY_WEIGHT = 0.27
    const val ACTORS_WEIGHT = 0.18

    /**
     * 0..1: the trusted IMDB score ([weightedRating]) from 5.0 (0) to 9.0 (1). A title with no
     * data at all isn't trusted (counts as the 6.0 average), so unknown titles don't lead.
     */
    fun ratingScore(facts: RankedMovieRepository.MovieFacts): Double =
        ((weightedRating(facts.imdb, ratingConfidence(facts, noDataConfidence = 0.0)) - 5.0) / 4.0).coerceIn(0.0, 1.0)

    /**
     * 0..1 mix of rating (IMDB, 30%), awards (20%), popularity (30%) and cast (20%).
     * Missing parts count as zero. The release year isn't weighed: the list is read one year at a
     * time, so the movies ranked together are from the same year already.
     *
     * Recent movies (this year's and last year's, which are ranked together) haven't had time to win
     * all their awards, so the awards' share is spread evenly over the other three, and awards they
     * already have are added on top (at the awards' weight): missing awards cost nothing, early
     * awards still count.
     */
    fun bestOverallScore(facts: RankedMovieRepository.MovieFacts, currentYear: Int): Double =
        bestOverallParts(facts, currentYear).total

    // Series Best Overall: unlike movies, a series' start year is weighed in (newer shows first
    // among similar ones; at 0.4 a mediocre new series beat Severance); the quality is the rest
    const val SERIES_START_YEAR_WEIGHT = 0.17
    // Series that started before this aren't listed; it counts 0 for the start year, this year 1
    const val SERIES_MIN_START_YEAR = 2019

    /** 0..1: this year's series 1, down to 0 for [SERIES_MIN_START_YEAR] and before (0 when unknown). */
    fun startYearScore(year: Int, currentYear: Int): Double {
        if (year <= 0) return 0.0
        val span = (currentYear - SERIES_MIN_START_YEAR).coerceAtLeast(1)
        return ((year - SERIES_MIN_START_YEAR).toDouble() / span).coerceIn(0.0, 1.0)
    }

    /**
     * A series' quality: the movies' Best Overall, except that a recent series (whose awards'
     * share is spread over the rest) doesn't get its awards on top as well: it gets the better of
     * the two ways, never more than 1. Its newness is weighed in by the start year already.
     */
    fun seriesQualityParts(facts: RankedMovieRepository.MovieFacts, currentYear: Int): BestOverallParts {
        val parts = bestOverallParts(facts, currentYear)
        if (!parts.awardsSpread) return parts
        val spreadOnly = parts.copy(awards = 0.0)
        val withAwards = bestOverallParts(facts, currentYear, spreadAwards = false)
        return if (withAwards.total >= spreadOnly.total) withAwards else spreadOnly
    }

    /** Series Best Overall: quality ([seriesQualityParts]) with the start year weighed in. */
    fun seriesBestOverallScore(facts: RankedMovieRepository.MovieFacts, currentYear: Int): Double =
        (1 - SERIES_START_YEAR_WEIGHT) * seriesQualityParts(facts, currentYear).total +
            SERIES_START_YEAR_WEIGHT * startYearScore(facts.movie.year, currentYear)

    // Share of popularity in the series' pre-score quality (the site's IMDb score is the rest): the
    // site's scores are high for many little-known series
    const val SERIES_PRE_POPULARITY_WEIGHT = 0.7

    /**
     * Before any data, to pick which series get data first: the site's IMDb score and [popularity]
     * (0..1, from Watchmode's popular series list; 0 when the series isn't on it, null when the list
     * isn't known) in place of the quality.
     */
    fun seriesPreScore(movie: Movie, currentYear: Int, popularity: Double? = null): Double {
        val imdb = ((movie.imdb - 5.0) / 4.0).coerceIn(0.0, 1.0)
        val quality = if (popularity == null) imdb else
            (1 - SERIES_PRE_POPULARITY_WEIGHT) * imdb + SERIES_PRE_POPULARITY_WEIGHT * popularity.coerceIn(0.0, 1.0)
        return (1 - SERIES_START_YEAR_WEIGHT) * quality + SERIES_START_YEAR_WEIGHT * startYearScore(movie.year, currentYear)
    }

    /** The highest pre-score a series that started in [year] can have. */
    fun seriesBestPreScore(year: Int, currentYear: Int): Double =
        (1 - SERIES_START_YEAR_WEIGHT) + SERIES_START_YEAR_WEIGHT * startYearScore(year, currentYear)

    // Each part already weighted, so they add up to the Best Overall score
    data class BestOverallParts(
        val rating: Double,
        val awards: Double,
        val popularity: Double,
        val actors: Double,
        // A recent movie: the awards' share spread over the rest, its awards added on top
        val awardsSpread: Boolean = false
    ) {
        val total: Double get() = rating + awards + popularity + actors
    }

    fun bestOverallParts(facts: RankedMovieRepository.MovieFacts, currentYear: Int, spreadAwards: Boolean = true): BestOverallParts {
        val info = facts.info
        val rating = ratingScore(facts)
        val popularity = info?.popularity ?: 0.0
        val actors = info?.castPopularity ?: 0.0
        val withAwards = BestOverallParts(
            rating = RATING_WEIGHT * rating,
            awards = AWARDS_WEIGHT * (facts.awards?.let { awardsScore(it) } ?: 0.0),
            popularity = POPULARITY_WEIGHT * popularity,
            actors = ACTORS_WEIGHT * actors
        )
        if (!spreadAwards || facts.movie.year < currentYear - 1) return withAwards
        val share = AWARDS_WEIGHT / 3
        return BestOverallParts(
            rating = (RATING_WEIGHT + share) * rating,
            awards = withAwards.awards,
            popularity = (POPULARITY_WEIGHT + share) * popularity,
            actors = (ACTORS_WEIGHT + share) * actors,
            awardsSpread = true
        )
    }

    // "2024-03-01" -> 20240301; the year alone when the date is unknown
    fun releaseDateValue(releaseDate: String, year: Int): Double {
        val parts = releaseDate.split('-').mapNotNull { it.toIntOrNull() }
        return if (parts.size == 3) {
            parts[0] * 10_000.0 + parts[1] * 100 + parts[2]
        } else {
            year * 10_000.0
        }
    }

    // 1 for this year, down to 0 for RECENCY_YEARS ago and older
    private fun recency(year: Int, currentYear: Int): Double =
        ((year - (currentYear - RECENCY_YEARS)).toDouble() / RECENCY_YEARS).coerceIn(0.0, 1.0)

    /**
     * 0..1 from a Watchmode percentile, by how rare the rank is: popular movies crowd the top
     * (Shawshank 99.992, Rental Family 99.854), so the last fraction of a percent matters most.
     * Top 0.01% -> ~1, top 0.1% -> 0.75, top 1% -> 0.5, top 10% -> 0.25, 50th percentile -> 0.08.
     */
    fun percentileScore(percentile: Double): Double {
        val topShare = (100.0 - percentile.coerceIn(0.0, 100.0)) + 0.01
        return (log10(100.0 / topShare) / 4.0).coerceIn(0.0, 1.0)
    }

    /**
     * 0..1 star power of the two lead actors from their Watchmode percentiles: the better known
     * counts 70 parts, the other 25 (about 74% and 26%), so a big star isn't pulled down by a
     * little-known co-star. Movies cached with a third actor use their two best known.
     */
    fun castScore(percentiles: List<Double>): Double {
        val weights = listOf(0.70, 0.25)
        val scores = percentiles.map { percentileScore(it) }.sortedDescending().take(weights.size)
        if (scores.isEmpty()) return 0.0
        return scores.indices.sumOf { scores[it] * weights[it] } / weights.take(scores.size).sum()
    }

    // 0 at 0, 1 at max and above
    private fun logScale(value: Double, max: Double): Double =
        (ln(1 + value.coerceAtLeast(0.0)) / ln(1 + max)).coerceAtMost(1.0)
}
