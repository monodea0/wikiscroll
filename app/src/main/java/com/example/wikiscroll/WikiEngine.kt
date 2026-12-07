package com.example.wikiscroll

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.BreakIterator
import java.util.Locale

data class WikiArticle(
    val title: String,
    val description: String,
    val sentences: List<String>,
    val sourceUrl: String
)

object SentenceSplitter {
    fun split(text: String, locale: Locale = Locale.US): List<String> {
        val cleaned = text.replace(Regex("\\s+"), " ").trim()
        if (cleaned.isEmpty()) return emptyList()

        val iterator = BreakIterator.getSentenceInstance(locale)
        iterator.setText(cleaned)

        val result = mutableListOf<String>()
        var start = iterator.first()
        var end = iterator.next()
        while (end != BreakIterator.DONE) {
            val sentence = cleaned.substring(start, end).trim()
            if (sentence.isNotEmpty()) {
                result.add(sentence)
            }
            start = end
            end = iterator.next()
        }
        return result
    }
}

class WikiRepository {
    suspend fun fetchRandomArticle(): Result<WikiArticle> = withContext(Dispatchers.IO) {
        runCatching {
            val summaryJson = httpGet("https://en.wikipedia.org/api/rest_v1/page/random/summary")
            val summaryObj = JSONObject(summaryJson)
            val title = summaryObj.getString("title")
            val description = summaryObj.optString("description", "")
            val pageUrl = summaryObj
                .optJSONObject("content_urls")
                ?.optJSONObject("desktop")
                ?.optString("page")
                ?: "https://en.wikipedia.org/wiki/${title.replace(" ", "_")}"

            val encodedTitle = URLEncoder.encode(title, "UTF-8")
            val actionUrl =
                "https://en.wikipedia.org/w/api.php?action=query&prop=extracts&exintro=1&explaintext=1&format=json&titles=$encodedTitle"
            val extractJson = httpGet(actionUrl)
            val pages = JSONObject(extractJson)
                .getJSONObject("query")
                .getJSONObject("pages")
            val firstKey = pages.keys().next()
            val fullExtract = pages.getJSONObject(firstKey)
                .optString("extract", summaryObj.optString("extract", ""))

            val sentences = SentenceSplitter.split(fullExtract)
            require(sentences.isNotEmpty()) { "Empty article extract returned." }

            WikiArticle(
                title = title,
                description = description,
                sentences = sentences,
                sourceUrl = pageUrl
            )
        }
    }

    private fun httpGet(urlString: String): String {
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8_000
            readTimeout = 8_000
            setRequestProperty("User-Agent", "WikiCalmScroll/0.1 (contact@example.com)")
        }
        return conn.inputStream.bufferedReader().use { it.readText() }
    }
}

interface SpeechEngine {
    val activeSentenceIndex: StateFlow<Int>
    val isSpeaking: StateFlow<Boolean>
    val isReady: StateFlow<Boolean>

    fun speakFrom(sentences: List<String>, startIndex: Int = 0)
    fun pauseOrStop()
    fun setSpeechRate(rate: Float)
    fun shutdown()
}

class AndroidTtsSpeechEngine(context: Context) : SpeechEngine {
    private val _activeSentenceIndex = MutableStateFlow(-1)
    override val activeSentenceIndex: StateFlow<Int> = _activeSentenceIndex.asStateFlow()

    private val _isSpeaking = MutableStateFlow(false)
    override val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    private val _isReady = MutableStateFlow(false)
    override val isReady: StateFlow<Boolean> = _isReady.asStateFlow()

    private var currentSentences: List<String> = emptyList()
    private var speechRate: Float = 1.0f
    private var tts: TextToSpeech? = null

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.US
                tts?.setSpeechRate(speechRate)
                attachListener()
                _isReady.value = true
            }
        }
    }

    private fun attachListener() {
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                val index = utteranceId?.removePrefix("sent_")?.toIntOrNull() ?: return
                _activeSentenceIndex.value = index
                _isSpeaking.value = true
            }

            override fun onDone(utteranceId: String?) {
                val index = utteranceId?.removePrefix("sent_")?.toIntOrNull() ?: return
                if (index >= currentSentences.lastIndex) {
                    _isSpeaking.value = false
                    _activeSentenceIndex.value = -1
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                _isSpeaking.value = false
            }
        })
    }

    override fun speakFrom(sentences: List<String>, startIndex: Int) {
        val engine = tts ?: return
        if (!_isReady.value || sentences.isEmpty()) return

        engine.stop()
        currentSentences = sentences
        val safeStart = startIndex.coerceIn(0, sentences.lastIndex)

        for (i in safeStart..sentences.lastIndex) {
            val queueMode = if (i == safeStart) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            engine.speak(sentences[i], queueMode, null, "sent_$i")
        }
    }

    override fun pauseOrStop() {
        tts?.stop()
        _isSpeaking.value = false
    }

    override fun setSpeechRate(rate: Float) {
        speechRate = rate.coerceIn(0.6f, 2.0f)
        tts?.setSpeechRate(speechRate)
    }

    override fun shutdown() {
        tts?.stop()
        tts?.shutdown()
        tts = null
    }
}
