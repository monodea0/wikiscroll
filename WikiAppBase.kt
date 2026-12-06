package com.example.wikiscroll

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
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

private object WikiPalette {
    val Background = Color(0xFF141210)
    val Surface = Color(0xFF1E1B18)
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

    var article by remember { mutableStateOf<WikiArticle?>(null) }
    var isLoading by remember { mutableStateOf(true) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var autoScrollEnabled by remember { mutableStateOf(true) }
    var speechRate by remember { mutableFloatStateOf(1.0f) }

    val activeSentenceIndex by speechEngine.activeSentenceIndex.collectAsState()
    val isSpeaking by speechEngine.isSpeaking.collectAsState()
    val isTtsReady by speechEngine.isReady.collectAsState()

    val listState = rememberLazyListState()
    val isUserDragging by listState.interactionSource.collectIsDraggedAsState()

    LaunchedEffect(isUserDragging) {
        if (isUserDragging && autoScrollEnabled) {
            autoScrollEnabled = false
        }
    }

    LaunchedEffect(activeSentenceIndex, autoScrollEnabled) {
        if (autoScrollEnabled && activeSentenceIndex >= 0) {
            listState.animateScrollToItem(
                index = activeSentenceIndex + 1,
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

            repository.fetchRandomArticle()
                .onSuccess { fetched ->
                    article = fetched
                    isLoading = false
                    listState.scrollToItem(0)
                    if (autoPlay && isTtsReady) {
                        speechEngine.speakFrom(fetched.sentences, 0)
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

    Scaffold(
        containerColor = WikiPalette.Background,
        bottomBar = {
            Surface(color = WikiPalette.Surface, tonalElevation = 4.dp) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            val current = article ?: return@OutlinedButton
                            if (isSpeaking) {
                                speechEngine.pauseOrStop()
                            } else {
                                val resumeFrom = activeSentenceIndex.coerceAtLeast(0)
                                autoScrollEnabled = true
                                speechEngine.speakFrom(current.sentences, resumeFrom)
                            }
                        }
                    ) {
                        Text(
                            text = if (isSpeaking) "Pause" else "Listen",
                            color = WikiPalette.Accent
                        )
                    }

                    TextButton(
                        onClick = {
                            speechRate = when (speechRate) {
                                1.0f -> 1.25f
                                1.25f -> 1.5f
                                1.5f -> 0.85f
                                else -> 1.0f
                            }
                            speechEngine.setSpeechRate(speechRate)
                            val current = article
                            if (isSpeaking && current != null) {
                                speechEngine.speakFrom(
                                    current.sentences,
                                    activeSentenceIndex.coerceAtLeast(0)
                                )
                            }
                        }
                    ) {
                        Text("${speechRate}x", color = WikiPalette.TextPrimary)
                    }

                    Button(
                        onClick = { loadNextArticle(autoPlay = true) },
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = WikiPalette.Accent,
                            contentColor = WikiPalette.ButtonInk
                        )
                    ) {
                        Text("Next Rabbit Hole", fontWeight = FontWeight.SemiBold)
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
                    LazyColumn(
                        state = listState,
                        contentPadding = PaddingValues(
                            start = 24.dp,
                            end = 24.dp,
                            top = 32.dp,
                            bottom = 140.dp
                        ),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        item {
                            Column(modifier = Modifier.padding(bottom = 12.dp)) {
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
                                HorizontalDivider(
                                    modifier = Modifier.padding(top = 20.dp),
                                    color = WikiPalette.Divider
                                )
                            }
                        }

                        itemsIndexed(currentArticle.sentences) { index, sentence ->
                            val isCurrent = index == activeSentenceIndex
                            val highlightBg by animateColorAsState(
                                targetValue = if (isCurrent) WikiPalette.HighlightBg else Color.Transparent,
                                label = "sentenceHighlight"
                            )
                            val sentenceColor by animateColorAsState(
                                targetValue = when {
                                    isCurrent -> WikiPalette.Accent
                                    activeSentenceIndex >= 0 && index < activeSentenceIndex -> WikiPalette.TextDimmed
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
                                    .clickable {
                                        autoScrollEnabled = true
                                        speechEngine.speakFrom(currentArticle.sentences, index)
                                    }
                                    .padding(horizontal = 12.dp, vertical = 8.dp)
                            )
                        }
                    }

                    if (!autoScrollEnabled && isSpeaking) {
                        AssistChip(
                            onClick = { autoScrollEnabled = true },
                            label = { Text("Resume Auto-Scroll", color = WikiPalette.Accent) },
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = 12.dp)
                        )
                    }
                }
            }
        }
    }
}
