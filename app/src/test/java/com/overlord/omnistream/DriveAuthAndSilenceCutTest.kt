package com.overlord.omnistream

import com.overlord.omnistream.data.gdrive.GoogleDriveAuthManager
import com.overlord.omnistream.data.gdrive.GoogleDriveService
import com.overlord.omnistream.data.gdrive.GoogleDriveService.DriveBrowseMode
import com.overlord.omnistream.playback.TrailingSilenceDetector
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

class DriveAuthAndSilenceCutTest {

    // -------------------------------------------------------------------------
    // 1. Google Drive OAuth 安全邊界、使用者資訊解析與錯誤碼診斷
    // -------------------------------------------------------------------------

    @Test
    fun testDriveApiUrlAllowlistPreventsBearerTokenLeakage() {
        assertTrue(GoogleDriveAuthManager.isGoogleDriveApiUrl("https://www.googleapis.com/drive/v3/files/abc?alt=media".toHttpUrl()))
        assertTrue(GoogleDriveAuthManager.isGoogleDriveApiUrl("https://www.googleapis.com/drive/v3/about?fields=user".toHttpUrl()))
        assertTrue(GoogleDriveAuthManager.isGoogleDriveApiUrl("https://www.googleapis.com/drive/v3/files/abc/export?mimeType=text/plain"))

        // 明文 HTTP、YouTube、公開連結與惡意偽裝網址一律禁止附帶 Bearer Token
        assertFalse(GoogleDriveAuthManager.isGoogleDriveApiUrl("http://www.googleapis.com/drive/v3/files/abc?alt=media".toHttpUrl()))
        assertFalse(GoogleDriveAuthManager.isGoogleDriveApiUrl("https://rr1---sn.googlevideo.com/videoplayback?itag=140".toHttpUrl()))
        assertFalse(GoogleDriveAuthManager.isGoogleDriveApiUrl("https://drive.google.com/uc?export=download&id=abc".toHttpUrl()))
        assertFalse(GoogleDriveAuthManager.isGoogleDriveApiUrl("https://evil.example.com/www.googleapis.com/drive/v3/files".toHttpUrl()))
        assertFalse(GoogleDriveAuthManager.isGoogleDriveApiUrl("https://www.googleapis.com/youtube/v3/videos".toHttpUrl()))
    }

    @Test
    fun testDriveAuthInterceptorDoesNotLeakTokenToNonDriveHosts() {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))
            val client = OkHttpClient.Builder()
                .addInterceptor(GoogleDriveAuthManager.createDriveAuthInterceptor { "super_secret_token" })
                .build()

            val resp = client.newCall(Request.Builder().url(server.url("/videoplayback")).build()).execute()
            resp.close()

            val recorded = server.takeRequest()
            assertNull("非 Google Drive v3 API 主機絕不可收到 Authorization 標頭", recorded.getHeader("Authorization"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun testParseDriveAboutUserJsonAndErrorFormatting() {
        val json = """
            {
              "user": {
                "displayName": "Bryant Overlord",
                "emailAddress": "overlordstudio2026@gmail.com"
              }
            }
        """.trimIndent()
        val (email, name) = GoogleDriveAuthManager.parseDriveAboutUserJson(json)
        assertEquals("overlordstudio2026@gmail.com", email)
        assertEquals("Bryant Overlord", name)

        val (emptyEmail, emptyName) = GoogleDriveAuthManager.parseDriveAboutUserJson("{}")
        assertNull(emptyEmail)
        assertNull(emptyName)

        val devErr = GoogleDriveAuthManager.formatAuthorizationError(10)
        assertTrue(devErr.contains("com.overlord.omnistream.v3"))
        assertTrue(devErr.contains("SHA-1"))

        val cancelErr = GoogleDriveAuthManager.formatAuthorizationError(12501)
        assertTrue(cancelErr.contains("取消"))
    }

    // -------------------------------------------------------------------------
    // 2. Google Drive 帳號資料夾瀏覽器（我的雲端硬碟 / 與我共用 / 搜尋 / 401 自動續期）
    // -------------------------------------------------------------------------

    @Test
    fun testBrowseFoldersMyDrivePaginationAndAudioCount() = runBlocking {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                assertEquals("Bearer token_valid_1", request.getHeader("Authorization"))
                assertEquals("true", request.requestUrl?.queryParameter("includeItemsFromAllDrives"))
                assertEquals("true", request.requestUrl?.queryParameter("supportsAllDrives"))

                val pageToken = request.requestUrl?.queryParameter("pageToken")
                return if (pageToken == null) {
                    MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "nextPageToken": "page_2",
                          "files": [
                            {"id": "f_10", "name": "Episode 10", "mimeType": "application/vnd.google-apps.folder"},
                            {"id": "a_1", "name": "01_intro.mp3", "mimeType": "audio/mpeg"},
                            {"id": "doc_1", "name": "notes.pdf", "mimeType": "application/pdf"}
                          ]
                        }
                        """.trimIndent()
                    )
                } else {
                    MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "files": [
                            {"id": "f_2", "name": "Episode 2", "mimeType": "application/vnd.google-apps.folder"},
                            {"id": "a_2", "name": "02_bonus.flac", "mimeType": "application/octet-stream"}
                          ]
                        }
                        """.trimIndent()
                    )
                }
            }
        }
        server.start()
        try {
            val service = GoogleDriveService(tokenProvider = { "token_valid_1" })
            service.baseDriveApiUrl = server.url("/drive/v3/files").toString()

            val res = service.browseFolders(DriveBrowseMode.MY_DRIVE, parentFolderId = "root")
            assertNull(res.errorMessage)
            assertFalse(res.requiresReauth)
            assertEquals(2, res.audioFileCountInFolder)
            assertEquals(listOf("Episode 2", "Episode 10"), res.folders.map { it.name })
            assertEquals(2, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun testBrowseFoldersSharedWithMeAndSearchQueryEscaping() = runBlocking {
        val server = MockWebServer()
        val capturedQueries = mutableListOf<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                capturedQueries.add(request.requestUrl?.queryParameter("q").orEmpty())
                return MockResponse().setResponseCode(200).setBody(
                    """
                    {
                      "files": [
                        {"id": "shared_f1", "name": "Bryant's Podcast", "mimeType": "application/vnd.google-apps.folder"}
                      ]
                    }
                    """.trimIndent()
                )
            }
        }
        server.start()
        try {
            val service = GoogleDriveService(tokenProvider = { "token_ok" })
            service.baseDriveApiUrl = server.url("/drive/v3/files").toString()

            val sharedRes = service.browseFolders(DriveBrowseMode.SHARED_WITH_ME)
            assertEquals(1, sharedRes.folders.size)
            assertTrue(sharedRes.folders[0].isShared)
            assertTrue(capturedQueries[0].contains("sharedWithMe = true"))

            val emptySearch = service.browseFolders(DriveBrowseMode.SEARCH, searchQuery = "   ")
            assertTrue(emptySearch.folders.isEmpty())
            assertEquals(1, server.requestCount) // 空白關鍵字不可發送無意義網路請求

            val searchRes = service.browseFolders(DriveBrowseMode.SEARCH, searchQuery = "Bryant's \\ Mix")
            assertEquals(1, searchRes.folders.size)
            assertTrue(capturedQueries[1].contains("name contains 'Bryant\\'s \\\\ Mix'"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun testBrowseFoldersAndFolderScanAutoRefreshOn401() = runBlocking {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val auth = request.getHeader("Authorization")
                if (auth == "Bearer expired_token") {
                    return MockResponse().setResponseCode(401).setBody("""{"error":{"code":401}}""")
                }
                if (auth == "Bearer refreshed_token") {
                    return MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "files": [
                            {"id": "priv_folder_123456789012345678", "name": "私人音樂庫", "mimeType": "application/vnd.google-apps.folder"},
                            {"id": "priv_track_1234567890123456789", "name": "01_Private.mp3", "mimeType": "audio/mpeg"},
                            {"id": "priv_gdoc_12345678901234567890", "name": "01_Private_歌詞", "mimeType": "application/vnd.google-apps.document"}
                          ]
                        }
                        """.trimIndent()
                    )
                }
                return MockResponse().setResponseCode(403)
            }
        }
        server.start()
        try {
            var refreshCalls = 0
            val service = GoogleDriveService(tokenProvider = { forceRefresh ->
                if (forceRefresh) {
                    refreshCalls++
                    "refreshed_token"
                } else {
                    if (refreshCalls == 0) "expired_token" else "refreshed_token"
                }
            })
            service.baseDriveApiUrl = server.url("/drive/v3/files").toString()
            service.basePublicFolderUrl = server.url("/drive/folders").toString()

            val browse = service.browseFolders(DriveBrowseMode.MY_DRIVE, "root")
            assertNull(browse.errorMessage)
            assertFalse(browse.requiresReauth)
            assertEquals(1, browse.folders.size)
            assertEquals("私人音樂庫", browse.folders[0].name)
            assertEquals(1, refreshCalls)

            // 驗證已授權掃描產生 alt=media 與 Drive v3 GDOC export URL
            val scan = service.fetchFolderAudioFilesWithStatus("priv_folder_123456789012345678", "私人音樂庫")
            assertTrue(scan.isAuthoritative)
            assertEquals(1, scan.items.size)
            assertEquals(
                "https://www.googleapis.com/drive/v3/files/priv_track_1234567890123456789?alt=media",
                scan.items[0].mediaUri
            )
            assertEquals(
                "https://www.googleapis.com/drive/v3/files/priv_gdoc_12345678901234567890/export?mimeType=text/plain",
                scan.items[0].lyricsUri
            )
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun testBrowseFoldersReportsReauthWhenTokenMissingOr401RefreshFails() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(401))
        server.start()
        try {
            val noTokenService = GoogleDriveService(tokenProvider = { null })
            noTokenService.baseDriveApiUrl = server.url("/drive/v3/files").toString()
            val r1 = noTokenService.browseFolders(DriveBrowseMode.MY_DRIVE)
            assertTrue(r1.requiresReauth)
            assertNotNull(r1.errorMessage)

            val deadRefreshService = GoogleDriveService(tokenProvider = { force -> if (force) null else "stale_token" })
            deadRefreshService.baseDriveApiUrl = server.url("/drive/v3/files").toString()
            val r2 = deadRefreshService.browseFolders(DriveBrowseMode.MY_DRIVE)
            assertTrue(r2.requiresReauth)
            assertTrue(r2.errorMessage!!.contains("重新登入"))
        } finally {
            server.shutdown()
        }
    }

    // -------------------------------------------------------------------------
    // 3. 尾段無聲自動切歌偵測器（取代舊版淡入淡出 Crossfade）
    // -------------------------------------------------------------------------

    private fun generateSinePcm16(
        durationMs: Int,
        sampleRate: Int = 44100,
        channels: Int = 2,
        amplitude: Float = 0.35f,
        freqHz: Double = 440.0
    ): ShortArray {
        val frames = (sampleRate * durationMs) / 1000
        val out = ShortArray(frames * channels)
        for (f in 0 until frames) {
            val v = (sin(2.0 * PI * freqHz * f / sampleRate) * amplitude * 32767.0)
                .toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
            for (c in 0 until channels) {
                out[f * channels + c] = v
            }
        }
        return out
    }

    private fun generateSilencePcm16(
        durationMs: Int,
        sampleRate: Int = 44100,
        channels: Int = 2,
        noiseAmp: Int = 20 // 約 -64 dBFS 輕微底噪，應仍判定為無聲
    ): ShortArray {
        val frames = (sampleRate * durationMs) / 1000
        val out = ShortArray(frames * channels)
        for (i in out.indices) {
            out[i] = if (i % 2 == 0) noiseAmp.toShort() else (-noiseAmp).toShort()
        }
        return out
    }

    @Test
    fun testTrailingSilenceCutsCrisplyInNearEndWindowAndOnlyOncePerTrack() {
        val detector = TrailingSilenceDetector()
        detector.resetForTrack("track_1")
        val durationMs = 180_000L
        val musicChunk = generateSinePcm16(durationMs = 500, amplitude = 0.3f)
        val silenceChunk = generateSilencePcm16(durationMs = 500)

        // 先播放 1.5 秒正常有聲音樂
        assertFalse(detector.analyzePcm16(musicChunk, sampleRate = 44100, channelCount = 2, positionMs = 10_000L, durationMs = durationMs))
        assertFalse(detector.analyzePcm16(musicChunk, sampleRate = 44100, channelCount = 2, positionMs = 10_500L, durationMs = durationMs))
        assertFalse(detector.analyzePcm16(musicChunk, sampleRate = 44100, channelCount = 2, positionMs = 170_000L, durationMs = durationMs))

        // 進入尾端 8 秒（<= 12 秒近尾區間，需 1400ms 連續無聲）
        assertFalse(detector.analyzePcm16(silenceChunk, sampleRate = 44100, channelCount = 2, positionMs = 172_000L, durationMs = durationMs)) // 500ms
        assertFalse(detector.analyzePcm16(silenceChunk, sampleRate = 44100, channelCount = 2, positionMs = 172_500L, durationMs = durationMs)) // 1000ms
        assertTrue(
            "尾段連續無聲滿 1.5 秒（>= 1.4 秒）應立即觸發切歌",
            detector.analyzePcm16(silenceChunk, sampleRate = 44100, channelCount = 2, positionMs = 173_000L, durationMs = durationMs)
        )

        // 同一首歌不可重複觸發兩次切歌
        assertFalse(detector.analyzePcm16(silenceChunk, sampleRate = 44100, channelCount = 2, positionMs = 173_500L, durationMs = durationMs))

        // 切至下一首後重設狀態，應可再次正常偵測
        detector.resetForTrack("track_2")
        assertFalse(detector.analyzePcm16(musicChunk, sampleRate = 44100, channelCount = 2, positionMs = 5_000L, durationMs = durationMs))
        assertFalse(detector.analyzePcm16(musicChunk, sampleRate = 44100, channelCount = 2, positionMs = 5_500L, durationMs = durationMs))
        assertFalse(detector.analyzePcm16(silenceChunk, sampleRate = 44100, channelCount = 2, positionMs = 174_000L, durationMs = durationMs))
        assertFalse(detector.analyzePcm16(silenceChunk, sampleRate = 44100, channelCount = 2, positionMs = 174_500L, durationMs = durationMs))
        assertTrue(detector.analyzePcm16(silenceChunk, sampleRate = 44100, channelCount = 2, positionMs = 175_000L, durationMs = durationMs))
    }

    @Test
    fun testMidSongPauseSilentIntroAndSoftNoteNeverTriggerFalseCut() {
        val detector = TrailingSilenceDetector()
        detector.resetForTrack("track_ballad")
        val durationMs = 200_000L
        val musicChunk = generateSinePcm16(durationMs = 600, amplitude = 0.25f)
        val softNoteChunk = generateSinePcm16(durationMs = 200, amplitude = 0.03f) // 約 -30 dBFS 輕柔鋼琴收尾
        val silenceChunk = generateSilencePcm16(durationMs = 1000)

        // 1. 靜音前奏（尚未聽到聲音），即使位置靠近尾端也不得誤切
        assertFalse(detector.analyzePcm16(silenceChunk, sampleRate = 44100, channelCount = 2, positionMs = 192_000L, durationMs = durationMs))
        assertFalse(detector.analyzePcm16(silenceChunk, sampleRate = 44100, channelCount = 2, positionMs = 193_000L, durationMs = durationMs))

        // 播放 1.2 秒正常音樂
        assertFalse(detector.analyzePcm16(musicChunk, sampleRate = 44100, channelCount = 2, positionMs = 20_000L, durationMs = durationMs))
        assertFalse(detector.analyzePcm16(musicChunk, sampleRate = 44100, channelCount = 2, positionMs = 20_600L, durationMs = durationMs))

        // 2. 歌曲中段長達 3 秒戲劇性停頓（剩餘 100 秒，在尾段區間之外）-> 絕不可切歌
        assertFalse(detector.analyzePcm16(silenceChunk, sampleRate = 44100, channelCount = 2, positionMs = 100_000L, durationMs = durationMs))
        assertFalse(detector.analyzePcm16(silenceChunk, sampleRate = 44100, channelCount = 2, positionMs = 101_000L, durationMs = durationMs))
        assertFalse(detector.analyzePcm16(silenceChunk, sampleRate = 44100, channelCount = 2, positionMs = 102_000L, durationMs = durationMs))
        assertEquals(0L, detector.getContinuousSilenceMs())

        // 3. 尾段出現 1 秒安靜後又響起輕柔鋼琴音符 -> 無聲累計必須歸零，不可提前切斷
        assertFalse(detector.analyzePcm16(silenceChunk, sampleRate = 44100, channelCount = 2, positionMs = 190_000L, durationMs = durationMs))
        assertFalse(detector.analyzePcm16(softNoteChunk, sampleRate = 44100, channelCount = 2, positionMs = 191_000L, durationMs = durationMs))
        assertEquals(0L, detector.getContinuousSilenceMs())
        assertFalse(detector.analyzePcm16(silenceChunk, sampleRate = 44100, channelCount = 2, positionMs = 191_200L, durationMs = durationMs))
    }

    @Test
    fun testFarTailWindowRequiresLongerSilenceAndSeekFlushesSilence() {
        val detector = TrailingSilenceDetector()
        detector.resetForTrack("yt_mv_long_outro")
        val durationMs = 200_000L
        val musicChunk = generateSinePcm16(durationMs = 1200, amplitude = 0.4f)
        val silence1s = generateSilencePcm16(durationMs = 1000)

        assertFalse(detector.analyzePcm16(musicChunk, sampleRate = 44100, channelCount = 2, positionMs = 30_000L, durationMs = durationMs))

        // 剩餘 22 秒（12~30 秒遠尾區間，需 2.5 秒連續無聲）：2 秒停頓不切歌，第 3 秒才切歌
        assertFalse(detector.analyzePcm16(silence1s, sampleRate = 44100, channelCount = 2, positionMs = 178_000L, durationMs = durationMs))
        assertFalse(detector.analyzePcm16(silence1s, sampleRate = 44100, channelCount = 2, positionMs = 179_000L, durationMs = durationMs))

        // 若使用者中途 Seek，onFlush 必須清空累計無聲
        detector.onFlush()
        assertEquals(0L, detector.getContinuousSilenceMs())

        assertFalse(detector.analyzePcm16(silence1s, sampleRate = 44100, channelCount = 2, positionMs = 178_000L, durationMs = durationMs))
        assertFalse(detector.analyzePcm16(silence1s, sampleRate = 44100, channelCount = 2, positionMs = 179_000L, durationMs = durationMs))
        assertTrue(detector.analyzePcm16(silence1s, sampleRate = 44100, channelCount = 2, positionMs = 180_000L, durationMs = durationMs))
    }

    @Test
    fun testByteBufferAnalysisDoesNotMutateBufferPositionAndSupportsFloatPcm() {
        val detector = TrailingSilenceDetector()
        detector.resetForTrack("float_track")
        val durationMs = 120_000L

        // 16-bit ByteBuffer 驗證 position 保持不動
        val pcm16 = generateSinePcm16(durationMs = 1200, amplitude = 0.4f)
        val bb16 = ByteBuffer.allocate(pcm16.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (s in pcm16) bb16.putShort(s)
        bb16.flip()
        val initialPos16 = bb16.position()
        val initialLimit16 = bb16.limit()

        assertFalse(detector.analyzePcm16Buffer(bb16, sampleRate = 44100, channelCount = 2, positionMs = 10_000L, durationMs = durationMs))
        assertEquals("不可修改呼叫端 16-bit ByteBuffer position", initialPos16, bb16.position())
        assertEquals(initialLimit16, bb16.limit())

        // 32-bit Float PCM 靜音緩衝區驗證
        val frames = 44100 * 1500 / 1000 // 1.5 秒靜音
        val bbFloat = ByteBuffer.allocate(frames * 2 * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames * 2) bbFloat.putFloat(0.0005f)
        bbFloat.flip()
        val initialPosF = bbFloat.position()

        assertTrue(detector.analyzePcmFloatBuffer(bbFloat, sampleRate = 44100, channelCount = 2, positionMs = 114_000L, durationMs = durationMs))
        assertEquals("不可修改呼叫端 Float ByteBuffer position", initialPosF, bbFloat.position())
    }
}
