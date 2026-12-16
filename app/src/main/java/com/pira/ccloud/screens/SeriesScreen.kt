package com.pira.ccloud.screens

import com.pira.ccloud.utils.tr

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavController
import coil.compose.rememberAsyncImagePainter
import coil.request.ImageRequest
import com.pira.ccloud.components.GenreFilterSection
import com.pira.ccloud.components.CinemaHeader
import com.pira.ccloud.components.ContinueWatchingRow
import com.pira.ccloud.components.FeaturedBanner
import com.pira.ccloud.components.NotForMeDialog
import com.pira.ccloud.components.RecommendedRow
import com.pira.ccloud.components.SuggestedTitle
import com.pira.ccloud.components.PosterCard
import com.pira.ccloud.components.PosterPlaceholder
import com.pira.ccloud.components.PosterPlaceholderBanner
import com.pira.ccloud.components.SectionTitle
import androidx.compose.foundation.lazy.grid.GridItemSpan
import com.pira.ccloud.components.focusHighlight
import com.pira.ccloud.components.FocusListOnOpen
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import com.pira.ccloud.data.model.Genre
import com.pira.ccloud.data.model.Series
import com.pira.ccloud.ui.series.SeriesViewModel
import com.pira.ccloud.utils.DeviceUtils
import com.pira.ccloud.utils.StorageUtils

@Composable
fun SeriesScreen(
    viewModel: SeriesViewModel = viewModel(),
    navController: NavController? = null
) {
    val series = viewModel.series
    val isLoading = viewModel.isLoading
    val isLoadingMore = viewModel.isLoadingMore
    val errorMessage = viewModel.errorMessage
    val genres = viewModel.genres
    val selectedGenreId = viewModel.selectedGenreId
    val selectedFilterType = viewModel.selectedFilterType
    
    val screenContext = LocalContext.current
    LaunchedEffect(Unit) {
        if (series.isEmpty()) {
            viewModel.loadSeries()
        }
        // Read again each time the screen shows: a series just watched changes them
        viewModel.updateRecommendations(screenContext)
    }
    
    // The title held down on, asked about as "Not for me"
    var notForMe by remember { mutableStateOf<Series?>(null) }
    notForMe?.let { item ->
        NotForMeDialog(
            title = item.title,
            onConfirm = {
                viewModel.markNotForMe(screenContext, item)
                notForMe = null
            },
            onDismiss = { notForMe = null }
        )
    }
    
    Column(modifier = Modifier.fillMaxSize()) {
        CinemaHeader(title = tr("Series"))

        // Genre filter section
        GenreFilterSection(
            genres = genres,
            selectedGenreId = selectedGenreId,
            selectedFilterType = selectedFilterType,
            onGenreSelected = { genreId -> viewModel.selectGenre(genreId) },
            onFilterTypeSelected = { filterType -> viewModel.selectFilterType(filterType) },
            filterTypes = viewModel.filterTypes
        )
        
        viewModel.rankingNotice?.let { notice ->
            Text(
                text = notice,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
            )
        }
        
        viewModel.rankingProgress?.let { progress ->
            Text(
                text = progress,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp)
            )
        }
        
        viewModel.rankingAttribution?.let { attribution ->
            Text(
                text = attribution,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp)
            )
        }
        
        // Remove Column wrapper to use full screen space
        when {
            isLoading && series.isEmpty() -> {
                // Show modern loading animation when initial series are loading
                LoadingScreenSeries()
            }
            errorMessage != null && series.isEmpty() -> {
                ErrorScreenSeries(
                    errorMessage = errorMessage,
                    onRetry = { viewModel.retry() }
                )
            }
            else -> {
                SeriesGrid(
                    // Titles marked "Not for me" are hidden
                    series = series.filter { it.id !in viewModel.notForMeIds },
                    isLoading = isLoading,
                    isLoadingMore = isLoadingMore,
                    errorMessage = errorMessage,
                    onRetry = { viewModel.retry() },
                    onRefresh = { viewModel.refresh() },
                    onLoadMore = { viewModel.loadMoreSeries() },
                    navController = navController,
                    recommended = viewModel.recommendations,
                    likedGenres = viewModel.recommendationGenres,
                    onLongPress = { notForMe = it }
                )
            }
        }
    }
}

@Composable
fun LoadingScreenSeries() {
    val columns = DeviceUtils.getPosterColumns(LocalContext.current.resources)
    LazyVerticalGrid(
        columns = GridCells.Fixed(columns),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        userScrollEnabled = false
    ) {
        // The featured banner's place, then posters
        item(span = { GridItemSpan(maxLineSpan) }) {
            PosterPlaceholderBanner()
        }
        items(columns * 3) {
            PosterPlaceholder()
        }
    }
}

@Composable
fun ShimmerSeriesItem(
    shimmerColor: Color,
    shimmerColorShade: Color
) {
    val transition = rememberInfiniteTransition(label = "shimmer")
    val translateAnim by transition.animateFloat(
        initialValue = -1000f,
        targetValue = 1000f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1200)
        ), label = "shimmer_translate"
    )
    
    val brush = Brush.linearGradient(
        colors = listOf(
            shimmerColor,
            shimmerColorShade,
            shimmerColor,
            shimmerColorShade,
            shimmerColor
        ),
        start = Offset.Zero,
        end = Offset(x = translateAnim, y = translateAnim)
    )
    
    Card(
        modifier = Modifier
            .fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        elevation = CardDefaults.cardElevation(defaultElevation = 4.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp)
        ) {
            // Series poster shimmer
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(180.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(brush)
            )
            
            Spacer(modifier = Modifier.height(12.dp))
            
            // Title shimmer
            Box(
                modifier = Modifier
                    .fillMaxWidth(0.8f)
                    .height(20.dp)
                    .background(brush)
            )
            
            Spacer(modifier = Modifier.height(8.dp))
            
            // Year shimmer
            Box(
                modifier = Modifier
                    .width(60.dp)
                    .height(16.dp)
                    .background(brush)
            )
            
            Spacer(modifier = Modifier.height(8.dp))
            
            // Genres shimmer
            Box(
                modifier = Modifier
                    .fillMaxWidth(0.6f)
                    .height(16.dp)
                    .background(brush)
            )
            
            Spacer(modifier = Modifier.height(8.dp))
            
            // Rating shimmer
            Row(
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(16.dp)
                        .background(brush)
                )
                
                Spacer(modifier = Modifier.width(8.dp))
                
                Box(
                    modifier = Modifier
                        .width(40.dp)
                        .height(16.dp)
                        .background(brush)
                )
            }
        }
    }
}

@Composable
fun SeriesGrid(
    series: List<Series>,
    isLoading: Boolean,
    isLoadingMore: Boolean,
    errorMessage: String?,
    onRetry: () -> Unit,
    onRefresh: () -> Unit,
    onLoadMore: () -> Unit,
    navController: NavController? = null,
    // Suggested from the Seen history (with the watched title each is like), the best first
    recommended: List<Pair<Series, String?>> = emptyList(),
    likedGenres: List<String> = emptyList(),
    // A poster held down on (to mark it "Not for me")
    onLongPress: ((Series) -> Unit)? = null
) {
    val seriesList = series.toList()
    val context = LocalContext.current
    
    val columns = DeviceUtils.getPosterColumns(LocalContext.current.resources)
    val gridState = rememberLazyGridState()
    // The item the remote was on (kept while one is open), focused when the screen opens
    var focusedIndex by rememberSaveable { mutableStateOf(0) }
    val focusTarget = focusedIndex.coerceIn(0, (seriesList.size - 1).coerceAtLeast(0))
    val itemFocus = remember { FocusRequester() }
    // The featured banner and the Continue Watching row come before the posters
    val headerCount = 2
    FocusListOnOpen(gridState, itemFocus, focusTarget + headerCount, seriesList.isNotEmpty())
    val openItem: (Series) -> Unit = { item ->
        // Save to storage, then open its page
        StorageUtils.saveSeriesToFile(context, item)
        navController?.navigate("single_series/${item.id}")
    }
    LazyVerticalGrid(
        columns = GridCells.Fixed(columns),
        state = gridState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item(span = { GridItemSpan(maxLineSpan) }, contentType = "featured") {
            // The best suggestion for the user, else the top of the list
            val topPick = recommended.firstOrNull()
            (topPick?.first ?: seriesList.firstOrNull())?.let { featured ->
                FeaturedBanner(
                    title = featured.title,
                    coverUrl = featured.cover.ifBlank { featured.image },
                    year = featured.year,
                    genres = featured.genres.map { it.title },
                    onOpen = { openItem(featured) },
                    label = topPick?.let { pick ->
                        pick.second?.let { tr("Because you watched %s", it) } ?: tr("Top pick for you")
                    }
                )
            }
        }
        item(span = { GridItemSpan(maxLineSpan) }, contentType = "header") {
            Column {
                RecommendedRow(
                    titles = recommended.drop(1).map { (item, _) ->
                        SuggestedTitle(
                            key = "series:${item.id}",
                            title = item.title,
                            imageUrl = item.image,
                            year = item.year,
                            imdb = item.imdb,
                            onOpen = { openItem(item) },
                            onLongPress = onLongPress?.let { { it(item) } }
                        )
                    },
                    likedGenres = likedGenres
                )
                ContinueWatchingRow(type = "series", navController = navController)
                SectionTitle(
                    text = tr("All Series"),
                    modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 8.dp)
                )
            }
        }
        itemsIndexed(seriesList) { index, entry ->
            SeriesItem(
                modifier = Modifier
                    .then(if (index == focusTarget) Modifier.focusRequester(itemFocus) else Modifier)
                    .onFocusChanged { if (it.hasFocus) focusedIndex = index },
                series = entry,
                onClick = { openItem(entry) },
                onLongClick = onLongPress?.let { { it(entry) } }
            )
            
            // Load more when we're near the end of the list (asked again when a load ends, as a
            // ranked list shows while it loads)
            if (index >= seriesList.size - 3) {
                LaunchedEffect(seriesList.size, isLoading, isLoadingMore) {
                    onLoadMore()
                }
            }
        }
        
        if (isLoadingMore) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    contentAlignment = Alignment.Center
                ) {
                    ModernCircularProgressIndicatorSeries()
                }
            }
        }
        
        if (errorMessage != null) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                ErrorItemSeries(
                    errorMessage = errorMessage,
                    onRetry = onRetry
                )
            }
        }
    }
}

@Composable
fun ModernCircularProgressIndicatorSeries() {
    val transition = rememberInfiniteTransition(label = "progress")
    val progress by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(
                durationMillis = 1000,
                easing = FastOutSlowInEasing
            )
        ), label = "progress_anim"
    )
    
    // Add rotation animation for a more dynamic effect
    val rotation by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(
                durationMillis = 2000,
                easing = LinearEasing
            )
        ), label = "rotation_anim"
    )
    
    CircularProgressIndicator(
        progress = progress,
        modifier = Modifier
            .size(48.dp)
            .rotate(rotation), // Add rotation
        strokeWidth = 4.dp,
        trackColor = MaterialTheme.colorScheme.surfaceVariant,
        color = MaterialTheme.colorScheme.primary
    )
}

@Composable
fun SeriesItem(
    series: Series,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onLongClick: (() -> Unit)? = null
) {
    PosterCard(
        title = series.title,
        imageUrl = series.image,
        year = series.year,
        imdb = series.imdb,
        onClick = onClick,
        modifier = modifier,
        onLongClick = onLongClick
    )
}

@Composable
fun ErrorScreenSeries(
    errorMessage: String,
    onRetry: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = tr("Failed to load series"),
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(bottom = 8.dp)
        )
        
        Text(
            text = errorMessage,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 16.dp)
        )
        
        Button(
            onClick = onRetry,
            modifier = Modifier.padding(top = 8.dp)
        ) {
            Icon(
                imageVector = Icons.Default.Refresh,
                contentDescription = tr("Retry"),
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(tr("Retry"))
        }
    }
}

@Composable
fun ErrorItemSeries(
    errorMessage: String,
    onRetry: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        shape = RoundedCornerShape(12.dp),
        elevation = CardDefaults.cardElevation(defaultElevation = 4.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = tr("Failed to load more series"),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.padding(bottom = 8.dp)
            )
            
            Text(
                text = errorMessage,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.padding(bottom = 16.dp)
            )
            
            Button(
                onClick = onRetry,
                colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.onErrorContainer,
                    contentColor = MaterialTheme.colorScheme.errorContainer
                )
            ) {
                Icon(
                    imageVector = Icons.Default.Refresh,
                    contentDescription = tr("Retry"),
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(tr("Retry"))
            }
        }
    }
}