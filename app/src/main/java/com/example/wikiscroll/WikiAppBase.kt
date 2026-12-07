package com.example.wikiscroll

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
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

    // false = summary card mode; true = full article mode
    var readingFullArticle by remember { mutableStateOf(false) }

    var autoScrollEnabled by remember { mutableStateOf(true) }
    var speechRate by remember { mutableFloatStateOf(1.0f) }
    var ttsExpanded by remember { mutableStateOf(false) }

    var reaction by remember { mutableStateOf(ReactionState.NONE) }
    val savedArticles = remember { mutableStateListOf<WikiArticle>() }

    val activeSentenceIndex by speechEngine.activeSentenceIndex.collectAsState()
    val isSpeaking by speechEngine.isSpeaking.collectAsState()
    val isTtsReady by speechEngine.isReady.collectAsState()
    val voices by speechEngine.availableVoices.collectAsState()
    val selectedVoiceId by speechEngine.selectedVoiceId.collectAsState()

    val summaryScrollState = rememberScrollState()
    val fullArticleListState = rememberLazyListState()
    val isFullDragging by fullArticleListState.interactionSource.collectIsDraggedAsState()

    val density = LocalDensity.current
    val normalPullThresholdPx = with(density) { 75.dp.toPx() }
    val highPullThresholdPx = with(density) { 210.dp.toPx() }
    var bottomPullAccumPx by remember { mutableFloatStateOf(0f) }

    val atSummaryBottom by remember {
        derivedStateOf {
            summaryScrollState.maxValue == 0 ||
                summaryScrollState.value >= summaryScrollState.maxValue - 8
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
            while (prefetchQueue.size < 3) {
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
        bottomPullAccumPx = 0f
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
            bottomPullAccumPx = 0f
            readingFullArticle = false

            if (prefetchQueue.isNotEmpty()) {
                val next = prefetchQueue.removeAt(0)
                activateArticle(next, autoPlay = autoPlay)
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
        bottomPullAccumPx = 0f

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

    LaunchedEffect(isTtsReady) {
        if (currentArticle == null) {
            advanceToNextArticle(autoPlay = isTtsReady)
        }
    }

    LaunchedEffect(isFullDragging) {
        if (isFullDragging && autoScrollEnabled) {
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
        speechRate = when (speechRate) {
            0.85f -> 1.0f
            1.0f -> 1.25f
            1.25f -> 1.5f
            else -> 0.85f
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
                    .padding(horizontal = 24.dp, vertical = 14.dp),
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

                if (currentTab == AppTab.FEED && readingFullArticle) {
                    AssistChip(
                        onClick = {
                            readingFullArticle = false
                            bottomPullAccumPx = 0f
                            currentArticle?.let {
                                if (isTtsReady) speechEngine.speakFrom(it.summarySentences, 0)
                            }
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Rounded.ArrowUpward,
                                contentDescription = null,
                                tint = WikiPalette.Accent,
                                modifier = Modifier.size(16.dp)
                            )
                        },
                        label = { Text("Summary", color = WikiPalette.Accent) }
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

                            if (!readingFullArticle) {
                                // SUMMARY CARD VIEW
                                Column(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .verticalScroll(summaryScrollState)
                                        .pointerInput(atSummaryBottom, article.sourceUrl) {
                                            detectVerticalDragGestures(
                                                onDragEnd = {
                                                    if (atSummaryBottom && bottomPullAccumPx < 0f) {
                                                        val pulled = abs(bottomPullAccumPx)
                                                        if (pulled >= highPullThresholdPx) {
                                                            openFullArticle()
                                                        } else if (pulled >= normalPullThresholdPx) {
                                                            advanceToNextArticle(autoPlay = true)
                                                        }
                                                    }
                                                    bottomPullAccumPx = 0f
                                                },
                                                onDragCancel = {
                                                    bottomPullAccumPx = 0f
                                                },
                                                onVerticalDrag = { _, dragAmount ->
                                                    if (atSummaryBottom && dragAmount < 0f) {
                                                        bottomPullAccumPx += dragAmount
                                                    } else if (dragAmount > 0f && bottomPullAccumPx < 0f) {
                                                        bottomPullAccumPx = (bottomPullAccumPx + dragAmount).coerceAtMost(0f)
                                                    }
                                                }
                                            )
                                        }
                                        .padding(start = 22.dp, end = 22.dp, top = 4.dp, bottom = 175.dp),
                                    verticalArrangement = Arrangement.spacedBy(14.dp)
                                ) {
                                    // Canvas shown immediately regardless of full-article load state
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

                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        FilterChip(
                                            selected = reaction == ReactionState.LIKED,
                                            onClick = {
                                                reaction = if (reaction == ReactionState.LIKED) {
                                                    ReactionState.NONE
                                                } else {
                                                    ReactionState.LIKED
                                                }
                                            },
                                            label = { Text("Like") },
                                            leadingIcon = {
                                                Icon(
                                                    imageVector = Icons.Rounded.ThumbUp,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(18.dp)
                                                )
                                            }
                                        )

                                        FilterChip(
                                            selected = reaction == ReactionState.DISLIKED,
                                            onClick = {
                                                reaction = if (reaction == ReactionState.DISLIKED) {
                                                    ReactionState.NONE
                                                } else {
                                                    ReactionState.DISLIKED
                                                }
                                            },
                                            label = { Text("Dislike") },
                                            leadingIcon = {
                                                Icon(
                                                    imageVector = Icons.Rounded.ThumbDown,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(18.dp)
                                                )
                                            }
                                        )

                                        FilterChip(
                                            selected = isSaved,
                                            onClick = {
                                                if (isSaved) {
                                                    savedArticles.removeAll { it.sourceUrl == article.sourceUrl }
                                                } else {
                                                    savedArticles.add(0, article)
                                                }
                                            },
                                            label = { Text(if (isSaved) "Saved" else "Save") },
                                            leadingIcon = {
                                                Icon(
                                                    imageVector = if (isSaved) {
                                                        Icons.Rounded.Bookmark
                                                    } else {
                                                        Icons.Rounded.BookmarkBorder
                                                    },
                                                    contentDescription = null,
                                                    modifier = Modifier.size(18.dp)
                                                )
                                            }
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

                                    // Bottom pull cue (active after reaching bottom of summary)
                                    if (atSummaryBottom) {
                                        val pullDepth = abs(bottomPullAccumPx)
                                        val cueText = when {
                                            pullDepth >= highPullThresholdPx -> "Release to open Full Article"
                                            pullDepth >= normalPullThresholdPx -> "Release for Next Article (pull higher for Full Article)"
                                            else -> "Pull up for Next Article · Pull high for Full Article"
                                        }
                                        Surface(
                                            color = WikiPalette.Surface,
                                            shape = RoundedCornerShape(14.dp),
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(top = 8.dp)
                                        ) {
                                            Text(
                                                text = cueText,
                                                color = if (pullDepth >= highPullThresholdPx) WikiPalette.Accent else WikiPalette.TextDimmed,
                                                fontSize = 13.sp,
                                                fontWeight = FontWeight.Medium,
                                                modifier = Modifier.padding(14.dp)
                                            )
                                        }
                                    }
                                }

                                // Skip to End chip when summary is longer than viewport and not at bottom yet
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
                                            .align(Alignment.TopEnd)
                                            .padding(end = 22.dp, top = 4.dp)
                                    )
                                }
                            } else {
                                // FULL ARTICLE VIEW
                                val flatBody = article.allBodySentences
                                LazyColumn(
                                    state = fullArticleListState,
                                    contentPadding = PaddingValues(
                                        start = 22.dp,
                                        end = 22.dp,
                                        top = 8.dp,
                                        bottom = 175.dp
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

                            // Expandable Floating TTS Button
                            Column(
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(end = 18.dp, bottom = 88.dp),
                                horizontalAlignment = Alignment.End
                            ) {
                                AnimatedVisibility(visible = ttsExpanded) {
                                    Surface(
                                        color = WikiPalette.Elevated,
                                        shape = RoundedCornerShape(22.dp),
                                        tonalElevation = 8.dp,
                                        modifier = Modifier
                                            .widthIn(min = 210.dp, max = 280.dp)
                                            .padding(bottom = 10.dp)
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
                                                    Text("${speechRate}x", color = WikiPalette.TextPrimary)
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

                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    SmallFloatingActionButton(
                                        onClick = { ttsExpanded = !ttsExpanded },
                                        shape = CircleShape,
                                        containerColor = WikiPalette.Elevated,
                                        contentColor = WikiPalette.Accent
                                    ) {
                                        Icon(
                                            imageVector = if (ttsExpanded) {
                                                Icons.Rounded.KeyboardArrowDown
                                            } else {
                                                Icons.Rounded.RecordVoiceOver
                                            },
                                            contentDescription = "TTS Speed and Voice"
                                        )
                                    }

                                    FloatingActionButton(
                                        onClick = { togglePlayPause() },
                                        shape = CircleShape,
                                        containerColor = WikiPalette.Accent,
                                        contentColor = WikiPalette.ButtonInk
                                    ) {
                                        Icon(
                                            imageVector = if (isSpeaking) {
                                                Icons.Rounded.Pause
                                            } else {
                                                Icons.Rounded.PlayArrow
                                            },
                                            contentDescription = if (isSpeaking) "Pause TTS" else "Play TTS"
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                AppTab.SAVES -> {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 24.dp, vertical = 12.dp)
                    ) {
                        if (savedArticles.isEmpty()) {
                            Text(
                                text = "No saved articles yet. Tap Save on any summary card to keep it here.",
                                color = WikiPalette.TextDimmed,
                                fontSize = 15.sp
                            )
                        } else {
                            LazyColumn(
                                contentPadding = PaddingValues(bottom = 110.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                itemsIndexed(savedArticles) { _, item ->
                                    Surface(
                                        color = WikiPalette.Surface,
                                        shape = RoundedCornerShape(16.dp),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable {
                                                currentTab = AppTab.FEED
                                                activateArticle(item, autoPlay = true)
                                            }
                                    ) {
                                        Column(modifier = Modifier.padding(16.dp)) {
                                            Text(
                                                text = item.title,
                                                color = WikiPalette.TextPrimary,
                                                fontWeight = FontWeight.SemiBold,
                                                fontSize = 17.sp
                                            )
                                            if (item.description.isNotBlank()) {
                                                Spacer(Modifier.height(4.dp))
                                                Text(
                                                    text = item.description,
                                                    color = WikiPalette.TextDimmed,
                                                    fontSize = 13.sp
                                                )
                                            }
                                        }
                                    }
                                }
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
                            subtitle = "Topic preferences, pull-depth tuning, and reading rhythm (coming soon)"
                        )
                        SettingsHubCard(
                            title = "Licenses & Attribution",
                            subtitle = "Wikipedia CC BY-SA content attribution and open-source notices"
                        )
                        SettingsHubCard(
                            title = "App Info",
                            subtitle = "WikiCalmScroll v0.3"
                        )
                    }
                }
            }

            // Super-rounded icon-only floating island (wider than tall, sleek pill)
            Surface(
                color = WikiPalette.Surface,
                shape = CircleShape,
                tonalElevation = 8.dp,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(bottom = 14.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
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
                                .size(width = 48.dp, height = 38.dp)
                                .clip(CircleShape)
                                .background(
                                    if (selected) WikiPalette.HighlightBg else Color.Transparent
                                )
                                .clickable { currentTab = tab }
                        ) {
                            Icon(
                                imageVector = icon,
                                contentDescription = tab.title,
                                tint = if (selected) WikiPalette.Accent else WikiPalette.TextDimmed,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }
            }
        }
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
