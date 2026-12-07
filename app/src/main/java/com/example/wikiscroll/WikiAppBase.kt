package com.example.wikiscroll

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

private enum class AppTab(val label: String) {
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

    var article by remember { mutableStateOf<WikiArticle?>(null) }
    var isLoading by remember { mutableStateOf(true) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    var autoScrollEnabled by remember { mutableStateOf(true) }
    var speechRate by remember { mutableFloatStateOf(1.0f) }
    var ttsExpanded by remember { mutableStateOf(false) }

    // Reaction & saved shelf state (stubbed locally for now)
    var reaction by remember { mutableStateOf(ReactionState.NONE) }
    val savedArticles = remember { mutableStateListOf<WikiArticle>() }

    val activeSentenceIndex by speechEngine.activeSentenceIndex.collectAsState()
    val isSpeaking by speechEngine.isSpeaking.collectAsState()
    val isTtsReady by speechEngine.isReady.collectAsState()
    val voices by speechEngine.availableVoices.collectAsState()
    val selectedVoiceId by speechEngine.selectedVoiceId.collectAsState()

    val listState = rememberLazyListState()
    val isUserDragging by listState.interactionSource.collectIsDraggedAsState()

    val introCount = article?.introSentences?.size ?: 0
    // LazyColumn indices:
    // 0: Header + intro sentences [1 .. introCount]
    // introCount + 1: End-of-intro divider & "Full Article" marker
    // introCount + 2 .. : bodySentences
    val introEndItemIndex = (introCount + 1).coerceAtLeast(1)
    val isLongIntro = introCount >= 4
    val pastIntroBottom by remember {
        derivedStateOf {
            listState.firstVisibleItemIndex >= introEndItemIndex
        }
    }

    LaunchedEffect(isUserDragging) {
        if (isUserDragging && autoScrollEnabled) {
            autoScrollEnabled = false
        }
    }

    LaunchedEffect(activeSentenceIndex, autoScrollEnabled, introCount) {
        if (autoScrollEnabled && activeSentenceIndex >= 0 && article != null) {
            val targetLazyIndex = if (activeSentenceIndex < introCount) {
                activeSentenceIndex + 1
            } else {
                activeSentenceIndex + 2
            }
            listState.animateScrollToItem(
                index = targetLazyIndex,
                scrollOffset = -180
            )
        }
    }

    fun loadNextArticle(autoPlay: Boolean = true) {
        scope.launch {
            speechEngine.pauseOrStop()
            isLoading = true
            errorMessage = null
            autoScrollEnabled = true
            reaction = ReactionState.NONE

            repository.fetchRandomArticle()
                .onSuccess { fetched ->
                    article = fetched
                    isLoading = false
                    listState.scrollToItem(0)
                    if (autoPlay && isTtsReady) {
                        speechEngine.speakFrom(fetched.allSentences, 0)
                    }
                }
                .onFailure { err ->
                    isLoading = false
                    errorMessage = err.message ?: "Failed to load article."
                }
        }
    }

    LaunchedEffect(isTtsReady) {
        if (article == null) {
            loadNextArticle(autoPlay = isTtsReady)
        }
    }

    fun togglePlayPause() {
        val current = article ?: return
        if (isSpeaking) {
            speechEngine.pauseOrStop()
        } else {
            val resumeFrom = activeSentenceIndex.coerceAtLeast(0)
            autoScrollEnabled = true
            speechEngine.speakFrom(current.allSentences, resumeFrom)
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
        val current = article
        if (isSpeaking && current != null) {
            speechEngine.speakFrom(current.allSentences, activeSentenceIndex.coerceAtLeast(0))
        }
    }

    Scaffold(
        containerColor = WikiPalette.Background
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
                                Button(onClick = { loadNextArticle(autoPlay = true) }) {
                                    Text("Retry")
                                }
                            }
                        }

                        article != null -> {
                            val currentArticle = article!!
                            val isSaved = savedArticles.any { it.sourceUrl == currentArticle.sourceUrl }

                            LazyColumn(
                                state = listState,
                                contentPadding = PaddingValues(
                                    start = 24.dp,
                                    end = 24.dp,
                                    top = 32.dp,
                                    bottom = 170.dp
                                ),
                                verticalArrangement = Arrangement.spacedBy(14.dp),
                                modifier = Modifier.fillMaxSize()
                            ) {
                                // Index 0: Title, description, and Like / Dislike / Save bar
                                item(key = "header") {
                                    Column(modifier = Modifier.padding(bottom = 8.dp)) {
                                        Text(
                                            text = "WIKIPEDIA ARCHIVE",
                                            color = WikiPalette.Accent,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold,
                                            letterSpacing = 1.5.sp
                                        )
                                        Spacer(Modifier.height(8.dp))
                                        Text(
                                            text = currentArticle.title,
                                            color = WikiPalette.TextPrimary,
                                            fontFamily = FontFamily.Serif,
                                            fontSize = 30.sp,
                                            lineHeight = 36.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                        if (currentArticle.description.isNotBlank()) {
                                            Spacer(Modifier.height(6.dp))
                                            Text(
                                                text = currentArticle.description,
                                                color = WikiPalette.TextDimmed,
                                                fontSize = 15.sp
                                            )
                                        }

                                        Spacer(Modifier.height(16.dp))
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
                                                        savedArticles.removeAll { it.sourceUrl == currentArticle.sourceUrl }
                                                    } else {
                                                        savedArticles.add(0, currentArticle)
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

                                        HorizontalDivider(
                                            modifier = Modifier.padding(top = 18.dp),
                                            color = WikiPalette.Divider
                                        )
                                    }
                                }

                                // Intro sentences: indices [1 .. introCount]
                                itemsIndexed(currentArticle.introSentences) { idx, sentence ->
                                    val globalIdx = idx + 1
                                    SentenceRow(
                                        sentence = sentence,
                                        isCurrent = activeSentenceIndex == globalIdx,
                                        isPast = activeSentenceIndex >= 0 && globalIdx < activeSentenceIndex,
                                        onClick = {
                                            autoScrollEnabled = true
                                            speechEngine.speakFrom(currentArticle.allSentences, globalIdx)
                                        }
                                    )
                                }

                                // Bottom of intro -> transition into heavy article
                                item(key = "intro_end") {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 24.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally
                                    ) {
                                        HorizontalDivider(color = WikiPalette.Divider)
                                        Spacer(Modifier.height(14.dp))
                                        Text(
                                            text = "END OF INTRO · SCROLL FOR FULL ARTICLE",
                                            color = WikiPalette.Accent,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold,
                                            letterSpacing = 1.2.sp
                                        )
                                        if (currentArticle.bodySentences.isEmpty()) {
                                            Spacer(Modifier.height(6.dp))
                                            Text(
                                                text = "No additional sections available for this entry.",
                                                color = WikiPalette.TextDimmed,
                                                fontSize = 13.sp
                                            )
                                        }
                                    }
                                }

                                // Full article body sentences
                                itemsIndexed(currentArticle.bodySentences) { idx, sentence ->
                                    val globalIdx = introCount + idx
                                    SentenceRow(
                                        sentence = sentence,
                                        isCurrent = activeSentenceIndex == globalIdx,
                                        isPast = activeSentenceIndex >= 0 && globalIdx < activeSentenceIndex,
                                        onClick = {
                                            autoScrollEnabled = true
                                            speechEngine.speakFrom(currentArticle.allSentences, globalIdx)
                                        }
                                    )
                                }
                            }

                            // Top floating chips: Resume Auto-Scroll & Skip to End (for long intros)
                            Row(
                                modifier = Modifier
                                    .align(Alignment.TopCenter)
                                    .statusBarsPadding()
                                    .padding(top = 10.dp, start = 16.dp, end = 16.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                if (!autoScrollEnabled && isSpeaking) {
                                    AssistChip(
                                        onClick = { autoScrollEnabled = true },
                                        label = { Text("Resume Scroll", color = WikiPalette.Accent) },
                                        colors = AssistChipDefaults.assistChipColors(
                                            containerColor = WikiPalette.Surface
                                        )
                                    )
                                }

                                if (isLongIntro && !pastIntroBottom) {
                                    AssistChip(
                                        onClick = {
                                            autoScrollEnabled = false
                                            scope.launch {
                                                listState.animateScrollToItem(introEndItemIndex)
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
                                        )
                                    )
                                }
                            }

                            // Expandable Floating TTS Button (above the floating tab island)
                            Column(
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(end = 18.dp, bottom = 92.dp),
                                horizontalAlignment = Alignment.End
                            ) {
                                AnimatedVisibility(visible = ttsExpanded) {
                                    Surface(
                                        color = WikiPalette.Elevated,
                                        shape = RoundedCornerShape(20.dp),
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
                                                            .clip(RoundedCornerShape(10.dp))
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
                            .padding(horizontal = 24.dp, vertical = 36.dp)
                    ) {
                        Text(
                            text = "SAVED & DOWNLOADS",
                            color = WikiPalette.Accent,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.5.sp
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = "Reading Shelf",
                            color = WikiPalette.TextPrimary,
                            fontFamily = FontFamily.Serif,
                            fontSize = 28.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(Modifier.height(16.dp))

                        if (savedArticles.isEmpty()) {
                            Text(
                                text = "No saved articles yet. Tap Save on any article in Feed to keep it here.",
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
                                        shape = RoundedCornerShape(14.dp),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable {
                                                speechEngine.pauseOrStop()
                                                article = item
                                                isLoading = false
                                                errorMessage = null
                                                currentTab = AppTab.FEED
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
                            .padding(horizontal = 24.dp, vertical = 36.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        Text(
                            text = "PREFERENCES & INFO",
                            color = WikiPalette.Accent,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.5.sp
                        )
                        Text(
                            text = "Settings",
                            color = WikiPalette.TextPrimary,
                            fontFamily = FontFamily.Serif,
                            fontSize = 28.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(Modifier.height(4.dp))

                        SettingsHubCard(
                            title = "Personalization",
                            subtitle = "Topic filters, reading cadence, and visual calm options (coming soon)"
                        )
                        SettingsHubCard(
                            title = "Licenses & Attribution",
                            subtitle = "Wikipedia CC BY-SA content attribution and open-source notices"
                        )
                        SettingsHubCard(
                            title = "App Info",
                            subtitle = "WikiCalmScroll v0.2"
                        )
                    }
                }
            }

            // Floating Tab Island: Feed, Saves, Settings
            Surface(
                color = WikiPalette.Surface,
                shape = CircleShape,
                tonalElevation = 8.dp,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(horizontal = 24.dp, vertical = 14.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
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

                        Row(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(
                                    if (selected) WikiPalette.HighlightBg else Color.Transparent
                                )
                                .clickable { currentTab = tab }
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = icon,
                                contentDescription = tab.label,
                                tint = if (selected) WikiPalette.Accent else WikiPalette.TextDimmed,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = tab.label,
                                color = if (selected) WikiPalette.Accent else WikiPalette.TextPrimary,
                                fontSize = 13.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                            )
                        }
                    }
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
        fontSize = 20.sp,
        lineHeight = 31.sp,
        fontWeight = if (isCurrent) FontWeight.Medium else FontWeight.Normal,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(highlightBg)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp)
    )
}

@Composable
private fun SettingsHubCard(
    title: String,
    subtitle: String
) {
    Surface(
        color = WikiPalette.Surface,
        shape = RoundedCornerShape(14.dp),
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
