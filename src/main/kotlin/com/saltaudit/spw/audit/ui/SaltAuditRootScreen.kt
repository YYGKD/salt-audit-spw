package com.saltaudit.spw.audit.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.runtime.CompositionLocalProvider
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private enum class RootTab(val title: String) {
    AUDIT("曲库体检与真假无损"),
    SMART_PLAYLIST("智能动态歌单"),
    SETTINGS("设置与宿主诊断")
}

@Composable
fun SaltAuditRootScreen(
    controller: AuditUiController,
    isDarkTheme: Boolean,
    isEmbedded: Boolean,
    onClose: (() -> Unit)? = null
) {
    val palette = if (isDarkTheme) DarkAuditPalette else LightAuditPalette
    val banner by controller.statusBanner.collectAsState()
    var activeTab by remember { mutableStateOf(RootTab.AUDIT) }

    val bottomInset = if (isEmbedded) 88.dp else 14.dp

    CompositionLocalProvider(
        LocalAuditPalette provides palette,
        LocalAuditBottomInsetDp provides bottomInset
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(palette.background)
                .padding(start = 18.dp, end = 18.dp, top = if (isEmbedded) 14.dp else 12.dp, bottom = bottomInset)
        ) {
            // Top Bar
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Column {
                        BasicText(
                            text = "盐检 · SaltAudit",
                            style = TextStyle(color = palette.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                        )
                        BasicText(
                            text = "真假无损频谱鉴伪 · 查重清理 · 智能动态歌单",
                            style = TextStyle(color = palette.textMuted, fontSize = 11.sp)
                        )
                    }

                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(palette.surface)
                            .border(1.dp, palette.border, RoundedCornerShape(10.dp))
                            .padding(3.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        RootTab.entries.forEach { tab ->
                            val selected = activeTab == tab
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (selected) palette.accent else palette.surface)
                                    .clickable { activeTab = tab }
                                    .padding(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                BasicText(
                                    text = tab.title,
                                    style = TextStyle(
                                        color = if (selected) androidx.compose.ui.graphics.Color.White else palette.textSecondary,
                                        fontSize = 12.sp,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                                    )
                                )
                            }
                        }
                    }
                }

                if (onClose != null) {
                    AuditButton(text = "返回播放器", onClick = onClose)
                }
            }

            if (banner != null) {
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(palette.infoSoft)
                        .border(1.dp, palette.info.copy(alpha = 0.4f), RoundedCornerShape(8.dp))
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    BasicText(
                        text = banner!!,
                        style = TextStyle(color = palette.textPrimary, fontSize = 12.sp),
                        modifier = Modifier.weight(1f)
                    )
                    BasicText(
                        text = "关闭",
                        style = TextStyle(color = palette.info, fontSize = 12.sp, fontWeight = FontWeight.Medium),
                        modifier = Modifier.clickable { controller.dismissBanner() }
                    )
                }
            }

            Spacer(Modifier.height(12.dp))

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when (activeTab) {
                    RootTab.AUDIT -> AuditDashboardScreen(controller)
                    RootTab.SMART_PLAYLIST -> SmartPlaylistScreen(controller)
                    RootTab.SETTINGS -> SettingsDiagnosticScreen(controller)
                }
            }
        }
    }
}
