package dev.margbug.mydouyin.tv.core

import android.content.SharedPreferences
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * Unified overseas short-drama client backed 100% by Hongguo OpenAPI `/v1/short-drama/`
 * (which proxies and normalizes `apishort.com` across all supported platforms).
 */
internal class PineDramaApi(
    private val gateway: suspend (List<String>, Map<String, String>) -> JSONObject,
    private val records: SharedPreferences?,
    private val translateMode: () -> DramaTranslateMode = { DramaTranslateMode.BILINGUAL },
    private val translateTexts: suspend (List<String>) -> List<String> = { it },
    private val translateBilingual: suspend (List<String>) -> List<Pair<String, String>> = { it.map { s -> s to s } },
) {
    private data class Studio(
        val id: String,
        val label: String,
        val channels: Set<String>,
        val hasCategories: Boolean,
        val hasLanguages: Boolean,
        val search: Boolean,
        val defaultLang: String,
    )

    private data class Catalog(val channels: List<ChannelTab>, val studios: List<Studio>)
    private data class CachedLanguages(val loadedAt: Long, val options: List<FilterOption>)
    private data class DramaKey(val provider: String, val lang: String, val seriesId: String)

    private val providerPattern = Regex("[a-z][a-z0-9]{1,31}")
    private val seriesPattern = Regex("[A-Za-z0-9_-]{1,64}")
    private val languageCode = Regex("[a-z0-9]{1,3}(?:[_-][a-z0-9]{2,8})?", RegexOption.IGNORE_CASE)
    private val detailCache = android.util.LruCache<String, Detail>(32)
    private val catalogLock = Mutex()
    private var cachedCatalog: Catalog? = null
    private var catalogLoadedAt = 0L
    private val languageCache = ConcurrentHashMap<String, CachedLanguages>()

    private suspend fun catalog(): Catalog = catalogLock.withLock {
        cachedCatalog?.takeIf { System.nanoTime() - catalogLoadedAt < 300_000_000_000L }?.let { return@withLock it }
        val response = gateway(listOf("catalog"), emptyMap())
        val channels = response.optJSONArray("channels").objects().mapNotNull { row ->
            val id = row.optString("id").takeIf(String::isNotBlank) ?: return@mapNotNull null
            ChannelTab(id, row.optString("label", id), ChannelKind.GRID)
        }.distinctBy { it.id }
        val studios = response.optJSONArray("sources").objects().mapNotNull { row ->
            val id = row.optString("id").takeIf(String::isNotBlank) ?: return@mapNotNull null
            val ch = row.optJSONArray("channels")
            val chSet = (0 until (ch?.length() ?: 0)).mapNotNull { ch?.optString(it)?.takeIf(String::isNotBlank) }.toSet()
            Studio(
                id = id,
                label = row.optString("label", id),
                channels = chSet,
                hasCategories = row.optBoolean("hasCategories", false),
                hasLanguages = row.optBoolean("hasLanguages", true),
                search = row.optBoolean("search", true),
                defaultLang = row.optString("defaultLang", "en").ifBlank { "en" },
            )
        }.distinctBy { it.id }
        Catalog(channels, studios).also {
            cachedCatalog = it
            catalogLoadedAt = System.nanoTime()
        }
    }

    suspend fun channels(): List<ChannelTab> = catalog().channels

    suspend fun feed(channel: String, cursor: String, filters: Map<String, String>): FeedPage {
        val registry = catalog()
        val studios = registry.studios.filter { channel in it.channels }
        val studio = studios.firstOrNull { it.id == filters["studio"] } ?: studios.firstOrNull()
            ?: return FeedPage()
        val studioFilter = FilterGroup("studio", "片源", studios.map { FilterOption(it.id, it.label) })
        val languages = if (studio.hasLanguages && cursor.isEmpty()) studioLanguages(studio) else emptyList()
        val lang = filters["lang"]?.takeIf(languageCode::matches) ?: studio.defaultLang
        val groups = buildList {
            add(studioFilter)
            if (languages.isNotEmpty()) add(FilterGroup("lang", "语言", languages))
        }

        val page = try {
            if (channel == "categories") {
                val category = filters["category"]?.takeIf(String::isNotBlank)
                if (category == null) {
                    val response = gateway(listOf(studio.id, "categories"), mapOf("lang" to lang))
                    val rawTopics = response.optJSONArray("items").objects().mapNotNull { row ->
                        val id = row.optString("id").takeIf(String::isNotBlank) ?: return@mapNotNull null
                        val label = row.optString("label").takeIf(String::isNotBlank) ?: return@mapNotNull null
                        DramaTopic(id, label, row.optInt("count", 0).coerceAtLeast(0))
                    }.distinctBy { it.id }
                    val topics = translateTopics(rawTopics)
                    FeedPage(
                        dramaTopics = topics,
                        sourceLabel = "${studio.label} · 分类",
                        stale = response.optBoolean("stale"),
                    )
                } else {
                    browsePage(studio, channel, lang, cursor, category)
                }
            } else {
                browsePage(studio, channel, lang, cursor, null)
            }
        } catch (error: CoreException) {
            if (cursor.isNotEmpty()) throw error
            FeedPage(sourceError = error.message.orEmpty())
        }
        return page.copy(
            filters = groups + page.filters,
            sourceLabel = page.sourceLabel.ifBlank { studio.label },
        )
    }

    private suspend fun browsePage(
        studio: Studio,
        channel: String,
        lang: String,
        cursor: String,
        category: String?,
    ): FeedPage {
        val maxPage = if (channel == "all") 999_999 else 1000
        val page = cursor.toIntOrNull()?.coerceIn(1, maxPage) ?: 1
        val params = mutableMapOf("channel" to channel, "lang" to lang, "page" to "$page")
        if (!category.isNullOrBlank()) params["category"] = category
        val response = gateway(listOf(studio.id, "browse"), params)
        val rawItems = response.optJSONArray("items").objects().mapNotNull(::parseCard).distinctBy { it.id }
        val items = translateCards(rawItems)
        val next = response.optInt("nextPage", 0).takeIf { response.optBoolean("hasMore") && it in (page + 1)..maxPage }
        return FeedPage(
            items = items,
            nextCursor = next?.toString().orEmpty(),
            hasMore = next != null,
            sourceLabel = response.optString("providerLabel", studio.label),
            stale = response.optBoolean("stale"),
        )
    }

    private suspend fun studioLanguages(studio: Studio): List<FilterOption> {
        val now = System.nanoTime()
        languageCache[studio.id]?.takeIf { now - it.loadedAt < 1_800_000_000_000L }?.let { return it.options }
        return try {
            val response = gateway(listOf(studio.id, "languages"), emptyMap())
            val options = response.optJSONArray("items").objects().mapNotNull { row ->
                val code = row.optString("code").takeIf(languageCode::matches) ?: return@mapNotNull null
                FilterOption(code, row.optString("name").ifBlank { code })
            }.distinctBy { it.value }
            if (options.isNotEmpty()) languageCache[studio.id] = CachedLanguages(now, options)
            options
        } catch (_: CoreException) {
            emptyList()
        }
    }

    suspend fun search(query: String, lang: String): SearchResponse {
        val term = query.trim().take(100)
        val safeLang = lang.takeIf(languageCode::matches) ?: "en"
        val response = gateway(listOf("search"), mapOf("q" to term, "lang" to safeLang))
        val translatedQuery = response.optString("translatedQuery").trim()
        val rawSections = response.optJSONArray("sections").objects().mapNotNull { row ->
            val label = row.optString("providerLabel").ifBlank { row.optString("provider") }
            val items = row.optJSONArray("items").objects().mapNotNull(::parseCard).distinctBy { it.id }
            if (items.isEmpty()) null else label to items
        }
        val allItems = rawSections.flatMap { it.second }
        val translatedFlat = translateCards(allItems)
        var offset = 0
        val sections = rawSections.map { (label, items) ->
            val chunk = translatedFlat.subList(offset, offset + items.size)
            offset += items.size
            val shownLabel = if (translatedQuery.isNotEmpty()) "$label（匹配 $translatedQuery）" else label
            SearchSection(Mode.PINEDRAMA, label = shownLabel, items = chunk)
        }
        if (sections.isEmpty()) {
            return SearchResponse(listOf(SearchSection(Mode.PINEDRAMA, label = "海外短剧", error = "全部 17 个平台暂未找到「$term」相关剧集")))
        }
        return SearchResponse(sections)
    }

    suspend fun detail(id: String): Detail {
        val key = parseId(id)
        val response = gateway(listOf(key.provider, "series", key.seriesId), mapOf("lang" to key.lang))
        val rawCard = parseCard(response) ?: throw IOException("海外短剧剧集信息无效")
        val episodes = response.optJSONArray("episodes").objects().mapNotNull { row ->
            val number = row.optInt("number").takeIf { it in 1..10000 } ?: return@mapNotNull null
            val title = row.optString("title").ifBlank {
                if (row.optBoolean("available", true)) "第 $number 集" else "第 $number 集 · 暂无片源"
            }
            Episode(number - 1, "$number", title)
        }.distinctBy { it.index }.sortedBy { it.index }
        val rawTags = response.optJSONArray("tags").stringList()
        val rawDesc = response.optString("description")
        val rawDetail = Detail(
            card = rawCard.copy(id = id),
            description = rawDesc,
            tags = rawTags,
            routes = listOf(Route(key.provider, rawCard.author.ifBlank { key.provider }, episodes)),
        )
        val detail = translateDetail(rawDetail)
        detailCache.put(detailCacheKey(id), detail)
        return withProgress(id, detail)
    }

    suspend fun play(play: PlayRequest): PlaySession {
        val detail = detailCache.get(detailCacheKey(play.id))?.let { withProgress(play.id, it) } ?: detail(play.id)
        val key = parseId(play.id)
        val card = requireNotNull(detail.card)
        val episodes = detail.routes.firstOrNull()?.episodes.orEmpty()
        val episode = episodes.firstOrNull { it.index == play.episodeIndex }
            ?: episodes.firstOrNull()?.takeIf { play.episodeIndex == 0 && play.episodeId.isEmpty() }
            ?: throw IOException("暂无该分集")
        val response = gateway(
            listOf(key.provider, "series", key.seriesId, "episodes", episode.id, "playback"),
            mapOf("lang" to key.lang),
        )
        val media = response.optString("mediaUrl").toHttpUrlOrNull()
            ?.takeIf { it.isHttps && it.username.isEmpty() && it.password.isEmpty() }
            ?: throw IOException("暂无可用的播放地址")
        val rawTitle = response.optString("title")
        val shownSubtitle = when (translateMode()) {
            DramaTranslateMode.OFF -> rawTitle
            DramaTranslateMode.ZH -> if (rawTitle.isNotBlank()) {
                runCatching { translateTexts(listOf(rawTitle)).firstOrNull() }.getOrNull().orEmpty().ifBlank { rawTitle }
            } else rawTitle
            DramaTranslateMode.BILINGUAL -> if (rawTitle.isNotBlank()) {
                runCatching { translateBilingual(listOf(rawTitle)).firstOrNull() }.getOrNull()?.let { (zh, en) ->
                    if (en.isNotBlank() && !en.equals(zh, ignoreCase = true)) "$zh · $en" else zh
                }.orEmpty().ifBlank { rawTitle }
            } else rawTitle
        }
        return PlaySession(
            sessionId = UUID.randomUUID().toString(),
            source = Mode.PINEDRAMA,
            id = card.id,
            title = card.title,
            subtitle = shownSubtitle,
            author = card.author,
            cover = card.cover,
            description = detail.description,
            tags = detail.tags,
            isVertical = true,
            aspectRatio = 9f / 16f,
            streamUrl = media.toString(),
            streamType = response.optString("streamType"),
            durationSec = response.optInt("durationSec", 0).coerceAtLeast(0),
            episodes = episodes,
            currentEpisodeIndex = episode.index,
            subtitles = response.dramaSubtitles(),
            resumePositionSec = if (detail.resumeEpisodeIndex == episode.index) detail.resumePositionSec else 0,
        )
    }

    private fun detailCacheKey(id: String): String = "$id:${translateMode().key}"

    private suspend fun translateCards(cards: List<MediaCard>): List<MediaCard> {
        val mode = translateMode()
        if (mode == DramaTranslateMode.OFF || cards.isEmpty()) return cards
        if (mode == DramaTranslateMode.BILINGUAL) {
            val pairs = runCatching { translateBilingual(cards.map { it.title }) }.getOrNull() ?: return cards
            if (pairs.size != cards.size) return cards
            return cards.mapIndexed { idx, card ->
                val (zh, en) = pairs[idx]
                val tTitle = zh.ifBlank { card.title }
                val tSub = en.takeIf { it.isNotBlank() && !it.equals(tTitle, ignoreCase = true) } ?: card.subtitle
                card.copy(title = tTitle, subtitle = tSub)
            }
        }
        val batch = ArrayList<String>(cards.size * 2)
        cards.forEach { card ->
            batch.add(card.title)
            batch.add(card.subtitle)
        }
        val translated = runCatching { translateTexts(batch) }.getOrNull() ?: return cards
        if (translated.size != batch.size) return cards
        return cards.mapIndexed { idx, card ->
            val tTitle = translated[idx * 2].ifBlank { card.title }
            val tSub = translated[idx * 2 + 1].ifBlank { card.subtitle }
            card.copy(title = tTitle, subtitle = tSub)
        }
    }

    private suspend fun translateTopics(topics: List<DramaTopic>): List<DramaTopic> {
        val mode = translateMode()
        if (mode == DramaTranslateMode.OFF || topics.isEmpty()) return topics
        // Translate the first 96 topics so even StardustTV (254 already-Chinese labels) stays instant.
        val limit = topics.size.coerceAtMost(96)
        if (mode == DramaTranslateMode.BILINGUAL) {
            val pairs = runCatching { translateBilingual(topics.take(limit).map { it.title }) }.getOrNull() ?: return topics
            if (pairs.size != limit) return topics
            return topics.mapIndexed { idx, topic ->
                if (idx < limit) {
                    val (zh, en) = pairs[idx]
                    val label = if (en.isNotBlank() && !en.equals(zh, ignoreCase = true)) "$zh / $en" else zh.ifBlank { topic.title }
                    topic.copy(title = label)
                } else topic
            }
        }
        val translated = runCatching { translateTexts(topics.take(limit).map { it.title }) }.getOrNull() ?: return topics
        if (translated.size != limit) return topics
        return topics.mapIndexed { idx, topic ->
            if (idx < limit) topic.copy(title = translated[idx].ifBlank { topic.title }) else topic
        }
    }

    private suspend fun translateDetail(detail: Detail): Detail {
        val mode = translateMode()
        if (mode == DramaTranslateMode.OFF) return detail
        val card = detail.card ?: return detail
        if (mode == DramaTranslateMode.BILINGUAL) {
            val pairs = runCatching { translateBilingual(listOf(card.title, detail.description)) }.getOrNull() ?: return detail
            if (pairs.size != 2) return detail
            val (zhTitle, enTitle) = pairs[0]
            val (zhDesc, enDesc) = pairs[1]
            val tTags = if (detail.tags.isNotEmpty()) {
                runCatching { translateTexts(detail.tags) }.getOrNull()?.takeIf { it.size == detail.tags.size } ?: detail.tags
            } else emptyList()
            val fullDesc = buildString {
                if (enTitle.isNotBlank() && !enTitle.equals(zhTitle, ignoreCase = true)) {
                    append(enTitle)
                }
                if (zhDesc.isNotBlank()) {
                    if (isNotEmpty()) append("\n\n")
                    append(zhDesc)
                }
                if (enDesc.isNotBlank() && !enDesc.equals(zhDesc, ignoreCase = true)) {
                    if (isNotEmpty()) append("\n")
                    append(enDesc)
                }
            }.ifBlank { detail.description }
            return detail.copy(
                card = card.copy(
                    title = zhTitle.ifBlank { card.title },
                    subtitle = enTitle.takeIf { it.isNotBlank() && !it.equals(zhTitle, ignoreCase = true) } ?: tTags.joinToString(", "),
                ),
                description = fullDesc,
                tags = tTags,
            )
        }
        val payload = buildList {
            add(card.title)
            add(detail.description)
            addAll(detail.tags)
        }
        val translated = runCatching { translateTexts(payload) }.getOrNull() ?: return detail
        if (translated.size != payload.size) return detail
        val tTitle = translated[0].ifBlank { card.title }
        val tDesc = translated[1].ifBlank { detail.description }
        val tTags = detail.tags.mapIndexed { i, orig -> translated[2 + i].ifBlank { orig } }
        return detail.copy(
            card = card.copy(title = tTitle, subtitle = tTags.joinToString(", ")),
            description = tDesc,
            tags = tTags,
        )
    }

    @Synchronized
    fun recentSearches(): List<String> {
        val raw = records?.getString(KEY_RECENT_SEARCHES, null) ?: return emptyList()
        return runCatching { JSONArray(raw).stringList() }.getOrDefault(emptyList())
    }

    @Synchronized
    fun saveRecentSearch(query: String) {
        val q = query.trim()
        if (q.isEmpty()) return
        val next = (listOf(q) + recentSearches().filterNot { it.equals(q, ignoreCase = true) }).take(15)
        records?.edit()?.putString(KEY_RECENT_SEARCHES, JSONArray(next).toString())?.apply()
    }

    @Synchronized
    fun deleteRecentSearch(query: String) {
        val store = records ?: return
        if (query.isBlank()) {
            store.edit().remove(KEY_RECENT_SEARCHES).apply()
            return
        }
        val next = recentSearches().filterNot { it.equals(query, ignoreCase = true) }
        store.edit().putString(KEY_RECENT_SEARCHES, JSONArray(next).toString()).apply()
    }

    @Synchronized
    fun save(report: ProgressReport) {
        val store = records ?: return
        if (!report.finished && report.positionSec <= 0) return
        val timestamp = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date())
        val card = report.card.copy(
            episode = report.episodeIndex + 1,
            progressSec = if (report.finished) 0 else report.positionSec,
            watchedAt = timestamp,
        )
        val edit = store.edit().putString(report.id, CoreJson.encodeToString(MediaCard.serializer(), card))
        history().filter { it.id != report.id }.drop(59).forEach { edit.remove(it.id) }
        edit.apply()
    }

    fun history(): List<MediaCard> = records?.all.orEmpty()
        .filterKeys { it != KEY_RECENT_SEARCHES }
        .values
        .mapNotNull {
            (it as? String)?.let { json -> runCatching { CoreJson.decodeFromString(MediaCard.serializer(), json) }.getOrNull() }
        }.sortedByDescending { it.watchedAt.orEmpty() }

    fun deleteHistory(id: String) {
        records?.edit()?.remove(id)?.apply()
    }

    private fun withProgress(id: String, detail: Detail): Detail {
        val stored = records?.getString(id, null)
            ?.let { runCatching { CoreJson.decodeFromString(MediaCard.serializer(), it) }.getOrNull() }
            ?: return detail
        val ep = stored.episode - 1
        val episodes = detail.routes.firstOrNull()?.episodes.orEmpty()
        val next = if (stored.progressSec == 0) episodes.firstOrNull { it.index > ep }?.index ?: ep else ep
        if (episodes.none { it.index == next }) return detail
        return detail.copy(
            resumeRouteId = detail.routes.first().id,
            resumeEpisodeIndex = next,
            resumePositionSec = stored.progressSec,
        )
    }

    private fun parseCard(row: JSONObject): MediaCard? {
        val provider = row.optString("provider").takeIf(providerPattern::matches) ?: return null
        val seriesId = row.optString("id").takeIf(seriesPattern::matches) ?: return null
        val title = row.optString("title").takeIf(String::isNotBlank) ?: return null
        val lang = row.optString("lang", "en").takeIf(languageCode::matches) ?: "en"
        val cover = row.optString("cover").toHttpUrlOrNull()?.takeIf { it.isHttps }?.toString().orEmpty()
        val count = row.optInt("totalEpisodes").coerceAtLeast(0)
        val author = row.optString("providerLabel").ifBlank { provider }
        val tags = row.optJSONArray("tags").stringList()
        val badge = row.optString("badge").ifBlank { if (count > 0) "$count 集" else "" }
        return MediaCard(
            source = Mode.PINEDRAMA,
            id = "$provider:$lang:$seriesId",
            title = title,
            cover = cover,
            author = author,
            subtitle = tags.joinToString(", "),
            totalEpisodes = count,
            aspect = Aspect.POSTER,
            isVertical = true,
            badge = badge,
        )
    }

    private fun parseId(id: String): DramaKey {
        val parts = id.split(':')
        return when (parts.size) {
            3 -> DramaKey(parts[0], parts[1], parts[2])
            2 -> if (parts[0] in KNOWN_PROVIDERS) {
                DramaKey(parts[0], "en", parts[1])
            } else {
                DramaKey("pinedrama", parts[0], parts[1])
            }
            else -> throw IllegalArgumentException("海外短剧标识无效")
        }.also {
            require(providerPattern.matches(it.provider) && languageCode.matches(it.lang) && seriesPattern.matches(it.seriesId)) {
                "海外短剧标识无效"
            }
        }
    }

    private fun JSONObject.dramaSubtitles(): List<SubtitleTrack> =
        optJSONArray("subtitles").objects().mapNotNull { row ->
            val url = row.optString("url").toHttpUrlOrNull()
                ?.takeIf { it.isHttps && it.username.isEmpty() && it.password.isEmpty() } ?: return@mapNotNull null
            val id = row.optString("id").takeIf(String::isNotBlank) ?: return@mapNotNull null
            SubtitleTrack(
                id = id,
                label = row.optString("label", id),
                lang = row.optString("lang"),
                url = url.toString(),
                format = if (row.optString("format") == "srt") SubtitleFormat.SRT else SubtitleFormat.VTT,
            )
        }.distinctBy { it.id }

    private fun JSONArray?.objects(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

    private fun JSONArray?.stringList(): List<String> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { (opt(it) as? String)?.trim()?.takeIf(String::isNotEmpty) }

    companion object {
        private const val KEY_RECENT_SEARCHES = "__recent_searches__"
        private val KNOWN_PROVIDERS = setOf(
            "pinedrama", "dramabox", "stardusttv", "reelshort", "netshort", "flextv",
            "dramawave", "starshort", "goodshort", "cubetv", "flickreels", "shortwave",
            "dramabite", "joyreels", "microdrama", "melolo", "raptdrama",
        )
    }
}
