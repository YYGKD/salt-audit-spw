package com.saltaudit.spw.audit.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun SettingsDiagnosticScreen(controller: AuditUiController) {
    val palette = LocalAuditPalette.current
    val settings by controller.settings.collectAsState()
    val diag by controller.diagnostics.collectAsState()

    val scrollState = rememberScrollState()
    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
                .padding(end = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Host Bridge Diagnostics Card
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(palette.surface)
                    .border(1.dp, palette.border, RoundedCornerShape(12.dp))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    BasicText(
                        text = "宿主桥接与解码引擎自检（SPW ${diag.spwVersion}）",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = TextStyle(color = palette.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AuditButton("独立窗口打开", onClick = controller::openStandaloneWindow)
                        AuditButton("重新自检", onClick = controller::refreshDiagnostics, primary = true)
                    }
                }

                DiagnosticRow("左侧栏原生嵌入", diag.sidebarHookReady, diag.sidebarStatus)
                DiagnosticRow("SPW 原生歌单直写", diag.nativePlaylistReady, diag.nativePlaylistStatus)
                DiagnosticRow("曲库深度元数据桥接", diag.trackRepoReady, diag.trackRepoStatus)
                DiagnosticRow(
                    "宿主 BASS 解码引擎",
                    diag.bassDecoderReady,
                    if (diag.bassLoadedPlugins.isNotEmpty()) {
                        "${diag.bassDecoderStatus}（已加载插件：${diag.bassLoadedPlugins.joinToString(", ")}）"
                    } else {
                        diag.bassDecoderStatus
                    }
                )
            }

            // Scan & Playlist Settings Card
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(palette.surface)
                    .border(1.dp, palette.border, RoundedCornerShape(12.dp))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                BasicText(
                    "扫描与行为设置",
                    style = TextStyle(color = palette.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                )

                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    BasicText("频谱抽样点数：", style = TextStyle(color = palette.textSecondary, fontSize = 12.sp))
                    listOf(2 to "快速 (2点)", 3 to "均衡 (3点)", 5 to "深度 (5点)").forEach { (pts, label) ->
                        AuditToggleChip(
                            label = label,
                            checked = settings.samplePoints == pts,
                            onToggle = { controller.updateSettings { it.copy(samplePoints = pts) } }
                        )
                    }
                }

                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    BasicText("扫描并发线程：", style = TextStyle(color = palette.textSecondary, fontSize = 12.sp))
                    listOf(1 to "1 线程（最省内存）", 2 to "2 线程（推荐）").forEach { (c, label) ->
                        AuditToggleChip(
                            label = label,
                            checked = settings.scanConcurrency == c,
                            onToggle = { controller.updateSettings { it.copy(scanConcurrency = c) } }
                        )
                    }
                }

                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    AuditToggleChip(
                        label = "检查封面清晰度与体积异常",
                        checked = settings.checkCoverSize,
                        onToggle = { controller.updateSettings { it.copy(checkCoverSize = !it.checkCoverSize) } }
                    )
                    AuditToggleChip(
                        label = "扫描完成后自动同步动态歌单",
                        checked = settings.autoSyncAfterScan,
                        onToggle = { controller.updateSettings { it.copy(autoSyncAfterScan = !it.autoSyncAfterScan) } }
                    )
                }

                Spacer(Modifier.height(4.dp))

                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    BasicText("左侧栏名称：", style = TextStyle(color = palette.textSecondary, fontSize = 12.sp), modifier = Modifier.width(100.dp))
                    AuditTextField(
                        value = settings.sidebarLabel,
                        onValueChange = { v -> controller.updateSettings { it.copy(sidebarLabel = v) } },
                        placeholder = "盐检",
                        modifier = Modifier.width(160.dp)
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    BasicText("安全隔离目录：", style = TextStyle(color = palette.textSecondary, fontSize = 12.sp), modifier = Modifier.width(100.dp))
                    AuditTextField(
                        value = settings.quarantineDir,
                        onValueChange = { v -> controller.updateSettings { it.copy(quarantineDir = v) } },
                        placeholder = "留空则使用插件数据目录下的 quarantine 文件夹",
                        modifier = Modifier.weight(1f)
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    BasicText("M3U8 导出目录：", style = TextStyle(color = palette.textSecondary, fontSize = 12.sp), modifier = Modifier.width(100.dp))
                    AuditTextField(
                        value = settings.m3u8Dir,
                        onValueChange = { v -> controller.updateSettings { it.copy(m3u8Dir = v) } },
                        placeholder = "留空则使用插件数据目录下的 playlists 文件夹",
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
        AuditVerticalScrollbar(
            scrollState = scrollState,
            modifier = Modifier.align(Alignment.CenterEnd)
        )
    }
}

@Composable
private fun DiagnosticRow(title: String, ok: Boolean, detail: String) {
    val palette = LocalAuditPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(palette.surfaceElevated.copy(alpha = 0.6f))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        AuditBadge(
            text = if (ok) "正常" else "降级",
            fg = if (ok) palette.success else palette.warning,
            bg = if (ok) palette.successSoft else palette.warningSoft
        )
        BasicText(
            text = title,
            style = TextStyle(color = palette.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.Medium),
            modifier = Modifier.width(140.dp)
        )
        BasicText(
            text = detail,
            style = TextStyle(color = palette.textSecondary, fontSize = 12.sp),
            modifier = Modifier.weight(1f)
        )
    }
}
