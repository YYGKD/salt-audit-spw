package com.saltaudit.spw.audit.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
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
import com.saltaudit.spw.audit.model.LosslessVerdict
import com.saltaudit.spw.audit.model.RuleCombinator
import com.saltaudit.spw.audit.model.RuleField
import com.saltaudit.spw.audit.model.RuleGroup
import com.saltaudit.spw.audit.model.RuleOperator
import com.saltaudit.spw.audit.model.RuleValueKind
import com.saltaudit.spw.audit.model.SmartPlaylistCondition
import com.saltaudit.spw.audit.model.SmartPlaylistDefinition
import com.saltaudit.spw.audit.model.SortDirection
import com.saltaudit.spw.audit.model.SortField
import com.saltaudit.spw.audit.playlist.RuleEvaluator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.UUID

private val NO_VALUE_OPERATORS = setOf(
    RuleOperator.IS_TRUE,
    RuleOperator.IS_FALSE,
    RuleOperator.IS_EMPTY,
    RuleOperator.IS_NOT_EMPTY
)

private data class PlaylistCountKey(
    val id: String,
    val rootGroup: RuleGroup,
    val maxTracks: Int
)

private fun SmartPlaylistDefinition.withoutHostSyncMeta(): SmartPlaylistDefinition = copy(
    linkedNativePlaylistId = null,
    lastSyncedAtMs = 0L,
    lastMatchedCount = 0
)

@Composable
fun SmartPlaylistScreen(controller: AuditUiController) {
    val palette = LocalAuditPalette.current
    val playlists by controller.smartPlaylists.collectAsState()
    val diagnostics by controller.diagnostics.collectAsState()
    val lastSync by controller.lastSyncResult.collectAsState()
    val report by controller.report.collectAsState()

    var selectedId by remember { mutableStateOf<String?>(null) }
    var pendingCreatedId by remember { mutableStateOf<String?>(null) }
    var pendingPresetReset by remember { mutableStateOf(false) }

    val selected = playlists.firstOrNull { it.id == selectedId }
        ?: if (pendingCreatedId != null && selectedId == pendingCreatedId) null else playlists.firstOrNull()

    var loadedBaseline by remember { mutableStateOf<SmartPlaylistDefinition?>(null) }
    var draft by remember { mutableStateOf<SmartPlaylistDefinition?>(null) }
    var limitEnabled by remember { mutableStateOf(false) }
    var maxTracksText by remember { mutableStateOf("") }
    var nextCondKey by remember { mutableStateOf(1) }
    var condRowKeys by remember { mutableStateOf<List<Int>>(emptyList()) }

    fun loadIntoEditor(def: SmartPlaylistDefinition?) {
        draft = def
        loadedBaseline = def
        limitEnabled = (def?.maxTracks ?: 0) > 0
        maxTracksText = initialMaxTracksText(def)
        val count = def?.rootGroup?.conditions?.size ?: 0
        val start = nextCondKey
        nextCondKey = start + count
        condRowKeys = List(count) { start + it }
    }

    // Re-sync editor buffer when selection changes, presets are restored, or host sync updates metadata.
    LaunchedEffect(selected, playlists, pendingCreatedId, pendingPresetReset) {
        if (pendingCreatedId != null) {
            if (playlists.any { it.id == pendingCreatedId }) {
                pendingCreatedId = null
            } else if (selectedId == pendingCreatedId) {
                return@LaunchedEffect
            }
        }
        val target = selected
        when {
            target == null -> {
                loadIntoEditor(null)
                pendingPresetReset = false
            }

            draft == null || draft?.id != target.id -> {
                selectedId = target.id
                loadIntoEditor(target)
                pendingPresetReset = false
            }

            else -> {
                val externalRuleChanged =
                    target.withoutHostSyncMeta() != loadedBaseline?.withoutHostSyncMeta()
                val editorIsClean =
                    draft?.withoutHostSyncMeta() == loadedBaseline?.withoutHostSyncMeta()
                if ((pendingPresetReset && target.isBuiltInPreset) || (externalRuleChanged && editorIsClean)) {
                    loadIntoEditor(target)
                    if (pendingPresetReset) pendingPresetReset = false
                } else {
                    // Preserve unsaved user edits while absorbing host-managed sync metadata.
                    draft = draft?.copy(
                        linkedNativePlaylistId = target.linkedNativePlaylistId,
                        lastSyncedAtMs = target.lastSyncedAtMs,
                        lastMatchedCount = target.lastMatchedCount
                    )
                    loadedBaseline = target
                    if (pendingPresetReset && !target.isBuiltInPreset) {
                        pendingPresetReset = false
                    }
                }
            }
        }
    }

    // Precompute left-list matched counts off the UI thread, keyed only on fields that affect matching.
    val leftCountKeys = remember(playlists) {
        playlists.map { PlaylistCountKey(it.id, it.rootGroup, it.maxTracks) }
    }
    val playlistCounts by produceState<Map<String, Pair<Int, Int>>>(
        initialValue = emptyMap(),
        keys = arrayOf(leftCountKeys, report.generatedAtMs)
    ) {
        val snapshot = playlists
        value = withContext(Dispatchers.Default) {
            snapshot.associate { pl ->
                val r = controller.previewSmartPlaylistWithTotal(pl)
                pl.id to (r.tracks.size to r.totalMatched)
            }
        }
    }

    val current = draft
    // Evaluate live preview off the UI thread with a light debounce for smooth typing.
    // Includes current?.id so SortField.RANDOM re-seeds cleanly across playlists.
    val evalResult by produceState(
        initialValue = RuleEvaluator.EvaluationResult(totalMatched = 0, tracks = emptyList()),
        keys = arrayOf(
            current?.id,
            current?.rootGroup,
            current?.sortField,
            current?.sortDirection,
            current?.maxTracks,
            report.generatedAtMs
        )
    ) {
        val target = current
        if (target == null) {
            value = RuleEvaluator.EvaluationResult(totalMatched = 0, tracks = emptyList())
        } else {
            delay(60)
            value = withContext(Dispatchers.Default) {
                controller.previewSmartPlaylistWithTotal(target)
            }
        }
    }

    Row(modifier = Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        // Left: Smart Playlist List
        Column(
            modifier = Modifier
                .weight(0.34f)
                .fillMaxHeight()
                .clip(RoundedCornerShape(12.dp))
                .background(palette.surface)
                .border(1.dp, palette.border, RoundedCornerShape(12.dp))
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                BasicText(
                    "智能动态歌单",
                    style = TextStyle(color = palette.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                )
                AuditButton(
                    text = "+ 新建",
                    primary = true,
                    onClick = {
                        val created = SmartPlaylistDefinition(
                            id = "custom-${UUID.randomUUID().toString().take(8)}",
                            name = "新建智能歌单 ${playlists.size + 1}",
                            description = "自定义规则驱动动态歌单",
                            rootGroup = RuleGroup(
                                combinator = RuleCombinator.AND,
                                conditions = listOf(
                                    SmartPlaylistCondition(RuleField.VERDICT, RuleOperator.EQUALS, LosslessVerdict.TRUE_LOSSLESS.name)
                                )
                            ),
                            maxTracks = 0
                        )
                        pendingCreatedId = created.id
                        selectedId = created.id
                        loadIntoEditor(created)
                        controller.saveSmartPlaylist(created)
                    }
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                AuditButton("同步全部自动歌单", onClick = controller::syncAllAutoPlaylists, modifier = Modifier.weight(1f))
                AuditButton(
                    text = "恢复预设",
                    onClick = {
                        pendingPresetReset = true
                        controller.resetBuiltInPresets()
                    }
                )
            }

            // Native Bridge Status Pill
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (diagnostics.nativePlaylistReady) palette.successSoft else palette.warningSoft)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                BasicText(
                    text = if (diagnostics.nativePlaylistReady) {
                        "SPW 原生歌单直写就绪（支持实时刷新）"
                    } else {
                        "原生写入降级：仅导出 M3U8（${diagnostics.nativePlaylistStatus}）"
                    },
                    maxLines = 2,
                    style = TextStyle(
                        color = if (diagnostics.nativePlaylistReady) palette.success else palette.warning,
                        fontSize = 11.sp
                    )
                )
            }

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                val listState = rememberLazyListState()
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(end = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    items(playlists, key = { it.id }) { pl ->
                        val isSelected = selected?.id == pl.id
                        val pair = playlistCounts[pl.id]
                        val countText = when {
                            pair == null -> "… 首"
                            pair.first < pair.second -> "${pair.first}/${pair.second} 首"
                            else -> "${pair.first} 首"
                        }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (isSelected) palette.accentSoft else palette.surfaceElevated.copy(alpha = 0.6f))
                                .border(
                                    1.dp,
                                    if (isSelected) palette.accent else palette.border.copy(alpha = 0.45f),
                                    RoundedCornerShape(8.dp)
                                )
                                .clickable {
                                    pendingCreatedId = null
                                    selectedId = pl.id
                                    loadIntoEditor(pl)
                                }
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                BasicText(
                                    text = pl.name,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    style = TextStyle(color = palette.textPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium),
                                    modifier = Modifier.weight(1f)
                                )
                                AuditBadge(countText, palette.accent, palette.surface)
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                if (pl.isBuiltInPreset) {
                                    AuditBadge("预设", palette.info, palette.infoSoft)
                                }
                                if (pl.autoSyncOnScan) {
                                    AuditBadge("自动同步", palette.success, palette.successSoft)
                                }
                                if (pl.linkedNativePlaylistId != null) {
                                    AuditBadge("已关联原生", palette.accent, palette.accentSoft)
                                }
                            }
                        }
                    }
                }
                AuditVerticalScrollbar(listState, Modifier.align(Alignment.CenterEnd))
            }
        }

        // Right: Rule Builder + Live Preview
        Column(
            modifier = Modifier
                .weight(0.66f)
                .fillMaxHeight()
                .clip(RoundedCornerShape(12.dp))
                .background(palette.surface)
                .border(1.dp, palette.border, RoundedCornerShape(12.dp))
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (current == null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    BasicText("请选择或新建一个智能歌单", style = TextStyle(color = palette.textMuted, fontSize = 13.sp))
                }
            } else {
                val condScrollState = rememberScrollState()
                val previewListState = rememberLazyListState()

                LaunchedEffect(current.id) {
                    condScrollState.scrollTo(0)
                    previewListState.scrollToItem(0)
                }

                // Header: Name + Action Buttons
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    AuditTextField(
                        value = current.name,
                        onValueChange = { draft = current.copy(name = it) },
                        placeholder = "歌单名称",
                        modifier = Modifier.weight(1f)
                    )
                    AuditButton(
                        text = "保存规则",
                        onClick = {
                            loadedBaseline = current
                            controller.saveSmartPlaylist(current)
                        }
                    )
                    AuditButton(
                        text = "同步到 SPW 原生歌单 + M3U8",
                        primary = true,
                        onClick = {
                            loadedBaseline = current
                            controller.saveAndSyncSmartPlaylist(current)
                        }
                    )
                    if (!current.isBuiltInPreset) {
                        AuditButton(
                            text = "删除",
                            danger = true,
                            onClick = { controller.deleteSmartPlaylist(current.id) }
                        )
                    }
                }

                // Last Sync Result Feedback
                if (lastSync != null && lastSync?.definitionId == current.id) {
                    val res = lastSync!!
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (res.nativeSynced) palette.successSoft else palette.infoSoft)
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        BasicText(
                            text = res.message,
                            style = TextStyle(
                                color = if (res.nativeSynced) palette.success else palette.info,
                                fontSize = 12.sp
                            )
                        )
                    }
                }

                // Toolbar row 1: Combinator / Sort field / Sort direction
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    AuditDropdown(
                        selected = current.rootGroup.combinator,
                        options = RuleCombinator.entries,
                        labelOf = { it.displayName },
                        onSelect = { next ->
                            draft = current.copy(rootGroup = current.rootGroup.copy(combinator = next))
                        },
                        modifier = Modifier.weight(1f),
                        prefix = "逻辑：",
                        minMenuWidth = 200.dp
                    )
                    AuditDropdown(
                        selected = current.sortField,
                        options = SortField.entries,
                        labelOf = { it.displayName },
                        onSelect = { next ->
                            draft = current.copy(sortField = next)
                        },
                        modifier = Modifier.weight(1.15f),
                        prefix = "排序：",
                        minMenuWidth = 220.dp
                    )
                    AuditDropdown(
                        selected = current.sortDirection,
                        options = SortDirection.entries,
                        labelOf = { if (it == SortDirection.ASC) "↑ 升序" else "↓ 降序" },
                        onSelect = { next ->
                            draft = current.copy(sortDirection = next)
                        },
                        modifier = Modifier.width(118.dp),
                        minMenuWidth = 150.dp
                    )
                }

                // Toolbar row 2: Unlimited toggle / Max tracks / Auto sync
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    AuditToggleChip(
                        label = "不限数量",
                        checked = !limitEnabled || current.maxTracks <= 0,
                        onToggle = {
                            if (!limitEnabled || current.maxTracks <= 0) {
                                val limit = maxTracksText.toIntOrNull()?.coerceIn(1, 100_000) ?: 500
                                limitEnabled = true
                                maxTracksText = limit.toString()
                                draft = current.copy(maxTracks = limit)
                            } else {
                                limitEnabled = false
                                maxTracksText = ""
                                draft = current.copy(maxTracks = 0)
                            }
                        }
                    )
                    if (limitEnabled) {
                        AuditTextField(
                            value = maxTracksText,
                            onValueChange = { txt ->
                                val digits = txt.filter { it.isDigit() }.take(6)
                                maxTracksText = digits
                                val n = digits.toIntOrNull()
                                if (n == null || n <= 0) {
                                    draft = current.copy(maxTracks = 0)
                                } else {
                                    val clamped = n.coerceAtMost(100_000)
                                    if (clamped != n) maxTracksText = clamped.toString()
                                    draft = current.copy(maxTracks = clamped)
                                }
                            },
                            placeholder = "不限",
                            modifier = Modifier.width(92.dp)
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    AuditToggleChip(
                        label = "扫描后自动同步",
                        checked = current.autoSyncOnScan,
                        onToggle = { draft = current.copy(autoSyncOnScan = !current.autoSyncOnScan) }
                    )
                }

                // Conditions Editor
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 220.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(palette.surfaceElevated.copy(alpha = 0.6f))
                        .border(1.dp, palette.border, RoundedCornerShape(10.dp))
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(condScrollState)
                            .padding(
                                start = 10.dp,
                                top = 10.dp,
                                bottom = 10.dp,
                                end = if (condScrollState.maxValue > 0) 16.dp else 10.dp
                            ),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            BasicText(
                                "匹配条件（${current.rootGroup.conditions.size} 条）",
                                style = TextStyle(color = palette.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            )
                            AuditButton(
                                text = "+ 添加条件",
                                onClick = {
                                    val nextConds = current.rootGroup.conditions + SmartPlaylistCondition(
                                        field = RuleField.FORMAT,
                                        operator = RuleOperator.EQUALS,
                                        value = "FLAC"
                                    )
                                    val keyId = nextCondKey++
                                    condRowKeys = condRowKeys + keyId
                                    draft = current.copy(rootGroup = current.rootGroup.copy(conditions = nextConds))
                                }
                            )
                        }

                        current.rootGroup.conditions.forEachIndexed { idx, cond ->
                            val rowKey = condRowKeys.getOrElse(idx) { idx }
                            key(rowKey) {
                                ConditionRowEditor(
                                    condition = cond,
                                    dismissSignal = condScrollState.value,
                                    onChange = { updated ->
                                        val list = current.rootGroup.conditions.toMutableList()
                                        if (idx in list.indices) {
                                            list[idx] = updated
                                            draft = current.copy(rootGroup = current.rootGroup.copy(conditions = list))
                                        }
                                    },
                                    onRemove = {
                                        val list = current.rootGroup.conditions.toMutableList()
                                        if (idx in list.indices) {
                                            list.removeAt(idx)
                                            condRowKeys = condRowKeys.toMutableList().also { keys ->
                                                if (idx in keys.indices) keys.removeAt(idx)
                                            }
                                            draft = current.copy(rootGroup = current.rootGroup.copy(conditions = list))
                                        }
                                    }
                                )
                            }
                        }
                    }
                    AuditVerticalScrollbar(condScrollState, Modifier.align(Alignment.CenterEnd))
                }

                // Live Matched Track Preview (full list, LazyColumn virtualizes)
                BasicText(
                    text = if (current.maxTracks <= 0) {
                        "实时匹配预览：共命中 ${evalResult.totalMatched} 首（不限数量，全部展示）"
                    } else {
                        "实时匹配预览：规则命中 ${evalResult.totalMatched} 首 · 上限收录 ${evalResult.tracks.size} 首"
                    },
                    style = TextStyle(color = palette.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                )

                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    LazyColumn(
                        state = previewListState,
                        modifier = Modifier
                            .fillMaxSize()
                            .clip(RoundedCornerShape(10.dp))
                            .background(palette.surfaceElevated.copy(alpha = 0.4f))
                            .border(1.dp, palette.border, RoundedCornerShape(10.dp)),
                        contentPadding = PaddingValues(start = 8.dp, top = 8.dp, bottom = 8.dp, end = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        if (evalResult.tracks.isEmpty()) {
                            item {
                                Box(
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 18.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    BasicText(
                                        "没有匹配的曲目",
                                        style = TextStyle(color = palette.textMuted, fontSize = 12.sp)
                                    )
                                }
                            }
                        }
                        items(evalResult.tracks, key = { it.trackId }) { track ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(palette.surface)
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    BasicText(
                                        text = track.title.ifBlank { track.path.substringAfterLast('\\') },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        style = TextStyle(color = palette.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                                    )
                                    BasicText(
                                        text = "${track.artist} · ${track.format} · ${formatSampleRate(track.sampleRate, track.bitsPerSample)} · 播放 ${track.playCount} 次",
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        style = TextStyle(color = palette.textMuted, fontSize = 11.sp)
                                    )
                                }
                                AuditBadge(
                                    text = track.verdict.displayName,
                                    fg = palette.verdictColor(track.verdict),
                                    bg = palette.verdictSoftBg(track.verdict)
                                )
                            }
                        }
                    }
                    AuditVerticalScrollbar(previewListState, Modifier.align(Alignment.CenterEnd))
                }
            }
        }
    }
}

@Composable
private fun ConditionRowEditor(
    condition: SmartPlaylistCondition,
    dismissSignal: Any? = null,
    onChange: (SmartPlaylistCondition) -> Unit,
    onRemove: () -> Unit
) {
    val operators = remember(condition.field.valueKind) {
        RuleEvaluator.operatorsFor(condition.field.valueKind)
    }
    val activeOperator = operators.firstOrNull { it == condition.operator } ?: operators.first()
    val needsValue = activeOperator !in NO_VALUE_OPERATORS

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        AuditDropdown(
            selected = condition.field,
            options = RuleField.entries,
            labelOf = { it.displayName },
            onSelect = { nextField ->
                val nextOperators = RuleEvaluator.operatorsFor(nextField.valueKind)
                val preferredOp = when (nextField.valueKind) {
                    RuleValueKind.BOOLEAN -> RuleOperator.IS_TRUE
                    RuleValueKind.NUMBER -> RuleOperator.GREATER_OR_EQUAL
                    else -> RuleOperator.EQUALS
                }
                val defaultOp = if (preferredOp in nextOperators) preferredOp else nextOperators.first()
                val defaultVal = when (nextField.valueKind) {
                    RuleValueKind.ENUM_VERDICT -> LosslessVerdict.TRUE_LOSSLESS.name
                    RuleValueKind.ENUM_ISSUE -> AuditIssueKind.MISSING_COVER.name
                    else -> ""
                }
                onChange(SmartPlaylistCondition(nextField, defaultOp, defaultVal))
            },
            modifier = Modifier.width(148.dp),
            minMenuWidth = 200.dp,
            dismissSignal = dismissSignal
        )

        AuditDropdown(
            selected = activeOperator,
            options = operators,
            labelOf = { it.displayName },
            onSelect = { nextOp ->
                onChange(condition.copy(operator = nextOp, value = normalizeValueForOperator(condition, nextOp)))
            },
            modifier = Modifier.width(150.dp),
            minMenuWidth = 210.dp,
            dismissSignal = dismissSignal
        )

        when {
            !needsValue -> Spacer(Modifier.weight(1f))

            condition.field.valueKind == RuleValueKind.ENUM_VERDICT &&
                activeOperator == RuleOperator.IN_LIST -> {
                AuditMultiSelectDropdown(
                    selectedItems = parseEnumSelection(condition.value, LosslessVerdict.entries) { it.displayName },
                    options = LosslessVerdict.entries,
                    labelOf = { it.displayName },
                    onSelectionChanged = { next ->
                        onChange(condition.copy(value = next.joinToString(",") { it.name }))
                    },
                    placeholder = "选择无损结论（可多选）",
                    modifier = Modifier.weight(1f),
                    dismissSignal = dismissSignal
                )
            }

            condition.field.valueKind == RuleValueKind.ENUM_VERDICT -> {
                AuditDropdown(
                    selected = singleEnumMatch(condition.value, LosslessVerdict.entries) { it.displayName },
                    options = LosslessVerdict.entries,
                    labelOf = { it.displayName },
                    onSelect = { next -> onChange(condition.copy(value = next.name)) },
                    modifier = Modifier.weight(1f),
                    minMenuWidth = 190.dp,
                    dismissSignal = dismissSignal
                )
            }

            condition.field.valueKind == RuleValueKind.ENUM_ISSUE &&
                activeOperator == RuleOperator.IN_LIST -> {
                AuditMultiSelectDropdown(
                    selectedItems = parseEnumSelection(condition.value, AuditIssueKind.entries) { it.displayName },
                    options = AuditIssueKind.entries,
                    labelOf = { it.displayName },
                    onSelectionChanged = { next ->
                        onChange(condition.copy(value = next.joinToString(",") { it.name }))
                    },
                    placeholder = "选择体检问题（可多选）",
                    modifier = Modifier.weight(1f),
                    dismissSignal = dismissSignal
                )
            }

            condition.field.valueKind == RuleValueKind.ENUM_ISSUE &&
                (activeOperator == RuleOperator.CONTAINS || activeOperator == RuleOperator.NOT_CONTAINS) -> {
                AuditTextField(
                    value = condition.value,
                    onValueChange = { onChange(condition.copy(value = it)) },
                    placeholder = "输入问题关键词（如 封面、MISSING_COVER）",
                    modifier = Modifier.weight(1f)
                )
            }

            condition.field.valueKind == RuleValueKind.ENUM_ISSUE -> {
                AuditDropdown(
                    selected = singleEnumMatch(condition.value, AuditIssueKind.entries) { it.displayName },
                    options = AuditIssueKind.entries,
                    labelOf = { it.displayName },
                    onSelect = { next -> onChange(condition.copy(value = next.name)) },
                    modifier = Modifier.weight(1f),
                    minMenuWidth = 190.dp,
                    dismissSignal = dismissSignal
                )
            }

            condition.field.valueKind == RuleValueKind.BOOLEAN &&
                activeOperator == RuleOperator.EQUALS -> {
                AuditDropdown(
                    selected = if (parseBooleanToken(condition.value) == false) "false" else "true",
                    options = listOf("true", "false"),
                    labelOf = { if (it == "true") "是" else "否" },
                    onSelect = { next -> onChange(condition.copy(value = next)) },
                    modifier = Modifier.weight(1f),
                    minMenuWidth = 140.dp,
                    dismissSignal = dismissSignal
                )
            }

            else -> {
                AuditTextField(
                    value = condition.value,
                    onValueChange = { onChange(condition.copy(value = it)) },
                    placeholder = if (condition.field.valueKind == RuleValueKind.NUMBER) "输入数值" else "输入匹配值",
                    modifier = Modifier.weight(1f)
                )
            }
        }

        AuditButton(text = "×", onClick = onRemove, danger = true)
    }
}

// ---------------------------------------------------------------------------
// Value helpers
// ---------------------------------------------------------------------------

private fun initialMaxTracksText(definition: SmartPlaylistDefinition?): String =
    if (definition != null && definition.maxTracks > 0) definition.maxTracks.toString() else ""

private fun splitTokens(raw: String): List<String> =
    raw.split(',', ';').map { it.trim() }.filter { it.isNotEmpty() }

private fun <T> parseEnumSelection(raw: String, options: List<T>, labelOf: (T) -> String): Set<T> {
    val tokens = splitTokens(raw)
    if (tokens.isEmpty()) return emptySet()
    return options.filter { option ->
        val code = option.toString()
        val label = labelOf(option)
        tokens.any { it.equals(code, ignoreCase = true) || it.equals(label, ignoreCase = true) }
    }.toSet()
}

private fun <T> singleEnumMatch(raw: String, options: List<T>, labelOf: (T) -> String): T {
    val token = splitTokens(raw).firstOrNull() ?: raw.trim()
    return options.firstOrNull { option ->
        option.toString().equals(token, ignoreCase = true) ||
            labelOf(option).equals(token, ignoreCase = true)
    } ?: options.first()
}

private fun parseBooleanToken(raw: String): Boolean? = when (raw.trim().lowercase()) {
    "true", "1", "yes", "y", "是", "真" -> true
    "false", "0", "no", "n", "否", "假" -> false
    else -> null
}

/**
 * Keeps the stored value valid when the operator switches between single-value, substring, and list modes,
 * and clears it for operators that take no value. Matches both English enum names and Chinese display names.
 */
private fun normalizeValueForOperator(
    condition: SmartPlaylistCondition,
    nextOperator: RuleOperator
): String {
    if (nextOperator in NO_VALUE_OPERATORS) return ""

    val tokens = splitTokens(condition.value)
    return when (condition.field.valueKind) {
        RuleValueKind.ENUM_VERDICT -> {
            val names = tokens.mapNotNull { token ->
                LosslessVerdict.entries.firstOrNull {
                    it.name.equals(token, ignoreCase = true) || it.displayName.equals(token, ignoreCase = true)
                }?.name
            }
            if (nextOperator == RuleOperator.IN_LIST) {
                (names.ifEmpty { listOf(LosslessVerdict.TRUE_LOSSLESS.name) }).joinToString(",")
            } else {
                names.firstOrNull() ?: LosslessVerdict.TRUE_LOSSLESS.name
            }
        }

        RuleValueKind.ENUM_ISSUE -> {
            if (nextOperator == RuleOperator.CONTAINS || nextOperator == RuleOperator.NOT_CONTAINS) {
                return condition.value
            }
            val names = tokens.mapNotNull { token ->
                AuditIssueKind.entries.firstOrNull {
                    it.name.equals(token, ignoreCase = true) || it.displayName.equals(token, ignoreCase = true)
                }?.name
            }
            if (nextOperator == RuleOperator.IN_LIST) {
                (names.ifEmpty { listOf(AuditIssueKind.MISSING_COVER.name) }).joinToString(",")
            } else {
                names.firstOrNull() ?: AuditIssueKind.MISSING_COVER.name
            }
        }

        RuleValueKind.BOOLEAN -> {
            if (nextOperator == RuleOperator.EQUALS) {
                if (parseBooleanToken(condition.value) == false) "false" else "true"
            } else {
                ""
            }
        }

        // TEXT / NUMBER: keep as-is for IN_LIST, collapse to the first token for single-value ops.
        else -> if (nextOperator == RuleOperator.IN_LIST) condition.value else (tokens.firstOrNull() ?: condition.value)
    }
}
