package com.overlord.omnistream.ui

import android.content.Context
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.QueueMusic
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.lifecycle.lifecycleScope
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.overlord.omnistream.OmniStreamApp
import com.overlord.omnistream.data.gdrive.DriveAuthStartOutcome
import com.overlord.omnistream.data.gdrive.DriveFolderSyncWorker
import com.overlord.omnistream.data.local.entity.SubscriptionEntity
import com.overlord.omnistream.core.model.MediaSourceType
import com.overlord.omnistream.playback.PlaybackController
import com.overlord.omnistream.ui.components.MiniPlayerBar
import com.overlord.omnistream.ui.screens.*
import com.overlord.omnistream.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.TimeUnit

class MainActivity : ComponentActivity() {

    private lateinit var playbackController: PlaybackController
    private val restoredGroupIdFlow = MutableStateFlow<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val app = application as OmniStreamApp
        val repo = app.repository

        // 1. 初始化背景播放控制器並恢復斷點續播
        playbackController = PlaybackController(this)
        playbackController.connect {
            restorePreviousPlaybackState(repo)
        }

        // 1.5 檢查本機備份並自動無縫還原（避免重新安裝 App 後設定遺失）
        lifecycleScope.launch(Dispatchers.IO) {
            val subsCount = app.database.subscriptionDao().getAll().size
            val itemsCount = repo.getPlaylistItems("default").size
            if (subsCount == 0 && itemsCount == 0) {
                val restored = repo.backupManager.restoreBackupIfAvailable()
                if (restored > 0) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity, "✨ 已自動為您接回前次保留的設定與訂閱清單！", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }

        // 2. 啟動 Google 雲端定時背景同步 (每 4 小時自動檢查)
        scheduleDriveBackgroundSync()

        // 3. Jetpack Compose UI
        setContent {
            OmniStreamTheme {
                var selectedTab by remember { mutableIntStateOf(0) }
                var showFullPlayer by remember { mutableStateOf(false) }
                val prefs = remember { getSharedPreferences("omnistream_prefs", Context.MODE_PRIVATE) }
                val initialGroupId = remember { prefs.getString("last_group_id", "default") ?: "default" }
                var currentGroupId by remember { mutableStateOf(initialGroupId) }
                val restoredGroupId by restoredGroupIdFlow.collectAsState()
                LaunchedEffect(restoredGroupId) {
                    val gid = restoredGroupId
                    if (!gid.isNullOrBlank()) {
                        currentGroupId = gid
                    }
                }
                var isSyncingGDrive by remember { mutableStateOf(false) }
                var isSyncingYouTube by remember { mutableStateOf(false) }

                val groups by repo.getPlaylistGroupsFlow().collectAsState(initial = emptyList())
                val playlist by repo.getPlaylistFlow(currentGroupId).collectAsState(initial = emptyList())
                val subscriptions by app.database.subscriptionDao().getByTypeFlow("GDRIVE").collectAsState(initial = emptyList())
                val ytSubscriptions by app.database.subscriptionDao().getByTypeFlow("YOUTUBE").collectAsState(initial = emptyList())
                val driveAccountState by app.driveAuthManager.accountState.collectAsState()
                val isPlaying by playbackController.isPlaying.collectAsState()
                val currentItem by playbackController.currentMediaItem.collectAsState()

                // Google Identity Services AuthorizationClient 授權視窗回傳攔截器
                val driveAuthLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.StartIntentSenderForResult()
                ) { activityResult ->
                    lifecycleScope.launch {
                        val outcome = app.driveAuthManager.handleAuthorizationResult(
                            activity = this@MainActivity,
                            resultCode = activityResult.resultCode,
                            data = activityResult.data
                        )
                        when (outcome) {
                            is DriveAuthStartOutcome.Authorized -> {
                                val label = app.driveAuthManager.accountState.value.email
                                    ?: app.driveAuthManager.accountState.value.displayName
                                    ?: "Google 帳號"
                                Toast.makeText(this@MainActivity, "✅ 已成功連結 $label，現在可直接瀏覽雲端資料夾！", Toast.LENGTH_LONG).show()
                            }
                            is DriveAuthStartOutcome.Failed -> {
                                Toast.makeText(this@MainActivity, outcome.message, Toast.LENGTH_LONG).show()
                            }
                            else -> {}
                        }
                    }
                }

                // 首次啟動自動確保預設群組存在，若當前資料庫無訂閱或無曲目則自動進行多軌防抹除復原
                LaunchedEffect(Unit) {
                    withContext(Dispatchers.IO) {
                        repo.ensureDefaultGroup()
                        val currentSubs = app.database.subscriptionDao().getAll()
                        if (currentSubs.isEmpty()) {
                            val restoredSubs = repo.restoreSubscriptionsFromAnySource()
                            if (restoredSubs > 0) {
                                withContext(Dispatchers.Main) {
                                    Toast.makeText(this@MainActivity, "🎉 已自動恢復 $restoredSubs 個已監控雲端資料夾與追蹤頻道！", Toast.LENGTH_LONG).show()
                                }
                            }
                        } else {
                            repo.savePersistentSubscriptionsMirror(currentSubs)
                        }

                        val currentItems = app.database.playlistDao().getAll().size
                        if (currentItems == 0) {
                            repo.backupManager.restoreBackupIfAvailable()
                        }
                    }
                }

                // 系統檔案選擇器 (SAF)：讓使用者直接從「下載」或任何資料夾挑選備份檔，受系統授權 100% 讀取
                val filePickerLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenDocument()
                ) { uri ->
                    if (uri != null) {
                        lifecycleScope.launch(Dispatchers.IO) {
                            try {
                                val inputStream = contentResolver.openInputStream(uri)
                                if (inputStream != null) {
                                    val count = repo.backupManager.restoreFromStream(inputStream)
                                    withContext(Dispatchers.Main) {
                                        if (count > 0) {
                                            Toast.makeText(this@MainActivity, "🎉 還原成功！已完整恢復 $count 筆訂閱（含 YouTube 與雲端）及清單！", Toast.LENGTH_LONG).show()
                                        } else {
                                            Toast.makeText(this@MainActivity, "檔案解析完成，未發現新的資料或格式不符", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                } else {
                                    withContext(Dispatchers.Main) {
                                        Toast.makeText(this@MainActivity, "無法開啟所選檔案", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            } catch (e: Exception) {
                                e.printStackTrace()
                                withContext(Dispatchers.Main) {
                                    Toast.makeText(this@MainActivity, "還原發生錯誤: ${e.localizedMessage}", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    }
                }

                // 當全螢幕播放器開啟時，按 Android 返回鍵收合播放器回到當前分頁，避免退出 App
                BackHandler(enabled = showFullPlayer) {
                    showFullPlayer = false
                }

                Scaffold(
                    bottomBar = {
                        Column {
                            if (!showFullPlayer) {
                                MiniPlayerBar(
                                    controller = playbackController,
                                    isPlaying = isPlaying,
                                    title = currentItem?.mediaMetadata?.title?.toString() ?: "",
                                    artist = currentItem?.mediaMetadata?.artist?.toString() ?: "",
                                    onClick = { showFullPlayer = true }
                                )
                            }

                            NavigationBar(containerColor = BgDark) {
                                NavigationBarItem(
                                    selected = selectedTab == 0 && !showFullPlayer,
                                    onClick = {
                                        selectedTab = 0
                                        showFullPlayer = false
                                    },
                                    icon = { Icon(Icons.Default.QueueMusic, contentDescription = "播放清單") },
                                    label = { Text("清單") },
                                    colors = NavigationBarItemDefaults.colors(
                                        selectedIconColor = CyanAccent,
                                        selectedTextColor = CyanAccent,
                                        unselectedIconColor = TextSecondary,
                                        unselectedTextColor = TextSecondary
                                    )
                                )
                                NavigationBarItem(
                                    selected = selectedTab == 1 && !showFullPlayer,
                                    onClick = {
                                        selectedTab = 1
                                        showFullPlayer = false
                                    },
                                    icon = { Icon(Icons.Default.Cloud, contentDescription = "雲端硬碟") },
                                    label = { Text("Google 雲端") },
                                    colors = NavigationBarItemDefaults.colors(
                                        selectedIconColor = CyanAccent,
                                        selectedTextColor = CyanAccent,
                                        unselectedIconColor = TextSecondary,
                                        unselectedTextColor = TextSecondary
                                    )
                                )
                                NavigationBarItem(
                                    selected = selectedTab == 2 && !showFullPlayer,
                                    onClick = {
                                        selectedTab = 2
                                        showFullPlayer = false
                                    },
                                    icon = { Icon(Icons.Default.VideoLibrary, contentDescription = "YouTube") },
                                    label = { Text("YouTube") },
                                    colors = NavigationBarItemDefaults.colors(
                                        selectedIconColor = CyanAccent,
                                        selectedTextColor = CyanAccent,
                                        unselectedIconColor = TextSecondary,
                                        unselectedTextColor = TextSecondary
                                    )
                                )
                            }
                        }
                    }
                ) { innerPadding ->
                    Box(modifier = Modifier.padding(innerPadding)) {
                        when (selectedTab) {
                            0 -> PlaylistScreen(
                                groups = groups,
                                selectedGroupId = currentGroupId,
                                currentPlayingId = currentItem?.mediaId,
                                isPlayerPlaying = isPlaying,
                                onSelectGroup = {
                                    currentGroupId = it
                                    prefs.edit().putString("last_group_id", it).apply()
                                },
                                onCreateGroup = { name ->
                                    lifecycleScope.launch(Dispatchers.IO) {
                                        val group = repo.getOrCreatePlaylistGroupByName(name)
                                        currentGroupId = group.id
                                        prefs.edit().putString("last_group_id", group.id).apply()
                                    }
                                },
                                onRenameGroup = { gid, newName ->
                                    lifecycleScope.launch(Dispatchers.IO) {
                                        repo.renamePlaylistGroup(gid, newName)
                                        withContext(Dispatchers.Main) {
                                            Toast.makeText(this@MainActivity, "播放清單已更名為：$newName", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                },
                                onDeleteGroup = { gid ->
                                    lifecycleScope.launch(Dispatchers.IO) {
                                        repo.deletePlaylistGroup(gid)
                                        val remaining = repo.groupDao.getAll()
                                        val nextId = remaining.firstOrNull()?.id ?: "default"
                                        repo.ensureDefaultGroup()
                                        currentGroupId = nextId
                                        prefs.edit().putString("last_group_id", nextId).apply()
                                        withContext(Dispatchers.Main) {
                                            Toast.makeText(this@MainActivity, "播放清單已刪除", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                },
                                onClearGroup = { gid ->
                                    lifecycleScope.launch(Dispatchers.IO) {
                                        repo.clearPlaylist(gid)
                                        withContext(Dispatchers.Main) {
                                            Toast.makeText(this@MainActivity, "播放清單曲目已清空", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                },
                                onBatchDeleteItems = { ids ->
                                    lifecycleScope.launch(Dispatchers.IO) {
                                        repo.removeItemsFromPlaylist(ids)
                                        withContext(Dispatchers.Main) {
                                            Toast.makeText(this@MainActivity, "已成功批量刪除 ${ids.size} 首曲目！", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                },
                                onMoveItemToGroup = { itemId, newGid ->
                                    lifecycleScope.launch(Dispatchers.IO) {
                                        repo.moveItemToGroup(itemId, newGid)
                                        val destName = groups.find { it.id == newGid }?.name ?: "目標清單"
                                        withContext(Dispatchers.Main) {
                                            Toast.makeText(this@MainActivity, "曲目已移至「$destName」", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                },
                                onBatchMoveItemsToGroup = { itemIds, newGid ->
                                    lifecycleScope.launch(Dispatchers.IO) {
                                        repo.moveItemsToGroup(itemIds, newGid)
                                        val destName = groups.find { it.id == newGid }?.name ?: "目標清單"
                                        withContext(Dispatchers.Main) {
                                            Toast.makeText(this@MainActivity, "已成功將 ${itemIds.size} 首曲目移至「$destName」！", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                },
                                items = playlist,
                                onItemClick = { index ->
                                    val clicked = playlist[index]
                                    // 1. 若點擊的是當前正在播/停的同一首曲目，直接執行 Toggle (暫停/續播)，無需重新解析或緩衝
                                    if (currentItem?.mediaId == clicked.id) {
                                        playbackController.toggleOrPlayItemAtIndex(playlist, index)
                                        return@PlaylistScreen
                                    }

                                    // 2. 若為不同曲目，且為 YouTube 尚未解析或直鏈已過期 -> 動態重新提取最新串流 URL
                                    val needsYtRefresh = clicked.id.startsWith("yt_") &&
                                        com.overlord.omnistream.data.youtube.YouTubeAudioExtractor.isUrlExpiredOrUnresolved(clicked.mediaUri)
                                    if (needsYtRefresh || clicked.mediaUri.contains("youtube.com/watch") || clicked.mediaUri.isBlank()) {
                                        lifecycleScope.launch(Dispatchers.IO) {
                                            val vid = com.overlord.omnistream.data.youtube.YouTubeAudioExtractor.extractVideoId(clicked.id.ifBlank { clicked.mediaUri })
                                            val mediaInfo = repo.ytAudioExtractor.extractMediaInfo(vid)
                                            val freshUrl = mediaInfo?.audioUrl
                                            if (freshUrl != null) {
                                                repo.updateItemMediaUri(clicked.id, freshUrl)
                                                if (mediaInfo.durationMs > 0L) {
                                                    repo.updateItemDuration(clicked.id, mediaInfo.durationMs)
                                                }
                                                val updatedList = playlist.toMutableList()
                                                updatedList[index] = clicked.copy(
                                                    mediaUri = freshUrl,
                                                    durationMs = if (mediaInfo.durationMs > 0L) mediaInfo.durationMs else clicked.durationMs,
                                                    title = if (clicked.title.startsWith("YouTube 播放清單 #") || clicked.title.isBlank()) mediaInfo.title else clicked.title,
                                                    artist = if (clicked.artist == "YouTube 播放清單") mediaInfo.author else clicked.artist
                                                )
                                                withContext(Dispatchers.Main) {
                                                    playbackController.playItemAtIndex(updatedList, index)
                                                }
                                            } else {
                                                withContext(Dispatchers.Main) {
                                                    Toast.makeText(this@MainActivity, "無法解析此 YouTube 音訊，請稍後再試", Toast.LENGTH_SHORT).show()
                                                }
                                            }
                                        }
                                    } else {
                                        playbackController.playItemAtIndex(playlist, index)
                                    }
                                },
                                onDeleteItem = { id ->
                                    lifecycleScope.launch(Dispatchers.IO) { repo.removeItemFromPlaylist(id) }
                                },
                                onScanLocalAudio = {
                                    lifecycleScope.launch(Dispatchers.IO) {
                                        val localFiles = repo.scanLocalAudioFiles()
                                        repo.addItemsToPlaylist(localFiles, currentGroupId)
                                        withContext(Dispatchers.Main) {
                                            Toast.makeText(this@MainActivity, "已載入 ${localFiles.size} 首本機音訊", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                },
                                isSyncing = isSyncingGDrive,
                                onSyncCloud = {
                                    lifecycleScope.launch(Dispatchers.IO) {
                                        isSyncingGDrive = true
                                        var totalNew = 0
                                        var totalMetaUpdated = 0
                                        var totalRemoved = 0
                                        val subs = app.database.subscriptionDao().getAll().filter { it.type == "GDRIVE" }
                                        if (subs.isEmpty()) {
                                            isSyncingGDrive = false
                                            withContext(Dispatchers.Main) {
                                                Toast.makeText(this@MainActivity, "尚未新增任何 Google 雲端資料夾，請至「Google 雲端」分頁新增", Toast.LENGTH_LONG).show()
                                            }
                                            return@launch
                                        }
                                        // 依各資料夾绑定的 targetPlaylistGroupId 進行同步
                                        for (sub in subs) {
                                            val targetGid = sub.targetPlaylistGroupId.ifBlank { "default" }
                                            val res = repo.syncAndMergeFolderItemsDetailed(targetGid, sub.id, sub.name)
                                            totalNew += res.addedCount
                                            totalMetaUpdated += res.metadataUpdatedCount
                                            totalRemoved += res.removedCount
                                        }
                                        isSyncingGDrive = false
                                        withContext(Dispatchers.Main) {
                                            val parts = buildList {
                                                if (totalNew > 0) add("新增 $totalNew 首")
                                                if (totalRemoved > 0) add("移除 $totalRemoved 首舊檔")
                                                if (totalMetaUpdated > 0) add("更新 $totalMetaUpdated 首資訊/字幕")
                                            }
                                            val msg = if (parts.isNotEmpty()) {
                                                "雲端同步完成（${parts.joinToString("、")}），已清除舊檔快取！"
                                            } else {
                                                "雲端同步完成！清單已是最新狀態，並已刷新快取"
                                            }
                                            Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                                        }
                                    }
                                },
                                onRestoreBackup = {
                                    filePickerLauncher.launch(arrayOf("application/json", "text/*", "*/*"))
                                }
                            )
                            1 -> GDriveScreen(
                                subscriptions = subscriptions,
                                groups = groups,
                                currentGroupId = currentGroupId,
                                isSyncing = isSyncingGDrive,
                                driveAccountState = driveAccountState,
                                onSignInGoogle = {
                                    lifecycleScope.launch {
                                        when (val outcome = app.driveAuthManager.requestAuthorization(this@MainActivity)) {
                                            is DriveAuthStartOutcome.Authorized -> {
                                                val label = app.driveAuthManager.accountState.value.email
                                                    ?: app.driveAuthManager.accountState.value.displayName
                                                    ?: "Google 帳號"
                                                Toast.makeText(this@MainActivity, "✅ 已成功連結 $label，現在可直接瀏覽雲端資料夾！", Toast.LENGTH_LONG).show()
                                            }
                                            is DriveAuthStartOutcome.NeedsResolution -> {
                                                val req = IntentSenderRequest.Builder(outcome.pendingIntent).build()
                                                driveAuthLauncher.launch(req)
                                            }
                                            is DriveAuthStartOutcome.Failed -> {
                                                Toast.makeText(this@MainActivity, outcome.message, Toast.LENGTH_LONG).show()
                                            }
                                        }
                                    }
                                },
                                onSignOutGoogle = {
                                    lifecycleScope.launch {
                                        app.driveAuthManager.signOut(this@MainActivity)
                                        Toast.makeText(this@MainActivity, "已登出 Google 帳號", Toast.LENGTH_SHORT).show()
                                    }
                                },
                                onBrowseDriveFolders = { mode, parentFolderId, query ->
                                    repo.gdriveService.browseFolders(mode, parentFolderId, query)
                                },
                                onAddFolder = { folderInput, name, targetOption, customNewName ->
                                    lifecycleScope.launch(Dispatchers.IO) {
                                        isSyncingGDrive = true
                                        try {
                                            val cleanFolderId = com.overlord.omnistream.data.gdrive.GoogleDriveService.extractFolderId(folderInput)
                                            val existing = app.database.subscriptionDao().getAll().firstOrNull { it.id == cleanFolderId }
                                            var finalName = name.trim()
                                            if (finalName.isBlank() || finalName == "雲端資料夾") {
                                                val autoName = repo.gdriveService.fetchFolderName(cleanFolderId)
                                                if (!autoName.isNullOrBlank()) {
                                                    finalName = autoName
                                                } else {
                                                    finalName = "雲端資料夾"
                                                }
                                            }

                                            withContext(Dispatchers.Main) {
                                                Toast.makeText(this@MainActivity, "正在載入「$finalName」並掃描子資料夾音訊...", Toast.LENGTH_SHORT).show()
                                            }

                                            // 統一由 PlayerRepository 解析或建立目標 PlaylistGroupId
                                            val targetGid = repo.resolveTargetPlaylistGroup(
                                                targetOption = targetOption,
                                                defaultName = finalName,
                                                customNewName = customNewName
                                            )
                                            if (targetOption == "__AUTO__" || targetOption == "__CUSTOM__") {
                                                currentGroupId = targetGid
                                                prefs.edit().putString("last_group_id", targetGid).apply()
                                            }

                                            if (existing != null) {
                                                repo.updateSubscriptionTargetGroup(cleanFolderId, targetGid)
                                                val added = repo.syncAndMergeFolderItems(targetGid, cleanFolderId, existing.name)
                                                withContext(Dispatchers.Main) {
                                                    Toast.makeText(this@MainActivity, "此雲端資料夾已在監控中！已更新目標清單並增量同步（新增 $added 首）", Toast.LENGTH_SHORT).show()
                                                }
                                            } else {
                                                repo.saveSubscription(
                                                    SubscriptionEntity(
                                                        id = cleanFolderId,
                                                        name = finalName,
                                                        type = "GDRIVE",
                                                        publicUrl = folderInput,
                                                        targetPlaylistGroupId = targetGid
                                                    )
                                                )
                                                val added = repo.syncAndMergeFolderItems(targetGid, cleanFolderId, finalName)
                                                val targetGroupName = repo.groupDao.getAll().find { it.id == targetGid }?.name ?: "清單"
                                                withContext(Dispatchers.Main) {
                                                    Toast.makeText(this@MainActivity, "已加入「$finalName」並存入「$targetGroupName」（新增 $added 首）！", Toast.LENGTH_LONG).show()
                                                }
                                            }
                                        } finally {
                                            isSyncingGDrive = false
                                        }
                                    }
                                },
                                onDeleteFolder = { id ->
                                    lifecycleScope.launch(Dispatchers.IO) {
                                        repo.deleteSubscription(id)
                                        withContext(Dispatchers.Main) {
                                            Toast.makeText(this@MainActivity, "已移除資料夾監控", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                },
                                onRenameFolder = { id, newName ->
                                    lifecycleScope.launch(Dispatchers.IO) {
                                        repo.updateSubscriptionName(id, newName)
                                        withContext(Dispatchers.Main) {
                                            Toast.makeText(this@MainActivity, "資料夾名稱已更新為：$newName", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                },
                                onChangeTargetGroup = { id, newGid ->
                                    lifecycleScope.launch(Dispatchers.IO) {
                                        repo.updateSubscriptionTargetGroup(id, newGid)
                                        val groupName = repo.groupDao.getAll().find { it.id == newGid }?.name ?: "指定清單"
                                        withContext(Dispatchers.Main) {
                                            Toast.makeText(this@MainActivity, "已將收納目標變更為「$groupName」", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                },
                                onSyncFolder = { folderId ->
                                    lifecycleScope.launch(Dispatchers.IO) {
                                        val sub = app.database.subscriptionDao().getAll().firstOrNull { it.id == folderId }
                                        if (sub != null) {
                                            val targetGid = sub.targetPlaylistGroupId.ifBlank { "default" }
                                            withContext(Dispatchers.Main) {
                                                Toast.makeText(this@MainActivity, "正在同步「${sub.name}」...", Toast.LENGTH_SHORT).show()
                                            }
                                            val res = repo.syncAndMergeFolderItemsDetailed(targetGid, sub.id, sub.name)
                                            withContext(Dispatchers.Main) {
                                                val parts = buildList {
                                                    if (res.addedCount > 0) add("新增 ${res.addedCount} 首")
                                                    if (res.removedCount > 0) add("移除 ${res.removedCount} 首舊檔")
                                                    if (res.metadataUpdatedCount > 0) add("更新 ${res.metadataUpdatedCount} 首資訊/字幕")
                                                }
                                                val msg = if (parts.isNotEmpty()) {
                                                    "「${sub.name}」同步完成（${parts.joinToString("、")}），已清除舊快取！"
                                                } else {
                                                    "「${sub.name}」已是最新狀態，已刷新快取"
                                                }
                                                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                                            }
                                        }
                                    }
                                },
                                onSyncNow = {
                                    lifecycleScope.launch(Dispatchers.IO) {
                                        isSyncingGDrive = true
                                        var totalNew = 0
                                        var totalMetaUpdated = 0
                                        var totalRemoved = 0
                                        val subs = app.database.subscriptionDao().getAll().filter { it.type == "GDRIVE" }
                                        for (sub in subs) {
                                            val targetGid = sub.targetPlaylistGroupId.ifBlank { "default" }
                                            val res = repo.syncAndMergeFolderItemsDetailed(targetGid, sub.id, sub.name)
                                            totalNew += res.addedCount
                                            totalMetaUpdated += res.metadataUpdatedCount
                                            totalRemoved += res.removedCount
                                        }
                                        isSyncingGDrive = false
                                        withContext(Dispatchers.Main) {
                                            val parts = buildList {
                                                if (totalNew > 0) add("新增 $totalNew 首")
                                                if (totalRemoved > 0) add("移除 $totalRemoved 首舊檔")
                                                if (totalMetaUpdated > 0) add("更新 $totalMetaUpdated 首資訊/字幕")
                                            }
                                            val msg = if (parts.isNotEmpty()) {
                                                "雲端同步完成（${parts.joinToString("、")}），已清除舊檔快取！"
                                            } else {
                                                "雲端同步完成！清單已是最新狀態，並已刷新快取"
                                            }
                                            Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                                        }
                                    }
                                },
                                onManualBackup = {
                                    lifecycleScope.launch(Dispatchers.IO) {
                                        val ok = repo.backupManager.createBackup()
                                        withContext(Dispatchers.Main) {
                                            if (ok) {
                                                Toast.makeText(this@MainActivity, "備份成功！已存至 Download/omnistream_backup.json", Toast.LENGTH_LONG).show()
                                            } else {
                                                Toast.makeText(this@MainActivity, "備份失敗，請檢視權限", Toast.LENGTH_SHORT).show()
                                            }
                                        }
                                    }
                                },
                                onManualRestore = {
                                    filePickerLauncher.launch(arrayOf("application/json", "text/*", "*/*"))
                                }
                            )
                            2 -> YouTubeScreen(
                                subscriptions = ytSubscriptions,
                                groups = groups,
                                currentGroupId = currentGroupId,
                                isSyncing = isSyncingYouTube,
                                onAddChannel = { channelInput, name, onlyNew, targetOption, customNewName ->
                                    lifecycleScope.launch(Dispatchers.IO) {
                                        withContext(Dispatchers.Main) {
                                            Toast.makeText(this@MainActivity, "正在查詢 YouTuber 頻道資訊...", Toast.LENGTH_SHORT).show()
                                        }
                                        val channelInfo = repo.ytRssParser.resolveChannelInfo(channelInput)
                                        val resolvedId = channelInfo.channelId
                                        val finalName = if (name.isNotBlank() && name != "YouTuber") name.trim() else channelInfo.channelTitle
                                        val existing = app.database.subscriptionDao().getAll().firstOrNull { it.id == resolvedId }
                                        val sinceTs = if (onlyNew) System.currentTimeMillis() else null

                                        // 統一由 PlayerRepository 解析或建立目標 PlaylistGroupId
                                        val targetGid = repo.resolveTargetPlaylistGroup(
                                            targetOption = targetOption,
                                            defaultName = finalName,
                                            customNewName = customNewName
                                        )
                                        if (targetOption == "__AUTO__" || targetOption == "__CUSTOM__") {
                                            currentGroupId = targetGid
                                            prefs.edit().putString("last_group_id", targetGid).apply()
                                        }

                                        if (existing != null) {
                                            repo.updateSubscriptionTargetGroup(resolvedId, targetGid)
                                            val videos = repo.ytRssParser.fetchChannelLatestVideos(resolvedId, existing.name, sinceTs)
                                            val currentItems = repo.getPlaylistItems(targetGid)
                                            val currentIds = currentItems.map { it.id }.toSet()
                                            val newVideos = videos.filter { it.id !in currentIds }
                                            if (newVideos.isNotEmpty()) {
                                                repo.addItemsToPlaylist(newVideos, targetGid)
                                                withContext(Dispatchers.Main) {
                                                    Toast.makeText(this@MainActivity, "「${existing.name}」已更新目標清單！增量加入 ${newVideos.size} 首新影片", Toast.LENGTH_SHORT).show()
                                                }
                                            } else {
                                                withContext(Dispatchers.Main) {
                                                    Toast.makeText(this@MainActivity, "「${existing.name}」已更新目標清單，目前曲目皆已收錄", Toast.LENGTH_SHORT).show()
                                                }
                                            }
                                        } else {
                                            repo.saveSubscription(
                                                SubscriptionEntity(
                                                    id = resolvedId,
                                                    name = finalName,
                                                    type = "YOUTUBE",
                                                    isPlaylist = false,
                                                    publicUrl = channelInput,
                                                    sinceTimestamp = sinceTs,
                                                    lastSyncedTime = System.currentTimeMillis(),
                                                    targetPlaylistGroupId = targetGid
                                                )
                                            )
                                            val videos = repo.ytRssParser.fetchChannelLatestVideos(resolvedId, finalName, sinceTs)
                                            repo.addItemsToPlaylist(videos, targetGid)
                                            val groupName = repo.groupDao.getAll().find { it.id == targetGid }?.name ?: "清單"
                                            withContext(Dispatchers.Main) {
                                                Toast.makeText(this@MainActivity, "已成功追蹤「$finalName」！已載入 ${videos.size} 首影片至「$groupName」", Toast.LENGTH_SHORT).show()
                                            }
                                        }
                                    }
                                },
                                onDeleteSubscription = { id ->
                                    lifecycleScope.launch(Dispatchers.IO) {
                                        repo.deleteSubscription(id)
                                        withContext(Dispatchers.Main) {
                                            Toast.makeText(this@MainActivity, "已移除追蹤紀錄", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                },
                                onRenameSubscription = { id, newName ->
                                    lifecycleScope.launch(Dispatchers.IO) {
                                        repo.updateSubscriptionName(id, newName)
                                        withContext(Dispatchers.Main) {
                                            Toast.makeText(this@MainActivity, "名稱已更新為：$newName", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                },
                                onChangeTargetGroup = { id, newGid ->
                                    lifecycleScope.launch(Dispatchers.IO) {
                                        repo.updateSubscriptionTargetGroup(id, newGid)
                                        val groupName = repo.groupDao.getAll().find { it.id == newGid }?.name ?: "指定清單"
                                        withContext(Dispatchers.Main) {
                                            Toast.makeText(this@MainActivity, "已將收納目標變更為「$groupName」", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                },
                                onImportPlaylist = { playlistInput, customName, targetOption, customNewName ->
                                    lifecycleScope.launch(Dispatchers.IO) {
                                        val cleanPid = com.overlord.omnistream.data.youtube.YouTubePlaylistParser.extractPlaylistId(playlistInput)
                                        val existing = app.database.subscriptionDao().getAll().firstOrNull { it.id == cleanPid }
                                        
                                        withContext(Dispatchers.Main) {
                                            Toast.makeText(this@MainActivity, "正在解析播放清單與頻道資訊...", Toast.LENGTH_SHORT).show()
                                        }

                                        val info = repo.ytPlaylistParser.fetchPlaylistDetails(cleanPid, customName)
                                        if (info.items.isEmpty()) {
                                            withContext(Dispatchers.Main) {
                                                Toast.makeText(this@MainActivity, "未能解析到曲目，請確認清單為公開或網址正確", Toast.LENGTH_LONG).show()
                                            }
                                            return@launch
                                        }

                                        val displayName = when {
                                            customName.isNotBlank() && customName != "YouTube 清單" -> {
                                                if (info.channelName.isNotBlank()) "[$customName] ${info.channelName}" else customName
                                            }
                                            info.channelName.isNotBlank() && info.title.isNotBlank() -> "[${info.channelName}] ${info.title}"
                                            info.title.isNotBlank() -> info.title
                                            info.channelName.isNotBlank() -> "[${info.channelName}] 播放清單"
                                            else -> "YouTube 播放清單 #$cleanPid"
                                        }

                                        // 統一由 PlayerRepository 解析或建立目標 PlaylistGroupId
                                        val targetGid = repo.resolveTargetPlaylistGroup(
                                            targetOption = targetOption,
                                            defaultName = displayName,
                                            customNewName = customNewName
                                        )
                                        if (targetOption == "__AUTO__" || targetOption == "__CUSTOM__") {
                                            currentGroupId = targetGid
                                            prefs.edit().putString("last_group_id", targetGid).apply()
                                        }

                                        val currentItems = repo.getPlaylistItems(targetGid)
                                        val currentIds = currentItems.map { it.id }.toSet()
                                        val newVideos = info.items.filter { it.id !in currentIds }

                                        if (existing != null) {
                                            repo.updateSubscriptionTargetGroup(cleanPid, targetGid)
                                            if (newVideos.isNotEmpty()) {
                                                repo.addItemsToPlaylist(newVideos, targetGid)
                                                app.database.subscriptionDao().updateLastSyncedTime(cleanPid, System.currentTimeMillis())
                                                withContext(Dispatchers.Main) {
                                                    Toast.makeText(this@MainActivity, "清單目標已更新！增量掃描完成：新增 ${newVideos.size} 首新曲目", Toast.LENGTH_LONG).show()
                                                }
                                            } else {
                                                withContext(Dispatchers.Main) {
                                                    Toast.makeText(this@MainActivity, "此播放清單目標已更新，曲目已全部收錄。", Toast.LENGTH_SHORT).show()
                                                }
                                            }
                                        } else {
                                            repo.saveSubscription(
                                                SubscriptionEntity(
                                                    id = cleanPid,
                                                    name = displayName,
                                                    type = "YOUTUBE",
                                                    isPlaylist = true,
                                                    publicUrl = playlistInput,
                                                    lastSyncedTime = System.currentTimeMillis(),
                                                    targetPlaylistGroupId = targetGid
                                                )
                                            )
                                            repo.addItemsToPlaylist(info.items, targetGid)
                                            val groupName = repo.groupDao.getAll().find { it.id == targetGid }?.name ?: "清單"
                                            withContext(Dispatchers.Main) {
                                                Toast.makeText(this@MainActivity, "成功匯入「$displayName」！共 ${info.items.size} 首存入「$groupName」", Toast.LENGTH_LONG).show()
                                            }
                                        }
                                    }
                                },
                                onSyncSingleChannel = { channelId ->
                                    lifecycleScope.launch(Dispatchers.IO) {
                                        val sub = app.database.subscriptionDao().getAll().firstOrNull { it.id == channelId }
                                        if (sub != null) {
                                            val targetGid = sub.targetPlaylistGroupId.ifBlank { "default" }
                                            withContext(Dispatchers.Main) {
                                                Toast.makeText(this@MainActivity, "正在檢查「${sub.name}」新影片...", Toast.LENGTH_SHORT).show()
                                            }
                                            val videos = repo.ytRssParser.fetchChannelLatestVideos(sub.id, sub.name, sub.sinceTimestamp)
                                            val currentIds = repo.getPlaylistItems(targetGid).map { it.id }.toSet()
                                            val newVideos = videos.filter { it.id !in currentIds }
                                            if (newVideos.isNotEmpty()) {
                                                repo.addItemsToPlaylist(newVideos, targetGid)
                                                app.database.subscriptionDao().updateLastSyncedTime(sub.id, System.currentTimeMillis())
                                                val groupName = repo.groupDao.getAll().find { it.id == targetGid }?.name ?: "指定清單"
                                                withContext(Dispatchers.Main) {
                                                    Toast.makeText(this@MainActivity, "「${sub.name}」同步完成！新增 ${newVideos.size} 首至「$groupName」", Toast.LENGTH_SHORT).show()
                                                }
                                            } else {
                                                withContext(Dispatchers.Main) {
                                                    Toast.makeText(this@MainActivity, "「${sub.name}」已是最新狀態，無新增影片", Toast.LENGTH_SHORT).show()
                                                }
                                            }
                                        }
                                    }
                                },
                                onSyncSinglePlaylist = { playlistId ->
                                    lifecycleScope.launch(Dispatchers.IO) {
                                        val sub = app.database.subscriptionDao().getAll().firstOrNull { it.id == playlistId }
                                        val subName = sub?.name ?: playlistId
                                        val targetGid = sub?.targetPlaylistGroupId?.ifBlank { "default" } ?: "default"
                                        withContext(Dispatchers.Main) {
                                            Toast.makeText(this@MainActivity, "正在檢查「$subName」新曲目...", Toast.LENGTH_SHORT).show()
                                        }
                                        val info = repo.ytPlaylistParser.fetchPlaylistDetails(playlistId)
                                        val currentIds = repo.getPlaylistItems(targetGid).map { it.id }.toSet()
                                        val newVideos = info.items.filter { it.id !in currentIds }
                                        if (newVideos.isNotEmpty()) {
                                            repo.addItemsToPlaylist(newVideos, targetGid)
                                            app.database.subscriptionDao().updateLastSyncedTime(playlistId, System.currentTimeMillis())
                                            val groupName = repo.groupDao.getAll().find { it.id == targetGid }?.name ?: "指定清單"
                                            withContext(Dispatchers.Main) {
                                                Toast.makeText(this@MainActivity, "「$subName」同步完成！新增 ${newVideos.size} 首至「$groupName」", Toast.LENGTH_SHORT).show()
                                            }
                                        } else {
                                            withContext(Dispatchers.Main) {
                                                Toast.makeText(this@MainActivity, "「$subName」已是最新狀態，無新增曲目", Toast.LENGTH_SHORT).show()
                                            }
                                        }
                                    }
                                },
                                onSyncVideos = {
                                    lifecycleScope.launch(Dispatchers.IO) {
                                        isSyncingYouTube = true
                                        val allSubs = app.database.subscriptionDao().getAll().filter { it.type == "YOUTUBE" }
                                        val channels = allSubs.filter { !it.isPlaylist }
                                        val playlists = allSubs.filter { it.isPlaylist }
                                        var totalNew = 0

                                        // 檢查頻道更新 (依各自綁定的 targetPlaylistGroupId 存入)
                                        for (ch in channels) {
                                            val targetGid = ch.targetPlaylistGroupId.ifBlank { "default" }
                                            val currentIds = repo.getPlaylistItems(targetGid).map { it.id }.toSet()
                                            val videos = repo.ytRssParser.fetchChannelLatestVideos(ch.id, ch.name, ch.sinceTimestamp)
                                            val newVideos = videos.filter { it.id !in currentIds }
                                            if (newVideos.isNotEmpty()) {
                                                repo.addItemsToPlaylist(newVideos, targetGid)
                                                totalNew += newVideos.size
                                            }
                                            app.database.subscriptionDao().updateLastSyncedTime(ch.id, System.currentTimeMillis())
                                        }

                                        // 檢查播放清單更新 (依各自綁定的 targetPlaylistGroupId 存入)
                                        for (pl in playlists) {
                                            val targetGid = pl.targetPlaylistGroupId.ifBlank { "default" }
                                            val currentIds = repo.getPlaylistItems(targetGid).map { it.id }.toSet()
                                            val info = repo.ytPlaylistParser.fetchPlaylistDetails(pl.id)
                                            val newVideos = info.items.filter { it.id !in currentIds }
                                            if (newVideos.isNotEmpty()) {
                                                repo.addItemsToPlaylist(newVideos, targetGid)
                                                totalNew += newVideos.size
                                            }
                                            app.database.subscriptionDao().updateLastSyncedTime(pl.id, System.currentTimeMillis())
                                        }

                                        isSyncingYouTube = false
                                        withContext(Dispatchers.Main) {
                                            if (totalNew > 0) {
                                                Toast.makeText(this@MainActivity, "檢查完成！共新增 $totalNew 首最新曲目並分門別類存入清單", Toast.LENGTH_SHORT).show()
                                            } else {
                                                Toast.makeText(this@MainActivity, "全部頻道與清單皆為最新狀態，無新增曲目", Toast.LENGTH_SHORT).show()
                                            }
                                        }
                                    }
                                },
                                onManualBackup = {
                                    lifecycleScope.launch(Dispatchers.IO) {
                                        val ok = repo.backupManager.createBackup()
                                        withContext(Dispatchers.Main) {
                                            if (ok) {
                                                Toast.makeText(this@MainActivity, "備份成功！已存至 Download/omnistream_backup.json", Toast.LENGTH_LONG).show()
                                            } else {
                                                Toast.makeText(this@MainActivity, "備份失敗，請檢視權限", Toast.LENGTH_SHORT).show()
                                            }
                                        }
                                    }
                                },
                                onManualRestore = {
                                    filePickerLauncher.launch(arrayOf("application/json", "text/*", "*/*"))
                                }
                            )
                        }

                        AnimatedVisibility(
                            visible = showFullPlayer,
                            enter = slideInVertically(initialOffsetY = { it }) + fadeIn(),
                            exit = slideOutVertically(targetOffsetY = { it }) + fadeOut()
                        ) {
                            PlayerScreen(
                                controller = playbackController,
                                title = currentItem?.mediaMetadata?.title?.toString() ?: "",
                                artist = currentItem?.mediaMetadata?.artist?.toString() ?: "",
                                isPlaying = isPlaying,
                                onClose = { showFullPlayer = false }
                            )
                        }
                    }
                }
            }
        }
    }

    private fun persistCurrentPlaybackSnapshot() {
        if (!::playbackController.isInitialized) return
        val snapshot = playbackController.getCurrentSnapshot() ?: return
        val (mediaId, posMs, playing) = snapshot
        val repo = (application as OmniStreamApp).repository
        repo.savePlaybackCheckpointSync(mediaId, posMs, playing, commitNow = true)
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { repo.savePlaybackState(mediaId, posMs, playing) }
        }
    }

    override fun onPause() {
        persistCurrentPlaybackSnapshot()
        super.onPause()
    }

    override fun onStop() {
        persistCurrentPlaybackSnapshot()
        super.onStop()
    }

    private fun restorePreviousPlaybackState(repo: com.overlord.omnistream.data.repository.PlayerRepository) {
        // 若背景播放服務已經在播放或已有載入曲目，絕不覆蓋或暫停目前的播放狀態
        if (playbackController.hasActiveMediaItem()) return

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val lastState = repo.getLatestPlaybackState()
                val allEntities = repo.playlistDao.getAll()
                val plan = com.overlord.omnistream.data.repository.PlayerRepository.resolvePlaybackRestorePlan(
                    savedState = lastState,
                    allEntities = allEntities
                )

                if (plan != null) {
                    getSharedPreferences("omnistream_prefs", Context.MODE_PRIVATE)
                        .edit()
                        .putString("last_group_id", plan.groupId)
                        .apply()
                    restoredGroupIdFlow.value = plan.groupId

                    withContext(Dispatchers.Main) {
                        if (!playbackController.hasActiveMediaItem()) {
                            playbackController.preparePlaylistPaused(
                                items = plan.items,
                                startIndex = plan.startIndex,
                                startPositionMs = plan.startPositionMs
                            )
                        }
                    }
                }
            } catch (e: Throwable) {
                android.util.Log.e("MainActivity", "Failed to restore playback state", e)
            }
        }
    }

    private fun scheduleDriveBackgroundSync() {
        try {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val syncRequest = PeriodicWorkRequestBuilder<DriveFolderSyncWorker>(
                4, TimeUnit.HOURS
            ).setConstraints(constraints).build()

            WorkManager.getInstance(this).enqueueUniquePeriodicWork(
                "OmniDriveFolderSync",
                ExistingPeriodicWorkPolicy.KEEP,
                syncRequest
            )
        } catch (e: Throwable) {
            android.util.Log.e("MainActivity", "Failed to schedule drive sync worker", e)
        }
    }


    override fun onDestroy() {
        persistCurrentPlaybackSnapshot()
        playbackController.release()
        super.onDestroy()
    }
}
