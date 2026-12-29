package com.overlord.omnistream.data.repository

import android.content.ContentUris
import android.content.Context
import android.provider.MediaStore
import com.overlord.omnistream.core.cache.ImageCacheManager
import com.overlord.omnistream.core.cache.MediaCacheManager
import com.overlord.omnistream.core.model.MediaSourceType
import com.overlord.omnistream.core.model.PlaylistItem
import com.overlord.omnistream.data.gdrive.GoogleDriveAuthManager
import com.overlord.omnistream.data.gdrive.GoogleDriveService
import com.overlord.omnistream.data.local.AppDatabase
import com.overlord.omnistream.data.local.entity.PlaybackStateEntity
import com.overlord.omnistream.data.local.entity.PlaylistGroupEntity
import com.overlord.omnistream.data.local.entity.PlaylistItemEntity
import com.overlord.omnistream.data.local.entity.SubscriptionEntity
import com.overlord.omnistream.data.lyrics.LyricsManager
import com.overlord.omnistream.data.youtube.YouTubeAudioExtractor
import com.overlord.omnistream.data.youtube.YouTubePlaylistParser
import com.overlord.omnistream.data.youtube.YouTubeRssParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class PlayerRepository(
    private val context: Context,
    private val database: AppDatabase,
    private val lyricsManager: LyricsManager? = null,
    private val driveAuthManager: GoogleDriveAuthManager? = null
) {

    val gdriveService by lazy {
        GoogleDriveService(
            tokenProvider = driveAuthManager?.let { auth ->
                { forceRefresh -> auth.getAccessToken(forceRefresh) }
            }
        )
    }
    val ytRssParser by lazy { YouTubeRssParser() }
    val ytPlaylistParser by lazy { YouTubePlaylistParser() }
    val ytAudioExtractor by lazy { YouTubeAudioExtractor() }

    val playlistDao by lazy { database.playlistDao() }
    val groupDao by lazy { database.playlistGroupDao() }
    val playbackStateDao by lazy { database.playbackStateDao() }
    val subscriptionDao by lazy { database.subscriptionDao() }
    val backupManager by lazy { com.overlord.omnistream.data.backup.ConfigBackupManager(context, database) }


    // 播放清單群組（全 App 單一權威入口）
    fun getPlaylistGroupsFlow(): Flow<List<PlaylistGroupEntity>> = groupDao.getAllFlow()

    suspend fun createPlaylistGroup(id: String, name: String) {
        groupDao.insert(PlaylistGroupEntity(id = id, name = name.trim().ifBlank { "未命名清單" }))
        backupManager.createBackup()
    }

    /**
     * 依名稱取得或建立播放清單群組（同名不重複建立，全 App 統一邏輯）
     */
    suspend fun getOrCreatePlaylistGroupByName(name: String): PlaylistGroupEntity = withContext(Dispatchers.IO) {
        val cleanName = name.trim().ifBlank { "未命名清單" }
        val existing = groupDao.getAll().firstOrNull { it.name.equals(cleanName, ignoreCase = true) }
        if (existing != null) return@withContext existing

        val newEntity = PlaylistGroupEntity(
            id = "grp_" + java.util.UUID.randomUUID().toString().take(8),
            name = cleanName
        )
        groupDao.insert(newEntity)
        backupManager.createBackup()
        newEntity
    }

    /**
     * 統一解析目標播放清單 ID（供 Google 雲端、YouTube 頻道、YouTube 播放清單共用，避免各分頁各自實作）
     */
    suspend fun resolveTargetPlaylistGroup(
        targetOption: String,
        defaultName: String,
        customNewName: String? = null
    ): String = withContext(Dispatchers.IO) {
        val allGroups = groupDao.getAll()
        val decision = resolveGroupTargetDecision(targetOption, defaultName, customNewName, allGroups)
        if (decision.existingGroupId != null) {
            decision.existingGroupId
        } else {
            val newId = "grp_" + java.util.UUID.randomUUID().toString().take(8)
            createPlaylistGroup(newId, decision.newGroupNameToCreate ?: defaultName.ifBlank { "未命名清單" })
            newId
        }
    }

    suspend fun renamePlaylistGroup(id: String, newName: String) {
        groupDao.updateName(id, newName)
        backupManager.createBackup()
    }

    suspend fun deletePlaylistGroup(id: String) {
        groupDao.deleteById(id)
        playlistDao.clearGroup(id)
        backupManager.createBackup()
    }

    data class SyncFolderResult(
        val addedCount: Int,
        val metadataUpdatedCount: Int,
        val removedCount: Int = 0
    )

    internal data class FolderSyncPlan(
        val reorderedTargetGroupEntities: List<PlaylistItemEntity>,
        val crossGroupUpdates: List<PlaylistItemEntity>,
        val removedEntities: List<PlaylistItemEntity>,
        val addedCount: Int,
        val metadataUpdatedCount: Int,
        val removedCount: Int
    )

    internal data class PlaybackRestorePlan(
        val groupId: String,
        val items: List<PlaylistItem>,
        val startIndex: Int,
        val startPositionMs: Long
    )

    internal data class GroupTargetDecision(
        val existingGroupId: String?,
        val newGroupNameToCreate: String?
    )

    companion object {
        /**
         * 純函式清單目標解析規則（全 App 單一邏輯）：
         * - "__AUTO__"：以 defaultName 比對現有清單（忽略大小寫），已有則重用、沒有則新建
         * - "__CUSTOM__"：以 customNewName（空白時回退 defaultName）比對現有清單，已有則重用、沒有則新建
         * - 其他值：視為既有群組 ID；若存在則直接使用，否則回退 "default"
         */
        internal fun resolveGroupTargetDecision(
            targetOption: String,
            defaultName: String,
            customNewName: String?,
            existingGroups: List<PlaylistGroupEntity>
        ): GroupTargetDecision {
            return when (targetOption) {
                "__AUTO__" -> {
                    val cleanName = defaultName.trim().ifBlank { "未命名清單" }
                    val matched = existingGroups.firstOrNull { it.name.equals(cleanName, ignoreCase = true) }
                    if (matched != null) {
                        GroupTargetDecision(existingGroupId = matched.id, newGroupNameToCreate = null)
                    } else {
                        GroupTargetDecision(existingGroupId = null, newGroupNameToCreate = cleanName)
                    }
                }
                "__CUSTOM__" -> {
                    val cleanName = customNewName?.trim()?.takeIf { it.isNotBlank() }
                        ?: defaultName.trim().ifBlank { "未命名清單" }
                    val matched = existingGroups.firstOrNull { it.name.equals(cleanName, ignoreCase = true) }
                    if (matched != null) {
                        GroupTargetDecision(existingGroupId = matched.id, newGroupNameToCreate = null)
                    } else {
                        GroupTargetDecision(existingGroupId = null, newGroupNameToCreate = cleanName)
                    }
                }
                else -> {
                    val existing = existingGroups.firstOrNull { it.id == targetOption }
                    if (existing != null) {
                        GroupTargetDecision(existingGroupId = existing.id, newGroupNameToCreate = null)
                    } else {
                        GroupTargetDecision(existingGroupId = "default", newGroupNameToCreate = null)
                    }
                }
            }
        }

        /**
         * 比較 Room 與 SharedPreferences 兩份斷點記憶，回傳時間戳較新且具合法 currentItemId 的那一份
         */
        internal fun pickLatestPlaybackState(
            roomState: PlaybackStateEntity?,
            prefsState: PlaybackStateEntity?
        ): PlaybackStateEntity? {
            val validRoom = roomState?.takeIf { !it.currentItemId.isNullOrBlank() }
            val validPrefs = prefsState?.takeIf { !it.currentItemId.isNullOrBlank() }
            return when {
                validRoom == null -> validPrefs
                validPrefs == null -> validRoom
                validPrefs.lastUpdated >= validRoom.lastUpdated -> validPrefs
                else -> validRoom
            }
        }

        /**
         * 跨所有播放清單群組定位上次播放的曲目與精準時間軸，避免硬編碼 "default" 導致誤跳回第一首
         */
        internal fun resolvePlaybackRestorePlan(
            savedState: PlaybackStateEntity?,
            allEntities: List<PlaylistItemEntity>
        ): PlaybackRestorePlan? {
            val targetId = savedState?.currentItemId?.takeIf { it.isNotBlank() } ?: return null
            val matchedEntity = allEntities.firstOrNull { it.id == targetId } ?: return null
            val targetGroupId = matchedEntity.playlistGroupId.ifBlank { "default" }
            val groupEntities = allEntities
                .filter { it.playlistGroupId == targetGroupId }
                .sortedWith(compareBy<PlaylistItemEntity> { it.sortOrder }.thenBy { it.addedTime })
            if (groupEntities.isEmpty()) return null

            val startIndex = groupEntities.indexOfFirst { it.id == targetId }
            if (startIndex < 0) return null

            val rawPos = savedState.currentPositionMs.coerceAtLeast(0L)
            val dur = matchedEntity.durationMs
            val safePos = if (dur > 3000L && rawPos >= dur - 1500L) {
                (dur - 2000L).coerceAtLeast(0L)
            } else {
                rawPos
            }

            return PlaybackRestorePlan(
                groupId = targetGroupId,
                items = groupEntities.map { it.toDomain() },
                startIndex = startIndex,
                startPositionMs = safePos
            )
        }
        /**
         * 純函式同步對帳邏輯：
         * - 新增雲端新檔案、更新既有檔案標題/歸屬/字幕/封面
         * - 當 isAuthoritative == true 時，清除屬於此雲端資料夾（或同群組中無其他訂閱認領的舊 GDrive 項目）
         *   但已從雲端資料夾移除的舊檔案，絕不誤刪 YouTube、本機檔案或其他訂閱資料夾曲目。
         */
        internal fun reconcileFolderSync(
            groupId: String,
            folderId: String,
            remoteFiles: List<PlaylistItem>,
            isAuthoritative: Boolean,
            allExistingEntities: List<PlaylistItemEntity>,
            otherSubscribedFolderIds: Set<String>
        ): FolderSyncPlan {
            val remoteIdSet = remoteFiles.map { it.id }.toSet()
            val removedEntities = mutableListOf<PlaylistItemEntity>()

            if (isAuthoritative) {
                for (entity in allExistingEntities) {
                    if (entity.sourceType != MediaSourceType.GDRIVE.name) continue
                    if (entity.id in remoteIdSet) continue

                    val belongsToThisFolder = when {
                        entity.driveFolderId == folderId -> true
                        entity.playlistGroupId == groupId &&
                            (entity.driveFolderId.isNullOrBlank() || entity.driveFolderId !in otherSubscribedFolderIds) -> true
                        else -> false
                    }
                    if (belongsToThisFolder) {
                        removedEntities.add(entity)
                    }
                }
            }

            val removedIdSet = removedEntities.map { it.id }.toSet()
            val survivingEntities = allExistingEntities.filter { it.id !in removedIdSet }
            val globalMap = survivingEntities.associateBy { it.id }

            val targetGroupMap = survivingEntities
                .filter { it.playlistGroupId == groupId }
                .associateBy { it.id }
                .toMutableMap()
            val crossGroupUpdates = mutableListOf<PlaylistItemEntity>()

            var newCount = 0
            var metadataUpdatedCount = 0

            for (file in remoteFiles) {
                val existingInGroup = targetGroupMap[file.id]
                val existingGlobal = globalMap[file.id]

                when {
                    existingInGroup != null -> {
                        val updatedLyrics = if (isAuthoritative) file.lyricsUri else (file.lyricsUri ?: existingInGroup.lyricsUri)
                        val updatedArt = if (isAuthoritative) file.artworkUri else (file.artworkUri ?: existingInGroup.artworkUri)
                        val changed = existingInGroup.title != file.title ||
                            existingInGroup.artist != file.artist ||
                            existingInGroup.mediaUri != file.mediaUri ||
                            existingInGroup.driveFolderId != folderId ||
                            existingInGroup.lyricsUri != updatedLyrics ||
                            existingInGroup.artworkUri != updatedArt
                        if (changed) {
                            targetGroupMap[file.id] = existingInGroup.copy(
                                title = file.title,
                                artist = file.artist,
                                mediaUri = file.mediaUri,
                                driveFolderId = folderId,
                                lyricsUri = updatedLyrics,
                                artworkUri = updatedArt
                            )
                            metadataUpdatedCount++
                        }
                    }
                    existingGlobal != null -> {
                        // 曲目已存在於使用者移入的其他清單：就地同步標題、歌詞、封面與資料夾標記，保留原歸屬群組
                        val updatedLyrics = if (isAuthoritative) file.lyricsUri else (file.lyricsUri ?: existingGlobal.lyricsUri)
                        val updatedArt = if (isAuthoritative) file.artworkUri else (file.artworkUri ?: existingGlobal.artworkUri)
                        val changed = existingGlobal.title != file.title ||
                            existingGlobal.artist != file.artist ||
                            existingGlobal.mediaUri != file.mediaUri ||
                            existingGlobal.driveFolderId != folderId ||
                            existingGlobal.lyricsUri != updatedLyrics ||
                            existingGlobal.artworkUri != updatedArt
                        if (changed) {
                            crossGroupUpdates.add(
                                existingGlobal.copy(
                                    title = file.title,
                                    artist = file.artist,
                                    mediaUri = file.mediaUri,
                                    driveFolderId = folderId,
                                    lyricsUri = updatedLyrics,
                                    artworkUri = updatedArt
                                )
                            )
                            metadataUpdatedCount++
                        }
                    }
                    else -> {
                        val newEntity = PlaylistItemEntity.fromDomain(
                            file.copy(driveFolderId = folderId),
                            0,
                            groupId
                        )
                        targetGroupMap[file.id] = newEntity
                        newCount++
                    }
                }
            }

            // 對目標群組內所有留存與新增項目重新自然排序
            val sortedList = targetGroupMap.values.toList().sortedWith { a, b ->
                GoogleDriveService.naturalCompare(a.title, b.title)
            }
            val reorderedEntities = sortedList.mapIndexed { index, entity ->
                entity.copy(sortOrder = index + 1)
            }

            return FolderSyncPlan(
                reorderedTargetGroupEntities = reorderedEntities,
                crossGroupUpdates = crossGroupUpdates,
                removedEntities = removedEntities,
                addedCount = newCount,
                metadataUpdatedCount = metadataUpdatedCount,
                removedCount = removedEntities.size
            )
        }
    }

    // 取得指定群組的播放清單
    fun getPlaylistFlow(groupId: String = "default"): Flow<List<PlaylistItem>> {
        return playlistDao.getByGroupFlow(groupId).map { list -> list.map { it.toDomain() } }
    }

    suspend fun getPlaylistItems(groupId: String = "default"): List<PlaylistItem> {
        return playlistDao.getByGroup(groupId).map { it.toDomain() }
    }

    fun getItemByIdFlow(id: String): Flow<PlaylistItem?> {
        return playlistDao.getByIdFlow(id).map { it?.toDomain() }
    }

    suspend fun getItemById(id: String): PlaylistItem? {
        return playlistDao.getById(id)?.toDomain()
    }

    suspend fun addItemsToPlaylist(items: List<PlaylistItem>, groupId: String = "default") {
        val currentMax = playlistDao.getMaxSortOrder(groupId) ?: 0
        val entities = items.mapIndexed { index, item ->
            PlaylistItemEntity.fromDomain(item, currentMax + index + 1, groupId)
        }
        playlistDao.insertAll(entities)
        backupManager.createBackup()
    }

    suspend fun syncAndMergeFolderItems(
        groupId: String,
        folderId: String,
        folderName: String
    ): Int {
        return syncAndMergeFolderItemsDetailed(groupId, folderId, folderName).addedCount
    }

    /**
     * 深度同步並對帳 Google Drive 資料夾項目：
     * 1. 抓取雲端最新檔案與同資料夾歌詞 (.lrc/.srt/.txt) 及封面圖（含權威狀態檢查，防網路失敗誤刪）
     * 2. 移除雲端資料夾已不存在的舊檔案，並同步新增/更新現有曲目（標題、字幕、封面）
     * 3. 清除舊檔與同步曲目的音訊快取 (SimpleCache)、歌詞快取與封面快取，確保播放內容皆為最新
     * 4. 依自然排序重新整理整個群組中所有項目的 sortOrder 並觸發備份
     */
    suspend fun syncAndMergeFolderItemsDetailed(
        groupId: String,
        folderId: String,
        folderName: String
    ): SyncFolderResult = withContext(Dispatchers.IO) {
        if (groupId != "default" && groupDao.getAll().none { it.id == groupId }) {
            groupDao.insert(PlaylistGroupEntity(id = groupId, name = folderName.ifBlank { "雲端資料夾" }))
        }
        val fetchResult = gdriveService.fetchFolderAudioFilesWithStatus(folderId, folderName)
        if (!fetchResult.isAuthoritative && fetchResult.items.isEmpty()) {
            return@withContext SyncFolderResult(0, 0, 0)
        }
        val remoteFiles = fetchResult.items

        val allExistingEntities = playlistDao.getAll()
        val otherSubscribedFolderIds = subscriptionDao.getAll()
            .filter { it.type == "GDRIVE" && it.id != folderId }
            .map { it.id }
            .toSet()

        val plan = reconcileFolderSync(
            groupId = groupId,
            folderId = folderId,
            remoteFiles = remoteFiles,
            isAuthoritative = fetchResult.isAuthoritative,
            allExistingEntities = allExistingEntities,
            otherSubscribedFolderIds = otherSubscribedFolderIds
        )

        if (plan.removedEntities.isNotEmpty()) {
            playlistDao.deleteByIds(plan.removedEntities.map { it.id })
        }
        if (plan.reorderedTargetGroupEntities.isNotEmpty()) {
            playlistDao.insertAll(plan.reorderedTargetGroupEntities)
        }
        if (plan.crossGroupUpdates.isNotEmpty()) {
            playlistDao.insertAll(plan.crossGroupUpdates)
        }

        // 清除舊檔與本次同步曲目的音訊快取，避免殘留舊檔或同名覆寫後仍播到舊快取
        val cacheEvictTargets = buildList {
            plan.removedEntities.forEach { add(it.id to it.mediaUri) }
            remoteFiles.forEach { add(it.id to it.mediaUri) }
        }
        MediaCacheManager.evictItems(cacheEvictTargets)

        // 清除已移除曲目的本機自訂 LRC，並失效所有受影響曲目的歌詞快取
        plan.removedEntities.forEach { removed ->
            lyricsManager?.clearCustomSyncedLrc(context, removed.id)
        }
        lyricsManager?.invalidateTracksForSync(
            remoteFiles.map { it.id } + plan.removedEntities.map { it.id }
        )

        // 清除已移除與本次同步曲目的封面快取
        val artUrlsToEvict = buildList {
            plan.removedEntities.forEach { add(it.artworkUri) }
            remoteFiles.forEach { add(it.artworkUri) }
        }
        ImageCacheManager.evictUrls(context, artUrlsToEvict)

        backupManager.createBackup()
        return@withContext SyncFolderResult(
            addedCount = plan.addedCount,
            metadataUpdatedCount = plan.metadataUpdatedCount,
            removedCount = plan.removedCount
        )
    }

    suspend fun removeItemFromPlaylist(id: String) {
        playlistDao.deleteById(id)
        backupManager.createBackup()
    }

    suspend fun removeItemsFromPlaylist(ids: List<String>) {
        if (ids.isNotEmpty()) {
            playlistDao.deleteByIds(ids)
            backupManager.createBackup()
        }
    }

    // --- 永久持久化訂閱鏡像 (防資料庫被抹除核心機制) ---
    private val persistentPrefs by lazy { context.getSharedPreferences("omnistream_persistent_meta", Context.MODE_PRIVATE) }
    private val persistentFile by lazy { File(context.filesDir, "subscriptions_persistent.json") }

    suspend fun saveSubscription(entity: SubscriptionEntity) {
        subscriptionDao.insert(entity)
        savePersistentSubscriptionsMirror(subscriptionDao.getAll())
        backupManager.createBackup()
    }

    suspend fun savePersistentSubscriptionsMirror(subs: List<SubscriptionEntity>) = withContext(Dispatchers.IO) {
        if (subs.isEmpty()) return@withContext
        try {
            val array = JSONArray()
            for (s in subs) {
                val obj = JSONObject().apply {
                    put("id", s.id)
                    put("name", s.name)
                    put("type", s.type)
                    put("publicUrl", s.publicUrl)
                    put("lastSyncedTime", s.lastSyncedTime)
                    put("autoAddToPlaylist", s.autoAddToPlaylist)
                    put("sinceTimestamp", s.sinceTimestamp ?: -1L)
                    put("isPlaylist", s.isPlaylist)
                    put("targetPlaylistGroupId", s.targetPlaylistGroupId)
                }
                array.put(obj)
            }
            val json = array.toString(2)
            persistentFile.writeText(json, Charsets.UTF_8)
            persistentPrefs.edit().putString("subscriptions_mirror", json).apply()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    suspend fun restoreSubscriptionsFromAnySource(): Int = withContext(Dispatchers.IO) {
        var restored = 0
        // 來源 1: 內部私有檔案 subscriptions_persistent.json (永久不受外在環境影響)
        if (persistentFile.exists() && persistentFile.length() > 10) {
            try {
                val json = persistentFile.readText(Charsets.UTF_8)
                restored = restoreSubscriptionsFromJsonArrayString(json)
                if (restored > 0) return@withContext restored
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        // 來源 2: SharedPreferences 鏡像
        val prefJson = persistentPrefs.getString("subscriptions_mirror", null)
        if (!prefJson.isNullOrBlank() && prefJson.length > 10) {
            try {
                restored = restoreSubscriptionsFromJsonArrayString(prefJson)
                if (restored > 0) return@withContext restored
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        // 來源 3: ConfigBackupManager (Downloads 目錄與 MediaStore 備份)
        restored = backupManager.restoreBackupIfAvailable()
        if (restored > 0) {
            savePersistentSubscriptionsMirror(subscriptionDao.getAll())
        }
        restored
    }

    private suspend fun restoreSubscriptionsFromJsonArrayString(jsonString: String): Int {
        var count = 0
        try {
            val array = JSONArray(jsonString)
            val list = mutableListOf<SubscriptionEntity>()
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                val rawType = obj.optString("type", "GDRIVE").trim().uppercase()
                val normType = if (rawType.contains("YOUTUBE")) "YOUTUBE" else "GDRIVE"
                val sinceTs = obj.optLong("sinceTimestamp", -1L).takeIf { it > 0 }
                list.add(
                    SubscriptionEntity(
                        id = obj.getString("id"),
                        name = obj.getString("name"),
                        type = normType,
                        publicUrl = obj.optString("publicUrl").takeIf { it.isNotBlank() },
                        lastSyncedTime = obj.optLong("lastSyncedTime", 0L),
                        autoAddToPlaylist = obj.optBoolean("autoAddToPlaylist", true),
                        sinceTimestamp = sinceTs,
                        isPlaylist = obj.optBoolean("isPlaylist", false),
                        targetPlaylistGroupId = obj.optString("targetPlaylistGroupId", "default").ifBlank { "default" }
                    )
                )
                count++
            }
            if (list.isNotEmpty()) {
                subscriptionDao.insertAll(list)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return count
    }

    suspend fun clearPlaylist(groupId: String = "default") {
        playlistDao.clearGroup(groupId)
        backupManager.createBackup()
    }

    suspend fun updateSubscriptionName(id: String, name: String) {
        subscriptionDao.updateName(id, name)
        savePersistentSubscriptionsMirror(subscriptionDao.getAll())
        backupManager.createBackup()
    }

    suspend fun updateSubscriptionTargetGroup(id: String, targetGroupId: String) {
        subscriptionDao.updateTargetPlaylistGroup(id, targetGroupId)
        savePersistentSubscriptionsMirror(subscriptionDao.getAll())
        backupManager.createBackup()
    }

    suspend fun moveItemToGroup(itemId: String, newGroupId: String) {
        playlistDao.updateItemGroupId(itemId, newGroupId)
        backupManager.createBackup()
    }

    suspend fun moveItemsToGroup(itemIds: List<String>, newGroupId: String) {
        if (itemIds.isNotEmpty()) {
            playlistDao.updateItemsGroupId(itemIds, newGroupId)
            backupManager.createBackup()
        }
    }

    suspend fun deleteSubscription(id: String) {
        subscriptionDao.deleteById(id)
        val remaining = subscriptionDao.getAll()
        if (remaining.isNotEmpty()) {
            savePersistentSubscriptionsMirror(remaining)
        } else {
            persistentFile.delete()
            persistentPrefs.edit().remove("subscriptions_mirror").apply()
        }
        backupManager.createBackup()
    }


    suspend fun ensureDefaultGroup() {
        val existing = groupDao.getAll()
        if (existing.isEmpty()) {
            groupDao.insert(PlaylistGroupEntity(id = "default", name = "預設清單"))
        }
    }

    suspend fun updateItemMediaUri(id: String, mediaUri: String) {
        playlistDao.updateMediaUri(id, mediaUri)
    }

    suspend fun updateItemDetails(id: String, title: String, artist: String, mediaUri: String) {
        playlistDao.updateItemDetails(id, title, artist, mediaUri)
    }

    // 本機音訊掃描 (MediaStore)
    suspend fun scanLocalAudioFiles(): List<PlaylistItem> = withContext(Dispatchers.IO) {
        val list = mutableListOf<PlaylistItem>()
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.ALBUM_ID,
            MediaStore.Audio.Media.DATA
        )
        val selection = "${MediaStore.Audio.Media.IS_MUSIC} != 0"
        val query = context.contentResolver.query(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            projection,
            selection,
            null,
            "${MediaStore.Audio.Media.TITLE} ASC"
        )
        query?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
            val titleCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
            val artistCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
            val durationCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
            val albumIdCol = cursor.getColumnIndex(MediaStore.Audio.Media.ALBUM_ID)
            val dataCol = cursor.getColumnIndex(MediaStore.Audio.Media.DATA)

            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val title = cursor.getString(titleCol) ?: "未知曲目"
                val artist = cursor.getString(artistCol) ?: "本機音訊"
                val duration = cursor.getLong(durationCol)
                val albumId = if (albumIdCol >= 0) cursor.getLong(albumIdCol) else -1L
                val filePath = if (dataCol >= 0) cursor.getString(dataCol) else null
                val contentUri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)

                val localArtUri = if (albumId > 0L) {
                    "content://media/external/audio/albumart/$albumId"
                } else null

                var localLyricUri: String? = null
                if (!filePath.isNullOrBlank()) {
                    val audioFile = File(filePath)
                    val base = audioFile.nameWithoutExtension
                    val parent = audioFile.parentFile
                    if (parent != null && parent.exists()) {
                        val lrcFile = File(parent, "$base.lrc")
                        val srtFile = File(parent, "$base.srt")
                        val txtFile = File(parent, "$base.txt")
                        localLyricUri = when {
                            lrcFile.exists() && lrcFile.canRead() -> lrcFile.toURI().toString()
                            srtFile.exists() && srtFile.canRead() -> srtFile.toURI().toString()
                            txtFile.exists() && txtFile.canRead() -> txtFile.toURI().toString()
                            else -> null
                        }
                    }
                }

                list.add(
                    PlaylistItem(
                        id = "local_$id",
                        title = title,
                        artist = artist,
                        durationMs = duration,
                        mediaUri = contentUri.toString(),
                        sourceType = MediaSourceType.LOCAL,
                        artworkUri = localArtUri,
                        lyricsUri = localLyricUri
                    )
                )
            }
        }
        return@withContext list
    }

    // 斷點續播狀態（Room + 同步 SharedPreferences 雙重持久化，防止劃掉 App 時遺失最後幾秒進度）
    private val checkpointPrefs by lazy {
        context.getSharedPreferences("omnistream_playback_checkpoint", Context.MODE_PRIVATE)
    }

    fun savePlaybackCheckpointSync(
        currentId: String?,
        positionMs: Long,
        isPlaying: Boolean,
        commitNow: Boolean = false
    ) {
        if (currentId.isNullOrBlank()) return
        val safePos = positionMs.coerceAtLeast(0L)
        val now = System.currentTimeMillis()
        val editor = checkpointPrefs.edit()
            .putString("current_item_id", currentId)
            .putLong("current_position_ms", safePos)
            .putBoolean("is_playing", isPlaying)
            .putLong("last_updated", now)
        if (commitNow) {
            editor.commit()
        } else {
            editor.apply()
        }
    }

    private fun readPlaybackCheckpointPrefs(): PlaybackStateEntity? {
        val id = checkpointPrefs.getString("current_item_id", null)?.takeIf { it.isNotBlank() } ?: return null
        return PlaybackStateEntity(
            currentItemId = id,
            currentPositionMs = checkpointPrefs.getLong("current_position_ms", 0L).coerceAtLeast(0L),
            isPlaying = checkpointPrefs.getBoolean("is_playing", false),
            lastUpdated = checkpointPrefs.getLong("last_updated", 0L)
        )
    }

    fun getPlaybackStateFlow(): Flow<PlaybackStateEntity?> = playbackStateDao.getStateFlow()
    suspend fun getPlaybackState(): PlaybackStateEntity? = playbackStateDao.getState()
    suspend fun getLatestPlaybackState(): PlaybackStateEntity? {
        val roomState = runCatching { playbackStateDao.getState() }.getOrNull()
        val prefsState = runCatching { readPlaybackCheckpointPrefs() }.getOrNull()
        return pickLatestPlaybackState(roomState, prefsState)
    }

    suspend fun savePlaybackState(currentId: String?, positionMs: Long, isPlaying: Boolean) {
        if (currentId.isNullOrBlank()) return
        val safePos = positionMs.coerceAtLeast(0L)
        savePlaybackCheckpointSync(currentId, safePos, isPlaying, commitNow = false)
        playbackStateDao.saveState(
            PlaybackStateEntity(
                currentItemId = currentId,
                currentPositionMs = safePos,
                isPlaying = isPlaying,
                lastUpdated = System.currentTimeMillis()
            )
        )
    }

    // 紀錄曲目已播放過
    suspend fun recordTrackPlayed(id: String, timestamp: Long = System.currentTimeMillis()) {
        playlistDao.updateLastPlayedTime(id, timestamp)
    }

    // 更新曲目時長 (毫秒)
    suspend fun updateItemDuration(id: String, durationMs: Long) {
        if (durationMs > 0L) {
            playlistDao.updateDuration(id, durationMs)
        }
    }
}
