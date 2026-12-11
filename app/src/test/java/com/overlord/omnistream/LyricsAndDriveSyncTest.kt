package com.overlord.omnistream

import com.overlord.omnistream.core.cache.MediaCacheManager
import com.overlord.omnistream.core.model.MediaSourceType
import com.overlord.omnistream.core.model.PlaylistItem
import com.overlord.omnistream.data.gdrive.GoogleDriveService
import com.overlord.omnistream.data.local.entity.PlaybackStateEntity
import com.overlord.omnistream.data.local.entity.PlaylistGroupEntity
import com.overlord.omnistream.data.local.entity.PlaylistItemEntity
import com.overlord.omnistream.data.lyrics.LyricsManager
import com.overlord.omnistream.data.repository.PlayerRepository
import com.overlord.omnistream.data.youtube.YouTubeAudioExtractor
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test
import org.schabi.newpipe.extractor.downloader.Request as NpRequest
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import java.nio.charset.Charset

class LyricsAndDriveSyncTest {

    @Test
    fun testDriveV3JsonParsingWithMultipleSubtitleFormatsAndAudioPrefix() {
        val service = GoogleDriveService()
        val sampleJson = """
            {
              "files": [
                {"id": "1aaaaaaaaaaaaaaaaaaaaaaaaaa", "name": "01_你的身影_20251010_Fin.mp3", "mimeType": "audio/mpeg"},
                {"id": "1bbbbbbbbbbbbbbbbbbbbbbbbbb", "name": "01_你的身影_歌詞.txt", "mimeType": "text/plain"},
                {"id": "1cccccccccccccccccccccccccc", "name": "01_你的身影_20251010_Fin.lrc", "mimeType": "application/octet-stream"},
                {"id": "1dddddddddddddddddddddddddd", "name": "overlord_founders_audio_ep98_20260701_1600.mp3", "mimeType": "audio/mpeg"},
                {"id": "1eeeeeeeeeeeeeeeeeeeeeeeeee", "name": "overlord_founders_ep98_20260701_1600.srt", "mimeType": "application/x-subrip"},
                {"id": "1ffffffffffffffffffffffffff", "name": "02_demo.m4a", "mimeType": "audio/mp4"},
                {"id": "1gggggggggggggggggggggggggg", "name": "02_demo.vtt", "mimeType": "text/vtt"}
              ]
            }
        """.trimIndent()

        val result = mutableListOf<PlaylistItem>()
        val lyricFiles = mutableListOf<GoogleDriveService.Companion.SidecarFile>()
        val imageFiles = mutableListOf<GoogleDriveService.Companion.SidecarFile>()

        service.parseDriveV3ResponseJson(sampleJson, "folder123", "TestFolder", null, result, lyricFiles, imageFiles)
        GoogleDriveService.attachMatchingSidecars(result, lyricFiles, imageFiles)

        assertEquals(3, result.size)
        assertEquals(4, lyricFiles.size)

        val track1 = result.first { it.title.startsWith("01_") }
        // .lrc 必須優先於 _歌詞.txt 被配對
        assertEquals("https://drive.google.com/uc?export=download&id=1cccccccccccccccccccccccccc", track1.lyricsUri)

        val trackEp98 = result.first { it.title.contains("ep98") }
        // 必須成功跨越 "audio_" 差異並配對 .srt 字幕
        assertEquals("https://drive.google.com/uc?export=download&id=1eeeeeeeeeeeeeeeeeeeeeeeeee", trackEp98.lyricsUri)

        val track2 = result.first { it.title.startsWith("02_") }
        assertEquals("https://drive.google.com/uc?export=download&id=1gggggggggggggggggggggggggg", track2.lyricsUri)
    }

    @Test
    fun testPublicHtmlIvdJsonWithNullMimeAndFullwidthUnderscore() {
        val service = GoogleDriveService()
        // 模擬真實 Google Drive HTML 的 window['_DRIVE_ivd'] 結構：第 4 欄 MIME 為 null，且包含中文與全形底線
        val innerJson = """[["dummy",["11_你的身影 _20260215日文版＿ok.mp3","audio/mpeg"]],["1xxxxxxxxxxxxxxxxxxxxxxxxxx",["folder123"],"11_你的身影 _20260215日文版＿ok.mp3","audio/mpeg",0],["1yyyyyyyyyyyyyyyyyyyyyyyyyy",["folder123"],"11_你的身影 _20260215日文版＿ok.lrc",null,0],["1zzzzzzzzzzzzzzzzzzzzzzzzzz",["folder123"],"11_你的身影_日文版_歌詞.txt","text/plain",0]]"""
        val escaped = innerJson.replace("\"", "\\x22").replace("[", "\\x5b").replace("]", "\\x5d")
        val fakeHtml = "<html><script>window['_DRIVE_ivd'] = '$escaped';</script></html>"

        val result = mutableListOf<PlaylistItem>()
        val lyricFiles = mutableListOf<GoogleDriveService.Companion.SidecarFile>()
        val imageFiles = mutableListOf<GoogleDriveService.Companion.SidecarFile>()

        service.parsePublicHtmlFolder(fakeHtml, "folder123", "Music", result, lyricFiles, imageFiles)
        GoogleDriveService.attachMatchingSidecars(result, lyricFiles, imageFiles)

        assertEquals(1, result.size)
        assertEquals(2, lyricFiles.size)
        // null MIME 的 .lrc 絕不可被丟棄，且優先級高於 .txt
        assertEquals("https://drive.google.com/uc?export=download&id=1yyyyyyyyyyyyyyyyyyyyyyyyyy", result[0].lyricsUri)
    }

    @Test
    fun testPublicHtmlDomFallbackWithNestedTagsAndTypeSuffixes() {
        val service = GoogleDriveService()
        val fakeHtml = """
            <div data-id="1aaaaaaaaaaaaaaaaaaaaaaaaaa" class="card">
                <div class="inner"><span data-tooltip="04_降龍十八掌_20260928_1545_ok_Fin.mp3 Audio"></span></div>
            </div>
            <div data-id="1bbbbbbbbbbbbbbbbbbbbbbbbbb" class="card">
                <div class="inner"><span data-tooltip="04_降龍十八掌_20260928_1545_ok_Fin.lrc 文字"></span></div>
            </div>
        """.trimIndent()

        val result = mutableListOf<PlaylistItem>()
        val lyricFiles = mutableListOf<GoogleDriveService.Companion.SidecarFile>()
        val imageFiles = mutableListOf<GoogleDriveService.Companion.SidecarFile>()

        service.parsePublicHtmlFolder(fakeHtml, "folder123", "Music", result, lyricFiles, imageFiles)
        GoogleDriveService.attachMatchingSidecars(result, lyricFiles, imageFiles)

        assertEquals(1, result.size)
        assertEquals(1, lyricFiles.size)
        assertEquals("https://drive.google.com/uc?export=download&id=1bbbbbbbbbbbbbbbbbbbbbbbbbb", result[0].lyricsUri)
    }

    @Test
    fun testLyricsManagerHttpRedirectAndUtf8Bom() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val lrcContent = "\uFEFF[ti:你的身影]\n[00:12.40]思念是厚重的烏雲\n[00:15.80]悄然地 在心中下雨\n"
            server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", server.url("/download/actual.lrc")))
            server.enqueue(MockResponse().setResponseCode(200).setBody(lrcContent))

            val manager = LyricsManager()
            val lines = manager.fetchLyrics(
                cacheKey = "test_redirect_1",
                trackTitle = "你的身影",
                lyricsUri = server.url("/uc?export=download&id=1111").toString()
            )
            assertEquals(2, lines.size)
            assertEquals(12400L, lines[0].timestampMs)
            assertEquals("思念是厚重的烏雲", lines[0].text)
            assertNull(manager.getLastError("test_redirect_1"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun testLyricsManagerDiagnosticsOnHtmlBlockPage() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(200).setBody("<!DOCTYPE html><html><body>Sign in</body></html>"))

            val manager = LyricsManager()
            val lines = manager.fetchLyrics(
                cacheKey = "gdrive_fail_test",
                trackTitle = "01_你的身影",
                lyricsUri = server.url("/file.lrc").toString()
            )
            assertTrue(lines.isEmpty())
            val err = manager.getLastError("gdrive_fail_test")
            assertNotNull(err)
            assertTrue(err!!.contains("HTML"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun testLyricsManagerFormatsSrtVttAssAndBig5() {
        val manager = LyricsManager()

        // 1. Big5 位元組解碼檢查
        val big5Text = "[00:05.00]繁體中文測試歌詞\n"
        val big5Bytes = big5Text.toByteArray(Charset.forName("Big5"))
        val decoded = LyricsManager.decodeBytesSmartly(big5Bytes)
        assertTrue(decoded.contains("繁體中文測試歌詞"))

        // 2. SRT 格式解析
        val srt = """
            1
            00:01:02,500 --> 00:01:05,000
            第一句字幕測試

            2
            00:01:06,200 --> 00:01:09,000
            第二句字幕測試
        """.trimIndent()
        val srtLines = manager.parseAnyLyricsFormat(srt)
        assertEquals(2, srtLines.size)
        assertEquals(62500L, srtLines[0].timestampMs)
        assertEquals("第一句字幕測試", srtLines[0].text)

        // 3. WebVTT (.vtt) 格式解析 (含無小時格式與標籤去除)
        val vtt = """
            WEBVTT

            00:10.500 --> 00:13.000
            <b>WebVTT 字幕一</b>

            01:02.000 --> 01:05.500
            <i>WebVTT 字幕二</i>
        """.trimIndent()
        val vttLines = manager.parseAnyLyricsFormat(vtt)
        assertEquals(2, vttLines.size)
        assertEquals(10500L, vttLines[0].timestampMs)
        assertEquals("WebVTT 字幕一", vttLines[0].text)
        assertEquals(62000L, vttLines[1].timestampMs)

        // 4. ASS / SSA 特效字幕解析
        val ass = """
            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:15.20,0:00:18.50,Default,,0,0,0,,{\fad(200,200)}ASS 特效歌詞\N第二行
        """.trimIndent()
        val assLines = manager.parseAnyLyricsFormat(ass)
        assertEquals(1, assLines.size)
        assertEquals(15200L, assLines[0].timestampMs)
        assertEquals("ASS 特效歌詞 第二行", assLines[0].text)
    }

    @Test
    fun testCompanyStructuredTxtDynamicMapping() {
        val manager = LyricsManager()
        val rawTxt = """
            [intro]

            [Verse 1]
            思念是厚重的烏雲
            悄然地 在心中下雨

            [Chorus]
            青春的腳印 說好並肩而行
        """.trimIndent()
        val lines = manager.parseAnyLyricsFormat(rawTxt, durationSec = 200L)
        assertTrue(lines.size >= 4)
        assertTrue(lines[0].text.contains("間奏"))
        assertTrue(lines.last().timestampMs in 60_000L..190_000L)
    }

    @Test
    fun testLyricsManagerSyncInvalidationAndForceRefreshWithSameUri() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val uri = server.url("/uc?export=download&id=same_file_id_12345").toString()
            server.enqueue(MockResponse().setResponseCode(200).setBody("[00:01.00]舊版雲端歌詞\n"))
            server.enqueue(MockResponse().setResponseCode(200).setBody("[00:01.00]新版已更新雲端歌詞\n"))
            server.enqueue(MockResponse().setResponseCode(200).setBody("[00:01.00]第三次強制重抓歌詞\n"))

            val manager = LyricsManager()
            val initialGen = manager.syncGeneration.value

            // 1. 首次讀取舊版
            val v1 = manager.fetchLyrics(cacheKey = "gdrive_same_1", trackTitle = "Test", lyricsUri = uri)
            assertEquals("舊版雲端歌詞", v1.first().text)

            // 2. 未同步時應命中記憶體快取（不會多打一次 HTTP）
            val cached = manager.fetchLyrics(cacheKey = "gdrive_same_1", trackTitle = "Test", lyricsUri = uri)
            assertEquals("舊版雲端歌詞", cached.first().text)
            assertEquals(1, server.requestCount)

            // 3. 模擬雲端資料夾同步完成 -> 清除快取並遞增 syncGeneration
            manager.invalidateTracksForSync(listOf("gdrive_same_1"))
            assertEquals(initialGen + 1L, manager.syncGeneration.value)

            val v2 = manager.fetchLyrics(cacheKey = "gdrive_same_1", trackTitle = "Test", lyricsUri = uri)
            assertEquals("新版已更新雲端歌詞", v2.first().text)
            assertEquals(2, server.requestCount)

            // 驗證 HTTP 請求帶有 no-cache Header，防止快取回傳舊檔
            server.takeRequest() // req 1
            val req2 = server.takeRequest()
            assertTrue(req2.getHeader("Cache-Control")?.contains("no-cache") == true)

            // 4. forceRefresh = true 應直接跳過記憶體快取重抓
            val v3 = manager.fetchLyrics(cacheKey = "gdrive_same_1", trackTitle = "Test", lyricsUri = uri, forceRefresh = true)
            assertEquals("第三次強制重抓歌詞", v3.first().text)
            assertEquals(3, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun testRecursiveSubfolderScanMergesIntoParentFolderPlaylist() = runBlocking {
        val server = MockWebServer()
        val rootId = "root_folder_12345678901234567890"
        val subAId = "sub_folder_A_123456789012345678"
        val subBId = "sub_folder_B_123456789012345678"
        val nestedCId = "nested_folder_C_123456789012345"

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val q = request.requestUrl?.queryParameter("q").orEmpty()
                return when {
                    q.contains(rootId) -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "files": [
                            {"id": "$subAId", "name": "Album_CD1", "mimeType": "application/vnd.google-apps.folder"},
                            {"id": "$subBId", "name": "Album_CD2", "mimeType": "application/vnd.google-apps.folder"}
                          ]
                        }
                        """.trimIndent()
                    )
                    q.contains(subAId) -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "files": [
                            {"id": "track_a1_123456789012345678901", "name": "01_Alpha.mp3", "mimeType": "audio/mpeg"},
                            {"id": "lyric_a1_123456789012345678901", "name": "01_Alpha.lrc", "mimeType": "application/octet-stream"},
                            {"id": "$nestedCId", "name": "Bonus", "mimeType": "application/vnd.google-apps.folder"}
                          ]
                        }
                        """.trimIndent()
                    )
                    q.contains(subBId) -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "files": [
                            {"id": "track_b1_123456789012345678901", "name": "02_Beta.m4a", "mimeType": "audio/mp4"},
                            {"id": "lyric_b1_123456789012345678901", "name": "02_Beta.srt", "mimeType": "application/x-subrip"}
                          ]
                        }
                        """.trimIndent()
                    )
                    q.contains(nestedCId) -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "files": [
                            {"id": "track_c1_123456789012345678901", "name": "03_Gamma_Bonus.mp3", "mimeType": "audio/mpeg"}
                          ]
                        }
                        """.trimIndent()
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val service = GoogleDriveService()
            service.baseDriveApiUrl = server.url("/drive/v3/files").toString()
            service.basePublicFolderUrl = server.url("/drive/folders").toString()

            val items = service.fetchFolderAudioFiles(rootId, "霸王色母資料夾")

            assertEquals(3, items.size)
            assertEquals("01_Alpha", items[0].title)
            assertEquals("02_Beta", items[1].title)
            assertEquals("03_Gamma_Bonus", items[2].title)

            // 皆歸屬於母資料夾 rootId，且 artist 帶有母資料夾名稱
            assertTrue(items.all { it.driveFolderId == rootId })
            assertTrue(items.all { it.artist.contains("霸王色母資料夾") })

            // 子資料夾內的對應字幕亦須精準配對
            assertEquals("https://drive.google.com/uc?export=download&id=lyric_a1_123456789012345678901", items[0].lyricsUri)
            assertEquals("https://drive.google.com/uc?export=download&id=lyric_b1_123456789012345678901", items[1].lyricsUri)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun testPublicHtmlSubfolderDiscoveryInIvdAndDom() {
        val service = GoogleDriveService()

        // 1. IVD JSON 僅含子資料夾、無根層音訊時，不可遺漏 subfolders
        val innerJson = """[["sub_ivd_folder_123456789012345",["root_parent_12345678901234567"],"CD1_子資料夾","application/vnd.google-apps.folder",0]]"""
        val escaped = innerJson.replace("\"", "\\x22").replace("[", "\\x5b").replace("]", "\\x5d")
        val ivdHtml = "<html><script>window['_DRIVE_ivd'] = '$escaped';</script></html>"

        val ivdAudio = mutableListOf<PlaylistItem>()
        val ivdLyrics = mutableListOf<GoogleDriveService.Companion.SidecarFile>()
        val ivdImages = mutableListOf<GoogleDriveService.Companion.SidecarFile>()
        val ivdSubfolders = mutableListOf<GoogleDriveService.Companion.SubfolderEntry>()
        service.parsePublicHtmlFolder(ivdHtml, "root_parent_12345678901234567", "Parent", ivdAudio, ivdLyrics, ivdImages, ivdSubfolders)

        assertTrue(ivdAudio.isEmpty())
        assertEquals(1, ivdSubfolders.size)
        assertEquals("sub_ivd_folder_123456789012345", ivdSubfolders[0].id)
        assertEquals("CD1_子資料夾", ivdSubfolders[0].name)

        // 2. DOM 備援掃描資料夾節點 ("Google 雲端硬碟資料夾")
        val domHtml = """
            <div data-id="sub_dom_folder_123456789012345" class="card">
                <div class="inner"><span data-tooltip="CD2_實況錄音 Google 雲端硬碟資料夾"></span></div>
            </div>
        """.trimIndent()
        val domAudio = mutableListOf<PlaylistItem>()
        val domLyrics = mutableListOf<GoogleDriveService.Companion.SidecarFile>()
        val domImages = mutableListOf<GoogleDriveService.Companion.SidecarFile>()
        val domSubfolders = mutableListOf<GoogleDriveService.Companion.SubfolderEntry>()
        service.parsePublicHtmlFolder(domHtml, "root_parent_12345678901234567", "Parent", domAudio, domLyrics, domImages, domSubfolders)

        assertEquals(1, domSubfolders.size)
        assertEquals("sub_dom_folder_123456789012345", domSubfolders[0].id)
        assertEquals("CD2_實況錄音", domSubfolders[0].name)
    }

    @Test
    fun testReconcileFolderSyncRemovesStaleFilesAndPreservesOtherSources() {
        val folderA = "folder_A_12345678901234567890"
        val folderB = "folder_B_12345678901234567890"
        val groupId = "grp_music"

        val existing = listOf(
            // 舊版已從雲端資料夾 A 刪除的檔案 -> 必須被移除
            PlaylistItemEntity(
                id = "gdrive_old_track_111111111111111",
                title = "01_舊歌_v1",
                artist = "霸王色音樂",
                durationMs = 0L,
                mediaUri = "https://drive.google.com/uc?export=download&id=old_track_111111111111111",
                sourceType = MediaSourceType.GDRIVE.name,
                artworkUri = "https://drive.google.com/uc?export=download&id=old_art_111111111111111",
                lyricsUri = null,
                driveFolderId = folderA,
                ytChannelId = null,
                sortOrder = 1,
                addedTime = 100L,
                playlistGroupId = groupId
            ),
            // 留存於資料夾 A 但已更名與更新歌詞的檔案 -> 必須就地更新標題與歌詞
            PlaylistItemEntity(
                id = "gdrive_keep_track_22222222222222",
                title = "02_舊標題",
                artist = "霸王色音樂",
                durationMs = 0L,
                mediaUri = "https://drive.google.com/uc?export=download&id=keep_track_22222222222222",
                sourceType = MediaSourceType.GDRIVE.name,
                artworkUri = null,
                lyricsUri = null,
                driveFolderId = folderA,
                ytChannelId = null,
                sortOrder = 2,
                addedTime = 100L,
                playlistGroupId = groupId
            ),
            // 同群組中的 YouTube 曲目 -> 絕不可被誤刪
            PlaylistItemEntity(
                id = "yt_abcdef12345",
                title = "YouTube 留存曲",
                artist = "YT",
                durationMs = 0L,
                mediaUri = "https://youtube.com/watch?v=abcdef12345",
                sourceType = MediaSourceType.YOUTUBE.name,
                artworkUri = null,
                lyricsUri = null,
                driveFolderId = null,
                ytChannelId = "ch_1",
                sortOrder = 3,
                addedTime = 100L,
                playlistGroupId = groupId
            ),
            // 同群組中屬於另一個已訂閱雲端資料夾 B 的曲目 -> 絕不可被資料夾 A 的同步誤刪
            PlaylistItemEntity(
                id = "gdrive_other_folder_333333333333",
                title = "資料夾B的歌",
                artist = "資料夾B",
                durationMs = 0L,
                mediaUri = "https://drive.google.com/uc?export=download&id=other_folder_333333333333",
                sourceType = MediaSourceType.GDRIVE.name,
                artworkUri = null,
                lyricsUri = null,
                driveFolderId = folderB,
                ytChannelId = null,
                sortOrder = 4,
                addedTime = 100L,
                playlistGroupId = groupId
            )
        )

        val remoteFiles = listOf(
            PlaylistItem(
                id = "gdrive_keep_track_22222222222222",
                title = "02_新版標題",
                artist = "霸王色音樂",
                mediaUri = "https://drive.google.com/uc?export=download&id=keep_track_22222222222222",
                sourceType = MediaSourceType.GDRIVE,
                lyricsUri = "https://drive.google.com/uc?export=download&id=new_lrc_222222222222222",
                driveFolderId = folderA
            ),
            PlaylistItem(
                id = "gdrive_new_track_444444444444444",
                title = "01_新歌_v2",
                artist = "霸王色音樂",
                mediaUri = "https://drive.google.com/uc?export=download&id=new_track_444444444444444",
                sourceType = MediaSourceType.GDRIVE,
                driveFolderId = folderA
            )
        )

        val plan = PlayerRepository.reconcileFolderSync(
            groupId = groupId,
            folderId = folderA,
            remoteFiles = remoteFiles,
            isAuthoritative = true,
            allExistingEntities = existing,
            otherSubscribedFolderIds = setOf(folderB)
        )

        assertEquals(1, plan.removedCount)
        assertEquals(listOf("gdrive_old_track_111111111111111"), plan.removedEntities.map { it.id })
        assertEquals(1, plan.addedCount)
        assertEquals(1, plan.metadataUpdatedCount)

        val finalIds = plan.reorderedTargetGroupEntities.map { it.id }.toSet()
        assertFalse(finalIds.contains("gdrive_old_track_111111111111111"))
        assertTrue(finalIds.contains("gdrive_new_track_444444444444444"))
        assertTrue(finalIds.contains("gdrive_keep_track_22222222222222"))
        assertTrue(finalIds.contains("yt_abcdef12345"))
        assertTrue(finalIds.contains("gdrive_other_folder_333333333333"))

        val updatedKeep = plan.reorderedTargetGroupEntities.first { it.id == "gdrive_keep_track_22222222222222" }
        assertEquals("02_新版標題", updatedKeep.title)
        assertEquals("https://drive.google.com/uc?export=download&id=new_lrc_222222222222222", updatedKeep.lyricsUri)
    }

    @Test
    fun testReconcileFolderSyncDoesNotDeleteWhenFetchNotAuthoritative() {
        val folderA = "folder_A_12345678901234567890"
        val existing = listOf(
            PlaylistItemEntity(
                id = "gdrive_keep_track_22222222222222",
                title = "01_現有曲目",
                artist = "霸王色",
                durationMs = 0L,
                mediaUri = "https://drive.google.com/uc?export=download&id=keep_track_22222222222222",
                sourceType = MediaSourceType.GDRIVE.name,
                artworkUri = null,
                lyricsUri = null,
                driveFolderId = folderA,
                ytChannelId = null,
                sortOrder = 1,
                addedTime = 100L,
                playlistGroupId = "grp_music"
            )
        )

        // 模擬網路中斷或子資料夾讀取失敗（isAuthoritative = false）時，絕不可誤刪現有清單
        val plan = PlayerRepository.reconcileFolderSync(
            groupId = "grp_music",
            folderId = folderA,
            remoteFiles = emptyList(),
            isAuthoritative = false,
            allExistingEntities = existing,
            otherSubscribedFolderIds = emptySet()
        )

        assertEquals(0, plan.removedCount)
        assertEquals(1, plan.reorderedTargetGroupEntities.size)
    }

    @Test
    fun testFetchFolderAudioFilesWithStatusAuthoritativeFlags() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val service = GoogleDriveService()
            service.baseDriveApiUrl = server.url("/drive/v3/files").toString()
            service.basePublicFolderUrl = server.url("/drive/folders").toString()

            // 1. 合法空資料夾 JSON -> isAuthoritative 應為 true
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"files": []}"""))
            val emptyOk = service.fetchFolderAudioFilesWithStatus("folder_empty_12345678901234567", "Empty")
            assertTrue(emptyOk.isAuthoritative)
            assertTrue(emptyOk.items.isEmpty())

            // 2. Drive API 500 + 公開網頁 500 -> isAuthoritative 必須為 false（防誤刪保護）
            server.enqueue(MockResponse().setResponseCode(500).setBody("Internal Error"))
            server.enqueue(MockResponse().setResponseCode(500).setBody("Internal Error"))
            val failed = service.fetchFolderAudioFilesWithStatus("folder_fail_123456789012345678", "Fail")
            assertFalse(failed.isAuthoritative)
            assertTrue(failed.items.isEmpty())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun testMediaCacheManagerKeyMatchingForGDriveEviction() {
        val fileId = "1aBcDeFgHiJkLmNoPqRsTuVwXyZ123"
        val mediaId = "gdrive_$fileId"
        val ucUri = "https://drive.google.com/uc?export=download&id=$fileId"
        val v3Uri = "https://www.googleapis.com/drive/v3/files/$fileId?alt=media"
        val otherUri = "https://drive.google.com/uc?export=download&id=9zYxWvUtSrQpOnMlKjIhGfEdCbA999"

        assertTrue(MediaCacheManager.matchesCacheKey(ucUri, ucUri, mediaId))
        assertTrue(MediaCacheManager.matchesCacheKey(v3Uri, ucUri, mediaId))
        assertFalse(MediaCacheManager.matchesCacheKey(otherUri, ucUri, mediaId))
    }

    @Test
    fun testResolvePlaybackRestorePlanAcrossCustomPlaylistGroup() {
        val allItems = listOf(
            // 預設清單的第一首（舊版 bug 會錯誤跳回這首）
            PlaylistItemEntity(
                id = "gdrive_default_first",
                title = "預設清單第一首",
                artist = "Default",
                durationMs = 180_000L,
                mediaUri = "https://example.com/default1.mp3",
                sourceType = MediaSourceType.GDRIVE.name,
                artworkUri = null,
                lyricsUri = null,
                driveFolderId = "f_def",
                ytChannelId = null,
                sortOrder = 1,
                addedTime = 100L,
                playlistGroupId = "default"
            ),
            // 自訂雲端清單的第 1 首與第 2 首
            PlaylistItemEntity(
                id = "gdrive_custom_1",
                title = "01_第一首",
                artist = "霸王色有聲書",
                durationMs = 600_000L,
                mediaUri = "https://example.com/custom1.mp3",
                sourceType = MediaSourceType.GDRIVE.name,
                artworkUri = null,
                lyricsUri = null,
                driveFolderId = "f_custom",
                ytChannelId = null,
                sortOrder = 1,
                addedTime = 200L,
                playlistGroupId = "grp_audiobooks"
            ),
            PlaylistItemEntity(
                id = "gdrive_custom_2",
                title = "02_上次聽到這首",
                artist = "霸王色有聲書",
                durationMs = 600_000L,
                mediaUri = "https://example.com/custom2.mp3",
                sourceType = MediaSourceType.GDRIVE.name,
                artworkUri = null,
                lyricsUri = null,
                driveFolderId = "f_custom",
                ytChannelId = null,
                sortOrder = 2,
                addedTime = 201L,
                playlistGroupId = "grp_audiobooks"
            )
        )

        val savedState = PlaybackStateEntity(
            currentItemId = "gdrive_custom_2",
            currentPositionMs = 245_678L,
            isPlaying = false,
            lastUpdated = 1000L
        )

        val plan = PlayerRepository.resolvePlaybackRestorePlan(savedState, allItems)
        assertNotNull(plan)
        assertEquals("grp_audiobooks", plan!!.groupId)
        assertEquals(2, plan.items.size)
        assertEquals(1, plan.startIndex)
        assertEquals("gdrive_custom_2", plan.items[plan.startIndex].id)
        assertEquals(245_678L, plan.startPositionMs)
    }

    @Test
    fun testResolvePlaybackRestorePlanHandlesNearEndAndMissingItem() {
        val item = PlaylistItemEntity(
            id = "gdrive_book_1",
            title = "有聲書 1",
            artist = "Books",
            durationMs = 100_000L,
            mediaUri = "https://example.com/book1.mp3",
            sourceType = MediaSourceType.GDRIVE.name,
            artworkUri = null,
            lyricsUri = null,
            driveFolderId = "f_book",
            ytChannelId = null,
            sortOrder = 1,
            addedTime = 100L,
            playlistGroupId = "grp_books"
        )

        // 接近尾端（99.5s / 100s）時，應安全微退 2 秒避免一開啟直接結束
        val nearEndPlan = PlayerRepository.resolvePlaybackRestorePlan(
            PlaybackStateEntity(currentItemId = "gdrive_book_1", currentPositionMs = 99_500L),
            listOf(item)
        )
        assertNotNull(nearEndPlan)
        assertEquals(98_000L, nearEndPlan!!.startPositionMs)

        // 若上次曲目已被刪除，應回傳 null（不可任意亂跳到預設清單第一首）
        val missingPlan = PlayerRepository.resolvePlaybackRestorePlan(
            PlaybackStateEntity(currentItemId = "gdrive_deleted_id", currentPositionMs = 12_000L),
            listOf(item)
        )
        assertNull(missingPlan)
    }

    @Test
    fun testPickLatestPlaybackStatePrefersNewerCheckpoint() {
        val olderRoom = PlaybackStateEntity(
            currentItemId = "gdrive_old",
            currentPositionMs = 30_000L,
            isPlaying = true,
            lastUpdated = 1000L
        )
        val newerPrefs = PlaybackStateEntity(
            currentItemId = "gdrive_latest",
            currentPositionMs = 123_456L,
            isPlaying = false,
            lastUpdated = 2000L
        )

        val picked = PlayerRepository.pickLatestPlaybackState(olderRoom, newerPrefs)
        assertNotNull(picked)
        assertEquals("gdrive_latest", picked!!.currentItemId)
        assertEquals(123_456L, picked.currentPositionMs)
    }

    @Test
    fun testUnifiedResolveGroupTargetDecisionAcrossAllTabs() {
        val existing = listOf(
            PlaylistGroupEntity(id = "default", name = "預設清單", createdAt = 0L),
            PlaylistGroupEntity(id = "grp_music", name = "Music", createdAt = 100L),
            PlaylistGroupEntity(id = "grp_podcast", name = "20261110_單人podcast測試", createdAt = 200L)
        )

        // 1. __AUTO__ 命中現有同名清單（忽略大小寫）-> 重用，不重複建立
        val reuseAuto = PlayerRepository.resolveGroupTargetDecision("__AUTO__", "music", null, existing)
        assertEquals("grp_music", reuseAuto.existingGroupId)
        assertNull(reuseAuto.newGroupNameToCreate)

        // 2. __AUTO__ 未命中 -> 回傳需新建的標準名稱
        val createAuto = PlayerRepository.resolveGroupTargetDecision("__AUTO__", "  新清單A  ", null, existing)
        assertNull(createAuto.existingGroupId)
        assertEquals("新清單A", createAuto.newGroupNameToCreate)

        // 3. __CUSTOM__ 命中現有同名清單 -> 重用，不重複建立
        val reuseCustom = PlayerRepository.resolveGroupTargetDecision("__CUSTOM__", "fallback", "Music", existing)
        assertEquals("grp_music", reuseCustom.existingGroupId)
        assertNull(reuseCustom.newGroupNameToCreate)

        // 4. 指定現有 groupId -> 直接使用；若 groupId 已不存在則安全回退 default
        val pickExisting = PlayerRepository.resolveGroupTargetDecision("grp_podcast", "ignored", null, existing)
        assertEquals("grp_podcast", pickExisting.existingGroupId)

        val fallbackDeleted = PlayerRepository.resolveGroupTargetDecision("grp_deleted", "ignored", null, existing)
        assertEquals("default", fallbackDeleted.existingGroupId)
    }

    @Test
    fun testYouTubeUrlExpiryDetectionAndNewPipeDownloader() {
        val nowSec = 2_000_000_000L
        assertTrue(YouTubeAudioExtractor.isUrlExpiredOrUnresolved("", nowSec))
        assertTrue(YouTubeAudioExtractor.isUrlExpiredOrUnresolved("https://www.youtube.com/watch?v=dQw4w9WgXcQ", nowSec))
        assertTrue(YouTubeAudioExtractor.isUrlExpiredOrUnresolved("https://youtu.be/dQw4w9WgXcQ", nowSec))
        // 已過期或剩餘不到 5 分鐘的 googlevideo 直鏈必須判定為過期
        assertTrue(
            YouTubeAudioExtractor.isUrlExpiredOrUnresolved(
                "https://rr1---sn.googlevideo.com/videoplayback?expire=${nowSec - 10}&itag=140",
                nowSec
            )
        )
        assertTrue(
            YouTubeAudioExtractor.isUrlExpiredOrUnresolved(
                "https://rr1---sn.googlevideo.com/videoplayback?expire=${nowSec + 120}&itag=140",
                nowSec
            )
        )
        // 尚餘 1 小時的 googlevideo 直鏈應判定有效
        assertFalse(
            YouTubeAudioExtractor.isUrlExpiredOrUnresolved(
                "https://rr1---sn.googlevideo.com/videoplayback?expire=${nowSec + 3600}&itag=140",
                nowSec
            )
        )

        // 驗證 NewPipeOkHttpDownloader 與 NewPipeExtractor Request/Response 介接正確
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(200).setBody("{\"ok\":true}"))
            server.enqueue(MockResponse().setResponseCode(429).setBody("Too Many Requests"))

            val downloader = YouTubeAudioExtractor.NewPipeOkHttpDownloader(OkHttpClient())
            val req = NpRequest.Builder()
                .get(server.url("/test").toString())
                .build()
            val resp = downloader.execute(req)
            assertEquals(200, resp.responseCode())
            assertEquals("{\"ok\":true}", resp.responseBody())

            var caughtRecaptcha = false
            try {
                downloader.execute(NpRequest.Builder().get(server.url("/rate_limit").toString()).build())
            } catch (_: ReCaptchaException) {
                caughtRecaptcha = true
            }
            assertTrue(caughtRecaptcha)
        } finally {
            server.shutdown()
        }
    }
}
