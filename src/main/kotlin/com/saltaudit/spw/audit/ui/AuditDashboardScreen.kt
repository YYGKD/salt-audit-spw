@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.saltaudit.spw.audit.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.saltaudit.spw.audit.model.AuditIssueKind
import com.saltaudit.spw.audit.model.AuditedTrack
import com.saltaudit.spw.audit.model.DuplicateGroup
import com.saltaudit.spw.audit.model.LosslessVerdict
import com.saltaudit.spw.audit.model.QuarantineRecord

private enum class AuditSubTab(val label: String) {
    SUSPECT("疑似假无损"),
    DUPLICATES("重复曲目"),
    METADATA("元数据与死链"),
    ALL("全部曲目"),
    QUARANTINE("安全隔离区")
}

@Composable
fun AuditDashboardScreen(controller: AuditUiController) {
    val palette = LocalAuditPalette.current
    val report by controller.report.collectAsState()
    val progress by controller.scanProgress.collectAsState()
    val quarantine by controller.quarantineRecords.collectAsState()

    var activeSubTab by remember { mutableStateOf(AuditSubTab.SUSPECT) }
    var searchQuery by remember { mutableStateOf("") }
    var selectedTrackId by remember { mutableStateOf<String?>(null) }

    val trackById = remember(report.tracks) { report.tracks.associateBy { it.trackId } }

    val filteredTracks = remember(report.tracks, activeSubTab, searchQuery) {
        val base = when (activeSubTab) {
            AuditSubTab.SUSPECT -> report.tracks.filter { it.verdict.isSuspicious }
                .sortedBy { it.spectrum?.cutoffHz ?: 999_999 }
            AuditSubTab.METADATA -> report.tracks.filter { t ->
                t.issues.any {
                    it == AuditIssueKind.UNREADABLE_FILE ||
                        it == AuditIssueKind.MISSING_COVER ||
                        it == AuditIssueKind.LOW_RES_COVER ||
                        it == AuditIssueKind.OVERSIZED_COVER ||
                        it == AuditIssueKind.MISSING_YEAR ||
                        it == AuditIssueKind.MISSING_GENRE ||
                        it == AuditIssueKind.MISSING_ALBUM
                }
            }
            AuditSubTab.ALL -> report.tracks
            else -> emptyList()
        }
        val q = searchQuery.trim().lowercase()
        if (q.isEmpty()) base else base.filter {
            it.title.lowercase().contains(q) ||
                it.artist.lowercase().contains(q) ||
                it.album.lowercase().contains(q) ||
                it.format.lowercase().contains(q)
        }
    }

    val selectedTrack = selectedTrackId?.let { id ->
        filteredTracks.firstOrNull { it.trackId == id }
    } ?: filteredTracks.firstOrNull()

    Column(modifier = Modifier.fillMaxSize()) {
        // Overview Summary Row
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(palette.surface)
                    .border(1.dp, palette.border, RoundedCornerShape(12.dp))
                    .padding(horizontal = 14.dp, vertical = 10.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    HealthScoreRing(score = report.healthScore)
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        BasicText(
                            text = "曲库健康总览",
                            style = TextStyle(color = palette.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        )
                        BasicText(
                            text = "已体检 ${report.totalTracks} 首 · 无损 ${report.losslessCount} 首（Hi-Res ${report.hiresCount}）",
                            style = TextStyle(color = palette.textSecondary, fontSize = 12.sp)
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (progress.running) {
                                AuditButton(text = "停止扫描", onClick = controller::cancelScan, danger = true)
                            } else {
                                AuditButton(text = "增量扫描曲库", onClick = { controller.startScan(false) }, primary = true)
                                AuditButton(text = "全量强制重扫", onClick = { controller.startScan(true) })
                            }
                        }
                    }
                }
            }

            StatMiniCard(
                label = "疑似假无损",
                value = "${report.fakeLosslessCount + report.suspectCount}",
                accent = if (report.fakeLosslessCount + report.suspectCount > 0) palette.danger else palette.success,
                modifier = Modifier.weight(1f)
            )
            StatMiniCard(
                label = "重复分组",
                value = "${report.duplicateGroups.size}",
                accent = if (report.duplicateGroups.isNotEmpty()) palette.warning else palette.success,
                modifier = Modifier.weight(1f)
            )
            StatMiniCard(
                label = "失效 / 缺封面",
                value = "${report.unreadableCount} / ${report.issueCounts[AuditIssueKind.MISSING_COVER] ?: 0}",
                accent = if (report.unreadableCount > 0) palette.danger else palette.textPrimary,
                modifier = Modifier.weight(1f)
            )
            StatMiniCard(
                label = "已安全隔离",
                value = "${quarantine.size}",
                accent = palette.info,
                modifier = Modifier.weight(1f)
            )
        }

        // Scan Progress Strip
        if (progress.running || progress.errorMessage != null) {
            Spacer(Modifier.height(10.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(palette.surface)
                    .border(1.dp, palette.border, RoundedCornerShape(10.dp))
                    .padding(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    BasicText(
                        text = progress.errorMessage ?: "${progress.phase}：${progress.currentTrackTitle}",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = TextStyle(
                            color = if (progress.errorMessage != null) palette.danger else palette.textPrimary,
                            fontSize = 12.sp
                        ),
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(12.dp))
                    BasicText(
                        text = "${progress.completed} / ${progress.total}（缓存命中 ${progress.cachedHits} · 新分析 ${progress.analyzedFresh}）",
                        style = TextStyle(color = palette.textSecondary, fontSize = 11.sp)
                    )
                }
                Spacer(Modifier.height(6.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(palette.surfaceElevated)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(progress.fraction)
                            .fillMaxHeight()
                            .background(palette.accent)
                    )
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        // Sub-Tab Filter Bar + Search
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            FlowRow(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                AuditSubTab.entries.forEach { tab ->
                    val count = when (tab) {
                        AuditSubTab.SUSPECT -> report.fakeLosslessCount + report.suspectCount
                        AuditSubTab.DUPLICATES -> report.duplicateGroups.size
                        AuditSubTab.METADATA -> report.tracks.count { t ->
                            t.issues.any { it != AuditIssueKind.FAKE_LOSSLESS && it != AuditIssueKind.SUSPECT_TRANSCODE && it != AuditIssueKind.DUPLICATE_EXACT && it != AuditIssueKind.DUPLICATE_METADATA }
                        }
                        AuditSubTab.ALL -> report.totalTracks
                        AuditSubTab.QUARANTINE -> quarantine.size
                    }
                    AuditToggleChip(
                        label = "${tab.label} ($count)",
                        checked = activeSubTab == tab,
                        onToggle = { activeSubTab = tab }
                    )
                }
            }
            if (activeSubTab != AuditSubTab.QUARANTINE && activeSubTab != AuditSubTab.DUPLICATES) {
                AuditTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = "筛选歌名 / 歌手 / 专辑 / 格式...",
                    modifier = Modifier.width(230.dp)
                )
            }
        }

        Spacer(Modifier.height(10.dp))

        // Main Split Content
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when (activeSubTab) {
                AuditSubTab.DUPLICATES -> DuplicateGroupsPane(
                    groups = report.duplicateGroups,
                    trackById = trackById,
                    onQuarantine = { t -> controller.quarantineTrack(t, "重复低音质副本清理") },
                    onOpenExplorer = controller::openInExplorer
                )
                AuditSubTab.QUARANTINE -> QuarantinePane(
                    records = quarantine,
                    onRestore = controller::restoreQuarantineRecord,
                    onDelete = controller::deleteQuarantineRecord,
                    onOpenExplorer = controller::openInExplorer
                )
                else -> TrackSplitPane(
                    tracks = filteredTracks,
                    selectedTrack = selectedTrack,
                    listResetKey = activeSubTab to searchQuery,
                    onSelect = { selectedTrackId = it.trackId },
                    onQuarantine = { t -> controller.quarantineTrack(t, "曲库体检隔离：${t.verdict.displayName}") },
                    onOpenExplorer = controller::openInExplorer
                )
            }
        }
    }
}

@Composable
private fun TrackSplitPane(
    tracks: List<AuditedTrack>,
    selectedTrack: AuditedTrack?,
    listResetKey: Any,
    onSelect: (AuditedTrack) -> Unit,
    onQuarantine: (AuditedTrack) -> Unit,
    onOpenExplorer: (String) -> Unit
) {
    val palette = LocalAuditPalette.current
    if (tracks.isEmpty()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clip(RoundedCornerShape(12.dp))
                .background(palette.surface)
                .border(1.dp, palette.border, RoundedCornerShape(12.dp)),
            contentAlignment = Alignment.Center
        ) {
            BasicText(
                text = "当前分类暂无曲目。可点击上方「增量扫描曲库」开始全面体检。",
                style = TextStyle(color = palette.textMuted, fontSize = 13.sp)
            )
        }
        return
    }

    Row(modifier = Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        // Left: Track list
        val listState = rememberLazyListState()
        LaunchedEffect(listResetKey) {
            listState.scrollToItem(0)
        }
        Box(
            modifier = Modifier
                .weight(0.52f)
                .fillMaxHeight()
                .clip(RoundedCornerShape(12.dp))
                .background(palette.surface)
                .border(1.dp, palette.border, RoundedCornerShape(12.dp))
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 8.dp, top = 8.dp, end = 14.dp, bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(tracks, key = { it.trackId }) { track ->
                    val isSelected = selectedTrack?.trackId == track.trackId
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (isSelected) palette.accentSoft else palette.surfaceElevated.copy(alpha = 0.55f))
                            .border(
                                1.dp,
                                if (isSelected) palette.accent else palette.border.copy(alpha = 0.45f),
                                RoundedCornerShape(8.dp)
                            )
                            .clickable { onSelect(track) }
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            BasicText(
                                text = track.title.ifBlank { track.path.substringAfterLast('\\') },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = TextStyle(color = palette.textPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                            )
                            BasicText(
                                text = "${track.artist.ifBlank { "未知艺人" }} · ${track.format.ifBlank { "?" }} · ${formatSampleRate(track.sampleRate, track.bitsPerSample)}",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = TextStyle(color = palette.textMuted, fontSize = 11.sp)
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        AuditBadge(
                            text = track.verdict.displayName,
                            fg = palette.verdictColor(track.verdict),
                            bg = palette.verdictSoftBg(track.verdict)
                        )
                    }
                }
            }
            AuditVerticalScrollbar(
                listState = listState,
                modifier = Modifier.align(Alignment.CenterEnd)
            )
        }

        // Right: Inspector + Spectrum Canvas
        val detailScroll = rememberScrollState()
        LaunchedEffect(selectedTrack?.trackId) {
            detailScroll.scrollTo(0)
        }
        Box(
            modifier = Modifier
                .weight(0.48f)
                .fillMaxHeight()
                .clip(RoundedCornerShape(12.dp))
                .background(palette.surface)
                .border(1.dp, palette.border, RoundedCornerShape(12.dp))
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(detailScroll)
                    .padding(start = 14.dp, top = 14.dp, end = 16.dp, bottom = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (selectedTrack == null) {
                    BasicText("点击左侧歌曲查看频谱鉴伪详情", style = TextStyle(color = palette.textMuted, fontSize = 12.sp))
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            BasicText(
                                text = selectedTrack.title.ifBlank { "未命名曲目" },
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                style = TextStyle(color = palette.textPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                            )
                            BasicText(
                                text = "${selectedTrack.artist} · ${selectedTrack.album.ifBlank { "未知专辑" }}",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = TextStyle(color = palette.textSecondary, fontSize = 12.sp)
                            )
                        }
                        AuditBadge(
                            text = selectedTrack.verdict.displayName,
                            fg = palette.verdictColor(selectedTrack.verdict),
                            bg = palette.verdictSoftBg(selectedTrack.verdict)
                        )
                    }

                    // Spec Row
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        AuditBadge(selectedTrack.format.ifBlank { "未知格式" }, palette.accent, palette.accentSoft)
                        AuditBadge(formatSampleRate(selectedTrack.sampleRate, selectedTrack.bitsPerSample), palette.textPrimary, palette.surfaceElevated)
                        if (selectedTrack.bitrateKbps > 0) {
                            AuditBadge("${selectedTrack.bitrateKbps} kbps", palette.textSecondary, palette.surfaceElevated)
                        }
                        AuditBadge(formatSizeMb(selectedTrack.fileSize), palette.textSecondary, palette.surfaceElevated)
                        AuditBadge(formatDuration(selectedTrack.durationMs), palette.textSecondary, palette.surfaceElevated)
                    }

                    // Spectrum Chart
                    val spec = selectedTrack.spectrum
                    if (spec != null) {
                        SpectrumChartCard(spectrum = spec, verdict = selectedTrack.verdict)
                    } else {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(palette.surfaceElevated)
                                .padding(12.dp)
                        ) {
                            BasicText(
                                text = if (selectedTrack.verdict == LosslessVerdict.LOSSY_SOURCE) {
                                    "有损音频容器（${selectedTrack.format}），已跳过无损频谱鉴伪。"
                                } else {
                                    "暂无频谱采样数据（状态：${selectedTrack.verdict.displayName}）。"
                                },
                                style = TextStyle(color = palette.textSecondary, fontSize = 12.sp)
                            )
                        }
                    }

                    // Issues List
                    if (selectedTrack.issues.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            BasicText(
                                "发现的体检问题（${selectedTrack.issues.size} 项）",
                                style = TextStyle(color = palette.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                selectedTrack.issues.forEach { issue ->
                                    AuditBadge(issue.displayName, palette.warning, palette.warningSoft)
                                }
                            }
                        }
                    }

                    // Cover + File Path
                    BasicText(
                        text = "封面：${if (selectedTrack.coverInfo.hasCover) "${selectedTrack.coverInfo.width}×${selectedTrack.coverInfo.height} (${formatSizeMb(selectedTrack.coverInfo.sizeBytes.toLong())})" else "无内嵌封面"} · 播放 ${selectedTrack.playCount} 次",
                        style = TextStyle(color = palette.textSecondary, fontSize = 12.sp)
                    )
                    BasicText(
                        text = selectedTrack.path,
                        style = TextStyle(color = palette.textMuted, fontSize = 11.sp)
                    )

                    // Actions
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AuditButton(
                            text = "在资源管理器中定位",
                            onClick = { onOpenExplorer(selectedTrack.path) }
                        )
                        AuditButton(
                            text = "移入安全隔离区",
                            onClick = { onQuarantine(selectedTrack) },
                            danger = true,
                            enabled = selectedTrack.readable
                        )
                    }
                }
            }
            AuditVerticalScrollbar(
                scrollState = detailScroll,
                modifier = Modifier.align(Alignment.CenterEnd)
            )
        }
    }
}

@Composable
private fun DuplicateGroupsPane(
    groups: List<DuplicateGroup>,
    trackById: Map<String, AuditedTrack>,
    onQuarantine: (AuditedTrack) -> Unit,
    onOpenExplorer: (String) -> Unit
) {
    val palette = LocalAuditPalette.current
    if (groups.isEmpty()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clip(RoundedCornerShape(12.dp))
                .background(palette.surface)
                .border(1.dp, palette.border, RoundedCornerShape(12.dp)),
            contentAlignment = Alignment.Center
        ) {
            BasicText("太棒了！当前曲库未发现重复曲目。", style = TextStyle(color = palette.success, fontSize = 13.sp))
        }
        return
    }

    val dupListState = rememberLazyListState()
    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            state = dupListState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(end = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            items(groups, key = { it.groupId }) { group ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(palette.surface)
                        .border(1.dp, palette.border, RoundedCornerShape(12.dp))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        BasicText(
                            text = "${group.label}（共 ${group.trackIds.size} 个副本）",
                            style = TextStyle(color = palette.textPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        )
                        AuditBadge(group.kind.displayName, palette.warning, palette.warningSoft)
                    }
                    group.trackIds.mapNotNull { trackById[it] }.forEach { track ->
                        val keep = track.trackId == group.recommendedKeepId
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (keep) palette.successSoft else palette.surfaceElevated)
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                    if (keep) {
                                        AuditBadge("建议保留", palette.success, palette.surface)
                                    } else {
                                        AuditBadge("冗余副本", palette.warning, palette.surface)
                                    }
                                    BasicText(
                                        text = "${track.format} · ${formatSampleRate(track.sampleRate, track.bitsPerSample)} · ${formatSizeMb(track.fileSize)} · ${track.verdict.displayName}",
                                        style = TextStyle(color = palette.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                                    )
                                }
                                BasicText(
                                    text = track.path,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    style = TextStyle(color = palette.textMuted, fontSize = 11.sp)
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                AuditButton("定位", onClick = { onOpenExplorer(track.path) })
                                if (!keep) {
                                    AuditButton("隔离此副本", onClick = { onQuarantine(track) }, danger = true)
                                }
                            }
                        }
                    }
                }
            }
        }
        AuditVerticalScrollbar(
            listState = dupListState,
            modifier = Modifier.align(Alignment.CenterEnd)
        )
    }
}

@Composable
private fun QuarantinePane(
    records: List<QuarantineRecord>,
    onRestore: (String) -> Unit,
    onDelete: (String) -> Unit,
    onOpenExplorer: (String) -> Unit
) {
    val palette = LocalAuditPalette.current
    if (records.isEmpty()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clip(RoundedCornerShape(12.dp))
                .background(palette.surface)
                .border(1.dp, palette.border, RoundedCornerShape(12.dp)),
            contentAlignment = Alignment.Center
        ) {
            BasicText(
                "安全隔离区为空。所有清理操作会先移动文件到这里，确认无误后再彻底删除，随时可一键还原。",
                style = TextStyle(color = palette.textMuted, fontSize = 12.sp)
            )
        }
        return
    }

    val quarantineListState = rememberLazyListState()
    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            state = quarantineListState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(end = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(records, key = { it.id }) { rec ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(palette.surface)
                        .border(1.dp, palette.border, RoundedCornerShape(10.dp))
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        BasicText(
                            text = "${rec.title.ifBlank { rec.originalPath.substringAfterLast('\\') }} · ${rec.artist}",
                            style = TextStyle(color = palette.textPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        )
                        BasicText(
                            text = "原因：${rec.reason} · 大小 ${formatSizeMb(rec.fileSize)}",
                            style = TextStyle(color = palette.textSecondary, fontSize = 11.sp)
                        )
                        BasicText(
                            text = "原路径：${rec.originalPath}",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = TextStyle(color = palette.textMuted, fontSize = 11.sp)
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        AuditButton("打开位置", onClick = { onOpenExplorer(rec.quarantinedPath) })
                        AuditButton("还原原路径", onClick = { onRestore(rec.id) }, primary = true)
                        AuditButton("彻底删除", onClick = { onDelete(rec.id) }, danger = true)
                    }
                }
            }
        }
        AuditVerticalScrollbar(
            listState = quarantineListState,
            modifier = Modifier.align(Alignment.CenterEnd)
        )
    }
}
