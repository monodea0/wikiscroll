package com.example.wikiscroll

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import kotlin.random.Random

enum class FeedMode(val label: String) {
    FUN_FACTS("Fun Facts"),
    TRUE_RANDOM("True Random")
}

data class TtsVoiceOption(
    val id: String,
    val label: String,
    val isSystemDefault: Boolean = false
)

data class WikiSection(
    val heading: String,
    val sentences: List<String>
)

data class WikiArticle(
    val title: String,
    val description: String,
    val sourceBadge: String = "WIKIPEDIA",
    val summarySentences: List<String>,
    val tags: List<String> = emptyList(),
    val canvasUrl: String?,
    val canvasBitmap: Bitmap? = null,
    val fullSections: List<WikiSection> = emptyList(),
    val isFullArticleLoaded: Boolean = false,
    val isDownloaded: Boolean = false,
    val sourceUrl: String
) {
    val allBodySentences: List<String>
        get() = fullSections.flatMap { it.sentences }
}

object SentenceSplitter {
    private val protectedAbbreviations = listOf(
        "No." to "No\u0000",
        "Mr." to "Mr\u0000",
        "Mrs." to "Mrs\u0000",
        "Ms." to "Ms\u0000",
        "Dr." to "Dr\u0000",
        "Prof." to "Prof\u0000",
        "St." to "St\u0000",
        "vs." to "vs\u0000",
        "etc." to "etc\u0000",
        "e.g." to "eg\u0000",
        "i.e." to "ie\u0000"
    )

    fun split(text: String, locale: Locale = Locale.US): List<String> {
        var prepared = text.replace(Regex("<[^>]+>"), " ")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#039;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (prepared.isEmpty()) return emptyList()

        for ((abbr, token) in protectedAbbreviations) {
            prepared = prepared.replace(abbr, token, ignoreCase = false)
        }

        val iterator = BreakIterator.getSentenceInstance(locale)
        iterator.setText(prepared)

        val result = mutableListOf<String>()
        var start = iterator.first()
        var end = iterator.next()
        while (end != BreakIterator.DONE) {
            val restored = prepared.substring(start, end)
                .replace('\u0000', '.')
                .trim()
            if (restored.isNotEmpty()) {
                result.add(restored)
            }
            start = end
            end = iterator.next()
        }
        return result
    }
}

class WikiRepository {
    private val appUserAgent = "WikiScroll/0.7 (Android; https://github.com/wikiscroll)"

    suspend fun fetchNextArticleForMode(
        mode: FeedMode,
        excludedUrls: Set<String>
    ): Result<WikiArticle> = withContext(Dispatchers.IO) {
        when (mode) {
            FeedMode.TRUE_RANDOM -> fetchRandomSummaryArticle()
            FeedMode.FUN_FACTS -> fetchFunFactArticle(excludedUrls)
        }
    }

    private suspend fun fetchFunFactArticle(excludedUrls: Set<String>): Result<WikiArticle> {
        val providers = listOf(
            { fetchFeaturedFeedFunFact("DYK") },
            { fetchFeaturedFeedFunFact("ON_THIS_DAY") },
            { fetchUnusualWikiArticle() },
            { fetchFeaturedFeedFunFact("POTD") },
            { fetchNasaApodFact() },
            { fetchRssFunFact("https://www.atlasobscura.com/feeds/latest.rss", "ATLAS OBSCURA") },
            { fetchRssFunFact("https://www.smithsonianmag.com/rss/smart-news/", "SMITHSONIAN") }
        ).shuffled()

        for (provider in providers) {
            val res = provider().getOrNull()
            if (res != null && res.sourceUrl !in excludedUrls) {
                return Result.success(res)
            }
        }
        return fetchRandomSummaryArticle()
    }

    private fun fetchFeaturedFeedFunFact(kind: String): Result<WikiArticle> {
        return runCatching {
            val cal = Calendar.getInstance()
            cal.add(Calendar.DAY_OF_YEAR, -Random.nextInt(0, 7))
            val datePath = SimpleDateFormat("yyyy/MM/dd", Locale.US).format(cal.time)
            val jsonStr = httpGet("https://en.wikipedia.org/api/rest_v1/feed/featured/$datePath")
            val root = JSONObject(jsonStr)

            when (kind) {
                "DYK" -> {
                    val dykArr = root.optJSONArray("dyk") ?: error("No DYK items")
                    val item = dykArr.getJSONObject(Random.nextInt(dykArr.length()))
                    val factText = item.optString("text", "")
                    val firstPage = item.optJSONArray("pages")?.optJSONObject(0)
                    val wikiTitle = firstPage?.optString("title")?.replace("_", " ") ?: "Did you know"
                    buildWikiFact(
                        title = wikiTitle,
                        description = "Wikipedia · Did You Know",
                        badge = "WIKIPEDIA DYK",
                        leadFact = factText,
                        pageObj = firstPage
                    )
                }

                "ON_THIS_DAY" -> {
                    val otdArr = root.optJSONArray("onthisday") ?: error("No On This Day items")
                    val item = otdArr.getJSONObject(Random.nextInt(otdArr.length()))
                    val year = item.optInt("year", 0)
                    val factText = item.optString("text", "")
                    val firstPage = item.optJSONArray("pages")?.optJSONObject(0)
                    val wikiTitle = firstPage?.optString("title")?.replace("_", " ") ?: "On This Day"
                    buildWikiFact(
                        title = wikiTitle,
                        description = if (year > 0) "On This Day · $year" else "On This Day",
                        badge = "ON THIS DAY",
                        leadFact = if (year > 0) "In $year: $factText" else factText,
                        pageObj = firstPage
                    )
                }

                else -> {
                    val potd = root.optJSONObject("potd") ?: error("No POTD item")
                    val caption = potd.optJSONObject("caption")?.optString("text", "") ?: ""
                    val title = potd.optJSONObject("title")?.optString("text", "Picture of the Day")
                        ?.replace("_", " ") ?: "Picture of the Day"
                    val imgUrl = potd.optJSONObject("image")?.optString("source")
                        ?.takeIf { it.isNotBlank() }
                        ?: potd.optJSONObject("thumbnail")?.optString("source")?.takeIf { it.isNotBlank() }
                    val pageUrl = potd.optJSONObject("content_urls")
                        ?.optJSONObject("desktop")
                        ?.optString("page")
                        ?: "https://commons.wikimedia.org/"

                    val sentences = SentenceSplitter.split(caption).ifEmpty { listOf(caption) }
                    val bitmap = resolveBitmapWithFallback(imgUrl, title)
                    WikiArticle(
                        title = title,
                        description = "Wikimedia Commons · Picture of the Day",
                        sourceBadge = "WIKIMEDIA POTD",
                        summarySentences = sentences,
                        canvasUrl = imgUrl,
                        canvasBitmap = bitmap,
                        fullSections = listOf(WikiSection("Overview", sentences)),
                        isFullArticleLoaded = true,
                        sourceUrl = pageUrl
                    )
                }
            }
        }
    }

    private fun fetchUnusualWikiArticle(): Result<WikiArticle> {
        return runCatching {
            val url =
                "https://en.wikipedia.org/w/api.php?action=query&list=categorymembers&cmtitle=Category:Wikipedia_unusual_articles&cmlimit=60&cmnamespace=0&format=json"
            val jsonStr = httpGet(url)
            val members = JSONObject(jsonStr).getJSONObject("query").getJSONArray("categorymembers")
            require(members.length() > 0) { "No unusual articles found" }

            val picked = members.getJSONObject(Random.nextInt(members.length()))
            val title = picked.getString("title")
            fetchWikiArticleByTitle(title, "UNUSUAL WIKIPEDIA").getOrThrow()
        }
    }

    private fun fetchNasaApodFact(): Result<WikiArticle> {
        return runCatching {
            val jsonStr = httpGet("https://api.nasa.gov/planetary/apod?api_key=DEMO_KEY")
            val obj = JSONObject(jsonStr)
            val title = obj.optString("title", "Astronomy Picture of the Day")
            val explanation = obj.optString("explanation", "")
            val imgUrl = if (obj.optString("media_type") == "image") {
                obj.optString("hdurl").takeIf { it.isNotBlank() } ?: obj.optString("url").takeIf { it.isNotBlank() }
            } else {
                null
            }
            val sentences = SentenceSplitter.split(explanation)
            require(sentences.isNotEmpty()) { "Empty APOD explanation" }

            val bitmap = resolveBitmapWithFallback(imgUrl, title)
            WikiArticle(
                title = title,
                description = "NASA · Astronomy Picture of the Day",
                sourceBadge = "NASA APOD",
                summarySentences = sentences,
                canvasUrl = imgUrl,
                canvasBitmap = bitmap,
                fullSections = listOf(WikiSection("Astronomy Notes", sentences)),
                isFullArticleLoaded = true,
                sourceUrl = "https://apod.nasa.gov/apod/astropix.html"
            )
        }
    }

    private fun fetchRssFunFact(rssUrl: String, badge: String): Result<WikiArticle> {
        return runCatching {
            val xml = httpGet(rssUrl)
            val itemBlock = Regex("<item>([\\s\\S]*?)</item>")
                .findAll(xml)
                .toList()
                .shuffled()
                .firstOrNull()
                ?.groupValues
                ?.get(1)
                ?: error("No RSS items")

            fun extractTag(tag: String): String {
                val cdata = Regex("<$tag[^>]*><!\\[CDATA\\[([\\s\\S]*?)\\]\\]></$tag>")
                    .find(itemBlock)?.groupValues?.get(1)
                if (cdata != null) return cdata.trim()
                return Regex("<$tag[^>]*>([\\s\\S]*?)</$tag>")
                    .find(itemBlock)?.groupValues?.get(1)?.trim() ?: ""
            }

            val rawTitle = extractTag("title")
            val rawDesc = extractTag("description")
            val link = extractTag("link").ifBlank { "https://en.wikipedia.org" }

            val cleanTitle = rawTitle.replace(Regex("<[^>]+>"), "").trim()
            val cleanText = SentenceSplitter.split(rawDesc)
            require(cleanTitle.isNotBlank() && cleanText.isNotEmpty()) { "Invalid RSS item" }

            val mediaUrl = Regex("(?:url|src)=[\"']([^\"']+\\.(?:jpg|jpeg|png|webp)[^\"']*)[\"']", RegexOption.IGNORE_CASE)
                .find(itemBlock)?.groupValues?.get(1)
                ?: Regex("(?:url|src)=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
                    .find(rawDesc)?.groupValues?.get(1)

            val bitmap = resolveBitmapWithFallback(mediaUrl, cleanTitle)

            WikiArticle(
                title = cleanTitle,
                description = badge.lowercase(Locale.US).replaceFirstChar { it.uppercase(Locale.US) },
                sourceBadge = badge,
                summarySentences = cleanText,
                canvasUrl = mediaUrl,
                canvasBitmap = bitmap,
                fullSections = listOf(WikiSection("Overview", cleanText)),
                isFullArticleLoaded = true,
                sourceUrl = link
            )
        }
    }

    private fun buildWikiFact(
        title: String,
        description: String,
        badge: String,
        leadFact: String,
        pageObj: JSONObject?
    ): WikiArticle {
        val pageUrl = pageObj
            ?.optJSONObject("content_urls")
            ?.optJSONObject("desktop")
            ?.optString("page")
            ?: "https://en.wikipedia.org/wiki/${URLEncoder.encode(title.replace(" ", "_"), "UTF-8")}"

        val thumbUrl = pageObj
            ?.optJSONObject("thumbnail")
            ?.optString("source")
            ?.takeIf { it.isNotBlank() }
            ?: pageObj
                ?.optJSONObject("originalimage")
                ?.optString("source")
                ?.takeIf { it.isNotBlank() }

        val bitmap = resolveBitmapWithFallback(thumbUrl, title)
        val leadSentences = SentenceSplitter.split(leadFact).ifEmpty { listOf(leadFact) }

        return WikiArticle(
            title = title,
            description = description,
            sourceBadge = badge,
            summarySentences = leadSentences,
            canvasUrl = thumbUrl,
            canvasBitmap = bitmap,
            fullSections = emptyList(),
            isFullArticleLoaded = false,
            sourceUrl = pageUrl
        )
    }

    private fun fetchWikiArticleByTitle(title: String, badge: String): Result<WikiArticle> {
        return runCatching {
            val encoded = URLEncoder.encode(title.replace(" ", "_"), "UTF-8")
            val summaryJson = httpGet("https://en.wikipedia.org/api/rest_v1/page/summary/$encoded")
            val summaryObj = JSONObject(summaryJson)
            val cleanTitle = summaryObj.optString("title", title)
            val description = summaryObj.optString("description", "")
            val extract = summaryObj.optString("extract", "")
            val pageUrl = summaryObj
                .optJSONObject("content_urls")
                ?.optJSONObject("desktop")
                ?.optString("page")
                ?: "https://en.wikipedia.org/wiki/$encoded"

            val imageUrl = summaryObj
                .optJSONObject("thumbnail")
                ?.optString("source")
                ?.takeIf { it.isNotBlank() }
                ?: summaryObj
                    .optJSONObject("originalimage")
                    ?.optString("source")
                    ?.takeIf { it.isNotBlank() }

            val sentences = SentenceSplitter.split(extract)
            require(sentences.isNotEmpty()) { "Empty summary for $cleanTitle" }

            val bitmap = resolveBitmapWithFallback(imageUrl, cleanTitle)

            WikiArticle(
                title = cleanTitle,
                description = description,
                sourceBadge = badge,
                summarySentences = sentences,
                canvasUrl = imageUrl,
                canvasBitmap = bitmap,
                fullSections = emptyList(),
                isFullArticleLoaded = false,
                sourceUrl = pageUrl
            )
        }
    }

    suspend fun fetchRandomSummaryArticle(): Result<WikiArticle> = withContext(Dispatchers.IO) {
        runCatching {
            val summaryJson = httpGet("https://en.wikipedia.org/api/rest_v1/page/random/summary")
            val summaryObj = JSONObject(summaryJson)
            val title = summaryObj.getString("title")
            val description = summaryObj.optString("description", "")
            val extract = summaryObj.optString("extract", "")
            val pageUrl = summaryObj
                .optJSONObject("content_urls")
                ?.optJSONObject("desktop")
                ?.optString("page")
                ?: "https://en.wikipedia.org/wiki/${title.replace(" ", "_")}"

            val imageUrl = summaryObj
                .optJSONObject("thumbnail")
                ?.optString("source")
                ?.takeIf { it.isNotBlank() }
                ?: summaryObj
                    .optJSONObject("originalimage")
                    ?.optString("source")
                    ?.takeIf { it.isNotBlank() }

            val sentences = SentenceSplitter.split(extract)
            require(sentences.isNotEmpty()) { "Empty article summary returned." }

            val bitmap = resolveBitmapWithFallback(imageUrl, title)

            WikiArticle(
                title = title,
                description = description,
                sourceBadge = "RANDOM WIKI",
                summarySentences = sentences,
                canvasUrl = imageUrl,
                canvasBitmap = bitmap,
                fullSections = emptyList(),
                isFullArticleLoaded = false,
                sourceUrl = pageUrl
            )
        }
    }

    suspend fun fetchFullArticle(article: WikiArticle): Result<WikiArticle> = withContext(Dispatchers.IO) {
        runCatching {
            if (article.isFullArticleLoaded && article.fullSections.isNotEmpty()) {
                return@runCatching article
            }

            val encodedTitle = URLEncoder.encode(article.title, "UTF-8")
            val fullUrl =
                "https://en.wikipedia.org/w/api.php?action=query&prop=extracts&explaintext=1&format=json&titles=$encodedTitle"
            val fullJson = httpGet(fullUrl)
            val fullPages = JSONObject(fullJson).getJSONObject("query").getJSONObject("pages")
            val fullKey = fullPages.keys().next()
            val fullRaw = fullPages.getJSONObject(fullKey).optString("extract", "")

            val sections = parseSections(fullRaw, article.summarySentences)
            article.copy(
                fullSections = sections,
                isFullArticleLoaded = true
            )
        }
    }

    private fun parseSections(rawText: String, fallbackSummary: List<String>): List<WikiSection> {
        if (rawText.isBlank()) {
            return listOf(WikiSection("Overview", fallbackSummary))
        }

        val sectionRegex = Regex("={2,}\\s*([^=]+?)\\s*={2,}")
        val sections = mutableListOf<WikiSection>()
        var currentHeading = "Overview"
        val buffer = StringBuilder()

        var lastIndex = 0
        for (match in sectionRegex.findAll(rawText)) {
            val chunkBefore = rawText.substring(lastIndex, match.range.first).trim()
            if (chunkBefore.isNotEmpty()) {
                buffer.append(" ").append(chunkBefore)
            }

            val sentences = SentenceSplitter.split(buffer.toString())
            if (sentences.isNotEmpty()) {
                sections.add(WikiSection(currentHeading, sentences))
            }
            buffer.clear()

            currentHeading = match.groupValues[1].trim().ifEmpty { "Section" }
            lastIndex = match.range.last + 1
        }

        val tail = rawText.substring(lastIndex).trim()
        if (tail.isNotEmpty()) {
            buffer.append(" ").append(tail)
        }
        val finalSentences = SentenceSplitter.split(buffer.toString())
        if (finalSentences.isNotEmpty()) {
            sections.add(WikiSection(currentHeading, finalSentences))
        }

        return sections.ifEmpty { listOf(WikiSection("Overview", fallbackSummary)) }
    }

    private fun resolveBitmapWithFallback(primaryUrl: String?, fallbackQuery: String): Bitmap? {
        if (!primaryUrl.isNullOrBlank()) {
            downloadBitmap(primaryUrl)?.let { return it }
        }
        return fetchWikiImageFallback(fallbackQuery)
    }

    private fun fetchWikiImageFallback(query: String): Bitmap? {
        return runCatching {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val searchJson = httpGet(
                "https://en.wikipedia.org/w/api.php?action=query&generator=search&gsrsearch=$encoded&gsrlimit=2&prop=pageimages&pithumbsize=1000&format=json"
            )
            val pages = JSONObject(searchJson).optJSONObject("query")?.optJSONObject("pages") ?: return null
            val keys = pages.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val thumb = pages.getJSONObject(key).optJSONObject("thumbnail")?.optString("source")
                if (!thumb.isNullOrBlank()) {
                    downloadBitmap(thumb)?.let { return it }
                }
            }
            null
        }.getOrNull()
    }

    private fun downloadBitmap(urlString: String): Bitmap? {
        return runCatching {
            val bytes = httpGetBytes(urlString)
            if (bytes.isEmpty()) return@runCatching null

            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null

            var sampleSize = 1
            while (bounds.outWidth / sampleSize > 1100 || bounds.outHeight / sampleSize > 1100) {
                sampleSize *= 2
            }

            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
        }.getOrNull()
    }

    private fun httpGetBytes(urlString: String): ByteArray {
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = true
            connectTimeout = 8_000
            readTimeout = 8_000
            setRequestProperty("User-Agent", appUserAgent)
            setRequestProperty("Accept", "image/*,*/*;q=0.8")
        }
        val code = conn.responseCode
        require(code in 200..299) { "HTTP $code" }
        return conn.inputStream.use { it.readBytes() }
    }

    private fun httpGet(urlString: String): String {
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = true
            connectTimeout = 8_000
            readTimeout = 8_000
            setRequestProperty("User-Agent", appUserAgent)
            setRequestProperty("Accept", "application/json,application/xml,text/xml,*/*")
        }
        val code = conn.responseCode
        require(code in 200..299) { "HTTP $code" }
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
    companion object {
        const val SYSTEM_DEFAULT_VOICE_ID = "__SYSTEM_DEFAULT__"
    }

    private val _activeSentenceIndex = MutableStateFlow(-1)
    override val activeSentenceIndex: StateFlow<Int> = _activeSentenceIndex.asStateFlow()

    private val _isSpeaking = MutableStateFlow(false)
    override val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    private val _isReady = MutableStateFlow(false)
    override val isReady: StateFlow<Boolean> = _isReady.asStateFlow()

    private val _availableVoices = MutableStateFlow<List<TtsVoiceOption>>(emptyList())
    override val availableVoices: StateFlow<List<TtsVoiceOption>> = _availableVoices.asStateFlow()

    private val _selectedVoiceId = MutableStateFlow<String?>(SYSTEM_DEFAULT_VOICE_ID)
    override val selectedVoiceId: StateFlow<String?> = _selectedVoiceId.asStateFlow()

    private var voicesById: Map<String, Voice> = emptyMap()
    private var defaultVoice: Voice? = null
    private var currentSentences: List<String> = emptyList()
    private var speechRate: Float = 1.15f
    private var tts: TextToSpeech? = null

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.US
                tts?.setSpeechRate(speechRate)
                defaultVoice = tts?.defaultVoice ?: tts?.voice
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
            .sortedWith(
                compareBy<Voice> { if (it.locale.language == "en") 0 else 1 }
                    .thenBy { if (it.isNetworkConnectionRequired) 1 else 0 }
                    .thenBy { it.locale.displayName }
                    .thenBy { it.name }
            )
            .take(24)

        voicesById = mapped.associateBy { it.name }

        val options = buildList {
            add(
                TtsVoiceOption(
                    id = SYSTEM_DEFAULT_VOICE_ID,
                    label = "System Default Voice",
                    isSystemDefault = true
                )
            )
            mapped.forEachIndexed { idx, voice ->
                val shortName = voice.name.substringAfterLast("#").substringAfterLast("-")
                val modeTag = if (voice.isNetworkConnectionRequired) "HQ" else "Local"
                add(
                    TtsVoiceOption(
                        id = voice.name,
                        label = "${voice.locale.language.uppercase()} · $shortName · $modeTag (${idx + 1})"
                    )
                )
            }
        }

        _availableVoices.value = options
        _selectedVoiceId.value = SYSTEM_DEFAULT_VOICE_ID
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
        val engine = tts ?: return
        if (voiceId == SYSTEM_DEFAULT_VOICE_ID) {
            defaultVoice?.let { engine.voice = it }
            engine.language = Locale.getDefault()
            _selectedVoiceId.value = SYSTEM_DEFAULT_VOICE_ID
            return
        }
        val voice = voicesById[voiceId] ?: return
        engine.voice = voice
        _selectedVoiceId.value = voiceId
    }

    override fun shutdown() {
        tts?.stop()
        tts?.shutdown()
        tts = null
    }
}
