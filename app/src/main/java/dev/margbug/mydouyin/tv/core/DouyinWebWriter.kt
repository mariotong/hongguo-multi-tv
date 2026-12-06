package dev.margbug.mydouyin.tv.core

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive

class DouyinLocalLoginRequiredException(message: String) : IllegalStateException(message)

/**
 * Runs Douyin write operations (like / collect / follow) directly inside a lazy,
 * device-local Android WebView so Douyin's `bd-ticket-guard` / `is_dbsc` device-bound
 * ECDSA keys match the session that logged in on this TV and never revoke the account.
 *
 * No WebView is allocated at startup; it is created only on the first Douyin write.
 */
class DouyinWebWriter(private val context: Context) {
    private var webView: WebView? = null
    private var pageLoaded = false
    private var pageReady: CompletableDeferred<Unit>? = null
    private val pending = ConcurrentHashMap<String, CancellableContinuation<String>>()
    private val evalLock = Mutex()
    private var seq = 0L

    fun hasLocalSession(): Boolean {
        val raw = runCatching { CookieManager.getInstance().getCookie(DOUYIN_ORIGIN) }.getOrNull().orEmpty()
        return raw.split(';').any { pair ->
            val sep = pair.indexOf('=')
            sep > 0 && pair.substring(0, sep).trim() == "sessionid" && pair.substring(sep + 1).trim().isNotEmpty()
        }
    }

    fun resetPage() {
        Handler(Looper.getMainLooper()).post {
            pageLoaded = false
            pageReady = null
        }
    }

    fun close() {
        Handler(Looper.getMainLooper()).post {
            webView?.stopLoading()
            webView?.destroy()
            webView = null
            pageLoaded = false
            pageReady = null
        }
    }

    suspend fun interact(req: InteractRequest, current: PlayActions): PlayActions {
        if (!hasLocalSession()) {
            throw DouyinLocalLoginRequiredException("请先在本机扫码登录抖音，以启用点赞、收藏、关注")
        }
        return evalLock.withLock {
            withContext(Dispatchers.Main) {
                withTimeout(30_000L) {
                    val (view, freshLoad) = ensureDouyinPage()
                    if (freshLoad) {
                        // Give Douyin's bd-ticket-guard / webmssdk scripts a moment to initialize.
                        delay(1_200L)
                    }
                    val script = buildInteractScript(req)
                    var lastRep: WriteReply? = null
                    for (attempt in 0 until 2) {
                        if (attempt > 0) delay(1_000L)
                        val raw = evalPromise(view, script)
                        val rep = runCatching { CoreJson.decodeFromString(WriteReply.serializer(), raw) }.getOrNull()
                        lastRep = rep
                        if (rep != null) {
                            if (rep.code == 8) {
                                throw DouyinLocalLoginRequiredException("本机抖音登录已过期，请重新扫码登录")
                            }
                            if (rep.http == 200 && rep.code == 0) {
                                runCatching { CookieManager.getInstance().flush() }
                                return@withTimeout applyAction(req, current)
                            }
                        }
                    }
                    val rep = lastRep
                    if (rep == null) {
                        throw IllegalStateException("本机抖音操作返回为空，请稍后重试")
                    }
                    throw IllegalStateException("抖音未接受操作（HTTP ${rep.http}）：${rep.text.take(120)}")
                }
            }
        }
    }

    private fun applyAction(req: InteractRequest, current: PlayActions): PlayActions = when (req.action) {
        InteractAction.LIKE -> {
            val delta = if (req.on == current.liked) 0L else if (req.on) 1L else -1L
            current.copy(liked = req.on, likeCount = (current.likeCount + delta).coerceAtLeast(0L))
        }
        InteractAction.COLLECT -> {
            val delta = if (req.on == current.collected) 0L else if (req.on) 1L else -1L
            current.copy(collected = req.on, collectCount = (current.collectCount + delta).coerceAtLeast(0L))
        }
        InteractAction.FOLLOW -> current.copy(followed = req.on)
        else -> current
    }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    private suspend fun ensureDouyinPage(): Pair<WebView, Boolean> {
        val view = webView ?: try {
            WebView(context).also { v ->
                v.settings.javaScriptEnabled = true
                v.settings.domStorageEnabled = true
                v.settings.userAgentString = DESKTOP_CHROME_USER_AGENT
                val cm = CookieManager.getInstance()
                cm.setAcceptCookie(true)
                cm.setAcceptThirdPartyCookies(v, true)
                v.addJavascriptInterface(object {
                    @JavascriptInterface
                    fun done(id: String, value: String?) {
                        pending.remove(id)?.resume(value.orEmpty())
                    }

                    @JavascriptInterface
                    fun fail(id: String, message: String?) {
                        pending.remove(id)?.resumeWithException(IllegalStateException(message ?: "script failed"))
                    }
                }, JS_CALLBACK)
                v.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, finished: String?) {
                        pageReady?.complete(Unit)
                    }

                    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                        if (!request.isForMainFrame) return
                        pageLoaded = false
                        pageReady?.completeExceptionally(IllegalStateException("抖音页面打不开：${error.description}"))
                    }
                }
                webView = v
            }
        } catch (t: Throwable) {
            throw IllegalStateException("此设备没有可用的 WebView：${t.message}")
        }

        val freshLoad = !pageLoaded
        if (freshLoad) {
            pageLoaded = true
            pageReady = CompletableDeferred()
            view.loadUrl(DOUYIN_ORIGIN)
        }
        pageReady?.await()
        return view to freshLoad
    }

    private suspend fun evalPromise(view: WebView, bodyJs: String): String =
        suspendCancellableCoroutine { cont ->
            val id = "d${++seq}"
            pending[id] = cont
            cont.invokeOnCancellation { pending.remove(id) }
            val key = JsonPrimitive(id)
            val wrapped = "(async function(){\n$bodyJs\n})().then(" +
                "function(v){ $JS_CALLBACK.done($key, typeof v === 'string' ? v : JSON.stringify(v === undefined ? null : v)); }," +
                "function(e){ $JS_CALLBACK.fail($key, String(e && e.message || e)); });"
            view.evaluateJavascript(wrapped, null)
        }

    private fun buildInteractScript(req: InteractRequest): String {
        val baseQuery = "device_platform=webapp&aid=6383&channel=channel_pc_web&pc_client_type=1&version_code=170400&version_name=17.4.0"
        val onInt = if (req.on) 1 else 0
        val idEnc = URLEncoder.encode(req.id, "UTF-8")
        return when (req.action) {
            InteractAction.LIKE -> {
                val url = JsonPrimitive("https://www-hj.douyin.com/aweme/v1/web/commit/item/digg/?$baseQuery")
                val body = JsonPrimitive("aweme_id=$idEnc&item_type=0&type=$onInt")
                fetchFormScript(url, body)
            }
            InteractAction.COLLECT -> {
                val url = JsonPrimitive("https://www-hj.douyin.com/aweme/v1/web/aweme/collect/?$baseQuery")
                val body = JsonPrimitive("action=$onInt&aweme_id=$idEnc&aweme_type=0")
                fetchFormScript(url, body)
            }
            InteractAction.FOLLOW -> {
                val authorNumeric = req.authorId.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }.orEmpty()
                val uidLit = JsonPrimitive(authorNumeric)
                val detailUrl = JsonPrimitive("https://www.douyin.com/aweme/v1/web/aweme/detail/?$baseQuery&aweme_id=$idEnc")
                val followUrl = JsonPrimitive("https://www.douyin.com/aweme/v1/web/commit/follow/user/?$baseQuery")
                """
                let uid = $uidLit;
                if (!uid) {
                  const dr = await fetch($detailUrl, { credentials: "include" });
                  const dj = await dr.json().catch(() => null);
                  uid = String(dj?.aweme_detail?.author?.uid || "");
                }
                if (!uid) {
                  return { http: 400, code: -1, text: "无法获取作者 UID" };
                }
                const body = "user_id=" + encodeURIComponent(uid) + "&type=$onInt";
                const r = await fetch($followUrl, {
                  method: "POST",
                  credentials: "include",
                  headers: { "content-type": "application/x-www-form-urlencoded; charset=UTF-8" },
                  body
                });
                const t = await r.text();
                let code = null;
                try { code = JSON.parse(t).status_code; } catch {}
                return { http: r.status, code, text: t.slice(0, 300) };
                """.trimIndent()
            }
            else -> """return { http: 400, code: -1, text: "unsupported action" };"""
        }
    }

    private fun fetchFormScript(urlLit: JsonPrimitive, bodyLit: JsonPrimitive): String = """
        const r = await fetch($urlLit, {
          method: "POST",
          credentials: "include",
          headers: { "content-type": "application/x-www-form-urlencoded; charset=UTF-8" },
          body: $bodyLit
        });
        const t = await r.text();
        let code = null;
        try { code = JSON.parse(t).status_code; } catch {}
        return { http: r.status, code, text: t.slice(0, 300) };
    """.trimIndent()

    @Serializable
    private data class WriteReply(
        val http: Int = 0,
        val code: Int? = null,
        val text: String = "",
    )

    companion object {
        private const val DOUYIN_ORIGIN = "https://www.douyin.com/"
        private const val JS_CALLBACK = "__douyinWriterBridge"
    }
}
