package dev.margbug.mydouyin.tv.remote

import dev.margbug.mydouyin.tv.core.MediaCard
import dev.margbug.mydouyin.tv.core.Mode
import dev.margbug.mydouyin.tv.remote.RemoteKey.BACK
import dev.margbug.mydouyin.tv.remote.RemoteKey.CHANNEL_DOWN
import dev.margbug.mydouyin.tv.remote.RemoteKey.DOWN
import dev.margbug.mydouyin.tv.remote.RemoteKey.LEFT
import dev.margbug.mydouyin.tv.remote.RemoteKey.MENU
import dev.margbug.mydouyin.tv.remote.RemoteKey.OK
import dev.margbug.mydouyin.tv.remote.RemoteKey.RIGHT
import dev.margbug.mydouyin.tv.remote.RemoteKey.UP
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteMachineTest {
    /** Runs a script of inputs and collects every effect, like the activity does. */
    private class Driver(var state: RemoteState) {
        val effects = mutableListOf<Effect>()
        var lastConsumed = true
        fun down(key: RemoteKey, repeat: Int = 0) = apply { apply(RemoteMachine.onKey(state, KeyInput(key, KeyPhase.DOWN, repeat))) }
        fun up(key: RemoteKey) = apply { apply(RemoteMachine.onKey(state, KeyInput(key, KeyPhase.UP))) }
        fun tap(key: RemoteKey) = down(key).up(key)
        fun intent(i: UiIntent) = apply { apply(RemoteMachine.onIntent(state, i)) }
        private fun apply(t: Transition) {
            state = t.state
            effects += t.effects
            lastConsumed = t.consumed
        }
    }

    @Test
    fun browseBackGoesToRailThenAsksToExit() {
        val d = Driver(RemoteState.BrowseContent).down(BACK)
        assertEquals(RemoteState.BrowseRail, d.state)
        d.down(BACK)
        assertEquals(listOf(Effect.FocusRail, Effect.RequestExit), d.effects)
    }

    @Test
    fun dpadInBrowseBelongsToComposeFocus() {
        val d = Driver(RemoteState.BrowseContent)
        listOf(UP, DOWN, LEFT, RIGHT, OK).forEach { d.down(it); assertFalse(it.name, d.lastConsumed) }
        d.intent(UiIntent.FocusedRail)
        assertEquals(RemoteState.BrowseRail, d.state)
        listOf(UP, DOWN, LEFT, OK).forEach { d.down(it); assertFalse(it.name, d.lastConsumed) }
        d.intent(UiIntent.FocusedContent)
        assertEquals(RemoteState.BrowseContent, d.state)
    }

    @Test
    fun rightFromTheRailFocusesThePageWhereItWasLeft() {
        val d = Driver(RemoteState.BrowseRail).down(RIGHT)
        assertTrue(d.lastConsumed)
        assertEquals(RemoteState.BrowseContent, d.state)
        assertEquals(listOf(Effect.FocusContent), d.effects)
    }

    @Test
    fun menuOpensModePickerAndBackRestoresTheZone() {
        val d = Driver(RemoteState.BrowseRail).down(MENU)
        assertEquals(RemoteState.ModePicker(RemoteState.BrowseRail), d.state)
        d.down(BACK)
        assertEquals(RemoteState.BrowseRail, d.state)
        d.down(MENU).intent(UiIntent.ModeChosen)
        assertEquals(RemoteState.BrowseContent, d.state)
        assertEquals(listOf(Effect.FocusRail, Effect.FocusContent), d.effects)
    }

    @Test
    fun detailPlayerBackReturnsToDetailThenBrowse() {
        val d = Driver(RemoteState.BrowseContent).intent(UiIntent.OpenDetail).intent(UiIntent.PlayLong(live = false))
        assertEquals(RemoteState.LongPlayer(false, RemoteState.DetailSheet), d.state)
        d.down(BACK)
        assertEquals(RemoteState.DetailSheet, d.state)
        d.down(BACK)
        assertEquals(RemoteState.BrowseContent, d.state)
        assertEquals(listOf(Effect.ClosePlayer, Effect.FocusContent), d.effects)
    }

    @Test
    fun tapSeeksTenSecondsAndHoldingAccelerates() {
        val d = Driver(RemoteState.LongPlayer(false, RemoteState.BrowseContent)).tap(RIGHT)
        assertEquals(listOf(Effect.SeekBy(10)), d.effects)
        assertEquals(LongPhase.Playing, (d.state as RemoteState.LongPlayer).phase)

        d.effects.clear()
        d.down(LEFT)
        (1..12).forEach { d.down(LEFT, repeat = it) }
        val preview = (d.state as RemoteState.LongPlayer).phase as LongPhase.SeekPreview
        // 10 s for the first DOWN and repeats 1..9, then 30 s for repeats 10..12.
        assertEquals(-(10 * 10 + 3 * 30), preview.offsetSec)
        assertTrue(d.effects.isEmpty())
        d.up(LEFT)
        assertEquals(listOf(Effect.SeekBy(-190)), d.effects)
    }

    @Test
    fun seekPreviewBackCancels() {
        val d = Driver(RemoteState.LongPlayer(false, RemoteState.BrowseContent)).down(RIGHT).down(BACK).up(RIGHT)
        assertEquals(LongPhase.Playing, (d.state as RemoteState.LongPlayer).phase)
        assertTrue(d.effects.isEmpty())
    }

    @Test
    fun longPlayerDrawerAndLiveChannels() {
        val vod = Driver(RemoteState.LongPlayer(false, RemoteState.BrowseContent)).down(DOWN)
        assertEquals(LongPhase.BottomDrawer, (vod.state as RemoteState.LongPlayer).phase)
        vod.down(UP)
        assertFalse("drawer focus is Compose's", vod.lastConsumed)
        vod.down(BACK)
        assertEquals(LongPhase.Playing, (vod.state as RemoteState.LongPlayer).phase)
        vod.down(OK).down(CHANNEL_DOWN)
        assertEquals(listOf(Effect.TogglePlayPause, Effect.EpisodeStep(1)), vod.effects)

        val live = Driver(RemoteState.LongPlayer(true, RemoteState.BrowseContent)).down(CHANNEL_DOWN).down(OK)
        assertEquals(LongPhase.ChannelList, (live.state as RemoteState.LongPlayer).phase)
        live.intent(UiIntent.PickedFromList)
        assertEquals(LongPhase.Playing, (live.state as RemoteState.LongPlayer).phase)
        live.down(RIGHT)
        assertEquals("live has no seek", LongPhase.ChannelList, (live.state as RemoteState.LongPlayer).phase)
        assertEquals(listOf(Effect.ChannelStep(1)), live.effects)
    }

    @Test
    fun shortFeedSwitchesItemsAndLeftRightSeek() {
        val d = Driver(RemoteState.BrowseContent).intent(UiIntent.PlayShort)
        d.down(DOWN).down(DOWN, repeat = 1).down(UP)
        assertEquals("repeats do not skip items", listOf(Effect.FeedStep(1), Effect.FeedStep(-1)), d.effects)

        d.effects.clear()
        d.tap(RIGHT).tap(LEFT).tap(LEFT)
        assertEquals(listOf(Effect.SeekBy(10), Effect.SeekBy(-10), Effect.SeekBy(-10)), d.effects)

        d.effects.clear()
        d.down(RIGHT).down(RIGHT, repeat = 1).down(RIGHT, repeat = 2)
        assertEquals("a held → seeks once, on release", emptyList<Effect>(), d.effects)
        assertEquals(30, (d.state as RemoteState.ShortFeed).seekSec)
        d.up(RIGHT)
        assertEquals(listOf(Effect.SeekBy(30)), d.effects)
        assertEquals(ShortPhase.FEED_PLAYING, (d.state as RemoteState.ShortFeed).phase)
    }

    @Test
    fun shortFeedOkOpensThePanelOncePerPress() {
        val d = Driver(RemoteState.ShortFeed(RemoteState.BrowseContent))
        d.down(OK).down(OK, repeat = 1)
        assertEquals(ShortPhase.SIDE_DRAWER, (d.state as RemoteState.ShortFeed).phase)
        assertTrue("a held OK does not press the panel's first button", d.lastConsumed)
        d.up(OK)
        d.down(OK)
        assertFalse("a new OK presses it", d.lastConsumed)
        d.down(BACK)
        assertEquals(ShortPhase.FEED_PLAYING, (d.state as RemoteState.ShortFeed).phase)
        assertEquals(emptyList<Effect>(), d.effects)
    }

    @Test
    fun shortFeedPanelKeys() {
        val d = Driver(RemoteState.ShortFeed(RemoteState.BrowseContent, phase = ShortPhase.SIDE_DRAWER))
        d.down(DOWN)
        assertFalse(d.lastConsumed)
        // LEFT/RIGHT inside the panel navigate tabs & episode columns; BACK closes it.
        d.down(LEFT)
        assertFalse(d.lastConsumed)
        assertEquals(ShortPhase.SIDE_DRAWER, (d.state as RemoteState.ShortFeed).phase)
        d.down(BACK)
        assertEquals(ShortPhase.FEED_PLAYING, (d.state as RemoteState.ShortFeed).phase)
        d.down(BACK)
        assertEquals(RemoteState.BrowseContent, d.state)
        assertEquals(listOf(Effect.ClosePlayer), d.effects)
    }

    @Test
    fun shortFeedMenuTogglesThePanelOncePerPress() {
        val d = Driver(RemoteState.ShortFeed(RemoteState.BrowseContent))
        d.down(MENU).down(MENU, repeat = 1).up(MENU)
        assertEquals(ShortPhase.SIDE_DRAWER, (d.state as RemoteState.ShortFeed).phase)
        d.down(MENU).down(MENU, repeat = 1).up(MENU)
        assertEquals(ShortPhase.FEED_PLAYING, (d.state as RemoteState.ShortFeed).phase)
    }

    @Test
    fun modalBackReturnsToWhereItOpened() {
        val player = RemoteState.LongPlayer(false, RemoteState.BrowseContent)
        val d = Driver(player).intent(UiIntent.OpenModal(ModalKind.PHONE_REMOTE))
        d.down(BACK)
        assertEquals(player, d.state)
    }

    @Test
    fun okOnACardPicksTheRightLayer() {
        fun card(source: Mode, live: Boolean = false, vertical: Boolean = false, episodes: Int = 0) =
            MediaCard(source = source, id = "x", isLive = live, isVertical = vertical, totalEpisodes = episodes)
        assertEquals(OpenAction.LIVE_PLAYER, openActionFor(card(Mode.BILI, live = true)))
        assertEquals(OpenAction.SHORT_FEED, openActionFor(card(Mode.HONGGUO)))
        assertEquals(OpenAction.SHORT_FEED, openActionFor(card(Mode.YOUTUBE, vertical = true)))
        assertEquals(OpenAction.LONG_PLAYER, openActionFor(card(Mode.BILI)))
        assertEquals(OpenAction.DETAIL, openActionFor(card(Mode.BILI, episodes = 12)))
        assertEquals(OpenAction.DETAIL, openActionFor(card(Mode.TVBOX)))
        assertEquals(OpenAction.DETAIL, openActionFor(card(Mode.RENREN)))
    }
}
