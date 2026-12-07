package com.example.wikiscroll

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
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

    DisposableEffect(Unit) {
        onDispose { speechEngine.shutdown() }
    }

    var currentTab by remember { mutableStateOf(AppTab.FEED) }

    var currentArticle by remember { mutableStateOf<WikiArticle?>(null) }
    val prefetchQueue = remember { mutableStateListOf<WikiArticle>() }
    var isLoading by remember { mutableStateOf(true) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    var readingFullArticle by remember { mutableStateOf(false) }

    var autoScrollEnabled by remember { mutableStateOf(true) }
    var speechRate by remember { mutableFloatStateOf(1.15f) }
    var ttsExpanded by remember { mutableStateOf(false) }

    var reaction by remember { mutableStateOf(ReactionState.NONE) }
    val savedArticles = remember { mutableStateListOf<WikiArticle>() }
    val downloadedArticles = remember { mutableStateListOf<WikiArticle>() }
    var isBatchDownloading by remember { mutableStateOf(false) }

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
    val nextArticlePullThresholdPx = with(density) { 90.dp.toPx() }
    val sideSwipeThresholdPx = with(density) { 110.dp.toPx() }
    var bottomNextPullPx by remember { mutableFloatStateOf(0f) }
    var horizontalDragPx by remember { mutableFloatStateOf(0f) }

    val atSummaryBottom by remember {
        derivedStateOf {
            summaryScrollState.maxValue == 0 ||
                summaryScrollState.value >= summaryScrollState.maxValue - 4
        }
    }

    val hasLongSummary by remember {
        derivedStateOf {
            summaryScrollState.maxValue > with(density) { 140.dp.toPx() }
        }
    }

    fun enrichInBackground(target: WikiArticle, updateCurrentIfMatch: Boolean = true) {
        scope.launch {
            repository.fetchFullArticle(target).onSuccess { enriched ->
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

    fun topUpPrefetchQueue() {
        scope.launch {
            var attempts = 0
            while (prefetchQueue.size < 3 && attempts < 10) {
                attempts++
                repository.fetchRandomSummaryArticle().onSuccess { nextItem ->
                    if (nextItem.sourceUrl != currentArticle?.sourceUrl &&
                        prefetchQueue.none { it.sourceUrl == nextItem.sourceUrl }
                    ) {
                        prefetchQueue.add(nextItem)
                        enrichInBackground(nextItem, updateCurrentIfMatch = false)
                    }
                }
            }
        }
    }

    fun activateArticle(next: WikiArticle, autoPlay: Boolean = true) {
        speechEngine.pauseOrStop()
        currentArticle = next
        readingFullArticle = false
        reaction = ReactionState.NONE
        autoScrollEnabled = true
        bottomNextPullPx = 0f
        horizontalDragPx = 0f
        isLoading = false
        errorMessage = null

        scope.launch {
            summaryScrollState.scrollTo(0)
            fullArticleListState.scrollToItem(0)
        }

        if (!next.isFullArticleLoaded) {
            enrichInBackground(next, updateCurrentIfMatch = true)
        }
        topUpPrefetchQueue()

        if (autoPlay && isTtsReady) {
            speechEngine.speakFrom(next.summarySentences, 0)
        }
    }

    fun advanceToNextArticle(autoPlay: Boolean = true) {
        scope.launch {
            speechEngine.pauseOrStop()
            bottomNextPullPx = 0f
            horizontalDragPx = 0f
            readingFullArticle = false

            if (prefetchQueue.isNotEmpty()) {
                val next = prefetchQueue.removeAt(0)
                activateArticle(next, autoPlay = autoPlay)
                topUpPrefetchQueue()
            } else {
                isLoading = true
                errorMessage = null
                repository.fetchRandomSummaryArticle()
                    .onSuccess { fetched -> activateArticle(fetched, autoPlay = autoPlay) }
                    .onFailure { err ->
                        isLoading = false
                        errorMessage = err.message ?: "Failed to load article."
                    }
            }
        }
    }

    fun openFullArticle() {
        val active = currentArticle ?: return
        readingFullArticle = true
        autoScrollEnabled = true
        bottomNextPullPx = 0f
        horizontalDragPx = 0f

        scope.launch {
            fullArticleListState.scrollToItem(0)
            val readyArticle = if (active.isFullArticleLoaded) {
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
                if (currentArticle?.sourceUrl == target.sourceUrl) {
                    currentArticle = currentArticle?.copy(isDownloaded = false)
                }
            } else {
                val fullReady = if (target.isFullArticleLoaded) {
                    target
                } else {
                    repository.fetchFullArticle(target).getOrElse { target }
                }.copy(isDownloaded = true)

                downloadedArticles.add(0, fullReady)
                if (currentArticle?.sourceUrl == fullReady.sourceUrl) {
                    currentArticle = fullReady
                }
            }
        }
    }

    fun batchDownloadQueueAndSaved(batchCount: Int = 3) {
        if (isBatchDownloading) return
        scope.launch {
            isBatchDownloading = true
            try {
                val candidates = buildList {
                    currentArticle?.let { add(it) }
                    addAll(savedArticles)
                    addAll(prefetchQueue.take(batchCount))
                }.distinctBy { it.sourceUrl }

                val toDownload = candidates
                    .filterNot { cand -> downloadedArticles.any { it.sourceUrl == cand.sourceUrl } }
                    .take(batchCount.coerceAtLeast(1))

                if (toDownload.isEmpty()) {
                    repeat(batchCount) {
                        repository.fetchRandomSummaryArticle().onSuccess { fetched ->
                            val full = repository.fetchFullArticle(fetched).getOrElse { fetched }
                                .copy(isDownloaded = true)
                            if (downloadedArticles.none { it.sourceUrl == full.sourceUrl }) {
                                downloadedArticles.add(0, full)
                            }
                        }
                    }
                } else {
                    for (item in toDownload) {
                        val full = if (item.isFullArticleLoaded) {
                            item
                        } else {
                            repository.fetchFullArticle(item).getOrElse { item }
                        }.copy(isDownloaded = true)

                        if (downloadedArticles.none { it.sourceUrl == full.sourceUrl }) {
                            downloadedArticles.add(0, full)
                        }
                    }
                }
            } finally {
                isBatchDownloading = false
            }
        }
    }

    // Smooth vertical scroll: once at the bottom of the summary, pulling up advances to the next article
    val nextArticleScrollConnection = remember(atSummaryBottom) {
        object : NestedScrollConnection {
            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource
            ): Offset {
                if (atSummaryBottom && source == NestedScrollSource.Drag && available.y < 0f) {
                    bottomNextPullPx += (-available.y)
                } else if (available.y > 0f && bottomNextPullPx > 0f) {
                    bottomNextPullPx = (bottomNextPullPx - available.y).coerceAtLeast(0f)
                }
                return Offset.Zero
            }

            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                if (atSummaryBottom && bottomNextPullPx >= nextArticlePullThresholdPx) {
                    bottomNextPullPx = 0f
                    advanceToNextArticle(autoPlay = true)
                } else {
                    bottomNextPullPx = 0f
                }
                return Velocity.Zero
            }
        }
    }

    LaunchedEffect(Unit) {
        if (currentArticle == null) {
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
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(start = 22.dp, end = 16.dp, top = 12.dp, bottom = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = currentTab.title,
                        color = WikiPalette.TextPrimary,
                        fontFamily = FontFamily.Serif,
                        fontSize = 26.sp,
                        fontWeight = FontWeight.Bold
                    )

                    if (currentTab == AppTab.FEED && readingFullArticle) {
                        AssistChip(
                            onClick = {
                                readingFullArticle = false
                                bottomNextPullPx = 0f
                                horizontalDragPx = 0f
                                currentArticle?.let {
                                    if (isTtsReady) speechEngine.speakFrom(it.summarySentences, 0)
                                }
                            },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Rounded.ArrowBack,
                                    contentDescription = null,
                                    tint = WikiPalette.Accent,
                                    modifier = Modifier.size(16.dp)
                                )
                            },
                            label = { Text("Summary", color = WikiPalette.Accent) }
                        )
                    }
                }

                if (currentTab == AppTab.FEED && currentArticle != null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Surface(
                            color = WikiPalette.Elevated,
                            shape = CircleShape,
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .clickable { ttsExpanded = !ttsExpanded }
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
                            color = WikiPalette.Accent,
                            shape = CircleShape,
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .clickable { togglePlayPause() }
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = if (isSpeaking) {
                                        Icons.Rounded.Pause
                                    } else {
                                        Icons.Rounded.PlayArrow
                                    },
                                    contentDescription = if (isSpeaking) "Pause" else "Play",
                                    tint = WikiPalette.ButtonInk,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                    }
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
                                        .nestedScroll(nextArticleScrollConnection)
                                        .verticalScroll(summaryScrollState)
                                        .padding(start = 22.dp, end = 22.dp, top = 4.dp, bottom = 140.dp),
                                    verticalArrangement = Arrangement.spacedBy(14.dp)
                                ) {
                                    CanvasCard(
                                        bitmap = article.canvasBitmap,
                                        title = article.title
                                    )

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

                                    // Icon-only Like, Dislike, Save, and Download row with zero extra padding underneath
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        IconOnlyActionButton(
                                            icon = Icons.Rounded.ThumbUp,
                                            contentDescription = "Like",
                                            active = reaction == ReactionState.LIKED,
                                            onClick = {
                                                reaction = if (reaction == ReactionState.LIKED) {
                                                    ReactionState.NONE
                                                } else {
                                                    ReactionState.LIKED
                                                }
                                            }
                                        )

                                        IconOnlyActionButton(
                                            icon = Icons.Rounded.ThumbDown,
                                            contentDescription = "Dislike",
                                            active = reaction == ReactionState.DISLIKED,
                                            onClick = {
                                                reaction = if (reaction == ReactionState.DISLIKED) {
                                                    ReactionState.NONE
                                                } else {
                                                    ReactionState.DISLIKED
                                                }
                                            }
                                        )

                                        IconOnlyActionButton(
                                            icon = if (isSaved) Icons.Rounded.Bookmark else Icons.Rounded.BookmarkBorder,
                                            contentDescription = "Save",
                                            active = isSaved,
                                            onClick = {
                                                if (isSaved) {
                                                    savedArticles.removeAll { it.sourceUrl == article.sourceUrl }
                                                } else {
                                                    savedArticles.add(0, article)
                                                }
                                            }
                                        )

                                        IconOnlyActionButton(
                                            icon = if (isDownloaded) Icons.Rounded.DownloadDone else Icons.Rounded.Download,
                                            contentDescription = "Download",
                                            active = isDownloaded,
                                            onClick = { toggleDownloadArticle(article) }
                                        )
                                    }

                                    HorizontalDivider(color = WikiPalette.Divider)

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

                                    if (atSummaryBottom) {
                                        val nextReady = bottomNextPullPx >= nextArticlePullThresholdPx
                                        Surface(
                                            color = WikiPalette.Surface,
                                            shape = RoundedCornerShape(16.dp),
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(top = 8.dp)
                                        ) {
                                            Text(
                                                text = if (nextReady) {
                                                    "Release for Next Article"
                                                } else {
                                                    "Scroll/pull up for Next Article · Swipe sideways for Full Article"
                                                },
                                                color = if (nextReady) WikiPalette.Accent else WikiPalette.TextDimmed,
                                                fontSize = 13.sp,
                                                fontWeight = FontWeight.Medium,
                                                modifier = Modifier.padding(14.dp)
                                            )
                                        }
                                    }
                                }

                                if (hasLongSummary && !atSummaryBottom) {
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
                                                modifier = Modifier.size(16.dp)
                                            )
                                        },
                                        label = { Text("Skip to End", color = WikiPalette.TextPrimary) },
                                        colors = AssistChipDefaults.assistChipColors(
                                            containerColor = WikiPalette.Surface
                                        ),
                                        modifier = Modifier
                                            .align(Alignment.TopStart)
                                            .padding(start = 22.dp, top = 4.dp)
                                    )
                                }
                            } else {
                                val flatBody = article.allBodySentences
                                LazyColumn(
                                    state = fullArticleListState,
                                    contentPadding = PaddingValues(
                                        start = 22.dp,
                                        end = 22.dp,
                                        top = 8.dp,
                                        bottom = 140.dp
                                    ),
                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                    modifier = Modifier.fillMaxSize()
                                ) {
                                    item(key = "full_header") {
                                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                            CanvasCard(
                                                bitmap = article.canvasBitmap,
                                                title = article.title
                                            )
                                            Text(
                                                text = article.title,
                                                color = WikiPalette.TextPrimary,
                                                fontFamily = FontFamily.Serif,
                                                fontSize = 30.sp,
                                                lineHeight = 36.sp,
                                                fontWeight = FontWeight.Bold
                                            )
                                            HorizontalDivider(color = WikiPalette.Divider)
                                        }
                                    }

                                    if (!article.isFullArticleLoaded) {
                                        item(key = "loading_full") {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                                modifier = Modifier.padding(vertical = 16.dp)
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
                                                    modifier = Modifier.padding(top = 12.dp, bottom = 2.dp)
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
                                                    }
                                                )
                                            }
                                            runningSentenceOffset += section.sentences.size
                                        }
                                    }
                                }
                            }

                            // Expandable TTS Popover anchored in the top-right corner
                            AnimatedVisibility(
                                visible = ttsExpanded,
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(top = 4.dp, end = 16.dp)
                            ) {
                                Surface(
                                    color = WikiPalette.Elevated,
                                    shape = RoundedCornerShape(22.dp),
                                    tonalElevation = 8.dp,
                                    modifier = Modifier.widthIn(min = 210.dp, max = 270.dp)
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
                                            text = "Voice",
                                            color = WikiPalette.TextDimmed,
                                            fontSize = 12.sp
                                        )

                                        if (voices.isEmpty()) {
                                            Text(
                                                text = "Default system voice",
                                                color = WikiPalette.TextPrimary,
                                                fontSize = 13.sp
                                            )
                                        } else {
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
                                                        imageVector = Icons.Rounded.RecordVoiceOver,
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
                }

                AppTab.SAVES -> {
                    LazyColumn(
                        contentPadding = PaddingValues(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 120.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        item(key = "downloads_header") {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "DOWNLOADS (${downloadedArticles.size})",
                                    color = WikiPalette.Accent,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    letterSpacing = 1.4.sp
                                )

                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    TextButton(
                                        onClick = { batchDownloadQueueAndSaved(batchCount = 3) },
                                        enabled = !isBatchDownloading,
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                                    ) {
                                        Text(
                                            text = if (isBatchDownloading) "Batching..." else "Batch Download (3)",
                                            color = WikiPalette.Accent,
                                            fontSize = 12.sp
                                        )
                                    }
                                }
                            }
                        }

                        if (downloadedArticles.isEmpty()) {
                            item(key = "empty_downloads") {
                                Text(
                                    text = "No downloaded articles yet. Tap Batch Download (3) or the download icon on an entry.",
                                    color = WikiPalette.TextDimmed,
                                    fontSize = 14.sp
                                )
                            }
                        } else {
                            itemsIndexed(downloadedArticles, key = { _, it -> "dl_${it.sourceUrl}" }) { _, item ->
                                ShelfArticleCard(
                                    article = item,
                                    badge = "DOWNLOADED",
                                    onOpen = {
                                        currentTab = AppTab.FEED
                                        activateArticle(item, autoPlay = true)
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
                                        activateArticle(item, autoPlay = true)
                                    },
                                    onRemove = {
                                        savedArticles.removeAll { it.sourceUrl == item.sourceUrl }
                                    }
                                )
                            }
                        }
                    }
                }

                AppTab.SETTINGS -> {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 24.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        SettingsHubCard(
                            title = "Personalization",
                            subtitle = "Topic preferences, swipe sensitivity, and reading rhythm (coming soon)"
                        )
                        SettingsHubCard(
                            title = "Licenses & Attribution",
                            subtitle = "Wikipedia CC BY-SA content attribution and open-source notices"
                        )
                        SettingsHubCard(
                            title = "App Info",
                            subtitle = "WikiCalmScroll v0.3 · Prefetch buffer: ${prefetchQueue.size}/3 ready"
                        )
                    }
                }
            }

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
private fun CanvasCard(
    bitmap: Bitmap?,
    title: String
) {
    Surface(
        color = WikiPalette.Surface,
        shape = RoundedCornerShape(22.dp),
        modifier = Modifier
            .fillMaxWidth()
            .height(280.dp)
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
                        modifier = Modifier.size(32.dp)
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
    }
}

@Composable
private fun SentenceRow(
    sentence: String,
    isCurrent: Boolean,
    isPast: Boolean,
    onClick: () -> Unit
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
        modifier = Modifier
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
