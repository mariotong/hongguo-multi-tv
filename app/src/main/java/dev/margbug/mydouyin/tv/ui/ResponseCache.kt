package dev.margbug.mydouyin.tv.ui

import dev.margbug.mydouyin.tv.core.CoreJson
import java.io.File
import kotlinx.serialization.KSerializer

/**
 * Core responses kept on disk under [dir], one file per key, so what was shown before shows at
 * once on the next start while the core is asked again. Holds at most [maxFiles], dropping the
 * least recently written. Blocking IO.
 */
internal class ResponseCache(private val dir: File, private val maxFiles: Int = 400) {
    fun <T> read(key: String, serializer: KSerializer<T>): T? =
        runCatching { CoreJson.decodeFromString(serializer, file(key).readText()) }.getOrNull()

    fun <T> write(key: String, serializer: KSerializer<T>, value: T) {
        runCatching {
            dir.mkdirs()
            val f = file(key)
            val tmp = File(dir, f.name + ".tmp")
            tmp.writeText(CoreJson.encodeToString(serializer, value))
            tmp.renameTo(f)
            val all = dir.listFiles().orEmpty()
            if (all.size > maxFiles) all.sortedBy { it.lastModified() }.take(all.size - maxFiles).forEach { it.delete() }
        }
    }

    fun remove(key: String) {
        file(key).delete()
    }

    /** Drops every key starting with [prefix]. */
    fun removeAll(prefix: String) {
        val name = safe(prefix)
        dir.listFiles().orEmpty().filter { it.name.startsWith(name) }.forEach { it.delete() }
    }

    private fun file(key: String) = File(dir, safe(key) + ".json")

    private fun safe(key: String) = key.map { if (it.isLetterOrDigit() || it == '-') it else '_' }.joinToString("")
}
