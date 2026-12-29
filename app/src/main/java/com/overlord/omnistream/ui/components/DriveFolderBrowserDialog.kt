package com.overlord.omnistream.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderShared
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.overlord.omnistream.data.gdrive.GoogleDriveService.DriveBrowseMode
import com.overlord.omnistream.data.gdrive.GoogleDriveService.DriveBrowseResult
import com.overlord.omnistream.data.gdrive.GoogleDriveService.DriveFolderEntry
import com.overlord.omnistream.data.local.entity.PlaylistGroupEntity
import com.overlord.omnistream.ui.theme.*

private data class FolderBreadcrumb(
    val id: String,
    val name: String
)

/**
 * 內建 Google 雲端硬碟資料夾瀏覽器：
 * - 支援「我的雲端硬碟」（逐層點進子資料夾、麵包屑返回上層）、「與我共用」、「搜尋資料夾」
 * - 支援直接加入目前資料夾或任一列表子資料夾（後端仍保有 BFS 遞迴掃描、字幕封面配對與快取對帳）
 * - 目標播放清單重用全 App 唯一共用元件 PlaylistGroupPickerDialog
 */
@Composable
fun DriveFolderBrowserDialog(
    accountLabel: String,
    groups: List<PlaylistGroupEntity>,
    subscribedFolderIds: Set<String>,
    onBrowse: suspend (mode: DriveBrowseMode, parentFolderId: String, searchQuery: String) -> DriveBrowseResult,
    onSelectFolder: (folderId: String, folderName: String, targetOption: String, customNewName: String?) -> Unit,
    onRequestReauth: () -> Unit,
    onDismiss: () -> Unit
) {
    var activeTab by remember { mutableStateOf(DriveBrowseMode.MY_DRIVE) }
    // 麵包屑堆疊：MY_DRIVE 起始為 root；SHARED_WITH_ME / SEARCH 起始為空，點進資料夾後推入
    var folderStack by remember { mutableStateOf(listOf(FolderBreadcrumb("root", "我的雲端硬碟"))) }
    var searchInput by remember { mutableStateOf("") }
    var submittedSearchQuery by remember { mutableStateOf("") }

    var isLoading by remember { mutableStateOf(false) }
    var folders by remember { mutableStateOf<List<DriveFolderEntry>>(emptyList()) }
    var audioFileCount by remember { mutableIntStateOf(0) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var requiresReauth by remember { mutableStateOf(false) }
    var reloadNonce by remember { mutableIntStateOf(0) }

    // 目標播放清單設定（預設自動以資料夾名稱建立獨立清單）
    var targetOption by remember { mutableStateOf("__AUTO__") }
    var customGroupName by remember { mutableStateOf("") }
    var showGroupPicker by remember { mutableStateOf(false) }

    val currentCrumb = folderStack.lastOrNull()
    val isBrowsingSpecificFolder = currentCrumb != null && currentCrumb.id != "root"
    val canGoUp = when (activeTab) {
        DriveBrowseMode.MY_DRIVE -> folderStack.size > 1
        DriveBrowseMode.SHARED_WITH_ME, DriveBrowseMode.SEARCH -> folderStack.isNotEmpty()
    }

    LaunchedEffect(activeTab, folderStack, submittedSearchQuery, reloadNonce) {
        if (activeTab == DriveBrowseMode.SEARCH && folderStack.isEmpty() && submittedSearchQuery.isBlank()) {
            folders = emptyList()
            audioFileCount = 0
            errorMessage = null
            requiresReauth = false
            isLoading = false
            return@LaunchedEffect
        }

        isLoading = true
        errorMessage = null
        requiresReauth = false

        val result = if (folderStack.isNotEmpty()) {
            // 只要已進入特定資料夾（含我的雲端硬碟 root 或從共用/搜尋點入的子資料夾），就查該資料夾內容
            onBrowse(DriveBrowseMode.MY_DRIVE, folderStack.last().id, "")
        } else {
            onBrowse(activeTab, "root", submittedSearchQuery)
        }

        folders = result.folders
        audioFileCount = result.audioFileCountInFolder
        errorMessage = result.errorMessage
        requiresReauth = result.requiresReauth
        isLoading = false
    }

    fun switchTab(newTab: DriveBrowseMode) {
        if (activeTab == newTab && (newTab != DriveBrowseMode.MY_DRIVE || folderStack.size == 1)) {
            reloadNonce += 1
            return
        }
        activeTab = newTab
        folderStack = when (newTab) {
            DriveBrowseMode.MY_DRIVE -> listOf(FolderBreadcrumb("root", "我的雲端硬碟"))
            DriveBrowseMode.SHARED_WITH_ME -> emptyList()
            DriveBrowseMode.SEARCH -> emptyList()
        }
    }

    fun handleAddFolder(id: String, name: String) {
        val finalCustom = if (targetOption == "__CUSTOM__") customGroupName.trim().takeIf { it.isNotBlank() } else null
        onSelectFolder(id, name, targetOption, finalCustom)
        onDismiss()
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.95f)
                .fillMaxHeight(0.88f),
            shape = RoundedCornerShape(16.dp),
            color = BgDark,
            tonalElevation = 8.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .border(1.dp, CyanAccent.copy(alpha = 0.3f), RoundedCornerShape(16.dp))
                    .padding(14.dp)
            ) {
                // 頂部標題列
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "選擇 Google 雲端資料夾",
                            color = TextPrimary,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = accountLabel,
                            color = CyanAccent.copy(alpha = 0.85f),
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    IconButton(
                        onClick = { reloadNonce += 1 },
                        enabled = !isLoading,
                        modifier = Modifier.size(34.dp)
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = "重新整理", tint = CyanAccent)
                    }
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.size(34.dp)
                    ) {
                        Icon(Icons.Default.Close, contentDescription = "關閉", tint = TextSecondary)
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                // 模式切換膠囊列：我的雲端硬碟 | 與我共用 | 搜尋資料夾
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(CardDark)
                        .padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    val tabs = listOf(
                        DriveBrowseMode.MY_DRIVE to "我的雲端硬碟",
                        DriveBrowseMode.SHARED_WITH_ME to "與我共用",
                        DriveBrowseMode.SEARCH to "搜尋資料夾"
                    )
                    tabs.forEach { (mode, label) ->
                        val selected = activeTab == mode
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (selected) CyanAccent else CardDark)
                                .clickable { switchTab(mode) }
                                .padding(vertical = 8.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = label,
                                color = if (selected) BgDark else TextSecondary,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1
                            )
                        }
                    }
                }

                // 搜尋輸入列（搜尋分頁且在最頂層時顯示）
                if (activeTab == DriveBrowseMode.SEARCH && folderStack.isEmpty()) {
                    Spacer(modifier = Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = searchInput,
                            onValueChange = { searchInput = it },
                            placeholder = { Text("輸入資料夾名稱關鍵字...", fontSize = 13.sp) },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(
                                onSearch = { submittedSearchQuery = searchInput.trim() }
                            ),
                            modifier = Modifier.weight(1f)
                        )
                        Button(
                            onClick = { submittedSearchQuery = searchInput.trim() },
                            colors = ButtonDefaults.buttonColors(containerColor = CyanAccent),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp)
                        ) {
                            Icon(Icons.Default.Search, contentDescription = "搜尋", tint = BgDark, modifier = Modifier.size(18.dp))
                        }
                    }
                }

                // 路徑導覽列（麵包屑 + 返回上層）
                if (folderStack.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(SurfaceDark)
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (canGoUp) {
                            IconButton(
                                onClick = { folderStack = folderStack.dropLast(1) },
                                modifier = Modifier.size(28.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.ArrowBack,
                                    contentDescription = "返回上層",
                                    tint = CyanAccent,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            Spacer(modifier = Modifier.width(4.dp))
                        }
                        val breadcrumbPrefix = when (activeTab) {
                            DriveBrowseMode.SHARED_WITH_ME -> "與我共用 / "
                            DriveBrowseMode.SEARCH -> "搜尋結果 / "
                            DriveBrowseMode.MY_DRIVE -> ""
                        }
                        val pathText = breadcrumbPrefix + folderStack.joinToString(" / ") { it.name }
                        Text(
                            text = pathText,
                            color = TextPrimary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                // 若已進入某一真實資料夾，顯示「直接加入目前資料夾」快捷條
                if (isBrowsingSpecificFolder && currentCrumb != null) {
                    Spacer(modifier = Modifier.height(8.dp))
                    val alreadyAdded = currentCrumb.id in subscribedFolderIds
                    Card(
                        colors = CardDefaults.cardColors(containerColor = CardDark),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(1.dp, CyanAccent.copy(alpha = 0.35f), RoundedCornerShape(10.dp))
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "目前位置：${currentCrumb.name}",
                                    color = TextPrimary,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                val detailText = if (audioFileCount > 0) {
                                    "本層含 $audioFileCount 首音訊（加入後會自動遞迴含所有子資料夾）"
                                } else {
                                    "加入後會自動遞迴掃描其所有子資料夾音訊與字幕"
                                }
                                Text(
                                    text = detailText,
                                    color = CyanAccent.copy(alpha = 0.85f),
                                    fontSize = 11.sp,
                                    maxLines = 2
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Button(
                                onClick = { handleAddFolder(currentCrumb.id, currentCrumb.name) },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = if (alreadyAdded) AmberAccent else CyanAccent
                                ),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                            ) {
                                Text(
                                    text = if (alreadyAdded) "更新同步" else "加入此層",
                                    color = BgDark,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                // 中央資料夾清單區域
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                ) {
                    when {
                        isLoading -> {
                            Column(
                                modifier = Modifier.fillMaxSize(),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center
                            ) {
                                CircularProgressIndicator(color = CyanAccent, modifier = Modifier.size(32.dp))
                                Spacer(modifier = Modifier.height(10.dp))
                                Text("正在讀取 Google 雲端資料夾...", color = TextSecondary, fontSize = 13.sp)
                            }
                        }
                        errorMessage != null -> {
                            Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(16.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center
                            ) {
                                Text(
                                    text = "⚠️ $errorMessage",
                                    color = AmberAccent,
                                    fontSize = 13.sp
                                )
                                Spacer(modifier = Modifier.height(12.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(onClick = { reloadNonce += 1 }) {
                                        Text("重試", color = CyanAccent)
                                    }
                                    if (requiresReauth) {
                                        Button(
                                            onClick = {
                                                onDismiss()
                                                onRequestReauth()
                                            },
                                            colors = ButtonDefaults.buttonColors(containerColor = CyanAccent)
                                        ) {
                                            Text("重新登入", color = BgDark, fontWeight = FontWeight.Bold)
                                        }
                                    }
                                }
                            }
                        }
                        folders.isEmpty() -> {
                            val emptyMsg = when {
                                activeTab == DriveBrowseMode.SEARCH && folderStack.isEmpty() && submittedSearchQuery.isBlank() ->
                                    "請在上方輸入資料夾名稱關鍵字並點按搜尋"
                                activeTab == DriveBrowseMode.SEARCH && folderStack.isEmpty() ->
                                    "找不到名稱包含「$submittedSearchQuery」的雲端資料夾"
                                activeTab == DriveBrowseMode.SHARED_WITH_ME && folderStack.isEmpty() ->
                                    "目前沒有「與我共用」的資料夾"
                                isBrowsingSpecificFolder ->
                                    "此資料夾內沒有更深層的子資料夾。\n若音訊直接放在這一層，請點按上方「加入此層」！ "
                                else -> "此位置目前沒有資料夾"
                            }
                            Box(
                                modifier = Modifier.fillMaxSize(),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = emptyMsg,
                                    color = TextSecondary,
                                    fontSize = 13.sp
                                )
                            }
                        }
                        else -> {
                            LazyColumn(
                                modifier = Modifier.fillMaxSize(),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                items(folders, key = { it.id }) { folder ->
                                    val isSubscribed = folder.id in subscribedFolderIds
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(CardDark)
                                            .clickable {
                                                folderStack = folderStack + FolderBreadcrumb(folder.id, folder.name)
                                            }
                                            .padding(horizontal = 10.dp, vertical = 9.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            imageVector = if (folder.isShared) Icons.Default.FolderShared else Icons.Default.Folder,
                                            contentDescription = null,
                                            tint = if (isSubscribed) AmberAccent else CyanAccent,
                                            modifier = Modifier.size(24.dp)
                                        )
                                        Spacer(modifier = Modifier.width(10.dp))
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = folder.name,
                                                color = TextPrimary,
                                                fontSize = 14.sp,
                                                fontWeight = FontWeight.Medium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                text = if (isSubscribed) "已監控 · 點擊瀏覽子層或右側重新同步" else "點擊瀏覽子資料夾",
                                                color = if (isSubscribed) AmberAccent.copy(alpha = 0.9f) else TextSecondary,
                                                fontSize = 11.sp,
                                                maxLines = 1
                                            )
                                        }
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Button(
                                            onClick = { handleAddFolder(folder.id, folder.name) },
                                            colors = ButtonDefaults.buttonColors(
                                                containerColor = if (isSubscribed) SurfaceDark else CyanAccent
                                            ),
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                            modifier = Modifier.height(34.dp)
                                        ) {
                                            Icon(
                                                imageVector = if (isSubscribed) Icons.Default.Check else Icons.Default.Add,
                                                contentDescription = null,
                                                tint = if (isSubscribed) AmberAccent else BgDark,
                                                modifier = Modifier.size(16.dp)
                                            )
                                            Spacer(modifier = Modifier.width(3.dp))
                                            Text(
                                                text = if (isSubscribed) "同步" else "加入",
                                                color = if (isSubscribed) AmberAccent else BgDark,
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.Bold
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))
                HorizontalDivider(color = SurfaceDark)
                Spacer(modifier = Modifier.height(8.dp))

                // 底部：目標播放清單設定列
                Column(modifier = Modifier.fillMaxWidth()) {
                    val targetLabel = when (targetOption) {
                        "__AUTO__" -> "✨ 自動以資料夾名稱建立獨立清單"
                        "__CUSTOM__" -> "➕ 自訂新清單：${customGroupName.ifBlank { "(請在下方輸入)" }}"
                        else -> "📁 存入現有清單：${groups.find { it.id == targetOption }?.name ?: "預設清單"}"
                    }
                    Text(
                        text = targetLabel,
                        color = CyanAccent,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        OutlinedButton(
                            onClick = { targetOption = "__AUTO__" },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)
                        ) {
                            Text(
                                text = "自動建清單",
                                color = if (targetOption == "__AUTO__") CyanAccent else TextSecondary,
                                fontSize = 11.sp,
                                maxLines = 1
                            )
                        }
                        OutlinedButton(
                            onClick = { showGroupPicker = true },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)
                        ) {
                            Text(
                                text = "選現有清單",
                                color = if (targetOption != "__AUTO__" && targetOption != "__CUSTOM__") CyanAccent else TextSecondary,
                                fontSize = 11.sp,
                                maxLines = 1
                            )
                        }
                        OutlinedButton(
                            onClick = { targetOption = "__CUSTOM__" },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)
                        ) {
                            Text(
                                text = "自訂清單名",
                                color = if (targetOption == "__CUSTOM__") AmberAccent else TextSecondary,
                                fontSize = 11.sp,
                                maxLines = 1
                            )
                        }
                    }

                    if (targetOption == "__CUSTOM__") {
                        Spacer(modifier = Modifier.height(6.dp))
                        OutlinedTextField(
                            value = customGroupName,
                            onValueChange = { customGroupName = it },
                            label = { Text("輸入新播放清單名稱", fontSize = 12.sp) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
        }
    }

    if (showGroupPicker) {
        PlaylistGroupPickerDialog(
            title = "選擇存入的播放清單",
            subtitle = "挑選一個現有播放清單，加入資料夾時音訊將直接存入該清單：",
            groups = groups,
            selectedGroupId = targetOption.takeIf { it != "__AUTO__" && it != "__CUSTOM__" },
            onSelectGroup = { group ->
                targetOption = group.id
                showGroupPicker = false
            },
            onDismiss = { showGroupPicker = false }
        )
    }
}
