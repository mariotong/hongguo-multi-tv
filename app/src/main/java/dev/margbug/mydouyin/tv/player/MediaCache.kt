package dev.margbug.mydouyin.tv.player

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import java.io.File

/**
 * Streams kept on disk, the least recently used going past [MAX_BYTES]: what is preloaded ahead
 * of a feed's next video is written here, and the player reads through it. One for the process,
 * as a folder takes one [SimpleCache].
 */
@OptIn(UnstableApi::class)
internal object MediaCache {
    private const val MAX_BYTES = 256L shl 20

    @Volatile private var cache: SimpleCache? = null

    fun get(context: Context): SimpleCache = cache ?: synchronized(this) {
        cache ?: SimpleCache(
            File(context.cacheDir, "media"),
            LeastRecentlyUsedCacheEvictor(MAX_BYTES),
            StandaloneDatabaseProvider(context.applicationContext),
        ).also { cache = it }
    }
}
