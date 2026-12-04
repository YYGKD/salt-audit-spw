package com.saltaudit.spw.audit.ui

import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.saltaudit.spw.audit.model.LosslessVerdict
import com.saltaudit.spw.audit.model.SpectrumProfile

/**
 * Renders an audiophile Welch-averaged power spectral density curve (dBFS vs kHz)
 * with dashed reference lines at 16 kHz / 18 kHz / 20 kHz / 22 kHz and detected cutoff marker.
 */
@Composable
fun SpectrumChartCard(
    spectrum: SpectrumProfile,
    verdict: LosslessVerdict,
    modifier: Modifier = Modifier
) {
    val palette = LocalAuditPalette.current
    val lineColor = palette.verdictColor(verdict)
    val nyquistKhz = (spectrum.nyquistHz / 1000f).coerceAtLeast(22.05f)
    val maxDisplayKhz = nyquistKhz.coerceAtMost(48f)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(palette.surfaceElevated)
            .border(1.dp, palette.border, RoundedCornerShape(12.dp))
            .padding(14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            BasicText(
                text = "FFT 频谱鉴伪图 (0 - ${"%.1f".format(maxDisplayKhz)} kHz)",
                style = TextStyle(color = palette.textPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            )
            BasicText(
                text = "截止点 ≈ ${"%.1f".format(spectrum.cutoffHz / 1000f)} kHz · 置信度 ${(spectrum.confidence * 100).toInt()}%",
                style = TextStyle(color = lineColor, fontSize = 12.sp, fontWeight = FontWeight.Medium)
            )
        }

        Spacer(Modifier.height(10.dp))

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(168.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(if (palette.isDark) Color(0xFF0E1117) else Color(0xFFF8FAFC))
                .border(1.dp, palette.border.copy(alpha = 0.6f), RoundedCornerShape(8.dp))
                .padding(horizontal = 10.dp, vertical = 8.dp)
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                val minDb = -100f
                val maxDb = 0f

                fun dbToY(db: Float): Float {
                    val norm = ((db - minDb) / (maxDb - minDb)).coerceIn(0f, 1f)
                    return h * (1f - norm)
                }

                fun khzToX(khz: Float): Float {
                    return w * (khz / maxDisplayKhz).coerceIn(0f, 1f)
                }

                // Horizontal dB grid lines (-20, -40, -60, -80 dB)
                val gridColor = palette.border.copy(alpha = 0.45f)
                for (db in listOf(-20f, -40f, -60f, -80f)) {
                    val y = dbToY(db)
                    drawLine(gridColor, Offset(0f, y), Offset(w, y), strokeWidth = 1f)
                }

                // Reference vertical cutoff markers: 16k, 18k, 20k, 22k
                val dash = PathEffect.dashPathEffect(floatArrayOf(6f, 5f), 0f)
                val refMarkers = listOf(
                    16f to palette.danger.copy(alpha = 0.55f),
                    18f to palette.warning.copy(alpha = 0.55f),
                    20f to palette.success.copy(alpha = 0.45f),
                    22.05f to palette.accent.copy(alpha = 0.45f)
                )
                for ((khz, color) in refMarkers) {
                    if (khz <= maxDisplayKhz) {
                        val x = khzToX(khz)
                        drawLine(color, Offset(x, 0f), Offset(x, h), strokeWidth = 1.2f, pathEffect = dash)
                    }
                }

                // Shaded drop-off region beyond detected cutoff for suspicious tracks
                if (verdict.isSuspicious && spectrum.cutoffHz in 10000..(maxDisplayKhz * 1000).toInt()) {
                    val cx = khzToX(spectrum.cutoffHz / 1000f)
                    drawRect(
                        color = palette.danger.copy(alpha = 0.10f),
                        topLeft = Offset(cx, 0f),
                        size = Size((w - cx).coerceAtLeast(0f), h)
                    )
                    drawLine(
                        color = palette.danger,
                        start = Offset(cx, 0f),
                        end = Offset(cx, h),
                        strokeWidth = 2f
                    )
                }

                // Draw averaged PSD curve
                val bins = spectrum.binsDb
                if (bins.size >= 2) {
                    val strokePath = Path()
                    val fillPath = Path()
                    val binStepKhz = nyquistKhz / (bins.size - 1).coerceAtLeast(1)
                    var first = true
                    var lastX = 0f
                    for (i in bins.indices) {
                        val freqKhz = i * binStepKhz
                        if (freqKhz > maxDisplayKhz) break
                        val x = khzToX(freqKhz)
                        val y = dbToY(bins[i])
                        if (first) {
                            strokePath.moveTo(x, y)
                            fillPath.moveTo(x, h)
                            fillPath.lineTo(x, y)
                            first = false
                        } else {
                            strokePath.lineTo(x, y)
                            fillPath.lineTo(x, y)
                        }
                        lastX = x
                    }
                    fillPath.lineTo(lastX, h)
                    fillPath.close()

                    drawPath(
                        path = fillPath,
                        brush = Brush.verticalGradient(
                            colors = listOf(lineColor.copy(alpha = 0.32f), lineColor.copy(alpha = 0.02f))
                        )
                    )
                    drawPath(
                        path = strokePath,
                        color = lineColor,
                        style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                    )
                }
            }
        }

        Spacer(Modifier.height(6.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            BasicText("0 kHz", style = TextStyle(color = palette.textMuted, fontSize = 11.sp))
            BasicText("16k (MP3 128k)", style = TextStyle(color = palette.danger.copy(alpha = 0.85f), fontSize = 11.sp))
            BasicText("18k (192k)", style = TextStyle(color = palette.warning.copy(alpha = 0.85f), fontSize = 11.sp))
            BasicText("20k (CD)", style = TextStyle(color = palette.success.copy(alpha = 0.85f), fontSize = 11.sp))
            BasicText("${"%.1f".format(maxDisplayKhz)} kHz", style = TextStyle(color = palette.textMuted, fontSize = 11.sp))
        }

        Spacer(Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            MetricPill("中频均值", "${"%.1f".format(spectrum.midBandDb)} dB")
            MetricPill("16-18k", "${"%.1f".format(spectrum.band16To18Db)} dB")
            MetricPill("18-20k", "${"%.1f".format(spectrum.band18To20Db)} dB")
            MetricPill("20-22k", "${"%.1f".format(spectrum.band20To22Db)} dB")
            if (spectrum.nyquistHz > 24000) {
                MetricPill(">22k", "${"%.1f".format(spectrum.above22Db)} dB")
            }
        }

        Spacer(Modifier.height(6.dp))

        BasicText(
            text = "${spectrum.estimatedSourceLabel}：${spectrum.reason}",
            style = TextStyle(color = palette.textSecondary, fontSize = 12.sp)
        )
    }
}

@Composable
private fun MetricPill(label: String, value: String) {
    val palette = LocalAuditPalette.current
    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(palette.surface)
            .border(1.dp, palette.border.copy(alpha = 0.6f), RoundedCornerShape(6.dp))
            .padding(horizontal = 8.dp, vertical = 4.dp)
    ) {
        BasicText(label, style = TextStyle(color = palette.textMuted, fontSize = 10.sp))
        BasicText(value, style = TextStyle(color = palette.textPrimary, fontSize = 11.sp, fontWeight = FontWeight.Medium))
    }
}
