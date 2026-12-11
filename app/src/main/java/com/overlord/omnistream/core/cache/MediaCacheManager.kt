package com.overlord.omnistream.core.cache

import android.content.Context
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import java.io.File

@OptIn(UnstableApi::class)
object MediaCacheManager {
    private var simpleCache: SimpleCache? = null
    private const val MAX_CACHE_SIZE: Long = 1024 * 1024 * 512 // 512 MB LRU 快取
    private var isInitialized = false

    @Synchronized
    fun init(context: Context) {
        if (isInitialized) return
        try {
            val cacheDir = File(context.cacheDir, "omni_media_cache")
            if (!cacheDir.exists()) {
                cacheDir.mkdirs()
            }
            val evictor = LeastRecentlyUsedCacheEvictor(MAX_CACHE_SIZE)
            val databaseProvider = StandaloneDatabaseProvider(context)
            simpleCache = SimpleCache(cacheDir, evictor, databaseProvider)
            isInitialized = true
        } catch (e: Throwable) {
            Log.e("MediaCacheManager", "MediaCacheManager init failed, fallback to direct streaming", e)
            simpleCache = null
            isInitialized = true
        }
    }

    fun getCache(): SimpleCache? = simpleCache

    /**
     * 判斷 SimpleCache 的 key 是否對應指定曲目（同時比對完整 URI 與 Google Drive File ID，
     * 確保無論是 uc?export=download 或 drive/v3 alt=media 快取都能被完整清除）
     */
    internal fun matchesCacheKey(cacheKey: String, mediaUri: String?, mediaId: String?): Boolean {
        if (cacheKey.isBlank()) return false
        if (!mediaUri.isNullOrBlank() && cacheKey == mediaUri) return true
        val driveFileId = extractDriveFileId(mediaId, mediaUri)
        if (!driveFileId.isNullOrBlank() && cacheKey.contains(driveFileId)) return true
        return false
    }

    private fun extractDriveFileId(mediaId: String?, mediaUri: String?): String? {
        if (!mediaId.isNullOrBlank() && mediaId.startsWith("gdrive_")) {
            val id = mediaId.removePrefix("gdrive_").trim()
            if (id.length >= 15) return id
        }
        if (!mediaUri.isNullOrBlank()) {
            val m1 = Regex("[?&]id=([a-zA-Z0-9_-]{15,})").find(mediaUri)
            if (m1 != null) return m1.groupValues[1]
            val m2 = Regex("/files/([a-zA-Z0-9_-]{15,})").find(mediaUri)
            if (m2 != null) return m2.groupValues[1]
        }
        return null
    }

    /**
     * 移除指定曲目清單的音訊磁碟快取（用於雲端資料夾更新/刪除檔案時，避免播到舊版殘留音訊）
     */
    fun evictItems(items: Collection<Pair<String, String?>>): Int {
        val cache = simpleCache ?: return 0
        if (items.isEmpty()) return 0
        var evicted = 0
        try {
            val allKeys = cache.keys.toList()
            for (key in allKeys) {
                val matched = items.any { (mediaId, mediaUri) ->
                    matchesCacheKey(key, mediaUri, mediaId)
                }
                if (matched) {
                    runCatching {
                        cache.removeResource(key)
                        evicted++
                    }
                }
            }
            if (evicted > 0) {
                Log.i("MediaCacheManager", "Evicted $evicted stale media cache entries")
            }
        } catch (e: Throwable) {
            Log.w("MediaCacheManager", "Failed to evict media cache entries", e)
        }
        return evicted
    }

    /**
     * 建立支援邊播邊緩存的 DataSource.Factory (若快取不可用則安全回退至直接串流)
     */
    fun createCacheDataSourceFactory(
        upstreamFactory: DataSource.Factory
    ): DataSource.Factory {
        val cache = simpleCache ?: return upstreamFactory
        return try {
            CacheDataSource.Factory()
                .setCache(cache)
                .setUpstreamDataSourceFactory(upstreamFactory)
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        } catch (e: Throwable) {
            Log.e("MediaCacheManager", "CacheDataSource factory failed, using upstream direct", e)
            upstreamFactory
        }
    }
}

