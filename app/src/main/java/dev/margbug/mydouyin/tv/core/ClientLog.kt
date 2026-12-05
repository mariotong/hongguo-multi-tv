package dev.margbug.mydouyin.tv.core

import android.content.Context
import android.content.res.Configuration
import android.os.Build
import java.io.File
import java.util.concurrent.Executors
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * What the app does, kept to diagnose it on a TV nobody can attach to: keys, state changes,
 * pages, requests, playback, toasts and crashes. Entries go to a file as they happen, so a
 * crash's are kept, and are uploaded in batches ([upload]) to the OpenAPI server.
 */
object ClientLog {
    /** The file keeps at most this much not yet uploaded; the oldest half goes past it. */
    private const val MAX_FILE_BYTES = 2L shl 20
    private const val BATCH = 500

    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "client-log").apply { isDaemon = true } }
    private var file: File? = null
    private var device: JsonObject = JsonObject(emptyMap())

    fun init(context: Context, clientId: String) {
        if (file != null) return
        file = File(context.filesDir, "client-log.jsonl")
        device = deviceInfo(context, clientId)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            // Written here, not on [io]: the process ends when this returns.
            runCatching { append(entry("crash", "${e.javaClass.name}: ${e.message}", arrayOf("thread" to t.name, "stack" to e.stackTraceToString().take(8000)))) }
            previous?.uncaughtException(t, e)
        }
        log("app", "start", "version" to device["appVersion"], "model" to device["model"])
    }

    /** Records [msg] under [tag] with [data] as strings. Cheap: the write happens off the caller's thread. */
    fun log(tag: String, msg: String, vararg data: Pair<String, Any?>) {
        if (file == null) return
        val line = entry(tag, msg, data)
        io.execute { runCatching { append(line) } }
    }

    /** Sends what is not yet uploaded, a batch at a time; what fails to send stays for the next time. */
    suspend fun upload(client: CoreClient) {
        val f = file ?: return
        while (true) {
            val lines = onIo { if (f.exists()) f.useLines { it.take(BATCH).toList() } else emptyList() }
            if (lines.isEmpty()) return
            client.uploadLogs("""{"device":$device,"entries":[${lines.joinToString(",")}]}""")
            onIo { drop(f, lines.size) }
            if (lines.size < BATCH) return
        }
    }

    private fun entry(tag: String, msg: String, data: Array<out Pair<String, Any?>>): String =
        buildJsonObject {
            put("t", System.currentTimeMillis())
            put("tag", tag)
            put("msg", msg)
            data.forEach { (k, v) -> if (v != null) put(k, v as? JsonPrimitive ?: JsonPrimitive(v.toString())) }
        }.toString()

    private fun append(line: String) {
        val f = file ?: return
        synchronized(this) {
            if (f.length() > MAX_FILE_BYTES) drop(f, f.useLines { it.count() } / 2)
            f.appendText(line + "\n")
        }
    }

    /** Drops the first [n] lines of [f]. */
    private fun drop(f: File, n: Int) = synchronized(this) {
        val rest = f.useLines { it.drop(n).toList() }
        f.writeText(if (rest.isEmpty()) "" else rest.joinToString("\n", postfix = "\n"))
    }

    private suspend fun <T> onIo(block: () -> T): T = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { block() }

    private fun deviceInfo(context: Context, clientId: String): JsonObject {
        val dm = context.resources.displayMetrics
        val version = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull()
        return buildJsonObject {
            put("clientId", clientId)
            put("appVersion", version.orEmpty())
            put("manufacturer", Build.MANUFACTURER)
            put("model", Build.MODEL)
            put("device", Build.DEVICE)
            put("android", Build.VERSION.RELEASE)
            put("sdk", Build.VERSION.SDK_INT)
            put("screen", "${dm.widthPixels}x${dm.heightPixels}")
            put("densityDpi", dm.densityDpi)
            put("tv", (context.resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_TELEVISION)
        }
    }
}
