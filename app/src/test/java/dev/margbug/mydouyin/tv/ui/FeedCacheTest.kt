package dev.margbug.mydouyin.tv.ui

import dev.margbug.mydouyin.tv.core.FeedPage
import dev.margbug.mydouyin.tv.core.MediaCard
import dev.margbug.mydouyin.tv.core.Mode
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FeedCacheTest {
    private fun page(n: Int) = FeedPage(
        items = (0 until n).map { MediaCard(source = Mode.HONGGUO, id = "s$it", title = "剧 $it") },
        nextCursor = "{\"o\":$n}",
        hasMore = true,
    )

    @Test
    fun aReopenedFeedGoesOnFromItsCardsCursorAndFocus() {
        val cache = FeedCache(Files.createTempDirectory("feed").toFile())
        cache.write("hongguo/recommend_account", page(18), focusIndex = 13)
        val hit = cache.read("hongguo/recommend_account")!!
        assertEquals(page(18), hit.page)
        assertEquals(13, hit.focusIndex)
        assertNull(cache.read("hongguo/recommend"))
    }

    @Test
    fun aLongFeedKeepsItsLastCardsAndTheFocusedOne() {
        val cache = FeedCache(Files.createTempDirectory("feed").toFile())
        cache.write("k", page(FeedCache.MAX_ITEMS + 50), focusIndex = 320)
        val hit = cache.read("k")!!
        assertEquals(FeedCache.MAX_ITEMS, hit.page.items.size)
        assertEquals("s320", hit.page.items[hit.focusIndex].id)
    }
}
