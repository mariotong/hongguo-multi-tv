package dev.margbug.mydouyin.tv.core

import android.content.Context
import android.os.Build
import android.provider.Settings
import android.util.Base64
import dev.margbug.mydouyin.tv.BuildConfig
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

/** Interface interaction mode: auto-detect, force TV D-pad mode, or force touch mode. */
enum class UiModePref(val key: String) {
    AUTO("auto"),
    TV("tv"),
    TOUCH("touch");

    companion object {
        fun fromKey(k: String?): UiModePref = entries.firstOrNull { it.key == k } ?: AUTO
    }
}

enum class DramaTranslateMode(val key: String, val label: String) {
    BILINGUAL("bilingual", "译 双语"),
    ZH("zh", "译 中文"),
    OFF("off", "译 原文");

    fun next(): DramaTranslateMode = when (this) {
        BILINGUAL -> ZH
        ZH -> OFF
        OFF -> BILINGUAL
    }

    companion object {
        fun fromKey(k: String?): DramaTranslateMode = entries.firstOrNull { it.key == k } ?: BILINGUAL
    }
}

/** Stored OpenAPI connection preferences (remote multi-TV OpenAPI + upstream Hongguo OpenAPI). */
data class OpenApiConfig(
    val multiTvUrl: String,
    val apiKey: String,
    val hongguoApiBase: String,
)

object OpenApiPrefs {
    private const val PREF = "openapi_config"
    private const val KEY_MULTI_URL = "multi_tv_url"
    private const val KEY_API_KEY = "api_key"
    private const val KEY_HONGGUO_BASE = "hongguo_api_base"
    private const val KEY_UI_MODE = "ui_mode"
    private const val KEY_HONGGUO_FEED = "hongguo_feed"
    private const val KEY_DRAMA_TRANSLATE = "drama_translate"

    fun load(context: Context): OpenApiConfig {
        val p = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val multiUrl = (p.getString(KEY_MULTI_URL, null) ?: BuildConfig.MULTI_TV_OPENAPI_URL).trim().trimEnd('/')
        val apiKey = (p.getString(KEY_API_KEY, null) ?: BuildConfig.OPENAPI_KEY).trim()
        val hgBase = (p.getString(KEY_HONGGUO_BASE, null) ?: BuildConfig.HONGGUO_OPENAPI_BASE_URL)
            .trim()
            .trimEnd('/')
        return OpenApiConfig(multiUrl, apiKey, hgBase)
    }

    fun save(context: Context, config: OpenApiConfig) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString(KEY_MULTI_URL, config.multiTvUrl.trim().trimEnd('/'))
            .putString(KEY_API_KEY, config.apiKey.trim())
            .putString(KEY_HONGGUO_BASE, config.hongguoApiBase.trim().trimEnd('/'))
            .apply()
    }

    fun loadUiMode(context: Context): UiModePref {
        val p = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        return UiModePref.fromKey(p.getString(KEY_UI_MODE, null))
    }

    fun loadHongguoFeed(context: Context): Boolean =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getBoolean(KEY_HONGGUO_FEED, false)

    fun saveHongguoFeed(context: Context, on: Boolean) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putBoolean(KEY_HONGGUO_FEED, on).apply()
    }

    private const val KEY_DRAMA_TRANSLATE_MODE = "drama_translate_mode"

    fun loadDramaTranslateMode(context: Context): DramaTranslateMode {
        val prefs = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val stored = prefs.getString(KEY_DRAMA_TRANSLATE_MODE, null)
        if (stored != null) return DramaTranslateMode.fromKey(stored)
        return if (prefs.getBoolean(KEY_DRAMA_TRANSLATE, true)) DramaTranslateMode.BILINGUAL else DramaTranslateMode.OFF
    }

    fun saveDramaTranslateMode(context: Context, mode: DramaTranslateMode) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString(KEY_DRAMA_TRANSLATE_MODE, mode.key)
            .putBoolean(KEY_DRAMA_TRANSLATE, mode != DramaTranslateMode.OFF)
            .apply()
    }

    fun saveUiMode(context: Context, mode: UiModePref) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString(KEY_UI_MODE, mode.key)
            .apply()
    }
}

/**
 * Per-device client login credentials stored strictly on the TV client and passed
 * to the stateless OpenAPI server via `X-Client-Id` + `X-Client-Auth` headers.
 */
object ClientAuthStore {
    private const val PREF = "client_auth_credentials"
    private const val KEY_CLIENT_ID = "_client_id"
    private val mapSer = MapSerializer(String.serializer(), String.serializer())

    fun clientId(context: Context): String {
        val p = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        return p.getString(KEY_CLIENT_ID, null) ?: "tv-client-${UUID.randomUUID()}".also {
            p.edit().putString(KEY_CLIENT_ID, it).apply()
        }
    }

    fun save(context: Context, mode: Mode, credential: String) {
        val c = credential.trim()
        if (c.isEmpty()) return
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString("cred_${mode.id}", c)
            .apply()
    }

    fun remove(context: Context, mode: Mode) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .remove("cred_${mode.id}")
            .apply()
    }

    fun headerValue(context: Context): String {
        val p = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val map = LinkedHashMap<String, String>()
        for (m in Mode.entries) {
            val v = p.getString("cred_${m.id}", null)?.trim().orEmpty()
            if (v.isNotEmpty()) map[m.id] = v
        }
        if (map.isEmpty()) return ""
        val json = CoreJson.encodeToString(mapSer, map)
        return Base64.encodeToString(json.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
    }
}

/** Outcome of starting the Go core or connecting to a remote OpenAPI server. */
sealed interface CoreStart {
    data class Ready(val endpoint: CoreEndpoint, val localEndpoint: CoreEndpoint? = null) : CoreStart
    /** Neither a remote OpenAPI URL nor an embedded libmydouyin_core.so is available. */
    data class LibraryMissing(val reason: String) : CoreStart
    data class Failed(val message: String) : CoreStart
}

/**
 * Connects either to a remote unified Multi-TV OpenAPI server (with optional embedded local Go core
 * for direct YouTube/TikTok playback on-device), or falls back to the in-process Go core
 * (`libmydouyin_core.so`) with Hongguo pointing at our Hongguo OpenAPI.
 */
object CoreRuntime {
    suspend fun start(context: Context, systemProxy: String): CoreStart = withContext(Dispatchers.IO) {
        val cfg = OpenApiPrefs.load(context)
        if (BuildConfig.API_SHORT_ONLY) {
            val base = cfg.hongguoApiBase.toHttpUrlOrNull()
            if (base == null || !base.isHttps || base.username.isNotEmpty() || base.password.isNotEmpty() ||
                base.query != null || base.fragment != null || base.encodedPath != "/"
            ) return@withContext CoreStart.Failed("请配置 HTTPS 红果 OpenAPI 根地址")
            if (cfg.apiKey.isEmpty()) return@withContext CoreStart.Failed("此电视需要分配红果访问 Key")
            val endpoint = CoreEndpoint(apiBaseUrl = base.toString().trimEnd('/'), token = cfg.apiKey, remoteOpenApi = true)
            return@withContext CoreStart.Ready(endpoint)
        }
        if (cfg.multiTvUrl.isNotEmpty()) {
            if (cfg.apiKey.isEmpty()) {
                return@withContext CoreStart.Failed("已配置远程 OpenAPI 地址，但尚未填写 Bearer API Key")
            }
            val endpoint = CoreEndpoint(
                apiBaseUrl = cfg.multiTvUrl,
                mediaBaseUrl = "${cfg.multiTvUrl}/v1/media",
                token = cfg.apiKey,
                remoteOpenApi = true,
            )
            val remoteReady = runCatching {
                val h = CoreClient(endpoint).health()
                endpoint.copy(remoteWebUrl = h.remoteWebUrl)
            }.getOrElse {
                return@withContext CoreStart.Failed("连接远程 OpenAPI 失败（${cfg.multiTvUrl}）：${it.message ?: it}")
            }
            // Only start the embedded local core alongside remote OpenAPI if any mode is routed or played there.
            val localEp = if (CoreClient.DIRECT_LOCAL_MODES.isNotEmpty() || CoreClient.LOCAL_PLAY_MODES.isNotEmpty()) {
                (startLocalCore(context, systemProxy, cfg, enableRemoteWeb = false) as? CoreStart.Ready)?.endpoint
            } else {
                null
            }
            return@withContext CoreStart.Ready(remoteReady, localEndpoint = localEp)
        }

        startLocalCore(context, systemProxy, cfg, enableRemoteWeb = true)
    }

    private fun startLocalCore(
        context: Context,
        systemProxy: String,
        cfg: OpenApiConfig,
        enableRemoteWeb: Boolean,
    ): CoreStart {
        CoreBridge.loadError?.let { return CoreStart.LibraryMissing(it.message ?: it.toString()) }
        val config = CoreStartConfig(
            deviceId = deviceId(context),
            deviceName = deviceName(context),
            appVersion = BuildConfig.VERSION_NAME,
            systemProxy = systemProxy,
            enableRemoteWeb = enableRemoteWeb,
            hongguoApiBase = cfg.hongguoApiBase,
            hongguoApiKey = cfg.apiKey,
        )
        val raw = runCatching {
            CoreBridge.startCore(
                context.filesDir.resolve("core").apply { mkdirs() }.absolutePath,
                context.cacheDir.resolve("core").apply { mkdirs() }.absolutePath,
                CoreJson.encodeToString(CoreStartConfig.serializer(), config),
            )
        }.getOrElse { return CoreStart.Failed(it.message ?: it.toString()) }
        return parse(raw)
    }

    fun parse(raw: String): CoreStart {
        val endpoint = runCatching { CoreJson.decodeFromString(CoreEndpoint.serializer(), raw) }
            .getOrElse { return CoreStart.Failed("startCore 返回了无法解析的结果") }
        return when {
            endpoint.error.isNotEmpty() -> CoreStart.Failed(endpoint.error)
            endpoint.apiBaseUrl.isEmpty() || endpoint.token.isEmpty() -> CoreStart.Failed("startCore 没有返回 apiBaseUrl/token")
            else -> CoreStart.Ready(endpoint)
        }
    }

    fun stop() {
        if (CoreBridge.isLoaded) runCatching { CoreBridge.stopCore() }
    }

    fun trimMemory(level: Int) {
        if (CoreBridge.isLoaded) runCatching { CoreBridge.trimMemory(level) }
    }

    private fun deviceId(context: Context): String {
        val prefs = context.getSharedPreferences("core", Context.MODE_PRIVATE)
        return prefs.getString("deviceId", null) ?: "android-tv-${UUID.randomUUID()}".also {
            prefs.edit().putString("deviceId", it).apply()
        }
    }

    private fun deviceName(context: Context): String {
        val name = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1) {
            runCatching { Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME) }.getOrNull()
        } else {
            null
        }
        return name?.takeIf { it.isNotBlank() } ?: "${Build.MANUFACTURER} ${Build.MODEL}".trim()
    }
}
