package com.example.wikiscroll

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

private const val WARM_PREFETCH_TARGET = 15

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
    val downloadStore = remember { ArticleDiskStore(context, "offline_downloads") }
    val warmStore = remember { ArticleDiskStore(context, "warm_feed_cache") }
    val affinityEngine = remember { TagAffinityEngine(context) }

    DisposableEffect(Unit) {
        onDispose { speechEngine.shutdown() }
    }

    var currentTab by remember { mutableStateOf(AppTab.FEED) }
    var feedMode by remember { mutableStateOf(FeedMode.FUN_FACTS) }

    var currentArticle by remember { mutableStateOf<WikiArticle?>(null) }
    val backStack = remember { mutableStateListOf<WikiArticle>() }
    val seenUrls = remember { mutableStateListOf<String>() }
    val readOfflineUrls = remember { mutableStateListOf<String>() }
    val prefetchQueue = remember { mutableStateListOf<WikiArticle>() }
    var isLoading by remember { mutableStateOf(true) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var isOfflineFallback by remember { mutableStateOf(false) }

    var readingFullArticle by remember { mutableStateOf(false) }

    var autoScrollEnabled by remember { mutableStateOf(true) }
    var speechRate by remember { mutableFloatStateOf(1.15f) }
    var ttsExpanded by remember { mutableStateOf(false) }

    var reaction by remember { mutableStateOf(ReactionState.NONE) }
    val savedArticles = remember { mutableStateListOf<WikiArticle>() }
    val downloadedArticles = remember { mutableStateListOf<WikiArticle>() }

    // User-configurable batch target & download cap (not locked to presets)
    var desiredBatchCount by remember { mutableIntStateOf(10) }
    var maxDownloadCap by remember { mutableIntStateOf(50) }
    var isBatchDownloading by remember { mutableStateOf(false) }
    var batchProgressText by remember { mutableStateOf<String?>(null) }
    var affinityRefreshTick by remember { mutableIntStateOf(0) }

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

    val hasLongSummary by remember {
        derivedStateOf {
            summaryScrollState.maxValue > with(density) { 180.dp.toPx() }
        }
    }

    fun markSeen(url: String, fromOfflineDownload: Boolean) {
        if (url !in seenUrls) {
            seenUrls.add(url)
        }
        if (fromOfflineDownload && url !in readOfflineUrls) {
            readOfflineUrls.add(url)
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
                val idx = prefetchQueue.indexOfFirst { it.sourceUrl == enriched.sourceUrl }
                if (idx >= 0) {
                    prefetchQueue[idx] = enriched
                }
            }
        }
    }

    fun topUpWarmPrefetchQueue() {
        if (!NetworkMonitor.isOnline(context)) return
        val needed = WARM_PREFETCH_TARGET - prefetchQueue.size
        if (needed <= 0) return

        scope.launch {
            val batchJobs = (1..needed).map {
                async {
                    val excluded = buildSet {
                        currentArticle?.sourceUrl?.let { add(it) }
                        addAll(seenUrls)
                        prefetchQueue.forEach { add(it.sourceUrl) }
                    }
                    repository.fetchNextArticleForMode(feedMode, affinityEngine, excluded).getOrNull()
                }
            }
            val results = batchJobs.awaitAll().filterNotNull()
            for (nextItem in results) {
                if (prefetchQueue.size < WARM_PREFETCH_TARGET &&
                    prefetchQueue.none { it.sourceUrl == nextItem.sourceUrl }
                ) {
                    prefetchQueue.add(nextItem)
                    warmStore.saveArticle(nextItem)
                    enrichInBackground(nextItem, updateCurrentIfMatch = false)
                }
            }
        }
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

    fun reconcileReadDownloadsWhenOnline() {
        if (!NetworkMonitor.isOnline(context) || readOfflineUrls.isEmpty()) return
        scope.launch {
            val toDiscard = downloadedArticles.filter { it.sourceUrl in readOfflineUrls }
            for (item in toDiscard) {
                downloadedArticles.removeAll { it.sourceUrl == item.sourceUrl }
                downloadStore.removeArticle(item.sourceUrl)
            }
            readOfflineUrls.clear()
        }
    }

    fun activateArticle(
        next: WikiArticle,
        autoPlay: Boolean = true,
        offlineMode: Boolean = false,
        pushCurrentToBackStack: Boolean = false
    ) {
        if (pushCurrentToBackStack) {
            currentArticle?.let { prev ->
                if (prev.sourceUrl != next.sourceUrl) {
                    backStack.add(prev)
                }
            }
        }

        speechEngine.pauseOrStop()
        val isFromDownloads = downloadedArticles.any { it.sourceUrl == next.sourceUrl }
        markSeen(next.sourceUrl, fromOfflineDownload = isFromDownloads)
        currentArticle = next
        isOfflineFallback = offlineMode || isFromDownloads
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
        }

        if (NetworkMonitor.isOnline(context)) {
            reconcileReadDownloadsWhenOnline()
            if (!next.isFullArticleLoaded) {
                enrichInBackground(next, updateCurrentIfMatch = true)
            }
            topUpWarmPrefetchQueue()
        }

        if (autoPlay && isTtsReady) {
            speechEngine.speakFrom(next.summarySentences, 0)
        }
    }

    fun switchFeedMode(newMode: FeedMode) {
        if (feedMode == newMode) return
        feedMode = newMode
        val matchingWarm = prefetchQueue.filter { item ->
            if (newMode == FeedMode.TRUE_RANDOM) item.sourceBadge == "RANDOM WIKI"
            else item.sourceBadge != "RANDOM WIKI"
        }
        prefetchQueue.clear()
        prefetchQueue.addAll(matchingWarm)

        scope.launch {
            isLoading = true
            errorMessage = null
            val excluded = buildSet {
                currentArticle?.sourceUrl?.let { add(it) }
                addAll(seenUrls)
            }
            repository.fetchNextArticleForMode(newMode, affinityEngine, excluded)
                .onSuccess { fetched ->
                    activateArticle(
                        next = fetched,
                        autoPlay = isTtsReady,
                        offlineMode = false,
                        pushCurrentToBackStack = currentArticle != null
                    )
                }
                .onFailure {
                    isLoading = false
                }
        }
    }

    fun returnToPreviousArticle() {
        if (backStack.isEmpty()) return
        val previous = backStack.removeAt(backStack.lastIndex)
        activateArticle(
            next = previous,
            autoPlay = isTtsReady,
            offlineMode = previous.isDownloaded,
            pushCurrentToBackStack = false
        )
    }

    fun advanceToNextArticle(autoPlay: Boolean = true) {
        scope.launch {
            speechEngine.pauseOrStop()
            horizontalDragPx = 0f
            nextGateDragPx = 0f
            readingFullArticle = false

            while (prefetchQueue.isNotEmpty() && prefetchQueue.first().sourceUrl in seenUrls) {
                prefetchQueue.removeAt(0)
            }

            if (prefetchQueue.isNotEmpty()) {
                val next = prefetchQueue.removeAt(0)
                activateArticle(
                    next = next,
                    autoPlay = autoPlay,
                    offlineMode = false,
                    pushCurrentToBackStack = currentArticle != null
                )
                topUpWarmPrefetchQueue()
            } else {
                isLoading = true
                errorMessage = null
                val excluded = buildSet {
                    currentArticle?.sourceUrl?.let { add(it) }
                    addAll(seenUrls)
                }
                repository.fetchNextArticleForMode(feedMode, affinityEngine, excluded)
                    .onSuccess { fetched ->
                        activateArticle(
                            next = fetched,
                            autoPlay = autoPlay,
                            offlineMode = false,
                            pushCurrentToBackStack = currentArticle != null
                        )
                    }
                    .onFailure { err ->
                        val cachedUnseen = downloadedArticles.firstOrNull {
                            it.sourceUrl != currentArticle?.sourceUrl && it.sourceUrl !in readOfflineUrls
                        } ?: downloadedArticles.firstOrNull { it.sourceUrl != currentArticle?.sourceUrl }
                            ?: downloadedArticles.firstOrNull()

                        if (cachedUnseen != null) {
                            activateArticle(
                                next = cachedUnseen,
                                autoPlay = autoPlay,
                                offlineMode = true,
                                pushCurrentToBackStack = currentArticle != null
                            )
                        } else {
                            isLoading = false
                            errorMessage = err.message ?: "Offline and no cached articles available."
                        }
                    }
            }
        }
    }

    fun openFullArticle() {
        val active = currentArticle ?: return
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

    fun handleReactionClick(targetReaction: ReactionState, article: WikiArticle) {
        val previous = reaction
        val next = if (previous == targetReaction) ReactionState.NONE else targetReaction
        reaction = next

        val oldDelta = when (previous) {
            ReactionState.LIKED -> TagAffinityEngine.LIKE_WEIGHT
            ReactionState.DISLIKED -> TagAffinityEngine.DISLIKE_WEIGHT
            ReactionState.NONE -> 0.0
        }
        val newDelta = when (next) {
            ReactionState.LIKED -> TagAffinityEngine.LIKE_WEIGHT
            ReactionState.DISLIKED -> TagAffinityEngine.DISLIKE_WEIGHT
            ReactionState.NONE -> 0.0
        }
        val netDelta = newDelta - oldDelta
        if (netDelta != 0.0) {
            affinityEngine.applySignal(article.tags, netDelta)
            affinityRefreshTick++
        }
    }

    fun toggleSaveArticle(article: WikiArticle) {
        val exists = savedArticles.any { it.sourceUrl == article.sourceUrl }
        if (exists) {
            savedArticles.removeAll { it.sourceUrl == article.sourceUrl }
            affinityEngine.applySignal(article.tags, -TagAffinityEngine.SAVE_WEIGHT)
        } else {
            savedArticles.add(0, article)
            affinityEngine.applySignal(article.tags, TagAffinityEngine.SAVE_WEIGHT)
        }
        affinityRefreshTick++
    }

    fun toggleDownloadArticle(target: WikiArticle) {
        scope.launch {
            val existingIdx = downloadedArticles.indexOfFirst { it.sourceUrl == target.sourceUrl }
            if (existingIdx >= 0) {
                downloadedArticles.removeAt(existingIdx)
                downloadStore.removeArticle(target.sourceUrl)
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

    // Dedicated batch downloader: grabs user-requested number of unseen articles,
    // discards previously read offline downloads once online, and refills automatically.
    fun batchDownloadUnseen(requestedCount: Int) {
        if (isBatchDownloading) return
        val clampedTarget = requestedCount.coerceIn(1, maxDownloadCap.coerceAtLeast(1))
        scope.launch {
            isBatchDownloading = true
            batchProgressText = "0/$clampedTarget"
            try {
                if (NetworkMonitor.isOnline(context)) {
                    reconcileReadDownloadsWhenOnline()
                }

                var added = 0
                var attempts = 0
                val maxAttempts = clampedTarget * 6

                val bufferedCandidates = prefetchQueue.filter { item ->
                    item.sourceUrl != currentArticle?.sourceUrl &&
                        item.sourceUrl !in seenUrls &&
                        downloadedArticles.none { it.sourceUrl == item.sourceUrl }
                }

                for (cand in bufferedCandidates) {
                    if (added >= clampedTarget || downloadedArticles.size >= maxDownloadCap) break
                    val full = if (cand.isFullArticleLoaded || !NetworkMonitor.isOnline(context)) {
                        cand
                    } else {
                        repository.fetchFullArticle(cand).getOrElse { cand }
                    }.copy(isDownloaded = true)

                    if (downloadedArticles.none { it.sourceUrl == full.sourceUrl }) {
                        downloadStore.saveArticle(full)
                        downloadedArticles.add(0, full)
                        added++
                        batchProgressText = "$added/$clampedTarget"
                    }
                }

                while (NetworkMonitor.isOnline(context) &&
                    added < clampedTarget &&
                    downloadedArticles.size < maxDownloadCap &&
                    attempts < maxAttempts
                ) {
                    attempts++
                    val excluded = buildSet {
                        currentArticle?.sourceUrl?.let { add(it) }
                        addAll(seenUrls)
                        downloadedArticles.forEach { add(it.sourceUrl) }
                    }
                    repository.fetchNextArticleForMode(feedMode, affinityEngine, excluded).onSuccess { fetched ->
                        val full = repository.fetchFullArticle(fetched).getOrElse { fetched }
                            .copy(isDownloaded = true)
                        if (downloadedArticles.none { it.sourceUrl == full.sourceUrl }) {
                            downloadStore.saveArticle(full)
                            downloadedArticles.add(0, full)
                            added++
                            batchProgressText = "$added/$clampedTarget"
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

    // Load persisted offline downloads + warm cache immediately on launch so startup is instant
    LaunchedEffect(Unit) {
        val persistedDownloads = downloadStore.loadAllArticles()
        if (persistedDownloads.isNotEmpty()) {
            downloadedArticles.clear()
            downloadedArticles.addAll(persistedDownloads)
        }

        val warmArticles = warmStore.loadAllArticles()
        if (warmArticles.isNotEmpty()) {
            prefetchQueue.clear()
            prefetchQueue.addAll(warmArticles.take(WARM_PREFETCH_TARGET))
            val firstWarm = prefetchQueue.removeAt(0)
            activateArticle(
                next = firstWarm,
                autoPlay = isTtsReady,
                offlineMode = !NetworkMonitor.isOnline(context),
                pushCurrentToBackStack = false
            )
            topUpWarmPrefetchQueue()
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
        val active = currentArticle ?: return
        if (isSpeaking) {
            val pool = if (readingFullArticle && active.allBodySentences.isNotEmpty()) {
                active.allBodySentences
            } else {
                active.summarySentences
            }
            speechEngine.speakFrom(pool, activeSentenceIndex.coerceIn(0, (pool.lastIndex).coerceAtLeast(0)))
        }
    }

    Scaffold(
        containerColor = WikiPalette.Background,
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
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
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
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text(errorMessage!!, color = WikiPalette.TextPrimary)
                                Spacer(Modifier.height(12.dp))
                                Button(onClick = { advanceToNextArticle(autoPlay = true) }) {
                                    Text("Retry")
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
                                        .pointerInput(article.sourceUrl) {
                                            detectHorizontalDragGestures(
                                                onDragStart = { horizontalDragPx = 0f },
                                                onDragCancel = { horizontalDragPx = 0f },
                                                onDragEnd = {
                                                    if (abs(horizontalDragPx) >= sideSwipeThresholdPx) {
                                                        openFullArticle()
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
                                        .padding(bottom = 156.dp),
                                    verticalArrangement = Arrangement.spacedBy(14.dp)
                                ) {
                                    EdgeToEdgeCanvasWithOverlay(
                                        bitmap = article.canvasBitmap,
                                        title = article.title,
                                        feedMode = feedMode,
                                        onToggleMode = {
                                            val nextMode = if (feedMode == FeedMode.FUN_FACTS) {
                                                FeedMode.TRUE_RANDOM
                                            } else {
                                                FeedMode.FUN_FACTS
                                            }
                                            switchFeedMode(nextMode)
                                        },
                                        canGoPrevious = backStack.isNotEmpty(),
                                        onPrevious = { returnToPreviousArticle() },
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
                                            if (isOfflineFallback) {
                                                Text(
                                                    text = "OFFLINE",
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
                                                onClick = { handleReactionClick(ReactionState.LIKED, article) }
                                            )

                                            IconOnlyActionButton(
                                                icon = Icons.Rounded.ThumbDown,
                                                contentDescription = "Dislike",
                                                active = reaction == ReactionState.DISLIKED,
                                                onClick = { handleReactionClick(ReactionState.DISLIKED, article) }
                                            )

                                            IconOnlyActionButton(
                                                icon = if (isSaved) Icons.Rounded.Bookmark else Icons.Rounded.BookmarkBorder,
                                                contentDescription = "Save",
                                                active = isSaved,
                                                onClick = { toggleSaveArticle(article) }
                                            )

                                            IconOnlyActionButton(
                                                icon = if (isDownloaded) Icons.Rounded.DownloadDone else Icons.Rounded.Download,
                                                contentDescription = "Download",
                                                active = isDownloaded,
                                                onClick = { toggleDownloadArticle(article) }
                                            )
                                        }
                                    }

                                    HorizontalDivider(
                                        color = WikiPalette.Divider,
                                        modifier = Modifier.padding(horizontal = 22.dp)
                                    )

                                    if (hasLongSummary && !atSummaryBottom) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 22.dp),
                                            horizontalArrangement = Arrangement.End
                                        ) {
                                            AssistChip(
                                                onClick = {
                                                    scope.launch {
                                                        summaryScrollState.animateScrollTo(summaryScrollState.maxValue)
                                                    }
                                                },
                                                leadingIcon = {
                                                    Icon(
                                                        imageVector = Icons.Rounded.ArrowDownward,
                                                        contentDescription = null,
                                                        tint = WikiPalette.Accent,
                                                        modifier = Modifier.size(15.dp)
                                                    )
                                                },
                                                label = { Text("Skip to End", color = WikiPalette.TextPrimary, fontSize = 12.sp) },
                                                colors = AssistChipDefaults.assistChipColors(
                                                    containerColor = WikiPalette.Surface
                                                )
                                            )
                                        }
                                    }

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
                                    contentPadding = PaddingValues(bottom = 156.dp),
                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                    modifier = Modifier.fillMaxSize()
                                ) {
                                    item(key = "full_header") {
                                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                            EdgeToEdgeCanvasWithOverlay(
                                                bitmap = article.canvasBitmap,
                                                title = article.title,
                                                feedMode = feedMode,
                                                onToggleMode = {
                                                    val nextMode = if (feedMode == FeedMode.FUN_FACTS) {
                                                        FeedMode.TRUE_RANDOM
                                                    } else {
                                                        FeedMode.FUN_FACTS
                                                    }
                                                    switchFeedMode(nextMode)
                                                },
                                                canGoPrevious = true,
                                                onPrevious = {
                                                    readingFullArticle = false
                                                    horizontalDragPx = 0f
                                                },
                                                isSpeaking = isSpeaking,
                                                ttsExpanded = ttsExpanded,
                                                onToggleTtsExpand = { ttsExpanded = !ttsExpanded },
                                                onTogglePlayPause = { togglePlayPause() }
                                            )
                                            Text(
                                                text = article.title,
                                                color = WikiPalette.TextPrimary,
                                                fontFamily = FontFamily.Serif,
                                                fontSize = 30.sp,
                                                lineHeight = 36.sp,
                                                fontWeight = FontWeight.Bold,
                                                modifier = Modifier.padding(horizontal = 22.dp)
                                            )
                                            HorizontalDivider(
                                                color = WikiPalette.Divider,
                                                modifier = Modifier.padding(horizontal = 22.dp)
                                            )
                                        }
                                    }

                                    if (!article.isFullArticleLoaded) {
                                        item(key = "loading_full") {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                                modifier = Modifier.padding(horizontal = 22.dp, vertical = 16.dp)
                                            ) {
                                                CircularProgressIndicator(
                                                    color = WikiPalette.Accent,
                                                    modifier = Modifier.size(20.dp),
                                                    strokeWidth = 2.dp
                                                )
                                                Text(
                                                    text = "Loading full article...",
                                                    color = WikiPalette.TextDimmed,
                                                    fontSize = 14.sp
                                                )
                                            }
                                        }
                                    } else {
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
                                    modifier = Modifier.widthIn(min = 220.dp, max = 290.dp)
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
                                                text = "TTS Controls",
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

                                        Text(
                                            text = "Voice (System Default + Installed)",
                                            color = WikiPalette.TextDimmed,
                                            fontSize = 12.sp
                                        )

                                        voices.take(6).forEach { voice ->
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
                        contentPadding = PaddingValues(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 140.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        item(key = "batch_downloader_card") {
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
                                            text = "DOWNLOADS (${downloadedArticles.size}/$maxDownloadCap)",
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
                                                    "Downloading ${batchProgressText ?: ""}..."
                                                } else {
                                                    "Download $desiredBatchCount Unseen"
                                                },
                                                fontSize = 12.sp
                                            )
                                        }
                                    }

                                    Text(
                                        text = "Read items stay intact offline and auto-discard + refill once reconnected.",
                                        color = WikiPalette.TextDimmed,
                                        fontSize = 12.sp
                                    )

                                    // Custom numeric selector (- / + and quick picks)
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        OutlinedIconButton(
                                            onClick = { desiredBatchCount = (desiredBatchCount - 1).coerceAtLeast(1) },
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
                                                desiredBatchCount = (desiredBatchCount + 1).coerceAtMost(maxDownloadCap)
                                            },
                                            modifier = Modifier.size(34.dp)
                                        ) {
                                            Icon(Icons.Rounded.Add, contentDescription = "Increase count", modifier = Modifier.size(16.dp))
                                        }
                                    }

                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        listOf(5, 15, 30, 50).forEach { quick ->
                                            FilterChip(
                                                selected = desiredBatchCount == quick,
                                                onClick = {
                                                    if (quick > maxDownloadCap) maxDownloadCap = quick
                                                    desiredBatchCount = quick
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
                                    text = "No downloaded articles yet. Pick any count above and tap Download Unseen.",
                                    color = WikiPalette.TextDimmed,
                                    fontSize = 14.sp
                                )
                            }
                        } else {
                            itemsIndexed(downloadedArticles, key = { _, it -> "dl_${it.sourceUrl}" }) { _, item ->
                                val isRead = item.sourceUrl in readOfflineUrls
                                ShelfArticleCard(
                                    article = item,
                                    badge = if (isRead) "READ · DISCARDS WHEN ONLINE" else "DOWNLOADED FOR OFFLINE",
                                    onOpen = {
                                        currentTab = AppTab.FEED
                                        activateArticle(
                                            next = item,
                                            autoPlay = true,
                                            offlineMode = !NetworkMonitor.isOnline(context),
                                            pushCurrentToBackStack = currentArticle != null
                                        )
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
                                Text(
                                    text = "No saved bookmarks yet. Tap the bookmark icon on any card to save it here.",
                                    color = WikiPalette.TextDimmed,
                                    fontSize = 14.sp
                                )
                            }
                        } else {
                            itemsIndexed(savedArticles, key = { _, it -> "saved_${it.sourceUrl}" }) { _, item ->
                                ShelfArticleCard(
                                    article = item,
                                    badge = null,
                                    onOpen = {
                                        currentTab = AppTab.FEED
                                        activateArticle(
                                            next = item,
                                            autoPlay = true,
                                            offlineMode = item.isDownloaded || !NetworkMonitor.isOnline(context),
                                            pushCurrentToBackStack = currentArticle != null
                                        )
                                    },
                                    onRemove = { toggleSaveArticle(item) }
                                )
                            }
                        }
                    }
                }

                AppTab.SETTINGS -> {
                    val rankedTags = remember(currentTab, affinityRefreshTick) {
                        affinityEngine.topRankedTags(7)
                    }
                    LazyColumn(
                        contentPadding = PaddingValues(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 140.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        item(key = "mode_settings") {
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
                                        text = "Discovery Mode",
                                        color = WikiPalette.TextPrimary,
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 16.sp
                                    )
                                    Text(
                                        text = "Fun Facts mixes Wikipedia DYK, On This Day, Unusual Articles, Wikimedia POTD, NASA APOD, and Atlas Obscura/Smithsonian RSS. True Random pulls pure random Wikipedia articles.",
                                        color = WikiPalette.TextDimmed,
                                        fontSize = 13.sp
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        FeedMode.entries.forEach { mode ->
                                            FilterChip(
                                                selected = feedMode == mode,
                                                onClick = { switchFeedMode(mode) },
                                                label = { Text(mode.label) }
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        item(key = "download_cap_settings") {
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
                                        text = "Download Limit ($maxDownloadCap articles)",
                                        color = WikiPalette.TextPrimary,
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 16.sp
                                    )
                                    Text(
                                        text = "Downloaded articles stay until you exceed this limit or discard read ones after reconnecting.",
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
                                                enforceDownloadCapIfNeeded()
                                            },
                                            modifier = Modifier.size(34.dp)
                                        ) {
                                            Icon(Icons.Rounded.Remove, contentDescription = "Decrease limit", modifier = Modifier.size(16.dp))
                                        }
                                        Text(
                                            text = "Cap: $maxDownloadCap",
                                            color = WikiPalette.TextPrimary,
                                            fontWeight = FontWeight.SemiBold,
                                            fontSize = 14.sp
                                        )
                                        OutlinedIconButton(
                                            onClick = { maxDownloadCap = (maxDownloadCap + 5).coerceAtMost(200) },
                                            modifier = Modifier.size(34.dp)
                                        ) {
                                            Icon(Icons.Rounded.Add, contentDescription = "Increase limit", modifier = Modifier.size(16.dp))
                                        }
                                    }
                                }
                            }
                        }

                        item(key = "tts_settings") {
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
                                    Text(
                                        text = "Use your phone's System Default voice or installed voices, or open Android TTS settings to pick a natural voice.",
                                        color = WikiPalette.TextDimmed,
                                        fontSize = 13.sp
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

                        item(key = "reading_settings") {
                            Surface(
                                color = WikiPalette.Surface,
                                shape = RoundedCornerShape(18.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(16.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(
                                        modifier = Modifier
                                            .weight(1f)
                                            .padding(end = 12.dp)
                                    ) {
                                        Text(
                                            text = "Auto-Scroll Full Article",
                                            color = WikiPalette.TextPrimary,
                                            fontWeight = FontWeight.SemiBold,
                                            fontSize = 16.sp
                                        )
                                        Text(
                                            text = "Follow active TTS sentences automatically in full-article view",
                                            color = WikiPalette.TextDimmed,
                                            fontSize = 13.sp
                                        )
                                    }
                                    Switch(
                                        checked = autoScrollEnabled,
                                        onCheckedChange = { autoScrollEnabled = it }
                                    )
                                }
                            }
                        }

                        item(key = "affinity_settings") {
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
                                        text = "Broad Concept Affinity (+4.0 Like · -4.5 Dislike · +6.0 Save)",
                                        color = WikiPalette.TextPrimary,
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 16.sp
                                    )
                                    Text(
                                        text = "Groups topics into broad concepts with 0.95x daily decay so you don't get stuck on hyper-specific tags.",
                                        color = WikiPalette.TextDimmed,
                                        fontSize = 12.sp
                                    )
                                    Text(
                                        text = if (rankedTags.isEmpty()) {
                                            "No concept weights recorded yet. Like, dislike, or save articles to shape your feed."
                                        } else {
                                            rankedTags.joinToString(" · ") { (tag, w) ->
                                                val sign = if (w >= 0) "+" else ""
                                                "$tag ($sign${String.format(Locale.US, "%.1f", w)})"
                                            }
                                        },
                                        color = WikiPalette.TextPrimary,
                                        fontSize = 13.sp
                                    )
                                    OutlinedButton(
                                        onClick = {
                                            affinityEngine.clearAll()
                                            affinityRefreshTick++
                                        }
                                    ) {
                                        Text("Reset Tag Affinity")
                                    }
                                }
                            }
                        }

                        item(key = "cache_settings") {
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
                                        text = "Warm Cache (${prefetchQueue.size}/$WARM_PREFETCH_TARGET) & Downloads (${downloadedArticles.size})",
                                        color = WikiPalette.TextPrimary,
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 16.sp
                                    )
                                    Text(
                                        text = "Warm feed items stay cached across restarts for instant loading; manual clear removes both warm cache and downloads.",
                                        color = WikiPalette.TextDimmed,
                                        fontSize = 13.sp
                                    )
                                    OutlinedButton(
                                        onClick = {
                                            scope.launch {
                                                downloadStore.clearAll()
                                                warmStore.clearAll()
                                                downloadedArticles.clear()
                                                prefetchQueue.clear()
                                                currentArticle = currentArticle?.copy(isDownloaded = false)
                                                topUpWarmPrefetchQueue()
                                            }
                                        }
                                    ) {
                                        Text("Clear All Cache & Downloads")
                                    }
                                }
                            }
                        }

                        item(key = "about_settings") {
                            SettingsHubCard(
                                title = "Attribution & Build",
                                subtitle = "WikiScroll v0.6 · ${feedMode.label} · Wikipedia CC BY-SA"
                            )
                        }
                    }
                }
            }

            // Intentional bottom fade scrim so scrolling text melts smoothly under the floating pill
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(118.dp)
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

            // Thicker, super-rounded icon-only floating island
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
private fun EdgeToEdgeCanvasWithOverlay(
    bitmap: Bitmap?,
    title: String,
    feedMode: FeedMode,
    onToggleMode: () -> Unit,
    canGoPrevious: Boolean,
    onPrevious: () -> Unit,
    isSpeaking: Boolean,
    ttsExpanded: Boolean,
    onToggleTtsExpand: () -> Unit,
    onTogglePlayPause: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(310.dp)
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

        Row(
            modifier = Modifier
                .align(Alignment.TopStart)
                .statusBarsPadding()
                .padding(start = 14.dp, top = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                color = WikiPalette.Background.copy(alpha = 0.84f),
                shape = CircleShape,
                modifier = Modifier
                    .clip(CircleShape)
                    .clickable(onClick = onToggleMode)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = if (feedMode == FeedMode.FUN_FACTS) {
                            Icons.Rounded.AutoAwesome
                        } else {
                            Icons.Rounded.Shuffle
                        },
                        contentDescription = "Switch Feed Mode",
                        tint = WikiPalette.Accent,
                        modifier = Modifier.size(15.dp)
                    )
                    Text(
                        text = feedMode.label,
                        color = WikiPalette.TextPrimary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            if (canGoPrevious) {
                Surface(
                    color = WikiPalette.Background.copy(alpha = 0.84f),
                    shape = CircleShape,
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onPrevious)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Rounded.ChevronLeft,
                            contentDescription = "Previous Article",
                            tint = WikiPalette.TextPrimary,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }
        }

        Row(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .statusBarsPadding()
                .padding(end = 14.dp, top = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                color = WikiPalette.Background.copy(alpha = 0.84f),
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

@Composable
private fun SettingsHubCard(
    title: String,
    subtitle: String
) {
    Surface(
        color = WikiPalette.Surface,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = title,
                color = WikiPalette.TextPrimary,
                fontWeight = FontWeight.SemiBold,
                fontSize = 16.sp
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = subtitle,
                color = WikiPalette.TextDimmed,
                fontSize = 13.sp
            )
        }
    }
}
