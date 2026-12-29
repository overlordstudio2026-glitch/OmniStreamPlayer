package com.overlord.omnistream.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.overlord.omnistream.data.local.entity.PlaylistGroupEntity
import com.overlord.omnistream.ui.theme.*

/**
 * 全 App 統一的播放清單選擇對話框（單一 UI 來源）：
 * - 供播放清單移動、Google 雲端資料夾變更收納清單、YouTube 訂閱變更收納清單共用
 * - 內建 LazyColumn 可捲動清單與高度上限，無論建立多少播放清單皆可完整捲動選取，絕不截斷
 */
@Composable
fun PlaylistGroupPickerDialog(
    title: String,
    subtitle: String,
    groups: List<PlaylistGroupEntity>,
    selectedGroupId: String? = null,
    excludedGroupId: String? = null,
    emptyMessage: String = "目前沒有其他播放清單，請先建立新清單！",
    onSelectGroup: (PlaylistGroupEntity) -> Unit,
    onDismiss: () -> Unit
) {
    val displayGroups = if (excludedGroupId.isNullOrBlank()) {
        groups
    } else {
        groups.filter { it.id != excludedGroupId }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = title,
                color = TextPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = subtitle,
                    color = TextSecondary,
                    fontSize = 13.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                if (displayGroups.size > 5) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "共 ${displayGroups.size} 個播放清單（可上下滑動選擇）",
                        color = CyanAccent.copy(alpha = 0.85f),
                        fontSize = 11.sp
                    )
                }
                Spacer(modifier = Modifier.height(10.dp))

                if (displayGroups.isEmpty()) {
                    Text(
                        text = emptyMessage,
                        color = TextSecondary,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(vertical = 8.dp)
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 340.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        items(displayGroups, key = { it.id }) { group ->
                            val isSelected = !selectedGroupId.isNullOrBlank() && group.id == selectedGroupId
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(
                                        if (isSelected) CyanAccent.copy(alpha = 0.14f) else BgDark.copy(alpha = 0.45f)
                                    )
                                    .clickable { onSelectGroup(group) }
                                    .padding(horizontal = 12.dp, vertical = 11.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "📁 ${group.name}",
                                    color = if (isSelected) TextPrimary else CyanAccent,
                                    fontSize = 14.sp,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                if (isSelected) {
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Icon(
                                        imageVector = Icons.Default.Check,
                                        contentDescription = "目前清單",
                                        tint = CyanAccent,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消", color = TextSecondary)
            }
        },
        containerColor = CardDark
    )
}
