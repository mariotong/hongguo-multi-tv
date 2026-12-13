package dev.margbug.mydouyin.tv.player

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.source.preload.DefaultPreloadManager
import dev.margbug.mydouyin.tv.core.ClientLog
import dev.margbug.mydouyin.tv.core.CoreClient
import dev.margbug.mydouyin.tv.core.CoreException
import dev.margbug.mydouyin.tv.core.CoreJson
import dev.margbug.mydouyin.tv.core.DanmakuItem
import dev.margbug.mydouyin.tv.core.DanmakuMode
import dev.margbug.mydouyin.tv.core.DanmakuPage
import dev.margbug.mydouyin.tv.core.MediaCard
import dev.margbug.mydouyin.tv.core.Mode
import dev.margbug.mydouyin.tv.core.PlayRequest
import dev.margbug.mydouyin.tv.core.PlaySession
import dev.margbug.mydouyin.tv.core.ProgressReport
import dev.margbug.mydouyin.tv.core.StreamType
import dev.margbug.mydouyin.tv.core.SubtitleTrack
import dev.margbug.mydouyin.tv.core.TvSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/**
 * Owns the single ExoPlayer. TV SoCs allow one or two hardware decoders, so [suspend] (Activity
 * onStop) releases the player and its MediaCodecs outright, and [resume] (onStart) rebuilds it at
 * the saved position without the user noticing.
 */
@OptIn(UnstableApi::class)
class PlaybackController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val client: () -> CoreClient?,
    private val settings: () -> TvSettings,
    /** Playback reached the end (or the outro to skip): the owner picks what plays next. */
    private val onEnded: () -> Unit,
    /** Called once per session when remaining wall-clock time hits [PrefetchPolicy.shouldPrefetch]. */
    private val onNearEnd: (PlaySession) -> Unit = {},
    /** Called by automatic transient-error recovery (up to 3 retries at exact saved position). */
    private val onAutoRetry: (PlayRequest, Int) -> Unit = { _, _ -> },
    /** Optional toast notification hook (e.g. sleep timer triggered). */
    private val onNotice: (String) -> Unit = {},
) {
    var player: ExoPlayer? by mutableStateOf(null)
        private set
    var session: PlaySession? by mutableStateOf(null)
        private set
    var request: PlayRequest? by mutableStateOf(null)
        private set
    var isPlaying by mutableStateOf(false)
        private set
    var buffering by mutableStateOf(false)
        private set
    var error: String? by mutableStateOf(null)
        private set
    var autoRecovering by mutableStateOf(false)
        private set
    var speed by mutableFloatStateOf(1f)
        private set
    var videoAspect by mutableFloatStateOf(16f / 9f)
        private set
    /** The title ("source:id") whose frames [videoAspect] was measured from. */
    private var aspectMeasuredFor: String? = null
    var frameMode by mutableStateOf(VideoFrameMode.FIT)
        private set
    var sleepLabel by mutableStateOf("关闭")
        private set
    var cues: CueTrack? by mutableStateOf(null)
        private set
    var liveSubtitleLines: List<String> by mutableStateOf(emptyList())
        private set
    var subtitleId: String? by mutableStateOf(null)
        private set
    var subtitleStatus by mutableStateOf("")
        private set
    private var subtitleJob: Job? = null
    private var prefetchSubtitleJob: Job? = null
    private var liveOcrJob: Job? = null
    private var liveOcr: LiveSubtitleOcr? = null
    private var videoSurfaceRef: java.lang.ref.WeakReference<android.view.SurfaceView>? = null
    private val translatedSubtitles = android.util.LruCache<Pair<String, List<Cue>>, List<Cue>>(24)

    fun attachVideoSurface(view: android.view.SurfaceView?) {
        videoSurfaceRef = view?.let { java.lang.ref.WeakReference(it) }
    }

    fun detachVideoSurface(view: android.view.SurfaceView?) {
        if (view != null && videoSurfaceRef?.get() === view) {
            videoSurfaceRef = null
        }
    }

    val danmaku = DanmakuScheduler()
    private val sleepTimer = SleepTimer()
    private val recovery = RecoveryBudget()
    private var recoveryJob: Job? = null
    /** Caches what may play next into [MediaCache], from where each will start ([preloadStarts]). */
    private var preloader: DefaultPreloadManager? = null
    /** Start of each preloaded stream, by its ranking in [preloader]. */
    private val preloadStarts = HashMap<Int, Long>()
    /** The preloaded streams, oldest first, at most [MAX_PRELOADS]. */
    private val preloads = ArrayDeque<Pair<MediaItem, Int>>()
    private var preloadRank = 0
    private val preloadJobs = ArrayList<Job>()

    private var resumeAtMs = 0L
    private var resumePlaying = true
    private var progressJob: Job? = null
    private var liveSocket: WebSocket? = null
    private val loadedSegments = HashSet<Int>()
    private var endedFired = false
    private var nearEndFiredFor = ""
    private var lastReportKey = ""
    private var lastReportPosSec = -1
    private var lastReportAtMs = 0L

    private val listener = object : Player.Listener {
        override fun onIsPlayingChanged(playing: Boolean) {
            val wasPlaying = isPlaying
            isPlaying = playing
            if (wasPlaying && !playing && !endedFired) reportProgress()
        }

        override fun onPlaybackStateChanged(state: Int) {
            ClientLog.log("player", "state", "state" to playerStateName(state), "posMs" to positionMs())
            buffering = state == Player.STATE_BUFFERING
            if (state == Player.STATE_READY) {
                error = null
                cancelRecovery()
                recovery.reset()
            }
            if (state == Player.STATE_ENDED) fireEnded()
        }

        override fun onPlayerError(e: PlaybackException) {
            ClientLog.log("player", "error", "code" to e.errorCodeName, "message" to e.message, "cause" to e.cause?.toString()?.take(500), "posMs" to positionMs())
            reportProgress()
            val httpError = generateSequence<Throwable>(e) { it.cause }
                .filterIsInstance<androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException>().firstOrNull()
            val challenge = httpError?.headerFields?.any { (name, values) ->
                name.equals("cf-mitigated", ignoreCase = true) && values.any { it.equals("challenge", ignoreCase = true) }
            } == true
            val retryable = !challenge && httpError?.responseCode != 429 &&
                (e.errorCode in 2000..2999 || e.errorCode == PlaybackException.ERROR_CODE_TIMEOUT)
            val req = request
            val posSec = (positionMs() / 1000L).toInt().coerceAtLeast(0)
            if (retryable && req != null && recovery.remaining) {
                val delayMs = recovery.delayMillis ?: 2_000L
                recovery.consume()
                autoRecovering = true
                error = "网络波动（${e.errorCodeName}），${delayMs / 1000f}s 后自动重试 ${recovery.attempts}/3…"
                recoveryJob?.cancel()
                recoveryJob = scope.launch {
                    delay(delayMs)
                    if (autoRecovering && request == req) {
                        autoRecovering = false
                        ClientLog.log("player", "auto retry", "attempt" to recovery.attempts, "posSec" to posSec)
                        onAutoRetry(req, posSec)
                    }
                }
            } else {
                autoRecovering = false
                error = when {
                    challenge -> "视频片源遇到 Cloudflare 验证，已保留进度"
                    httpError?.responseCode == 429 -> "视频片源请求过多，请稍后重试"
                    else -> "播放失败：${e.errorCodeName}"
                }
            }
        }

        override fun onVideoSizeChanged(size: VideoSize) {
            ClientLog.log("player", "video size", "w" to size.width, "h" to size.height, "par" to size.pixelWidthHeightRatio)
            if (size.width > 0 && size.height > 0) {
                videoAspect = size.width * size.pixelWidthHeightRatio / size.height
                aspectMeasuredFor = session?.let { "${it.source.id}:${it.id}" }
            }
        }

        override fun onRenderedFirstFrame() {
            ClientLog.log("player", "first frame", "ms" to (SystemClock.elapsedRealtime() - openedAt))
        }
    }

    /** When the session playing was opened, to log how long its first frame took. */
    private var openedAt = 0L

    private fun playerStateName(state: Int) = when (state) {
        Player.STATE_IDLE -> "idle"
        Player.STATE_BUFFERING -> "buffering"
        Player.STATE_READY -> "ready"
        Player.STATE_ENDED -> "ended"
        else -> state.toString()
    }

    /** The card the user opened; its author id and badge go into progress reports. */
    private var origin: MediaCard? = null

    /** Starts [session]. [startAtSec] overrides the session's resume point (handoff, route/quality switch). */
    fun open(
        session: PlaySession,
        request: PlayRequest,
        startAtSec: Int? = null,
        origin: MediaCard? = null,
        recovering: Boolean = false,
    ) {
        if (this.session != null && !endedFired) reportProgress()
        openedAt = SystemClock.elapsedRealtime()
        ClientLog.log(
            "player", "open",
            "source" to session.source, "id" to session.id, "title" to session.title,
            "episode" to session.currentEpisodeIndex, "aspect" to session.aspectRatio, "recovering" to recovering,
            "quality" to session.qualities.firstOrNull { it.active }?.label,
        )
        cancelRecovery()
        if (!recovering) recovery.reset()
        this.session = session
        this.request = request
        if (origin != null && origin.source == session.source && origin.id == session.id) this.origin = origin
        else if (this.origin?.id != session.id) this.origin = null
        error = null
        endedFired = false
        nearEndFiredFor = ""
        // Hongguo answers 9:16 when it cannot tell: a series' next episode or a recovery keeps the
        // aspect its frames showed, so a landscape title does not flip back to the portrait layout.
        if (aspectMeasuredFor != "${session.source.id}:${session.id}") videoAspect = session.aspectRatio.takeIf { it > 0f } ?: (16f / 9f)
        resumeAtMs = startSecOf(session, startAtSec) * 1000L
        resumePlaying = true
        releasePreloadedItem(session.streamUrl)
        val p = player ?: build()
        prepare(p, session)
        loadOverlays(session)
        startProgressLoop()
    }

    /** Where [s] starts playing: [startAtSec], else where it was left, past its intro if skipped. */
    private fun startSecOf(s: PlaySession, startAtSec: Int?): Int {
        if (s.isLive) return 0
        val start = startAtSec ?: s.resumePositionSec
        return if (settings().skipIntroOutro && s.skipIntroSec > 0 && start < s.skipIntroSec) s.skipIntroSec else start
    }

    /**
     * Caches the first seconds of what may play next from where it will start (a drama resumes
     * mid-episode), so it shows its first frame at once. It waits until the current stream plays,
     * not to compete with its first frames; the oldest of more than [MAX_PRELOADS] is dropped.
     */
    fun preload(next: PlaySession) {
        if (next.isLive || next.streamKind != StreamType.PROGRESSIVE || next.streamUrl.isBlank() || next.headers.isNotEmpty()) return
        if (session?.streamUrl == next.streamUrl || preloads.any { it.first.mediaId == next.streamUrl }) return
        val core = client() ?: return
        val startMs = startSecOf(next, null) * 1000L
        preloadJobs.removeAll { !it.isActive }
        preloadJobs += scope.launch {
            snapshotFlow { isPlaying }.first { it }
            if (session?.streamUrl == next.streamUrl || preloads.any { it.first.mediaId == next.streamUrl }) return@launch
            val pm = preloader ?: DefaultPreloadManager.Builder(context) { rank ->
                preloadStarts[rank]?.let { DefaultPreloadManager.PreloadStatus.specifiedRangeCached(it, PRELOAD_MS) }
                    ?: DefaultPreloadManager.PreloadStatus.PRELOAD_STATUS_NOT_PRELOADED
            }
                .setCache(MediaCache.get(context))
                .setDataSourceFactory(OkHttpDataSource.Factory(core.http))
                .build()
                .also { preloader = it }
            while (preloads.size >= MAX_PRELOADS) {
                val (item, rank) = preloads.removeFirst()
                pm.remove(item)
                preloadStarts.remove(rank)
            }
            val rank = ++preloadRank
            val item = MediaItem.Builder().setUri(next.streamUrl).setMediaId(next.streamUrl).build()
            preloadStarts[rank] = startMs
            preloads.addLast(item to rank)
            pm.add(item, rank)
            pm.invalidate()
        }
    }

    /** Detaches [streamUrl] from [DefaultPreloadManager] before ExoPlayer opens the same cache key. */
    private fun releasePreloadedItem(streamUrl: String) {
        if (streamUrl.isBlank()) return
        val iter = preloads.iterator()
        while (iter.hasNext()) {
            val (item, rank) = iter.next()
            if (item.mediaId == streamUrl) {
                iter.remove()
                preloadStarts.remove(rank)
                runCatching { preloader?.remove(item) }
            }
        }
    }

    private fun releasePlayer(p: ExoPlayer?) {
        p ?: return
        runCatching {
            p.removeListener(listener)
            p.playWhenReady = false
            p.clearVideoSurface()
            p.stop()
            p.release()
        }
    }

    /** Drops what is preloaded, as a quality switch makes other streams play next. */
    fun clearPreloads() {
        preloadJobs.forEach { it.cancel() }
        preloadJobs.clear()
        preloader?.release()
        preloader = null
        preloads.clear()
        preloadStarts.clear()
    }

    fun cancelRecovery() {
        recoveryJob?.cancel()
        recoveryJob = null
        autoRecovering = false
    }

    fun close() {
        reportProgress()
        cancelRecovery()
        clearPreloads()
        sleepTimer.cancel()
        sleepLabel = sleepTimer.label()
        progressJob?.cancel()
        closeLive()
        val old = player
        player = null
        releasePlayer(old)
        session = null
        request = null
        origin = null
        selectSubtitle(null)
        danmaku.clear()
        speed = 1f
        nearEndFiredFor = ""
    }

    /** Activity onStop: free the decoders, remember where we were. */
    fun suspend() {
        val p = player ?: return
        resumeAtMs = p.currentPosition
        resumePlaying = p.playWhenReady
        reportProgress()
        cancelRecovery()
        progressJob?.cancel()
        stopLiveSubtitleOcr()
        closeLive()
        player = null
        releasePlayer(p)
    }

    /** Activity onStart: rebuild the player if a session was open. */
    fun resume() {
        val s = session ?: return
        if (player != null) return
        prepare(build(), s)
        if (s.danmaku.mode == DanmakuMode.LIVE) openLiveDanmaku(s)
        if (s.source == Mode.PINEDRAMA && settings().subtitlesEnabled && s.subtitles.isEmpty()) {
            startLiveSubtitleOcr()
        }
        startProgressLoop()
    }

    /** Reflects a like/collect/follow result in the open session. */
    fun updateActions(actions: dev.margbug.mydouyin.tv.core.PlayActions) {
        session = session?.copy(actions = actions)
    }

    fun togglePlayPause() { player?.let { it.playWhenReady = !it.playWhenReady } }
    fun playWhenReady(playing: Boolean) { player?.playWhenReady = playing }

    fun seekBy(seconds: Int) {
        val p = player ?: return
        val dur = p.duration.takeIf { it != C.TIME_UNSET } ?: Long.MAX_VALUE
        p.seekTo((p.currentPosition + seconds * 1000L).coerceIn(0, dur))
    }

    fun seekTo(positionMs: Long) {
        if (session?.isLive != false) return
        val duration = durationMs()
        if (duration > 0) player?.seekTo(positionMs.coerceIn(0, duration))
    }

    fun setPlaybackSpeed(value: Float) {
        speed = value
        player?.setPlaybackSpeed(value)
    }

    fun setVideoFrameMode(mode: VideoFrameMode) {
        frameMode = mode
        applyScalingMode(player)
    }

    private fun applyScalingMode(p: ExoPlayer?) {
        p ?: return
        p.videoScalingMode = when (frameMode) {
            VideoFrameMode.ZOOM -> C.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
            VideoFrameMode.FIT, VideoFrameMode.FILL -> C.VIDEO_SCALING_MODE_SCALE_TO_FIT
        }
    }

    fun setSleepMinutes(minutes: Int) {
        if (minutes <= 0) sleepTimer.cancel() else sleepTimer.afterMinutes(minutes)
        sleepLabel = sleepTimer.label()
    }

    fun setSleepEpisodes(count: Int) {
        if (count <= 0) sleepTimer.cancel() else sleepTimer.afterEpisodes(count)
        sleepLabel = sleepTimer.label()
    }

    fun positionMs(): Long = player?.currentPosition ?: resumeAtMs
    fun durationMs(): Long = player?.duration?.takeIf { it != C.TIME_UNSET && it > 0 } ?: ((session?.durationSec ?: 0) * 1000L)

    fun selectSubtitle(track: SubtitleTrack?, pairedTrack: SubtitleTrack? = null) {
        subtitleJob?.cancel()
        prefetchSubtitleJob?.cancel()
        stopLiveSubtitleOcr()
        subtitleId = track?.id
        cues = null
        subtitleStatus = ""
        if (track == null) return
        val shortDrama = session?.source == Mode.PINEDRAMA
        subtitleJob = scope.launch {
            val core = client() ?: return@launch
            try {
                if (shortDrama && pairedTrack != null && pairedTrack.url != track.url) {
                    subtitleStatus = "正在加载中英双语字幕…"
                    val (firstRaw, secondRaw) = coroutineScope {
                        val a = async { core.dramaSubtitleText(track.url) }
                        val b = async { core.dramaSubtitleText(pairedTrack.url) }
                        a.await() to b.await()
                    }
                    val merged = withContext(Dispatchers.Default) {
                        val firstCues = SubtitleParser.parse(firstRaw)
                        val secondCues = SubtitleParser.parse(secondRaw)
                        if (isChineseSubtitle(track.lang)) mergeBilingualCues(firstCues, secondCues)
                        else mergeBilingualCues(secondCues, firstCues)
                    }
                    if (merged.isEmpty()) {
                        subtitleStatus = "当前轨道没有可读取的字幕"
                        return@launch
                    }
                    cues = CueTrack(merged, true)
                    subtitleStatus = "已开启中英双语字幕（官方双轨）"
                    return@launch
                }
                val text = if (shortDrama) core.dramaSubtitleText(track.url) else core.subtitleText(track.url)
                val original = withContext(Dispatchers.Default) { SubtitleParser.parse(text) }
                if (shortDrama && original.isEmpty()) {
                    subtitleStatus = "当前轨道没有可读取的字幕"
                    return@launch
                }
                cues = CueTrack(original, track.bilingual)
                if (!shortDrama) return@launch
                subtitleStatus = "正在翻译中英双语字幕…"
                val cacheKey = "${track.lang}:zh-en" to original
                val translated = translatedSubtitles.get(cacheKey) ?: translateSubtitleCues(original, track.lang) {
                    core.translateDramaSubtitles(it)
                }.also { translatedSubtitles.put(cacheKey, it) }
                cues = CueTrack(translated, true)
                subtitleStatus = "已开启中英双语字幕"
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                if (shortDrama) {
                    subtitleStatus = if (cues == null) "原字幕无法读取" else "中英双语翻译暂不可用"
                }
            }
        }
    }

    private fun build(): ExoPlayer {
        val renderers = DefaultRenderersFactory(context).setEnableDecoderFallback(true)
        val load = DefaultLoadControl.Builder()
            // Fast start + bounded 12 MB RAM budget ported from Hongguo TV for low-end TV boxes.
            .setBufferDurationsMs(12_000, 30_000, 800, 1_500)
            .setTargetBufferBytes(12 * 1024 * 1024)
            .build()
        return ExoPlayer.Builder(context, renderers)
            .setLoadControl(load)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
            .setHandleAudioBecomingNoisy(true)
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(10_000)
            .setReleaseTimeoutMs(4_000)
            .build()
            .also {
                it.addListener(listener)
                applyScalingMode(it)
                player = it
            }
    }

    private fun prepare(p: ExoPlayer, s: PlaySession) {
        p.setMediaSource(mediaSource(s), resumeAtMs)
        p.setPlaybackSpeed(speed)
        p.playWhenReady = resumePlaying
        p.prepare()
    }

    private fun mediaSource(s: PlaySession): MediaSource {
        val core = checkNotNull(client()) { "core stopped" }
        val http = OkHttpDataSource.Factory(core.http).setDefaultRequestProperties(s.headers)
        // Read through the cache, so what was preloaded ahead of this stream plays from disk.
        val cached = CacheDataSource.Factory()
            .setCache(MediaCache.get(context))
            .setUpstreamDataSourceFactory(http)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        val item = MediaItem.Builder().setUri(s.streamUrl).apply {
            when (s.streamKind) {
                StreamType.HLS -> setMimeType(MimeTypes.APPLICATION_M3U8)
                StreamType.DASH -> setMimeType(MimeTypes.APPLICATION_MPD)
                StreamType.PROGRESSIVE -> Unit
            }
            if (s.isLive) setLiveConfiguration(MediaItem.LiveConfiguration.Builder().setTargetOffsetMs(4_000).build())
        }.build()
        val video = when (s.streamKind) {
            StreamType.HLS -> HlsMediaSource.Factory(http).setAllowChunklessPreparation(true).createMediaSource(item)
            StreamType.DASH -> DashMediaSource.Factory(http).createMediaSource(item)
            StreamType.PROGRESSIVE -> ProgressiveMediaSource.Factory(cached).createMediaSource(item)
        }
        if (s.audioUrl.isEmpty()) return video
        val audio = ProgressiveMediaSource.Factory(http).createMediaSource(MediaItem.fromUri(s.audioUrl))
        return MergingMediaSource(true, video, audio)
    }

    private fun loadOverlays(s: PlaySession) {
        danmaku.clear()
        loadedSegments.clear()
        closeLive()
        val prefs = settings()
        danmaku.density = prefs.danmakuDensity
        if (s.danmaku.supported && prefs.danmakuEnabled) {
            when (s.danmaku.mode) {
                DanmakuMode.VOD -> loadSegmentFor(resumeAtMs)
                DanmakuMode.LIVE -> openLiveDanmaku(s)
                DanmakuMode.NONE -> Unit
            }
        }
        if (prefs.subtitlesEnabled && s.source == Mode.PINEDRAMA) {
            val zhTrack = s.subtitles.firstOrNull {
                isChineseSubtitle(it.lang) && (it.lang.contains("cn", ignoreCase = true) || it.lang.contains("hans", ignoreCase = true))
            } ?: s.subtitles.firstOrNull { isChineseSubtitle(it.lang) }
            val enTrack = s.subtitles.firstOrNull { isEnglishSubtitle(it.lang) }
            if (zhTrack != null && enTrack != null) {
                selectSubtitle(zhTrack, enTrack)
            } else {
                val track = enTrack ?: zhTrack ?: s.subtitles.firstOrNull()
                if (track != null) {
                    selectSubtitle(track)
                } else {
                    loadCloudBilingualSubtitles(s)
                }
            }
        } else if (prefs.subtitlesEnabled) {
            val track = s.subtitles.firstOrNull { it.bilingual == prefs.subtitlesBilingual } ?: s.subtitles.firstOrNull()
            selectSubtitle(track)
        } else {
            selectSubtitle(null)
        }
    }

    private fun parseShortDramaKey(session: PlaySession): Triple<String, String, String>? {
        val parts = session.id.split(':')
        if (parts.size < 3) return null
        val provider = parts[0].trim()
        val lang = parts[1].trim().ifBlank { "en" }
        val seriesId = parts.drop(2).joinToString(":").trim()
        if (provider.isEmpty() || seriesId.isEmpty()) return null
        return Triple(provider, lang, seriesId)
    }

    /**
     * Loads exact-timestamp bilingual subtitles from the server's Groq Whisper pipeline (0ms lag
     * once cached/prefetched), using on-device OCR only as a temporary bridge for the first few
     * seconds on a cold Episode 1 and automatically prefetching Episode N+1 in the background.
     */
    private fun loadCloudBilingualSubtitles(s: PlaySession) {
        subtitleJob?.cancel()
        prefetchSubtitleJob?.cancel()
        stopLiveSubtitleOcr()
        subtitleId = "cloud-bilingual"
        cues = null
        val key = parseShortDramaKey(s)
        if (key == null) {
            startLiveSubtitleOcr()
            return
        }
        val (provider, lang, seriesId) = key
        val episodeId = s.episodes.firstOrNull { it.index == s.currentEpisodeIndex }?.id
            ?: (s.currentEpisodeIndex + 1).toString()
        val activeSessionId = s.sessionId

        // Instant 0ms path when already prefetched in RAM!
        val cached = client()?.cachedShortDramaSubtitles(provider, seriesId, episodeId, lang)
        if (!cached.isNullOrEmpty()) {
            cues = CueTrack(cached, true)
            subtitleStatus = "已开启云端精准中英双语字幕（0 延迟）"
            prefetchNextShortDramaSubtitles(s, provider, lang, seriesId)
            return
        }

        // Bridge the ~4-6s cold generation with on-device OCR so the user sees subtitles immediately.
        startLiveSubtitleOcr()
        subtitleStatus = "正在生成云端精准双语字幕…"
        subtitleJob = scope.launch {
            val core = client() ?: return@launch
            try {
                val cloudCues = core.fetchShortDramaBilingualSubtitles(provider, seriesId, episodeId, lang)
                if (session?.sessionId != activeSessionId) return@launch
                if (cloudCues.isNotEmpty()) {
                    stopLiveSubtitleOcr()
                    cues = CueTrack(cloudCues, true)
                    subtitleStatus = "已开启云端精准中英双语字幕（0 延迟）"
                    prefetchNextShortDramaSubtitles(s, provider, lang, seriesId)
                } else {
                    subtitleStatus = "已开启实时画面双语字幕"
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                if (session?.sessionId == activeSessionId) {
                    subtitleStatus = "已开启实时画面双语字幕（云端暂不可用）"
                }
            }
        }
    }

    private fun prefetchNextShortDramaSubtitles(
        s: PlaySession,
        provider: String,
        lang: String,
        seriesId: String,
    ) {
        val nextEp = s.episodes.firstOrNull { it.index == s.currentEpisodeIndex + 1 } ?: return
        val core = client() ?: return
        if (core.cachedShortDramaSubtitles(provider, seriesId, nextEp.id, lang) != null) return
        prefetchSubtitleJob?.cancel()
        prefetchSubtitleJob = scope.launch {
            delay(2_000)
            runCatching {
                core.fetchShortDramaBilingualSubtitles(provider, seriesId, nextEp.id, lang)
            }
        }
    }

    private fun stopLiveSubtitleOcr() {
        liveOcrJob?.cancel()
        liveOcrJob = null
        liveSubtitleLines = emptyList()
    }

    private fun startLiveSubtitleOcr() {
        stopLiveSubtitleOcr()
        val activeSession = session ?: return
        val activeSessionId = activeSession.sessionId
        val sourceLang = activeSession.id.split(':').getOrNull(1).orEmpty().ifBlank { "en" }
        subtitleStatus = "已开启实时画面双语字幕"
        val ocr = liveOcr ?: LiveSubtitleOcr().also { liveOcr = it }
        liveOcrJob = scope.launch {
            var lastRaw = ""
            var emptyStreak = 0
            var shownAtMs = 0L
            while (isActive && session?.sessionId == activeSessionId) {
                if (!settings().subtitlesEnabled) {
                    if (liveSubtitleLines.isNotEmpty()) liveSubtitleLines = emptyList()
                    delay(400)
                    continue
                }
                if (!isPlaying) {
                    delay(250)
                    continue
                }
                val surfaceView = videoSurfaceRef?.get()
                if (surfaceView == null) {
                    delay(250)
                    continue
                }
                val recognized = runCatching { ocr.recognizeSubtitle(surfaceView) }.getOrNull()
                if (recognized.isNullOrBlank()) {
                    emptyStreak++
                    val elapsed = SystemClock.elapsedRealtime() - shownAtMs
                    if (emptyStreak >= 6 && elapsed >= 1_400L && liveSubtitleLines.isNotEmpty()) {
                        liveSubtitleLines = emptyList()
                        lastRaw = ""
                    }
                    delay(220)
                    continue
                }
                emptyStreak = 0
                if (lastRaw.isNotEmpty() && LiveSubtitleOcr.isSimilar(recognized, lastRaw)) {
                    delay(220)
                    continue
                }
                lastRaw = recognized
                val core = client()
                if (core != null) {
                    val pair = runCatching { core.translateLiveSubtitleBilingual(recognized, sourceLang) }.getOrNull()
                    if (session?.sessionId == activeSessionId && pair != null) {
                        val (zh, en) = pair
                        val lines = buildList {
                            if (en.isNotBlank() && !en.equals(zh, ignoreCase = true)) add(en)
                            if (zh.isNotBlank()) add(zh)
                        }
                        if (lines.isNotEmpty()) {
                            liveSubtitleLines = lines
                            shownAtMs = SystemClock.elapsedRealtime()
                        }
                    }
                }
                delay(180)
            }
        }
    }

    /** VOD danmaku come in 6-minute segments (`seg` = position / 360 s). */
    private fun loadSegmentFor(positionMs: Long) {
        val s = session ?: return
        val seg = (positionMs / SEGMENT_MS).toInt().coerceAtLeast(0)
        val durMs = durationMs()
        val maxSeg = if (durMs > 0L && (seg + 1) * SEGMENT_MS < durMs && positionMs >= (seg + 1) * SEGMENT_MS - 60_000L) {
            seg + 1
        } else {
            seg
        }
        for (i in seg..maxSeg) {
            if (!loadedSegments.add(i)) continue
            scope.launch {
                val items = runCatching { client()?.danmaku(s.danmaku.endpoint, i) }.getOrNull() ?: run {
                    loadedSegments.remove(i)
                    return@launch
                }
                if (session?.sessionId == s.sessionId) danmaku.add(items)
            }
        }
    }

    private fun openLiveDanmaku(s: PlaySession) {
        val c = client() ?: return
        if (s.danmaku.wsEndpoint.isEmpty() || !settings().danmakuEnabled) return
        liveSocket = runCatching {
            c.danmakuSocket(s.danmaku.wsEndpoint, object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    val items = parseLiveFrame(text)
                    if (items.isEmpty()) return
                    scope.launch(Dispatchers.Main) {
                        val now = SystemClock.uptimeMillis()
                        items.forEach { danmaku.pushLive(it, now) }
                    }
                }
            })
        }.getOrNull()
    }

    private fun closeLive() {
        liveSocket?.cancel()
        liveSocket = null
    }

    private fun startProgressLoop() {
        progressJob?.cancel()
        progressJob = scope.launch {
            var ticks = 0
            while (isActive) {
                delay(1_000)
                val p = player ?: continue
                val s = session ?: continue
                if (sleepTimer.active) {
                    sleepLabel = sleepTimer.label()
                    if (sleepTimer.poll()) {
                        p.pause()
                        reportProgress()
                        sleepLabel = sleepTimer.label()
                        onNotice("定时停止已生效，观看进度已保存")
                        continue
                    }
                }
                if (s.danmaku.mode == DanmakuMode.VOD && s.danmaku.supported && settings().danmakuEnabled) {
                    loadSegmentFor(p.currentPosition)
                }
                val dur = durationMs()
                if (!s.isLive && p.isPlaying && nearEndFiredFor != s.sessionId &&
                    PrefetchPolicy.shouldPrefetch(p.currentPosition, dur, speed)
                ) {
                    nearEndFiredFor = s.sessionId
                    onNearEnd(s)
                }
                // Skip the outro: treat reaching it like the end.
                if (!s.isLive && settings().skipIntroOutro && s.skipOutroSec > 0 && dur > 0 &&
                    p.currentPosition >= dur - s.skipOutroSec * 1000L
                ) fireEnded()
                // Report progress periodically while playing (plus immediate report on pause/switch/end).
                if (++ticks % 15 == 0 && p.isPlaying) reportProgress()
            }
        }
    }

    private fun fireEnded() {
        if (endedFired) return
        endedFired = true
        reportProgress(finished = true)
        if (sleepTimer.onEpisodeEnded()) {
            player?.pause()
            sleepLabel = sleepTimer.label()
            onNotice("本集播完 · 定时停止已生效，观看进度已保存")
            return
        }
        sleepLabel = sleepTimer.label()
        onEnded()
    }

    private fun reportProgress(finished: Boolean = false) {
        val s = session ?: return
        val r = request ?: return
        if (s.isLive) return
        val c = client() ?: return
        val pos = (positionMs() / 1000).toInt().coerceAtLeast(0)
        val dur = (durationMs() / 1000).toInt().coerceAtLeast(0)
        val epIdx = r.episodeIndex.takeIf { s.episodes.isEmpty() } ?: s.currentEpisodeIndex
        val reportKey = "${s.sessionId}:$epIdx"
        val now = SystemClock.elapsedRealtime()
        if (!finished && reportKey == lastReportKey && (pos == lastReportPosSec || now - lastReportAtMs < 3_000L)) {
            return
        }
        lastReportKey = reportKey
        lastReportPosSec = pos
        lastReportAtMs = now
        val base = origin ?: MediaCard(source = s.source, id = s.id)
        val card = base.copy(
            title = s.title.ifEmpty { base.title },
            subtitle = s.subtitle.ifEmpty { base.subtitle },
            author = s.author.ifEmpty { base.author },
            cover = s.cover.ifEmpty { base.cover },
            isLive = s.isLive,
            isVertical = s.isVertical || base.isVertical,
            durationSec = dur,
            progressSec = pos,
            episode = if (s.episodes.isNotEmpty()) s.currentEpisodeIndex + 1 else base.episode,
            totalEpisodes = s.episodes.size.takeIf { it > 0 } ?: base.totalEpisodes,
        )
        val report = ProgressReport(
            sessionId = s.sessionId,
            source = s.source,
            id = s.id,
            episodeIndex = r.episodeIndex.takeIf { s.episodes.isEmpty() } ?: s.currentEpisodeIndex,
            ref = s.episodes.firstOrNull { it.index == s.currentEpisodeIndex }?.ref ?: 0,
            positionSec = pos,
            durationSec = dur,
            finished = finished,
            card = card,
        )
        reportScope.launch {
            runCatching { c.reportProgress(report) }.onFailure { Log.w("Playback", "progress report failed: ${it.message}") }
        }
    }

    companion object {
        const val SEGMENT_MS = 360_000L

        /** What may play next: a feed's next video and a drama's next episode. */
        private const val MAX_PRELOADS = 2
        /** How much of each is cached ahead: past the player's 800 ms start buffer, with room. */
        private const val PRELOAD_MS = 5_000L

        /**
         * Progress reports outlive the ViewModel: the report sent from onStop when the app exits
         * would otherwise be cancelled (and its HTTP call aborted) by viewModelScope a moment later.
         */
        private val reportScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /** A live frame is one danmaku object or a `{items:[...]}` batch. */
        fun parseLiveFrame(text: String): List<DanmakuItem> =
            runCatching { listOf(CoreJson.decodeFromString(DanmakuItem.serializer(), text)) }.getOrNull()
                ?: runCatching { CoreJson.decodeFromString(DanmakuPage.serializer(), text).items }.getOrDefault(emptyList())
    }
}
