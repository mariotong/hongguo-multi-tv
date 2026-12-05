package dev.margbug.mydouyin.tv

import android.app.UiModeManager
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.lifecycleScope
import dev.margbug.mydouyin.tv.core.ClientAuthStore
import dev.margbug.mydouyin.tv.core.ClientLog
import dev.margbug.mydouyin.tv.core.UiModePref
import dev.margbug.mydouyin.tv.remote.KeyInput
import dev.margbug.mydouyin.tv.remote.KeyPhase
import dev.margbug.mydouyin.tv.remote.RemoteKey
import dev.margbug.mydouyin.tv.ui.AppRoot
import dev.margbug.mydouyin.tv.ui.AppViewModel
import dev.margbug.mydouyin.tv.ui.LocalIsTv
import dev.margbug.mydouyin.tv.ui.LocalSystemIsTv
import dev.margbug.mydouyin.tv.ui.Page
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val vm: AppViewModel by viewModels()
    private val systemIsTv by lazy {
        val mode = getSystemService(UiModeManager::class.java)?.currentModeType
        mode == Configuration.UI_MODE_TYPE_TELEVISION || !packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)
    }

    private fun effectiveIsTv(): Boolean = when (vm.uiModePref) {
        UiModePref.AUTO -> systemIsTv
        UiModePref.TV -> true
        UiModePref.TOUCH -> false
    }

    /** Key codes whose DOWN the state machine took; their UP must not reach Compose or onBackPressed. */
    private val swallowed = HashSet<Int>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ClientLog.init(applicationContext, ClientAuthStore.clientId(applicationContext))
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            val isTv = effectiveIsTv()
            LaunchedEffect(isTv) {
                if (isTv) {
                    requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                } else {
                    requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
                    @Suppress("DEPRECATION")
                    window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
                }
            }
            CompositionLocalProvider(LocalIsTv provides isTv, LocalSystemIsTv provides systemIsTv) {
                BackHandler(enabled = !isTv) {
                    vm.onKey(KeyInput(RemoteKey.BACK, KeyPhase.DOWN))
                    vm.onKey(KeyInput(RemoteKey.BACK, KeyPhase.UP))
                }
                AppRoot(vm)
            }
        }
        lifecycleScope.launch { vm.exitRequests.collect { finish() } }
        lifecycleScope.launch {
            vm.injectKeys.collect { name ->
                val code = PHONE_KEYS[name] ?: return@collect
                val t = SystemClock.uptimeMillis()
                dispatchKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0))
                dispatchKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, code, 0))
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val state = vm.remote
        val handled = handleKey(event)
        // What a remote really sends is what differs between TVs; a held key logs its first repeat only.
        if (event.action == KeyEvent.ACTION_UP || event.repeatCount <= 1) {
            ClientLog.log(
                "key",
                "${KeyEvent.keyCodeToString(event.keyCode)} ${if (event.action == KeyEvent.ACTION_DOWN) "down" else "up"}",
                "repeat" to event.repeatCount,
                "scan" to event.scanCode,
                "flags" to event.flags,
                "source" to event.source,
                "state" to state.toString().take(200),
                "handled" to handled,
            )
        }
        return handled
    }

    /** Every key passes the remote state machine first; what it does not consume goes to Compose focus. */
    private fun handleKey(event: KeyEvent): Boolean {
        val isTv = effectiveIsTv()
        val code = event.keyCode
        if (!isTv && (code == KeyEvent.KEYCODE_BACK || (vm.page == Page.SEARCH || vm.openApiDialogVisible) && event.isPrintingKey)) {
            return super.dispatchKeyEvent(event)
        }
        if (vm.openApiDialogVisible && code != KeyEvent.KEYCODE_BACK && code != KeyEvent.KEYCODE_ESCAPE) {
            return super.dispatchKeyEvent(event)
        }
        if (code in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && vm.onDigit((code - KeyEvent.KEYCODE_0).toString())) {
                swallowed += code
                return true
            }
            if (event.action == KeyEvent.ACTION_UP && swallowed.remove(code)) return true
            return super.dispatchKeyEvent(event)
        }
        val key = remoteKeyOf(code) ?: return super.dispatchKeyEvent(event)
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (vm.onKey(KeyInput(key, KeyPhase.DOWN, event.repeatCount))) {
                    swallowed += code
                    return true
                }
                swallowed -= code
            }
            KeyEvent.ACTION_UP -> if (swallowed.remove(code)) {
                vm.onKey(KeyInput(key, KeyPhase.UP))
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onStart() {
        super.onStart()
        vm.onStart()
    }

    override fun onStop() {
        // Free MediaCodec at once: TV SoCs only have one or two hardware decoders.
        vm.onStop()
        super.onStop()
    }

    @Deprecated("Deprecated in Java")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        vm.trimMemory(level)
    }

    companion object {
        /** `remote.key` names from the phone remote page (contract §6). */
        val PHONE_KEYS = mapOf(
            "up" to KeyEvent.KEYCODE_DPAD_UP,
            "down" to KeyEvent.KEYCODE_DPAD_DOWN,
            "left" to KeyEvent.KEYCODE_DPAD_LEFT,
            "right" to KeyEvent.KEYCODE_DPAD_RIGHT,
            "ok" to KeyEvent.KEYCODE_DPAD_CENTER,
            "back" to KeyEvent.KEYCODE_BACK,
            "menu" to KeyEvent.KEYCODE_MENU,
            "play_pause" to KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        )

        fun remoteKeyOf(code: Int): RemoteKey? = when (code) {
            KeyEvent.KEYCODE_DPAD_UP -> RemoteKey.UP
            KeyEvent.KEYCODE_DPAD_DOWN -> RemoteKey.DOWN
            KeyEvent.KEYCODE_DPAD_LEFT -> RemoteKey.LEFT
            KeyEvent.KEYCODE_DPAD_RIGHT -> RemoteKey.RIGHT
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_BUTTON_A -> RemoteKey.OK
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_BUTTON_B -> RemoteKey.BACK
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_SETTINGS, KeyEvent.KEYCODE_INFO -> RemoteKey.MENU
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_HEADSETHOOK -> RemoteKey.PLAY_PAUSE
            KeyEvent.KEYCODE_MEDIA_PLAY -> RemoteKey.PLAY
            KeyEvent.KEYCODE_MEDIA_PAUSE -> RemoteKey.PAUSE
            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> RemoteKey.CHANNEL_UP
            KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> RemoteKey.CHANNEL_DOWN
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> RemoteKey.FAST_FORWARD
            KeyEvent.KEYCODE_MEDIA_REWIND -> RemoteKey.REWIND
            KeyEvent.KEYCODE_MEDIA_NEXT -> RemoteKey.NEXT
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> RemoteKey.PREVIOUS
            else -> null
        }
    }
}
