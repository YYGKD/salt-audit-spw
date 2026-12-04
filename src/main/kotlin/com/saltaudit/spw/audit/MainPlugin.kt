package com.saltaudit.spw.audit

import com.saltaudit.spw.audit.data.AuditStore
import com.saltaudit.spw.audit.hostui.HostSidebarIntegration
import com.saltaudit.spw.audit.ui.AuditStandaloneWindow
import com.saltaudit.spw.audit.ui.SaltAuditRootScreen
import com.xuncorp.spw.workshop.api.ActionShortcut
import com.xuncorp.spw.workshop.api.PluginContext
import com.xuncorp.spw.workshop.api.PluginPermission
import com.xuncorp.spw.workshop.api.SpwPlugin
import com.xuncorp.spw.workshop.api.WorkshopApi
import java.awt.event.KeyEvent
import java.nio.file.Path

class MainPlugin(pluginContext: PluginContext) : SpwPlugin(pluginContext) {

    private val dataDir: Path = resolveDataDir(pluginContext)
    private val config = AuditConfig(dataDir)
    private val store = AuditStore(dataDir)

    @Volatile
    private var engine: AuditEngine? = null

    @Volatile
    private var standaloneWindow: AuditStandaloneWindow? = null

    @Volatile
    private var sidebarIntegration: HostSidebarIntegration? = null

    @Volatile
    private var shortcutHandle: AutoCloseable? = null

    override fun start() {
        PluginLog.init(dataDir)
        PluginLog.info("Starting SaltAudit ${pluginContext.pluginVersion} on SPW ${pluginContext.spwVersion} (${pluginContext.spwChannel})")

        config.init()

        val createdEngine = AuditEngine(
            spwVersion = pluginContext.spwVersion,
            config = config,
            store = store,
            onRequestOpenStandalone = { standaloneWindow?.open() }
        )
        engine = createdEngine

        val window = AuditStandaloneWindow(
            controller = createdEngine,
            isDarkProvider = { sidebarIntegration?.hostIsDark?.value ?: true }
        )
        standaloneWindow = window

        val sidebar = HostSidebarIntegration(
            dataDir = dataDir,
            pluginVersion = pluginContext.pluginVersion,
            sidebarLabelProvider = { config.current.sidebarLabel },
            sidebarEnabledProvider = { config.current.sidebarEnabled },
            embeddedContent = { isDark, onClose ->
                SaltAuditRootScreen(
                    controller = createdEngine,
                    isDarkTheme = isDark,
                    isEmbedded = true,
                    onClose = onClose
                )
            },
            onFallbackOpenStandalone = { window.open() },
            onStatusChanged = { ready, msg ->
                createdEngine.updateSidebarDiagnostic(ready, msg)
                PluginLog.info("Sidebar status: ready=$ready, $msg")
            }
        )
        sidebarIntegration = sidebar
        config.addListener { s ->
            sidebar.updateSidebarConfig(s.sidebarEnabled, s.sidebarLabel)
        }

        createdEngine.start()
        sidebar.start()

        registerShortcut()
        activeInstance = this
    }

    override fun stop() {
        PluginLog.info("Stopping SaltAudit...")
        if (activeInstance === this) {
            activeInstance = null
        }
        runCatching { shortcutHandle?.close() }
        shortcutHandle = null

        runCatching { sidebarIntegration?.close() }
        sidebarIntegration = null

        runCatching { standaloneWindow?.close() }
        standaloneWindow = null

        runCatching { engine?.close() }
        engine = null

        runCatching { config.close() }
    }

    override fun delete() {
        stop()
    }

    fun openWorkbench() {
        val sidebar = sidebarIntegration
        if (sidebar != null && config.current.sidebarEnabled) {
            sidebar.openWorkbench()
        } else {
            standaloneWindow?.open()
        }
    }

    fun onTrackPlaybackEnded() {
        engine?.onTrackPlaybackEnded()
    }

    private fun registerShortcut() {
        if (!WorkshopApi.manager.isPermissionGranted(PluginPermission.KEY_BINDINGS)) return
        runCatching {
            shortcutHandle = WorkshopApi.manager.keyBindingManager.register(
                actionId = "open_salt_audit",
                title = "打开盐检 · 曲库体检与智能歌单",
                defaultShortcut = ActionShortcut(
                    keyCode = KeyEvent.VK_A,
                    modifiers = ActionShortcut.CONTROL or ActionShortcut.ALT
                ),
                hasGlobal = false,
                handler = Runnable { openWorkbench() }
            )
        }.onFailure {
            PluginLog.warn("Failed to register SaltAudit shortcut", it)
        }
    }

    private fun resolveDataDir(ctx: PluginContext): Path {
        val base = runCatching {
            val p = Path.of(ctx.pluginPath)
            if (p.parent != null) p.parent.resolve("salt-audit-data") else p.resolve("salt-audit-data")
        }.getOrElse {
            Path.of(System.getProperty("user.home"), ".salt-audit")
        }
        return base
    }

    companion object {
        @Volatile
        internal var activeInstance: MainPlugin? = null

        @JvmStatic
        fun onOpenWorkbenchClick() {
            activeInstance?.standaloneWindow?.open()
        }
    }
}
