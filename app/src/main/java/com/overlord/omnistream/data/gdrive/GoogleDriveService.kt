package com.overlord.omnistream.data.gdrive

import com.overlord.omnistream.core.model.MediaSourceType
import com.overlord.omnistream.core.model.PlaylistItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.regex.Pattern

/**
 * Google 雲端硬碟服務：
 * 支援 OAuth2 Token 串流、帳號資料夾瀏覽（我的雲端硬碟 / 與我共用 / 搜尋），
 * 以及免登入公開資料夾爬取與 HTTP 206 Range 直接串流備援
 */
class GoogleDriveService(
    private val client: OkHttpClient = OkHttpClient(),
    private val tokenProvider: (suspend (forceRefresh: Boolean) -> String?)? = null
) {

    @Volatile
    var currentAccessToken: String? = null
    internal var baseDriveApiUrl: String = "https://www.googleapis.com/drive/v3/files"
    internal var basePublicFolderUrl: String = "https://drive.google.com/drive/folders"

    enum class DriveBrowseMode {
        MY_DRIVE,
        SHARED_WITH_ME,
        SEARCH
    }

    data class DriveFolderEntry(
        val id: String,
        val name: String,
        val modifiedTime: String? = null,
        val isShared: Boolean = false
    )

    data class DriveBrowseResult(
        val folders: List<DriveFolderEntry>,
        val audioFileCountInFolder: Int = 0,
        val errorMessage: String? = null,
        val requiresReauth: Boolean = false
    )

    private suspend fun resolveToken(forceRefresh: Boolean = false): String? {
        val provider = tokenProvider
        if (provider != null) {
            val fresh = runCatching { provider(forceRefresh) }.getOrNull()
            if (!fresh.isNullOrBlank()) {
                currentAccessToken = fresh
                return fresh
            }
            if (forceRefresh) {
                currentAccessToken = null
                return null
            }
        }
        return currentAccessToken?.takeIf { it.isNotBlank() }
    }

    companion object {
        internal const val PUBLIC_DRIVE_API_KEY = "AIzaSyAWGrfCCr7albM3lmCc937gx4uIphbpeKQ"
        private val FOLDER_ID_PATTERN = Pattern.compile("(?:folders/|[?&]id=)([a-zA-Z0-9_-]{25,})")
        internal val AUDIO_EXTENSIONS = listOf(".mp3", ".m4a", ".wav", ".aac", ".ogg", ".flac", ".opus", ".webm")
        internal val LYRIC_EXTENSIONS = listOf(".lrc", ".srt", ".vtt", ".ass", ".ssa", ".txt")
        internal val IMAGE_EXTENSIONS = listOf(".jpg", ".jpeg", ".png", ".webp")
        private const val GDOC_MIME = "application/vnd.google-apps.document"
        internal const val FOLDER_MIME = "application/vnd.google-apps.folder"
        private const val MAX_SUBFOLDER_DEPTH = 5
        private const val MAX_TOTAL_FOLDERS = 60

        /**
         * 資料夾內偵測到的子資料夾項目
         */
        data class SubfolderEntry(
            val id: String,
            val name: String
        )

        /**
         * 資料夾內輔助檔案 (歌詞、字幕、封面圖片)
         */
        data class SidecarFile(
            val id: String,
            val name: String,
            val downloadUri: String
        )

        /**
         * 判斷是否為支援的歌詞或字幕副檔名
         */
        fun isLyricOrSubtitleFile(fileName: String, mimeType: String = ""): Boolean {
            val lower = fileName.trim().lowercase()
            if (LYRIC_EXTENSIONS.any { lower.endsWith(it) }) return true
            if (mimeType == GDOC_MIME && (lower.contains("歌詞") || lower.contains("字幕") || lower.contains("lyric") || lower.contains("sub"))) {
                return true
            }
            return false
        }

        /**
         * 僅移除已知媒體/字幕副檔名，避免誤切標題本身的小數點 (如 "v1.0")
         */
        private fun stripKnownExtension(rawTitle: String): String {
            val trimmed = rawTitle.trim()
            val lower = trimmed.lowercase()
            val allKnown = AUDIO_EXTENSIONS + LYRIC_EXTENSIONS + IMAGE_EXTENSIONS + listOf(".md")
            for (ext in allKnown) {
                if (lower.endsWith(ext)) {
                    return trimmed.substring(0, trimmed.length - ext.length)
                }
            }
            return trimmed
        }

        /**
         * 將檔名核心正規化以便跨命名格式模糊比對（如去除 _audio、_歌詞、_字幕、_20260929、_Fin、_OK、全形底線＿ 與空白）
         */
        internal fun normalizeCoreKey(rawTitle: String): String {
            return stripKnownExtension(rawTitle)
                .replace('＿', '_')
                .replace('\u3000', ' ')
                .replace(Regex("(?i)(_audio|audio_|_音訊|_歌詞|_lyrics|_lyric|_字幕|_subtitle|_sub|_cht|_chs|_zh|_tw|_fin|_ok|_final|_日文版)"), "")
                .replace(Regex("_\\d{6,10}"), "")
                .replace(Regex("_\\d{4}"), "")
                .replace(Regex("[\\s_()（）【】\\[\\].-]+"), "")
                .lowercase()
        }

        /**
         * 智慧配對音訊曲目的同資料夾歌詞/字幕檔與封面圖（支援 .lrc > .srt > .vtt > .ass > .txt 優先序）
         */
        fun attachMatchingSidecars(
            audioItems: MutableList<PlaylistItem>,
            lyricFiles: List<SidecarFile>,
            imageFiles: List<SidecarFile>
        ) {
            if (audioItems.isEmpty() || (lyricFiles.isEmpty() && imageFiles.isEmpty())) return

            for (i in audioItems.indices) {
                val item = audioItems[i]
                val rawBase = stripKnownExtension(item.title)
                val coreKey = normalizeCoreKey(rawBase)
                val numPrefix = Regex("^(\\d{1,3})[_\\s-]").find(rawBase)?.groupValues?.get(1)

                var matchedLyricUri = item.lyricsUri
                if (matchedLyricUri.isNullOrBlank() && lyricFiles.isNotEmpty()) {
                    val bestLyric = lyricFiles.maxByOrNull { cand ->
                        val candBase = stripKnownExtension(cand.name)
                        val candCore = normalizeCoreKey(candBase)
                        val lowerName = cand.name.lowercase()
                        val extScore = when {
                            lowerName.endsWith(".lrc") -> 60
                            lowerName.endsWith(".srt") -> 50
                            lowerName.endsWith(".vtt") -> 45
                            lowerName.endsWith(".ass") || lowerName.endsWith(".ssa") -> 40
                            else -> 20
                        }
                        val matchScore = when {
                            candBase.equals(rawBase, ignoreCase = true) -> 1000
                            candCore.isNotBlank() && candCore == coreKey -> 500
                            candCore.isNotBlank() && coreKey.isNotBlank() && (coreKey.contains(candCore) || candCore.contains(coreKey)) -> 300
                            numPrefix != null && candBase.startsWith("${numPrefix}_") -> 200
                            else -> 0
                        }
                        if (matchScore > 0) matchScore + extScore else -1
                    }
                    if (bestLyric != null) {
                        val candBase = stripKnownExtension(bestLyric.name)
                        val candCore = normalizeCoreKey(candBase)
                        val isHit = candBase.equals(rawBase, ignoreCase = true) ||
                            (candCore.isNotBlank() && coreKey.isNotBlank() && (candCore == coreKey || coreKey.contains(candCore) || candCore.contains(coreKey))) ||
                            (numPrefix != null && candBase.startsWith("${numPrefix}_"))
                        if (isHit) {
                            matchedLyricUri = bestLyric.downloadUri
                        }
                    }
                }

                var matchedArtUri = item.artworkUri
                if (matchedArtUri.isNullOrBlank() && imageFiles.isNotEmpty()) {
                    val exactImg = imageFiles.firstOrNull {
                        stripKnownExtension(it.name).equals(rawBase, ignoreCase = true)
                    } ?: imageFiles.firstOrNull {
                        val c = normalizeCoreKey(it.name)
                        c.isNotBlank() && c == coreKey
                    } ?: imageFiles.firstOrNull {
                        val base = stripKnownExtension(it.name).lowercase()
                        base == "cover" || base == "folder" || base == "artwork"
                    }
                    if (exactImg != null) {
                        matchedArtUri = exactImg.downloadUri
                    }
                }

                if (matchedLyricUri != item.lyricsUri || matchedArtUri != item.artworkUri) {
                    audioItems[i] = item.copy(
                        lyricsUri = matchedLyricUri,
                        artworkUri = matchedArtUri
                    )
                }
            }
        }

        /**
         * 跳脫 Google Drive v3 API 查詢字串中的反斜線與單引號
         */
        internal fun escapeDriveQueryLiteral(raw: String): String {
            return raw.replace("\\", "\\\\").replace("'", "\\'")
        }

        /**
         * 從完整網址或純文字中精準提取 Google Drive Folder ID
         */
        fun extractFolderId(input: String): String {
            val trimmed = input.trim()
            val matcher = FOLDER_ID_PATTERN.matcher(trimmed)
            return if (matcher.find()) {
                matcher.group(1) ?: matcher.group()
            } else {
                trimmed.substringBefore("?").substringBefore("&")
            }
        }

        /**
         * 自然排序比較器（如 ep1, ep2, ..., ep10）
         */
        fun naturalCompare(s1: String, s2: String): Int {
            val regex = "(\\d+)|(\\D+)".toRegex()
            val m1 = regex.findAll(s1).map { it.value }.iterator()
            val m2 = regex.findAll(s2).map { it.value }.iterator()
            while (m1.hasNext() && m2.hasNext()) {
                val t1 = m1.next()
                val t2 = m2.next()
                val num1 = t1.toLongOrNull()
                val num2 = t2.toLongOrNull()
                val cmp = if (num1 != null && num2 != null) {
                    num1.compareTo(num2)
                } else {
                    t1.compareTo(t2, ignoreCase = true)
                }
                if (cmp != 0) return cmp
            }
            return if (m1.hasNext()) 1 else if (m2.hasNext()) -1 else 0
        }
    }

    /**
     * 構建公開檔案直接串流 URL（支援 ExoPlayer HTTP Range 206）
     */
    fun buildPublicStreamUrl(fileId: String): String {
        return "https://drive.google.com/uc?export=download&id=$fileId"
    }

    private fun buildSidecarDownloadUrl(fileId: String, mimeType: String, token: String?): String {
        if (mimeType == GDOC_MIME) {
            return if (token != null) {
                "https://www.googleapis.com/drive/v3/files/$fileId/export?mimeType=text/plain"
            } else {
                "https://docs.google.com/document/d/$fileId/export?format=txt"
            }
        }
        return if (token != null) {
            "https://www.googleapis.com/drive/v3/files/$fileId?alt=media"
        } else {
            buildPublicStreamUrl(fileId)
        }
    }

    /**
     * 瀏覽已登入 Google 帳號的雲端硬碟資料夾（支援我的雲端硬碟、與我共用、關鍵字搜尋與 HTTP 401 自動續期重試）
     */
    suspend fun browseFolders(
        mode: DriveBrowseMode,
        parentFolderId: String = "root",
        searchQuery: String = ""
    ): DriveBrowseResult = withContext(Dispatchers.IO) {
        if (mode == DriveBrowseMode.SEARCH && searchQuery.trim().isBlank()) {
            return@withContext DriveBrowseResult(folders = emptyList())
        }

        var token = resolveToken(forceRefresh = false)
        if (token.isNullOrBlank()) {
            return@withContext DriveBrowseResult(
                folders = emptyList(),
                errorMessage = "請先登入 Google 帳號後再瀏覽雲端資料夾",
                requiresReauth = true
            )
        }

        val safeParent = escapeDriveQueryLiteral(parentFolderId.ifBlank { "root" })
        val query = when (mode) {
            DriveBrowseMode.MY_DRIVE ->
                "'$safeParent' in parents and trashed = false"
            DriveBrowseMode.SHARED_WITH_ME ->
                "sharedWithMe = true and mimeType = '$FOLDER_MIME' and trashed = false"
            DriveBrowseMode.SEARCH -> {
                val escapedKeyword = escapeDriveQueryLiteral(searchQuery.trim())
                "mimeType = '$FOLDER_MIME' and trashed = false and name contains '$escapedKeyword'"
            }
        }

        val folders = mutableListOf<DriveFolderEntry>()
        val seenIds = mutableSetOf<String>()
        var audioCount = 0
        var pageToken: String? = null
        var pageCount = 0
        var retriedAuth = false

        while (pageCount < 5) {
            val urlBuilder = baseDriveApiUrl.toHttpUrlOrNull()?.newBuilder()
                ?: return@withContext DriveBrowseResult(emptyList(), errorMessage = "無效的 Drive API 網址")
            urlBuilder.addQueryParameter("q", query)
            urlBuilder.addQueryParameter("pageSize", "200")
            urlBuilder.addQueryParameter("fields", "nextPageToken,files(id,name,mimeType,modifiedTime)")
            urlBuilder.addQueryParameter("orderBy", "folder,name asc")
            urlBuilder.addQueryParameter("includeItemsFromAllDrives", "true")
            urlBuilder.addQueryParameter("supportsAllDrives", "true")
            if (pageToken != null) {
                urlBuilder.addQueryParameter("pageToken", pageToken)
            }

            val req = Request.Builder()
                .url(urlBuilder.build())
                .cacheControl(CacheControl.FORCE_NETWORK)
                .addHeader("Cache-Control", "no-cache")
                .addHeader("Authorization", "Bearer $token")
                .get()
                .build()

            try {
                client.newCall(req).execute().use { resp ->
                    val code = resp.code
                    val body = resp.body?.string().orEmpty()

                    if (code == 401 && !retriedAuth) {
                        retriedAuth = true
                        val refreshed = resolveToken(forceRefresh = true)
                        if (!refreshed.isNullOrBlank()) {
                            token = refreshed
                            return@use
                        }
                        return@withContext DriveBrowseResult(
                            folders = emptyList(),
                            errorMessage = "Google 授權已過期，請重新登入 Google 帳號",
                            requiresReauth = true
                        )
                    }

                    if (!resp.isSuccessful) {
                        val errMsg = when (code) {
                            401 -> "Google 授權已過期，請重新登入 Google 帳號"
                            403 -> "無法讀取雲端硬碟 (HTTP 403)：請確認 Google Cloud Console 已啟用 Google Drive API 並重新授權"
                            else -> "讀取雲端資料夾失敗 (HTTP $code)"
                        }
                        return@withContext DriveBrowseResult(
                            folders = emptyList(),
                            errorMessage = errMsg,
                            requiresReauth = (code == 401)
                        )
                    }

                    val json = JSONObject(body)
                    val files = json.optJSONArray("files")
                    if (files != null) {
                        for (i in 0 until files.length()) {
                            val f = files.getJSONObject(i)
                            val id = f.optString("id").trim()
                            val name = f.optString("name").trim()
                            val mime = f.optString("mimeType").trim()
                            val modTime = f.optString("modifiedTime").trim().takeIf { it.isNotBlank() }
                            if (id.isBlank() || name.isBlank()) continue

                            if (mime == FOLDER_MIME) {
                                if (seenIds.add(id)) {
                                    folders.add(
                                        DriveFolderEntry(
                                            id = id,
                                            name = name,
                                            modifiedTime = modTime,
                                            isShared = (mode == DriveBrowseMode.SHARED_WITH_ME)
                                        )
                                    )
                                }
                            } else if (mode == DriveBrowseMode.MY_DRIVE &&
                                (mime.startsWith("audio/") || AUDIO_EXTENSIONS.any { name.endsWith(it, ignoreCase = true) })
                            ) {
                                audioCount++
                            }
                        }
                    }

                    pageCount++
                    val next = json.optString("nextPageToken").takeIf { it.isNotBlank() }
                    pageToken = next
                    if (next == null) {
                        folders.sortWith { a, b -> naturalCompare(a.name, b.name) }
                        return@withContext DriveBrowseResult(
                            folders = folders,
                            audioFileCountInFolder = audioCount
                        )
                    }
                }
            } catch (e: Exception) {
                return@withContext DriveBrowseResult(
                    folders = emptyList(),
                    errorMessage = "讀取雲端資料夾連線失敗：${e.localizedMessage ?: e.javaClass.simpleName}"
                )
            }
        }

        folders.sortWith { a, b -> naturalCompare(a.name, b.name) }
        DriveBrowseResult(folders = folders, audioFileCountInFolder = audioCount)
    }

    /**
     * 嘗試解析 Google Drive 資料夾的真實名稱
     */
    suspend fun fetchFolderName(folderIdOrUrl: String): String? = withContext(Dispatchers.IO) {
        val folderId = extractFolderId(folderIdOrUrl)
        var token = resolveToken(forceRefresh = false)

        // 1. 嘗試 Drive v3 API（含 401 自動續期重試一次）
        for (attempt in 0..1) {
            try {
                val baseFilesUrl = baseDriveApiUrl.trimEnd('/')
                val urlBuilder = "$baseFilesUrl/$folderId".toHttpUrlOrNull()?.newBuilder()
                if (urlBuilder != null) {
                    urlBuilder.addQueryParameter("fields", "name")
                    urlBuilder.addQueryParameter("supportsAllDrives", "true")
                    if (token == null) {
                        urlBuilder.addQueryParameter("key", PUBLIC_DRIVE_API_KEY)
                    }
                    val reqBuilder = Request.Builder().url(urlBuilder.build())
                    if (token != null) {
                        reqBuilder.addHeader("Authorization", "Bearer $token")
                    }
                    client.newCall(reqBuilder.build()).execute().use { resp ->
                        if (resp.code == 401 && attempt == 0 && token != null) {
                            token = resolveToken(forceRefresh = true)
                            if (token != null) return@use
                        }
                        if (resp.isSuccessful) {
                            val body = resp.body?.string().orEmpty()
                            val json = JSONObject(body)
                            val name = json.optString("name").trim()
                            if (name.isNotBlank()) return@withContext name
                        }
                    }
                }
            } catch (_: Exception) {
                // API 獲取失敗，嘗試 HTML
            }
            if (attempt == 0 && token == null) break
        }

        // 2. 嘗試公開網頁解析
        try {
            val webUrl = "https://drive.google.com/drive/folders/$folderId"
            val req = Request.Builder()
                .url(webUrl)
                .addHeader("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
                .build()
            val resp = client.newCall(req).execute()
            if (resp.isSuccessful) {
                val html = resp.body?.string().orEmpty()
                val ogMatcher = Pattern.compile("<meta\\s+property=[\"']og:title[\"']\\s+content=[\"']([^\"']+)[\"']").matcher(html)
                if (ogMatcher.find()) {
                    val title = ogMatcher.group(1)?.replace(" - Google 雲端硬碟", "")?.replace(" - Google Drive", "")?.trim()
                    if (!title.isNullOrBlank() && title != "Google 雲端硬碟" && title != "Google Drive") {
                        return@withContext title
                    }
                }
                val titleMatcher = Pattern.compile("<title>([^<]+)</title>").matcher(html)
                if (titleMatcher.find()) {
                    val title = titleMatcher.group(1)?.replace(" - Google 雲端硬碟", "")?.replace(" - Google Drive", "")?.trim()
                    if (!title.isNullOrBlank() && title != "Google 雲端硬碟" && title != "Google Drive") {
                        return@withContext title
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        return@withContext null
    }

    data class FolderFetchResult(
        val items: List<PlaylistItem>,
        val isAuthoritative: Boolean
    )

    private data class SingleFolderScanResult(
        val audioItems: MutableList<PlaylistItem>,
        val lyricFiles: MutableList<SidecarFile>,
        val imageFiles: MutableList<SidecarFile>,
        val subfolders: List<SubfolderEntry>,
        val isAuthoritative: Boolean = false
    )

    /**
     * 遞迴抓取 Google Drive 母資料夾與所有子資料夾內的音訊檔案及對應字幕/歌詞/封面
     * （支援 Drive v3 API 與免登入公開網頁雙軌備援）
     */
    suspend fun fetchFolderAudioFiles(
        folderIdOrUrl: String,
        folderName: String
    ): List<PlaylistItem> = fetchFolderAudioFilesWithStatus(folderIdOrUrl, folderName).items

    /**
     * 遞迴抓取母資料夾與所有子資料夾音訊，並回傳 isAuthoritative（僅在根層與所有已走訪子資料夾
     * 皆取得有效雲端清單時為 true，避免網路異常誤刪現有播放清單曲目）
     */
    suspend fun fetchFolderAudioFilesWithStatus(
        folderIdOrUrl: String,
        folderName: String
    ): FolderFetchResult = withContext(Dispatchers.IO) {
        val rootFolderId = extractFolderId(folderIdOrUrl)
        val token = resolveToken(forceRefresh = false)

        val queue = ArrayDeque<Pair<SubfolderEntry, Int>>()
        queue.add(SubfolderEntry(rootFolderId, folderName) to 0)
        val visitedFolderIds = mutableSetOf<String>()
        val seenAudioIds = mutableSetOf<String>()

        val allAudioItems = mutableListOf<PlaylistItem>()
        val allLyricFiles = mutableListOf<SidecarFile>()
        val allSpecificImages = mutableListOf<SidecarFile>()
        var allScansAuthoritative = true

        while (queue.isNotEmpty() && visitedFolderIds.size < MAX_TOTAL_FOLDERS) {
            val (current, depth) = queue.removeFirst()
            if (!visitedFolderIds.add(current.id)) continue

            val artistLabel = when {
                depth == 0 || current.name.isBlank() || current.name == folderName -> folderName
                folderName.isNotBlank() -> "$folderName / ${current.name}"
                else -> current.name
            }

            val scan = scanSingleFolder(current.id, artistLabel, token)
            if (!scan.isAuthoritative) {
                allScansAuthoritative = false
            }
            for (item in scan.audioItems) {
                if (seenAudioIds.add(item.id)) {
                    // 統一歸屬到母資料夾 rootFolderId，以便母資料夾專屬清單完整追蹤所有子層曲目
                    allAudioItems.add(item.copy(driveFolderId = rootFolderId))
                }
            }
            allLyricFiles.addAll(scan.lyricFiles)
            for (img in scan.imageFiles) {
                val base = stripKnownExtension(img.name).lowercase()
                if (base != "cover" && base != "folder" && base != "artwork") {
                    allSpecificImages.add(img)
                }
            }

            if (depth < MAX_SUBFOLDER_DEPTH) {
                for (sub in scan.subfolders) {
                    if (sub.id !in visitedFolderIds) {
                        queue.add(sub to (depth + 1))
                    }
                }
            }
        }

        // 若因達到 MAX_TOTAL_FOLDERS 上限仍有未掃描完的子資料夾，不視為可安全刪舊檔的完整快照
        if (queue.isNotEmpty()) {
            allScansAuthoritative = false
        }

        // 若音訊與字幕分置於不同子資料夾，進行跨子資料夾安全補漏配對（不會覆寫已命中的同資料夾字幕）
        attachMatchingSidecars(allAudioItems, allLyricFiles, allSpecificImages)
        allAudioItems.sortWith { a, b -> naturalCompare(a.title, b.title) }
        return@withContext FolderFetchResult(
            items = allAudioItems,
            isAuthoritative = visitedFolderIds.isNotEmpty() && allScansAuthoritative
        )
    }

    private suspend fun scanSingleFolder(
        folderId: String,
        artistLabel: String,
        token: String?
    ): SingleFolderScanResult {
        val effectiveToken = token ?: resolveToken(forceRefresh = false)
        val apiScan = fetchSingleViaDriveV3Api(folderId, artistLabel, effectiveToken)
        if (apiScan.isAuthoritative) {
            attachMatchingSidecars(apiScan.audioItems, apiScan.lyricFiles, apiScan.imageFiles)
            return apiScan
        }

        val htmlScan = fetchSinglePublicFolder(folderId, artistLabel)
        attachMatchingSidecars(htmlScan.audioItems, htmlScan.lyricFiles, htmlScan.imageFiles)
        return htmlScan
    }

    internal fun parseDriveV3ResponseJson(
        body: String,
        folderId: String,
        folderName: String,
        token: String?,
        result: MutableList<PlaylistItem>,
        lyricFiles: MutableList<SidecarFile>,
        imageFiles: MutableList<SidecarFile>,
        subfolders: MutableList<SubfolderEntry> = mutableListOf()
    ): String? {
        val json = JSONObject(body)
        val files = json.optJSONArray("files") ?: return null
        for (i in 0 until files.length()) {
            val file = files.getJSONObject(i)
            val id = file.optString("id")
            val name = file.optString("name")
            val mimeType = file.optString("mimeType", "")
            if (id.isBlank() || name.isBlank()) continue

            val isAudio = mimeType.startsWith("audio/") ||
                AUDIO_EXTENSIONS.any { name.endsWith(it, ignoreCase = true) }

            when {
                mimeType == FOLDER_MIME && id != folderId -> {
                    if (subfolders.none { it.id == id }) {
                        subfolders.add(SubfolderEntry(id, name))
                    }
                }
                isAudio -> {
                    val mediaUri = if (token != null) {
                        "https://www.googleapis.com/drive/v3/files/$id?alt=media"
                    } else {
                        buildPublicStreamUrl(id)
                    }
                    result.add(
                        PlaylistItem(
                            id = "gdrive_$id",
                            title = stripKnownExtension(name),
                            artist = folderName,
                            mediaUri = mediaUri,
                            sourceType = MediaSourceType.GDRIVE,
                            driveFolderId = folderId
                        )
                    )
                }
                isLyricOrSubtitleFile(name, mimeType) -> {
                    lyricFiles.add(SidecarFile(id, name, buildSidecarDownloadUrl(id, mimeType, token)))
                }
                IMAGE_EXTENSIONS.any { name.endsWith(it, ignoreCase = true) } || mimeType.startsWith("image/") -> {
                    imageFiles.add(SidecarFile(id, name, buildSidecarDownloadUrl(id, mimeType, token)))
                }
            }
        }
        return json.optString("nextPageToken").takeIf { it.isNotBlank() }
    }

    private suspend fun fetchSingleViaDriveV3Api(
        folderId: String,
        folderName: String,
        token: String?,
        apiKey: String = PUBLIC_DRIVE_API_KEY
    ): SingleFolderScanResult {
        val result = mutableListOf<PlaylistItem>()
        val lyricFiles = mutableListOf<SidecarFile>()
        val imageFiles = mutableListOf<SidecarFile>()
        val subfolders = mutableListOf<SubfolderEntry>()
        var pageToken: String? = null
        var gotValidPage = false
        var hadError = false
        var activeToken = token
        var retriedAuth = false
        var retryCurrentPage: Boolean
        val safeFolderId = escapeDriveQueryLiteral(folderId)
        val query = "'$safeFolderId' in parents and trashed = false"

        do {
            retryCurrentPage = false
            val httpUrlBuilder = baseDriveApiUrl.toHttpUrlOrNull()?.newBuilder()
            if (httpUrlBuilder == null) {
                hadError = true
                break
            }
            httpUrlBuilder.addQueryParameter("q", query)
            httpUrlBuilder.addQueryParameter("pageSize", "1000")
            httpUrlBuilder.addQueryParameter("fields", "nextPageToken,files(id,name,mimeType,size)")
            httpUrlBuilder.addQueryParameter("orderBy", "name asc")

            if (activeToken == null) {
                httpUrlBuilder.addQueryParameter("key", apiKey)
            } else {
                httpUrlBuilder.addQueryParameter("includeItemsFromAllDrives", "true")
                httpUrlBuilder.addQueryParameter("supportsAllDrives", "true")
            }
            if (pageToken != null) {
                httpUrlBuilder.addQueryParameter("pageToken", pageToken)
            }

            val reqBuilder = Request.Builder()
                .url(httpUrlBuilder.build())
                .cacheControl(CacheControl.FORCE_NETWORK)
                .addHeader("Cache-Control", "no-cache")
            if (activeToken != null) {
                reqBuilder.addHeader("Authorization", "Bearer $activeToken")
            }

            try {
                client.newCall(reqBuilder.build()).execute().use { response ->
                    val body = response.body?.string() ?: ""
                    if (response.code == 401 && activeToken != null && !retriedAuth) {
                        retriedAuth = true
                        val refreshed = resolveToken(forceRefresh = true)
                        if (!refreshed.isNullOrBlank()) {
                            activeToken = refreshed
                            retryCurrentPage = true
                            return@use
                        }
                        hadError = true
                        return@use
                    }
                    if (!response.isSuccessful) {
                        hadError = true
                        return@use
                    }
                    val parsedJson = JSONObject(body)
                    if (!parsedJson.has("files")) {
                        hadError = true
                        return@use
                    }
                    gotValidPage = true
                    pageToken = parseDriveV3ResponseJson(body, folderId, folderName, activeToken, result, lyricFiles, imageFiles, subfolders)
                }
            } catch (e: Exception) {
                e.printStackTrace()
                hadError = true
                break
            }
            if (hadError) break
        } while (retryCurrentPage || pageToken != null)

        result.sortWith { a, b -> naturalCompare(a.title, b.title) }
        return SingleFolderScanResult(
            audioItems = result,
            lyricFiles = lyricFiles,
            imageFiles = imageFiles,
            subfolders = subfolders,
            isAuthoritative = gotValidPage && !hadError
        )
    }

    /**
     * 免登入公開資料夾爬取：解析 Google Drive 資料夾網頁並提取檔案與子資料夾清單
     */
    suspend fun fetchPublicFolderAudioFiles(
        folderId: String,
        folderName: String
    ): List<PlaylistItem> = withContext(Dispatchers.IO) {
        val scan = fetchSinglePublicFolder(folderId, folderName)
        attachMatchingSidecars(scan.audioItems, scan.lyricFiles, scan.imageFiles)
        return@withContext scan.audioItems
    }

    private fun fetchSinglePublicFolder(
        folderId: String,
        folderName: String
    ): SingleFolderScanResult {
        val result = mutableListOf<PlaylistItem>()
        val lyricFiles = mutableListOf<SidecarFile>()
        val imageFiles = mutableListOf<SidecarFile>()
        val subfolders = mutableListOf<SubfolderEntry>()
        val cleanBase = basePublicFolderUrl.trimEnd('/')
        val url = "$cleanBase/$folderId"

        val request = Request.Builder()
            .url(url)
            .cacheControl(CacheControl.FORCE_NETWORK)
            .addHeader("Cache-Control", "no-cache")
            .addHeader("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
            .build()

        var isAuthoritative = false
        try {
            val response = client.newCall(request).execute()
            if (response.isSuccessful) {
                val html = response.body?.string() ?: return SingleFolderScanResult(result, lyricFiles, imageFiles, subfolders, false)
                parsePublicHtmlFolder(html, folderId, folderName, result, lyricFiles, imageFiles, subfolders)
                isAuthoritative = html.contains("window['_DRIVE_ivd']") ||
                    result.isNotEmpty() || subfolders.isNotEmpty() || lyricFiles.isNotEmpty()
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        result.sortWith { a, b -> naturalCompare(a.title, b.title) }
        return SingleFolderScanResult(result, lyricFiles, imageFiles, subfolders, isAuthoritative)
    }

    internal fun parsePublicHtmlFolder(
        html: String,
        folderId: String,
        folderName: String,
        result: MutableList<PlaylistItem>,
        lyricFiles: MutableList<SidecarFile>,
        imageFiles: MutableList<SidecarFile>,
        subfolders: MutableList<SubfolderEntry> = mutableListOf()
    ) {
        // 1. 優先由 window['_DRIVE_ivd'] 提取完整結構化檔案列表（含子資料夾）
        val ivdPattern = Pattern.compile("""window\['_DRIVE_ivd'\]\s*=\s*'([^']+)'""")
        val ivdMatcher = ivdPattern.matcher(html)
        if (ivdMatcher.find()) {
            val rawEscaped = ivdMatcher.group(1)
            val decoded = unescapeJsString(rawEscaped)
            try {
                val root = JSONArray(decoded)
                extractFilesFromJson(root, folderId, folderName, result, lyricFiles, imageFiles, subfolders)
                if (result.isNotEmpty() || subfolders.isNotEmpty() || lyricFiles.isNotEmpty()) {
                    return
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        // 2. DOM 備援掃描（允許屬性間跨標籤與類型標籤後綴如 " Audio", " Text", " 文字", " Google 雲端硬碟資料夾"）
        val idPattern = Pattern.compile("""data-id="([a-zA-Z0-9_-]{25,})"""")
        val namePattern = Pattern.compile("""(?:data-tooltip|aria-label)="([^"]+)"""")
        val folderSuffixRegex = Regex("""\s+(Google\s*雲端硬碟資料夾|Google\s*Drive\s*Folder|資料夾|Folder)\s*$""", RegexOption.IGNORE_CASE)
        val idMatcher = idPattern.matcher(html)
        val seenIds = mutableSetOf<String>()

        while (idMatcher.find()) {
            val fileId = idMatcher.group(1) ?: continue
            if (fileId == folderId || !seenIds.add(fileId)) continue

            val searchEnd = (idMatcher.end() + 700).coerceAtMost(html.length)
            val snippet = html.substring(idMatcher.end(), searchEnd)
            val nameMatcher = namePattern.matcher(snippet)
            while (nameMatcher.find()) {
                val rawTooltip = nameMatcher.group(1)?.trim() ?: continue
                if (folderSuffixRegex.containsMatchIn(rawTooltip)) {
                    val subName = rawTooltip.replace(folderSuffixRegex, "").trim()
                    if (subName.isNotBlank() && subfolders.none { it.id == fileId }) {
                        subfolders.add(SubfolderEntry(fileId, subName))
                    }
                    break
                }
                // 移除 Google Drive DOM 附加的類型尾綴 (如 "foo.mp3 Audio", "bar.lrc 文字", "baz.srt Text")
                val cleanedName = rawTooltip.replace(
                    Regex("""\s+(Audio|Video|Text|Document|Image|音訊|影片|文字|圖片|檔案)\s*$""", RegexOption.IGNORE_CASE),
                    ""
                ).trim()

                val dl = buildPublicStreamUrl(fileId)
                val isAudio = AUDIO_EXTENSIONS.any { cleanedName.endsWith(it, ignoreCase = true) }
                when {
                    isAudio -> {
                        result.add(
                            PlaylistItem(
                                id = "gdrive_$fileId",
                                title = stripKnownExtension(cleanedName),
                                artist = folderName,
                                mediaUri = dl,
                                sourceType = MediaSourceType.GDRIVE,
                                driveFolderId = folderId
                            )
                        )
                        break
                    }
                    isLyricOrSubtitleFile(cleanedName) -> {
                        lyricFiles.add(SidecarFile(fileId, cleanedName, dl))
                        break
                    }
                    IMAGE_EXTENSIONS.any { cleanedName.endsWith(it, ignoreCase = true) } -> {
                        imageFiles.add(SidecarFile(fileId, cleanedName, dl))
                        break
                    }
                }
            }
        }
    }

    internal fun extractFilesFromJson(
        node: Any?,
        folderId: String,
        folderName: String,
        results: MutableList<PlaylistItem>,
        lyricFiles: MutableList<SidecarFile>,
        imageFiles: MutableList<SidecarFile>,
        subfolders: MutableList<SubfolderEntry> = mutableListOf()
    ) {
        when (node) {
            is JSONArray -> {
                if (node.length() >= 4) {
                    val first = node.opt(0) as? String
                    val third = node.opt(2) as? String
                    // Google Drive 對 .lrc / .srt 等自訂副檔名在網頁陣列中第 4 欄可能為 null，故不可強制要求 non-null String
                    val fourth = node.opt(3) as? String ?: ""
                    if (!first.isNullOrBlank() && !third.isNullOrBlank() && first.length >= 25) {
                        val isAudio = fourth.startsWith("audio/") ||
                            AUDIO_EXTENSIONS.any { third.endsWith(it, ignoreCase = true) }
                        val dl = buildSidecarDownloadUrl(first, fourth, null)
                        when {
                            fourth == FOLDER_MIME && first != folderId -> {
                                if (subfolders.none { it.id == first }) {
                                    subfolders.add(SubfolderEntry(first, third))
                                }
                            }
                            isAudio -> {
                                results.add(
                                    PlaylistItem(
                                        id = "gdrive_$first",
                                        title = stripKnownExtension(third),
                                        artist = folderName,
                                        mediaUri = buildPublicStreamUrl(first),
                                        sourceType = MediaSourceType.GDRIVE,
                                        driveFolderId = folderId
                                    )
                                )
                            }
                            isLyricOrSubtitleFile(third, fourth) -> {
                                lyricFiles.add(SidecarFile(first, third, dl))
                            }
                            IMAGE_EXTENSIONS.any { third.endsWith(it, ignoreCase = true) } || fourth.startsWith("image/") -> {
                                imageFiles.add(SidecarFile(first, third, dl))
                            }
                        }
                    }
                }
                for (i in 0 until node.length()) {
                    extractFilesFromJson(node.opt(i), folderId, folderName, results, lyricFiles, imageFiles, subfolders)
                }
            }
            is JSONObject -> {
                val keys = node.keys()
                while (keys.hasNext()) {
                    extractFilesFromJson(node.opt(keys.next()), folderId, folderName, results, lyricFiles, imageFiles, subfolders)
                }
            }
        }
    }

    /**
     * 安全解碼 Google Drive HTML <script> 內的 JS 單引號字串，保留合法 JSON 跳脫結構
     */
    internal fun unescapeJsString(input: String): String {
        val sb = StringBuilder(input.length)
        var i = 0
        while (i < input.length) {
            if (input[i] == '\\' && i + 1 < input.length) {
                when (input[i + 1]) {
                    'x' -> {
                        if (i + 3 < input.length) {
                            val hex = input.substring(i + 2, i + 4)
                            val ch = hex.toIntOrNull(16)?.toChar()
                            if (ch != null) {
                                sb.append(ch)
                                i += 4
                                continue
                            }
                        }
                    }
                    'u' -> {
                        if (i + 5 < input.length) {
                            val hex = input.substring(i + 2, i + 6)
                            val ch = hex.toIntOrNull(16)?.toChar()
                            if (ch != null) {
                                sb.append(ch)
                                i += 6
                                continue
                            }
                        }
                    }
                    '/' -> { sb.append('/'); i += 2; continue }
                    '\'' -> { sb.append('\''); i += 2; continue }
                    '"' -> { sb.append('"'); i += 2; continue }
                    '\\' -> { sb.append('\\'); i += 2; continue }
                    'n' -> { sb.append('\n'); i += 2; continue }
                    'r' -> { sb.append('\r'); i += 2; continue }
                    't' -> { sb.append('\t'); i += 2; continue }
                }
            }
            sb.append(input[i])
            i++
        }
        return sb.toString()
    }
}
