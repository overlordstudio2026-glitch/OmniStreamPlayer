package com.overlord.omnistream.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Logout
import androidx.compose.material.icons.filled.QueueMusic
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.overlord.omnistream.data.gdrive.DriveAccountState
import com.overlord.omnistream.data.gdrive.GoogleDriveService.DriveBrowseMode
import com.overlord.omnistream.data.gdrive.GoogleDriveService.DriveBrowseResult
import com.overlord.omnistream.data.local.entity.PlaylistGroupEntity
import com.overlord.omnistream.data.local.entity.SubscriptionEntity
import com.overlord.omnistream.ui.components.DriveFolderBrowserDialog
import com.overlord.omnistream.ui.components.PlaylistGroupPickerDialog
import com.overlord.omnistream.ui.theme.*

@Composable
fun GDriveScreen(
    subscriptions: List<SubscriptionEntity>,
    groups: List<PlaylistGroupEntity> = emptyList(),
    currentGroupId: String = "default",
    isSyncing: Boolean,
    driveAccountState: DriveAccountState = DriveAccountState(),
    onSignInGoogle: () -> Unit = {},
    onSignOutGoogle: () -> Unit = {},
    onBrowseDriveFolders: suspend (mode: DriveBrowseMode, parentFolderId: String, searchQuery: String) -> DriveBrowseResult = { _, _, _ ->
        DriveBrowseResult(emptyList(), errorMessage = "未初始化瀏覽服務")
    },
    onAddFolder: (folderIdOrUrl: String, name: String, targetGroupId: String, newGroupName: String?) -> Unit,
    onDeleteFolder: (id: String) -> Unit,
    onRenameFolder: ((id: String, newName: String) -> Unit)? = null,
    onChangeTargetGroup: ((id: String, newGroupId: String) -> Unit)? = null,
    onSyncFolder: ((id: String) -> Unit)? = null,
    onSyncNow: () -> Unit,
    onManualBackup: () -> Unit = {},
    onManualRestore: () -> Unit = {}
) {
    var folderInput by remember { mutableStateOf("") }
    var folderNameInput by remember { mutableStateOf("") }
    
    // 清單選擇模式: "__AUTO__" (以此資料夾名稱自建新清單), "__CUSTOM__" (手動輸入新清單名稱), 或現有的 groupId
    var selectedTargetOption by remember { mutableStateOf("__AUTO__") }
    var customNewGroupName by remember { mutableStateOf("") }
    var isTargetDropdownExpanded by remember { mutableStateOf(false) }

    // 內建雲端資料夾瀏覽器開關
    var showFolderBrowser by remember { mutableStateOf(false) }

    // 手動貼連結/ID 表單預設收合（優先呈現 Google 登入 + 直接選取資料夾）
    var isAddFormExpanded by rememberSaveable { mutableStateOf(false) }

    var showRenameDialog by remember { mutableStateOf(false) }
    var renameTargetId by remember { mutableStateOf("") }
    var renameTargetName by remember { mutableStateOf("") }

    var showChangeGroupDialog by remember { mutableStateOf(false) }
    var changeGroupFolderId by remember { mutableStateOf("") }
    var changeGroupFolderName by remember { mutableStateOf("") }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(BgDark)
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp),
            contentPadding = PaddingValues(top = 16.dp, bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item {
                Text(
                    text = "Google 雲端硬碟自動同步",
                    color = TextPrimary,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(bottom = 4.dp)
                )
            }

            // 主流程 Card：登入 Google 帳號並直接瀏覽選擇雲端資料夾（免手動複製貼上 ID）
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = CardDark),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        if (driveAccountState.isSignedIn) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.AccountCircle,
                                    contentDescription = null,
                                    tint = CyanAccent,
                                    modifier = Modifier.size(28.dp)
                                )
                                Spacer(modifier = Modifier.width(10.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = driveAccountState.displayName?.takeIf { it.isNotBlank() } ?: "已連結 Google 帳號",
                                        color = TextPrimary,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    if (!driveAccountState.email.isNullOrBlank()) {
                                        Text(
                                            text = driveAccountState.email,
                                            color = CyanAccent.copy(alpha = 0.85f),
                                            fontSize = 11.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                                TextButton(
                                    onClick = onSignOutGoogle,
                                    enabled = !driveAccountState.isBusy,
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Logout,
                                        contentDescription = "登出",
                                        tint = TextSecondary,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("登出", color = TextSecondary, fontSize = 12.sp)
                                }
                            }

                            Spacer(modifier = Modifier.height(10.dp))

                            Button(
                                onClick = { showFolderBrowser = true },
                                enabled = !driveAccountState.isBusy,
                                colors = ButtonDefaults.buttonColors(containerColor = CyanAccent),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(
                                    imageVector = Icons.Default.FolderOpen,
                                    contentDescription = null,
                                    tint = BgDark,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = "瀏覽並加入雲端資料夾",
                                    color = BgDark,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        } else {
                            Row(
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.AccountCircle,
                                    contentDescription = null,
                                    tint = CyanAccent,
                                    modifier = Modifier.size(24.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = "登入 Google 帳號直接選資料夾（推薦）",
                                    color = CyanAccent,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = "登入後免開雲端硬碟複製 ID，直接瀏覽「我的雲端硬碟」、「與我共用」與搜尋資料夾，一鍵加入並支援私人資料夾背景播放。",
                                color = TextSecondary,
                                fontSize = 12.sp
                            )
                            Spacer(modifier = Modifier.height(10.dp))
                            Button(
                                onClick = onSignInGoogle,
                                enabled = !driveAccountState.isBusy,
                                colors = ButtonDefaults.buttonColors(containerColor = CyanAccent),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                if (driveAccountState.isBusy) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        color = BgDark,
                                        strokeWidth = 2.dp
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text("正在連接 Google...", color = BgDark, fontWeight = FontWeight.Bold)
                                } else {
                                    Text("登入 Google 帳號", color = BgDark, fontWeight = FontWeight.Bold)
                                }
                            }
                        }

                        if (!driveAccountState.lastError.isNullOrBlank()) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = "⚠️ ${driveAccountState.lastError}",
                                color = AmberAccent,
                                fontSize = 11.sp
                            )
                        }
                    }
                }
            }

            // 備援 Card：手動貼公開資料夾連結或 ID (可摺疊/展開)
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = CardDark),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { isAddFormExpanded = !isAddFormExpanded },
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(
                                    imageVector = if (isAddFormExpanded) Icons.Default.FolderOpen else Icons.Default.CreateNewFolder,
                                    contentDescription = null,
                                    tint = TextSecondary,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = if (isAddFormExpanded) "手動貼上公開資料夾連結 / ID（免登入備援）" else "🔗 備援：手動貼上公開資料夾連結 / ID（點擊展開）",
                                    color = TextSecondary,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                            IconButton(
                                onClick = { isAddFormExpanded = !isAddFormExpanded },
                                modifier = Modifier.size(28.dp)
                            ) {
                                Icon(
                                    imageVector = if (isAddFormExpanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                                    contentDescription = if (isAddFormExpanded) "收合表單" else "展開表單",
                                    tint = TextSecondary
                                )
                            }
                        }

                        if (isAddFormExpanded) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = "支援免登入自動遞迴掃描母資料夾與所有子資料夾內的音訊與字幕，並自動歸入母資料夾專屬清單！",
                                color = TextSecondary,
                                fontSize = 12.sp
                            )
                            Spacer(modifier = Modifier.height(10.dp))

                            OutlinedTextField(
                                value = folderNameInput,
                                onValueChange = { folderNameInput = it },
                                label = { Text("自訂名稱 (如: 每日新知 Podcast)") },
                                modifier = Modifier.fillMaxWidth()
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            OutlinedTextField(
                                value = folderInput,
                                onValueChange = { folderInput = it },
                                label = { Text("資料夾網址或 ID") },
                                placeholder = { Text("https://drive.google.com/drive/folders/...") },
                                modifier = Modifier.fillMaxWidth()
                            )
                            Spacer(modifier = Modifier.height(10.dp))

                            // 目標播放清單選擇
                            Text(
                                text = "指定存入的播放清單：",
                                color = TextPrimary,
                                fontSize = 13.sp,
                                fontWeight = androidx.compose.ui.text.font.FontWeight.Medium
                            )
                            Spacer(modifier = Modifier.height(4.dp))

                            Box(modifier = Modifier.fillMaxWidth()) {
                                OutlinedButton(
                                    onClick = { isTargetDropdownExpanded = true },
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(8.dp),
                                    colors = ButtonDefaults.outlinedButtonColors(containerColor = SurfaceDark)
                                ) {
                                    val currentLabel = when (selectedTargetOption) {
                                        "__AUTO__" -> "✨ 自動以此資料夾名稱建立獨立清單 (推薦)"
                                        "__CUSTOM__" -> "➕ 自訂全新播放清單名稱"
                                        else -> "📁 " + (groups.find { it.id == selectedTargetOption }?.name ?: "現有清單")
                                    }
                                    Text(
                                        text = currentLabel,
                                        color = CyanAccent,
                                        fontSize = 13.sp,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Icon(Icons.Default.ArrowDropDown, contentDescription = null, tint = CyanAccent)
                                }

                                DropdownMenu(
                                    expanded = isTargetDropdownExpanded,
                                    onDismissRequest = { isTargetDropdownExpanded = false },
                                    modifier = Modifier.background(CardDark)
                                ) {
                                    DropdownMenuItem(
                                        text = { Text("✨ 自動以此資料夾名稱建立獨立清單", color = CyanAccent) },
                                        onClick = {
                                            selectedTargetOption = "__AUTO__"
                                            isTargetDropdownExpanded = false
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("➕ 自訂全新播放清單名稱...", color = AmberAccent) },
                                        onClick = {
                                            selectedTargetOption = "__CUSTOM__"
                                            isTargetDropdownExpanded = false
                                        }
                                    )
                                    HorizontalDivider(color = SurfaceDark)
                                    groups.forEach { group ->
                                        DropdownMenuItem(
                                            text = { Text("📁 " + group.name, color = TextPrimary) },
                                            onClick = {
                                                selectedTargetOption = group.id
                                                isTargetDropdownExpanded = false
                                            }
                                        )
                                    }
                                }
                            }

                            if (selectedTargetOption == "__CUSTOM__") {
                                Spacer(modifier = Modifier.height(8.dp))
                                OutlinedTextField(
                                    value = customNewGroupName,
                                    onValueChange = { customNewGroupName = it },
                                    label = { Text("請輸入全新播放清單名稱") },
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }

                            Spacer(modifier = Modifier.height(14.dp))

                            Button(
                                onClick = {
                                    if (folderInput.isNotBlank()) {
                                        val finalNewName = if (selectedTargetOption == "__CUSTOM__") customNewGroupName.trim() else null
                                        onAddFolder(folderInput, folderNameInput.ifBlank { "雲端資料夾" }, selectedTargetOption, finalNewName)
                                        folderInput = ""
                                        folderNameInput = ""
                                        customNewGroupName = ""
                                        isAddFormExpanded = false
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = CyanAccent),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("新增並載入至指定清單", color = BgDark, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                            }
                        }
                    }
                }
            }

            // 監控狀態 Header
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "已監控資料夾 (${subscriptions.size})",
                        color = TextPrimary,
                        fontSize = 16.sp,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold
                    )

                    Button(
                        onClick = onSyncNow,
                        enabled = !isSyncing,
                        colors = ButtonDefaults.buttonColors(containerColor = SurfaceDark)
                    ) {
                        if (isSyncing) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                color = CyanAccent,
                                strokeWidth = 2.dp
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("同步中...", color = CyanAccent)
                        } else {
                            Icon(Icons.Default.Sync, contentDescription = "同步", tint = CyanAccent, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("同步全部", color = CyanAccent)
                        }
                    }
                }
            }

            // 備份與還原按鈕
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = onManualBackup,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("💾 立即備份設定", color = CyanAccent, fontSize = 12.sp)
                    }
                    OutlinedButton(
                        onClick = onManualRestore,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("🔄 從檔案還原", color = CyanAccent, fontSize = 12.sp)
                    }
                }
            }

            if (subscriptions.isEmpty()) {
                item {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = if (driveAccountState.isSignedIn) {
                                "尚未加入任何雲端資料夾\n點擊上方「瀏覽並加入雲端資料夾」直接挑選要播放的資料夾"
                            } else {
                                "尚未加入任何雲端資料夾\n請點擊上方「登入 Google 帳號」直接瀏覽選取，或展開備援手動貼上公開連結"
                            },
                            color = TextSecondary,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                            fontSize = 13.sp
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        Card(
                            colors = CardDefaults.cardColors(containerColor = SurfaceDark),
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("找不到先前的雲端資料夾？", color = AmberAccent, fontSize = 13.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                                    Text("若曾備份過，點擊此處立即從備份檔案快速還原", color = TextSecondary, fontSize = 11.sp)
                                }
                                Spacer(modifier = Modifier.width(8.dp))
                                Button(
                                    onClick = onManualRestore,
                                    colors = ButtonDefaults.buttonColors(containerColor = AmberAccent),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                ) {
                                    Text("📂 還原", color = BgDark, fontSize = 12.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                                }
                            }
                        }
                    }
                }
            } else {
                items(subscriptions, key = { it.id }) { sub ->
                    val targetGroupName = groups.find { it.id == sub.targetPlaylistGroupId }?.name ?: "預設清單"
                    Card(
                        colors = CardDefaults.cardColors(containerColor = CardDark),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp)
                        ) {
                            // 上半部：圖示 + 名稱 + 操作按鈕群
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.CloudDone,
                                    contentDescription = null,
                                    tint = CyanAccent,
                                    modifier = Modifier.size(24.dp)
                                )
                                Spacer(modifier = Modifier.width(10.dp))
                                Text(
                                    text = sub.name,
                                    color = TextPrimary,
                                    fontSize = 15.sp,
                                    fontWeight = androidx.compose.ui.text.font.FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    IconButton(
                                        onClick = { onSyncFolder?.invoke(sub.id) },
                                        enabled = !isSyncing,
                                        modifier = Modifier.size(32.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Sync,
                                            contentDescription = "同步此資料夾",
                                            tint = CyanAccent,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                    IconButton(
                                        onClick = {
                                            renameTargetId = sub.id
                                            renameTargetName = sub.name
                                            showRenameDialog = true
                                        },
                                        modifier = Modifier.size(32.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Edit,
                                            contentDescription = "自訂加註/修改名稱",
                                            tint = CyanAccent,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                    IconButton(
                                        onClick = { onDeleteFolder(sub.id) },
                                        modifier = Modifier.size(32.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Delete,
                                            contentDescription = "刪除",
                                            tint = RedAccent.copy(alpha = 0.85f),
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }
                            }

                            Spacer(modifier = Modifier.height(8.dp))

                            // 下半部：收納播放清單徽章（滿寬整行呈現，保證在同一行絕對不落字）
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = SurfaceDark,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        changeGroupFolderId = sub.id
                                        changeGroupFolderName = sub.name
                                        showChangeGroupDialog = true
                                    }
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.QueueMusic,
                                        contentDescription = null,
                                        tint = CyanAccent,
                                        modifier = Modifier.size(14.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = "收納至: $targetGroupName (點擊變更)",
                                        color = CyanAccent,
                                        fontSize = 11.sp,
                                        fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // 修改資料夾名稱 Dialog
        if (showRenameDialog) {
            AlertDialog(
                onDismissRequest = { showRenameDialog = false },
                title = { Text("修改資料夾名稱 / 自訂加註", color = TextPrimary) },
                text = {
                    OutlinedTextField(
                        value = renameTargetName,
                        onValueChange = { renameTargetName = it },
                        label = { Text("自訂名稱或備註") },
                        modifier = Modifier.fillMaxWidth()
                    )
                },
                confirmButton = {
                    Button(
                        onClick = {
                            if (renameTargetName.isNotBlank()) {
                                onRenameFolder?.invoke(renameTargetId, renameTargetName.trim())
                                showRenameDialog = false
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = CyanAccent)
                    ) {
                        Text("儲存", color = BgDark)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showRenameDialog = false }) {
                        Text("取消", color = TextSecondary)
                    }
                },
                containerColor = CardDark
            )
        }

        // 變更資料夾綁定播放清單 Dialog（共用統一可捲動元件）
        if (showChangeGroupDialog) {
            val currentTargetGroupId = subscriptions.firstOrNull { it.id == changeGroupFolderId }?.targetPlaylistGroupId
            PlaylistGroupPickerDialog(
                title = "變更「$changeGroupFolderName」收納清單",
                subtitle = "選擇後，後續同步的音訊將自動存入所選播放清單：",
                groups = groups,
                selectedGroupId = currentTargetGroupId,
                onSelectGroup = { group ->
                    onChangeTargetGroup?.invoke(changeGroupFolderId, group.id)
                    showChangeGroupDialog = false
                },
                onDismiss = { showChangeGroupDialog = false }
            )
        }

        // 內建 Google 雲端資料夾瀏覽器 Dialog
        if (showFolderBrowser) {
            val accountLabel = buildString {
                val name = driveAccountState.displayName?.takeIf { it.isNotBlank() }
                val email = driveAccountState.email?.takeIf { it.isNotBlank() }
                when {
                    name != null && email != null -> append("$name ($email)")
                    email != null -> append(email)
                    name != null -> append(name)
                    else -> append("Google 雲端硬碟")
                }
            }
            DriveFolderBrowserDialog(
                accountLabel = accountLabel,
                groups = groups,
                subscribedFolderIds = subscriptions.map { it.id }.toSet(),
                onBrowse = onBrowseDriveFolders,
                onSelectFolder = { folderId, folderName, targetOpt, customName ->
                    onAddFolder(folderId, folderName, targetOpt, customName)
                },
                onRequestReauth = onSignInGoogle,
                onDismiss = { showFolderBrowser = false }
            )
        }
    }
}

