package com.example.wikiscroll

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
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

data class TtsVoiceOption(
    val id: String,
    val label: String
)

data class WikiArticle(
    val title: String,
    val description: String,
    val introSentences: List<String>,
    val bodySentences: List<String>,
    val sourceUrl: String
) {
    val allSentences: List<String>
        get() = introSentences + bodySentences
}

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

            // 1. Intro extract
            val introUrl =
                "https://en.wikipedia.org/w/api.php?action=query&prop=extracts&exintro=1&explaintext=1&format=json&titles=$encodedTitle"
            val introJson = httpGet(introUrl)
            val introPages = JSONObject(introJson).getJSONObject("query").getJSONObject("pages")
            val introKey = introPages.keys().next()
            val introRaw = introPages.getJSONObject(introKey)
                .optString("extract", summaryObj.optString("extract", ""))

            // 2. Full extract (intro + sections)
            val fullUrl =
                "https://en.wikipedia.org/w/api.php?action=query&prop=extracts&explaintext=1&format=json&titles=$encodedTitle"
            val fullJson = httpGet(fullUrl)
            val fullPages = JSONObject(fullJson).getJSONObject("query").getJSONObject("pages")
            val fullKey = fullPages.keys().next()
            val fullRaw = fullPages.getJSONObject(fullKey).optString("extract", introRaw)

            val bodyRemainder = if (fullRaw.startsWith(introRaw) && fullRaw.length > introRaw.length) {
                fullRaw.substring(introRaw.length)
            } else {
                ""
            }

            val introSentences = SentenceSplitter.split(introRaw)
            val bodySentences = SentenceSplitter.split(bodyRemainder)
                .filterNot { it.startsWith("==") && it.endsWith("==") }

            require(introSentences.isNotEmpty() || bodySentences.isNotEmpty()) {
                "Empty article extract returned."
            }

            WikiArticle(
                title = title,
                description = description,
                introSentences = introSentences,
                bodySentences = bodySentences,
                sourceUrl = pageUrl
            )
        }
    }

    private fun httpGet(urlString: String): String {
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8_000
            readTimeout = 8_000
            setRequestProperty("User-Agent", "WikiCalmScroll/0.2 (contact@example.com)")
        }
        return conn.inputStream.bufferedReader().use { it.readText() }
    }
}

interface SpeechEngine {
    val activeSentenceIndex: StateFlow<Int>
    val isSpeaking: StateFlow<Boolean>
    val isReady: StateFlow<Boolean>
    val availableVoices: StateFlow<List<TtsVoiceOption>>
    val selectedVoiceId: StateFlow<String?>

    fun speakFrom(sentences: List<String>, startIndex: Int = 0)
    fun pauseOrStop()
    fun setSpeechRate(rate: Float)
    fun setVoice(voiceId: String)
    fun shutdown()
}

class AndroidTtsSpeechEngine(context: Context) : SpeechEngine {
    private val _activeSentenceIndex = MutableStateFlow(-1)
    override val activeSentenceIndex: StateFlow<Int> = _activeSentenceIndex.asStateFlow()

    private val _isSpeaking = MutableStateFlow(false)
    override val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    private val _isReady = MutableStateFlow(false)
    override val isReady: StateFlow<Boolean> = _isReady.asStateFlow()

    private val _availableVoices = MutableStateFlow<List<TtsVoiceOption>>(emptyList())
    override val availableVoices: StateFlow<List<TtsVoiceOption>> = _availableVoices.asStateFlow()

    private val _selectedVoiceId = MutableStateFlow<String?>(null)
    override val selectedVoiceId: StateFlow<String?> = _selectedVoiceId.asStateFlow()

    private var voicesById: Map<String, Voice> = emptyMap()
    private var currentSentences: List<String> = emptyList()
    private var speechRate: Float = 1.0f
    private var tts: TextToSpeech? = null

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.US
                tts?.setSpeechRate(speechRate)
                loadVoices()
                attachListener()
                _isReady.value = true
            }
        }
    }

    private fun loadVoices() {
        val engine = tts ?: return
        val voiceSet = engine.voices.orEmpty()
        val mapped = voiceSet
            .filter { !it.isNetworkConnectionRequired }
            .sortedWith(
                compareBy<Voice> { if (it.locale.language == "en") 0 else 1 }
                    .thenBy { it.locale.displayName }
                    .thenBy { it.name }
            )
            .take(24)

        voicesById = mapped.associateBy { it.name }
        _availableVoices.value = mapped.mapIndexed { idx, voice ->
            val shortName = voice.name.substringAfterLast("#").substringAfterLast("-")
            TtsVoiceOption(
                id = voice.name,
                label = "${voice.locale.language.uppercase()} · $shortName (${idx + 1})"
            )
        }

        val current = engine.voice
        if (current != null) {
            _selectedVoiceId.value = current.name
        } else if (mapped.isNotEmpty()) {
            engine.voice = mapped.first()
            _selectedVoiceId.value = mapped.first().name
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

    override fun setVoice(voiceId: String) {
        val voice = voicesById[voiceId] ?: return
        tts?.voice = voice
        _selectedVoiceId.value = voiceId
    }

    override fun shutdown() {
        tts?.stop()
        tts?.shutdown()
        tts = null
    }
}
