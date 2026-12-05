package dev.margbug.mydouyin.tv.player

import android.os.SystemClock

/** How the video fills the stage. */
enum class VideoFrameMode(val label: String) {
    FIT("完整画面"),
    ZOOM("等比铺满"),
    FILL("拉伸铺满"),
}

/** When to prepare what plays next: early for a short clip, in the last 35 s (at speed) of a long one. */
object PrefetchPolicy {
    fun shouldPrefetch(positionMs: Long, durationMs: Long, speed: Float): Boolean {
        if (durationMs <= 0 || positionMs < 0 || positionMs >= durationMs || !speed.isFinite() || speed <= 0f) return false
        if (durationMs <= 180_000 && positionMs >= 2_000) return true
        return (durationMs - positionMs) / speed <= 35_000f
    }
}

/** Stops playback after some minutes, or once some episodes have ended. */
class SleepTimer(private val clock: () -> Long = { SystemClock.elapsedRealtime() }) {
    private var deadlineMs: Long? = null
    var episodesLeft = 0
        private set

    val active: Boolean get() = deadlineMs != null || episodesLeft > 0

    fun cancel() {
        deadlineMs = null
        episodesLeft = 0
    }

    fun afterMinutes(minutes: Int) {
        cancel()
        if (minutes > 0) deadlineMs = clock() + minutes * 60_000L
    }

    fun afterEpisodes(count: Int) {
        cancel()
        if (count > 0) episodesLeft = count
    }

    fun remainingMillis(): Long? = deadlineMs?.let { (it - clock()).coerceAtLeast(0) }

    /** Whether the time is up; a timer that fires is done. */
    fun poll(): Boolean {
        val deadline = deadlineMs ?: return false
        if (clock() < deadline) return false
        cancel()
        return true
    }

    /** Counts an ended episode; true when playback should stop now. */
    fun onEpisodeEnded(): Boolean {
        if (poll()) return true
        if (episodesLeft <= 0) return false
        episodesLeft--
        return episodesLeft == 0
    }

    fun label(): String = remainingMillis()?.let { "${(it + 59_999) / 60_000}分钟" } ?: when {
        episodesLeft == 1 -> "本集播完"
        episodesLeft > 1 -> "剩 $episodesLeft 集"
        else -> "关闭"
    }
}

/** Automatic retries of a failed stream: three, backing off 1 s, 2.5 s, then 5 s. */
class RecoveryBudget {
    var attempts = 0
        private set

    val remaining: Boolean get() = attempts < 3

    val delayMillis: Long? get() = listOf(1_000L, 2_500L, 5_000L).getOrNull(attempts)

    fun consume(): Boolean {
        if (!remaining) return false
        attempts++
        return true
    }

    fun reset() {
        attempts = 0
    }
}
