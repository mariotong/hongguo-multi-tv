package dev.margbug.mydouyin.tv.ui

import android.app.Application
import android.content.ComponentCallbacks2
import android.net.wifi.WifiManager
import android.os.SystemClock
import android.webkit.CookieManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import coil3.ImageLoader
import dev.margbug.mydouyin.tv.BuildConfig
import dev.margbug.mydouyin.tv.core.AuthStatus
import dev.margbug.mydouyin.tv.core.ChannelKind
import dev.margbug.mydouyin.tv.core.ChannelTab
import dev.margbug.mydouyin.tv.core.Comment
import dev.margbug.mydouyin.tv.core.CompanionPeer
import dev.margbug.mydouyin.tv.core.CompanionStatus
import dev.margbug.mydouyin.tv.core.CoreClient
import dev.margbug.mydouyin.tv.core.CoreEndpoint
import dev.margbug.mydouyin.tv.core.CoreEvent
import dev.margbug.mydouyin.tv.core.CoreException
import dev.margbug.mydouyin.tv.core.CoreRuntime
import dev.margbug.mydouyin.tv.core.CoreStart
import dev.margbug.mydouyin.tv.core.Detail
import dev.margbug.mydouyin.tv.core.DiskEntry
import dev.margbug.mydouyin.tv.core.DouyinLocalLoginRequiredException
import dev.margbug.mydouyin.tv.core.DouyinWebWriter
import dev.margbug.mydouyin.tv.core.ErrorAction
import dev.margbug.mydouyin.tv.core.ErrorDetail
import dev.margbug.mydouyin.tv.core.FeedPage
import dev.margbug.mydouyin.tv.core.InteractAction
import dev.margbug.mydouyin.tv.core.InteractRequest
import dev.margbug.mydouyin.tv.core.LiveGroup
import dev.margbug.mydouyin.tv.core.MediaCard
import dev.margbug.mydouyin.tv.core.Mode
import dev.margbug.mydouyin.tv.core.ModeInfo
import dev.margbug.mydouyin.tv.core.NativeReverseBridge
import dev.margbug.mydouyin.tv.core.ClientAuthStore
import dev.margbug.mydouyin.tv.core.ClientLog
import dev.margbug.mydouyin.tv.core.OpenApiConfig
import dev.margbug.mydouyin.tv.core.DramaTranslateMode
import dev.margbug.mydouyin.tv.core.OpenApiPrefs
import dev.margbug.mydouyin.tv.core.UiModePref
import dev.margbug.mydouyin.tv.core.PairRequest
import dev.margbug.mydouyin.tv.core.PlayActions
import dev.margbug.mydouyin.tv.core.PlayRequest
import dev.margbug.mydouyin.tv.core.PlaySession
import dev.margbug.mydouyin.tv.core.QrStart
import dev.margbug.mydouyin.tv.core.SearchResponse
import dev.margbug.mydouyin.tv.core.SuggestResponse
import dev.margbug.mydouyin.tv.core.ToastLevel
import dev.margbug.mydouyin.tv.core.TvSettings
import dev.margbug.mydouyin.tv.core.TvboxSources
import dev.margbug.mydouyin.tv.core.WebLoginSite
import dev.margbug.mydouyin.tv.core.episodeIndex
import dev.margbug.mydouyin.tv.image.CoverImages
import dev.margbug.mydouyin.tv.player.PlaybackController
import dev.margbug.mydouyin.tv.remote.Effect
import dev.margbug.mydouyin.tv.remote.KeyInput
import dev.margbug.mydouyin.tv.remote.KeyPhase
import dev.margbug.mydouyin.tv.remote.LongPhase
import dev.margbug.mydouyin.tv.remote.RemoteKey
import dev.margbug.mydouyin.tv.remote.ModalKind
import dev.margbug.mydouyin.tv.remote.OpenAction
import dev.margbug.mydouyin.tv.remote.RemoteMachine
import dev.margbug.mydouyin.tv.remote.RemoteState
import dev.margbug.mydouyin.tv.remote.ShortPhase
import dev.margbug.mydouyin.tv.remote.Transition
import dev.margbug.mydouyin.tv.remote.UiIntent
import dev.margbug.mydouyin.tv.remote.openActionFor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import java.io.File
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** A value fetched from the core. */
sealed interface Load<out T> {
    data object Loading : Load<Nothing>
    data class Ready<T>(val value: T) : Load<T>
    data class Failed(val error: ErrorDetail) : Load<Nothing>
}

val <T> Load<T>.valueOrNull: T? get() = (this as? Load.Ready)?.value

sealed interface CoreUi {
    data object Starting : CoreUi
    data object Ready : CoreUi
    data class Missing(val reason: String) : CoreUi
    data class Failed(val message: String) : CoreUi
}

/** Content panes reachable from the rail; a channel's own kind decides how [FEED] renders. */
enum class Page { FEED, SEARCH, HISTORY, SETTINGS, COMPANION }

data class FeedState(
    val load: Load<FeedPage> = Load.Loading,
    val filter: Map<String, String> = emptyMap(),
    val loadingMore: Boolean = false,
    val loadMoreError: String = "",
    val loadingShelves: Set<String> = emptySet(),
    val refreshError: String = "",
)

enum class SideDrawerTab(val label: String) {
    EPISODES("选集"),
    COMMENTS("评论"),
    INFO("信息"),
    SETTINGS("设置"),
}

data class PlayerReturnSnapshot(
    val request: PlayRequest,
    val positionSec: Int,
    val wasShortFeed: Boolean,
    val wasLive: Boolean,
    val origin: MediaCard?,
    val queue: ShortQueue?,
)

data class ActionMenu(val title: String, val actions: List<Pair<String, () -> Unit>>)

data class DetailUi(val card: MediaCard, val load: Load<Detail> = Load.Loading, val routeId: String = "", val group: Int = 0)

/**
 * The vertical feed being watched; [cards] grows as the feed pages in. [byDrama]: ↑/↓ step its
 * dramas, not a drama's episodes (红果's lists shown as a feed).
 */
data class ShortQueue(val cards: List<MediaCard>, val index: Int, val feedKey: String?, val byDrama: Boolean = false) {
    val current: MediaCard get() = cards[index]
}

/** Live channels the player can step through with CH+/CH- or the channel list. */
data class LiveList(val groups: List<Pair<String, List<MediaCard>>>, val index: Int) {
    val flat: List<MediaCard> get() = groups.flatMap { it.second }
}

enum class KeyboardLayout { T9, LETTERS }

data class SearchUi(
    val text: String = "",
    val t9Digits: String = "",
    val layout: KeyboardLayout = KeyboardLayout.T9,
    val suggest: SuggestResponse = SuggestResponse(),
    val results: Load<SearchResponse>? = null,
    val submitted: String = "",
)

data class LoginUi(val mode: Mode, val start: Load<QrStart> = Load.Loading, val message: String = "")

internal data class WebLoginUi(
    val site: WebLoginSite,
    val importing: Boolean = false,
    val error: String = "",
    val localOnly: Boolean = false,
    val pendingAction: (() -> Unit)? = null,
)

data class PairUi(val peer: CompanionPeer, val code: String = "", val busy: Boolean = false, val error: String = "")

data class ToastUi(val message: String, val level: ToastLevel, val id: Long)

data class DiskUi(val sourceId: String, val sourceName: String, val path: List<String> = listOf("/"), val entries: Load<List<DiskEntry>> = Load.Loading)

/** Error code of MyTV calls made before any subscription is added (HTTP 409). */
const val NEED_SOURCE = "need_source"

/** [AppViewModel.restoreFocusKey] value asking the page's first card to take focus once it exists. */
const val FOCUS_FIRST = "\u0000first"

private const val SETTINGS_KEY = "settings"

private const val LOG_UPLOAD_MS = 30_000L

class AppViewModel(app: Application) : AndroidViewModel(app) {
    var core by mutableStateOf<CoreUi>(CoreUi.Starting)
        private set
    var client: CoreClient? = null
        private set
    var imageLoader by mutableStateOf<ImageLoader?>(null)
        private set
    var remoteWebUrl by mutableStateOf("")
        private set
    private var bridge: NativeReverseBridge? = null
    private var localBridge: NativeReverseBridge? = null
    private var eventsJob: Job? = null
    private var localEventsJob: Job? = null

    // --- remote control ---
    var remote by mutableStateOf<RemoteState>(RemoteState.BrowseRail)
        private set
    private val _focus = MutableSharedFlow<Effect>(extraBufferCapacity = 8)
    /** [Effect.FocusRail] / [Effect.FocusContent] for the composition to act on. */
    val focusEffects: SharedFlow<Effect> = _focus
    private val _injectKeys = MutableSharedFlow<String>(extraBufferCapacity = 8)
    /** Phone-remote keys (`remote.key`) the activity replays as real key events. */
    val injectKeys: SharedFlow<String> = _injectKeys
    private val _exit = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val exitRequests: SharedFlow<Unit> = _exit
    private var lastBackAt = 0L

    // --- browsing ---
    val apiShortOnly: Boolean get() = BuildConfig.API_SHORT_ONLY

    var modes by mutableStateOf((if (apiShortOnly) listOf(Mode.PINEDRAMA) else Mode.entries).map { ModeInfo(it) })
        private set
    var mode by mutableStateOf(if (apiShortOnly) Mode.PINEDRAMA else Mode.HONGGUO)
        private set
    var openApiConfig by mutableStateOf(OpenApiPrefs.load(app))
        private set
    /** 红果's lists shown as a feed: entering one plays it, ↑/↓ stepping its dramas, as Douyin does. */
    var hongguoFeed by mutableStateOf(!apiShortOnly && OpenApiPrefs.loadHongguoFeed(app))
        private set
    var dramaTranslateMode by mutableStateOf(OpenApiPrefs.loadDramaTranslateMode(app))
        private set
    var uiModePref by mutableStateOf(OpenApiPrefs.loadUiMode(app))
        private set
    var openApiDialogVisible by mutableStateOf(false)
        private set
    var confirmLogoutMode by mutableStateOf<Mode?>(null)
        private set
    /** Actions offered for a card or source: on a TV, OK opens them, where a touch screen long-presses. */
    var actionMenu by mutableStateOf<ActionMenu?>(null)
        private set
    var isRemoteOpenApi by mutableStateOf(false)
        private set
    var channels by mutableStateOf<Load<List<ChannelTab>>>(Load.Loading)
        private set
    var channelId by mutableStateOf<String?>(null)
        private set
    var page by mutableStateOf(Page.FEED)
        private set
    val feeds = mutableStateMapOf<String, FeedState>()
    private val feedCache = FeedCache(app.filesDir)
    /** Feeds saved to [feedCache]: browsing channels, not the account's own lists (kept fresh). */
    private val cachedFeeds = HashSet<String>()
    /** Index of the card last focused (or played) per feed, saved with it. */
    private val feedFocus = HashMap<String, Int>()
    private val feedSaveJobs = HashMap<String, Job>()
    /** Feed pages and focus [saveFeedSoon] has yet to write. */
    private val unsavedFeeds = HashMap<String, Pair<FeedPage, Int>>()
    private val responses = ResponseCache(File(app.filesDir, "response-cache"))
    var hero by mutableStateOf<MediaCard?>(null)
        private set
    private var heroJob: Job? = null
    /**
     * Key of the card to refocus when it is composed again ([FOCUS_FIRST]: the first card of the
     * page, for a page that is still loading). Cleared by the card that takes focus or by any key.
     */
    var restoreFocusKey by mutableStateOf<String?>(null)
    var detail by mutableStateOf<DetailUi?>(null)
        private set

    // --- playback ---
    var settings by mutableStateOf(TvSettings())
        private set
    val playback = PlaybackController(
        app,
        viewModelScope,
        { client },
        { settings },
        onEnded = ::onPlaybackEnded,
        onNearEnd = { prefetchNext() },
        onAutoRetry = { req, posSec -> resolve(req, posSec, recovering = true) },
        onNotice = { msg -> showToast(msg) },
    )
    var shortQueue by mutableStateOf<ShortQueue?>(null)
        private set
    var liveList by mutableStateOf<LiveList?>(null)
        private set
    private var resolveJob: Job? = null
    private val prefetched = LinkedHashMap<String, PlaySession>()
    private val prefetchInFlight = HashSet<String>()
    var sideDrawerTab by mutableStateOf(SideDrawerTab.EPISODES)
        private set
    private var playerReturn by mutableStateOf<PlayerReturnSnapshot?>(null)
    val canReturnToPlayer: Boolean get() = playerReturn != null
    var comments by mutableStateOf<Load<List<Comment>>?>(null)
        private set
    var commentsCursor by mutableStateOf("")
        private set
    var commentsHasMore by mutableStateOf(false)
        private set
    var commentsTotal by mutableStateOf(0L)
        private set
    var commentsLoadingMore by mutableStateOf(false)
        private set
    private var commentsLoadedKey: String = ""

    // --- other panes ---
    var search by mutableStateOf(SearchUi())
        private set
    var history by mutableStateOf<Load<List<MediaCard>>>(Load.Loading)
        private set
    var auth by mutableStateOf(AuthStatus())
        private set
    var login by mutableStateOf<LoginUi?>(null)
        private set
    private var loginJob: Job? = null
    internal var webLogin by mutableStateOf<WebLoginUi?>(null)
        private set
    private val douyinWriter by lazy { DouyinWebWriter(getApplication()) }
    var companion by mutableStateOf(CompanionStatus())
        private set
    var peers by mutableStateOf<Load<List<CompanionPeer>>?>(null)
        private set
    var pairing by mutableStateOf<PairUi?>(null)
        private set
    var sources by mutableStateOf<Load<TvboxSources>>(Load.Loading)
        private set
    var disk by mutableStateOf<DiskUi?>(null)
        private set
    var liveGroups by mutableStateOf<Load<List<LiveGroup>>>(Load.Loading)
        private set
    var toast by mutableStateOf<ToastUi?>(null)
        private set

    init {
        startCore()
    }

    fun openOpenApiDialog() {
        openApiConfig = OpenApiPrefs.load(getApplication())
        openApiDialogVisible = true
    }

    fun closeOpenApiDialog() {
        openApiDialogVisible = false
        restoreFocusAfterOverlay()
    }

    fun saveOpenApiConfig(config: OpenApiConfig) {
        val app = getApplication<Application>()
        OpenApiPrefs.save(app, config)
        openApiConfig = OpenApiPrefs.load(app)
        openApiDialogVisible = false
        showToast("正在应用 OpenAPI 配置并重连…")
        startCore()
    }

    fun cycleUiMode() {
        val next = when (uiModePref) {
            UiModePref.AUTO -> UiModePref.TV
            UiModePref.TV -> UiModePref.TOUCH
            UiModePref.TOUCH -> UiModePref.AUTO
        }
        uiModePref = next
        OpenApiPrefs.saveUiMode(getApplication(), next)
        showToast(
            when (next) {
                UiModePref.AUTO -> "已切换为自动识别界面模式"
                UiModePref.TV -> "已切换为电视遥控器模式（方向键 + OK 操作）"
                UiModePref.TOUCH -> "已切换为触屏 / 平板模式"
            },
        )
    }

    fun uiModeLabel(systemIsTv: Boolean): String = when (uiModePref) {
        UiModePref.AUTO -> "自动（当前：${if (systemIsTv) "电视遥控器" else "触屏"}）"
        UiModePref.TV -> "强制电视遥控器"
        UiModePref.TOUCH -> "强制触屏 / 平板"
    }

    fun requestLogout(m: Mode) {
        confirmLogoutMode = m
    }

    fun cancelLogout() {
        confirmLogoutMode = null
        restoreFocusAfterOverlay()
    }

    fun showActions(title: String, actions: List<Pair<String, () -> Unit>>) {
        actionMenu = ActionMenu(title, actions)
    }

    fun closeActions() {
        actionMenu = null
        restoreFocusKey = lastFocusKey
        restoreFocusAfterOverlay()
    }

    fun confirmLogout() {
        val m = confirmLogoutMode ?: return
        confirmLogoutMode = null
        logout(m)
        restoreFocusAfterOverlay()
    }

    fun focusContent() {
        if (remote is RemoteState.Browse) {
            val fromRail = remote == RemoteState.BrowseRail
            remote = RemoteState.BrowseContent
            run(Effect.FocusContent)
            if (fromRail && hongguoFeed) playListAsFeed()
        }
    }

    fun showHongguoAsFeed(on: Boolean) {
        ClientLog.log("nav", "hongguo view", "feed" to on)
        hongguoFeed = on
        OpenApiPrefs.saveHongguoFeed(getApplication(), on)
        if (on) {
            playListAsFeed()
        } else if (shortQueue?.byDrama == true) {
            intent(UiIntent.ClosePlayer)
        }
    }

    /** Plays the open 红果 list as a feed from the drama last at, once its cards are in. */
    private fun playListAsFeed() {
        if (mode != Mode.HONGGUO || page != Page.FEED) return
        val key = feedKey(mode, channelId ?: return)
        val cards = feeds[key]?.load?.valueOrNull?.gridCards()?.takeIf { it.isNotEmpty() } ?: return
        openCard(cards[feedFocus[key]?.takeIf { it in cards.indices } ?: 0], cards, key)
    }

    private fun restoreFocusAfterOverlay() {
        when (remote) {
            RemoteState.BrowseRail -> _focus.tryEmit(Effect.FocusRail)
            RemoteState.BrowseContent -> _focus.tryEmit(Effect.FocusContent)
            else -> Unit
        }
    }

    fun isDirectLocalMode(m: Mode): Boolean = client?.isDirectLocal(m) == true

    fun startCore() {
        core = CoreUi.Starting
        viewModelScope.launch {
            val app = getApplication<Application>()
            openApiConfig = OpenApiPrefs.load(app)
            val localSettings = if (apiShortOnly) withContext(Dispatchers.IO) {
                responses.read(SETTINGS_KEY, TvSettings.serializer())
            } else null
            dropCachesOfAnotherCore(app, openApiConfig)
            logClient = if (apiShortOnly) null else logClientFor(openApiConfig, ClientAuthStore.clientId(app))
            logUploadJob?.cancel()
            logUploadJob = if (apiShortOnly) null else launch {
                while (true) {
                    uploadLogs()
                    delay(LOG_UPLOAD_MS)
                }
            }
            when (val r = CoreRuntime.start(app, NativeReverseBridge.currentProxy(app))) {
                is CoreStart.LibraryMissing -> {
                    ClientLog.log("core", "library missing", "reason" to r.reason)
                    isRemoteOpenApi = false
                    core = CoreUi.Missing(r.reason)
                }
                is CoreStart.Failed -> {
                    ClientLog.log("core", "start failed", "message" to r.message)
                    isRemoteOpenApi = false
                    core = CoreUi.Failed(r.message)
                }
                is CoreStart.Ready -> {
                    ClientLog.log("core", "ready", "remote" to r.endpoint.remoteOpenApi, "local" to (r.localEndpoint != null))
                    val localClient = r.localEndpoint?.let { CoreClient(it) }
                    val c = CoreClient(
                        endpoint = r.endpoint,
                        local = localClient,
                        clientId = ClientAuthStore.clientId(app),
                        clientAuthHeader = { ClientAuthStore.headerValue(app) },
                        onCredentialSaved = { mode, cred -> ClientAuthStore.save(app, mode, cred) },
                        onCredentialCleared = { mode -> ClientAuthStore.remove(app, mode) },
                        pineBaseUrl = openApiConfig.hongguoApiBase,
                        pineHistory = app.getSharedPreferences("pinedrama_history", android.content.Context.MODE_PRIVATE),
                        dramaTranslateMode = { dramaTranslateMode },
                    )
                    client = c
                    isRemoteOpenApi = r.endpoint.remoteOpenApi
                    imageLoader = CoverImages.loader(app, c)
                    remoteWebUrl = r.endpoint.remoteWebUrl
                    bridge?.stop()
                    bridge = if (!r.endpoint.remoteOpenApi) {
                        NativeReverseBridge(app, c, viewModelScope).also { it.start() }
                    } else {
                        null
                    }
                    localBridge?.stop()
                    localBridge = localClient?.let { NativeReverseBridge(app, it, viewModelScope).also { b -> b.start() } }
                    core = CoreUi.Ready
                    eventsJob?.cancel()
                    localEventsJob?.cancel()
                    if (apiShortOnly) {
                        settings = (localSettings ?: TvSettings()).copy(defaultMode = Mode.PINEDRAMA)
                        keepSettings(settings)
                        channels = Load.Loading
                        selectMode(Mode.PINEDRAMA)
                        refreshHistory()
                        return@launch
                    }
                    eventsJob = launch {
                        c.events(onConnected = {
                            if (!r.endpoint.remoteOpenApi) viewModelScope.launch { refreshCompanion() }
                        }).collect(::onEvent)
                    }
                    localEventsJob = localClient?.let { lc -> launch { lc.events().collect(::onEvent) } }
                    // Mode labels are not needed to pick the default mode: fetch them alongside settings
                    // instead of adding a round trip before the first channel/feed request.
                    launch { loadModes() }
                    // The settings kept from the last run pick the mode at once; the core's follow.
                    val kept = withContext(Dispatchers.IO) { responses.read(SETTINGS_KEY, TvSettings.serializer()) }
                    kept?.let { settings = it; selectMode(it.defaultMode) }
                    settings = runCatching { c.settings() }.getOrDefault(kept ?: TvSettings())
                    keepSettings(settings)
                    localClient?.let { lc -> launch { runCatching { lc.saveSettings(settings) } } }
                    if (settings.defaultMode != kept?.defaultMode) selectMode(settings.defaultMode)
                    refreshHistory()
                    if (!r.endpoint.remoteOpenApi && remoteWebUrl.isEmpty()) {
                        launch { runCatching { c.health() }.onSuccess { if (it.remoteWebUrl.isNotEmpty()) remoteWebUrl = it.remoteWebUrl } }
                    }
                }
            }
        }
    }

    fun coverUrl(card: MediaCard): String {
        val c = client ?: return card.cover
        return if (card.cover.isBlank()) "" else c.imageUrl(card.cover, card.source)
    }

    fun sessionCoverUrl(s: PlaySession): String {
        val c = client ?: return s.cover
        return if (s.cover.isBlank()) "" else c.imageUrl(s.cover, s.source)
    }

    // ---------------------------------------------------------------- remote control

    /** Bumped by every key while a player is up, so its chrome can show and auto-hide. */
    var playerKeyTick by mutableIntStateOf(0)
        private set

    /** Accumulated ←/→ tap seek (seconds) waiting for a brief pause or OK before seeking ExoPlayer once. */
    var pendingTapSeekSec by mutableIntStateOf(0)
        private set
    private var seekCommitJob: Job? = null

    private fun queueSeek(seconds: Int) {
        if (seconds == 0) return
        pendingTapSeekSec += seconds
        seekCommitJob?.cancel()
        val delayMs = if (abs(seconds) > RemoteMachine.SEEK_STEP_SEC && abs(pendingTapSeekSec) == abs(seconds)) 160L else 420L
        seekCommitJob = viewModelScope.launch {
            delay(delayMs)
            flushPendingSeek()
        }
    }

    private fun flushPendingSeek() {
        seekCommitJob?.cancel()
        seekCommitJob = null
        val delta = pendingTapSeekSec
        pendingTapSeekSec = 0
        if (delta != 0) playback.seekBy(delta)
    }

    private fun clearPendingSeek() {
        seekCommitJob?.cancel()
        seekCommitJob = null
        pendingTapSeekSec = 0
    }

    /** Feeds one key into the state machine; false hands it to Compose focus. */
    fun onKey(input: KeyInput): Boolean {
        if (restoreFocusKey == FOCUS_FIRST) restoreFocusKey = null
        if (confirmLogoutMode != null) {
            if (input.key == RemoteKey.BACK && input.phase == KeyPhase.DOWN) {
                cancelLogout()
                return true
            }
            return false
        }
        if (openApiDialogVisible) {
            if (input.key == RemoteKey.BACK && input.phase == KeyPhase.DOWN) {
                closeOpenApiDialog()
                return true
            }
            return false
        }
        if (actionMenu != null) {
            if (input.key == RemoteKey.BACK && input.phase == KeyPhase.DOWN) {
                closeActions()
                return true
            }
            return false
        }
        if (apiShortOnly && input.key == RemoteKey.MENU && remote is RemoteState.Browse) {
            if (input.phase == KeyPhase.DOWN) showPage(Page.SETTINGS)
            return true
        }
        if (input.key == RemoteKey.BACK && input.phase == KeyPhase.DOWN && remote == RemoteState.DetailSheet && playerReturn != null) {
            returnFromDetailToPlayer()
            return true
        }
        if (input.key == RemoteKey.BACK && input.phase == KeyPhase.DOWN && remote == RemoteState.BrowseContent && backInsidePage()) return true
        if (remote is RemoteState.LongPlayer || remote is RemoteState.ShortFeed) {
            playerKeyTick++
            val inPlayingPhase = (remote as? RemoteState.LongPlayer)?.phase == LongPhase.Playing ||
                (remote as? RemoteState.ShortFeed)?.phase == ShortPhase.FEED_PLAYING
            if (pendingTapSeekSec != 0 && inPlayingPhase && input.phase == KeyPhase.DOWN) {
                when (input.key) {
                    RemoteKey.OK -> { flushPendingSeek(); return true }
                    RemoteKey.BACK -> { clearPendingSeek(); return true }
                    else -> Unit
                }
            }
        }
        return apply(RemoteMachine.onKey(remote, input))
    }

    /** Back inside a pane with its own depth (disk folders, the pairing pad) steps back there first. */
    private fun backInsidePage(): Boolean = when {
        page == Page.FEED && mode == Mode.PINEDRAMA && !feeds[feedKey(mode, channelId.orEmpty())]?.filter?.get("category").isNullOrBlank() -> {
            setFilter("category", "")
            true
        }
        page == Page.COMPANION && pairing != null -> { cancelPairing(); true }
        page == Page.FEED && currentChannel()?.kind == ChannelKind.DISK && disk != null -> diskUp()
        else -> false
    }

    /** Number keys on remotes that have them: the pairing code, else the T9 keyboard. */
    fun onDigit(digit: String): Boolean = when {
        page == Page.COMPANION && pairing != null -> { pairDigit(digit); true }
        page == Page.SEARCH && remote == RemoteState.BrowseContent -> { typeKey(digit); true }
        else -> false
    }

    fun intent(intent: UiIntent) {
        if (apiShortOnly && intent == UiIntent.OpenModePicker) return
        apply(RemoteMachine.onIntent(remote, intent))
    }

    private fun apply(t: Transition): Boolean {
        val prev = remote
        remote = t.state
        if (prev != t.state || t.effects.isNotEmpty()) {
            ClientLog.log("remote", "${prev.toString().take(160)} -> ${t.state.toString().take(160)}", "effects" to t.effects.joinToString().ifEmpty { null })
        }
        if (prev == RemoteState.BrowseRail && t.state == RemoteState.BrowseContent && hongguoFeed) {
            t.effects.forEach(::run)
            playListAsFeed()
            return t.consumed
        }
        if (t.state is RemoteState.ShortFeed && t.state.phase == ShortPhase.SIDE_DRAWER &&
            (prev !is RemoteState.ShortFeed || prev.phase != ShortPhase.SIDE_DRAWER)
        ) {
            val s = playback.session
            if (s != null) {
                if (sideDrawerTab == SideDrawerTab.EPISODES && s.episodes.size <= 1) {
                    sideDrawerTab = SideDrawerTab.COMMENTS
                }
                if (sideDrawerTab == SideDrawerTab.COMMENTS) loadComments()
            }
        }
        if (t.effects.isEmpty()) {
            val cancelledLong = prev is RemoteState.LongPlayer && prev.phase is LongPhase.SeekPreview &&
                (t.state as? RemoteState.LongPlayer)?.phase == LongPhase.Playing
            val cancelledShort = prev is RemoteState.ShortFeed && prev.phase == ShortPhase.SEEK_PREVIEW &&
                (t.state as? RemoteState.ShortFeed)?.phase == ShortPhase.FEED_PLAYING
            if (cancelledLong || cancelledShort) clearPendingSeek()
        }
        t.effects.forEach(::run)
        return t.consumed
    }

    private fun run(effect: Effect) {
        when (effect) {
            Effect.FocusRail -> _focus.tryEmit(effect)
            Effect.FocusContent -> {
                if (restoreFocusKey == null) restoreFocusKey = channelId?.takeIf { page == Page.FEED }?.let { feedFocusKey(feedKey(mode, it)) } ?: FOCUS_FIRST
                _focus.tryEmit(effect)
            }
            Effect.RequestExit -> {
                val now = SystemClock.uptimeMillis()
                if (now - lastBackAt < 2_000) _exit.tryEmit(Unit) else showToast("再按一次返回键退出")
                lastBackAt = now
            }
            Effect.ClosePlayer -> {
                clearPendingSeek()
                resolveJob?.cancel()
                playback.close()
                // Back on the card the short feed was stepped to.
                shortQueue?.feedKey?.let(::feedFocusKey)?.let { restoreFocusKey = it }
                shortQueue = null
                liveList = null
                resetComments()
                prefetched.clear()
                prefetchInFlight.clear()
            }
            Effect.TogglePlayPause -> {
                flushPendingSeek()
                if (playback.error != null) retryPlayback() else playback.togglePlayPause()
            }
            is Effect.SetPlaying -> {
                flushPendingSeek()
                playback.playWhenReady(effect.playing)
            }
            is Effect.SeekBy -> queueSeek(effect.seconds)
            is Effect.FeedStep -> { clearPendingSeek(); shortStep(effect.delta) }
            is Effect.EpisodeStep -> { clearPendingSeek(); episodeStep(effect.delta) }
            is Effect.ChannelStep -> { clearPendingSeek(); liveStep(effect.delta) }
        }
    }

    // ---------------------------------------------------------------- events

    private fun onEvent(event: CoreEvent) {
        when (event) {
            is CoreEvent.RemoteSearch -> {
                leaveOverlays()
                showPage(Page.SEARCH)
                submitSearch(event.query)
                _focus.tryEmit(Effect.FocusContent)
            }
            is CoreEvent.RemoteOpen -> {
                leaveOverlays()
                openCard(MediaCard(source = event.source, id = event.id, extra = buildJsonObject { if (event.url.isNotEmpty()) put("url", event.url) }))
            }
            is CoreEvent.SourceAdded -> {
                showToast("手机已添加片源：${event.name.ifEmpty { event.kind }}")
                refreshSources()
                feeds.keys.filter { it.startsWith("${Mode.TVBOX.id}/") }.forEach(feeds::remove)
                if (mode == Mode.TVBOX) loadChannels(Mode.TVBOX)
            }
            is CoreEvent.ProxyUpdated -> showToast(if (event.proxyUrl.isEmpty()) "已关闭代理" else "代理已更新：${event.proxyUrl}")
            is CoreEvent.RemoteKeyPressed -> _injectKeys.tryEmit(event.key)
            is CoreEvent.Handoff -> {
                leaveOverlays()
                showToast("已从电脑接力：${event.card.title}")
                // `episode` here is the 0-based index (internal/companion Handoff); the card's is 1-based.
                val req = PlayRequest(event.card.source, event.card.id, episodeIndex = event.episode, extra = event.card.extra)
                playOrigin = event.card
                play(req, live = event.card.isLive, startAtSec = event.positionSec)
            }
            is CoreEvent.CompanionChanged -> companion = companion.copy(paired = event.paired, online = event.online, peerName = event.peerName)
            is CoreEvent.AuthUpdated -> {
                if (!event.credential.isNullOrBlank() && !isDirectLocalMode(event.mode)) {
                    ClientAuthStore.save(getApplication(), event.mode, event.credential)
                }
                modes = modes.map { if (it.id == event.mode) it.copy(signedIn = event.signedIn, needsLogin = !event.signedIn && it.needsLogin) else it }
                if (event.signedIn) showToast("${event.mode.fallbackLabel} 已登录 ${event.account}")
                if (login?.mode == event.mode && event.signedIn) closeLogin()
                viewModelScope.launch { refreshAuth() }
                invalidateMode(event.mode)
            }
            is CoreEvent.Toast -> showToast(event.message, event.level)
            is CoreEvent.Unknown -> Unit
        }
    }

    /** A phone action takes over the screen: drop players, details and modals first. */
    /** MyTV has no subscription yet (`need_source`): go to its source manager, or the phone remote. */
    fun openSources() {
        leaveOverlays()
        val tab = channels.valueOrNull?.firstOrNull { it.kind == ChannelKind.SOURCES }
        if (mode == Mode.TVBOX && tab != null) {
            selectChannel(tab)
            run(Effect.FocusContent)
        } else {
            openPhoneRemote()
        }
    }

    private fun leaveOverlays() {
        when (remote) {
            is RemoteState.LongPlayer, is RemoteState.ShortFeed -> intent(UiIntent.ClosePlayer)
            else -> Unit
        }
        if (remote is RemoteState.Modal) intent(UiIntent.CloseModal)
        closeWebLogin()
        openApiDialogVisible = false
        confirmLogoutMode = null
        if (remote == RemoteState.DetailSheet || remote is RemoteState.ModePicker || remote is RemoteState.Browse) remote = RemoteState.BrowseContent
    }

    fun showToast(message: String, level: ToastLevel = ToastLevel.INFO) {
        ClientLog.log("toast", message, "level" to level)
        val t = ToastUi(message, level, SystemClock.uptimeMillis())
        toast = t
        viewModelScope.launch {
            delay(3_000)
            if (toast?.id == t.id) toast = null
        }
    }

    private fun showError(e: Throwable) {
        val detail = (e as? CoreException)?.detail
        val hint = when (detail?.action) {
            ErrorAction.LOGIN -> "（到 设置 → 账号 扫码登录）"
            ErrorAction.PROXY -> "（需要代理：手机扫码助手里填写）"
            ErrorAction.COMPANION -> "（需要桌面伴侣在线）"
            else -> if (detail?.code == NEED_SOURCE) "（MyTV → 片源，或用手机扫码助手粘贴订阅）" else ""
        }
        showToast((detail?.message ?: e.message ?: "出错了") + hint, ToastLevel.ERROR)
    }

    private fun errorOf(e: Throwable): ErrorDetail =
        (e as? CoreException)?.detail ?: ErrorDetail(code = "io", message = e.message ?: "网络错误", action = ErrorAction.RETRY)

    // ---------------------------------------------------------------- modes & feeds

    private suspend fun loadModes() {
        val c = client ?: return
        cachedThenFresh("modes", ListSerializer(ModeInfo.serializer()), { list -> if (list.isNotEmpty()) modes = list }) { c.modes() }
    }

    /**
     * Shows [key]'s response kept on disk, if any, then [fetch]es it afresh, and shows and keeps
     * that when it differs. Fails only when the fetch did and nothing was kept to show.
     */
    private suspend fun <T> cachedThenFresh(key: String, serializer: KSerializer<T>, show: (T) -> Unit, fetch: suspend () -> T): Result<T> {
        val kept = withContext(Dispatchers.IO) { responses.read(key, serializer) }
        kept?.let(show)
        return runCatching { fetch() }.fold(
            { fresh ->
                if (fresh != kept) {
                    show(fresh)
                    withContext(Dispatchers.IO) { responses.write(key, serializer, fresh) }
                }
                Result.success(fresh)
            },
            { if (kept != null) Result.success(kept) else Result.failure(it) },
        )
    }

    /** Keeps [s] for the next start, without the OpenAPI key. */
    private fun keepSettings(s: TvSettings) {
        viewModelScope.launch(Dispatchers.IO) { responses.write(SETTINGS_KEY, TvSettings.serializer(), s.copy(hongguoApiKey = null)) }
    }

    fun modeInfo(m: Mode = mode): ModeInfo = modes.firstOrNull { it.id == m } ?: ModeInfo(m)

    fun selectMode(m: Mode) {
        if (apiShortOnly && m != Mode.PINEDRAMA) return
        ClientLog.log("nav", "mode", "mode" to m)
        if (m != mode || channels !is Load.Ready) {
            mode = m
            hero = null
            channelId = null
            loadChannels(m)
        }
        page = Page.FEED
    }

    private fun loadChannels(m: Mode) {
        val c = client ?: return
        channels = Load.Loading
        viewModelScope.launch {
            val show = { list: List<ChannelTab> ->
                if (mode == m) {
                    channels = Load.Ready(list)
                    if (channelId == null || list.none { it.id == channelId }) list.firstOrNull()?.let { selectChannel(it) }
                }
            }
            cachedThenFresh("channels/${m.id}", ListSerializer(ChannelTab.serializer()), show) { c.channels(m) }
                .onFailure { if (mode == m) channels = Load.Failed(errorOf(it)) }
        }
    }

    fun currentChannel(): ChannelTab? = channels.valueOrNull?.firstOrNull { it.id == channelId }

    fun selectChannel(tab: ChannelTab) {
        ClientLog.log("nav", "channel", "mode" to mode, "channel" to tab.id)
        channelId = tab.id
        page = Page.FEED
        hero = null
        when (tab.kind) {
            ChannelKind.SOURCES -> refreshSources()
            ChannelKind.DISK -> refreshSources()
            ChannelKind.LIVE -> if (mode == Mode.TVBOX) refreshLiveGroups() else ensureFeed(mode, tab.id)
            else -> ensureFeed(mode, tab.id, cacheable = (tab.kind == ChannelKind.GRID || tab.kind == ChannelKind.SHORT_FEED) &&
                mode != Mode.PINEDRAMA)
        }
    }

    fun showPage(p: Page) {
        ClientLog.log("nav", "page", "page" to p)
        page = p
        when (p) {
            Page.HISTORY -> refreshHistory()
            Page.SETTINGS -> if (!apiShortOnly) viewModelScope.launch { refreshAuth() } else Unit
            Page.COMPANION -> viewModelScope.launch { refreshCompanion() }
            Page.SEARCH -> {
                if (mode == Mode.PINEDRAMA && search.layout == KeyboardLayout.T9) {
                    search = search.copy(layout = KeyboardLayout.LETTERS, t9Digits = "")
                }
                loadSuggest()
            }
            Page.FEED -> Unit
        }
    }

    fun toggleDramaTranslate() {
        val next = dramaTranslateMode.next()
        dramaTranslateMode = next
        OpenApiPrefs.saveDramaTranslateMode(getApplication(), next)
        feeds.keys.filter { it.startsWith("${Mode.PINEDRAMA.id}/") }.forEach { feeds.remove(it) }
        val toast = when (next) {
            DramaTranslateMode.BILINGUAL -> "已切换为中英双语显示"
            DramaTranslateMode.ZH -> "已切换为仅中文翻译"
            DramaTranslateMode.OFF -> "已切换为海外短剧原文"
        }
        showToast(toast)
        if (mode == Mode.PINEDRAMA) {
            if (page == Page.SEARCH && search.submitted.isNotBlank()) {
                submitSearch(search.submitted)
            } else {
                val filter = channelId?.let { feeds[feedKey(Mode.PINEDRAMA, it)]?.filter }.orEmpty()
                channelId?.let { loadFeed(Mode.PINEDRAMA, it, filter) }
            }
        }
    }

    fun feedKey(m: Mode, channel: String) = "${m.id}/$channel"

    private fun ensureFeed(m: Mode, channel: String, cacheable: Boolean = false) {
        val key = feedKey(m, channel)
        if (cacheable) cachedFeeds += key
        val st = feeds[key]
        if (st == null && cacheable) {
            restoreFeed(m, channel)
            return
        }
        if (st == null || st.load is Load.Failed) loadFeed(m, channel, st?.filter ?: emptyMap())
    }

    /** Shows the feed saved on disk, at the card last focused, else loads it from the top. */
    private fun restoreFeed(m: Mode, channel: String) {
        val key = feedKey(m, channel)
        val pending = FeedState(Load.Loading)
        feeds[key] = pending
        viewModelScope.launch {
            val hit = withContext(Dispatchers.IO) { feedCache.read(key) }
            if (feeds[key] !== pending) return@launch
            val items = hit?.page?.gridCards().orEmpty()
            if (hit == null || items.isEmpty()) {
                feeds.remove(key)
                loadFeed(m, channel, emptyMap())
                return@launch
            }
            feedFocus[key] = hit.focusIndex.coerceIn(0, items.lastIndex)
            feeds[key] = FeedState(Load.Ready(hit.page))
            if (mode == m && channelId == channel) restoreFocusKey = feedFocusKey(key)
        }
    }

    /** Focus key of the grid card [key]'s feed was last at, if it has one. */
    private fun feedFocusKey(key: String): String? {
        val items = feeds[key]?.load?.valueOrNull?.gridCards() ?: return null
        val i = feedFocus[key]?.takeIf { it in items.indices } ?: return null
        return "$key/grid/${items[i].id}/$i"
    }

    /** Index of the card [key]'s feed was last at, among its [FeedPage.gridCards]. */
    fun feedFocusIndex(key: String): Int? = feedFocus[key]

    /** Saves [key]'s feed and focus to disk a moment after the last change. */
    private fun saveFeedSoon(key: String) {
        if (key !in cachedFeeds) return
        val st = feeds[key] ?: return
        if (st.filter.isNotEmpty()) return
        val page = st.load.valueOrNull ?: return
        unsavedFeeds[key] = page to (feedFocus[key] ?: 0)
        feedSaveJobs[key]?.cancel()
        feedSaveJobs[key] = viewModelScope.launch {
            delay(1500)
            val (p, focus) = unsavedFeeds.remove(key) ?: return@launch
            withContext(Dispatchers.IO) { feedCache.write(key, p, focus) }
        }
    }

    fun reloadFeed() {
        val ch = channelId ?: return
        loadFeed(mode, ch, feeds[feedKey(mode, ch)]?.filter ?: emptyMap())
    }

    /** Drops what is kept of the open feed (cards, place, last response) and loads it from the top. */
    fun refreshFeed() {
        val m = mode
        val ch = channelId ?: return
        val key = feedKey(m, ch)
        val current = feeds[key]
        if (m == Mode.PINEDRAMA && current?.load is Load.Ready) {
            val c = client ?: return
            if (current.loadingMore) return
            val pending = current.copy(loadingMore = true, refreshError = "")
            feeds[key] = pending
            viewModelScope.launch {
                val result = runCatching { c.feed(m, ch, filter = current.filter) }
                if (feeds[key] !== pending) return@launch
                feeds[key] = result.fold(
                    onSuccess = { FeedState(Load.Ready(it), current.filter) },
                    onFailure = { current.copy(refreshError = errorOf(it).message) },
                )
                if (result.isSuccess) {
                    feedFocus[key] = 0
                    saveFeedSoon(key)
                }
            }
            return
        }
        val filter = feeds[key]?.filter ?: emptyMap()
        ClientLog.log("nav", "refresh feed", "feed" to key)
        feedSaveJobs.remove(key)?.cancel()
        unsavedFeeds.remove(key)
        feedFocus.remove(key)
        feeds.remove(key)
        // The button goes with the old cards; focus lands on the first new one.
        restoreFocusKey = FOCUS_FIRST
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                feedCache.remove(key)
                responses.remove("feed/$key")
            }
            loadFeed(m, ch, filter)
        }
    }

    fun setFilter(key: String, value: String) {
        val ch = channelId ?: return
        val old = feeds[feedKey(mode, ch)]?.filter ?: emptyMap()
        if (mode == Mode.PINEDRAMA && old[key] == value) return
        val next = when {
            mode == Mode.PINEDRAMA && key == "studio" -> mapOf("studio" to value)
            mode == Mode.PINEDRAMA && key == "lang" -> old - "category" + (key to value)
            mode == Mode.TVBOX && key == "site" -> mapOf("site" to value)
            mode == Mode.TVBOX && key == "type" -> buildMap {
                old["site"]?.takeIf { it.isNotEmpty() }?.let { put("site", it) }
                put("type", value)
            }
            else -> old + (key to value)
        }
        loadFeed(mode, ch, next)
    }

    private fun loadFeed(m: Mode, channel: String, filter: Map<String, String>) {
        val c = client ?: return
        val key = feedKey(m, channel)
        val pending = FeedState(Load.Loading, filter)
        if (feeds[key] == pending) return
        feeds[key] = pending
        viewModelScope.launch {
            var shown = pending
            val show = { p: FeedPage ->
                if (feeds[key] === shown) {
                    shown = FeedState(Load.Ready(p), filter)
                    feeds[key] = shown
                    feedFocus[key] = 0
                    if (m == Mode.PINEDRAMA && mode == m && channelId == channel &&
                        !filter["category"].isNullOrBlank() && p.items.isNotEmpty()
                    ) restoreFocusKey = FOCUS_FIRST
                    saveFeedSoon(key)
                }
            }
            val fetch = suspend { c.feed(m, channel, "", filter) }
            // Feeds not kept with their place (account lists) show their last first page meanwhile.
            val r = if (filter.isEmpty() && key !in cachedFeeds) {
                cachedThenFresh("feed/$key", FeedPage.serializer(), show, fetch)
            } else {
                runCatching { fetch() }.onSuccess(show)
            }
            r.onFailure { if (feeds[key] === pending) feeds[key] = FeedState(Load.Failed(errorOf(it)), filter) }
        }
    }

    /** Appends the next page for a grid or short feed, if its current request still owns the feed. */
    fun loadMore(m: Mode, channel: String, advanceShortWhenReady: Boolean = false) {
        val c = client ?: return
        val key = feedKey(m, channel)
        val st = feeds[key] ?: return
        val pageNow = st.load.valueOrNull ?: return
        if (!pageNow.hasMore || st.loadingMore) return
        val pending = st.copy(loadingMore = true, loadMoreError = "")
        feeds[key] = pending
        viewModelScope.launch {
            val res = runCatching { c.feed(m, channel, pageNow.nextCursor, st.filter) }
                .recoverCatching { e ->
                    val code = (e as? CoreException)?.detail?.code
                    if (code == "cursor_expired" && (channel == "recommend" || channel == "foryou" || channel.isEmpty())) {
                        c.feed(m, channel, "", st.filter)
                    } else {
                        throw e
                    }
                }
            if (feeds[key] !== pending) return@launch
            res.onSuccess { next ->
                val latest = feeds[key] ?: return@launch
                val curPage = latest.load.valueOrNull ?: pageNow
                val seenItems = curPage.items.asSequence().map { it.id }.toHashSet()
                val freshItems = next.items.filter { seenItems.add(it.id) }
                val seenShelves = curPage.shelves.asSequence().map { it.id }.toHashSet()
                val freshShelves = next.shelves.filter { it.items.isNotEmpty() && seenShelves.add(it.id) }
                val merged = curPage.copy(
                    shelves = curPage.shelves + freshShelves,
                    items = curPage.items + freshItems,
                    nextCursor = next.nextCursor,
                    hasMore = next.hasMore,
                    stale = curPage.stale || next.stale,
                )
                feeds[key] = latest.copy(load = Load.Ready(merged), loadingMore = false, loadMoreError = "")
                saveFeedSoon(key)
                shortQueue?.let { q ->
                    if (q.feedKey == key && freshItems.isNotEmpty()) {
                        val updated = q.copy(cards = q.cards + freshItems)
                        shortQueue = updated
                        if (advanceShortWhenReady && remote is RemoteState.ShortFeed && updated.index == q.cards.lastIndex) {
                            shortQueue = updated.copy(index = updated.index + 1)
                            playShortCurrent()
                        }
                    }
                }
            }.onFailure { e ->
                val latest = feeds[key] ?: return@launch
                val err = errorOf(e).message.ifEmpty { "网络异常" }
                feeds[key] = latest.copy(loadingMore = false, loadMoreError = err)
                if (advanceShortWhenReady) showToast("加载更多失败：$err", ToastLevel.WARN)
            }
        }
    }

    /** Appends the next horizontal page of one shelf (Hongguo favorites/history, MyTV discover, YouTube library). */
    fun loadMoreShelf(m: Mode, channel: String, shelfId: String) {
        val c = client ?: return
        val key = feedKey(m, channel)
        val st = feeds[key] ?: return
        val pageNow = st.load.valueOrNull ?: return
        val shelf = pageNow.shelves.firstOrNull { it.id == shelfId } ?: return
        if (!shelf.hasMore || shelf.cursor.isEmpty() || shelfId in st.loadingShelves) return
        feeds[key] = st.copy(loadingShelves = st.loadingShelves + shelfId)
        val filterAtStart = st.filter
        viewModelScope.launch {
            val res = runCatching { c.feed(m, channel, shelf.cursor, filterAtStart) }
            val latest = feeds[key] ?: return@launch
            if (latest.filter != filterAtStart) return@launch
            val curPage = latest.load.valueOrNull ?: return@launch
            res.onSuccess { next ->
                val incoming = next.items.ifEmpty { next.shelves.firstOrNull { it.id == shelfId }?.items.orEmpty() }
                val updatedShelves = curPage.shelves.map { sh ->
                    if (sh.id != shelfId) sh
                    else {
                        val seen = sh.items.asSequence().map { it.id }.toHashSet()
                        val fresh = incoming.filter { seen.add(it.id) }
                        sh.copy(
                            items = sh.items + fresh,
                            hasMore = next.hasMore && next.nextCursor.isNotEmpty(),
                            cursor = next.nextCursor,
                        )
                    }
                }
                feeds[key] = latest.copy(
                    load = Load.Ready(curPage.copy(shelves = updatedShelves)),
                    loadingShelves = latest.loadingShelves - shelfId,
                )
            }.onFailure {
                feeds[key] = latest.copy(loadingShelves = latest.loadingShelves - shelfId)
            }
        }
    }

    private fun invalidateMode(m: Mode) {
        val prefix = "${m.id}/"
        feeds.keys.filter { it.startsWith(prefix) }.forEach(feeds::remove)
        // What is kept on disk belongs to the account or source being replaced.
        feedSaveJobs.filterKeys { it.startsWith(prefix) }.values.forEach { it.cancel() }
        unsavedFeeds.keys.removeAll { it.startsWith(prefix) }
        feedCache.removeAll(prefix)
        responses.removeAll("feed/$prefix")
        responses.removeAll("channels/$prefix")
        if (m == mode && page == Page.FEED) channelId?.let { ensureFeed(m, it) }
    }

    /** Card focus drives the hero header after 400 ms so fast scrolling never flickers it. */
    fun onCardFocused(card: MediaCard, focusKey: String) {
        restoreFocusKey = null
        lastFocusKey = focusKey
        noteFeedFocus(focusKey)
        heroJob?.cancel()
        heroJob = viewModelScope.launch {
            delay(dev.margbug.mydouyin.tv.ui.theme.TvDims.HERO_DEBOUNCE_MS)
            hero = card
        }
    }

    private var lastFocusKey: String? = null

    /** Records a grid card's index ("<feed>/grid/<id>/<i>") as where its feed reopens. */
    private fun noteFeedFocus(focusKey: String) {
        val at = focusKey.indexOf("/grid/")
        if (at < 0) return
        val key = focusKey.substring(0, at)
        val i = focusKey.substringAfterLast('/').toIntOrNull() ?: return
        if (feedFocus[key] == i) return
        feedFocus[key] = i
        saveFeedSoon(key)
    }

    // ---------------------------------------------------------------- opening things

    /** OK on a card. [list] is its row/grid, used as the vertical feed or live channel list. */
    fun openCard(card: MediaCard, list: List<MediaCard> = listOf(card), feedKey: String? = null) {
        ClientLog.log("nav", "open", "source" to card.source, "id" to card.id, "title" to card.title, "action" to openActionFor(card))
        restoreFocusKey = lastFocusKey
        when (openActionFor(card)) {
            OpenAction.DETAIL -> openDetail(card)
            OpenAction.LONG_PLAYER -> {
                playOrigin = card
                play(requestFor(card), live = false)
            }
            OpenAction.LIVE_PLAYER -> {
                val lives = list.filter { it.isLive }.ifEmpty { listOf(card) }
                liveList = LiveList(listOf("" to lives), lives.indexOf(card).coerceAtLeast(0))
                playOrigin = card
                play(requestFor(card), live = true)
            }
            OpenAction.SHORT_FEED -> {
                val cards = list.ifEmpty { listOf(card) }
                val idx = cards.indexOf(card).coerceAtLeast(0)
                shortQueue = ShortQueue(cards, idx, feedKey, byDrama = feedKey != null && card.source == Mode.HONGGUO && hongguoFeed)
                intent(UiIntent.PlayShort)
                playShortCurrent()
                if (feedKey != null && idx >= cards.size - 3) {
                    val (m, ch) = feedKey.split('/', limit = 2)
                    Mode.fromId(m)?.let { loadMore(it, ch) }
                }
            }
        }
    }

    private fun requestFor(card: MediaCard, autoResume: Boolean = false): PlayRequest {
        val extra = if (autoResume && card.source == Mode.HONGGUO && card.episode == 0) {
            JsonObject(card.extra + ("autoResume" to JsonPrimitive(true)))
        } else {
            card.extra
        }
        return PlayRequest(card.source, card.id, episodeIndex = card.episodeIndex, extra = extra)
    }

    private fun stripAutoResume(extra: JsonObject): JsonObject =
        if ("autoResume" in extra) JsonObject(extra - "autoResume") else extra

    /** The card behind what is playing, for progress reports (hub history). */
    private var playOrigin: MediaCard? = null

    fun openDetail(card: MediaCard) {
        playerReturn = null
        loadDetailPage(card)
    }

    /** Jumps from inside the player to the full series detail/info page; Back resumes right back. */
    private fun playerCard(s: PlaySession): MediaCard =
        playOrigin?.takeIf { it.source == s.source && it.id == s.id } ?: MediaCard(
            source = s.source,
            id = s.id,
            title = s.title,
            subtitle = s.subtitle,
            author = s.author,
            cover = s.cover,
            badge = s.badge,
            score = s.score,
            totalEpisodes = s.episodes.size,
            isVertical = s.isVertical,
        )

    /** The playing title's full detail for the player's info tab, keyed by "source:id". */
    var playerInfo by mutableStateOf<Pair<String, Load<Detail>>?>(null)
        private set

    /** Loads [playerInfo] for [s] once per title, so the info tab shows it in place. */
    fun loadPlayerInfo(s: PlaySession) {
        val key = "${s.source.id}:${s.id}"
        val cur = playerInfo
        if (cur != null && cur.first == key && cur.second !is Load.Failed) return
        val c = client ?: return
        val card = playerCard(s)
        playerInfo = key to Load.Loading
        viewModelScope.launch {
            cachedThenFresh(detailKey(card), Detail.serializer(), { if (playerInfo?.first == key) playerInfo = key to Load.Ready(it) }) { c.detail(card) }
                .onFailure { if (playerInfo?.first == key) playerInfo = key to Load.Failed(errorOf(it)) }
        }
    }

    /** The card the playing title was opened from, whose cover the image cache already holds. */
    fun playerFeedCard(s: PlaySession): MediaCard? =
        (shortQueue?.current ?: playOrigin)?.takeIf { it.source == s.source && it.id == s.id && it.cover.isNotBlank() }

    fun openDetailFromPlayer() {
        val s = playback.session ?: return
        val r = playback.request ?: return
        val posSec = (playback.positionMs() / 1000L).toInt().coerceAtLeast(0)
        val wasShort = remote is RemoteState.ShortFeed
        val wasLive = (remote as? RemoteState.LongPlayer)?.live == true
        val card = playerCard(s)
        playerReturn = PlayerReturnSnapshot(
            request = r.copy(episodeIndex = s.currentEpisodeIndex, episodeId = s.episodes.firstOrNull { it.index == s.currentEpisodeIndex }?.id.orEmpty()),
            positionSec = posSec,
            wasShortFeed = wasShort,
            wasLive = wasLive,
            origin = card,
            queue = shortQueue,
        )
        playback.close()
        loadDetailPage(card)
    }

    fun returnFromDetailToPlayer() {
        val snap = playerReturn ?: return
        playerReturn = null
        detail = null
        if (remote == RemoteState.DetailSheet) remote = RemoteState.BrowseContent
        playOrigin = snap.origin
        if (snap.wasShortFeed) {
            shortQueue = snap.queue
            intent(UiIntent.PlayShort)
            resolve(snap.request, startAtSec = snap.positionSec)
        } else {
            play(snap.request, live = snap.wasLive, startAtSec = snap.positionSec)
        }
    }

    private fun loadDetailPage(card: MediaCard) {
        val c = client ?: return
        detail = DetailUi(card)
        intent(UiIntent.OpenDetail)
        viewModelScope.launch {
            val show = { det: Detail ->
                val d = detail
                if (d != null && d.card == card) {
                    detail = if (d.load is Load.Ready && det.routes.any { it.id == d.routeId }) {
                        // A fresher copy of what is shown: the route and episode group picked stay.
                        d.copy(load = Load.Ready(det))
                    } else {
                        val routeId = det.resumeRouteId.ifEmpty { det.routes.firstOrNull()?.id.orEmpty() }
                        val eps = (det.routes.firstOrNull { it.id == routeId } ?: det.routes.firstOrNull())?.episodes.orEmpty()
                        val pos = eps.indexOfFirst { it.index == det.resumeEpisodeIndex }.coerceAtLeast(0)
                        d.copy(load = Load.Ready(det), routeId = routeId, group = pos / EPISODES_PER_GROUP)
                    }
                }
            }
            cachedThenFresh(detailKey(card), Detail.serializer(), show) { c.detail(card) }.onFailure { e ->
                val d = detail
                if (d != null && d.card == card) detail = d.copy(load = Load.Failed(errorOf(e)))
            }
        }
    }

    private fun detailKey(card: MediaCard) = "detail/${card.source.id}/${card.id}"

    fun selectRoute(routeId: String) { detail = detail?.copy(routeId = routeId, group = 0) }
    fun selectEpisodeGroup(group: Int) { detail = detail?.copy(group = group) }

    fun playFromDetail(episodeIndex: Int, resume: Boolean) {
        val d = detail ?: return
        val det = d.load.valueOrNull ?: return
        val route = det.routes.firstOrNull { it.id == d.routeId } ?: det.routes.firstOrNull()
        val ep = route?.episodes?.firstOrNull { it.index == episodeIndex }
        val card = det.card ?: d.card
        val prevSnap = playerReturn
        playerReturn = null
        playOrigin = card
        val req = PlayRequest(card.source, card.id, routeId = route?.id.orEmpty(), episodeIndex = episodeIndex, episodeId = ep?.id.orEmpty(), extra = card.extra)
        val startSec = if (resume) det.resumePositionSec else 0
        if (card.source == Mode.HONGGUO || card.isVertical) {
            shortQueue = prevSnap?.queue ?: ShortQueue(listOf(card), 0, null)
            intent(UiIntent.PlayShort)
            resolve(req, startAtSec = startSec)
        } else {
            play(req, live = card.isLive, startAtSec = startSec)
        }
    }

    private fun usesLocalDouyinWriter(source: Mode, action: InteractAction): Boolean =
        isRemoteOpenApi && source == Mode.DOUYIN &&
            (action == InteractAction.LIKE || action == InteractAction.COLLECT || action == InteractAction.FOLLOW)

    internal fun openLocalDouyinWebLogin(pending: (() -> Unit)? = null) {
        closeLogin()
        webLogin = WebLoginUi(WebLoginSite.DOUYIN, localOnly = true, pendingAction = pending)
    }

    fun toggleDetailAction(action: InteractAction) {
        val d = detail ?: return
        val det = d.load.valueOrNull ?: return
        val card = det.card ?: d.card
        val target = when (action) {
            InteractAction.COLLECT -> !det.collected
            InteractAction.FOLLOW -> !det.followed
            else -> true
        }
        val req = InteractRequest(card.source, card.id, action, target, card.authorId)
        if (usesLocalDouyinWriter(card.source, action)) {
            val base = PlayActions(canCollect = true, collected = det.collected, canFollow = true, followed = det.followed)
            viewModelScope.launch {
                runCatching { douyinWriter.interact(req, base) }
                    .onSuccess { a ->
                        detail = detail?.copy(load = Load.Ready(det.copy(collected = a.collected, followed = a.followed)))
                        showToast(actionToast(action, a))
                    }
                    .onFailure { err ->
                        if (err is DouyinLocalLoginRequiredException) {
                            showToast(err.message ?: "请先在本机扫码登录抖音", ToastLevel.WARN)
                            openLocalDouyinWebLogin { toggleDetailAction(action) }
                        } else {
                            showError(err)
                        }
                    }
            }
            return
        }
        val c = client ?: return
        viewModelScope.launch {
            runCatching { c.interact(req) }
                .onSuccess { a -> detail = detail?.copy(load = Load.Ready(det.copy(collected = a.collected, followed = a.followed))) }
                .onFailure(::showError)
        }
    }

    /** Resolves [request] and opens it; the player layer shows right away with a spinner. */
    fun play(request: PlayRequest, live: Boolean, startAtSec: Int? = null) {
        if (remote !is RemoteState.LongPlayer) intent(UiIntent.PlayLong(live))
        resolve(request, startAtSec)
    }

    private fun resolve(request: PlayRequest, startAtSec: Int? = null, recovering: Boolean = false) {
        val c = client ?: return
        resolveJob?.cancel()
        resolveJob = viewModelScope.launch {
            val cached = if (recovering) null else prefetched.remove(keyOf(request))
            ClientLog.log("player", "resolve", "key" to keyOf(request), "prefetched" to (cached != null), "ready" to prefetched.keys.joinToString().ifEmpty { null })
            val r = if (cached != null) Result.success(cached) else runCatching { c.play(request) }
            ensureActive()
            r.onSuccess { s ->
                if (remote is RemoteState.LongPlayer || remote is RemoteState.ShortFeed) {
                    val effectiveReq = request.copy(
                        episodeIndex = if (s.episodes.isNotEmpty()) s.currentEpisodeIndex else request.episodeIndex,
                        episodeId = s.episodes.firstOrNull { it.index == s.currentEpisodeIndex }?.id ?: request.episodeId,
                        extra = stripAutoResume(request.extra),
                    )
                    playback.open(s, effectiveReq, startAtSec, playOrigin, recovering = recovering)
                    if (s.source == Mode.HONGGUO) refreshActions(s)
                    if (!recovering && !s.isLive) {
                        val effectiveStart = startAtSec ?: s.resumePositionSec
                        if (s.episodes.size > 1 && (effectiveStart > 2 || (request.episodeIndex == 0 && s.currentEpisodeIndex > 0))) {
                            val msg = if (effectiveStart > 2) {
                                "已从第 ${s.currentEpisodeIndex + 1} 集 ${formatTime(effectiveStart.toLong())} 续播"
                            } else {
                                "已续播第 ${s.currentEpisodeIndex + 1} 集"
                            }
                            showToast(msg)
                        } else if (s.episodes.size <= 1 && effectiveStart > 2) {
                            showToast("已从 ${formatTime(effectiveStart.toLong())} 续播")
                        }
                    }
                    resetComments()
                    // For short dramas / short videos (<= 3 min), immediately warm next episode/video in background.
                    if (remote is RemoteState.ShortFeed || s.durationSec in 1..180) {
                        prefetchNext()
                    }
                }
            }.onFailure { e ->
                showError(e)
                if (playback.session == null) intent(UiIntent.ClosePlayer)
            }
        }
    }

    private fun keyOf(r: PlayRequest) = "${r.source.id}|${r.id}|${r.routeId}|${r.episodeIndex}|${r.quality}"

    fun retryPlayback() {
        val r = playback.request ?: return
        playback.cancelRecovery()
        val pos = (playback.positionMs() / 1000).toInt().takeIf { it > 0 }
        showToast("正在重试播放…")
        resolve(r, pos, recovering = r.source == Mode.PINEDRAMA)
    }

    fun cancelAutoRecovery() {
        playback.cancelRecovery()
        showToast("已停止自动重试，观看位置已保留")
    }

    fun switchQuality(id: String) {
        val r = playback.request ?: return
        prefetched.clear()
        playback.clearPreloads()
        resolve(r.copy(quality = id), (playback.positionMs() / 1000).toInt())
    }



    fun toggleDanmaku() {
        val next = !settings.danmakuEnabled
        updateSettings { it.copy(danmakuEnabled = next) }
        showToast(if (next) "弹幕已开启" else "弹幕已关闭")
    }



    fun openSideDrawer(tab: SideDrawerTab) {
        sideDrawerTab = tab
        if (tab == SideDrawerTab.COMMENTS) loadComments()
        val st = remote
        if (st is RemoteState.ShortFeed) {
            remote = st.copy(phase = ShortPhase.SIDE_DRAWER)
        }
    }

    fun selectSideDrawerTab(tab: SideDrawerTab) {
        sideDrawerTab = tab
        if (tab == SideDrawerTab.COMMENTS) loadComments()
    }

    fun switchRoute(id: String) {
        val r = playback.request ?: return
        resolve(r.copy(routeId = id), (playback.positionMs() / 1000).toInt())
    }

    fun playEpisode(index: Int) {
        val s = playback.session ?: return
        val r = playback.request ?: return
        val ep = s.episodes.firstOrNull { it.index == index } ?: return
        resolve(r.copy(episodeIndex = ep.index, episodeId = ep.id, extra = stripAutoResume(r.extra)), 0)
    }

    private fun episodeStep(delta: Int) {
        val s = playback.session ?: return
        val pos = s.episodes.indexOfFirst { it.index == s.currentEpisodeIndex }
        val next = s.episodes.getOrNull(pos + delta)
        if (next == null) {
            showToast(if (delta > 0) "已经是最后一集" else "已经是第一集")
            return
        }
        playEpisode(next.index)
    }

    private fun onPlaybackEnded() {
        val s = playback.session ?: return
        when {
            remote is RemoteState.ShortFeed -> {
                if (s.episodes.size > 1) {
                    if (settings.autoplayNext && s.episodes.any { it.index > s.currentEpisodeIndex }) {
                        episodeStep(+1)
                    } else if (shortQueue != null && (shortQueue?.cards?.size ?: 0) > 1) {
                        // Finished last episode in recommendation flow: move to next recommended drama.
                        val q = shortQueue!!
                        if (q.index + 1 < q.cards.size) {
                            shortQueue = q.copy(index = q.index + 1)
                            playShortCurrent()
                        }
                    }
                } else {
                    shortStep(+1)
                }
            }
            settings.autoplayNext && s.episodes.any { it.index > s.currentEpisodeIndex } -> episodeStep(+1)
            settings.autoplayNext && s.nextCard != null -> s.nextCard.let {
                playOrigin = it
                play(requestFor(it), live = it.isLive)
            }
        }
    }

    // --- vertical feed ---

    private fun playShortCurrent() {
        val q = shortQueue ?: return
        val cur = q.current
        playOrigin = cur
        val startSec = if (cur.episode > 0 && cur.progressSec > 0) cur.progressSec else null
        resolve(requestFor(cur, autoResume = cur.source == Mode.HONGGUO && cur.episode == 0), startAtSec = startSec)
    }

    /** ↑/↓ in the vertical stage: a drama steps episodes, a feed steps videos. */
    private fun shortStep(delta: Int) {
        val s = playback.session
        if (s != null && s.episodes.size > 1 && shortQueue?.byDrama != true) {
            episodeStep(delta)
            return
        }
        val q = shortQueue ?: return
        val i = q.index + delta
        if (i !in q.cards.indices) {
            if (delta > 0 && q.feedKey != null) {
                val st = feeds[q.feedKey]
                val pageNow = st?.load?.valueOrNull
                if (pageNow?.hasMore == true) {
                    val (m, ch) = q.feedKey.split('/', limit = 2)
                    Mode.fromId(m)?.let { loadMore(it, ch, advanceShortWhenReady = true) }
                    showToast("正在加载更多视频…")
                    return
                }
            }
            showToast(if (delta > 0) "没有更多了" else "已经是第一个")
            return
        }
        shortQueue = q.copy(index = i)
        playShortCurrent()
        q.feedKey?.let { k -> feedFocus[k] = i; saveFeedSoon(k) }
        val key = q.feedKey
        if (key != null && i >= q.cards.size - 3) {
            val (m, ch) = key.split('/', limit = 2)
            Mode.fromId(m)?.let { loadMore(it, ch) }
        }
    }

    /**
     * Resolves AND preloads what plays next so it starts at once (ported from Hongguo TV's
     * PreparedSlot): the next episode of a drama, else the feed's next video. A feed stepped by
     * drama gets both its next drama, for ↓, and the next episode, for when this one ends.
     */
    private fun prefetchNext() {
        val c = client ?: return
        val s = playback.session
        val r = playback.request
        val nextCard = shortQueue?.let { q -> q.cards.getOrNull(q.index + 1)?.let { requestFor(it, autoResume = it.source == Mode.HONGGUO && it.episode == 0) } }
        val nextEpisode = if (s != null && r != null && s.episodes.size > 1) {
            s.episodes.getOrNull(s.episodes.indexOfFirst { it.index == s.currentEpisodeIndex } + 1)
                ?.let { r.copy(episodeIndex = it.index, episodeId = it.id, extra = stripAutoResume(r.extra)) }
        } else {
            null
        }
        val next = when {
            shortQueue?.byDrama == true -> listOfNotNull(nextCard, nextEpisode)
            else -> listOfNotNull(nextEpisode ?: nextCard)
        }
        next.forEach { req ->
            val key = keyOf(req)
            // Prepared already: its bytes are cached again, if they have gone meanwhile.
            prefetched[key]?.let {
                playback.preload(it)
                return@forEach
            }
            if (!prefetchInFlight.add(key)) return@forEach
            viewModelScope.launch {
                try {
                    runCatching { c.play(req) }.onSuccess { nextSession ->
                        // At most 3 kept, the oldest going first, so memory stays lean on TV boxes.
                        while (prefetched.size >= 3) prefetched.remove(prefetched.keys.first())
                        prefetched[key] = nextSession
                        ClientLog.log("player", "prefetched", "key" to key)
                        playback.preload(nextSession)
                    }
                } finally {
                    prefetchInFlight.remove(key)
                }
            }
        }
    }

    private fun resetComments() {
        comments = null
        commentsCursor = ""
        commentsHasMore = false
        commentsTotal = 0L
        commentsLoadingMore = false
        commentsLoadedKey = ""
    }

    private fun commentTargetId(s: PlaySession): String {
        if (s.source == Mode.HONGGUO) {
            val epId = s.episodes.firstOrNull { it.index == s.currentEpisodeIndex }?.id.orEmpty()
            if (epId.isNotEmpty()) return "${s.id}:$epId"
        }
        return s.id
    }

    fun loadComments(force: Boolean = false) {
        val s = playback.session ?: return
        val c = client ?: return
        val targetId = commentTargetId(s)
        val key = "${s.source.id}|$targetId"
        if (!force && commentsLoadedKey == key && (comments is Load.Ready || comments is Load.Loading)) return
        commentsLoadedKey = key
        comments = Load.Loading
        commentsCursor = ""
        commentsHasMore = false
        commentsTotal = 0L
        commentsLoadingMore = false
        viewModelScope.launch {
            val res = runCatching { c.comments(s.source, targetId) }
            if (commentsLoadedKey != key) return@launch
            res.fold(
                onSuccess = { page ->
                    comments = Load.Ready(page.items)
                    commentsCursor = page.nextCursor
                    commentsHasMore = page.hasMore && page.nextCursor.isNotEmpty()
                    commentsTotal = page.total
                },
                onFailure = { err ->
                    comments = Load.Failed(errorOf(err))
                },
            )
        }
    }

    fun loadMoreComments() {
        val s = playback.session ?: return
        val c = client ?: return
        val cur = (comments as? Load.Ready)?.value ?: return
        if (!commentsHasMore || commentsCursor.isEmpty() || commentsLoadingMore) return
        val targetId = commentTargetId(s)
        val key = "${s.source.id}|$targetId"
        val cursor = commentsCursor
        commentsLoadingMore = true
        viewModelScope.launch {
            val res = runCatching { c.comments(s.source, targetId, cursor) }
            // A refresh of the same episode while this page loaded replaced the list: drop the stale page.
            if (commentsLoadedKey != key || (comments as? Load.Ready)?.value !== cur) return@launch
            commentsLoadingMore = false
            res.onSuccess { page ->
                val seen = cur.asSequence().map { it.id }.toHashSet()
                val fresh = page.items.filter { seen.add(it.id) }
                comments = Load.Ready(cur + fresh)
                commentsCursor = page.nextCursor
                commentsHasMore = page.hasMore && page.nextCursor.isNotEmpty() && fresh.isNotEmpty()
                if (page.total > 0) commentsTotal = page.total
            }.onFailure { err ->
                showToast("加载更多评论失败：${errorOf(err).message}", ToastLevel.WARN)
            }
        }
    }

    fun interact(action: InteractAction) {
        val s = playback.session ?: return
        val current = s.actions
        val target = when (action) {
            InteractAction.LIKE -> !current.liked
            InteractAction.COLLECT -> !current.collected
            InteractAction.FOLLOW -> !current.followed
            else -> true
        }
        val req = InteractRequest(s.source, s.id, action, target, authorIdOf(s), s.currentEpisodeIndex)
        if (usesLocalDouyinWriter(s.source, action)) {
            viewModelScope.launch {
                runCatching { douyinWriter.interact(req, current) }
                    .onSuccess { a ->
                        if (playback.session?.sessionId == s.sessionId) playback.updateActions(a)
                        showToast(actionToast(action, a))
                    }
                    .onFailure { err ->
                        if (err is DouyinLocalLoginRequiredException) {
                            showToast(err.message ?: "请先在本机扫码登录抖音", ToastLevel.WARN)
                            openLocalDouyinWebLogin { interact(action) }
                        } else {
                            showError(err)
                        }
                    }
            }
            return
        }
        val c = client ?: return
        viewModelScope.launch {
            runCatching { c.interact(req) }
                .onSuccess { a ->
                    if (playback.session?.sessionId == s.sessionId) playback.updateActions(a)
                    showToast(actionToast(action, a))
                }
                .onFailure(::showError)
        }
    }

    /**
     * Hongguo's play session comes back before the episode's like/favorite counts so the video
     * starts at once; this fills them in when the server has them.
     */
    private fun refreshActions(s: PlaySession) {
        val c = client ?: return
        viewModelScope.launch {
            runCatching { c.interact(InteractRequest(s.source, s.id, InteractAction.STATE, episodeIndex = s.currentEpisodeIndex)) }
                .onSuccess { a -> if (playback.session?.sessionId == s.sessionId) playback.updateActions(a) }
        }
    }

    private fun authorIdOf(s: PlaySession): String =
        shortQueue?.current?.takeIf { it.id == s.id }?.authorId ?: ""

    private fun actionToast(action: InteractAction, a: dev.margbug.mydouyin.tv.core.PlayActions) = when (action) {
        InteractAction.LIKE -> if (a.liked) "已点赞" else "已取消点赞"
        InteractAction.COLLECT -> if (a.collected) "已收藏" else "已取消收藏"
        InteractAction.FOLLOW -> if (a.followed) "已关注" else "已取消关注"
        InteractAction.COIN -> "已投币"
        InteractAction.TRIPLE -> "三连成功"
        InteractAction.STATE -> ""
    }

    // --- live ---

    fun playLiveChannel(index: Int) {
        val l = liveList ?: return
        val card = l.flat.getOrNull(index) ?: return
        liveList = l.copy(index = index)
        playOrigin = card
        resolve(requestFor(card))
    }

    private fun liveStep(delta: Int) {
        val l = liveList ?: return
        val n = l.flat.size
        if (n == 0) return
        playLiveChannel(((l.index + delta) % n + n) % n)
    }

    /** MyTV live channels become cards so every live source shares one player path. */
    fun playTvboxLive(groups: List<LiveGroup>, groupIndex: Int, channelIndex: Int) {
        val asCards = groups.map { g ->
            g.name to g.channels.map { ch ->
                // The channel id is a full MyTV id (`live:` prefix); the core resolves its URLs.
                MediaCard(source = Mode.TVBOX, id = ch.id, title = ch.name, cover = ch.logo, isLive = true)
            }
        }
        val flatIndex = asCards.take(groupIndex).sumOf { it.second.size } + channelIndex
        liveList = LiveList(asCards, flatIndex)
        restoreFocusKey = lastFocusKey
        playOrigin = asCards[groupIndex].second[channelIndex]
        play(requestFor(asCards[groupIndex].second[channelIndex]), live = true)
    }

    // ---------------------------------------------------------------- search

    fun typeKey(key: String) {
        val appended = if (key == "␣") " " else key
        search = when (search.layout) {
            KeyboardLayout.T9 -> if (key == "␣") search else search.copy(t9Digits = search.t9Digits + key)
            KeyboardLayout.LETTERS -> search.copy(text = search.text + appended)
        }
        loadSuggest()
    }

    fun backspace() {
        search = when (search.layout) {
            KeyboardLayout.T9 -> search.copy(t9Digits = search.t9Digits.dropLast(1))
            KeyboardLayout.LETTERS -> search.copy(text = search.text.dropLast(1))
        }
        loadSuggest()
    }

    fun setSearchText(text: String) {
        search = search.copy(text = text, t9Digits = "")
        loadSuggest()
    }

    fun clearInput() = setSearchText("")

    fun toggleKeyboard() {
        search = search.copy(layout = if (search.layout == KeyboardLayout.T9) KeyboardLayout.LETTERS else KeyboardLayout.T9, text = "", t9Digits = "")
    }

    private var suggestJob: Job? = null

    private fun loadSuggest() {
        val c = client ?: return
        val q = search.text
        suggestJob?.cancel()
        if (mode == Mode.PINEDRAMA) {
            val recent = c.pineRecentSearches()
            val hot = OVERSEAS_HOT_QUERIES
            val filtered = if (q.isBlank()) emptyList() else (recent + hot).filter { it.contains(q, ignoreCase = true) }.distinct()
            search = search.copy(suggest = SuggestResponse(hot = hot, recent = recent, suggestions = filtered))
            return
        }
        suggestJob = viewModelScope.launch {
            if (q.isEmpty()) {
                cachedThenFresh("suggest", SuggestResponse.serializer(), { if (search.text.isEmpty()) search = search.copy(suggest = it) }) { c.suggest(q) }
                return@launch
            }
            delay(250)
            runCatching { c.suggest(q) }.onSuccess { search = search.copy(suggest = it) }
        }
    }

    /** Words offered next to the keyboard: suggestions, then hot and recent, filtered by the T9 digits. */
    fun candidates(): List<String> {
        val s = search
        val pool = (s.suggest.suggestions + s.suggest.recent + s.suggest.hot).distinct()
        return if (s.layout == KeyboardLayout.T9 && s.t9Digits.isNotEmpty()) pool.filter { T9.matches(s.t9Digits, it) } else pool
    }

    fun submitSearch(query: String) {
        val q = query.trim()
        if (q.isEmpty()) return
        val c = client ?: return
        val source = mode.takeIf { it == Mode.PINEDRAMA }
        if (source == Mode.PINEDRAMA) c.savePineRecentSearch(q)
        val lang = channelId?.let { feeds[feedKey(mode, it)]?.filter?.get("lang") } ?: "en"
        search = search.copy(text = q, submitted = q, results = Load.Loading)
        viewModelScope.launch {
            val r = runCatching { c.search(q, source, language = lang) }
            if (search.submitted == q) search = search.copy(results = r.fold({ Load.Ready(it) }, { Load.Failed(errorOf(it)) }))
            loadSuggest()
        }
    }

    fun deleteRecent(query: String) {
        val c = client ?: return
        if (mode == Mode.PINEDRAMA) {
            c.deletePineRecentSearch(query)
            loadSuggest()
            return
        }
        viewModelScope.launch {
            runCatching { c.deleteRecent(query) }.onSuccess { loadSuggest() }.onFailure(::showError)
        }
    }

    // ---------------------------------------------------------------- history

    fun refreshHistory() {
        val c = client ?: return
        if (apiShortOnly) {
            history = Load.Ready(c.localPineHistory())
            return
        }
        viewModelScope.launch {
            cachedThenFresh("history", ListSerializer(MediaCard.serializer()), { history = Load.Ready(it) }) { c.history() }
                .onFailure {
                    if (history !is Load.Ready) {
                        val local = c.localPineHistory()
                        history = if (local.isNotEmpty()) Load.Ready(local) else Load.Failed(errorOf(it))
                    }
                }
        }
    }

    fun deleteHistory(card: MediaCard) {
        val c = client ?: return
        viewModelScope.launch {
            runCatching { c.deleteHistory(card.source, card.id) }
                .onSuccess {
                    history = history.valueOrNull?.let { list -> Load.Ready(list.filterNot { it.source == card.source && it.id == card.id }) } ?: history
                    showToast("已删除「${card.title}」的观看记录")
                }
                .onFailure(::showError)
        }
    }

    // ---------------------------------------------------------------- settings & accounts

    fun updateSettings(transform: (TvSettings) -> TvSettings) {
        val next = transform(settings)
        settings = next
        if (apiShortOnly) {
            keepSettings(next)
            return
        }
        val c = client ?: return
        viewModelScope.launch {
            runCatching { c.saveSettings(next) }.onSuccess { settings = it; keepSettings(it) }.onFailure(::showError)
        }
    }

    private suspend fun refreshAuth() {
        val c = client ?: return
        cachedThenFresh("auth", AuthStatus.serializer(), { auth = it }) { c.authStatus() }
    }

    fun startLogin(m: Mode = mode, preferWeb: Boolean = false) {
        val c = client ?: return
        if (webLogin?.importing == true) return
        if (isRemoteOpenApi && (m == Mode.DOUYIN || m == Mode.TIKTOK)) {
            closeWebLogin()
            closeLogin()
            openPhoneRemote()
            showToast("手机扫码打开助手页，导入 ${m.fallbackLabel} Cookie 后全设备共享")
            return
        }
        val site = if (preferWeb && !isRemoteOpenApi) WebLoginSite.forMode(m) else null
        if (site != null) {
            closeLogin()
            webLogin = WebLoginUi(site)
            return
        }

        closeWebLogin()
        closeLogin()
        login = LoginUi(m)
        intent(UiIntent.OpenModal(ModalKind.LOGIN))
        loginJob = viewModelScope.launch {
            val start = runCatching { c.qrStart(m) }.getOrElse {
                if (it is CancellationException) throw it
                login = login?.copy(start = Load.Failed(errorOf(it)))
                return@launch
            }
            login = login?.copy(start = Load.Ready(start))
            val deadline = SystemClock.uptimeMillis() + start.expiresInSec * 1000L
            while (SystemClock.uptimeMillis() < deadline) {
                delay(2_000)
                val poll = runCatching { c.qrPoll(m, start.sessionId) }.getOrElse {
                    if (it is CancellationException) throw it
                    null
                } ?: continue
                login = login?.copy(message = poll.message.ifEmpty { pollLabel(poll.status) })
                if (poll.done) {
                    showToast("${m.fallbackLabel} 登录成功 ${poll.account}")
                    refreshAuth()
                    loadModes()
                    invalidateMode(m)
                    closeLogin()
                    return@launch
                }
                if (poll.dead) break
            }
            login = login?.copy(message = "二维码已过期，按 OK 刷新")
        }
    }

    private fun pollLabel(status: String) = when (status) {
        "scanned" -> "已扫码，请在手机上确认"
        "waiting" -> "等待扫码…"
        else -> status
    }

    fun closeLogin() {
        loginJob?.cancel()
        login = null
        if ((remote as? RemoteState.Modal)?.kind == ModalKind.LOGIN) intent(UiIntent.CloseModal)
    }

    internal fun closeWebLogin() {
        if (webLogin?.importing != true) webLogin = null
    }

    internal fun finishWebLogin(cookieHeader: String?) {
        val current = webLogin ?: return
        if (current.importing) return
        val cookies = current.site.cookiesForImport(cookieHeader)
        if (cookies == null) {
            webLogin = current.copy(error = "尚未检测到登录。请先在网页中完成登录和验证。")
            return
        }

        if (current.localOnly) {
            runCatching { CookieManager.getInstance().flush() }
            douyinWriter.resetPage()
            val pending = current.pendingAction
            webLogin = null
            showToast(if (pending != null) "本机抖音登录成功，正在执行操作…" else "本机抖音登录成功")
            val c = client
            if (c != null && auth.modes[current.site.mode.id]?.signedIn != true) {
                viewModelScope.launch {
                    runCatching { c.importAuth(current.site.mode, cookies) }.onSuccess { res ->
                        if (res.signedIn) {
                            auth = auth.copy(modes = auth.modes + (current.site.mode.id to res))
                            modes = modes.map { if (it.id == current.site.mode) it.copy(signedIn = true, needsLogin = false) else it }
                            refreshAuth()
                            loadModes()
                            invalidateMode(current.site.mode)
                        }
                    }
                }
            }
            pending?.invoke()
            return
        }

        val c = client ?: return
        val m = current.site.mode
        webLogin = current.copy(importing = true, error = "")
        viewModelScope.launch {
            val result = runCatching { c.importAuth(m, cookies) }.getOrElse {
                if (it is CancellationException) throw it
                webLogin = current.copy(error = "无法导入登录状态，请确认已在网页中登录后重试。")
                return@launch
            }
            if (!result.signedIn) {
                webLogin = current.copy(error = "登录状态未生效，请在网页中重新登录。")
                return@launch
            }

            webLogin = null
            auth = auth.copy(modes = auth.modes + (m.id to result))
            modes = modes.map { if (it.id == m) it.copy(signedIn = true, needsLogin = false) else it }
            refreshAuth()
            loadModes()
            invalidateMode(m)
        }
    }

    fun logout(m: Mode) {
        val c = client ?: return
        viewModelScope.launch {
            runCatching { c.logout(m) }.onSuccess {
                showToast("已退出 ${m.fallbackLabel}")
                refreshAuth()
                loadModes()
                invalidateMode(m)
            }.onFailure(::showError)
        }
    }

    fun openPhoneRemote() = intent(UiIntent.OpenModal(ModalKind.PHONE_REMOTE))
    fun closeModal() = intent(UiIntent.CloseModal)

    // ---------------------------------------------------------------- companion

    private suspend fun refreshCompanion() {
        if (isRemoteOpenApi) return
        val c = client ?: return
        runCatching { c.companionStatus() }.onSuccess { companion = it }
    }

    /** mDNS needs a multicast lock on Android, held only while the core searches. */
    fun discoverCompanions() {
        val c = client ?: return
        peers = Load.Loading
        viewModelScope.launch {
            val wifi = getApplication<Application>().getSystemService(WifiManager::class.java)
            val lock = runCatching { wifi?.createMulticastLock("mydouyin-companion")?.apply { setReferenceCounted(false); acquire() } }.getOrNull()
            try {
                peers = runCatching { c.discoverCompanions() }.fold({ Load.Ready(it) }, { Load.Failed(errorOf(it)) })
            } finally {
                runCatching { lock?.release() }
            }
        }
    }

    fun beginPairing(peer: CompanionPeer) { pairing = PairUi(peer) }
    fun cancelPairing() { pairing = null }

    fun pairDigit(d: String) {
        val p = pairing ?: return
        if (p.busy) return
        val code = when (d) {
            "⌫" -> p.code.dropLast(1)
            else -> (p.code + d).take(6)
        }
        pairing = p.copy(code = code, error = "")
        if (code.length == 6) submitPairing()
    }

    private fun submitPairing() {
        val p = pairing ?: return
        val c = client ?: return
        pairing = p.copy(busy = true)
        viewModelScope.launch {
            runCatching { c.pair(PairRequest(p.peer.host, p.peer.port, p.code)) }
                .onSuccess { r ->
                    if (r.paired) {
                        pairing = null
                        showToast("已与「${r.peerName}」配对，正在同步…")
                        runCatching { c.companionSync() }
                        refreshCompanion()
                        loadModes()
                        refreshSources()
                    } else {
                        pairing = p.copy(code = "", busy = false, error = "配对码不对，请看电脑上的 6 位数字")
                    }
                }
                .onFailure { pairing = p.copy(code = "", busy = false, error = errorOf(it).message) }
        }
    }

    fun syncCompanion() {
        val c = client ?: return
        viewModelScope.launch {
            runCatching { c.companionSync() }.onSuccess {
                showToast("已同步桌面配置、登录与观看记录")
                refreshCompanion()
                loadModes()
                refreshSources()
            }.onFailure(::showError)
        }
    }

    fun unpairCompanion() {
        val c = client ?: return
        viewModelScope.launch {
            runCatching { c.unpair() }.onSuccess { showToast("已解除配对"); refreshCompanion() }.onFailure(::showError)
        }
    }

    // ---------------------------------------------------------------- MyTV sources, disks, live

    fun refreshSources() {
        val c = client ?: return
        viewModelScope.launch {
            cachedThenFresh("tvbox/sources", TvboxSources.serializer(), { sources = Load.Ready(it) }) { c.tvboxSources() }
                .onFailure { if (sources !is Load.Ready) sources = Load.Failed(errorOf(it)) }
        }
    }

    fun activateSource(id: String) {
        val c = client ?: return
        viewModelScope.launch {
            runCatching { c.activateSource(id) }.onSuccess {
                showToast("已切换片源")
                refreshSources()
                invalidateMode(Mode.TVBOX)
                loadChannels(Mode.TVBOX)
            }.onFailure(::showError)
        }
    }

    fun deleteSource(id: String, kind: String) {
        val c = client ?: return
        viewModelScope.launch {
            runCatching { c.deleteSource(id, kind) }.onSuccess { showToast("已删除"); refreshSources() }.onFailure(::showError)
        }
    }

    fun openDisk(sourceId: String, name: String) {
        disk = DiskUi(sourceId, name)
        listDisk()
    }

    fun diskEnter(entry: DiskEntry) {
        val d = disk ?: return
        if (entry.isDir) {
            disk = d.copy(path = d.path + entry.path, entries = Load.Loading)
            listDisk()
        } else if (entry.isVideo && entry.id.isNotEmpty()) {
            restoreFocusKey = lastFocusKey
            playOrigin = MediaCard(source = Mode.TVBOX, id = entry.id, title = entry.name, cover = entry.cover)
            play(PlayRequest(Mode.TVBOX, entry.id), live = false)
        }
    }

    /** Back inside the disk browser goes up one folder; false at the root. */
    fun diskUp(): Boolean {
        val d = disk ?: return false
        if (d.path.size <= 1) {
            disk = null
            return true
        }
        disk = d.copy(path = d.path.dropLast(1), entries = Load.Loading)
        listDisk()
        return true
    }

    private fun listDisk() {
        val d = disk ?: return
        val c = client ?: return
        viewModelScope.launch {
            val r = runCatching { c.diskList(d.sourceId, d.path.last()) }
            if (disk?.path == d.path) disk = disk?.copy(entries = r.fold({ Load.Ready(it) }, { Load.Failed(errorOf(it)) }))
        }
    }

    fun refreshLiveGroups() {
        val c = client ?: return
        viewModelScope.launch {
            cachedThenFresh("tvbox/live", ListSerializer(LiveGroup.serializer()), { liveGroups = Load.Ready(it) }) { c.liveGroups() }
                .onFailure { if (liveGroups !is Load.Ready) liveGroups = Load.Failed(errorOf(it)) }
        }
    }

    // ---------------------------------------------------------------- lifecycle

    fun onStart() {
        ClientLog.log("app", "foreground")
        playback.resume()
    }

    fun onStop() {
        ClientLog.log("app", "background")
        playback.suspend()
        uploadLogs()
        // The app may not come back: what was browsed is saved now, not after the debounce.
        val saves = unsavedFeeds.toMap()
        unsavedFeeds.clear()
        if (saves.isNotEmpty()) thread { saves.forEach { (key, v) -> feedCache.write(key, v.first, v.second) } }
    }

    /**
     * What is cached came from the core it was asked of, under that core's accounts: once the app
     * talks to another (the local core, or another OpenAPI server), none of it is shown.
     */
    private suspend fun dropCachesOfAnotherCore(app: Application, cfg: OpenApiConfig) {
        val source = if (apiShortOnly) {
            val owner = java.security.MessageDigest.getInstance("SHA-256").digest(cfg.apiKey.toByteArray())
            "apishort:${cfg.hongguoApiBase}:${owner.joinToString("") { "%02x".format(it) }}"
        } else cfg.multiTvUrl.ifEmpty { "local" }
        val changed = withContext(Dispatchers.IO) {
            val f = File(app.filesDir, "cache-source")
            val was = runCatching { f.readText() }.getOrNull()
            if (was == source) return@withContext false
            feedCache.removeAll("")
            responses.removeAll("")
            f.writeText(source)
            was != null
        }
        if (changed) {
            ClientLog.log("core", "caches dropped")
            feeds.clear()
            feedFocus.clear()
            unsavedFeeds.clear()
        }
    }

    private var logUploadJob: Job? = null
    private var logClient: CoreClient? = null

    /**
     * Where [ClientLog]'s entries go: the remote OpenAPI server, or, on a local core, the one
     * served beside the Hongguo OpenAPI, so a TV on either is read the same way.
     */
    private fun logClientFor(cfg: OpenApiConfig, clientId: String): CoreClient? {
        if (cfg.apiKey.isEmpty()) return null
        val base = cfg.multiTvUrl.ifEmpty { "${cfg.hongguoApiBase}/multi" }
        return runCatching { CoreClient(CoreEndpoint(apiBaseUrl = base, token = cfg.apiKey), clientId = clientId) }.getOrNull()
    }

    private fun uploadLogs() {
        val c = logClient ?: return
        viewModelScope.launch { runCatching { ClientLog.upload(c) } }
    }

    fun trimMemory(level: Int) {
        ClientLog.log("app", "trim memory", "level" to level)
        CoreRuntime.trimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) imageLoader?.memoryCache?.clear()
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) prefetched.clear()
    }

    override fun onCleared() {
        playback.close()
        douyinWriter.close()
        bridge?.stop()
        localBridge?.stop()
        CoreRuntime.stop()
    }

    companion object {
        private val OVERSEAS_HOT_QUERIES = listOf(
            "LGBT", "BL", "GL", "复仇", "总裁", "甜宠",
            "Mafia", "Billionaire", "Werewolf", "Revenge", "CEO", "Romance", "Fantasy", "Vampire", "Contract",
        )
    }
}
