package dev.margbug.mydouyin.tv.player

import java.io.IOException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** One timed caption; a bilingual cue carries one line per language, primary first. */
/** [primary] is the line shown alone when bilingual display is off (the Chinese one for bilingual cues). */
data class Cue(val startMs: Long, val endMs: Long, val lines: List<String>, val primary: Int = 0)

/** Parses WebVTT and SRT (the core serves either, contract §6 `/api/v1/subtitle`). */
object SubtitleParser {
    private val TIMING = Regex("""((?:\d+:)?\d{1,2}:\d{2}[.,]\d{1,3})\s*-->\s*((?:\d+:)?\d{1,2}:\d{2}[.,]\d{1,3})""")
    private val TAG = Regex("""<[^>]+>|\{\\[^}]*\}""")

    fun parse(text: String): List<Cue> {
        val cues = ArrayList<Cue>()
        val blocks = text.replace("\r\n", "\n").replace('\r', '\n').trimStart('\uFEFF').split(Regex("\n\\s*\n"))
        for (block in blocks) {
            val lines = block.lines()
            val timingAt = lines.indexOfFirst { TIMING.containsMatchIn(it) }
            if (timingAt < 0) continue
            val m = TIMING.find(lines[timingAt]) ?: continue
            val body = lines.drop(timingAt + 1)
                .map { it.replace(TAG, "").replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").trim() }
                .filter { it.isNotEmpty() }
            if (body.isEmpty()) continue
            cues += Cue(timestamp(m.groupValues[1]), timestamp(m.groupValues[2]), body)
        }
        cues.sortBy { it.startMs }
        return cues
    }

    /** `hh:mm:ss.mmm`, `mm:ss.mmm` or SRT's `hh:mm:ss,mmm`. */
    fun timestamp(s: String): Long {
        val (clock, fraction) = s.replace(',', '.').split('.').let { it[0] to it.getOrElse(1) { "0" } }
        val parts = clock.split(':').map { it.toLong() }
        val seconds = parts.fold(0L) { acc, v -> acc * 60 + v }
        return seconds * 1000 + fraction.padEnd(3, '0').take(3).toLong()
    }
}

/** Sorted cues with a lookup by playback position. */
class CueTrack(private val cues: List<Cue>, private val bilingual: Boolean) {
    private val starts = LongArray(cues.size) { cues[it].startMs }

    /** Lines to show at [positionMs]; a bilingual track shows only its primary line when [showBoth] is off. */
    fun linesAt(positionMs: Long, showBoth: Boolean): List<String> {
        var i = starts.binarySearch(positionMs).let { if (it >= 0) it else -it - 2 }
        // Last cue starting at this exact time wins its slot; earlier ones may still overlap.
        while (i + 1 < starts.size && starts[i + 1] == positionMs) i++
        val out = ArrayList<String>(2)
        var j = i
        var scanned = 0
        while (j >= 0 && scanned < 8) {
            val c = cues[j]
            if (positionMs < c.endMs) out.addAll(0, if (bilingual && !showBoth) listOfNotNull(c.lines.getOrNull(c.primary) ?: c.lines.firstOrNull()) else c.lines)
            j--
            scanned++
        }
        return out
    }

    val all: List<Cue> get() = cues
}

internal fun isChineseSubtitle(language: String): Boolean =
    language.substringBefore('-').lowercase() in setOf("zh", "cmn", "yue", "zho", "chi")

internal fun isEnglishSubtitle(language: String): Boolean =
    language.substringBefore('-').lowercase() in setOf("en", "eng")

/** Pairs official Chinese and English subtitle tracks by timestamp overlap into bilingual cues. */
internal fun mergeBilingualCues(zhCues: List<Cue>, enCues: List<Cue>): List<Cue> {
    if (zhCues.isEmpty()) return enCues
    if (enCues.isEmpty()) return zhCues
    val out = ArrayList<Cue>(enCues.size)
    var zhCursor = 0
    for (en in enCues) {
        val enText = en.lines.joinToString(" ").trim()
        val start = en.startMs
        val end = en.endMs
        val mid = (start + end) / 2L
        while (zhCursor < zhCues.size && zhCues[zhCursor].endMs < start - 800L) zhCursor++
        var bestZh = ""
        var bestScore = Long.MIN_VALUE
        var scan = zhCursor
        while (scan < zhCues.size && zhCues[scan].startMs <= end + 800L) {
            val z = zhCues[scan]
            val overlap = minOf(end, z.endMs) - maxOf(start, z.startMs)
            val zMid = (z.startMs + z.endMs) / 2L
            val dist = kotlin.math.abs(mid - zMid)
            val score = overlap * 10L - dist
            if ((overlap > 0L || dist <= 700L) && score > bestScore) {
                bestScore = score
                bestZh = z.lines.joinToString(" ").trim()
            }
            scan++
        }
        val lines = buildList {
            if (enText.isNotEmpty() && !enText.equals(bestZh, ignoreCase = true)) add(enText)
            if (bestZh.isNotEmpty()) add(bestZh)
        }
        if (lines.isNotEmpty()) out += Cue(start, end, lines, primary = lines.size - 1)
    }
    return out
}

internal suspend fun translateSubtitleCues(
    cues: List<Cue>,
    language: String,
    translate: suspend (String) -> List<String>,
): List<Cue> {
    val result = cues.toMutableList()
    val pending = mutableListOf<Pair<Int, String>>()
    var characters = 0
    val source = language.substringBefore('-').lowercase().takeIf { it.matches(Regex("[a-z]{2,3}")) && it != "und" }

    suspend fun sendBatch() {
        if (pending.isEmpty()) return
        val body = buildJsonObject {
            put("target", "zh-en")
            if (source != null) put("source", source)
            put("text", JsonArray(pending.map { JsonPrimitive(it.second) }))
        }.toString()
        val translated = translate(body)
        if (translated.size != pending.size) throw IOException("字幕翻译结果数量不匹配")
        pending.zip(translated).forEach { (entry, translation) ->
            val parts = translation.lines().map { it.trim() }.filter { it.isNotEmpty() }
            if (parts.isNotEmpty()) {
                val cue = cues[entry.first]
                val lines = if (parts.size >= 2) {
                    listOf(parts[0], parts.drop(1).joinToString(" "))
                } else {
                    val only = parts[0]
                    val orig = cue.lines.joinToString(" ").trim()
                    if (orig.isNotEmpty() && !orig.equals(only, ignoreCase = true)) listOf(only, orig) else listOf(only)
                }
                result[entry.first] = cue.copy(lines = lines)
            }
        }
        pending.clear()
        characters = 0
    }

    cues.forEachIndexed { index, cue ->
        val text = cue.lines.joinToString(" ").trim()
        if (text.length !in 1..1000) return@forEachIndexed
        if (characters + text.length > 1000 || pending.size == 32) sendBatch()
        pending += index to text
        characters += text.length
    }
    sendBatch()
    return result
}
