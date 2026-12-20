package com.medatlas.app

import android.content.Context
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import java.io.File

/**
 * Private disk cache (app-এর নিজের cacheDir — file manager/gallery দেখতে
 * পায় না): একবার load হওয়া অংশ disk-এ থাকে, তাই পেছনে seek করলে
 * (যেমন ১৫ মিনিট থেকে ১০ মিনিটে) network থেকে আবার load হয় না,
 * cache থেকেই সাথে সাথে চলে। Pause দিয়ে রাখলেও সামনে load হওয়া
 * অংশ এখানে জমা থাকে।
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
object VideoCache {
    @Volatile private var cache: SimpleCache? = null

    private fun get(ctx: Context): SimpleCache {
        cache?.let { return it }
        return synchronized(this) {
            cache ?: SimpleCache(
                File(ctx.applicationContext.cacheDir, "video-cache"),
                LeastRecentlyUsedCacheEvictor(512L * 1024 * 1024),
                StandaloneDatabaseProvider(ctx.applicationContext)
            ).also { cache = it }
        }
    }

    /** HTTP stream-এর জন্য cache-সহ data source factory। */
    fun factory(ctx: Context): DataSource.Factory {
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(OkDownloader.UA).setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(8_000).setReadTimeoutMs(8_000)
        return CacheDataSource.Factory()
            .setCache(get(ctx))
            .setUpstreamDataSourceFactory(http)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }
}
