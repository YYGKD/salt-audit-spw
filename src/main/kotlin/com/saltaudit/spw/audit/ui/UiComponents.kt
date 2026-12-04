package com.saltaudit.spw.audit.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.ScrollbarStyle
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties

val LocalAuditBottomInsetDp = compositionLocalOf { 14.dp }

private class DropdownPopupPositionProvider(
    private val gapPx: Int,
    private val bottomInsetPx: Int
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize
    ): IntOffset {
        val safeBottom = (windowSize.height - bottomInsetPx).coerceAtLeast(anchorBounds.bottom)
        val spaceBelow = safeBottom - anchorBounds.bottom - gapPx
        val spaceAbove = anchorBounds.top - gapPx
        val y = if (spaceBelow >= popupContentSize.height || spaceBelow >= spaceAbove) {
            (anchorBounds.bottom + gapPx).coerceAtMost((safeBottom - popupContentSize.height).coerceAtLeast(0))
        } else {
            (anchorBounds.top - gapPx - popupContentSize.height).coerceAtLeast(0)
        }
        val maxX = (windowSize.width - popupContentSize.width).coerceAtLeast(0)
        val x = anchorBounds.left.coerceIn(0, maxX)
        return IntOffset(x, y)
    }
}

@Composable
fun auditScrollbarStyle(): ScrollbarStyle {
    val palette = LocalAuditPalette.current
    return remember(palette) {
        ScrollbarStyle(
            minimalHeight = 28.dp,
            thickness = 7.dp,
            shape = RoundedCornerShape(4.dp),
            hoverDurationMillis = 200,
            unhoverColor = palette.textMuted.copy(alpha = if (palette.isDark) 0.45f else 0.38f),
            hoverColor = palette.accent.copy(alpha = 0.85f)
        )
    }
}

@Composable
fun BoxScope.AuditVerticalScrollbar(
    listState: LazyListState,
    modifier: Modifier = Modifier
) {
    Box(modifier = Modifier.matchParentSize()) {
        VerticalScrollbar(
            adapter = rememberScrollbarAdapter(listState),
            style = auditScrollbarStyle(),
            modifier = modifier
                .align(Alignment.CenterEnd)
                .fillMaxHeight()
                .padding(vertical = 4.dp, horizontal = 2.dp)
        )
    }
}

@Composable
fun BoxScope.AuditVerticalScrollbar(
    scrollState: ScrollState,
    modifier: Modifier = Modifier
) {
    if (scrollState.maxValue <= 0) return
    Box(modifier = Modifier.matchParentSize()) {
        VerticalScrollbar(
            adapter = rememberScrollbarAdapter(scrollState),
            style = auditScrollbarStyle(),
            modifier = modifier
                .align(Alignment.CenterEnd)
                .fillMaxHeight()
                .padding(vertical = 4.dp, horizontal = 2.dp)
        )
    }
}

/**
 * Theme-aware single-select dropdown menu built purely on Compose Foundation Popup + VerticalScrollbar.
 */
@Composable
fun <T> AuditDropdown(
    selected: T,
    options: List<T>,
    labelOf: (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    prefix: String = "",
    minMenuWidth: Dp = 170.dp,
    maxMenuHeight: Dp = 280.dp,
    dismissSignal: Any? = null
) {
    val palette = LocalAuditPalette.current
    val density = LocalDensity.current
    val bottomInsetDp = LocalAuditBottomInsetDp.current
    var expanded by remember { mutableStateOf(false) }
    var triggerWidthPx by remember { mutableStateOf(0) }

    LaunchedEffect(dismissSignal) {
        if (expanded) expanded = false
    }

    Box(modifier = modifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .onGloballyPositioned { coords ->
                    triggerWidthPx = coords.size.width
                }
                .clip(RoundedCornerShape(8.dp))
                .background(if (expanded) palette.accentSoft else palette.surfaceElevated)
                .border(
                    1.dp,
                    if (expanded) palette.accent else palette.border,
                    RoundedCornerShape(8.dp)
                )
                .clickable { expanded = !expanded }
                .padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            BasicText(
                text = if (prefix.isNotEmpty()) "$prefix${labelOf(selected)}" else labelOf(selected),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(
                    color = palette.textPrimary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                ),
                modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.width(6.dp))
            BasicText(
                text = if (expanded) "▴" else "▾",
                style = TextStyle(
                    color = if (expanded) palette.accent else palette.textMuted,
                    fontSize = 11.sp
                )
            )
        }

        if (expanded) {
            val menuWidthDp = with(density) { triggerWidthPx.toDp() }.coerceAtLeast(minMenuWidth)
            val gapPx = with(density) { 4.dp.roundToPx() }
            val bottomInsetPx = with(density) { bottomInsetDp.roundToPx() }
            val positionProvider = remember(gapPx, bottomInsetPx) {
                DropdownPopupPositionProvider(gapPx = gapPx, bottomInsetPx = bottomInsetPx)
            }
            Popup(
                popupPositionProvider = positionProvider,
                onDismissRequest = { expanded = false },
                properties = PopupProperties(focusable = true)
            ) {
                val menuScroll = rememberScrollState()
                Box(
                    modifier = Modifier
                        .width(menuWidthDp)
                        .heightIn(max = maxMenuHeight)
                        .shadow(10.dp, RoundedCornerShape(10.dp))
                        .clip(RoundedCornerShape(10.dp))
                        .background(palette.surface)
                        .border(1.dp, palette.border, RoundedCornerShape(10.dp))
                        .padding(4.dp)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(menuScroll)
                            .padding(end = if (menuScroll.maxValue > 0) 14.dp else 0.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        options.forEach { option ->
                            val isSelected = option == selected
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(if (isSelected) palette.accentSoft else Color.Transparent)
                                    .clickable {
                                        onSelect(option)
                                        expanded = false
                                    }
                                    .padding(horizontal = 9.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                BasicText(
                                    text = labelOf(option),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    style = TextStyle(
                                        color = if (isSelected) palette.accent else palette.textPrimary,
                                        fontSize = 12.sp,
                                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal
                                    ),
                                    modifier = Modifier.weight(1f)
                                )
                                if (isSelected) {
                                    Spacer(Modifier.width(8.dp))
                                    BasicText(
                                        text = "✓",
                                        style = TextStyle(
                                            color = palette.accent,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                    )
                                }
                            }
                        }
                    }
                    AuditVerticalScrollbar(
                        scrollState = menuScroll,
                        modifier = Modifier.align(Alignment.CenterEnd)
                    )
                }
            }
        }
    }
}

/**
 * Multi-select dropdown for enum IN_LIST / NOT_CONTAINS rule values (e.g. LosslessVerdict, AuditIssueKind).
 */
@Composable
fun <T> AuditMultiSelectDropdown(
    selectedItems: Set<T>,
    options: List<T>,
    labelOf: (T) -> String,
    onSelectionChanged: (Set<T>) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    minMenuWidth: Dp = 220.dp,
    maxMenuHeight: Dp = 280.dp,
    dismissSignal: Any? = null
) {
    val palette = LocalAuditPalette.current
    val density = LocalDensity.current
    val bottomInsetDp = LocalAuditBottomInsetDp.current
    var expanded by remember { mutableStateOf(false) }
    var triggerWidthPx by remember { mutableStateOf(0) }

    LaunchedEffect(dismissSignal) {
        if (expanded) expanded = false
    }

    val summaryText = remember(selectedItems, options) {
        val ordered = options.filter { it in selectedItems }
        when {
            ordered.isEmpty() -> placeholder
            ordered.size <= 2 -> ordered.joinToString("、") { labelOf(it) }
            else -> "${labelOf(ordered[0])}、${labelOf(ordered[1])} 等 ${ordered.size} 项"
        }
    }

    Box(modifier = modifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .onGloballyPositioned { coords ->
                    triggerWidthPx = coords.size.width
                }
                .clip(RoundedCornerShape(8.dp))
                .background(if (expanded) palette.accentSoft else palette.surface)
                .border(
                    1.dp,
                    if (expanded) palette.accent else palette.border,
                    RoundedCornerShape(8.dp)
                )
                .clickable { expanded = !expanded }
                .padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            BasicText(
                text = summaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(
                    color = if (selectedItems.isEmpty()) palette.textMuted else palette.textPrimary,
                    fontSize = 12.sp
                ),
                modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.width(6.dp))
            BasicText(
                text = if (expanded) "▴" else "▾",
                style = TextStyle(
                    color = if (expanded) palette.accent else palette.textMuted,
                    fontSize = 11.sp
                )
            )
        }

        if (expanded) {
            val menuWidthDp = with(density) { triggerWidthPx.toDp() }.coerceAtLeast(minMenuWidth)
            val gapPx = with(density) { 4.dp.roundToPx() }
            val bottomInsetPx = with(density) { bottomInsetDp.roundToPx() }
            val positionProvider = remember(gapPx, bottomInsetPx) {
                DropdownPopupPositionProvider(gapPx = gapPx, bottomInsetPx = bottomInsetPx)
            }
            Popup(
                popupPositionProvider = positionProvider,
                onDismissRequest = { expanded = false },
                properties = PopupProperties(focusable = true)
            ) {
                val menuScroll = rememberScrollState()
                Column(
                    modifier = Modifier
                        .width(menuWidthDp)
                        .shadow(10.dp, RoundedCornerShape(10.dp))
                        .clip(RoundedCornerShape(10.dp))
                        .background(palette.surface)
                        .border(1.dp, palette.border, RoundedCornerShape(10.dp))
                        .padding(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Box(modifier = Modifier.fillMaxWidth().heightIn(max = maxMenuHeight)) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .verticalScroll(menuScroll)
                                .padding(end = if (menuScroll.maxValue > 0) 14.dp else 0.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            options.forEach { option ->
                                val checked = option in selectedItems
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(if (checked) palette.accentSoft else Color.Transparent)
                                        .clickable {
                                            val next = if (checked) selectedItems - option else selectedItems + option
                                            onSelectionChanged(next)
                                        }
                                        .padding(horizontal = 8.dp, vertical = 7.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(14.dp)
                                            .clip(RoundedCornerShape(3.dp))
                                            .background(if (checked) palette.accent else Color.Transparent)
                                            .border(
                                                1.dp,
                                                if (checked) palette.accent else palette.textMuted,
                                                RoundedCornerShape(3.dp)
                                            ),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        if (checked) {
                                            BasicText(
                                                text = "✓",
                                                style = TextStyle(color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                            )
                                        }
                                    }
                                    BasicText(
                                        text = labelOf(option),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        style = TextStyle(
                                            color = if (checked) palette.accent else palette.textPrimary,
                                            fontSize = 12.sp,
                                            fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Normal
                                        ),
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                            }
                        }
                        AuditVerticalScrollbar(
                            scrollState = menuScroll,
                            modifier = Modifier.align(Alignment.CenterEnd)
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        BasicText(
                            text = "已选 ${selectedItems.size} 项",
                            style = TextStyle(color = palette.textMuted, fontSize = 11.sp)
                        )
                        AuditButton(text = "完成", primary = true, onClick = { expanded = false })
                    }
                }
            }
        }
    }
}

@Composable
fun AuditButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
    danger: Boolean = false,
    enabled: Boolean = true
) {
    val palette = LocalAuditPalette.current
    val bg = when {
        !enabled -> palette.surfaceElevated.copy(alpha = 0.5f)
        danger -> palette.dangerSoft
        primary -> palette.accent
        else -> palette.surfaceElevated
    }
    val borderColor = when {
        !enabled -> palette.border.copy(alpha = 0.4f)
        danger -> palette.danger.copy(alpha = 0.5f)
        primary -> palette.accent
        else -> palette.border
    }
    val fg = when {
        !enabled -> palette.textMuted
        danger -> palette.danger
        primary -> Color.White
        else -> palette.textPrimary
    }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .border(1.dp, borderColor, RoundedCornerShape(8.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center
    ) {
        BasicText(
            text = text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = TextStyle(color = fg, fontSize = 12.sp, fontWeight = FontWeight.Medium)
        )
    }
}

@Composable
fun AuditBadge(
    text: String,
    fg: Color,
    bg: Color,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(bg)
            .padding(horizontal = 7.dp, vertical = 3.dp)
    ) {
        BasicText(
            text = text,
            maxLines = 1,
            style = TextStyle(color = fg, fontSize = 11.sp, fontWeight = FontWeight.Medium)
        )
    }
}

@Composable
fun HealthScoreRing(
    score: Int,
    size: Dp = 66.dp,
    modifier: Modifier = Modifier
) {
    val palette = LocalAuditPalette.current
    val clamped = score.coerceIn(0, 100)
    val ringColor = when {
        clamped >= 85 -> palette.success
        clamped >= 65 -> palette.warning
        else -> palette.danger
    }
    Box(modifier = modifier.size(size), contentAlignment = Alignment.Center) {
        Canvas(modifier = Modifier.size(size)) {
            val stroke = 6.dp.toPx()
            drawArc(
                color = palette.border.copy(alpha = 0.5f),
                startAngle = 0f,
                sweepAngle = 360f,
                useCenter = false,
                style = Stroke(width = stroke)
            )
            drawArc(
                color = ringColor,
                startAngle = -90f,
                sweepAngle = 360f * (clamped / 100f),
                useCenter = false,
                style = Stroke(width = stroke, cap = StrokeCap.Round)
            )
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            BasicText(
                text = "$clamped",
                style = TextStyle(color = palette.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            )
            BasicText(
                text = "健康分",
                style = TextStyle(color = palette.textMuted, fontSize = 9.sp)
            )
        }
    }
}

@Composable
fun StatMiniCard(
    label: String,
    value: String,
    accent: Color,
    modifier: Modifier = Modifier
) {
    val palette = LocalAuditPalette.current
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(palette.surface)
            .border(1.dp, palette.border, RoundedCornerShape(10.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        BasicText(label, style = TextStyle(color = palette.textMuted, fontSize = 11.sp))
        Spacer(Modifier.height(4.dp))
        BasicText(value, style = TextStyle(color = accent, fontSize = 18.sp, fontWeight = FontWeight.Bold))
    }
}

@Composable
fun AuditTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier
) {
    val palette = LocalAuditPalette.current
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(palette.surface)
            .border(1.dp, palette.border, RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 7.dp),
        contentAlignment = Alignment.CenterStart
    ) {
        if (value.isEmpty()) {
            BasicText(
                text = placeholder,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(color = palette.textMuted, fontSize = 12.sp)
            )
        }
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            cursorBrush = SolidColor(palette.accent),
            textStyle = TextStyle(color = palette.textPrimary, fontSize = 12.sp)
        )
    }
}

@Composable
fun AuditToggleChip(
    label: String,
    checked: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalAuditPalette.current
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (checked) palette.accentSoft else palette.surfaceElevated)
            .border(1.dp, if (checked) palette.accent else palette.border, RoundedCornerShape(8.dp))
            .clickable(onClick = onToggle)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(if (checked) palette.accent else palette.textMuted.copy(alpha = 0.5f))
        )
        BasicText(
            text = label,
            maxLines = 1,
            style = TextStyle(
                color = if (checked) palette.accent else palette.textSecondary,
                fontSize = 12.sp,
                fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Normal
            )
        )
    }
}

fun formatDuration(ms: Long): String {
    if (ms <= 0L) return "0:00"
    val totalSec = ms / 1000L
    val min = totalSec / 60L
    val sec = totalSec % 60L
    return "$min:${sec.toString().padStart(2, '0')}"
}

fun formatSizeMb(bytes: Long): String {
    if (bytes <= 0L) return "-"
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 100.0) "${mb.toInt()} MB" else "${"%.1f".format(mb)} MB"
}

fun formatSampleRate(hz: Int, bits: Int): String {
    if (hz <= 0) return "-"
    val khz = if (hz % 1000 == 0) "${hz / 1000}kHz" else "${"%.1f".format(hz / 1000.0)}kHz"
    return if (bits > 0) "$bits-bit / $khz" else khz
}
