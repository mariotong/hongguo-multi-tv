package dev.margbug.mydouyin.tv.player

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.view.PixelCopy
import android.view.SurfaceView
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import dev.margbug.mydouyin.tv.core.ClientLog
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.max
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * On-device real-time subtitle OCR for hard-subbed short dramas (when the platform provides no soft
 * SRT/VTT track). Reads only the clean video SurfaceView via PixelCopy so Compose overlays drawn
 * above the video never feed back into OCR.
 */
internal class LiveSubtitleOcr {
    private val recognizer by lazy {
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }
    private val copyThread = HandlerThread("subtitle-ocr-copy").apply { start() }
    private val copyHandler = Handler(copyThread.looper)

    @Volatile
    private var reusableBitmap: Bitmap? = null

    suspend fun recognizeSubtitle(surfaceView: SurfaceView): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return null
        val surface = surfaceView.holder?.surface ?: return null
        if (!surface.isValid) return null
        val sw = surfaceView.width
        val sh = surfaceView.height
        if (sw < 120 || sh < 120) return null

        // Copy the full SurfaceView into a compact scaled bitmap (immune to SurfaceView vs video
        // buffer resolution mismatch on 1080p/1440p/4K displays), then crop the lower subtitle band.
        val fullW = 480
        val fullH = ((sh.toFloat() * fullW) / sw).toInt().coerceIn(240, 960)
        val fullBitmap = acquireBitmap(fullW, fullH)

        val copied = suspendCancellableCoroutine<Boolean> { cont ->
            try {
                PixelCopy.request(
                    surfaceView,
                    fullBitmap,
                    { result -> if (cont.isActive) cont.resume(result == PixelCopy.SUCCESS) },
                    copyHandler,
                )
            } catch (_: Throwable) {
                if (cont.isActive) cont.resume(false)
            }
        }
        if (!copied) return null

        val cropY = (fullH * 0.45f).toInt().coerceIn(0, fullH - 32)
        val cropH = (fullH * 0.50f).toInt().coerceIn(32, fullH - cropY)
        val cropBitmap = Bitmap.createBitmap(fullBitmap, 0, cropY, fullW, cropH)
        return try {
            val result = runOcr(cropBitmap) ?: return null
            withContext(Dispatchers.Default) {
                extractCaptionText(result, fullW, cropH)
            }
        } finally {
            cropBitmap.recycle()
        }
    }

    private fun acquireBitmap(width: Int, height: Int): Bitmap {
        val current = reusableBitmap
        if (current != null && !current.isRecycled && current.width == width && current.height == height) {
            return current
        }
        current?.recycle()
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { reusableBitmap = it }
    }

    private suspend fun runOcr(bitmap: Bitmap): Text? = suspendCancellableCoroutine { cont ->
        try {
            val image = InputImage.fromBitmap(bitmap, 0)
            recognizer.process(image)
                .addOnSuccessListener { text -> if (cont.isActive) cont.resume(text) }
                .addOnFailureListener { if (cont.isActive) cont.resume(null) }
        } catch (err: Throwable) {
            ClientLog.log("subtitle_ocr", "process error", "msg" to (err.message ?: ""))
            if (cont.isActive) cont.resume(null)
        }
    }

    fun close() {
        runCatching { recognizer.close() }
        runCatching { copyThread.quitSafely() }
        reusableBitmap?.recycle()
        reusableBitmap = null
    }

    companion object {
        private val WATERMARK_RE = Regex(
            """^(?:pinedrama|dramabox|reelshort|netshort|dramawave|flextv|flickreels|stardusttv|goodshort|cubetv|exclusive|tiktok|ep\.?\s*\d+|episode\s*\d+|第\s*\d+\s*集|@\w+)$""",
            RegexOption.IGNORE_CASE,
        )
        private val MEANINGFUL_CHAR_RE = Regex("""[A-Za-z\u3400-\u9FFF]""")
        private val MULTI_SPACE_RE = Regex("""\s+""")

        internal fun extractCaptionText(result: Text, width: Int, height: Int): String? {
            val minLineHeight = (height * 0.04f).toInt().coerceAtLeast(10)
            val candidates = ArrayList<Pair<Int, String>>()
            for (block in result.textBlocks) {
                for (line in block.lines) {
                    val box = line.boundingBox ?: continue
                    if (box.height() < minLineHeight) continue
                    // Skip text pushed all the way to the far corners (watermarks/logos).
                    val centerX = (box.left + box.right) / 2f
                    if (centerX < width * 0.12f || centerX > width * 0.88f) continue
                    val cleaned = MULTI_SPACE_RE.replace(line.text.trim(), " ")
                    if (cleaned.length < 2) continue
                    if (!MEANINGFUL_CHAR_RE.containsMatchIn(cleaned)) continue
                    if (WATERMARK_RE.matches(cleaned)) continue
                    candidates += box.top to cleaned
                }
            }
            if (candidates.isEmpty()) return null
            candidates.sortBy { it.first }
            val joined = candidates.joinToString(" ") { it.second }.trim()
            return joined.takeIf { it.length in 2..180 }
        }

        internal fun isSimilar(a: String, b: String): Boolean {
            if (a.equals(b, ignoreCase = true)) return true
            val na = a.lowercase().filter { it.isLetterOrDigit() || it in '\u4E00'..'\u9FFF' }
            val nb = b.lowercase().filter { it.isLetterOrDigit() || it in '\u4E00'..'\u9FFF' }
            if (na == nb) return true
            if (na.isEmpty() || nb.isEmpty()) return false
            val maxLen = max(na.length, nb.length)
            if (abs(na.length - nb.length) > max(3, maxLen / 4)) return false
            // Quick bigram Jaccard similarity to suppress 1-char OCR jitter without heavy allocation.
            if (na.length < 4 || nb.length < 4) return na == nb
            val setA = HashSet<String>(na.length)
            for (i in 0 until na.length - 1) setA += na.substring(i, i + 2)
            var hit = 0
            val totalB = nb.length - 1
            for (i in 0 until totalB) {
                if (nb.substring(i, i + 2) in setA) hit++
            }
            val union = setA.size + totalB - hit
            return union > 0 && hit.toFloat() / union >= 0.72f
        }
    }
}
