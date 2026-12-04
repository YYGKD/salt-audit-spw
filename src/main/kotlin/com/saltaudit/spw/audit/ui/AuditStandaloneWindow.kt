package com.saltaudit.spw.audit.ui

import androidx.compose.ui.awt.ComposePanel
import java.awt.Dimension
import java.awt.EventQueue
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import javax.swing.JFrame
import javax.swing.WindowConstants

/**
 * Fallback standalone Compose window when CLASS_TRANSFORM permission is not granted
 * or the user manually opens SaltAudit from plugin settings.
 */
class AuditStandaloneWindow(
    private val controller: AuditUiController,
    private val isDarkProvider: () -> Boolean
) : AutoCloseable {

    @Volatile
    private var frame: JFrame? = null

    fun open() {
        runOnEdt {
            val existing = frame
            if (existing != null && existing.isDisplayable) {
                existing.isVisible = true
                existing.toFront()
                return@runOnEdt
            }
            val panel = ComposePanel().apply {
                setContent {
                    SaltAuditRootScreen(
                        controller = controller,
                        isDarkTheme = isDarkProvider(),
                        isEmbedded = false,
                        onClose = null
                    )
                }
            }
            val newFrame = JFrame("盐检 · SaltAudit — 真假无损检测与智能歌单").apply {
                defaultCloseOperation = WindowConstants.DISPOSE_ON_CLOSE
                minimumSize = Dimension(960, 640)
                setSize(1160, 760)
                setLocationRelativeTo(null)
                contentPane = panel
                addWindowListener(object : WindowAdapter() {
                    override fun windowClosed(e: WindowEvent?) {
                        if (frame === this@apply) frame = null
                    }
                })
                isVisible = true
            }
            frame = newFrame
        }
    }

    override fun close() {
        runOnEdt {
            frame?.dispose()
            frame = null
        }
    }

    private fun runOnEdt(block: () -> Unit) {
        if (EventQueue.isDispatchThread()) block() else EventQueue.invokeLater(block)
    }
}
