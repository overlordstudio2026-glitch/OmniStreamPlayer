package com.overlord.omnistream

import android.app.Application
import android.util.Log
import coil.ImageLoader
import coil.ImageLoaderFactory
import com.overlord.omnistream.core.CrashHandler
import com.overlord.omnistream.core.cache.ImageCacheManager
import com.overlord.omnistream.core.cache.MediaCacheManager
import com.overlord.omnistream.data.gdrive.GoogleDriveAuthManager
import com.overlord.omnistream.data.local.AppDatabase
import com.overlord.omnistream.data.lyrics.LyricsManager
import com.overlord.omnistream.data.repository.PlayerRepository
import com.overlord.omnistream.data.sponsorblock.SponsorBlockManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

class OmniStreamApp : Application(), ImageLoaderFactory {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun newImageLoader(): ImageLoader =
        ImageCacheManager.getImageLoader(this, authenticatedDriveOkHttpClient)

    val driveAuthManager: GoogleDriveAuthManager by lazy {
        GoogleDriveAuthManager(this).also { auth ->
            auth.onTokenChanged = { token ->
                runCatching { repository.gdriveService.currentAccessToken = token }
            }
        }
    }

    /**
     * 專為 ExoPlayer 與 Coil 共用的 OkHttpClient：
     * 僅對 `https://www.googleapis.com/drive/v3/...` 自動注入 Bearer Token 並於 401 時靜默續期，
     * 絕不對 YouTube 或其他第三方主機附帶 Google 授權標頭。
     */
    val authenticatedDriveOkHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .addInterceptor(driveAuthManager.createAuthInterceptor())
            .authenticator(driveAuthManager.createTokenAuthenticator())
            .build()
    }

    val database: AppDatabase by lazy {
        AppDatabase.getInstance(this)
    }

    val repository: PlayerRepository by lazy {
        PlayerRepository(this, database, lyricsManager, driveAuthManager)
    }

    val sponsorBlockManager: SponsorBlockManager by lazy {
        SponsorBlockManager()
    }

    val lyricsManager: LyricsManager by lazy {
        LyricsManager(
            tokenProvider = { forceRefresh -> driveAuthManager.getAccessToken(forceRefresh) }
        )
    }

    override fun onCreate() {
        super.onCreate()
        instance = this

        // 0. 安裝全域崩潰攔截器 (防止靜默閃退，提供可視化診斷介面)
        CrashHandler.init(this)

        // 1. 安全預熱快取與資料庫，若發生未預期異常立即喚起 CrashActivity 呈現真實根因
        try {
            database
            repository
            MediaCacheManager.init(this)
            appScope.launch {
                ImageCacheManager.pruneIfNeeded(this@OmniStreamApp)
            }
            appScope.launch {
                runCatching { driveAuthManager.restoreSessionSilently() }
            }
        } catch (t: Throwable) {
            Log.e("OmniStreamApp", "Fatal initialization error during startup", t)
            CrashHandler.showCrash(this, t)
        }
    }

    companion object {
        lateinit var instance: OmniStreamApp
            private set
    }
}
