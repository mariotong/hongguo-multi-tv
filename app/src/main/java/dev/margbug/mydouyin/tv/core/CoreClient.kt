package dev.margbug.mydouyin.tv.core

import java.io.IOException
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.serializer
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/** A non-2xx reply from the core, carrying the contract's error body (§4). */
class CoreException(val status: Int, val detail: ErrorDetail) :
    IOException(detail.message.ifEmpty { "HTTP $status" })

@Serializable
internal class WebAuthCookie(val name: String, val value: String)

/**
 * Typed client for the Go core's loopback API (docs/tv-core-contract.md §6).
 * Every `/api/v1` request carries `Authorization: Bearer <token>`.
 */
class CoreClient(
    val endpoint: CoreEndpoint,
    http: OkHttpClient = defaultHttp(),
    private val reconnectDelayMs: (attempt: Int) -> Long = { attempt -> (1000L shl attempt.coerceAtMost(4)).coerceAtMost(15_000L) },
    val local: CoreClient? = null,
    private val clientId: String = "",
    private val clientAuthHeader: () -> String = { "" },
    private val onCredentialSaved: (Mode, String) -> Unit = { _, _ -> },
    private val onCredentialCleared: (Mode) -> Unit = {},
    private val pineBaseUrl: String = "",
    pineHistory: android.content.SharedPreferences? = null,
    private val dramaTranslateMode: () -> DramaTranslateMode = { DramaTranslateMode.BILINGUAL },
) {
    private val api: HttpUrl = endpoint.apiBaseUrl.trimEnd('/').toHttpUrl()
    private val isLoopback: Boolean = api.host == "127.0.0.1" || api.host == "localhost" || api.host == "::1"

    fun isDirectLocal(mode: Mode): Boolean = local != null && mode in DIRECT_LOCAL_MODES
    private fun route(mode: Mode): CoreClient = if (isDirectLocal(mode)) local!! else this

    /** Whether [mode] plays, and so keeps its progress and history, on the embedded local core. */
    private fun playsLocally(mode: Mode): Boolean = local != null && mode in PLAYED_LOCALLY

    private fun isSelfUrl(url: HttpUrl): Boolean =
        url.scheme == api.scheme && url.host == api.host && url.port == api.port

    private fun isShortDramaUrl(url: HttpUrl): Boolean =
        runCatching { shortDramaBase }.getOrNull()?.let { base ->
            url.scheme == base.scheme && url.host == base.host && url.port == base.port
        } == true

    private fun tokenFor(url: HttpUrl): String = when {
        isSelfUrl(url) -> endpoint.token
        isShortDramaUrl(url) -> endpoint.token
        local != null && local.isSelfUrl(url) -> local.endpoint.token
        else -> ""
    }

    /**
     * OkHttp client that signs every request (including WebSockets) to the OpenAPI/core's exact
     * same origin (scheme+host+port), plus the optional embedded local loopback core for direct
     * YouTube/TikTok access. A network interceptor strips Authorization on any cross-origin
     * redirect hop so Bearer tokens NEVER leak to third-party CDNs.
     */
    val http: OkHttpClient = http.newBuilder().apply {
        if (isLoopback && local == null) {
            proxy(Proxy.NO_PROXY)
        } else {
            proxySelector(
                object : ProxySelector() {
                    override fun select(uri: URI?): List<Proxy> {
                        val h = uri?.host.orEmpty()
                        if (h == "127.0.0.1" || h == "localhost" || h == "::1") return listOf(Proxy.NO_PROXY)
                        return getDefault()?.select(uri) ?: listOf(Proxy.NO_PROXY)
                    }
                    override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
                        getDefault()?.connectFailed(uri, sa, ioe)
                    }
                },
            )
        }
        addInterceptor { chain ->
            val req = chain.request()
            val b = req.newBuilder()
            val tok = tokenFor(req.url)
            if (tok.isNotBlank() && req.header("Authorization") == null) {
                b.header("Authorization", "Bearer $tok")
            }
            if (isSelfUrl(req.url) && !isLoopback) {
                if (clientId.isNotBlank() && req.header("X-Client-Id") == null) b.header("X-Client-Id", clientId)
                val authHdr = clientAuthHeader()
                if (authHdr.isNotBlank() && req.header("X-Client-Auth") == null) b.header("X-Client-Auth", authHdr)
            }
            chain.proceed(b.build())
        }
        addNetworkInterceptor { chain ->
            val req = chain.request()
            val cleaned = req.newBuilder()
                .removeHeader("Authorization")
                .removeHeader("X-Client-Id")
                .removeHeader("X-Client-Auth")
            val tok = tokenFor(req.url)
            if (tok.isNotBlank()) {
                cleaned.header("Authorization", "Bearer $tok")
            }
            if (isSelfUrl(req.url) && !isLoopback) {
                if (clientId.isNotBlank()) cleaned.header("X-Client-Id", clientId)
                val authHdr = clientAuthHeader()
                if (authHdr.isNotBlank()) cleaned.header("X-Client-Auth", authHdr)
            }
            chain.proceed(cleaned.build())
        }
    }.build()

    private val authImportHttp by lazy {
        this.http.newBuilder().followRedirects(false).build()
    }

    private val shortDramaBase by lazy {
        val base = (if (pineBaseUrl.isBlank()) api.newBuilder().encodedPath("/").build() else pineBaseUrl.toHttpUrl())
        require(base.isHttps && base.username.isEmpty() && base.password.isEmpty() && base.query == null) {
            "请配置 HTTPS 红果 OpenAPI 地址"
        }
        base
    }

    private val shortDramaTransport by lazy {
        CoreClient(endpoint.copy(apiBaseUrl = shortDramaBase.toString())).http.newBuilder()
            .followRedirects(false).build()
    }

    private val pine by lazy {
        PineDramaApi({ segments, params ->
            val url = shortDramaBase.newBuilder().addPathSegments("v1/short-drama").apply {
                segments.forEach { addPathSegment(it) }
                params.forEach { (key, value) -> addQueryParameter(key, value) }
            }.build()
            withContext(Dispatchers.IO) {
                val request = Request.Builder().url(url).header("Accept", "application/json")
                shortDramaTransport.newCall(request.build()).await().use { response ->
                    if (response.header("cf-mitigated").equals("challenge", ignoreCase = true)) {
                        throw CoreException(response.code, ErrorDetail("cloudflare_challenge", "红果 OpenAPI 遇到 Cloudflare 验证，请稍后重试"))
                    }
                    if (!response.isSuccessful) {
                        val error = runCatching {
                            val body = response.body?.source()
                            if (body == null || body.request(8193)) null else org.json.JSONObject(body.readUtf8())
                        }.getOrNull()
                        val message = when (response.code) {
                            403 -> when (error?.optString("error")) {
                                "episode_not_available" -> "此集暂无可播放片源"
                                "apishort_key_required" -> "服务端未配置海外短剧片源 Key"
                                "apishort_key_rejected" -> "服务端海外短剧片源 Key 无效"
                                else -> "红果 OpenAPI Key 无效或没有此接口的权限"
                            }
                            401 -> "红果 OpenAPI Key 无效或没有此接口的权限"
                            404 -> "片源暂无该内容"
                            429 -> if ((error?.optInt("dailyLimit") ?: 0) > 0)
                                "海外短剧片源今日额度已用完，请稍后再试" else "片源请求过多，请稍后再试"
                            else -> "片源暂不可用（HTTP ${response.code}）"
                        }
                        throw CoreException(response.code, ErrorDetail("short_drama_upstream", message, ErrorAction.RETRY))
                    }
                    val body = response.body ?: throw IOException("海外短剧响应为空")
                    val source = body.source()
                    if (source.request(2_000_001)) throw IOException("海外短剧响应过大")
                    org.json.JSONObject(source.readUtf8())
                }
            }
        }, pineHistory, dramaTranslateMode, ::translateShortDramaTexts, ::translateShortDramaBilingual)
    }

    fun isCoreUrl(url: HttpUrl): Boolean = isSelfUrl(url) || isShortDramaUrl(url) || (local?.isSelfUrl(url) == true)

    /** URL of the core's image proxy for a remote cover (handles Referer, overseas proxy and HEIC). */
    fun imageUrl(url: String, source: Mode): String {
        if (source == Mode.PINEDRAMA) {
            val parsed = url.toHttpUrlOrNullSafe() ?: return url
            if (parsed.encodedPath.endsWith("/v1/short-drama/image")) return url
            if (!parsed.isHttps) return url
            return shortDramaBase.newBuilder()
                .addPathSegments("v1/short-drama/image")
                .addQueryParameter("url", url)
                .build().toString()
        }
        val parsed = url.toHttpUrlOrNullSafe()
        // Proxied by a core of an earlier run (a response kept on disk), whose port and token are gone.
        if (parsed != null && !isCoreUrl(parsed) && parsed.encodedPath.endsWith("/api/v1/image")) {
            parsed.queryParameter("url")?.let { return imageUrl(it, source) }
        }
        if (isDirectLocal(source)) return local!!.imageUrl(url, source)
        if (url.startsWith("/")) return resolve(url).toString()
        if (parsed == null) return url
        if (isCoreUrl(parsed)) return url
        return v1("image").addQueryParameter("url", url).addQueryParameter("source", source.id).build().toString()
    }

    // --- modes & browsing ---

    suspend fun health(): Health = get(v1("health"))

    suspend fun modes(): List<ModeInfo> {
        val primary = get<ModesResponse>(v1("modes")).modes
        if (DIRECT_LOCAL_MODES.isEmpty()) return primary
        val l = local ?: return primary
        val localModes = runCatching { l.modes() }.getOrDefault(emptyList())
        val byId = LinkedHashMap<Mode, ModeInfo>()
        primary.filter { it.id !in DIRECT_LOCAL_MODES }.forEach { byId[it.id] = it }
        localModes.filter { it.id in DIRECT_LOCAL_MODES }.forEach { byId[it.id] = it }
        return Mode.entries.mapNotNull { byId[it] }
    }

    suspend fun channels(mode: Mode): List<ChannelTab> =
        when {
            mode == Mode.PINEDRAMA -> pine.channels()
            isDirectLocal(mode) -> local!!.channels(mode)
            else -> get<ChannelsResponse>(v1("modes", mode.id, "channels")).channels
        }

    suspend fun feed(mode: Mode, channel: String, cursor: String = "", filter: Map<String, String> = emptyMap()): FeedPage =
        if (mode == Mode.PINEDRAMA) {
            pine.feed(channel, cursor, filter)
        } else if (isDirectLocal(mode)) {
            local!!.feed(mode, channel, cursor, filter)
        } else {
            get<FeedPage>(
                v1("modes", mode.id, "feed")
                    .addQueryParameter("channel", channel)
                    .addQueryParameter("cursor", cursor)
                    .addQueryParameter("filter", encodeFilter(filter)),
            ).also { p ->
                // What came back, not only that it did: whose feed it is shows in its titles.
                ClientLog.log("feed", "${mode.id}/$channel", "page" to if (cursor.isEmpty()) "first" else "next", "items" to p.items.size, "hasMore" to p.hasMore, "titles" to p.items.take(8).joinToString(" | ") { it.title })
            }
        }

    suspend fun detail(card: MediaCard): Detail =
        if (card.source == Mode.PINEDRAMA) {
            pine.detail(card.id)
        } else if (isDirectLocal(card.source)) {
            local!!.detail(card)
        } else {
            get(
                v1("modes", card.source.id, "detail")
                    .addQueryParameter("id", card.id)
                    .addQueryParameter("siteKey", card.extra["siteKey"]?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content } ?: "")
                    .addQueryParameter("extra", if (card.extra.isEmpty()) "" else card.extra.toString()),
            )
        }

    suspend fun comments(mode: Mode, id: String, cursor: String = ""): CommentPage =
        if (mode == Mode.PINEDRAMA) {
            CommentPage()
        } else if (isDirectLocal(mode)) {
            local!!.comments(mode, id, cursor)
        } else {
            get(v1("modes", mode.id, "comments").addQueryParameter("id", id).addQueryParameter("cursor", cursor))
        }

    // --- search ---

    suspend fun search(query: String, mode: Mode? = null, cursor: String = "", language: String = "en"): SearchResponse {
        if (mode == Mode.PINEDRAMA) return pine.search(query, language)
        if (mode != null) {
            if (isDirectLocal(mode)) return local!!.search(query, mode, cursor)
            return get(
                v1("search").addQueryParameter("q", query)
                    .addQueryParameter("mode", mode.id)
                    .addQueryParameter("cursor", cursor),
            )
        }
        val l = local?.takeIf { DIRECT_LOCAL_MODES.isNotEmpty() } ?: return get(
            v1("search").addQueryParameter("q", query)
                .addQueryParameter("mode", "all")
                .addQueryParameter("cursor", cursor),
        )
        return coroutineScope {
            val remoteDef = async {
                get<SearchResponse>(
                    v1("search").addQueryParameter("q", query)
                        .addQueryParameter("mode", "all")
                        .addQueryParameter("cursor", cursor),
                )
            }
            val directDefs = DIRECT_LOCAL_MODES.map { m ->
                async {
                    runCatching { l.search(query, m, cursor).sections }.getOrElse {
                        listOf(SearchSection(source = m, label = m.fallbackLabel, error = it.message ?: "搜索失败"))
                    }
                }
            }
            val remoteSections = remoteDef.await().sections.filter { it.source !in DIRECT_LOCAL_MODES }
            val directSections = directDefs.flatMap { it.await() }
            SearchResponse(sections = remoteSections + directSections)
        }
    }

    suspend fun suggest(query: String, mode: Mode? = null): SuggestResponse =
        if (mode == Mode.PINEDRAMA) {
            SuggestResponse()
        } else if (mode != null && isDirectLocal(mode)) {
            local!!.suggest(query, mode)
        } else {
            get(v1("search", "suggest").addQueryParameter("q", query).addQueryParameter("mode", mode?.id ?: "all"))
        }

    /** Deletes one recent query, or all of them when [query] is empty. */
    suspend fun deleteRecent(query: String = "") {
        send<Unit>("DELETE", v1("search", "recent").addQueryParameter("q", query))
    }

    // --- playback ---

    suspend fun play(request: PlayRequest): PlaySession =
        when {
            request.source == Mode.PINEDRAMA -> pine.play(request)
            playsLocally(request.source) -> local!!.play(request)
            else -> post(v1("play"), request)
        }

    suspend fun reportProgress(report: ProgressReport) {
        if (report.source == Mode.PINEDRAMA) pine.save(report)
        else if (playsLocally(report.source)) local!!.reportProgress(report)
        else post<ProgressReport, Unit>(v1("play", "progress"), report)
    }

    suspend fun interact(request: InteractRequest): PlayActions =
        if (isDirectLocal(request.source)) local!!.interact(request) else post(v1("play", "interact"), request)

    /** Fetches one danmaku segment; [endpoint] is the session's relative or absolute endpoint. */
    suspend fun danmaku(endpoint: String, segment: Int): List<DanmakuItem> {
        val url = resolve(endpoint).newBuilder().setQueryParameter("seg", segment.toString())
        return get<DanmakuPage>(url).items
    }

    suspend fun subtitleText(url: String): String = text(resolve(url))

    internal suspend fun dramaSubtitleText(value: String): String = withContext(Dispatchers.IO) {
        val url = value.toHttpUrl()
        require(url.isHttps && url.username.isEmpty() && url.password.isEmpty())
        val request = Request.Builder().url(url).build()
        defaultHttp().newBuilder().followRedirects(true).followSslRedirects(true).build().newCall(request).await().use { response ->
            val body = response.body?.source()
            if (!response.isSuccessful || body == null || body.request(524_289)) throw IOException("字幕轨道无法读取")
            body.readUtf8()
        }
    }

    internal suspend fun translateDramaSubtitles(body: String): List<String> {
        val url = shortDramaBase.newBuilder().addPathSegments("v1/short-drama/translate").build()
        val response = execute("POST", url, body.toRequestBody(JSON), transport = shortDramaTransport, logged = false)
        val items = org.json.JSONObject(response).getJSONArray("translations")
        return (0 until items.length()).map(items::getString)
    }

    private val shortDramaTransCache = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val shortDramaBilingualCache = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String>>()
    private val shortDramaCueCache = android.util.LruCache<String, List<dev.margbug.mydouyin.tv.player.Cue>>(48)
    private val shortDramaSubtitleTransport by lazy {
        shortDramaTransport.newBuilder()
            .readTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(65, java.util.concurrent.TimeUnit.SECONDS)
            .build()
    }

    internal fun cachedShortDramaSubtitles(provider: String, seriesId: String, episodeId: String, lang: String): List<dev.margbug.mydouyin.tv.player.Cue>? =
        shortDramaCueCache.get("$provider:$seriesId:$episodeId:$lang")

    internal suspend fun fetchShortDramaBilingualSubtitles(
        provider: String,
        seriesId: String,
        episodeId: String,
        lang: String,
    ): List<dev.margbug.mydouyin.tv.player.Cue> {
        val cacheKey = "$provider:$seriesId:$episodeId:$lang"
        shortDramaCueCache.get(cacheKey)?.let { return it }
        val url = shortDramaBase.newBuilder()
            .addPathSegments("v1/short-drama")
            .addPathSegment(provider)
            .addPathSegment("series")
            .addPathSegment(seriesId)
            .addPathSegment("episodes")
            .addPathSegment(episodeId)
            .addPathSegment("subtitles")
            .addQueryParameter("lang", lang)
            .build()
        val raw = execute("GET", url, body = null, transport = shortDramaSubtitleTransport, logged = false)
        val obj = org.json.JSONObject(raw)
        val arr = obj.optJSONArray("cues") ?: return emptyList()
        val cues = ArrayList<dev.margbug.mydouyin.tv.player.Cue>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val startMs = item.optLong("startMs", -1L)
            val endMs = item.optLong("endMs", -1L)
            if (startMs < 0L || endMs <= startMs) continue
            val zh = item.optString("zh").trim()
            val orig = item.optString("orig").trim()
            // English (original) on top, Chinese below; Chinese stays the single line when bilingual is off.
            val lines = buildList {
                if (orig.isNotEmpty() && !orig.equals(zh, ignoreCase = true)) add(orig)
                if (zh.isNotEmpty()) add(zh)
            }
            if (lines.isNotEmpty()) cues += dev.margbug.mydouyin.tv.player.Cue(startMs, endMs, lines, primary = lines.size - 1)
        }
        if (cues.isNotEmpty()) shortDramaCueCache.put(cacheKey, cues)
        return cues
    }

    internal suspend fun translateLiveSubtitleBilingual(raw: String, sourceLang: String = "en"): Pair<String, String>? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        shortDramaBilingualCache[text]?.let { return it }
        val isCjk = isMostlyChineseText(text)
        val isAsciiEnglish = !isCjk && sourceLang.substringBefore('-').equals("en", ignoreCase = true) &&
            text.all { it.code < 128 }
        val url = shortDramaBase.newBuilder().addPathSegments("v1/short-drama/translate").build()
        val pair: Pair<String, String>? = runCatching {
            when {
                isAsciiEnglish -> {
                    val body = org.json.JSONObject().apply {
                        put("source", "en")
                        put("target", "zh-CN")
                        put("text", org.json.JSONArray(listOf(text)))
                    }.toString()
                    val zh = translateDramaSubtitles(body).firstOrNull()?.trim().orEmpty()
                    if (zh.isNotEmpty()) zh to text else null
                }
                isCjk -> {
                    val body = org.json.JSONObject().apply {
                        put("source", "zh-CN")
                        put("target", "en")
                        put("text", org.json.JSONArray(listOf(text)))
                    }.toString()
                    val en = translateDramaSubtitles(body).firstOrNull()?.trim().orEmpty()
                    if (en.isNotEmpty()) text to en else null
                }
                else -> {
                    val body = org.json.JSONObject().apply {
                        put("target", "zh-en")
                        put("text", org.json.JSONArray(listOf(text)))
                    }.toString()
                    val response = execute("POST", url, body.toRequestBody(JSON), transport = shortDramaTransport, logged = false)
                    val obj = org.json.JSONObject(response)
                    val zh = obj.optJSONArray("zh")?.optString(0)?.trim().orEmpty()
                    val en = obj.optJSONArray("en")?.optString(0)?.trim().orEmpty()
                    if (zh.isNotEmpty() || en.isNotEmpty()) (zh.ifEmpty { text } to en.ifEmpty { text }) else null
                }
            }
        }.getOrNull()
        if (pair != null) {
            if (shortDramaBilingualCache.size > 4000) shortDramaBilingualCache.clear()
            shortDramaBilingualCache[text] = pair
        }
        return pair
    }

    internal suspend fun translateShortDramaBilingual(texts: List<String>): List<Pair<String, String>> {
        if (texts.isEmpty()) return emptyList()
        val result = texts.map { it to it }.toMutableList()
        val pendingUnique = ArrayList<String>()
        val uniqueIdx = HashMap<String, Int>()
        val slots = ArrayList<Pair<Int, Int>>()
        texts.forEachIndexed { idx, raw ->
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return@forEachIndexed
            val cached = shortDramaBilingualCache[trimmed]
            if (cached != null) {
                result[idx] = cached
                return@forEachIndexed
            }
            val uid = uniqueIdx.getOrPut(trimmed) {
                pendingUnique.add(trimmed)
                pendingUnique.lastIndex
            }
            slots.add(idx to uid)
        }
        if (pendingUnique.isEmpty()) return result
        val batches = ArrayList<List<String>>()
        var cursor = 0
        while (cursor < pendingUnique.size) {
            val batch = ArrayList<String>()
            var chars = 0
            while (cursor < pendingUnique.size && batch.size < 20) {
                val item = pendingUnique[cursor].take(900)
                if (batch.isNotEmpty() && chars + item.length > 1300) break
                batch.add(item)
                chars += item.length
                cursor++
            }
            batches.add(batch)
        }
        val url = shortDramaBase.newBuilder().addPathSegments("v1/short-drama/translate").build()
        val translatedUnique = coroutineScope {
            batches.chunked(4).flatMap { group ->
                group.map { batch ->
                    async {
                        val body = org.json.JSONObject().apply {
                            put("target", "zh-en")
                            put("text", org.json.JSONArray(batch))
                        }.toString()
                        runCatching {
                            val response = execute("POST", url, body.toRequestBody(JSON), transport = shortDramaTransport, logged = false)
                            val obj = org.json.JSONObject(response)
                            val zhArr = obj.getJSONArray("zh")
                            val enArr = obj.getJSONArray("en")
                            if (zhArr.length() == batch.size && enArr.length() == batch.size) {
                                (0 until batch.size).map { i ->
                                    zhArr.getString(i).ifBlank { batch[i] } to enArr.getString(i).ifBlank { batch[i] }
                                }
                            } else {
                                batch.map { it to it }
                            }
                        }.getOrElse { batch.map { it to it } }
                    }
                }.flatMap { it.await() }
            }
        }
        if (shortDramaBilingualCache.size > 4000) shortDramaBilingualCache.clear()
        pendingUnique.forEachIndexed { uid, orig ->
            val pair = translatedUnique.getOrNull(uid) ?: (orig to orig)
            shortDramaBilingualCache[orig] = pair
        }
        slots.forEach { (idx, uid) ->
            translatedUnique.getOrNull(uid)?.let { result[idx] = it }
        }
        return result
    }

    internal suspend fun translateShortDramaTexts(texts: List<String>): List<String> {
        if (texts.isEmpty()) return emptyList()
        val result = texts.toMutableList()
        val pendingUnique = ArrayList<String>()
        val uniqueIdx = HashMap<String, Int>()
        val slots = ArrayList<Pair<Int, Int>>()
        texts.forEachIndexed { idx, raw ->
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || isMostlyChineseText(trimmed)) return@forEachIndexed
            val cached = shortDramaTransCache[trimmed]
            if (cached != null) {
                result[idx] = cached
                return@forEachIndexed
            }
            val uid = uniqueIdx.getOrPut(trimmed) {
                pendingUnique.add(trimmed)
                pendingUnique.lastIndex
            }
            slots.add(idx to uid)
        }
        if (pendingUnique.isEmpty()) return result
        val batches = ArrayList<List<String>>()
        var cursor = 0
        while (cursor < pendingUnique.size) {
            val batch = ArrayList<String>()
            var chars = 0
            while (cursor < pendingUnique.size && batch.size < 24) {
                val item = pendingUnique[cursor].take(900)
                if (batch.isNotEmpty() && chars + item.length > 1400) break
                batch.add(item)
                chars += item.length
                cursor++
            }
            batches.add(batch)
        }
        val translatedUnique = coroutineScope {
            batches.chunked(4).flatMap { group ->
                group.map { batch ->
                    async {
                        val body = org.json.JSONObject().apply {
                            put("target", "zh-CN")
                            put("text", org.json.JSONArray(batch))
                        }.toString()
                        val translated = runCatching { translateDramaSubtitles(body) }.getOrElse { batch }
                        if (translated.size == batch.size) translated else batch
                    }
                }.flatMap { it.await() }
            }
        }
        if (shortDramaTransCache.size > 4000) shortDramaTransCache.clear()
        pendingUnique.forEachIndexed { uid, orig ->
            val trans = translatedUnique.getOrNull(uid)?.ifBlank { orig } ?: orig
            shortDramaTransCache[orig] = trans
        }
        slots.forEach { (idx, uid) ->
            translatedUnique.getOrNull(uid)?.takeIf { it.isNotBlank() }?.let { result[idx] = it }
        }
        return result
    }

    fun pineRecentSearches(): List<String> = pine.recentSearches()
    fun savePineRecentSearch(query: String) = pine.saveRecentSearch(query)
    fun deletePineRecentSearch(query: String) = pine.deleteRecentSearch(query)

    /** Opens a live danmaku stream; the caller closes the returned socket. */
    fun danmakuSocket(wsEndpoint: String, listener: WebSocketListener): WebSocket =
        http.newWebSocket(Request.Builder().url(resolve(wsEndpoint)).build(), listener)

    // --- hub history ---

    suspend fun history(limit: Int = 60): List<MediaCard> {
        val primary = get<HistoryResponse>(v1("hub", "history").addQueryParameter("limit", limit.toString())).items
        val l = local ?: return (primary + localPineHistory()).sortedByDescending { it.watchedAt.orEmpty() }.take(limit)
        val localItems = runCatching { l.history(limit) }.getOrDefault(emptyList()).filter { it.source in PLAYED_LOCALLY }
        val merged = (primary.filter { it.source !in PLAYED_LOCALLY } + localItems + localPineHistory())
            .sortedByDescending { it.watchedAt.orEmpty() }
        return merged.take(limit)
    }

    suspend fun deleteHistory(source: Mode, id: String) {
        if (source == Mode.PINEDRAMA) {
            pine.deleteHistory(id)
        } else if (playsLocally(source)) {
            local!!.deleteHistory(source, id)
        } else {
            send<Unit>("DELETE", v1("hub", "history").addQueryParameter("source", source.id).addQueryParameter("id", id))
        }
    }

    fun localPineHistory(): List<MediaCard> = runCatching { pine.history() }.getOrDefault(emptyList())

    // --- MyTV sources, disks, live ---

    suspend fun tvboxSources(): TvboxSources = get(v1("tvbox", "sources"))
    suspend fun deleteSource(id: String, kind: String) {
        send<Unit>("DELETE", v1("tvbox", "sources", id).addQueryParameter("kind", kind))
    }
    suspend fun activateSource(id: String) { post<Map<String, String>, Unit>(v1("tvbox", "sources", id, "activate"), emptyMap()) }
    suspend fun diskList(sourceId: String, path: String): List<DiskEntry> =
        get<DiskListing>(v1("tvbox", "disk", "list").addQueryParameter("sourceId", sourceId).addQueryParameter("path", path)).entries
    suspend fun liveGroups(): List<LiveGroup> = get<LiveGroups>(v1("tvbox", "live", "groups")).groups

    // --- accounts ---

    suspend fun authStatus(): AuthStatus {
        val primary = get<AuthStatus>(v1("auth", "status"))
        if (DIRECT_LOCAL_MODES.isEmpty()) return primary
        val l = local ?: return primary
        val localAuth = runCatching { l.authStatus() }.getOrDefault(AuthStatus())
        val merged = LinkedHashMap<String, AuthModeStatus>()
        primary.modes.filterKeys { Mode.fromId(it) !in DIRECT_LOCAL_MODES }.forEach { (k, v) -> merged[k] = v }
        localAuth.modes.filterKeys { Mode.fromId(it) in DIRECT_LOCAL_MODES }.forEach { (k, v) -> merged[k] = v }
        return AuthStatus(modes = merged)
    }

    suspend fun qrStart(mode: Mode): QrStart =
        if (isDirectLocal(mode)) local!!.qrStart(mode) else post(v1("auth", mode.id, "qr", "start"), emptyMap<String, String>())

    suspend fun qrPoll(mode: Mode, sessionId: String): QrPoll {
        if (isDirectLocal(mode)) return local!!.qrPoll(mode, sessionId)
        val res = get<QrPoll>(v1("auth", mode.id, "qr", "poll").addQueryParameter("sessionId", sessionId))
        if (res.done && !res.credential.isNullOrBlank()) {
            onCredentialSaved(mode, res.credential)
        }
        return res
    }

    internal suspend fun importAuth(mode: Mode, cookies: List<WebAuthCookie>): AuthModeStatus {
        if (isDirectLocal(mode)) return local!!.importAuth(mode, cookies)
        val url = v1("auth", mode.id, "import").build()
        val res = decode(AuthModeStatus.serializer(), execute("POST", url, json(cookies), authImportHttp))
        if (res.signedIn && !res.credential.isNullOrBlank()) {
            onCredentialSaved(mode, res.credential)
        }
        return res
    }

    suspend fun logout(mode: Mode) {
        if (isDirectLocal(mode)) {
            local!!.logout(mode)
        } else {
            onCredentialCleared(mode)
            post<Map<String, String>, Unit>(v1("auth", mode.id, "logout"), emptyMap())
        }
    }

    // --- settings & native ---

    suspend fun settings(): TvSettings = get(v1("settings"))

    suspend fun saveSettings(settings: TvSettings): TvSettings {
        val saved = send<TvSettings>("PUT", v1("settings"), json(settings))
        local?.let { runCatching { it.saveSettings(settings) } }
        return saved
    }

    suspend fun reportProxy(proxyUrl: String) {
        if (isLoopback) {
            post<ProxyUpdate, Unit>(v1("native", "proxy"), ProxyUpdate(proxyUrl))
        }
        local?.let { runCatching { it.reportProxy(proxyUrl) } }
    }

    // --- companion ---

    suspend fun discoverCompanions(): List<CompanionPeer> = get<CompanionPeers>(v1("companion", "discover")).peers
    suspend fun pair(request: PairRequest): PairResult = post(v1("companion", "pair"), request)
    suspend fun companionStatus(): CompanionStatus = get(v1("companion", "status"))
    suspend fun companionSync() { post<Map<String, String>, Unit>(v1("companion", "sync"), emptyMap()) }
    suspend fun unpair() { send<Unit>("DELETE", v1("companion", "pair")) }

    // --- events ---

    /**
     * `WS /api/v1/events` as a cold flow that reconnects with backoff until collection stops.
     * [onConnected] fires on every (re)connect so callers can refetch state they may have missed.
     */
    fun events(onConnected: () -> Unit = {}): Flow<CoreEvent> = channelFlow {
        var attempt = 0
        while (isActive) {
            val closed = CompletableDeferred<Unit>()
            val socket = http.newWebSocket(
                Request.Builder().url(v1("events").build()).build(),
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        attempt = 0
                        onConnected()
                    }
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        trySend(CoreEvent.parse(text))
                    }
                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(1000, null)
                        closed.complete(Unit)
                    }
                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { closed.complete(Unit) }
                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { closed.complete(Unit) }
                },
            )
            try {
                closed.await()
            } finally {
                socket.cancel()
            }
            delay(reconnectDelayMs(attempt++))
        }
    }

    /** Opens `WS /api/v1/native/bridge`. */
    fun bridgeSocket(listener: WebSocketListener): WebSocket =
        http.newWebSocket(Request.Builder().url(v1("native", "bridge").build()).build(), listener)

    // --- plumbing ---

    private fun v1(vararg segments: String): HttpUrl.Builder =
        api.newBuilder().addPathSegments("api/v1").apply { segments.forEach { addPathSegment(it) } }

    private fun resolve(pathOrUrl: String): HttpUrl {
        if (pathOrUrl.startsWith("http://") || pathOrUrl.startsWith("https://")) {
            return pathOrUrl.toHttpUrl()
        }
        val basePath = api.encodedPath.trimEnd('/')
        val full = if (pathOrUrl.startsWith("/") && basePath.isNotEmpty() && !pathOrUrl.startsWith("$basePath/")) {
            "$basePath$pathOrUrl"
        } else {
            pathOrUrl
        }
        return api.resolve(full) ?: throw IOException("bad core url: $pathOrUrl")
    }

    private suspend inline fun <reified T> get(url: HttpUrl.Builder): T = send("GET", url)

    private suspend inline fun <reified B, reified T> post(url: HttpUrl.Builder, body: B): T =
        send("POST", url, json(body))

    /** Decodes on the IO thread too: feed pages and play sessions are large enough to drop frames on Main. */
    private suspend inline fun <reified T> send(method: String, url: HttpUrl.Builder, body: RequestBody? = null): T {
        val s = serializer<T>()
        return withContext(Dispatchers.IO) { decode(s, execute(method, url.build(), body)) }
    }

    private inline fun <reified B> json(body: B): RequestBody =
        CoreJson.encodeToString(serializer<B>(), body).toRequestBody(JSON)

    private fun <T> decode(serializer: KSerializer<T>, body: String): T {
        @Suppress("UNCHECKED_CAST")
        if (serializer.descriptor.serialName == "kotlin.Unit") return Unit as T
        return CoreJson.decodeFromString(serializer, body.ifBlank { "{}" })
    }

    private suspend fun text(url: HttpUrl): String = execute("GET", url, null)

    /** Sends [ClientLog]'s entries, a JSON batch already encoded. */
    suspend fun uploadLogs(batch: String) {
        execute("POST", v1("logs").build(), batch.toRequestBody(JSON), logged = false)
    }

    private suspend fun execute(method: String, url: HttpUrl, body: RequestBody?, transport: OkHttpClient = http, logged: Boolean = true): String {
        val request = Request.Builder().url(url).method(method, body ?: if (method == "GET") null else EMPTY).build()
        val started = System.nanoTime()
        fun done(status: Int, error: String? = null) {
            if (!logged) return
            ClientLog.log("http", "$method ${url.encodedPath}", "query" to loggedQuery(url), "status" to status, "ms" to (System.nanoTime() - started) / 1_000_000, "error" to error)
        }
        return withContext(Dispatchers.IO) {
            val response = try {
                transport.newCall(request).await()
            } catch (e: IOException) {
                done(0, e.toString())
                throw e
            }
            response.use {
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val detail = runCatching { CoreJson.decodeFromString(ErrorBody.serializer(), text).error }
                        .getOrDefault(ErrorDetail())
                    done(response.code, detail.code.ifEmpty { text.take(300) })
                    throw CoreException(response.code, detail.takeIf { it.message.isNotEmpty() } ?: detail.copy(message = "HTTP ${response.code}"))
                }
                done(response.code)
                text
            }
        }
    }

    /** [url]'s query for the log, without anything that authenticates. */
    private fun loggedQuery(url: HttpUrl): String? =
        url.queryParameterNames.filterNot { it.lowercase() in SECRET_PARAMS }
            .joinToString("&") { n -> "$n=${url.queryParameter(n).orEmpty().take(200)}" }.ifEmpty { null }

    companion object {
        val DIRECT_LOCAL_MODES: Set<Mode> = emptySet()

        /**
         * Modes played on the embedded local core when connected to a remote OpenAPI server.
         * Empty by default so 100% of browser signing and media proxying run on the server.
         */
        val LOCAL_PLAY_MODES: Set<Mode> = emptySet()
        private val PLAYED_LOCALLY = DIRECT_LOCAL_MODES + LOCAL_PLAY_MODES
        private val JSON = "application/json; charset=utf-8".toMediaType()
        private val EMPTY = ByteArray(0).toRequestBody(null)
        private val SECRET_PARAMS = setOf("token", "key", "apikey", "api_key", "auth", "clientauth")

        /**
         * One base client for the process: every [CoreClient] (startup health probe, main, local)
         * derives from it with newBuilder(), so they share one connection pool and dispatcher and
         * the TLS connection opened by the health probe is reused by the first real requests.
         */
        private val sharedHttp: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(45, TimeUnit.SECONDS)
                .pingInterval(20, TimeUnit.SECONDS)
                .build()
        }

        fun defaultHttp(): OkHttpClient = sharedHttp

        /** `filter` is one URL-encoded `k=v&...` string (contract §6). */
        fun encodeFilter(filter: Map<String, String>): String =
            filter.filterValues { it.isNotEmpty() }.entries.joinToString("&") { (k, v) ->
                "${java.net.URLEncoder.encode(k, "UTF-8")}=${java.net.URLEncoder.encode(v, "UTF-8")}"
            }
    }
}

private fun isMostlyChineseText(text: String): Boolean {
    var cjk = 0
    var latin = 0
    for (ch in text) {
        when {
            ch in '\u3400'..'\u4DBF' || ch in '\u4E00'..'\u9FFF' || ch in '\uF900'..'\uFAFF' -> cjk++
            ch in 'A'..'Z' || ch in 'a'..'z' -> latin++
        }
    }
    return cjk > 0 && (cjk >= latin || cjk * 3 >= cjk + latin)
}

private fun String.toHttpUrlOrNullSafe(): HttpUrl? = runCatching { toHttpUrl() }.getOrNull()

private suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
    enqueue(object : Callback {
        override fun onResponse(call: Call, response: Response) { cont.resume(response) { _, _, _ -> response.close() } }
        override fun onFailure(call: Call, e: IOException) { cont.resumeWithException(e) }
    })
    cont.invokeOnCancellation { runCatching { cancel() } }
}
