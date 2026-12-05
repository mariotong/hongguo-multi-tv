package dev.margbug.mydouyin.tv.ui

import dev.margbug.mydouyin.tv.core.FeedPage
import java.io.File
import kotlinx.serialization.Serializable

/**
 * Feeds kept on disk across app starts, so a channel opened again shows the cards already loaded
 * and the one last focused, and pages on from its saved cursor, instead of loading from the top.
 */
internal class FeedCache(root: File) {
    private val files = ResponseCache(File(root, "feed-cache"), maxFiles = 64)

    @Serializable
    data class Entry(val page: FeedPage, val focusIndex: Int = 0, val savedAt: Long = 0)

    /** The saved feed under [key], unless older than [MAX_AGE_MS] or unreadable. Blocking IO. */
    fun read(key: String): Entry? =
        files.read(key, Entry.serializer())?.takeIf { System.currentTimeMillis() - it.savedAt in 0 until MAX_AGE_MS }

    /** Saves [page] under [key], keeping its last [MAX_ITEMS] cards. Blocking IO. */
    fun write(key: String, page: FeedPage, focusIndex: Int) {
        val drop = (page.items.size - MAX_ITEMS).coerceAtLeast(0)
        files.write(
            key,
            Entry.serializer(),
            Entry(
                page = if (drop > 0) page.copy(items = page.items.drop(drop)) else page,
                focusIndex = (focusIndex - drop).coerceAtLeast(0),
                savedAt = System.currentTimeMillis(),
            ),
        )
    }

    /** Drops the feed under [key]. Blocking IO. */
    fun remove(key: String) = files.remove(key)

    /** Drops every feed whose key starts with [prefix]. Blocking IO. */
    fun removeAll(prefix: String) = files.removeAll(prefix)

    companion object {
        /** Past a day the saved cursor and cards are too old to go on from; the feed loads afresh. */
        const val MAX_AGE_MS = 24L * 60 * 60 * 1000
        const val MAX_ITEMS = 300
    }
}
