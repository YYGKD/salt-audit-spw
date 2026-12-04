package com.saltaudit.spw.audit.ui

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import com.saltaudit.spw.audit.model.LosslessVerdict

@Immutable
data class AuditPalette(
    val isDark: Boolean,
    val background: Color,
    val surface: Color,
    val surfaceElevated: Color,
    val border: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textMuted: Color,
    val accent: Color,
    val accentSoft: Color,
    val success: Color,
    val successSoft: Color,
    val warning: Color,
    val warningSoft: Color,
    val danger: Color,
    val dangerSoft: Color,
    val info: Color,
    val infoSoft: Color
) {
    fun verdictColor(verdict: LosslessVerdict): Color = when (verdict) {
        LosslessVerdict.TRUE_HIRES -> Color(0xFF38BDF8)
        LosslessVerdict.TRUE_LOSSLESS -> success
        LosslessVerdict.SUSPECT_TRANSCODE -> warning
        LosslessVerdict.LIKELY_FAKE_LOSSLESS -> danger
        LosslessVerdict.LOSSY_SOURCE -> textMuted
        LosslessVerdict.UNSUPPORTED -> info
        LosslessVerdict.UNREADABLE -> danger
        LosslessVerdict.PENDING -> textMuted
    }

    fun verdictSoftBg(verdict: LosslessVerdict): Color = when (verdict) {
        LosslessVerdict.TRUE_HIRES -> Color(0xFF38BDF8).copy(alpha = if (isDark) 0.16f else 0.14f)
        LosslessVerdict.TRUE_LOSSLESS -> successSoft
        LosslessVerdict.SUSPECT_TRANSCODE -> warningSoft
        LosslessVerdict.LIKELY_FAKE_LOSSLESS -> dangerSoft
        LosslessVerdict.LOSSY_SOURCE -> surfaceElevated
        LosslessVerdict.UNSUPPORTED -> infoSoft
        LosslessVerdict.UNREADABLE -> dangerSoft
        LosslessVerdict.PENDING -> surfaceElevated
    }
}

val DarkAuditPalette = AuditPalette(
    isDark = true,
    background = Color(0xFF14161A),
    surface = Color(0xFF1B1F26),
    surfaceElevated = Color(0xFF232833),
    border = Color(0xFF2E3544),
    textPrimary = Color(0xFFF1F5F9),
    textSecondary = Color(0xFFB6C2D2),
    textMuted = Color(0xFF7B879A),
    accent = Color(0xFF38BDF8),
    accentSoft = Color(0x2838BDF8),
    success = Color(0xFF34D399),
    successSoft = Color(0x2434D399),
    warning = Color(0xFFFBBF24),
    warningSoft = Color(0x24FBBF24),
    danger = Color(0xFFF87171),
    dangerSoft = Color(0x26F87171),
    info = Color(0xFF818CF8),
    infoSoft = Color(0x24818CF8)
)

val LightAuditPalette = AuditPalette(
    isDark = false,
    background = Color(0xFFF5F7FA),
    surface = Color(0xFFFFFFFF),
    surfaceElevated = Color(0xFFEDF1F7),
    border = Color(0xFFDCE3EE),
    textPrimary = Color(0xFF0F172A),
    textSecondary = Color(0xFF475569),
    textMuted = Color(0xFF64748B),
    accent = Color(0xFF0284C7),
    accentSoft = Color(0x1E0284C7),
    success = Color(0xFF059669),
    successSoft = Color(0x1C059669),
    warning = Color(0xFFD97706),
    warningSoft = Color(0x1CD97706),
    danger = Color(0xFFDC2626),
    dangerSoft = Color(0x1CDC2626),
    info = Color(0xFF4F46E5),
    infoSoft = Color(0x1C4F46E5)
)

val LocalAuditPalette = staticCompositionLocalOf { DarkAuditPalette }
