@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

package com.saltaudit.spw.audit

import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.config.ConfigHelper
import com.xuncorp.spw.workshop.api.config.ConfigManager
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Consumer

data class AuditSettings(
    val sidebarEnabled: Boolean = true,
    val sidebarLabel: String = "盐检",
    val samplePoints: Int = 3,
    val scanConcurrency: Int = 2,
    val checkCoverSize: Boolean = true,
    val quarantineDir: String = "",
    val autoSyncAfterScan: Boolean = false,
    val m3u8Dir: String = ""
)

class AuditConfig(private val dataDir: Path) : AutoCloseable {
    @Volatile
    private var configManager: ConfigManager? = null

    @Volatile
    private var helper: ConfigHelper? = null

    @Volatile
    private var configListener: Consumer<ConfigHelper>? = null

    private val selfSaving = AtomicBoolean(false)
    private val saveExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SaltAudit-ConfigSave").apply { isDaemon = true }
    }

    @Volatile
    var current: AuditSettings = AuditSettings()
        private set

    private val listeners = CopyOnWriteArrayList<(AuditSettings) -> Unit>()

    fun init() {
        runCatching {
            val mgr = WorkshopApi.manager.createConfigManager()
            val cfg = mgr.getConfig()
            configManager = mgr
            helper = cfg
            reloadFrom(cfg)
            val listener = Consumer<ConfigHelper> { updated ->
                if (!selfSaving.get()) {
                    reloadFrom(updated)
                }
            }
            configListener = listener
            mgr.addConfigChangeListener(listener)
        }.onFailure {
            PluginLog.warn("ConfigManager initialization failed, using defaults", it)
        }
    }

    fun addListener(listener: (AuditSettings) -> Unit) {
        listeners += listener
    }

    fun updateSettings(transform: (AuditSettings) -> AuditSettings) {
        val next = transform(current)
        current = next
        listeners.forEach { runCatching { it(next) } }

        val cfg = helper ?: return
        runCatching {
            saveExecutor.execute {
                selfSaving.set(true)
                try {
                    cfg.set("sidebar.enabled", next.sidebarEnabled)
                    cfg.set("sidebar.label", next.sidebarLabel.ifBlank { "盐检" })
                    cfg.set("scan.sample_points", next.samplePoints.toString())
                    cfg.set("scan.concurrency", next.scanConcurrency.toString())
                    cfg.set("scan.check_cover_size", next.checkCoverSize)
                    cfg.set("quarantine.dir", next.quarantineDir)
                    cfg.set("playlist.auto_sync_after_scan", next.autoSyncAfterScan)
                    cfg.set("playlist.m3u8_dir", next.m3u8Dir)
                    cfg.save()
                } catch (t: Throwable) {
                    PluginLog.warn("Failed to persist settings via ConfigHelper", t)
                } finally {
                    selfSaving.set(false)
                }
            }
        }
    }

    fun resolvedQuarantineDir(): Path {
        val raw = current.quarantineDir.trim()
        if (raw.isEmpty()) return dataDir.resolve("quarantine")
        return runCatching { Path.of(raw) }.getOrElse { dataDir.resolve("quarantine") }
    }

    fun resolvedM3u8Dir(): Path {
        val raw = current.m3u8Dir.trim()
        if (raw.isEmpty()) return dataDir.resolve("playlists")
        return runCatching { Path.of(raw) }.getOrElse { dataDir.resolve("playlists") }
    }

    override fun close() {
        val mgr = configManager
        val listener = configListener
        if (mgr != null && listener != null) {
            runCatching { mgr.removeConfigChangeListener(listener) }
        }
        configListener = null
        configManager = null
        helper = null
        listeners.clear()
        saveExecutor.shutdown()
    }

    private fun reloadFrom(cfg: ConfigHelper) {
        val loaded = AuditSettings(
            sidebarEnabled = cfg.get("sidebar.enabled", true),
            sidebarLabel = cfg.get("sidebar.label", "盐检").ifBlank { "盐检" },
            samplePoints = cfg.get("scan.sample_points", "3").toIntOrNull()?.coerceIn(2, 5) ?: 3,
            scanConcurrency = cfg.get("scan.concurrency", "2").toIntOrNull()?.coerceIn(1, 2) ?: 2,
            checkCoverSize = cfg.get("scan.check_cover_size", true),
            quarantineDir = cfg.get("quarantine.dir", ""),
            autoSyncAfterScan = cfg.get("playlist.auto_sync_after_scan", false),
            m3u8Dir = cfg.get("playlist.m3u8_dir", "")
        )
        current = loaded
        listeners.forEach { runCatching { it(loaded) } }
    }
}
