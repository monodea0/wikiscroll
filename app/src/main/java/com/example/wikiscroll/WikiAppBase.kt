package com.example.wikiscroll

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.provider.Settings
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs

private enum class AppTab(val title: String) {
    FEED("Feed"),
    SAVES("Saves"),
    SETTINGS("Settings")
}

private enum class ReactionState {
    NONE, LIKED, DISLIKED
}

private object WikiPalette {
    val Background = Color(0xFF141210)
    val Surface = Color(0xFF1E1B18)
    val Elevated = Color(0xFF27221E)
    val Accent = Color(0xFFF2C97D)
    val TextPrimary = Color(0xFFF3EFEA)
    val TextDimmed = Color(0xFF9C948A)
    val HighlightBg = Color(0xFF2D261E)
    val Divider = Color(0xFF2E2924)
    val ButtonInk = Color(0xFF1A1612)
}

private const val WARM_CACHE_TARGET = 15

@Composable
fun WikiAppBase() {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = WikiPalette.Accent,
            background = WikiPalette.Background,
            surface = WikiPalette.Surface,
            onPrimary = WikiPalette.ButtonInk,
            onBackground = WikiPalette.TextPrimary,
            onSurface = WikiPalette.TextPrimary
        )
    ) {
        WikiCalmCanvasScreen()
    }
}

@Composable
fun WikiCalmCanvasScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val repository = remember { WikiRepository() }
    val speechEngine = remember { AndroidTtsSpeechEngine(context) }
    val feedEngine = remember { CuriosityFeedEngine(context) }
    val downloadStore = remember { ArticleDiskStore(context, "offline_downloads") }
    val warmStore = remember { ArticleDiskStore(context, "warm_feed_cache") }
    val offlinePrefs = remember {
        context.applicationContext.getSharedPreferences("wikiscroll_offline_prefs", Context.MODE_PRIVATE)
    }

    DisposableEffect(Unit) {
        onDispose { speechEngine.shutdown() }
    }

    var currentTab by remember { mutableStateOf(AppTab.FEED) }
    var feedMode by remember { mutableStateOf(FeedMode.FUN_FACTS) }

    var currentArticle by remember { mutableStateOf<WikiArticle?>(null) }
    val seenUrls = remember { mutableStateListOf<String>() }
    val readOfflineUrls = remember {
        mutableStateListOf<String>().apply {
            addAll(offlinePrefs.getStringSet("read_offline_urls", emptySet()).orEmpty())
        }
    }
    val recentBadges = remember { mutableStateListOf<String>() }
    val recentConcepts = remember { mutableStateListOf<String>() }
    val warmPrefetchQueue = remember { mutableStateListOf<WikiArticle>() }
    var isLoading by remember { mutableStateOf(true) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var isOfflineBanner by remember { mutableStateOf(false) }

    var readingFullArticle by remember { mutableStateOf(false) }
    var autoScrollEnabled by remember { mutableStateOf(true) }
    var speechRate by remember { mutableFloatStateOf(1.15f) }
    var ttsExpanded by remember { mutableStateOf(false) }

    var reaction by remember { mutableStateOf(ReactionState.NONE) }
    val savedArticles = remember { mutableStateListOf<WikiArticle>() }
    val downloadedArticles = remember { mutableStateListOf<WikiArticle>() }

    var desiredBatchCount by remember {
        mutableIntStateOf(offlinePrefs.getInt("desired_batch_count", 15))
    }
    var maxDownloadCap by remember {
        mutableIntStateOf(offlinePrefs.getInt("max_download_cap", 50))
    }
    var isBatchDownloading by remember { mutableStateOf(false) }
    var batchProgressText by remember { mutableStateOf<String?>(null) }
    var engineTick by remember { mutableIntStateOf(0) }

    val activeSentenceIndex by speechEngine.activeSentenceIndex.collectAsState()
    val isSpeaking by speechEngine.isSpeaking.collectAsState()
    val isTtsReady by speechEngine.isReady.collectAsState()
    val voices by speechEngine.availableVoices.collectAsState()
    val selectedVoiceId by speechEngine.selectedVoiceId.collectAsState()

    val summaryScrollState = rememberScrollState()
    val fullArticleListState = rememberLazyListState()
    val isSummaryDragging by summaryScrollState.interactionSource.collectIsDraggedAsState()
    val isFullDragging by fullArticleListState.interactionSource.collectIsDraggedAsState()

    val density = LocalDensity.current
    val sideSwipeThresholdPx = with(density) { 105.dp.toPx() }
    var horizontalDragPx by remember { mutableFloatStateOf(0f) }
    var nextGateDragPx by remember { mutableFloatStateOf(0f) }

    val atSummaryBottom by remember {
        derivedStateOf {
            summaryScrollState.maxValue == 0 ||
                summaryScrollState.value >= summaryScrollState.maxValue - 12
        }
    }

    fun persistOfflinePrefs() {
        offlinePrefs.edit()
            .putInt("desired_batch_count", desiredBatchCount)
            .putInt("max_download_cap", maxDownloadCap)
            .putStringSet("read_offline_urls", readOfflineUrls.toSet())
            .apply()
    }

    fun recordHistory(article: WikiArticle, fromDownloads: Boolean) {
        if (article.sourceUrl !in seenUrls) {
            seenUrls.add(article.sourceUrl)
        }
        if (fromDownloads && article.sourceUrl !in readOfflineUrls) {
            readOfflineUrls.add(article.sourceUrl)
            persistOfflinePrefs()
        }
        recentBadges.add(article.sourceBadge)
        if (recentBadges.size > 8) recentBadges.removeAt(0)

        article.concepts.forEach { c ->
            recentConcepts.add(c)
            if (recentConcepts.size > 12) recentConcepts.removeAt(0)
        }
    }

    fun handleReaction(target: ReactionState, article: WikiArticle) {
        val previous = reaction
        val next = if (previous == target) ReactionState.NONE else target
        reaction = next

        val oldDelta = when (previous) {
            ReactionState.LIKED -> CuriosityFeedEngine.LIKE_WEIGHT
            ReactionState.DISLIKED -> CuriosityFeedEngine.DISLIKE_WEIGHT
            ReactionState.NONE -> 0.0
        }
        val newDelta = when (next) {
            ReactionState.LIKED -> CuriosityFeedEngine.LIKE_WEIGHT
            ReactionState.DISLIKED -> CuriosityFeedEngine.DISLIKE_WEIGHT
            ReactionState.NONE -> 0.0
        }
        val net = newDelta - oldDelta
        if (net != 0.0) {
            feedEngine.applySignal(article.concepts, net)
            engineTick++
        }
    }

    fun handleToggleSave(article: WikiArticle) {
        val exists = savedArticles.any { it.sourceUrl == article.sourceUrl }
        if (exists) {
            savedArticles.removeAll { it.sourceUrl == article.sourceUrl }
            feedEngine.applySignal(article.concepts, -CuriosityFeedEngine.SAVE_WEIGHT)
        } else {
            savedArticles.add(0, article)
            feedEngine.applySignal(article.concepts, CuriosityFeedEngine.SAVE_WEIGHT)
        }
        engineTick++
    }

    fun enforceDownloadCapIfNeeded() {
        if (downloadedArticles.size <= maxDownloadCap) return
        scope.launch {
            while (downloadedArticles.size > maxDownloadCap) {
                val overflow = downloadedArticles.removeAt(downloadedArticles.lastIndex)
                downloadStore.removeArticle(overflow.sourceUrl)
            }
        }
    }

    fun enrichInBackground(target: WikiArticle, updateCurrentIfMatch: Boolean = true) {
        if (target.isFullArticleLoaded) return
        scope.launch {
            repository.fetchFullArticle(target).onSuccess { enriched ->
                warmStore.saveArticle(enriched)
                if (updateCurrentIfMatch && currentArticle?.sourceUrl == enriched.sourceUrl) {
                    currentArticle = enriched
                }
                val idx = warmPrefetchQueue.indexOfFirst { it.sourceUrl == enriched.sourceUrl }
                if (idx >= 0) {
                    warmPrefetchQueue[idx] = enriched
                }
            }
        }
    }

    fun topUpWarmCache() {
        if (!NetworkMonitor.isOnline(context)) return
        val needed = WARM_CACHE_TARGET - warmPrefetchQueue.size
        if (needed <= 0) return

        scope.launch {
            val batchSize = needed.coerceAtMost(5)
            val jobs = (1..batchSize).map {
                async {
                    val excluded = buildSet {
                        currentArticle?.sourceUrl?.let { add(it) }
                        addAll(seenUrls)
                        warmPrefetchQueue.forEach { add(it.sourceUrl) }
                        downloadedArticles.forEach { add(it.sourceUrl) }
                    }
                    repository.fetchNextArticleForMode(
                        mode = feedMode,
                        feedEngine = feedEngine,
                        excludedUrls = excluded,
                        recentBadges = recentBadges.toList(),
                        recentConcepts = recentConcepts.toList()
                    ).getOrNull()
                }
            }

            val fetchedItems = jobs.awaitAll().filterNotNull()
            for (nextItem in fetchedItems) {
                if (warmPrefetchQueue.size < WARM_CACHE_TARGET &&
                    warmPrefetchQueue.none { it.sourceUrl == nextItem.sourceUrl }
                ) {
                    warmPrefetchQueue.add(nextItem)
                    warmStore.saveArticle(nextItem)
                    enrichInBackground(nextItem, updateCurrentIfMatch = false)
                }
            }

            if (warmPrefetchQueue.size < WARM_CACHE_TARGET && fetchedItems.isNotEmpty()) {
                topUpWarmCache()
            }
        }
    }

    fun reconcileReadDownloadsWhenOnline() {
        if (!NetworkMonitor.isOnline(context) || readOfflineUrls.isEmpty() || isBatchDownloading) return
        val toDiscard = downloadedArticles.filter { it.sourceUrl in readOfflineUrls }
        if (toDiscard.isEmpty()) {
            readOfflineUrls.clear()
            persistOfflinePrefs()
            return
        }

        val replaceCount = toDiscard.size
        scope.launch {
            isBatchDownloading = true
            batchProgressText = "Refilling $replaceCount..."
            try {
                for (item in toDiscard) {
                    downloadedArticles.removeAll { it.sourceUrl == item.sourceUrl }
                    downloadStore.removeArticle(item.sourceUrl)
                }
                readOfflineUrls.clear()
                persistOfflinePrefs()

                var refilled = 0
                var attempts = 0
                while (NetworkMonitor.isOnline(context) &&
                    refilled < replaceCount &&
                    downloadedArticles.size < maxDownloadCap &&
                    attempts < replaceCount * 5
                ) {
                    attempts++
                    val excluded = buildSet {
                        currentArticle?.sourceUrl?.let { add(it) }
                        addAll(seenUrls)
                        downloadedArticles.forEach { add(it.sourceUrl) }
                    }
                    repository.fetchNextArticleForMode(
                        mode = feedMode,
                        feedEngine = feedEngine,
                        excludedUrls = excluded,
                        recentBadges = recentBadges.toList(),
                        recentConcepts = recentConcepts.toList()
                    ).onSuccess { fresh ->
                        val full = repository.fetchFullArticle(fresh).getOrElse { fresh }
                            .copy(isDownloaded = true)
                        if (downloadedArticles.none { it.sourceUrl == full.sourceUrl }) {
                            downloadStore.saveArticle(full)
                            downloadedArticles.add(0, full)
                            refilled++
                            batchProgressText = "$refilled/$replaceCount"
                        }
                    }
                }
            } finally {
                isBatchDownloading = false
                batchProgressText = null
            }
        }
    }

    fun activateArticle(
        next: WikiArticle,
        autoPlay: Boolean = true,
        fromDownloads: Boolean = false
    ) {
        speechEngine.pauseOrStop()
        recordHistory(next, fromDownloads = fromDownloads)
        currentArticle = next
        isOfflineBanner = fromDownloads || !NetworkMonitor.isOnline(context)
        readingFullArticle = false
        reaction = ReactionState.NONE
        autoScrollEnabled = true
        horizontalDragPx = 0f
        nextGateDragPx = 0f
        isLoading = false
        errorMessage = null

        scope.launch {
            summaryScrollState.scrollTo(0)
            fullArticleListState.scrollToItem(0)
            if (!fromDownloads) {
                warmStore.removeArticle(next.sourceUrl)
            }
        }

        if (NetworkMonitor.isOnline(context)) {
            reconcileReadDownloadsWhenOnline()
            if (!next.isFullArticleLoaded) {
                enrichInBackground(next, updateCurrentIfMatch = true)
            }
            topUpWarmCache()
        }

        if (autoPlay && isTtsReady) {
            speechEngine.speakFrom(next.summarySentences, 0)
        }
    }

    fun advanceToNextArticle(autoPlay: Boolean = true) {
        scope.launch {
            speechEngine.pauseOrStop()
            horizontalDragPx = 0f
            nextGateDragPx = 0f
            readingFullArticle = false

            while (warmPrefetchQueue.isNotEmpty() && warmPrefetchQueue.first().sourceUrl in seenUrls) {
                val stale = warmPrefetchQueue.removeAt(0)
                warmStore.removeArticle(stale.sourceUrl)
            }

            if (warmPrefetchQueue.isNotEmpty()) {
                val next = warmPrefetchQueue.removeAt(0)
                activateArticle(next, autoPlay = autoPlay, fromDownloads = false)
                topUpWarmCache()
            } else {
                isLoading = true
                errorMessage = null
                val excluded = buildSet {
                    currentArticle?.sourceUrl?.let { add(it) }
                    addAll(seenUrls)
                    downloadedArticles.forEach { add(it.sourceUrl) }
                }
                repository.fetchNextArticleForMode(
                    mode = feedMode,
                    feedEngine = feedEngine,
                    excludedUrls = excluded,
                    recentBadges = recentBadges.toList(),
                    recentConcepts = recentConcepts.toList()
                )
                    .onSuccess { fetched -> activateArticle(fetched, autoPlay = autoPlay, fromDownloads = false) }
                    .onFailure { err ->
                        isLoading = false
                        errorMessage = err.message ?: "Offline — open Saves to read your downloaded articles."
                    }
            }
        }
    }

    fun skipToEndOfCurrentView() {
        if (currentArticle == null) return
        speechEngine.pauseOrStop()
        autoScrollEnabled = false
        scope.launch {
            if (!readingFullArticle) {
                if (summaryScrollState.maxValue > 0) {
                    summaryScrollState.animateScrollTo(summaryScrollState.maxValue)
                }
            } else {
                val lastIdx = (fullArticleListState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
                if (lastIdx > 0) {
                    fullArticleListState.animateScrollToItem(lastIdx)
                }
            }
        }
    }

    fun backToSummary() {
        val active = currentArticle ?: return
        speechEngine.pauseOrStop()
        readingFullArticle = false
        autoScrollEnabled = true
        horizontalDragPx = 0f
        nextGateDragPx = 0f
        scope.launch {
            summaryScrollState.scrollTo(0)
            if (isTtsReady && active.summarySentences.isNotEmpty()) {
                speechEngine.speakFrom(active.summarySentences, 0)
            }
        }
    }

    fun toggleFullArticleView() {
        if (readingFullArticle) {
            backToSummary()
        } else {
            openFullArticle()
        }
    }

    fun openFullArticle() {
        val active = currentArticle ?: return
        speechEngine.pauseOrStop()
        readingFullArticle = true
        autoScrollEnabled = true
        horizontalDragPx = 0f
        nextGateDragPx = 0f

        scope.launch {
            fullArticleListState.scrollToItem(0)
            val readyArticle = if (active.isFullArticleLoaded || !NetworkMonitor.isOnline(context)) {
                active
            } else {
                repository.fetchFullArticle(active).getOrElse { active }.also {
                    currentArticle = it
                }
            }
            if (isTtsReady && readyArticle.allBodySentences.isNotEmpty()) {
                speechEngine.speakFrom(readyArticle.allBodySentences, 0)
            }
        }
    }

    fun toggleDownloadArticle(target: WikiArticle) {
        scope.launch {
            val existingIdx = downloadedArticles.indexOfFirst { it.sourceUrl == target.sourceUrl }
            if (existingIdx >= 0) {
                downloadedArticles.removeAt(existingIdx)
                downloadStore.removeArticle(target.sourceUrl)
                readOfflineUrls.remove(target.sourceUrl)
                persistOfflinePrefs()
                if (currentArticle?.sourceUrl == target.sourceUrl) {
                    currentArticle = currentArticle?.copy(isDownloaded = false)
                }
            } else {
                val fullReady = if (target.isFullArticleLoaded || !NetworkMonitor.isOnline(context)) {
                    target
                } else {
                    repository.fetchFullArticle(target).getOrElse { target }
                }.copy(isDownloaded = true)

                downloadStore.saveArticle(fullReady)
                downloadedArticles.add(0, fullReady)
                enforceDownloadCapIfNeeded()
                if (currentArticle?.sourceUrl == fullReady.sourceUrl) {
                    currentArticle = fullReady
                }
            }
        }
    }

    fun batchDownloadUnseen(requestedCount: Int) {
        if (isBatchDownloading) return
        if (requestedCount > maxDownloadCap) {
            maxDownloadCap = requestedCount
            persistOfflinePrefs()
        }

        scope.launch {
            isBatchDownloading = true
            batchProgressText = "0/$requestedCount"
            try {
                if (NetworkMonitor.isOnline(context) && readOfflineUrls.isNotEmpty()) {
                    val toDiscard = downloadedArticles.filter { it.sourceUrl in readOfflineUrls }
                    for (item in toDiscard) {
                        downloadedArticles.removeAll { it.sourceUrl == item.sourceUrl }
                        downloadStore.removeArticle(item.sourceUrl)
                    }
                    readOfflineUrls.clear()
                    persistOfflinePrefs()
                }

                var added = 0
                var attempts = 0
                val maxAttempts = requestedCount * 6

                while (NetworkMonitor.isOnline(context) &&
                    added < requestedCount &&
                    downloadedArticles.size < maxDownloadCap &&
                    attempts < maxAttempts
                ) {
                    attempts++
                    val excluded = buildSet {
                        currentArticle?.sourceUrl?.let { add(it) }
                        addAll(seenUrls)
                        warmPrefetchQueue.forEach { add(it.sourceUrl) }
                        downloadedArticles.forEach { add(it.sourceUrl) }
                    }
                    repository.fetchNextArticleForMode(
                        mode = feedMode,
                        feedEngine = feedEngine,
                        excludedUrls = excluded,
                        recentBadges = recentBadges.toList(),
                        recentConcepts = recentConcepts.toList()
                    ).onSuccess { fetched ->
                        val full = repository.fetchFullArticle(fetched).getOrElse { fetched }
                            .copy(isDownloaded = true)
                        if (downloadedArticles.none { it.sourceUrl == full.sourceUrl }) {
                            downloadStore.saveArticle(full)
                            downloadedArticles.add(0, full)
                            added++
                            batchProgressText = "$added/$requestedCount"
                        }
                    }
                }
                enforceDownloadCapIfNeeded()
            } finally {
                isBatchDownloading = false
                batchProgressText = null
            }
        }
    }

    val scrollToNextConnection = remember(atSummaryBottom) {
        object : NestedScrollConnection {
            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                if (atSummaryBottom && available.y < -250f) {
                    advanceToNextArticle(autoPlay = true)
                }
                return Velocity.Zero
            }
        }
    }

    LaunchedEffect(Unit) {
        val persistedDownloads = downloadStore.loadAllArticles()
        if (persistedDownloads.isNotEmpty()) {
            downloadedArticles.clear()
            downloadedArticles.addAll(persistedDownloads)
        }

        val persistedWarm = warmStore.loadAllArticles()
        if (persistedWarm.isNotEmpty()) {
            warmPrefetchQueue.clear()
            warmPrefetchQueue.addAll(persistedWarm.take(WARM_CACHE_TARGET))
            val firstWarm = warmPrefetchQueue.removeAt(0)
            activateArticle(firstWarm, autoPlay = isTtsReady, fromDownloads = false)
            topUpWarmCache()
        } else if (currentArticle == null) {
            advanceToNextArticle(autoPlay = isTtsReady)
        }
    }

    LaunchedEffect(isTtsReady) {
        if (isTtsReady && currentArticle != null && !isSpeaking && !readingFullArticle) {
            currentArticle?.let { speechEngine.speakFrom(it.summarySentences, 0) }
        }
    }

    LaunchedEffect(isSummaryDragging, isFullDragging) {
        if ((isSummaryDragging || isFullDragging) && autoScrollEnabled) {
            autoScrollEnabled = false
        }
    }

    LaunchedEffect(activeSentenceIndex, autoScrollEnabled, readingFullArticle) {
        if (readingFullArticle && autoScrollEnabled && activeSentenceIndex >= 0) {
            fullArticleListState.animateScrollToItem(
                index = (activeSentenceIndex + 1).coerceAtLeast(0),
                scrollOffset = -180
            )
        }
    }

    fun togglePlayPause() {
        val active = currentArticle ?: return
        if (isSpeaking) {
            speechEngine.pauseOrStop()
        } else {
            val pool = if (readingFullArticle && active.allBodySentences.isNotEmpty()) {
                active.allBodySentences
            } else {
                active.summarySentences
            }
            val resumeFrom = activeSentenceIndex.coerceIn(0, (pool.lastIndex).coerceAtLeast(0))
            autoScrollEnabled = true
            speechEngine.speakFrom(pool, resumeFrom)
        }
    }

    fun cycleSpeed() {
        speechRate = when {
            speechRate < 1.1f -> 1.15f
            speechRate < 1.3f -> 1.35f
            speechRate < 1.55f -> 1.6f
            else -> 1.0f
        }
        speechEngine.setSpeechRate(speechRate)
    }

    Scaffold(
        containerColor = WikiPalette.Background,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            if (currentTab != AppTab.FEED) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .padding(start = 22.dp, end = 16.dp, top = 12.dp, bottom = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = currentTab.title,
                        color = WikiPalette.TextPrimary,
                        fontFamily = FontFamily.Serif,
                        fontSize = 26.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    ) { innerPadding ->
        val tabModifier = if (currentTab == AppTab.FEED) {
            Modifier.fillMaxSize()
        } else {
            Modifier
                .fillMaxSize()
                .padding(innerPadding)
        }

        Box(modifier = tabModifier) {
            when (currentTab) {
                AppTab.FEED -> {
                    when {
                        isLoading -> {
                            CircularProgressIndicator(
                                color = WikiPalette.Accent,
                                modifier = Modifier.align(Alignment.Center)
                            )
                        }

                        errorMessage != null -> {
                            Column(
                                modifier = Modifier
                                    .align(Alignment.Center)
                                    .padding(24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Text(errorMessage!!, color = WikiPalette.TextPrimary)
                                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Button(onClick = { advanceToNextArticle(autoPlay = true) }) {
                                        Text("Retry")
                                    }
                                    if (downloadedArticles.isNotEmpty()) {
                                        FilledTonalButton(onClick = { currentTab = AppTab.SAVES }) {
                                            Text("Open Downloads (${downloadedArticles.size})")
                                        }
                                    }
                                }
                            }
                        }

                        currentArticle != null -> {
                            val article = currentArticle!!
                            val isSaved = savedArticles.any { it.sourceUrl == article.sourceUrl }
                            val isDownloaded = downloadedArticles.any { it.sourceUrl == article.sourceUrl }

                            if (!readingFullArticle) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .pointerInput(article.sourceUrl, readingFullArticle) {
                                            detectHorizontalDragGestures(
                                                onDragStart = { horizontalDragPx = 0f },
                                                onDragCancel = { horizontalDragPx = 0f },
                                                onDragEnd = {
                                                    if (abs(horizontalDragPx) >= sideSwipeThresholdPx) {
                                                        toggleFullArticleView()
                                                    }
                                                    horizontalDragPx = 0f
                                                },
                                                onHorizontalDrag = { _, dragAmount ->
                                                    horizontalDragPx += dragAmount
                                                }
                                            )
                                        }
                                        .nestedScroll(scrollToNextConnection)
                                        .verticalScroll(summaryScrollState)
                                        .padding(bottom = 160.dp),
                                    verticalArrangement = Arrangement.spacedBy(14.dp)
                                ) {
                                    StatusBarEdgeCanvas(
                                        bitmap = article.canvasBitmap,
                                        title = article.title,
                                        feedMode = feedMode,
                                        isFullArticle = false,
                                        onToggleMode = {
                                            feedMode = if (feedMode == FeedMode.FUN_FACTS) {
                                                FeedMode.TRUE_RANDOM
                                            } else {
                                                FeedMode.FUN_FACTS
                                            }
                                            warmPrefetchQueue.clear()
                                            scope.launch { warmStore.clearAll() }
                                            advanceToNextArticle(autoPlay = true)
                                        },
                                        isSpeaking = isSpeaking,
                                        ttsExpanded = ttsExpanded,
                                        onToggleTtsExpand = { ttsExpanded = !ttsExpanded },
                                        onTogglePlayPause = { togglePlayPause() }
                                    )

                                    Column(
                                        modifier = Modifier.padding(horizontal = 22.dp),
                                        verticalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        Row(
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Surface(
                                                color = WikiPalette.HighlightBg,
                                                shape = RoundedCornerShape(8.dp)
                                            ) {
                                                Text(
                                                    text = article.sourceBadge,
                                                    color = WikiPalette.Accent,
                                                    fontSize = 10.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    letterSpacing = 1.2.sp,
                                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                                )
                                            }
                                            if (isOfflineBanner) {
                                                Text(
                                                    text = if (isDownloaded) "OFFLINE DOWNLOAD" else "CACHED",
                                                    color = WikiPalette.Accent,
                                                    fontSize = 10.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    letterSpacing = 1.2.sp
                                                )
                                            }
                                        }

                                        Text(
                                            text = article.title,
                                            color = WikiPalette.TextPrimary,
                                            fontFamily = FontFamily.Serif,
                                            fontSize = 28.sp,
                                            lineHeight = 34.sp,
                                            fontWeight = FontWeight.Bold
                                        )

                                        if (article.description.isNotBlank()) {
                                            Text(
                                                text = article.description,
                                                color = WikiPalette.TextDimmed,
                                                fontSize = 14.sp
                                            )
                                        }

                                        Row(
                                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            modifier = Modifier.padding(top = 2.dp)
                                        ) {
                                            IconOnlyActionButton(
                                                icon = Icons.Rounded.ThumbUp,
                                                contentDescription = "Like",
                                                active = reaction == ReactionState.LIKED,
                                                onClick = { handleReaction(ReactionState.LIKED, article) }
                                            )

                                            IconOnlyActionButton(
                                                icon = Icons.Rounded.ThumbDown,
                                                contentDescription = "Dislike",
                                                active = reaction == ReactionState.DISLIKED,
                                                onClick = { handleReaction(ReactionState.DISLIKED, article) }
                                            )

                                            IconOnlyActionButton(
                                                icon = if (isSaved) Icons.Rounded.Bookmark else Icons.Rounded.BookmarkBorder,
                                                contentDescription = "Save",
                                                active = isSaved,
                                                onClick = { handleToggleSave(article) }
                                            )

                                            IconOnlyActionButton(
                                                icon = if (isDownloaded) Icons.Rounded.DownloadDone else Icons.Rounded.Download,
                                                contentDescription = "Download",
                                                active = isDownloaded,
                                                onClick = { toggleDownloadArticle(article) }
                                            )

                                            IconOnlyActionButton(
                                                icon = Icons.Rounded.FastForward,
                                                contentDescription = "Skip to end",
                                                active = false,
                                                onClick = { skipToEndOfCurrentView() }
                                            )
                                        }
                                    }

                                    HorizontalDivider(
                                        color = WikiPalette.Divider,
                                        modifier = Modifier.padding(horizontal = 22.dp)
                                    )

                                    Column(
                                        modifier = Modifier.padding(horizontal = 22.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        article.summarySentences.forEachIndexed { idx, sentence ->
                                            SentenceRow(
                                                sentence = sentence,
                                                isCurrent = activeSentenceIndex == idx,
                                                isPast = activeSentenceIndex >= 0 && idx < activeSentenceIndex,
                                                onClick = {
                                                    speechEngine.speakFrom(article.summarySentences, idx)
                                                }
                                            )
                                        }
                                    }

                                    Surface(
                                        color = if (nextGateDragPx > 60f) WikiPalette.HighlightBg else WikiPalette.Surface,
                                        shape = RoundedCornerShape(18.dp),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 22.dp)
                                            .padding(top = 8.dp)
                                            .clip(RoundedCornerShape(18.dp))
                                            .pointerInput(article.sourceUrl) {
                                                detectVerticalDragGestures(
                                                    onDragStart = { nextGateDragPx = 0f },
                                                    onDragCancel = { nextGateDragPx = 0f },
                                                    onDragEnd = {
                                                        if (nextGateDragPx > 60f) {
                                                            advanceToNextArticle(autoPlay = true)
                                                        }
                                                        nextGateDragPx = 0f
                                                    },
                                                    onVerticalDrag = { _, dragAmount ->
                                                        if (dragAmount < 0f) {
                                                            nextGateDragPx += (-dragAmount)
                                                        }
                                                    }
                                                )
                                            }
                                            .clickable { advanceToNextArticle(autoPlay = true) }
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 16.dp, vertical = 14.dp),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = "Next Article",
                                                    color = WikiPalette.Accent,
                                                    fontSize = 14.sp,
                                                    fontWeight = FontWeight.SemiBold
                                                )
                                                Text(
                                                    text = "Tap, scroll past end, or swipe sideways for full article",
                                                    color = WikiPalette.TextDimmed,
                                                    fontSize = 12.sp
                                                )
                                            }
                                            Icon(
                                                imageVector = Icons.Rounded.ArrowForward,
                                                contentDescription = "Next Article",
                                                tint = WikiPalette.Accent,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }
                                    }
                                }
                            } else {
                                val flatBody = article.allBodySentences
                                LazyColumn(
                                    state = fullArticleListState,
                                    contentPadding = PaddingValues(bottom = 160.dp),
                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .pointerInput(article.sourceUrl, readingFullArticle) {
                                            detectHorizontalDragGestures(
                                                onDragStart = { horizontalDragPx = 0f },
                                                onDragCancel = { horizontalDragPx = 0f },
                                                onDragEnd = {
                                                    if (abs(horizontalDragPx) >= sideSwipeThresholdPx) {
                                                        toggleFullArticleView()
                                                    }
                                                    horizontalDragPx = 0f
                                                },
                                                onHorizontalDrag = { _, dragAmount ->
                                                    horizontalDragPx += dragAmount
                                                }
                                            )
                                        }
                                ) {
                                    item(key = "full_header") {
                                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                            StatusBarEdgeCanvas(
                                                bitmap = article.canvasBitmap,
                                                title = article.title,
                                                feedMode = feedMode,
                                                isFullArticle = true,
                                                onToggleMode = { backToSummary() },
                                                isSpeaking = isSpeaking,
                                                ttsExpanded = ttsExpanded,
                                                onToggleTtsExpand = { ttsExpanded = !ttsExpanded },
                                                onTogglePlayPause = { togglePlayPause() }
                                            )
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 22.dp),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Text(
                                                    text = article.title,
                                                    color = WikiPalette.TextPrimary,
                                                    fontFamily = FontFamily.Serif,
                                                    fontSize = 30.sp,
                                                    lineHeight = 36.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    modifier = Modifier.weight(1f)
                                                )
                                                IconOnlyActionButton(
                                                    icon = Icons.Rounded.FastForward,
                                                    contentDescription = "Skip to end",
                                                    active = false,
                                                    onClick = { skipToEndOfCurrentView() }
                                                )
                                            }
                                            HorizontalDivider(
                                                color = WikiPalette.Divider,
                                                modifier = Modifier.padding(horizontal = 22.dp)
                                            )
                                        }
                                    }

                                    var runningSentenceOffset = 0
                                    article.fullSections.forEach { section ->
                                        item(key = "heading_${section.heading}_$runningSentenceOffset") {
                                            Text(
                                                text = section.heading.uppercase(),
                                                color = WikiPalette.Accent,
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.Bold,
                                                letterSpacing = 1.4.sp,
                                                modifier = Modifier.padding(
                                                    start = 22.dp,
                                                    end = 22.dp,
                                                    top = 12.dp,
                                                    bottom = 2.dp
                                                )
                                            )
                                        }
                                        itemsIndexed(section.sentences) { localIdx, sentence ->
                                            val globalIdx = runningSentenceOffset + localIdx
                                            SentenceRow(
                                                sentence = sentence,
                                                isCurrent = activeSentenceIndex == globalIdx,
                                                isPast = activeSentenceIndex >= 0 && globalIdx < activeSentenceIndex,
                                                onClick = {
                                                    autoScrollEnabled = true
                                                    speechEngine.speakFrom(flatBody, globalIdx)
                                                },
                                                modifier = Modifier.padding(horizontal = 22.dp)
                                            )
                                        }
                                        runningSentenceOffset += section.sentences.size
                                    }
                                }
                            }

                            AnimatedVisibility(
                                visible = ttsExpanded,
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .statusBarsPadding()
                                    .padding(top = 56.dp, end = 16.dp)
                            ) {
                                Surface(
                                    color = WikiPalette.Elevated,
                                    shape = RoundedCornerShape(22.dp),
                                    tonalElevation = 10.dp,
                                    modifier = Modifier.widthIn(min = 210.dp, max = 280.dp)
                                ) {
                                    Column(
                                        modifier = Modifier.padding(14.dp),
                                        verticalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                text = "TTS Voice & Speed",
                                                color = WikiPalette.Accent,
                                                fontWeight = FontWeight.SemiBold,
                                                fontSize = 13.sp
                                            )
                                            TextButton(
                                                onClick = { cycleSpeed() },
                                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Rounded.Speed,
                                                    contentDescription = null,
                                                    tint = WikiPalette.Accent,
                                                    modifier = Modifier.size(16.dp)
                                                )
                                                Spacer(Modifier.width(4.dp))
                                                Text(
                                                    text = "${String.format(Locale.US, "%.2f", speechRate).trimEnd('0').trimEnd('.')}x",
                                                    color = WikiPalette.TextPrimary
                                                )
                                            }
                                        }

                                        voices.take(5).forEach { voice ->
                                            val isSelected = voice.id == selectedVoiceId
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .clip(RoundedCornerShape(12.dp))
                                                    .background(
                                                        if (isSelected) WikiPalette.HighlightBg
                                                        else Color.Transparent
                                                    )
                                                    .clickable { speechEngine.setVoice(voice.id) }
                                                    .padding(horizontal = 10.dp, vertical = 7.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                                            ) {
                                                Icon(
                                                    imageVector = if (voice.isSystemDefault) {
                                                        Icons.Rounded.PhoneAndroid
                                                    } else {
                                                        Icons.Rounded.RecordVoiceOver
                                                    },
                                                    contentDescription = null,
                                                    tint = if (isSelected) WikiPalette.Accent else WikiPalette.TextDimmed,
                                                    modifier = Modifier.size(16.dp)
                                                )
                                                Text(
                                                    text = voice.label,
                                                    color = if (isSelected) WikiPalette.Accent else WikiPalette.TextPrimary,
                                                    fontSize = 13.sp,
                                                    maxLines = 1
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                AppTab.SAVES -> {
                    LazyColumn(
                        contentPadding = PaddingValues(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 150.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        item(key = "downloads_panel") {
                            Surface(
                                color = WikiPalette.Surface,
                                shape = RoundedCornerShape(20.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(
                                    modifier = Modifier.padding(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = "OFFLINE DOWNLOADS (${downloadedArticles.size}/$maxDownloadCap)",
                                            color = WikiPalette.Accent,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold,
                                            letterSpacing = 1.4.sp
                                        )

                                        FilledTonalButton(
                                            onClick = { batchDownloadUnseen(desiredBatchCount) },
                                            enabled = !isBatchDownloading,
                                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                                        ) {
                                            Text(
                                                text = if (isBatchDownloading) {
                                                    batchProgressText ?: "Downloading..."
                                                } else {
                                                    "Download $desiredBatchCount"
                                                },
                                                fontSize = 12.sp
                                            )
                                        }
                                    }

                                    Text(
                                        text = "Dedicated offline shelf (separate from your feed). Items you read offline stay until you reconnect, then auto-discard & refill.",
                                        color = WikiPalette.TextDimmed,
                                        fontSize = 12.sp
                                    )

                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        OutlinedIconButton(
                                            onClick = {
                                                desiredBatchCount = (desiredBatchCount - 1).coerceAtLeast(1)
                                                persistOfflinePrefs()
                                            },
                                            modifier = Modifier.size(34.dp)
                                        ) {
                                            Icon(Icons.Rounded.Remove, contentDescription = "Decrease count", modifier = Modifier.size(16.dp))
                                        }
                                        Text(
                                            text = "$desiredBatchCount articles",
                                            color = WikiPalette.TextPrimary,
                                            fontWeight = FontWeight.SemiBold,
                                            fontSize = 14.sp
                                        )
                                        OutlinedIconButton(
                                            onClick = {
                                                desiredBatchCount = (desiredBatchCount + 1).coerceAtMost(200)
                                                if (desiredBatchCount > maxDownloadCap) maxDownloadCap = desiredBatchCount
                                                persistOfflinePrefs()
                                            },
                                            modifier = Modifier.size(34.dp)
                                        ) {
                                            Icon(Icons.Rounded.Add, contentDescription = "Increase count", modifier = Modifier.size(16.dp))
                                        }
                                    }

                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        listOf(10, 25, 50, 100).forEach { quick ->
                                            FilterChip(
                                                selected = desiredBatchCount == quick,
                                                onClick = {
                                                    desiredBatchCount = quick
                                                    if (quick > maxDownloadCap) maxDownloadCap = quick
                                                    persistOfflinePrefs()
                                                },
                                                label = { Text("$quick", fontSize = 12.sp) }
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        if (downloadedArticles.isEmpty()) {
                            item(key = "empty_downloads") {
                                Text(
                                    text = "No offline downloads yet. Choose any number above and tap Download.",
                                    color = WikiPalette.TextDimmed,
                                    fontSize = 14.sp
                                )
                            }
                        } else {
                            itemsIndexed(downloadedArticles, key = { _, it -> "dl_${it.sourceUrl}" }) { _, item ->
                                val isRead = item.sourceUrl in readOfflineUrls
                                ShelfArticleCard(
                                    article = item,
                                    badge = if (isRead) "READ · AUTO-REPLACES WHEN ONLINE" else "OFFLINE READY",
                                    onOpen = {
                                        currentTab = AppTab.FEED
                                        activateArticle(item, autoPlay = true, fromDownloads = true)
                                    },
                                    onRemove = { toggleDownloadArticle(item) }
                                )
                            }
                        }

                        item(key = "saved_header") {
                            Text(
                                text = "SAVED (${savedArticles.size})",
                                color = WikiPalette.Accent,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 1.4.sp,
                                modifier = Modifier.padding(top = 12.dp)
                            )
                        }
                        if (savedArticles.isEmpty()) {
                            item(key = "empty_saved") {
                                Text("No saved articles yet.", color = WikiPalette.TextDimmed)
                            }
                        } else {
                            itemsIndexed(savedArticles, key = { _, it -> "sv_${it.sourceUrl}" }) { _, item ->
                                ShelfArticleCard(
                                    article = item,
                                    badge = null,
                                    onOpen = {
                                        currentTab = AppTab.FEED
                                        activateArticle(item, autoPlay = true, fromDownloads = false)
                                    },
                                    onRemove = { handleToggleSave(item) }
                                )
                            }
                        }
                    }
                }

                AppTab.SETTINGS -> {
                    val topConcepts = remember(currentTab, engineTick) {
                        feedEngine.topRankedConcepts(7)
                    }
                    LazyColumn(
                        contentPadding = PaddingValues(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 150.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        item(key = "download_limit_card") {
                            Surface(
                                color = WikiPalette.Surface,
                                shape = RoundedCornerShape(18.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(
                                    modifier = Modifier.padding(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text(
                                        text = "Offline Storage Limit ($maxDownloadCap articles)",
                                        color = WikiPalette.TextPrimary,
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 16.sp
                                    )
                                    Text(
                                        text = "Downloads stay permanently on disk until they exceed this limit or get replaced after reading when online.",
                                        color = WikiPalette.TextDimmed,
                                        fontSize = 13.sp
                                    )
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        OutlinedIconButton(
                                            onClick = {
                                                maxDownloadCap = (maxDownloadCap - 5).coerceAtLeast(5)
                                                if (desiredBatchCount > maxDownloadCap) desiredBatchCount = maxDownloadCap
                                                persistOfflinePrefs()
                                                enforceDownloadCapIfNeeded()
                                            },
                                            modifier = Modifier.size(34.dp)
                                        ) {
                                            Icon(Icons.Rounded.Remove, contentDescription = "Decrease cap", modifier = Modifier.size(16.dp))
                                        }
                                        Text(
                                            text = "Cap: $maxDownloadCap",
                                            color = WikiPalette.TextPrimary,
                                            fontWeight = FontWeight.SemiBold,
                                            fontSize = 14.sp
                                        )
                                        OutlinedIconButton(
                                            onClick = {
                                                maxDownloadCap = (maxDownloadCap + 5).coerceAtMost(250)
                                                persistOfflinePrefs()
                                            },
                                            modifier = Modifier.size(34.dp)
                                        ) {
                                            Icon(Icons.Rounded.Add, contentDescription = "Increase cap", modifier = Modifier.size(16.dp))
                                        }
                                    }
                                }
                            }
                        }

                        item(key = "warm_cache_card") {
                            Surface(
                                color = WikiPalette.Surface,
                                shape = RoundedCornerShape(18.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(
                                    modifier = Modifier.padding(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text(
                                        text = "Persistent Warm Cache (${warmPrefetchQueue.size}/$WARM_CACHE_TARGET ready)",
                                        color = WikiPalette.TextPrimary,
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 16.sp
                                    )
                                    Text(
                                        text = "Keeps up to 15 articles pre-loaded on disk across restarts so the feed opens instantly without API waits.",
                                        color = WikiPalette.TextDimmed,
                                        fontSize = 13.sp
                                    )
                                    OutlinedButton(
                                        onClick = {
                                            scope.launch {
                                                warmStore.clearAll()
                                                warmPrefetchQueue.clear()
                                                topUpWarmCache()
                                            }
                                        }
                                    ) {
                                        Text("Clear & Refill Warm Cache")
                                    }
                                }
                            }
                        }

                        item(key = "engine_card") {
                            Surface(
                                color = WikiPalette.Surface,
                                shape = RoundedCornerShape(18.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(
                                    modifier = Modifier.padding(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text(
                                        text = "Curiosity Feed Engine",
                                        color = WikiPalette.TextPrimary,
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 16.sp
                                    )
                                    Text(
                                        text = if (topConcepts.isEmpty()) {
                                            "No concept signals yet. Like, dislike, or save articles to shape your feed."
                                        } else {
                                            topConcepts.joinToString(" · ") { (concept, w) ->
                                                val sign = if (w >= 0) "+" else ""
                                                "$concept ($sign${String.format(Locale.US, "%.1f", w)})"
                                            }
                                        },
                                        color = WikiPalette.TextPrimary,
                                        fontSize = 13.sp
                                    )
                                    OutlinedButton(
                                        onClick = {
                                            feedEngine.clearAll()
                                            engineTick++
                                        }
                                    ) {
                                        Text("Reset Concept Engine")
                                    }
                                }
                            }
                        }

                        item(key = "tts_card") {
                            Surface(
                                color = WikiPalette.Surface,
                                shape = RoundedCornerShape(18.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(
                                    modifier = Modifier.padding(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Text(
                                        text = "Voice & Text-to-Speech",
                                        color = WikiPalette.TextPrimary,
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 16.sp
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        FilledTonalButton(
                                            onClick = {
                                                speechEngine.setVoice(AndroidTtsSpeechEngine.SYSTEM_DEFAULT_VOICE_ID)
                                            }
                                        ) {
                                            Text("Use System Default")
                                        }
                                        OutlinedButton(
                                            onClick = {
                                                val intent = Intent("com.android.settings.TTS_SETTINGS")
                                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                                runCatching { context.startActivity(intent) }
                                                    .onFailure {
                                                        context.startActivity(
                                                            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                                        )
                                                    }
                                            }
                                        ) {
                                            Text("System TTS Settings")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(112.dp)
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                Color.Transparent,
                                WikiPalette.Background.copy(alpha = 0.72f),
                                WikiPalette.Background.copy(alpha = 0.96f)
                            )
                        )
                    )
            )

            Surface(
                color = WikiPalette.Surface,
                shape = RoundedCornerShape(32.dp),
                tonalElevation = 10.dp,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(bottom = 14.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    AppTab.entries.forEach { tab ->
                        val selected = tab == currentTab
                        val icon = when (tab) {
                            AppTab.FEED -> Icons.Rounded.Explore
                            AppTab.SAVES -> Icons.Rounded.Bookmarks
                            AppTab.SETTINGS -> Icons.Rounded.Settings
                        }

                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(width = 52.dp, height = 44.dp)
                                .clip(RoundedCornerShape(24.dp))
                                .background(
                                    if (selected) WikiPalette.HighlightBg else Color.Transparent
                                )
                                .clickable { currentTab = tab }
                        ) {
                            Icon(
                                imageVector = icon,
                                contentDescription = tab.title,
                                tint = if (selected) WikiPalette.Accent else WikiPalette.TextDimmed,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusBarEdgeCanvas(
    bitmap: Bitmap?,
    title: String,
    feedMode: FeedMode,
    isFullArticle: Boolean,
    onToggleMode: () -> Unit,
    isSpeaking: Boolean,
    ttsExpanded: Boolean,
    onToggleTtsExpand: () -> Unit,
    onTogglePlayPause: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(335.dp)
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .fillMaxSize()
                    .background(WikiPalette.Elevated)
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.AutoStories,
                        contentDescription = null,
                        tint = WikiPalette.Accent,
                        modifier = Modifier.size(34.dp)
                    )
                    Text(
                        text = "ARCHIVE CANVAS",
                        color = WikiPalette.TextDimmed,
                        fontSize = 11.sp,
                        letterSpacing = 1.4.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }

        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .height(100.dp)
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            WikiPalette.Background.copy(alpha = 0.55f),
                            Color.Transparent
                        )
                    )
                )
        )
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(72.dp)
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            Color.Transparent,
                            WikiPalette.Background.copy(alpha = 0.85f),
                            WikiPalette.Background
                        )
                    )
                )
        )

        Surface(
            color = WikiPalette.Background.copy(alpha = 0.82f),
            shape = CircleShape,
            modifier = Modifier
                .align(Alignment.TopStart)
                .statusBarsPadding()
                .padding(start = 14.dp, top = 8.dp)
                .clip(CircleShape)
                .clickable(onClick = onToggleMode)
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = if (isFullArticle) {
                        Icons.Rounded.ArrowBack
                    } else if (feedMode == FeedMode.FUN_FACTS) {
                        Icons.Rounded.AutoAwesome
                    } else {
                        Icons.Rounded.Shuffle
                    },
                    contentDescription = if (isFullArticle) "Back to Summary" else "Switch Feed Mode",
                    tint = WikiPalette.Accent,
                    modifier = Modifier.size(15.dp)
                )
                Text(
                    text = if (isFullArticle) "Summary" else feedMode.label,
                    color = WikiPalette.TextPrimary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }

        Row(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .statusBarsPadding()
                .padding(end = 14.dp, top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                color = WikiPalette.Background.copy(alpha = 0.82f),
                shape = CircleShape,
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onToggleTtsExpand)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Rounded.RecordVoiceOver,
                        contentDescription = "Voice and Speed",
                        tint = if (ttsExpanded) WikiPalette.Accent else WikiPalette.TextPrimary,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            Surface(
                color = WikiPalette.Accent.copy(alpha = 0.95f),
                shape = CircleShape,
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onTogglePlayPause)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = if (isSpeaking) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        contentDescription = if (isSpeaking) "Pause" else "Play",
                        tint = WikiPalette.ButtonInk,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun ShelfArticleCard(
    article: WikiArticle,
    badge: String?,
    onOpen: () -> Unit,
    onRemove: () -> Unit
) {
    Surface(
        color = WikiPalette.Surface,
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 10.dp)
            ) {
                if (badge != null) {
                    Text(
                        text = badge,
                        color = WikiPalette.Accent,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.2.sp
                    )
                    Spacer(Modifier.height(3.dp))
                }
                Text(
                    text = article.title,
                    color = WikiPalette.TextPrimary,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 17.sp
                )
                if (article.description.isNotBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = article.description,
                        color = WikiPalette.TextDimmed,
                        fontSize = 13.sp
                    )
                }
            }

            IconButton(onClick = onRemove) {
                Icon(
                    imageVector = Icons.Rounded.DeleteOutline,
                    contentDescription = "Remove",
                    tint = WikiPalette.TextDimmed
                )
            }
        }
    }
}

@Composable
private fun IconOnlyActionButton(
    icon: ImageVector,
    contentDescription: String,
    active: Boolean,
    onClick: () -> Unit
) {
    val containerColor by animateColorAsState(
        targetValue = if (active) WikiPalette.HighlightBg else WikiPalette.Surface,
        label = "actionBg"
    )
    val tintColor by animateColorAsState(
        targetValue = if (active) WikiPalette.Accent else WikiPalette.TextDimmed,
        label = "actionTint"
    )

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(40.dp)
            .clip(CircleShape)
            .background(containerColor)
            .clickable(onClick = onClick)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = tintColor,
            modifier = Modifier.size(20.dp)
        )
    }
}

@Composable
private fun SentenceRow(
    sentence: String,
    isCurrent: Boolean,
    isPast: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val highlightBg by animateColorAsState(
        targetValue = if (isCurrent) WikiPalette.HighlightBg else Color.Transparent,
        label = "sentenceHighlight"
    )
    val sentenceColor by animateColorAsState(
        targetValue = when {
            isCurrent -> WikiPalette.Accent
            isPast -> WikiPalette.TextDimmed
            else -> WikiPalette.TextPrimary
        },
        label = "sentenceText"
    )

    Text(
        text = sentence,
        color = sentenceColor,
        fontSize = 19.sp,
        lineHeight = 30.sp,
        fontWeight = if (isCurrent) FontWeight.Medium else FontWeight.Normal,
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(highlightBg)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp)
    )
}
