package dev.margbug.mydouyin.tv.player

import android.os.SystemClock
import android.view.SurfaceView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameMillis
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import dev.margbug.mydouyin.tv.core.ClientLog
import dev.margbug.mydouyin.tv.core.Comment
import dev.margbug.mydouyin.tv.core.InteractAction
import dev.margbug.mydouyin.tv.core.Mode
import dev.margbug.mydouyin.tv.core.PlayActions
import dev.margbug.mydouyin.tv.core.PlaySession
import dev.margbug.mydouyin.tv.core.TvSettings
import dev.margbug.mydouyin.tv.remote.KeyInput
import dev.margbug.mydouyin.tv.remote.KeyPhase
import dev.margbug.mydouyin.tv.remote.LongPhase
import dev.margbug.mydouyin.tv.remote.RemoteKey
import dev.margbug.mydouyin.tv.remote.RemoteState
import dev.margbug.mydouyin.tv.remote.ShortPhase
import dev.margbug.mydouyin.tv.remote.UiIntent
import dev.margbug.mydouyin.tv.ui.AppViewModel
import dev.margbug.mydouyin.tv.ui.BottomScrim
import dev.margbug.mydouyin.tv.ui.Cover
import dev.margbug.mydouyin.tv.ui.EPISODES_PER_GROUP
import dev.margbug.mydouyin.tv.ui.KeyHint
import dev.margbug.mydouyin.tv.ui.Load
import dev.margbug.mydouyin.tv.ui.valueOrNull
import dev.margbug.mydouyin.tv.ui.LocalCoverUrl
import dev.margbug.mydouyin.tv.ui.LocalIsTv
import dev.margbug.mydouyin.tv.ui.PillButton
import dev.margbug.mydouyin.tv.ui.SideDrawerTab
import dev.margbug.mydouyin.tv.ui.StatusMessage
import dev.margbug.mydouyin.tv.ui.TvSurface
import dev.margbug.mydouyin.tv.ui.formatTime
import dev.margbug.mydouyin.tv.ui.theme.LocalAccent
import dev.margbug.mydouyin.tv.ui.theme.TvColors
import dev.margbug.mydouyin.tv.ui.theme.TvDims
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

private val SIDE_PANEL = 340.dp
private const val DRAWER_EPISODES_PER_GROUP = 20

internal fun formatCount(n: Long): String = when {
    n >= 100_000_000L -> "${String.format("%.1f", n / 100_000_000.0).removeSuffix(".0")}亿"
    n >= 10_000L -> "${String.format("%.1f", n / 10_000.0).removeSuffix(".0")}万"
    n > 0L -> n.toString()
    else -> "0"
}

/** Hardware-decoded video on a SurfaceView; Compose overlays draw above its hole. */
@Composable
fun PlayerSurface(pb: PlaybackController, modifier: Modifier = Modifier) {
    val player = pb.player
    val currentPlayer by rememberUpdatedState(player)
    val own = remember { arrayOfNulls<SurfaceView>(1) }
    AndroidView(
        factory = {
            ClientLog.log("player", "surface create")
            SurfaceView(it).also { v -> own[0] = v }
        },
        modifier = modifier,
        update = { view ->
            player?.setVideoSurfaceView(view)
            pb.attachVideoSurface(view)
        },
    )
    // Clear only this view when PlayerSurface actually leaves composition (not when player transitions null -> ExoPlayer).
    DisposableEffect(Unit) {
        onDispose {
            ClientLog.log("player", "surface dispose")
            own[0]?.let { v ->
                pb.detachVideoSurface(v)
                runCatching { currentPlayer?.clearVideoSurfaceView(v) }
            }
        }
    }
}

/** Canvas danmaku in the top [TvSettings.danmakuArea] of the video; only draw invalidates per frame. */
@Composable
fun DanmakuLayer(pb: PlaybackController, settings: TvSettings, live: Boolean, modifier: Modifier = Modifier) {
    if (!settings.danmakuEnabled) return
    val session = pb.session ?: return
    if (!session.danmaku.supported) return
    var bullets by remember { mutableStateOf(emptyList<Bullet>()) }
    var now by remember { mutableLongStateOf(0L) }
    val measurer = rememberTextMeasurer(cacheSize = 256)
    LaunchedEffect(session.sessionId, live) {
        while (true) {
            withFrameMillis { }
            val pos = if (live) SystemClock.uptimeMillis() else pb.positionMs()
            now = pos
            bullets = pb.danmaku.tick(pos)
        }
    }
    val baseSp = 22f * settings.danmakuFontScale
    Canvas(modifier.fillMaxWidth().fillMaxHeight(settings.danmakuArea).clipToBounds()) {
        val lineH = baseSp.sp.toPx() * 1.45f
        pb.danmaku.laneCount = (size.height / lineH).toInt().coerceAtLeast(1)
        bullets.forEach { b ->
            val layout: TextLayoutResult = measurer.measure(
                b.text,
                TextStyle(
                    color = Color(b.color).copy(alpha = settings.danmakuOpacity),
                    fontSize = (baseSp * (b.size / 25f).coerceIn(0.7f, 1.6f)).sp,
                    fontWeight = FontWeight.Medium,
                    shadow = Shadow(Color.Black.copy(alpha = 0.85f), Offset(1.5f, 1.5f), 3f),
                ),
            )
            val w = layout.size.width.toFloat()
            val x = when (b.kind) {
                BulletKind.SCROLL -> size.width - (now - b.startMs).toFloat() / pb.danmaku.scrollMs * (size.width + w)
                else -> (size.width - w) / 2f
            }
            drawText(layout, topLeft = Offset(x, b.lane * lineH))
        }
    }
}

/** Current subtitle lines, bilingual when the setting allows (soft cues or live on-device OCR). */
@Composable
fun SubtitleLayer(pb: PlaybackController, settings: TvSettings, modifier: Modifier = Modifier) {
    if (!settings.subtitlesEnabled) return
    val cues = pb.cues
    var timedLines by remember { mutableStateOf(emptyList<String>()) }
    LaunchedEffect(cues, settings.subtitlesBilingual) {
        if (cues == null) {
            timedLines = emptyList()
            return@LaunchedEffect
        }
        while (true) {
            timedLines = cues.linesAt(pb.positionMs(), settings.subtitlesBilingual)
            delay(100)
        }
    }
    val lines = if (cues != null) {
        timedLines
    } else {
        val live = pb.liveSubtitleLines
        if (settings.subtitlesBilingual) live else live.takeLast(1)
    }
    if (lines.isEmpty()) return
    Column(
        modifier
            .background(Color(0xA6000000), RoundedCornerShape(10.dp))
            .padding(horizontal = 14.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        lines.forEachIndexed { i, line ->
            // Bilingual: English on top in the larger type, Chinese underneath.
            val top = i == 0
            Text(
                line,
                textAlign = TextAlign.Center,
                style = TextStyle(
                    fontSize = (if (lines.size == 1) 24f else if (top) 26f else 21f).times(settings.subtitleFontScale).sp,
                    color = if (top) Color.White else Color(0xFFE6EAF0),
                    fontWeight = if (top) FontWeight.SemiBold else FontWeight.Medium,
                    shadow = Shadow(Color.Black, Offset(2f, 2f), 4f),
                ),
            )
        }
    }
}

/**
 * Chrome is shown on any key and hides 4 s later while playing. The key counter is read inside the
 * effect, not during composition, so a key press (or a held key's ~20 Hz repeats) no longer
 * recomposes the whole player screen; only the visible flag flipping does.
 */
@Composable
private fun rememberChromeVisible(vm: AppViewModel, pinned: Boolean): Boolean {
    var visible by remember { mutableStateOf(true) }
    val playing = vm.playback.isPlaying
    LaunchedEffect(pinned, playing) {
        snapshotFlow { vm.playerKeyTick }.collectLatest {
            visible = true
            if (!pinned && playing) {
                delay(4_000)
                visible = false
            }
        }
    }
    return visible
}

// ------------------------------------------------------------------ long video

@Composable
fun LongPlayerScreen(vm: AppViewModel, state: RemoteState.LongPlayer) {
    if (!LocalIsTv.current) {
        TouchLongPlayer(vm, state)
        return
    }
    val pb = vm.playback
    val session = pb.session
    val root = remember { FocusRequester() }
    val phase = state.phase
    Box(Modifier.fillMaxSize().background(Color.Black).focusRequester(root).focusable()) {
        val surfaceMod = when (pb.frameMode) {
            VideoFrameMode.FIT -> Modifier.align(Alignment.Center).fillMaxHeight().aspectRatio(pb.videoAspect.coerceIn(0.3f, 3f), matchHeightConstraintsFirst = true)
            VideoFrameMode.ZOOM, VideoFrameMode.FILL -> Modifier.fillMaxSize()
        }
        PlayerSurface(pb, surfaceMod)
        DanmakuLayer(pb, vm.settings, state.live, Modifier.align(Alignment.TopCenter).padding(top = TvDims.overscanV))
        SubtitleLayer(pb, vm.settings, Modifier.align(Alignment.BottomCenter).padding(bottom = if (phase == LongPhase.BottomDrawer) 240.dp else 64.dp, start = 96.dp, end = 96.dp))
        if (session == null) {
            StatusMessage("正在解析播放地址…", Modifier.align(Alignment.Center))
        } else {
            if (pb.buffering) Text("缓冲中…", color = TvColors.textDim, modifier = Modifier.align(Alignment.Center))
            pb.error?.let {
                PlaybackErrorOverlay(vm, it, showDrawerHint = true, modifier = Modifier.align(Alignment.Center))
            }
            val chrome = rememberChromeVisible(vm, pinned = phase != LongPhase.Playing || !pb.isPlaying || vm.pendingTapSeekSec != 0)
            AnimatedVisibility(chrome && phase !is LongPhase.ChannelList && phase != LongPhase.BottomDrawer, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.fillMaxSize()) {
                PlayerChrome(vm, session, state)
            }
            when (phase) {
                LongPhase.BottomDrawer -> BottomDrawer(vm, session, Modifier.align(Alignment.BottomCenter))
                LongPhase.ChannelList -> ChannelList(vm, Modifier.align(Alignment.CenterStart))
                else -> Unit
            }
        }
    }
    LaunchedEffect(phase == LongPhase.Playing || phase is LongPhase.SeekPreview) {
        if (phase == LongPhase.Playing || phase is LongPhase.SeekPreview) {
            withFrameNanos { }
            runCatching { root.requestFocus() }
        }
    }
}

@Composable
private fun rememberPlaybackPosition(pb: PlaybackController, sessionId: String): Long {
    var pos by remember { mutableLongStateOf(0L) }
    LaunchedEffect(sessionId) {
        while (true) {
            pos = pb.positionMs()
            delay(250)
        }
    }
    return pos
}

@Composable
private fun TouchLongPlayer(vm: AppViewModel, state: RemoteState.LongPlayer) {
    val pb = vm.playback
    val session = pb.session
    val phase = state.phase
    val showPanel = phase == LongPhase.BottomDrawer || phase == LongPhase.ChannelList
    var chrome by rememberSaveable { mutableStateOf(true) }
    var activeTab by rememberSaveable { mutableStateOf<DrawerTab?>(null) }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        TouchPlayerSurface(pb, Modifier.matchParentSize())
        DanmakuLayer(pb, vm.settings, state.live, Modifier.align(Alignment.TopCenter))
        SubtitleLayer(pb, vm.settings, Modifier.align(Alignment.BottomCenter).safeDrawingPadding()
            .padding(bottom = if (showPanel) 180.dp else if (chrome) 132.dp else 16.dp, start = 16.dp, end = 16.dp))
        if (!showPanel && vm.remote is RemoteState.LongPlayer) {
            Box(Modifier.matchParentSize().pointerInput(pb) {
                detectTapGestures(onTap = { chrome = !chrome }, onDoubleTap = { pb.togglePlayPause() })
            })
        }
        if (session == null) {
            StatusMessage("正在解析播放地址…", Modifier.align(Alignment.Center))
        } else {
            if (pb.buffering) Text("缓冲中…", color = TvColors.textDim, modifier = Modifier.align(Alignment.Center))
            pb.error?.let {
                PlaybackErrorOverlay(vm, it, showDrawerHint = true, modifier = Modifier.align(Alignment.Center))
            }
            when (phase) {
                LongPhase.BottomDrawer -> BottomDrawer(vm, session, Modifier.align(Alignment.BottomCenter), activeTab)
                LongPhase.ChannelList -> ChannelList(vm, Modifier.align(Alignment.CenterStart))
                else -> if (chrome) TouchLongControls(vm, session, Modifier.align(Alignment.BottomCenter)) { tab ->
                    activeTab = tab
                    vm.onKey(KeyInput(RemoteKey.MENU))
                }
            }
        }
        if (chrome || showPanel || session == null) {
            TouchPlayerHeader(session?.title.orEmpty(), Modifier.align(Alignment.TopCenter)) { vm.onKey(KeyInput(RemoteKey.BACK)) }
        }
    }
}

@Composable
private fun TouchLongControls(vm: AppViewModel, s: PlaySession, modifier: Modifier, openTab: (DrawerTab) -> Unit) {
    val pb = vm.playback
    Column(
        modifier.fillMaxWidth().background(BottomScrim)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
            .padding(start = 16.dp, end = 16.dp, bottom = 12.dp, top = 20.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (!s.isLive) {
            TouchSeekBar(rememberPlaybackPosition(pb, s.sessionId), pb.durationMs(), pb::seekTo)
        } else {
            Text("● 直播中", color = TvColors.danger, style = MaterialTheme.typography.titleSmall)
        }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            item { PillButton(if (pb.isPlaying) "暂停" else "播放", pb::togglePlayPause, Modifier.heightIn(min = 48.dp)) }
            if (s.isLive && vm.liveList != null) {
                item { PillButton("频道列表", { vm.onKey(KeyInput(RemoteKey.UP)) }, Modifier.heightIn(min = 48.dp)) }
            }
            items(drawerTabs(s)) { tab ->
                PillButton(tab.label, { openTab(tab) }, Modifier.heightIn(min = 48.dp))
            }
        }
    }
}

@Composable
private fun PlayerChrome(vm: AppViewModel, s: PlaySession, state: RemoteState.LongPlayer) {
    val pb = vm.playback
    val preview = (((state.phase as? LongPhase.SeekPreview)?.offsetSec ?: 0) + vm.pendingTapSeekSec)
        .takeIf { it != 0 || state.phase is LongPhase.SeekPreview }
    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(Color(0xCC000000), Color.Transparent)))
                .padding(horizontal = TvDims.overscanH, vertical = TvDims.overscanV),
        ) {
            Text(s.title, style = MaterialTheme.typography.headlineSmall, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val sub = listOf(s.subtitle, s.author).filter { it.isNotEmpty() }.joinToString(" · ")
            if (sub.isNotEmpty()) Text(sub, style = MaterialTheme.typography.bodyMedium, color = TvColors.textDim)
        }
        Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(BottomScrim)
                .padding(start = TvDims.overscanH, end = TvDims.overscanH, bottom = TvDims.overscanV, top = 40.dp),
        ) {
            if (s.isLive) {
                Text("● 直播中", color = TvColors.danger, style = MaterialTheme.typography.titleSmall)
            } else {
                ChromeProgress(pb, s, preview)
            }
            Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                if (s.isLive) {
                    KeyHint("OK / ↑", "频道列表")
                    KeyHint("CH±", "换台")
                } else {
                    KeyHint("← →", "快退快进 · 按住加速")
                    KeyHint("OK", "暂停")
                    if (s.episodes.size > 1) KeyHint("CH±", "上下集")
                }
                KeyHint("↓", "菜单（选集·评论·信息·画质·倍速·定时）")
            }
        }
    }
}

/**
 * Progress bar and time line of the long-video chrome. It alone reads the 250 ms position ticker, so
 * the rest of the chrome (title, hints) is not recomposed four times a second.
 */
@Composable
private fun ChromeProgress(pb: PlaybackController, s: PlaySession, preview: Int?) {
    val pos = rememberPlaybackPosition(pb, s.sessionId)
    val dur = pb.durationMs()
    val shown = if (preview != null) (pos + preview * 1000L).coerceIn(0, dur.coerceAtLeast(0)) else pos
    if (preview != null) {
        Text(
            "${if (preview >= 0) "+" else ""}${preview}s → ${formatTime(shown / 1000)}",
            style = MaterialTheme.typography.headlineSmall,
            color = LocalAccent.current,
        )
    }
    Box(Modifier.fillMaxWidth().padding(vertical = 10.dp).height(4.dp).background(Color(0x44FFFFFF), RoundedCornerShape(2.dp))) {
        Box(Modifier.fillMaxWidth((shown.toFloat() / dur.coerceAtLeast(1)).coerceIn(0f, 1f)).height(4.dp).background(LocalAccent.current, RoundedCornerShape(2.dp)))
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("${formatTime(shown / 1000)} / ${formatTime(dur / 1000)}", style = MaterialTheme.typography.labelLarge, color = Color.White)
        s.qualities.firstOrNull { it.active }?.let { q ->
            Text(q.label, style = MaterialTheme.typography.labelLarge, color = TvColors.textDim)
        }
        if (pb.speed != 1f) Text("${pb.speed.toString().removeSuffix(".0")}×", style = MaterialTheme.typography.labelLarge, color = LocalAccent.current)
        if (pb.frameMode != VideoFrameMode.FIT) Text(pb.frameMode.label, style = MaterialTheme.typography.labelLarge, color = TvColors.textDim)
        if (pb.sleepLabel != "关闭") Text("⏱ ${pb.sleepLabel}", style = MaterialTheme.typography.labelLarge, color = LocalAccent.current)
        if (!pb.isPlaying) Text("❚❚ 已暂停", style = MaterialTheme.typography.labelLarge, color = TvColors.textDim)
    }
}

private enum class DrawerTab(val label: String) {
    EPISODES("选集"),
    COMMENTS("评论"),
    INFO("信息"),
    ROUTES("线路"),
    QUALITY("画质"),
    SPEED("倍速"),
    SUBTITLES("字幕"),
    DANMAKU("弹幕"),
    FRAME("画面"),
    SLEEP("定时"),
    SKIP("片头片尾"),
    INTERACT("互动"),
}

private fun drawerTabs(s: PlaySession) = buildList {
    if (s.episodes.size > 1) add(DrawerTab.EPISODES)
    if (!s.isLive && s.source != Mode.TVBOX) add(DrawerTab.COMMENTS)
    if (!s.isLive) add(DrawerTab.INFO)
    if (s.routes.size > 1) add(DrawerTab.ROUTES)
    if (s.qualities.isNotEmpty()) add(DrawerTab.QUALITY)
    if (!s.isLive) add(DrawerTab.SPEED)
    if (s.subtitles.isNotEmpty() || s.source == Mode.PINEDRAMA) add(DrawerTab.SUBTITLES)
    if (s.danmaku.supported) add(DrawerTab.DANMAKU)
    add(DrawerTab.FRAME)
    if (!s.isLive) add(DrawerTab.SLEEP)
    if (s.skipIntroSec > 0 || s.skipOutroSec > 0) add(DrawerTab.SKIP)
    if (s.actions.canLike || s.actions.canCollect || s.actions.canFollow) add(DrawerTab.INTERACT)
}

@Composable
private fun BottomDrawer(vm: AppViewModel, s: PlaySession, modifier: Modifier, initialTab: DrawerTab? = null) {
    val isTv = LocalIsTv.current
    val pb = vm.playback
    val tabs = drawerTabs(s)
    var tab by rememberSaveable { mutableStateOf(initialTab ?: tabs.firstOrNull() ?: DrawerTab.SPEED) }
    val first = remember { FocusRequester() }
    val curEpPos = s.episodes.indexOfFirst { it.index == s.currentEpisodeIndex }.coerceAtLeast(0)
    val epGroups = ((s.episodes.size + EPISODES_PER_GROUP - 1) / EPISODES_PER_GROUP).coerceAtLeast(1)
    var epGroup by rememberSaveable(s.sessionId) { mutableIntStateOf(curEpPos / EPISODES_PER_GROUP) }
    val clampedEpGroup = epGroup.coerceIn(0, epGroups - 1)
    val epRowState = rememberLazyListState(
        initialFirstVisibleItemIndex = (curEpPos - clampedEpGroup * EPISODES_PER_GROUP).coerceAtLeast(0),
    )
    val otherRowState = rememberLazyListState()
    LaunchedEffect(tab, clampedEpGroup, s.currentEpisodeIndex) {
        if (tab == DrawerTab.EPISODES && s.episodes.isNotEmpty()) {
            val shownOffset = (curEpPos - clampedEpGroup * EPISODES_PER_GROUP)
            if (shownOffset in 0 until EPISODES_PER_GROUP) {
                epRowState.scrollToItem(shownOffset)
            } else {
                epRowState.scrollToItem(0)
            }
        }
        if (tab == DrawerTab.COMMENTS) {
            vm.loadComments()
        }
    }
    fun picked() = vm.intent(UiIntent.PickedFromList)
    val padding = if (isTv) {
        Modifier.padding(start = TvDims.overscanH, end = TvDims.overscanH, bottom = TvDims.overscanV, top = 36.dp)
    } else {
        Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
            .padding(start = 16.dp, end = 16.dp, bottom = 16.dp, top = 36.dp)
    }
    Column(
        modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xF2000000), Color.Black))).then(padding),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(4.dp), modifier = if (isTv) Modifier.focusRestorer(first) else Modifier) {
            items(tabs) { t ->
                PillButton(t.label, { tab = t }, if (isTv && t == tabs.first()) Modifier.focusRequester(first) else Modifier, selected = t == tab, onFocus = { if (it) tab = t })
            }
        }
        if (tab == DrawerTab.EPISODES && epGroups > 1) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(4.dp), modifier = if (isTv) Modifier.focusRestorer() else Modifier) {
                items((0 until epGroups).toList()) { g ->
                    val from = g * EPISODES_PER_GROUP + 1
                    val to = minOf(s.episodes.size, (g + 1) * EPISODES_PER_GROUP)
                    PillButton("$from-$to", { epGroup = g }, selected = g == clampedEpGroup)
                }
            }
        }
        when (tab) {
            DrawerTab.COMMENTS -> {
                val total = vm.commentsTotal.takeIf { it > 0 } ?: s.actions.commentCount
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (total > 0) "本集评论 · 共 ${formatCount(total)} 条" else "本集评论",
                        style = MaterialTheme.typography.titleSmall,
                        color = TvColors.textDim,
                    )
                    PillButton("刷新", { vm.loadComments(force = true) })
                    if (vm.commentsHasMore) {
                        PillButton(if (vm.commentsLoadingMore) "加载中…" else "加载更多", { vm.loadMoreComments() })
                    }
                }
                when (val c = vm.comments) {
                    null, Load.Loading -> Text("加载评论…", color = TvColors.textDim)
                    is Load.Failed -> Text(c.error.message, color = TvColors.danger)
                    is Load.Ready -> if (c.value.isEmpty()) {
                        Text("还没有评论", color = TvColors.textDim)
                    } else {
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            contentPadding = PaddingValues(4.dp),
                            modifier = if (isTv) Modifier.focusRestorer() else Modifier,
                        ) {
                            items(c.value, key = { it.id }) { comment ->
                                CommentRow(comment, Modifier.width(300.dp))
                            }
                        }
                    }
                }
            }
            DrawerTab.INFO -> {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val meta = buildList {
                        if (s.episodes.size > 1) add("第 ${s.currentEpisodeIndex + 1} / ${s.episodes.size} 集")
                        if (s.score.isNotEmpty()) add("★ ${s.score}")
                        if (s.badge.isNotEmpty()) add(s.badge)
                        if (s.actions.likeCount > 0) add("♥ 点赞 ${formatCount(s.actions.likeCount)}")
                        if (s.actions.collectCount > 0) add("★ 收藏 ${formatCount(s.actions.collectCount)}")
                        if (s.actions.commentCount > 0) add("💬 评论 ${formatCount(s.actions.commentCount)}")
                    }
                    if (meta.isNotEmpty()) {
                        Text(meta.joinToString("  ·  "), style = MaterialTheme.typography.bodyMedium, color = LocalAccent.current)
                    }
                    if (s.tags.isNotEmpty()) {
                        Text(s.tags.take(6).joinToString(" / "), style = MaterialTheme.typography.bodySmall, color = TvColors.textDim)
                    }
                    if (s.description.isNotEmpty()) {
                        Text(s.description, style = MaterialTheme.typography.bodyMedium, color = TvColors.text, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = if (isTv) Modifier.focusRestorer() else Modifier) {
                        PillButton("打开完整详情页", { vm.openDetailFromPlayer() }, selected = true)
                        if (s.actions.canLike) {
                            val likeText = if (s.actions.likeCount > 0) "点赞 ${formatCount(s.actions.likeCount)}" else "点赞"
                            PillButton(likeText, { vm.interact(InteractAction.LIKE) }, leading = "♥", selected = s.actions.liked)
                        }
                        if (s.actions.canCollect) {
                            PillButton(if (s.actions.collected) "已收藏" else "收藏", { vm.interact(InteractAction.COLLECT) }, leading = "★", selected = s.actions.collected)
                        }
                    }
                }
            }
            else -> LazyRow(
                state = if (tab == DrawerTab.EPISODES) epRowState else otherRowState,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(4.dp),
                modifier = if (isTv) Modifier.focusRestorer() else Modifier,
            ) {
                when (tab) {
                    DrawerTab.EPISODES -> {
                        val shown = if (epGroups > 1) s.episodes.drop(clampedEpGroup * EPISODES_PER_GROUP).take(EPISODES_PER_GROUP) else s.episodes
                        items(shown, key = { it.index }) { ep ->
                            PillButton(ep.title.ifEmpty { "第${ep.index + 1}集" }, { vm.playEpisode(ep.index); picked() }, selected = ep.index == s.currentEpisodeIndex)
                        }
                    }
                    DrawerTab.ROUTES -> items(s.routes, key = { it.id }) { r -> PillButton(r.name, { vm.switchRoute(r.id); picked() }, selected = r.active) }
                    DrawerTab.QUALITY -> items(s.qualities, key = { it.id }) { q -> PillButton(q.label, { vm.switchQuality(q.id); picked() }, selected = q.active) }
                    DrawerTab.SPEED -> items(listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)) { sp ->
                        PillButton("${sp.toString().removeSuffix(".0")}×", { pb.setPlaybackSpeed(sp); picked() }, selected = pb.speed == sp)
                    }
                    DrawerTab.SUBTITLES -> {
                        if (pb.subtitleStatus.isNotBlank()) {
                            item { Text(pb.subtitleStatus, modifier = Modifier.padding(12.dp), color = TvColors.textDim) }
                        }
                        item { PillButton("关闭", { vm.updateSettings { it.copy(subtitlesEnabled = false) }; pb.selectSubtitle(null) }, selected = pb.subtitleId == null) }
                        items(s.subtitles, key = { it.id }) { t ->
                            PillButton(t.label, { vm.updateSettings { it.copy(subtitlesEnabled = true) }; pb.selectSubtitle(t) }, selected = pb.subtitleId == t.id)
                        }
                        item { PillButton(if (vm.settings.subtitlesBilingual) "双语：开" else "双语：关", { vm.updateSettings { it.copy(subtitlesBilingual = !it.subtitlesBilingual) } }) }
                    }
                    DrawerTab.DANMAKU -> {
                        item { PillButton(if (vm.settings.danmakuEnabled) "弹幕：开" else "弹幕：关", { vm.updateSettings { it.copy(danmakuEnabled = !it.danmakuEnabled) } }, selected = vm.settings.danmakuEnabled) }
                        items(listOf(0.3f to "稀疏", 0.6f to "适中", 1f to "密集")) { (d, label) ->
                            PillButton(label, { vm.updateSettings { it.copy(danmakuDensity = d) }; pb.danmaku.density = d }, selected = vm.settings.danmakuDensity == d)
                        }
                        items(listOf(0.25f, 0.35f, 0.5f, 1f)) { a ->
                            PillButton("区域 ${(a * 100).toInt()}%", { vm.updateSettings { it.copy(danmakuArea = a) } }, selected = vm.settings.danmakuArea == a)
                        }
                    }
                    DrawerTab.FRAME -> items(VideoFrameMode.entries) { m ->
                        PillButton(m.label, { pb.setVideoFrameMode(m); picked() }, selected = pb.frameMode == m)
                    }
                    DrawerTab.SLEEP -> {
                        item { PillButton("关闭", { pb.setSleepMinutes(0); picked() }, selected = pb.sleepLabel == "关闭") }
                        item { PillButton("本集播完", { pb.setSleepEpisodes(1); picked() }, selected = pb.sleepLabel == "本集播完") }
                        item { PillButton("3集后", { pb.setSleepEpisodes(3); picked() }, selected = pb.sleepLabel == "剩 3 集") }
                        item { PillButton("5集后", { pb.setSleepEpisodes(5); picked() }, selected = pb.sleepLabel == "剩 5 集") }
                        item { PillButton("30分钟", { pb.setSleepMinutes(30); picked() }, selected = pb.sleepLabel.endsWith("分钟")) }
                        item { PillButton("60分钟", { pb.setSleepMinutes(60); picked() }) }
                    }
                    DrawerTab.SKIP -> item {
                        PillButton(
                            "跳过片头 ${s.skipIntroSec}s / 片尾 ${s.skipOutroSec}s：" + if (vm.settings.skipIntroOutro) "开" else "关",
                            { vm.updateSettings { it.copy(skipIntroOutro = !it.skipIntroOutro) } },
                            selected = vm.settings.skipIntroOutro,
                        )
                    }
                    DrawerTab.INTERACT -> {
                        if (s.actions.canLike) item { PillButton("点赞 ${formatCount(s.actions.likeCount)}", { vm.interact(InteractAction.LIKE) }, leading = "♥", selected = s.actions.liked) }
                        if (s.source == Mode.BILI) {
                            item { PillButton("投币", { vm.interact(InteractAction.COIN) }) }
                            item { PillButton("一键三连", { vm.interact(InteractAction.TRIPLE) }) }
                        }
                        if (s.actions.canCollect) item { PillButton(if (s.actions.collected) "已收藏" else "收藏", { vm.interact(InteractAction.COLLECT) }, leading = "★", selected = s.actions.collected) }
                        if (s.actions.canFollow) item { PillButton("关注 ${s.author}", { vm.interact(InteractAction.FOLLOW) }, selected = s.actions.followed) }
                    }
                    DrawerTab.COMMENTS, DrawerTab.INFO -> Unit
                }
            }
        }
    }
    if (isTv) LaunchedEffect(Unit) {
        withFrameNanos { }
        runCatching { first.requestFocus() }
    }
}

@Composable
private fun ChannelList(vm: AppViewModel, modifier: Modifier) {
    val live = vm.liveList ?: return
    val isTv = LocalIsTv.current
    val first = remember { FocusRequester() }
    var group by rememberSaveable { mutableStateOf(live.groups.indexOfFirst { g -> g.second.any { it == live.flat.getOrNull(live.index) } }.coerceAtLeast(0)) }
    val groupState = rememberLazyListState(initialFirstVisibleItemIndex = group)
    val offset = live.groups.take(group).sumOf { it.second.size }
    val channels = live.groups.getOrNull(group)?.second.orEmpty()
    val selectedInGroup = (live.index - offset).let { if (it in channels.indices) it else 0 }
    val channelState = rememberLazyListState(initialFirstVisibleItemIndex = selectedInGroup)
    val padding = if (isTv) {
        Modifier.padding(start = TvDims.overscanH, top = TvDims.overscanV, bottom = TvDims.overscanV, end = 64.dp)
    } else {
        Modifier.safeDrawingPadding().padding(start = 16.dp, top = 60.dp, bottom = 16.dp, end = 16.dp)
    }
    Row(
        modifier.fillMaxHeight().background(Brush.horizontalGradient(listOf(Color(0xF5000000), Color(0xE0000000), Color.Transparent))).then(padding),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (live.groups.size > 1) {
            LazyColumn(
                state = groupState,
                modifier = Modifier.width(if (isTv) 140.dp else 108.dp).then(if (isTv) Modifier.focusRestorer() else Modifier),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                itemsIndexed(live.groups) { i, g ->
                    PillButton(g.first.ifEmpty { "全部" }, { group = i }, Modifier.fillMaxWidth(), selected = i == group, onFocus = { if (it) group = i })
                }
            }
        }
        LazyColumn(
            state = channelState,
            modifier = Modifier.width(240.dp).then(if (isTv) Modifier.focusRestorer() else Modifier),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            itemsIndexed(channels) { i, ch ->
                val flat = offset + i
                PillButton(
                    "${flat + 1}  ${ch.title}",
                    { vm.playLiveChannel(flat); vm.intent(UiIntent.PickedFromList) },
                    Modifier.fillMaxWidth().let { if (isTv && i == selectedInGroup) it.focusRequester(first) else it },
                    selected = flat == live.index,
                )
            }
        }
    }
    if (isTv) LaunchedEffect(Unit) {
        if (channels.isNotEmpty()) channelState.scrollToItem(selectedInGroup)
        withFrameNanos { }
        withFrameNanos { }
        runCatching { first.requestFocus() }
    }
}

// ------------------------------------------------------------------ vertical stage

/**
 * The golden 3-part stage for 9:16 video on a 16:9 screen: video centred at full height, a dim
 * ambient glow of its cover on both sides (or OLED black), and a context panel on the right that
 * expands into comments, the drama's episode list or bilingual captions.
 */
@Composable
fun ShortFeedScreen(vm: AppViewModel, state: RemoteState.ShortFeed) {
    if (!LocalIsTv.current) {
        TouchShortFeed(vm, state)
        return
    }
    val pb = vm.playback
    val session = pb.session
    val card = vm.shortQueue?.current
    val root = remember { FocusRequester() }
    var cleanScreen by remember { mutableStateOf(false) }
    val coverUrl = card?.let { LocalCoverUrl.current(it) } ?: session?.let { vm.sessionCoverUrl(it) }.orEmpty()
    Box(Modifier.fillMaxSize().background(Color.Black).focusRequester(root).focusable()) {
        if (!vm.settings.oledPureBlack && coverUrl.isNotEmpty()) {
            Cover(coverUrl, Modifier.fillMaxSize().blur(48.dp), alpha = 0.32f)
            Box(Modifier.fillMaxSize().background(Color(0x66000000)))
        }
        BoxWithConstraints(Modifier.fillMaxSize()) {
            // 9:16 sits centred between two side columns in FIT mode. Anything wider or ZOOM/FILL
            // fills the screen and its panels float over its edges.
            val aspect = pb.videoAspect.coerceIn(0.4f, 2.4f)
            val portraitSplit = aspect <= 1f && pb.frameMode == VideoFrameMode.FIT
            val stageW = if (portraitSplit) minOf(maxHeight * aspect, maxWidth - SIDE_PANEL * 2) else minOf(maxHeight * aspect, maxWidth)
            val stageH = stageW / aspect
            val drawer = state.phase == ShortPhase.SIDE_DRAWER && session != null
            // The info panel shows on a key, an episode change or a pause, and leaves after 4s of play.
            val seekSec = ((state.seekSec.takeIf { state.phase == ShortPhase.SEEK_PREVIEW } ?: 0) + vm.pendingTapSeekSec)
                .takeIf { it != 0 || state.phase == ShortPhase.SEEK_PREVIEW }
            val chrome = rememberChromeVisible(vm, pinned = drawer || !pb.isPlaying || seekSec != null)
            val panelShown = drawer || (chrome && !cleanScreen)
            val showProgressBar = chrome && !cleanScreen && !drawer && session != null && !session.isLive
            val panel: @Composable () -> Unit = {
                if (drawer) SideDrawer(vm, session, cleanScreen) { cleanScreen = !cleanScreen } else InfoPanel(vm, session)
            }
            val stage: @Composable (Modifier) -> Unit = { modifier ->
                ShortVideoStage(vm, coverUrl, modifier = modifier, showProgressBar = showProgressBar, seekSec = seekSec)
            }
            // The stage stays the same child of the same Box whatever the aspect: moving it would
            // swap the video surface, and some TV decoders fail on that and recover in a loop.
            val sideW = (maxWidth - stageW) / 2
            Box(Modifier.fillMaxSize()) {
                val stageMod = when {
                    portraitSplit || pb.frameMode == VideoFrameMode.FIT -> Modifier.align(Alignment.Center).width(stageW).height(stageH)
                    else -> Modifier.fillMaxSize()
                }
                stage(stageMod)
                if (portraitSplit) {
                    Box(
                        Modifier.align(Alignment.CenterEnd).width(sideW).fillMaxHeight()
                            .padding(end = TvDims.overscanH, start = 20.dp, top = TvDims.overscanV, bottom = TvDims.overscanV),
                    ) {
                        FadingPanel(panelShown, Modifier.fillMaxSize()) { panel() }
                    }
                } else {
                    FadingPanel(panelShown, Modifier.align(Alignment.CenterEnd).fillMaxHeight()) {
                        Box(
                            Modifier.fillMaxHeight().width(SIDE_PANEL + TvDims.overscanH + 48.dp)
                                .background(Brush.horizontalGradient(listOf(Color.Transparent, Color(0xE6000000))))
                                .padding(
                                    start = 48.dp,
                                    end = TvDims.overscanH,
                                    top = TvDims.overscanV,
                                    bottom = if (drawer) TvDims.overscanV else TvDims.overscanV + 52.dp,
                                ),
                        ) { panel() }
                    }
                }
            }
        }
    }
    LaunchedEffect(state.phase == ShortPhase.FEED_PLAYING || state.phase == ShortPhase.SEEK_PREVIEW) {
        if (state.phase == ShortPhase.FEED_PLAYING || state.phase == ShortPhase.SEEK_PREVIEW) {
            withFrameNanos { }
            runCatching { root.requestFocus() }
        }
    }
}

@Composable
private fun TouchShortFeed(vm: AppViewModel, state: RemoteState.ShortFeed) {
    val pb = vm.playback
    val session = pb.session
    val card = vm.shortQueue?.current
    val coverUrl = card?.let { LocalCoverUrl.current(it) } ?: session?.let { vm.sessionCoverUrl(it) }.orEmpty()
    val drawer = state.phase == ShortPhase.SIDE_DRAWER && session != null
    var chrome by rememberSaveable { mutableStateOf(true) }
    var clean by rememberSaveable { mutableStateOf(false) }
    val showControls = !drawer && chrome
    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black)) {
        val portrait = maxHeight >= maxWidth
        if (!portrait && !vm.settings.oledPureBlack && coverUrl.isNotEmpty()) {
            Cover(coverUrl, Modifier.matchParentSize().blur(48.dp), alpha = 0.32f)
            Box(Modifier.matchParentSize().background(Color(0x66000000)))
        }
        val aspect = pb.videoAspect.coerceIn(0.4f, 2.4f)
        val width = minOf(maxWidth, maxHeight * aspect)
        val stage = if (portrait) Modifier.matchParentSize() else Modifier.align(Alignment.Center).width(width).height(width / aspect)
        ShortVideoStage(vm, coverUrl, stage, boosted = pb.speed == 2f, crop = portrait, raisedSubtitles = showControls)
        if (state.phase == ShortPhase.FEED_PLAYING && vm.remote is RemoteState.ShortFeed) {
            Box(Modifier.matchParentSize().shortFeedTouchGestures(
                pb, session?.sessionId,
                onTap = { chrome = !chrome },
                onStep = { step -> vm.onKey(KeyInput(if (step > 0) RemoteKey.DOWN else RemoteKey.UP)) },
            ))
        }
        if (drawer) {
            Box(Modifier.align(Alignment.CenterEnd).safeDrawingPadding().padding(start = 12.dp, end = 12.dp, top = 64.dp, bottom = 12.dp).widthIn(max = 380.dp)) {
                SideDrawer(vm, session, clean) {
                    clean = !clean
                    chrome = !clean
                }
            }
        } else if (showControls) {
            Column(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(BottomScrim)
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
                    .padding(start = 16.dp, end = 16.dp, top = 32.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (!clean) ShortInfo(session, card?.author.orEmpty(), card?.title.orEmpty())
                if (session != null && !session.isLive) {
                    TouchSeekBar(rememberPlaybackPosition(pb, session.sessionId), pb.durationMs(), pb::seekTo)
                }
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    item { PillButton(if (pb.isPlaying) "暂停" else "播放", pb::togglePlayPause, Modifier.heightIn(min = 48.dp)) }
                    if (session != null) {
                        if (session.episodes.size > 1) {
                            item { PillButton("选集 (${session.episodes.size})", { vm.openSideDrawer(SideDrawerTab.EPISODES) }, Modifier.heightIn(min = 48.dp)) }
                        }
                        item {
                            val label = if (session.source == Mode.TIKTOK && pb.cues != null) "双语文案" else "评论"
                            PillButton(label, { vm.openSideDrawer(SideDrawerTab.COMMENTS) }, Modifier.heightIn(min = 48.dp))
                        }
                        item { PillButton("剧集信息", { vm.openSideDrawer(SideDrawerTab.INFO) }, Modifier.heightIn(min = 48.dp)) }
                        item { PillButton("设置", { vm.openSideDrawer(SideDrawerTab.SETTINGS) }, Modifier.heightIn(min = 48.dp)) }
                    }
                    items(shortFeedButtons(session?.actions, clean)) { button ->
                        PillButton(
                            button.text,
                            {
                                if (button.action == null) {
                                    clean = !clean
                                    chrome = !clean
                                } else vm.interact(button.action)
                            },
                            Modifier.heightIn(min = 48.dp),
                            leading = button.icon,
                            selected = button.selected,
                        )
                    }
                }
            }
        }
        if (showControls || drawer || session == null) {
            TouchPlayerHeader("", Modifier.align(Alignment.TopCenter)) { vm.onKey(KeyInput(RemoteKey.BACK)) }
        }
    }
}

@Composable
private fun ShortVideoStage(
    vm: AppViewModel,
    coverUrl: String,
    modifier: Modifier,
    boosted: Boolean = false,
    crop: Boolean = false,
    raisedSubtitles: Boolean = false,
    showProgressBar: Boolean = false,
    /** A pending ←/→ seek, shown on the progress bar. */
    seekSec: Int? = null,
) {
    val isTv = LocalIsTv.current
    val pb = vm.playback
    val session = pb.session
    val card = vm.shortQueue?.current
    Box(modifier) {
        if (isTv) PlayerSurface(pb, Modifier.fillMaxSize()) else TouchPlayerSurface(pb, Modifier.matchParentSize(), crop)
        val danmakuInset = if (isTv) TvDims.overscanV else 0.dp
        DanmakuLayer(pb, vm.settings, session?.isLive == true, Modifier.align(Alignment.TopCenter).padding(top = danmakuInset))
        val subtitleInset = if (isTv) (if (showProgressBar) 82.dp else 56.dp) else if (raisedSubtitles) 168.dp else 24.dp
        SubtitleLayer(pb, vm.settings, Modifier.align(Alignment.BottomCenter)
            .then(if (isTv) Modifier else Modifier.safeDrawingPadding()).padding(bottom = subtitleInset, start = 12.dp, end = 12.dp))
        if (session == null || (card != null && session.id != card.id && session.episodes.size <= 1)) {
            if (coverUrl.isNotEmpty()) Cover(coverUrl, Modifier.fillMaxSize(), alpha = 0.6f)
            Text("加载中…", color = Color.White, modifier = Modifier.align(Alignment.Center))
        } else if (pb.buffering) {
            Text(
                "缓冲中…",
                style = MaterialTheme.typography.labelLarge,
                color = Color.White,
                modifier = Modifier.align(Alignment.Center)
                    .background(Color(0x99000000), RoundedCornerShape(16.dp))
                    .padding(horizontal = 14.dp, vertical = 6.dp),
            )
        }
        if (boosted) {
            Text(
                "▶▶ 2× 倍速中",
                style = MaterialTheme.typography.labelLarge,
                color = Color.White,
                modifier = Modifier.align(Alignment.TopCenter).then(if (isTv) Modifier else Modifier.safeDrawingPadding())
                    .padding(top = if (isTv) 40.dp else 64.dp).background(Color(0x99000000), RoundedCornerShape(20.dp)).padding(horizontal = 16.dp, vertical = 6.dp),
            )
        }
        if (isTv && showProgressBar && session != null) {
            StageProgress(pb, session, seekSec, Modifier.align(Alignment.BottomCenter))
        }
        pb.error?.let {
            PlaybackErrorOverlay(vm, it, showDrawerHint = false, modifier = Modifier.align(Alignment.Center))
        }
    }
}

/** The vertical stage's thin progress bar; the only part of the stage that reads the position ticker. */
@Composable
private fun StageProgress(pb: PlaybackController, session: PlaySession, seekSec: Int?, modifier: Modifier) {
    val dur = pb.durationMs()
    val playing = rememberPlaybackPosition(pb, session.sessionId)
    val pos = if (seekSec != null) (playing + seekSec * 1000L).coerceIn(0, dur.coerceAtLeast(0)) else playing
    val frac = (pos.toFloat() / dur.coerceAtLeast(1L)).coerceIn(0f, 1f)
    Column(
        modifier.fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xCC000000))))
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (seekSec != null) {
            Text(
                "${if (seekSec >= 0) "+" else ""}${seekSec}s → ${formatTime(pos / 1000)}",
                style = MaterialTheme.typography.titleMedium,
                color = LocalAccent.current,
            )
        }
        Box(Modifier.fillMaxWidth().height(3.dp).background(Color(0x44FFFFFF), RoundedCornerShape(2.dp))) {
            Box(Modifier.fillMaxWidth(frac).height(3.dp).background(LocalAccent.current, RoundedCornerShape(2.dp)))
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "${formatTime(pos / 1000)} / ${formatTime(dur / 1000)}",
                style = MaterialTheme.typography.labelSmall,
                color = Color.White,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                session.qualities.firstOrNull { it.active }?.let { q ->
                    Text(q.label, style = MaterialTheme.typography.labelSmall, color = TvColors.textDim)
                }
                if (pb.speed != 1f) {
                    Text("${pb.speed.toString().removeSuffix(".0")}×", style = MaterialTheme.typography.labelSmall, color = LocalAccent.current)
                }
                if (pb.sleepLabel != "关闭") {
                    Text("⏱ ${pb.sleepLabel}", style = MaterialTheme.typography.labelSmall, color = LocalAccent.current)
                }
                if (!pb.isPlaying) {
                    Text("❚❚", style = MaterialTheme.typography.labelSmall, color = TvColors.textDim)
                }
            }
        }
    }
}

@Composable
private fun PlaybackErrorOverlay(vm: AppViewModel, message: String, showDrawerHint: Boolean, modifier: Modifier = Modifier) {
    val isTv = LocalIsTv.current
    val pb = vm.playback
    val fallback720 = pb.session?.qualities?.firstOrNull { !it.active && it.label.contains("720", ignoreCase = true) }
    Column(
        modifier
            .widthIn(max = 520.dp)
            .padding(horizontal = 24.dp)
            .background(Color(0xE6141418), RoundedCornerShape(16.dp))
            .padding(horizontal = 22.dp, vertical = 18.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(message, style = MaterialTheme.typography.bodyMedium, color = TvColors.danger, textAlign = TextAlign.Center)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            PillButton("立即重试", vm::retryPlayback, selected = true)
            if (pb.autoRecovering) {
                PillButton("停止自动重试", vm::cancelAutoRecovery)
            }
            if (fallback720 != null) {
                PillButton("切换 ${fallback720.label}", { vm.switchQuality(fallback720.id) })
            }
        }
        if (isTv) {
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                KeyHint("OK", "重试")
                if (showDrawerHint) KeyHint("↓", "换线路 / 画质")
                KeyHint("返回", "退出")
            }
        }
    }
}

/** Outside any Row or Column, so it takes the plain AnimatedVisibility, not a scoped one. */
@Composable
private fun FadingPanel(shown: Boolean, modifier: Modifier, content: @Composable () -> Unit) {
    AnimatedVisibility(shown, modifier, enter = fadeIn(), exit = fadeOut()) { content() }
}

@Composable
private fun InfoPanel(vm: AppViewModel, s: PlaySession?) {
    val card = vm.shortQueue?.current
    val pb = vm.playback
    Column(Modifier.fillMaxHeight(), verticalArrangement = Arrangement.Bottom) {
        ShortInfo(s, card?.author.orEmpty(), card?.title.orEmpty())
        if (pb.sleepLabel != "关闭" || pb.speed != 1f) {
            val badges = buildList {
                if (pb.speed != 1f) add("倍速 ${pb.speed.toString().removeSuffix(".0")}×")
                if (pb.sleepLabel != "关闭") add("定时：${pb.sleepLabel}")
            }
            Text(badges.joinToString("  ·  "), style = MaterialTheme.typography.labelMedium, color = LocalAccent.current, modifier = Modifier.padding(top = 6.dp))
        }
        Spacer(Modifier.height(22.dp))
        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
            KeyHint("↑ ↓", if (vm.shortQueue?.byDrama == true) "换剧" else if (s != null && s.episodes.size > 1) "上下集" else "上下条")
            KeyHint("← →", "快退快进 · 按住加速")
            KeyHint("OK", "菜单（${if (pb.isPlaying) "暂停" else "继续"}·选集·评论·信息·倍速·定时）")
        }
    }
}

@Composable
private fun ShortInfo(s: PlaySession?, fallbackAuthor: String, fallbackTitle: String) {
    val author = s?.author?.ifEmpty { null } ?: fallbackAuthor
    if (author.isNotEmpty()) Text("@$author", style = MaterialTheme.typography.titleMedium, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
    Text(
        s?.title ?: fallbackTitle,
        style = MaterialTheme.typography.bodyLarge,
        color = TvColors.text,
        maxLines = if (LocalIsTv.current) 3 else 2,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.padding(top = 6.dp),
    )
    if (s != null && s.episodes.size > 1) {
        val epTitle = s.episodes.firstOrNull { it.index == s.currentEpisodeIndex }?.title.orEmpty()
        val label = buildString {
            append("第 ${s.currentEpisodeIndex + 1} / ${s.episodes.size} 集")
            if (epTitle.isNotEmpty() && !epTitle.contains("${s.currentEpisodeIndex + 1}")) append(" · $epTitle")
        }
        Text(label, style = MaterialTheme.typography.titleSmall, color = LocalAccent.current, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 6.dp))
    }
    if (s != null) {
        val stats = buildList {
            if (s.actions.likeCount > 0) add("♥ ${formatCount(s.actions.likeCount)}")
            if (s.actions.collectCount > 0) add("★ ${formatCount(s.actions.collectCount)}")
            if (s.actions.commentCount > 0) add("💬 ${formatCount(s.actions.commentCount)}")
            if (s.score.isNotEmpty()) add("${s.score}分")
        }
        if (stats.isNotEmpty()) {
            Text(stats.joinToString("   "), style = MaterialTheme.typography.bodySmall, color = TvColors.textDim, modifier = Modifier.padding(top = 6.dp))
        }
        if (s.tags.isNotEmpty()) {
            Text(s.tags.take(4).joinToString(" · "), style = MaterialTheme.typography.labelSmall, color = TvColors.textFaint, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
        }
    }
}

@Composable
private fun SideDrawer(vm: AppViewModel, s: PlaySession, cleanScreen: Boolean, toggleClean: () -> Unit) {
    val isTv = LocalIsTv.current
    val pb = vm.playback
    val pauseFocus = remember { FocusRequester() }
    val tabs = remember(s.episodes.size) {
        buildList {
            if (s.episodes.size > 1) add(SideDrawerTab.EPISODES)
            add(SideDrawerTab.COMMENTS)
            add(SideDrawerTab.INFO)
            add(SideDrawerTab.SETTINGS)
        }
    }
    val activeTab = if (vm.sideDrawerTab in tabs) vm.sideDrawerTab else tabs.first()
    val firstTabFocus = remember { FocusRequester() }
    val epFocus = remember { FocusRequester() }

    val targetEpPos = s.episodes.indexOfFirst { it.index == s.currentEpisodeIndex }.coerceAtLeast(0)
    val epGroups = ((s.episodes.size + DRAWER_EPISODES_PER_GROUP - 1) / DRAWER_EPISODES_PER_GROUP).coerceAtLeast(1)
    var epGroup by rememberSaveable(s.sessionId) { mutableIntStateOf(targetEpPos / DRAWER_EPISODES_PER_GROUP) }
    val clampedGroup = epGroup.coerceIn(0, epGroups - 1)
    val epGridState = rememberLazyGridState()

    LaunchedEffect(activeTab, s.sessionId, s.currentEpisodeIndex) {
        if (activeTab == SideDrawerTab.COMMENTS) vm.loadComments()
        if (activeTab == SideDrawerTab.EPISODES) {
            epGroup = (targetEpPos / DRAWER_EPISODES_PER_GROUP).coerceIn(0, epGroups - 1)
        }
    }

    Column(
        Modifier.fillMaxSize().background(Color(0xEE101014), RoundedCornerShape(16.dp)).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Pause/resume leads, as OK opens this panel: OK twice pauses.
        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(2.dp),
            modifier = if (isTv) Modifier.focusRestorer(pauseFocus) else Modifier,
        ) {
            item("play") {
                PillButton(
                    if (pb.isPlaying) "暂停" else "继续播放",
                    {
                        pb.togglePlayPause()
                        vm.intent(UiIntent.PickedFromList)
                    },
                    Modifier.focusRequester(pauseFocus),
                    leading = if (pb.isPlaying) "❚❚" else "▶",
                    selected = true,
                )
            }
            if (vm.shortQueue?.byDrama == true) {
                item("list") { PillButton("列表模式", { vm.showHongguoAsFeed(false) }, leading = "▦") }
            }
            items(shortFeedButtons(s.actions, cleanScreen), key = { it.label }) { b ->
                PillButton(
                    b.text,
                    {
                        if (b.action != null) {
                            vm.interact(b.action)
                        } else {
                            toggleClean()
                            vm.intent(UiIntent.PickedFromList)
                        }
                    },
                    leading = b.icon,
                    selected = b.selected,
                )
            }
        }
        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(2.dp),
            modifier = if (isTv) Modifier.focusRestorer(firstTabFocus) else Modifier,
        ) {
            items(tabs) { t ->
                val label = when (t) {
                    SideDrawerTab.EPISODES -> "选集"
                    SideDrawerTab.COMMENTS -> if (s.source == Mode.TIKTOK && pb.cues != null) "文案/评论" else "评论"
                    else -> t.label
                }
                PillButton(
                    label,
                    { vm.selectSideDrawerTab(t) },
                    if (isTv && t == activeTab) Modifier.focusRequester(firstTabFocus) else Modifier,
                    selected = t == activeTab,
                    onFocus = { if (it) vm.selectSideDrawerTab(t) },
                )
            }
        }

        when (activeTab) {
            SideDrawerTab.EPISODES -> {
                if (epGroups > 1) {
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        contentPadding = PaddingValues(2.dp),
                        modifier = if (isTv) Modifier.focusRestorer() else Modifier,
                    ) {
                        items((0 until epGroups).toList()) { g ->
                            val from = g * DRAWER_EPISODES_PER_GROUP + 1
                            val to = minOf(s.episodes.size, (g + 1) * DRAWER_EPISODES_PER_GROUP)
                            PillButton("$from-$to", { epGroup = g }, selected = g == clampedGroup)
                        }
                    }
                }
                val shown = if (epGroups > 1) {
                    s.episodes.drop(clampedGroup * DRAWER_EPISODES_PER_GROUP).take(DRAWER_EPISODES_PER_GROUP)
                } else {
                    s.episodes
                }
                LazyVerticalGrid(
                    GridCells.Adaptive(52.dp),
                    state = epGridState,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(4.dp),
                    modifier = Modifier.weight(1f).then(if (isTv) Modifier.focusRestorer(epFocus) else Modifier),
                ) {
                    items(shown, key = { it.index }) { ep ->
                        val isCur = ep.index == s.currentEpisodeIndex
                        EpisodeCell(
                            ep.index + 1,
                            isCur,
                            if (isTv && isCur) Modifier.focusRequester(epFocus) else Modifier,
                        ) { vm.playEpisode(ep.index); vm.intent(UiIntent.PickedFromList) }
                    }
                }
            }

            SideDrawerTab.COMMENTS -> {
                val cues = if (s.source == Mode.TIKTOK) pb.cues?.all.orEmpty() else emptyList()
                var showCues by rememberSaveable(s.sessionId) { mutableStateOf(cues.isNotEmpty()) }
                val total = vm.commentsTotal.takeIf { it > 0 } ?: s.actions.commentCount
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val heading = when {
                        showCues -> "双语文案 · ${cues.size} 句"
                        s.episodes.size > 1 -> "第 ${s.currentEpisodeIndex + 1} 集评论" + if (total > 0) " (${formatCount(total)})" else ""
                        else -> "评论" + if (total > 0) " (${formatCount(total)})" else ""
                    }
                    Text(heading, style = MaterialTheme.typography.titleSmall, color = TvColors.textDim)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (cues.isNotEmpty()) {
                            PillButton(if (showCues) "看评论" else "双语文案", { showCues = !showCues })
                        }
                        if (!showCues) {
                            PillButton("刷新", { vm.loadComments(force = true) })
                        }
                    }
                }
                if (showCues) {
                    LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        itemsIndexed(cues) { _, cue ->
                            PillButton(cue.lines.joinToString("\n"), { pb.seekBy(((cue.startMs - pb.positionMs()) / 1000).toInt()) }, Modifier.fillMaxWidth())
                        }
                    }
                } else {
                    when (val c = vm.comments) {
                        null, Load.Loading -> Text("加载本集评论…", color = TvColors.textDim, modifier = Modifier.padding(top = 8.dp))
                        is Load.Failed -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(c.error.message, color = TvColors.danger)
                            PillButton("重新加载", { vm.loadComments(force = true) })
                        }
                        is Load.Ready -> if (c.value.isEmpty()) {
                            Text("本集还没有评论", color = TvColors.textDim, modifier = Modifier.padding(top = 8.dp))
                        } else {
                            LazyColumn(
                                Modifier.weight(1f).then(if (isTv) Modifier.focusRestorer() else Modifier),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                contentPadding = PaddingValues(bottom = 8.dp),
                            ) {
                                items(c.value, key = { it.id }) { comment ->
                                    CommentRow(comment, Modifier.fillMaxWidth())
                                }
                                if (vm.commentsHasMore) {
                                    item("load_more") {
                                        PillButton(
                                            if (vm.commentsLoadingMore) "正在加载更多…" else "加载更多评论",
                                            { vm.loadMoreComments() },
                                            Modifier.fillMaxWidth(),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            SideDrawerTab.INFO -> {
                LaunchedEffect(s.source, s.id) { vm.loadPlayerInfo(s) }
                val infoLoad = vm.playerInfo?.takeIf { it.first == "${s.source.id}:${s.id}" }?.second
                val info = infoLoad?.valueOrNull
                LazyColumn(
                    Modifier.weight(1f).then(if (isTv) Modifier.focusRestorer() else Modifier),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = PaddingValues(bottom = 8.dp),
                ) {
                    item("header") {
                        val coverOf = LocalCoverUrl.current
                        val thumbUrl = vm.playerFeedCard(s)?.let(coverOf)
                            ?: vm.sessionCoverUrl(s).ifEmpty { info?.card?.takeIf { it.cover.isNotBlank() }?.let(coverOf).orEmpty() }
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Top) {
                            if (thumbUrl.isNotEmpty()) {
                                Cover(thumbUrl, Modifier.width(74.dp).height(104.dp).background(TvColors.surfaceHigh))
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(s.title, style = MaterialTheme.typography.titleMedium, color = TvColors.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                if (s.episodes.size > 1) {
                                    Text("第 ${s.currentEpisodeIndex + 1} / ${s.episodes.size} 集", style = MaterialTheme.typography.labelLarge, color = LocalAccent.current)
                                }
                                val meta = listOfNotNull(
                                    s.score.takeIf { it.isNotEmpty() }?.let { "★ $it" },
                                    s.badge.takeIf { it.isNotEmpty() },
                                    s.author.takeIf { it.isNotEmpty() }?.let { "@$it" },
                                )
                                if (meta.isNotEmpty()) {
                                    Text(meta.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = TvColors.textDim)
                                }
                            }
                        }
                    }
                    item("stats") {
                        val metrics = buildList {
                            if (s.actions.likeCount > 0) add("♥ 本集点赞 ${formatCount(s.actions.likeCount)}")
                            if (s.actions.collectCount > 0) add("★ 收藏 ${formatCount(s.actions.collectCount)}")
                            val cTotal = vm.commentsTotal.takeIf { it > 0 } ?: s.actions.commentCount
                            if (cTotal > 0) add("💬 评论 ${formatCount(cTotal)}")
                        }
                        if (metrics.isNotEmpty()) {
                            Text(metrics.joinToString("  ·  "), style = MaterialTheme.typography.bodySmall, color = TvColors.text)
                        }
                    }
                    // Hongguo's detail lists its counts as tags; the stats line above shows them.
                    val tags = (s.tags + info?.tags.orEmpty()).distinct()
                        .filterNot { it.startsWith("收藏 ") || it.startsWith("点赞 ") }
                    if (tags.isNotEmpty()) {
                        item("tags") {
                            Text("标签：" + tags.joinToString(" / "), style = MaterialTheme.typography.bodySmall, color = TvColors.textDim)
                        }
                    }
                    val facts = listOfNotNull(
                        info?.year?.takeIf { it.isNotEmpty() },
                        info?.area?.takeIf { it.isNotEmpty() },
                    )
                    if (facts.isNotEmpty()) {
                        item("facts") {
                            Text(facts.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = TvColors.textDim)
                        }
                    }
                    if (!info?.actors.isNullOrEmpty()) {
                        item("actors") {
                            Text("主演：" + info!!.actors.joinToString(" / "), style = MaterialTheme.typography.bodySmall, color = TvColors.textDim)
                        }
                    }
                    // The detail's synopsis is the full one; the session's may be cut or missing.
                    val desc = listOf(info?.description.orEmpty(), s.description).maxBy { it.length }
                    if (desc.isNotEmpty()) {
                        item("desc") {
                            Text(desc, style = MaterialTheme.typography.bodyMedium, color = TvColors.text)
                        }
                    } else if (infoLoad is Load.Loading) {
                        item("desc-loading") {
                            Text("正在加载简介…", style = MaterialTheme.typography.bodySmall, color = TvColors.textDim)
                        }
                    }
                    item("actions") {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (s.actions.canLike) {
                                val text = if (s.actions.likeCount > 0) "本集点赞 (${formatCount(s.actions.likeCount)})" else "本集点赞"
                                PillButton(text, { vm.interact(InteractAction.LIKE) }, Modifier.fillMaxWidth(), leading = "♥", selected = s.actions.liked)
                            }
                            if (s.actions.canCollect) {
                                PillButton(if (s.actions.collected) "已收藏本剧" else "收藏本剧", { vm.interact(InteractAction.COLLECT) }, Modifier.fillMaxWidth(), leading = "★", selected = s.actions.collected)
                            }
                            if (s.actions.canFollow) {
                                PillButton(if (s.actions.followed) "已关注" else "关注作者", { vm.interact(InteractAction.FOLLOW) }, Modifier.fillMaxWidth(), leading = "+", selected = s.actions.followed)
                            }
                        }
                    }
                }
            }

            SideDrawerTab.SETTINGS -> {
                LazyColumn(
                    Modifier.weight(1f).then(if (isTv) Modifier.focusRestorer() else Modifier),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    contentPadding = PaddingValues(bottom = 8.dp),
                ) {
                    if (s.source == Mode.PINEDRAMA) {
                        item("subtitles") {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("字幕", style = MaterialTheme.typography.labelLarge, color = TvColors.textDim)
                                if (pb.subtitleStatus.isNotBlank()) {
                                    Text(pb.subtitleStatus, style = MaterialTheme.typography.bodySmall, color = TvColors.textDim)
                                }
                                if (s.subtitles.isNotEmpty()) {
                                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        item {
                                            PillButton("关闭", {
                                                vm.updateSettings { it.copy(subtitlesEnabled = false) }
                                                pb.selectSubtitle(null)
                                            }, selected = pb.subtitleId == null)
                                        }
                                        items(s.subtitles, key = { it.id }) { track ->
                                            PillButton(track.label, {
                                                vm.updateSettings { it.copy(subtitlesEnabled = true) }
                                                pb.selectSubtitle(track)
                                            }, selected = pb.subtitleId == track.id)
                                        }
                                    }
                                }
                            }
                        }
                    }
                    item("speed") {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("播放倍速", style = MaterialTheme.typography.labelLarge, color = TvColors.textDim)
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                items(listOf(0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)) { sp ->
                                    PillButton("${sp.toString().removeSuffix(".0")}×", { pb.setPlaybackSpeed(sp) }, selected = kotlin.math.abs(pb.speed - sp) < 0.01f)
                                }
                            }
                        }
                    }
                    if (s.qualities.size > 1) {
                        item("quality") {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("清晰度", style = MaterialTheme.typography.labelLarge, color = TvColors.textDim)
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    items(s.qualities, key = { it.id }) { q ->
                                        PillButton(q.label, { vm.switchQuality(q.id) }, selected = q.active)
                                    }
                                }
                            }
                        }
                    }
                    item("frame") {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("画面比例", style = MaterialTheme.typography.labelLarge, color = TvColors.textDim)
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                items(VideoFrameMode.entries) { m ->
                                    PillButton(m.label, { pb.setVideoFrameMode(m) }, selected = pb.frameMode == m)
                                }
                            }
                        }
                    }
                    if (s.danmaku.supported) {
                        item("danmaku") {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("弹幕", style = MaterialTheme.typography.labelLarge, color = TvColors.textDim)
                                PillButton(
                                    if (vm.settings.danmakuEnabled) "弹幕：已开启" else "弹幕：已关闭",
                                    { vm.toggleDanmaku() },
                                    selected = vm.settings.danmakuEnabled,
                                )
                            }
                        }
                    }
                    item("sleep") {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("定时停止 (${pb.sleepLabel})", style = MaterialTheme.typography.labelLarge, color = TvColors.textDim)
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                item { PillButton("关闭", { pb.setSleepMinutes(0) }, selected = pb.sleepLabel == "关闭") }
                                item { PillButton("本集播完", { pb.setSleepEpisodes(1) }, selected = pb.sleepLabel == "本集播完") }
                                item { PillButton("3集", { pb.setSleepEpisodes(3) }, selected = pb.sleepLabel == "剩 3 集") }
                                item { PillButton("5集", { pb.setSleepEpisodes(5) }, selected = pb.sleepLabel == "剩 5 集") }
                                item { PillButton("30分", { pb.setSleepMinutes(30) }) }
                                item { PillButton("60分", { pb.setSleepMinutes(60) }) }
                            }
                        }
                    }
                }
            }
        }

        if (isTv) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                KeyHint("← →", "切换标签/列")
                KeyHint("返回", "关闭面板")
            }
        }
    }

    var opened by remember { mutableStateOf(false) }
    if (isTv) LaunchedEffect(s.sessionId) {
        withFrameNanos { }
        withFrameNanos { }
        if (!opened) {
            // Opened by OK: on pause/resume.
            opened = true
            if (runCatching { pauseFocus.requestFocus() }.getOrDefault(false)) return@LaunchedEffect
        }
        if (activeTab == SideDrawerTab.EPISODES) {
            val offsetInGroup = targetEpPos - clampedGroup * DRAWER_EPISODES_PER_GROUP
            if (offsetInGroup >= 0) epGridState.scrollToItem(offsetInGroup)
            if (runCatching { epFocus.requestFocus() }.isFailure) {
                runCatching { firstTabFocus.requestFocus() }
            }
        } else {
            runCatching { firstTabFocus.requestFocus() }
        }
    }
}

@Composable
private fun EpisodeCell(number: Int, current: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val accent = LocalAccent.current
    TvSurface(
        onClick = onClick,
        modifier = modifier.height(44.dp),
        shape = RoundedCornerShape(10.dp),
        container = if (current) accent.copy(alpha = 0.35f) else TvColors.surfaceHigh,
    ) {
        Text("$number", style = MaterialTheme.typography.labelLarge, color = TvColors.text, modifier = Modifier.align(Alignment.Center))
    }
}

@Composable
private fun CommentRow(c: Comment, modifier: Modifier) {
    var expanded by remember(c.id) { mutableStateOf(false) }
    TvSurface(onClick = { expanded = !expanded }, modifier = modifier.fillMaxWidth(), shape = RoundedCornerShape(10.dp)) {
        Column(Modifier.padding(12.dp)) {
            val header = listOf(c.author, c.timeText).filter { it.isNotEmpty() }.joinToString("  ·  ")
            if (header.isNotEmpty()) {
                Text(header, style = MaterialTheme.typography.labelMedium, color = TvColors.textDim, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Text(
                c.text,
                style = MaterialTheme.typography.bodyMedium,
                color = TvColors.text,
                maxLines = if (expanded) Int.MAX_VALUE else 4,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 4.dp),
            )
            if (c.likeCount > 0 || c.replyCount > 0) {
                Text(
                    "♥ ${formatCount(c.likeCount)}   回复 ${formatCount(c.replyCount)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = TvColors.textFaint,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
    }
}

internal data class DockButton(
    val label: String,
    val action: InteractAction? = null,
    val icon: String? = null,
    val selected: Boolean = false,
    val text: String = label,
)

internal fun shortFeedButtons(actions: PlayActions?, clean: Boolean) = buildList {
    if (actions?.canLike == true) {
        val text = if (actions.likeCount > 0) "点赞 ${actions.likeCount}" else "点赞"
        add(DockButton("点赞", InteractAction.LIKE, "♥", actions.liked, text))
    }
    if (actions?.canCollect == true) add(DockButton("收藏", InteractAction.COLLECT, "★", actions.collected))
    if (actions?.canFollow == true) add(DockButton("关注", InteractAction.FOLLOW, "+", actions.followed))
    add(DockButton(if (clean) "显示信息" else "清屏"))
}
