
package com.example.wikiscroll

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.BreakIterator
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import kotlin.math.abs
import kotlin.math.pow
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
    val concepts: List<String> = emptyList(),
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

object NetworkMonitor {
    fun isOnline(context: Context): Boolean {
        return runCatching {
            val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val active = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(active) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }.getOrDefault(true)
    }
}

class ArticleDiskStore(context: Context, folderName: String) {
    private val storeDir = File(context.applicationContext.filesDir, folderName).apply {
        if (!exists()) mkdirs()
    }

    private fun keyForUrl(url: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }.take(24)
    }

    suspend fun saveArticle(article: WikiArticle) = withContext(Dispatchers.IO) {
        runCatching {
            val id = keyForUrl(article.sourceUrl)
            val jsonFile = File(storeDir, "$id.json")
            val imgFile = File(storeDir, "$id.jpg")

            article.canvasBitmap?.let { bmp ->
                FileOutputStream(imgFile).use { out ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
                }
            }

            val sectionsArr = JSONArray()
            for (sec in article.fullSections) {
                val sentArr = JSONArray()
                sec.sentences.forEach { sentArr.put(it) }
                sectionsArr.put(
                    JSONObject()
                        .put("heading", sec.heading)
                        .put("sentences", sentArr)
                )
            }

            val summaryArr = JSONArray().apply {
                article.summarySentences.forEach { put(it) }
            }
            val conceptsArr = JSONArray().apply {
                article.concepts.forEach { put(it) }
            }

            val root = JSONObject()
                .put("title", article.title)
                .put("description", article.description)
                .put("sourceBadge", article.sourceBadge)
                .put("summarySentences", summaryArr)
                .put("concepts", conceptsArr)
                .put("canvasUrl", article.canvasUrl ?: "")
                .put("fullSections", sectionsArr)
                .put("isFullArticleLoaded", article.isFullArticleLoaded)
                .put("isDownloaded", article.isDownloaded)
                .put("sourceUrl", article.sourceUrl)

            jsonFile.writeText(root.toString())
        }
    }

    suspend fun removeArticle(sourceUrl: String) = withContext(Dispatchers.IO) {
        runCatching {
            val id = keyForUrl(sourceUrl)
            File(storeDir, "$id.json").delete()
            File(storeDir, "$id.jpg").delete()
        }
    }

    suspend fun clearAll() = withContext(Dispatchers.IO) {
        runCatching {
            storeDir.listFiles()?.forEach { it.delete() }
        }
    }

    suspend fun loadAllArticles(): List<WikiArticle> = withContext(Dispatchers.IO) {
        val files = storeDir.listFiles { f -> f.extension == "json" }
            ?.sortedByDescending { it.lastModified() }
            ?: return@withContext emptyList()

        files.mapNotNull { jsonFile ->
            runCatching {
                val root = JSONObject(jsonFile.readText())
                val id = jsonFile.nameWithoutExtension
                val imgFile = File(storeDir, "$id.jpg")
                val bitmap = if (imgFile.exists()) {
                    BitmapFactory.decodeFile(imgFile.absolutePath)
                } else {
                    null
                }

                val summaryArr = root.getJSONArray("summarySentences")
                val summary = List(summaryArr.length()) { i -> summaryArr.getString(i) }

                val conceptsArr = root.optJSONArray("concepts")
                val concepts = if (conceptsArr != null) {
                    List(conceptsArr.length()) { i -> conceptsArr.getString(i) }
                } else {
                    emptyList()
                }

                val sectionsArr = root.optJSONArray("fullSections")
                val sections = if (sectionsArr != null) {
                    List(sectionsArr.length()) { i ->
                        val secObj = sectionsArr.getJSONObject(i)
                        val sArr = secObj.getJSONArray("sentences")
                        WikiSection(
                            heading = secObj.getString("heading"),
                            sentences = List(sArr.length()) { j -> sArr.getString(j) }
                        )
                    }
                } else {
                    emptyList()
                }

                WikiArticle(
                    title = root.getString("title"),
                    description = root.optString("description", ""),
                    sourceBadge = root.optString("sourceBadge", "WIKIPEDIA"),
                    summarySentences = summary,
                    concepts = concepts,
                    canvasUrl = root.optString("canvasUrl").takeIf { it.isNotBlank() },
                    canvasBitmap = bitmap,
                    fullSections = sections,
                    isFullArticleLoaded = root.optBoolean("isFullArticleLoaded", sections.isNotEmpty()),
                    isDownloaded = root.optBoolean("isDownloaded", false),
                    sourceUrl = root.getString("sourceUrl")
                )
            }.getOrNull()
        }
    }
}

class CuriosityFeedEngine(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(
        "wikiscroll_curiosity_engine",
        Context.MODE_PRIVATE
    )

    companion object {
        const val LIKE_WEIGHT = 4.0
        const val DISLIKE_WEIGHT = -4.5
        const val SAVE_WEIGHT = 6.0

        private const val DECAY_PER_DAY = 0.95
        private const val MILLIS_PER_DAY = 86_400_000.0
        private const val KEY_STATE = "concept_weights_json"

        private val conceptRules: List<Pair<String, List<String>>> = listOf(
            "science & nature" to listOf(
                "science", "biology", "chemistry", "physics", "animal", "bird", "shark",
                "plant", "species", "ecology", "wildlife", "nature", "evolution", "medicine",
                "health", "ice", "climate", "ocean", "marine", "organism"
            ),
            "space & cosmos" to listOf(
                "space", "astronomy", "nasa", "planet", "star", "galaxy", "moon", "orbit",
                "telescope", "cosmos", "asteroid", "solar", "nebula"
            ),
            "history & society" to listOf(
                "history", "historical", "century", "ancient", "war", "empire", "king",
                "queen", "treaty", "civilization", "archaeology", "on this day", "society",
                "politics", "law", "economy"
            ),
            "culture & arts" to listOf(
                "art", "music", "literature", "book", "novel", "film", "cinema", "theatre",
                "theater", "architecture", "mythology", "culture", "language", "painting",
                "sculpture", "museum"
            ),
            "places & exploration" to listOf(
                "geography", "city", "island", "river", "mountain", "region", "country",
                "expedition", "atlas obscura", "smithsonian", "travel", "landmark", "heritage"
            ),
            "tech & invention" to listOf(
                "technology", "engineering", "invention", "computing", "computer", "radio",
                "aircraft", "ship", "railway", "mathematics", "math", "algorithm", "energy"
            ),
            "curiosities & oddities" to listOf(
                "unusual", "oddities", "fun fact", "did you know", "curiosity", "record",
                "hoax", "legend", "mystery", "trivia"
            )
        )

        fun extractBroadConcepts(rawHints: List<String>, title: String, description: String): List<String> {
            val haystack = buildString {
                append(title.lowercase(Locale.US))
                append(" ")
                append(description.lowercase(Locale.US))
                append(" ")
                rawHints.forEach { hint ->
                    val clean = hint.lowercase(Locale.US)
                    if (!clean.matches(Regex("\\d{3,4}")) &&
                        !clean.contains("established in ") &&
                        !clean.contains("based in ") &&
                        !clean.contains("births") &&
                        !clean.contains("deaths")
                    ) {
                        append(clean)
                        append(" ")
                    }
                }
            }

            val matched = conceptRules.filter { (_, keywords) ->
                keywords.any { kw -> haystack.contains(kw) }
            }.map { it.first }

            return if (matched.isNotEmpty()) {
                matched.take(3)
            } else {
                listOf("curiosities & oddities")
            }
        }
    }

    private data class ConceptEntry(val weight: Double, val updatedAt: Long)

    private fun loadMap(now: Long = System.currentTimeMillis()): MutableMap<String, ConceptEntry> {
        val raw = prefs.getString(KEY_STATE, null) ?: return mutableMapOf()
        val result = mutableMapOf<String, ConceptEntry>()
        runCatching {
            val obj = JSONObject(raw)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val concept = keys.next()
                val item = obj.getJSONObject(concept)
                val storedWeight = item.getDouble("w")
                val updatedAt = item.getLong("t")
                val elapsedDays = ((now - updatedAt).coerceAtLeast(0L)) / MILLIS_PER_DAY
                val decayed = storedWeight * DECAY_PER_DAY.pow(elapsedDays)
                if (abs(decayed) > 0.03) {
                    result[concept] = ConceptEntry(decayed, now)
                }
            }
        }
        return result
    }

    private fun saveMap(map: Map<String, ConceptEntry>) {
        val root = JSONObject()
        for ((concept, entry) in map) {
            if (abs(entry.weight) > 0.03) {
                root.put(
                    concept,
                    JSONObject()
                        .put("w", entry.weight)
                        .put("t", entry.updatedAt)
                )
            }
        }
        prefs.edit().putString(KEY_STATE, root.toString()).apply()
    }

    fun applySignal(concepts: List<String>, delta: Double) {
        if (concepts.isEmpty() || delta == 0.0) return
        val now = System.currentTimeMillis()
        val map = loadMap(now)
        for (raw in concepts) {
            val concept = raw.trim().lowercase(Locale.US)
            if (concept.isEmpty()) continue
            val current = map[concept]?.weight ?: 0.0
            val updated = (current + delta).coerceIn(-25.0, 25.0)
            map[concept] = ConceptEntry(updated, now)
        }
        saveMap(map)
    }

    fun rankCandidates(
        candidates: List<WikiArticle>,
        recentBadges: List<String>,
        recentConcepts: List<String>
    ): WikiArticle {
        val weights = loadMap()

        return candidates.maxBy { candidate ->
            val affinityScore = candidate.concepts.sumOf { c -> weights[c]?.weight ?: 0.0 }
            val badgeDiversity = if (candidate.sourceBadge !in recentBadges.takeLast(2)) 1.15 else -0.65
            val conceptOverlap = candidate.concepts.count { it in recentConcepts.takeLast(4) }
            val conceptDiversity = (1.0 - (conceptOverlap * 0.45)).coerceAtLeast(-1.0)
            val mediaBonus = if (candidate.canvasBitmap != null) 0.45 else 0.0
            val jitter = Random.nextDouble(-1.8, 1.8)

            affinityScore + badgeDiversity + conceptDiversity + mediaBonus + jitter
        }
    }

    fun topRankedConcepts(limit: Int = 7): List<Pair<String, Double>> {
        return loadMap()
            .filterValues { abs(it.weight) > 0.05 }
            .entries
            .sortedByDescending { abs(it.value.weight) }
            .take(limit)
            .map { it.key to it.value.weight }
    }

    fun clearAll() {
        prefs.edit().remove(KEY_STATE).apply()
    }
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
    private val appUserAgent = "WikiScroll/1.0 (Android; https://github.com/wikiscroll)"

    suspend fun fetchNextArticleForMode(
        mode: FeedMode,
        feedEngine: CuriosityFeedEngine,
        excludedUrls: Set<String>,
        recentBadges: List<String> = emptyList(),
        recentConcepts: List<String> = emptyList()
    ): Result<WikiArticle> = withContext(Dispatchers.IO) {
        when (mode) {
            FeedMode.TRUE_RANDOM -> fetchRankedRandomSummaryArticle(feedEngine, excludedUrls, recentBadges, recentConcepts)
            FeedMode.FUN_FACTS -> fetchRankedFunFactArticle(feedEngine, excludedUrls, recentBadges, recentConcepts)
        }
    }

    private suspend fun fetchRankedFunFactArticle(
        feedEngine: CuriosityFeedEngine,
        excludedUrls: Set<String>,
        recentBadges: List<String>,
        recentConcepts: List<String>
    ): Result<WikiArticle> {
        val providers = listOf(
            { fetchFeaturedFeedFunFact("DYK") },
            { fetchFeaturedFeedFunFact("ON_THIS_DAY") },
            { fetchUnusualWikiArticle() },
            { fetchFeaturedFeedFunFact("POTD") },
            { fetchNasaApodFact() },
            { fetchRssFunFact("https://www.atlasobscura.com/feeds/latest.rss", "ATLAS OBSCURA") },
            { fetchRssFunFact("https://www.smithsonianmag.com/rss/smart-news/", "SMITHSONIAN") }
        ).shuffled()

        val pool = mutableListOf<WikiArticle>()
        for (provider in providers.take(4)) {
            val item = provider().getOrNull()
            if (item != null && item.sourceUrl !in excludedUrls && pool.none { it.sourceUrl == item.sourceUrl }) {
                pool.add(item)
            }
        }

        if (pool.isEmpty()) {
            return fetchRandomSummaryArticle()
        }
        return Result.success(feedEngine.rankCandidates(pool, recentBadges, recentConcepts))
    }

    private suspend fun fetchRankedRandomSummaryArticle(
        feedEngine: CuriosityFeedEngine,
        excludedUrls: Set<String>,
        recentBadges: List<String>,
        recentConcepts: List<String>
    ): Result<WikiArticle> {
        val pool = mutableListOf<WikiArticle>()
        repeat(3) {
            val item = fetchRandomSummaryArticle().getOrNull()
            if (item != null && item.sourceUrl !in excludedUrls && pool.none { it.sourceUrl == item.sourceUrl }) {
                pool.add(item)
            }
        }
        if (pool.isEmpty()) {
            return fetchRandomSummaryArticle()
        }
        return Result.success(feedEngine.rankCandidates(pool, recentBadges, recentConcepts))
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
                        pageObj = firstPage,
                        extraHints = listOf("did you know", "curiosity", "fun fact")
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
                        pageObj = firstPage,
                        extraHints = listOf("history", "on this day", "fun fact")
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
                    val concepts = CuriosityFeedEngine.extractBroadConcepts(
                        listOf("photography", "visual", "nature"),
                        title,
                        caption
                    )
                    WikiArticle(
                        title = title,
                        description = "Wikimedia Commons · Picture of the Day",
                        sourceBadge = "WIKIMEDIA POTD",
                        summarySentences = sentences,
                        concepts = concepts,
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
            fetchWikiArticleByTitle(
                title = title,
                badge = "UNUSUAL WIKIPEDIA",
                extraHints = listOf("unusual", "oddities", "fun fact")
            ).getOrThrow()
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
            val concepts = CuriosityFeedEngine.extractBroadConcepts(
                listOf("space", "astronomy", "nasa", "science"),
                title,
                explanation
            )
            WikiArticle(
                title = title,
                description = "NASA · Astronomy Picture of the Day",
                sourceBadge = "NASA APOD",
                summarySentences = sentences,
                concepts = concepts,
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
            val concepts = CuriosityFeedEngine.extractBroadConcepts(
                listOf(badge.lowercase(Locale.US), "curiosity", "fun fact"),
                cleanTitle,
                cleanText.joinToString(" ")
            )

            WikiArticle(
                title = cleanTitle,
                description = badge.lowercase(Locale.US).replaceFirstChar { it.uppercase(Locale.US) },
                sourceBadge = badge,
                summarySentences = cleanText,
                concepts = concepts,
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
        pageObj: JSONObject?,
        extraHints: List<String>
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
        val concepts = CuriosityFeedEngine.extractBroadConcepts(extraHints, title, description)

        return WikiArticle(
            title = title,
            description = description,
            sourceBadge = badge,
            summarySentences = leadSentences,
            concepts = concepts,
            canvasUrl = thumbUrl,
            canvasBitmap = bitmap,
            fullSections = emptyList(),
            isFullArticleLoaded = false,
            sourceUrl = pageUrl
        )
    }

    private fun fetchWikiArticleByTitle(
        title: String,
        badge: String,
        extraHints: List<String> = emptyList()
    ): Result<WikiArticle> {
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
            val concepts = CuriosityFeedEngine.extractBroadConcepts(extraHints, cleanTitle, description)

            WikiArticle(
                title = cleanTitle,
                description = description,
                sourceBadge = badge,
                summarySentences = sentences,
                concepts = concepts,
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
            val concepts = CuriosityFeedEngine.extractBroadConcepts(emptyList(), title, description)

            WikiArticle(
                title = title,
                description = description,
                sourceBadge = "RANDOM WIKI",
                summarySentences = sentences,
                concepts = concepts,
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

    private val appContext = context.applicationContext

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
    private var currentSentences: List<String> = emptyList()
    private var speechRate: Float = 1.15f
    private var tts: TextToSpeech? = null
    private var probeTts: TextToSpeech? = null

    init {
        initBoundToSystemDefaultEngine()
    }

    private fun initBoundToSystemDefaultEngine() {
        var resolvedEnginePackage: String? = null
        probeTts = TextToSpeech(appContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                resolvedEnginePackage = probeTts?.defaultEngine
            }
            runCatching { probeTts?.shutdown() }
            probeTts = null

            tts = if (!resolvedEnginePackage.isNullOrBlank()) {
                TextToSpeech(appContext, ::onMainTtsReady, resolvedEnginePackage)
            } else {
                TextToSpeech(appContext, ::onMainTtsReady)
            }
        }
    }

    private fun onMainTtsReady(status: Int) {
        if (status != TextToSpeech.SUCCESS) return
        val engine = tts ?: return

        applySystemDefaultVoiceAndLocale(engine)
        engine.setSpeechRate(speechRate)
        loadVoices()
        attachListener()
        _isReady.value = true
    }

    private fun applySystemDefaultVoiceAndLocale(engine: TextToSpeech) {
        // Let the system default engine's own configured voice/locale win first
        val sysVoice = engine.defaultVoice ?: engine.voice
        if (sysVoice != null) {
            runCatching { engine.voice = sysVoice }
        } else {
            runCatching { engine.language = Locale.getDefault() }
        }
    }

    private fun loadVoices() {
        val engine = tts ?: return
        val activeDefaultVoice = engine.defaultVoice ?: engine.voice
        val voiceSet = engine.voices.orEmpty()
        val mapped = voiceSet
            .sortedWith(
                compareBy<Voice> { if (it.name == activeDefaultVoice?.name) 0 else 1 }
                    .thenBy { if (it.locale.language == Locale.getDefault().language) 0 else 1 }
                    .thenBy { if (it.isNetworkConnectionRequired) 1 else 0 }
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

        if (_selectedVoiceId.value == SYSTEM_DEFAULT_VOICE_ID) {
            applySystemDefaultVoiceAndLocale(engine)
        }
        engine.setSpeechRate(speechRate)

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
            applySystemDefaultVoiceAndLocale(engine)
            _selectedVoiceId.value = SYSTEM_DEFAULT_VOICE_ID
            return
        }
        val voice = voicesById[voiceId] ?: return
        engine.voice = voice
        _selectedVoiceId.value = voiceId
    }

    override fun shutdown() {
        runCatching { probeTts?.shutdown() }
        probeTts = null
        tts?.stop()
        tts?.shutdown()
        tts = null
    }
}
