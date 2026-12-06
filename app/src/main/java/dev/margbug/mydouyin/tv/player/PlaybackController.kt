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
import dev.margbug.mydouyin.tv.core.CoreJson
import dev.margbug.mydouyin.tv.core.DanmakuItem
import dev.margbug.mydouyin.tv.core.DanmakuMode
import dev.margbug.mydouyin.tv.core.DanmakuPage
import dev.margbug.mydouyin.tv.core.MediaCard
import dev.margbug.mydouyin.tv.core.PlayRequest
import dev.margbug.mydouyin.tv.core.PlaySession
import dev.margbug.mydouyin.tv.core.ProgressReport
import dev.margbug.mydouyin.tv.core.StreamType
import dev.margbug.mydouyin.tv.core.SubtitleTrack
import dev.margbug.mydouyin.tv.core.TvSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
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
    var subtitleId: String? by mutableStateOf(null)
        private set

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
            val retryable = e.errorCode in 2000..2999 || e.errorCode == PlaybackException.ERROR_CODE_TIMEOUT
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
                error = "播放失败：${e.errorCodeName}"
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
        cues = null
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

    fun selectSubtitle(track: SubtitleTrack?) {
        subtitleId = track?.id
        cues = null
        if (track == null) return
        scope.launch {
            val text = runCatching { client()?.subtitleText(track.url) }.getOrNull() ?: return@launch
            if (subtitleId == track.id) cues = CueTrack(SubtitleParser.parse(text), track.bilingual)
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
        val track = if (prefs.subtitlesEnabled) {
            s.subtitles.firstOrNull { it.bilingual == prefs.subtitlesBilingual } ?: s.subtitles.firstOrNull()
        } else {
            null
        }
        selectSubtitle(track)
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
