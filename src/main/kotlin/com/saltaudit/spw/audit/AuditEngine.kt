@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

package com.saltaudit.spw.audit

import com.saltaudit.spw.audit.audio.AudioPathResolver
import com.saltaudit.spw.audit.audio.BassDecodeBridge
import com.saltaudit.spw.audit.audit.LibraryAuditor
import com.saltaudit.spw.audit.audit.QuarantineManager
import com.saltaudit.spw.audit.audit.TrackAuditScanner
import com.saltaudit.spw.audit.data.AuditStore
import com.saltaudit.spw.audit.host.HostPlaylistBridge
import com.saltaudit.spw.audit.host.WindowsExplorerOpener
import com.saltaudit.spw.audit.model.AuditReport
import com.saltaudit.spw.audit.model.AuditedTrack
import com.saltaudit.spw.audit.model.HostBridgeDiagnostics
import com.saltaudit.spw.audit.model.PlaylistSyncResult
import com.saltaudit.spw.audit.model.QuarantineRecord
import com.saltaudit.spw.audit.model.ScanProgress
import com.saltaudit.spw.audit.model.SmartPlaylistDefinition
import com.saltaudit.spw.audit.model.TrackSourceSnapshot
import com.saltaudit.spw.audit.playlist.RuleEvaluator
import com.saltaudit.spw.audit.playlist.SmartPlaylistPresets
import com.saltaudit.spw.audit.ui.AuditUiController
import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint
import com.xuncorp.spw.workshop.api.PluginPermission
import com.xuncorp.spw.workshop.api.WorkshopApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class AuditEngine(
    private val spwVersion: String,
    private val config: AuditConfig,
    private val store: AuditStore,
    private val onRequestOpenStandalone: () -> Unit
) : AuditUiController, AutoCloseable {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val bassBridge = BassDecodeBridge()
    private val scanner = TrackAuditScanner(bassBridge, store)
    private val quarantineManager = QuarantineManager(store)

    private val playlistMutex = Mutex()
    private val reportMutex = Mutex()
    private val quarantinedTrackIds = ConcurrentHashMap.newKeySet<String>()

    private val _report = MutableStateFlow(AuditReport())
    override val report: StateFlow<AuditReport> = _report.asStateFlow()

    private val _scanProgress = MutableStateFlow(ScanProgress())
    override val scanProgress: StateFlow<ScanProgress> = _scanProgress.asStateFlow()

    private val _smartPlaylists = MutableStateFlow<List<SmartPlaylistDefinition>>(emptyList())
    override val smartPlaylists: StateFlow<List<SmartPlaylistDefinition>> = _smartPlaylists.asStateFlow()

    private val _quarantineRecords = MutableStateFlow<List<QuarantineRecord>>(emptyList())
    override val quarantineRecords: StateFlow<List<QuarantineRecord>> = _quarantineRecords.asStateFlow()

    private val _diagnostics = MutableStateFlow(HostBridgeDiagnostics(spwVersion = spwVersion))
    override val diagnostics: StateFlow<HostBridgeDiagnostics> = _diagnostics.asStateFlow()

    private val _settings = MutableStateFlow(config.current)
    override val settings: StateFlow<AuditSettings> = _settings.asStateFlow()

    private val _lastSyncResult = MutableStateFlow<PlaylistSyncResult?>(null)
    override val lastSyncResult: StateFlow<PlaylistSyncResult?> = _lastSyncResult.asStateFlow()

    private val _statusBanner = MutableStateFlow<String?>(null)
    override val statusBanner: StateFlow<String?> = _statusBanner.asStateFlow()

    @Volatile
    private var scanJob: Job? = null

    @Volatile
    private var playCountRefreshJob: Job? = null

    fun start() {
        config.addListener { updated -> _settings.value = updated }

        scope.launch {
            reportMutex.withLock {
                val cachedTracks = store.loadAuditCache().values.toList()
                if (cachedTracks.isNotEmpty()) {
                    _report.value = LibraryAuditor.buildReport(cachedTracks)
                }
            }
            playlistMutex.withLock {
                when (val loaded = store.loadSmartPlaylistsResult()) {
                    AuditStore.PlaylistLoadResult.Missing -> {
                        val defaults = SmartPlaylistPresets.defaultPresets()
                        store.saveSmartPlaylists(defaults)
                        _smartPlaylists.value = defaults
                    }
                    is AuditStore.PlaylistLoadResult.Loaded -> {
                        if (loaded.definitions.isEmpty()) {
                            val defaults = SmartPlaylistPresets.defaultPresets()
                            store.saveSmartPlaylists(defaults)
                            _smartPlaylists.value = defaults
                        } else {
                            _smartPlaylists.value = loaded.definitions
                        }
                    }
                    is AuditStore.PlaylistLoadResult.Corrupted -> {
                        // Do not overwrite the existing file automatically; load defaults in-memory and inform the user.
                        _smartPlaylists.value = SmartPlaylistPresets.defaultPresets()
                        val backupHint = loaded.backupPath?.fileName?.toString()?.let { "（原文件已备份为 $it）" }.orEmpty()
                        _statusBanner.value = "智能歌单配置文件解析失败，已临时加载内置预设$backupHint"
                    }
                }
            }
            _quarantineRecords.value = quarantineManager.listRecords()
            refreshDiagnosticsInternal()
            refreshPlayCountsFromHostInternal()
        }
    }

    fun updateSidebarDiagnostic(ready: Boolean, message: String) {
        _diagnostics.update {
            it.copy(sidebarHookReady = ready, sidebarStatus = message)
        }
    }

    override fun startScan(forceRescan: Boolean) {
        if (scanJob?.isActive == true) return
        if (!WorkshopApi.manager.isPermissionGranted(PluginPermission.LIBRARY_READ)) {
            val msg = "未获得「曲库读取 (LIBRARY_READ)」权限，请在模组管理中授权后重试。"
            _statusBanner.value = msg
            _scanProgress.value = ScanProgress(running = false, errorMessage = msg)
            toast(msg, WorkshopApi.Ui.ToastType.Warning)
            return
        }

        scanJob = scope.launch {
            try {
                quarantinedTrackIds.clear()
                _scanProgress.value = ScanProgress(running = true, phase = "正在读取 SPW 曲库列表...")
                val sources = loadTrackSources()
                val cfg = config.current
                val audited = scanner.scan(
                    sources = sources,
                    samplePoints = cfg.samplePoints,
                    concurrency = cfg.scanConcurrency,
                    checkCover = cfg.checkCoverSize,
                    coverLoader = { id ->
                        runCatching { WorkshopApi.library.getCoverById(id).await() }.getOrNull()
                    },
                    forceRescan = forceRescan,
                    onProgress = { p -> _scanProgress.value = p }
                )
                val built = reportMutex.withLock {
                    val filtered = audited.filterNot { it.trackId in quarantinedTrackIds }
                    if (filtered.size != audited.size) {
                        store.saveAuditCache(filtered)
                    }
                    LibraryAuditor.buildReport(filtered).also { _report.value = it }
                }
                _scanProgress.value = ScanProgress(
                    running = false,
                    completed = built.totalTracks,
                    total = built.totalTracks,
                    phase = "扫描完成"
                )
                val summary = "体检完成：共 ${built.totalTracks} 首，健康分 ${built.healthScore}，疑似假无损 ${built.fakeLosslessCount + built.suspectCount} 首，重复组 ${built.duplicateGroups.size} 组"
                _statusBanner.value = summary
                toast(summary, WorkshopApi.Ui.ToastType.Success)

                if (cfg.autoSyncAfterScan) {
                    syncAllAutoPlaylistsInternal()
                }
            } catch (_: CancellationException) {
                _scanProgress.value = ScanProgress(running = false, phase = "已取消扫描")
                _statusBanner.value = "曲库扫描已取消（已分析进度已自动缓存）"
            } catch (t: Throwable) {
                PluginLog.error("Library audit scan failed", t)
                val err = "扫描失败：${t.message ?: t::class.simpleName}"
                _scanProgress.value = ScanProgress(running = false, errorMessage = err)
                _statusBanner.value = err
                toast(err, WorkshopApi.Ui.ToastType.Error)
            }
        }
    }

    override fun cancelScan() {
        scanJob?.cancel()
    }

    override fun quarantineTrack(track: AuditedTrack, reason: String) {
        scope.launch {
            val res = quarantineManager.quarantineTrack(track, config.resolvedQuarantineDir(), reason)
            res.onSuccess { record ->
                quarantinedTrackIds.add(track.trackId)
                _quarantineRecords.value = quarantineManager.listRecords()
                reportMutex.withLock {
                    val remaining = _report.value.tracks.filterNot { it.trackId == track.trackId }
                    store.saveAuditCache(remaining)
                    _report.value = LibraryAuditor.buildReport(remaining)
                }
                val msg = "已移入安全隔离区：${record.title.ifBlank { track.path.substringAfterLast('\\') }}"
                _statusBanner.value = msg
                toast(msg, WorkshopApi.Ui.ToastType.Success)
            }.onFailure { err ->
                val msg = "隔离失败：${err.message ?: err::class.simpleName}"
                _statusBanner.value = msg
                toast(msg, WorkshopApi.Ui.ToastType.Error)
            }
        }
    }

    override fun restoreQuarantineRecord(recordId: String) {
        scope.launch {
            val res = quarantineManager.restoreRecord(recordId)
            res.onSuccess { path ->
                _quarantineRecords.value = quarantineManager.listRecords()
                val msg = "已恢复文件至原路径：$path（请稍后在 SPW 中刷新曲库）"
                _statusBanner.value = msg
                toast(msg, WorkshopApi.Ui.ToastType.Success)
            }.onFailure { err ->
                val msg = "恢复失败：${err.message ?: err::class.simpleName}"
                _statusBanner.value = msg
                toast(msg, WorkshopApi.Ui.ToastType.Error)
            }
        }
    }

    override fun deleteQuarantineRecord(recordId: String) {
        scope.launch {
            val res = quarantineManager.permanentlyDelete(recordId)
            res.onSuccess {
                _quarantineRecords.value = quarantineManager.listRecords()
                _statusBanner.value = "已彻底删除隔离文件"
            }.onFailure { err ->
                _statusBanner.value = "彻底删除失败：${err.message ?: err::class.simpleName}"
            }
        }
    }

    override fun openInExplorer(path: String) {
        scope.launch {
            runCatching {
                val target = AudioPathResolver.toLocalPath(path) ?: return@runCatching
                WindowsExplorerOpener.revealPath(target)
            }.onFailure {
                PluginLog.warn("Failed to open path in explorer: $path", it)
            }
        }
    }

    override fun previewSmartPlaylist(definition: SmartPlaylistDefinition): List<AuditedTrack> =
        previewSmartPlaylistWithTotal(definition).tracks

    override fun previewSmartPlaylistWithTotal(definition: SmartPlaylistDefinition): RuleEvaluator.EvaluationResult {
        val currentReport = _report.value
        return RuleEvaluator.evaluateWithTotal(
            definition = definition,
            tracks = currentReport.tracks,
            duplicateTrackIds = currentReport.duplicateTrackIds
        )
    }

    override fun saveSmartPlaylist(definition: SmartPlaylistDefinition) {
        scope.launch {
            upsertSmartPlaylistLocked(definition)
        }
    }

    override fun saveAndSyncSmartPlaylist(definition: SmartPlaylistDefinition) {
        scope.launch {
            upsertSmartPlaylistLocked(definition)
            val saved = playlistMutex.withLock {
                _smartPlaylists.value.firstOrNull { it.id == definition.id } ?: definition
            }
            syncOneDefinition(saved)
        }
    }

    override fun deleteSmartPlaylist(definitionId: String) {
        scope.launch {
            playlistMutex.withLock {
                val next = _smartPlaylists.value.filterNot { it.id == definitionId }
                _smartPlaylists.value = next
                store.saveSmartPlaylists(next)
            }
        }
    }

    override fun syncSmartPlaylist(definitionId: String) {
        scope.launch {
            val def = playlistMutex.withLock {
                _smartPlaylists.value.firstOrNull { it.id == definitionId }
            } ?: return@launch
            syncOneDefinition(def)
        }
    }

    override fun syncAllAutoPlaylists() {
        scope.launch {
            syncAllAutoPlaylistsInternal()
        }
    }

    override fun resetBuiltInPresets() {
        scope.launch {
            playlistMutex.withLock {
                val customOnly = _smartPlaylists.value.filterNot { it.isBuiltInPreset }
                val merged = SmartPlaylistPresets.defaultPresets() + customOnly
                _smartPlaylists.value = merged
                store.saveSmartPlaylists(merged)
            }
            _statusBanner.value = "已恢复 6 个内置发烧友智能歌单预设"
        }
    }

    override fun updateSettings(transform: (AuditSettings) -> AuditSettings) {
        config.updateSettings(transform)
    }

    override fun refreshDiagnostics() {
        scope.launch { refreshDiagnosticsInternal() }
    }

    override fun openStandaloneWindow() {
        onRequestOpenStandalone()
    }

    override fun dismissBanner() {
        _statusBanner.value = null
    }

    fun onTrackPlaybackEnded() {
        // Debounce briefly so SPW's ListenRecorder flushes the finished listen to Room before we read it.
        playCountRefreshJob?.cancel()
        playCountRefreshJob = scope.launch {
            delay(1_500L)
            refreshPlayCountsFromHostInternal()
        }
    }

    private suspend fun refreshPlayCountsFromHostInternal() {
        if (!HostPlaylistBridge.isTrackRepoReady() && !HostPlaylistBridge.isNativePlaylistReady()) return
        val counts = HostPlaylistBridge.loadListenPlayCounts()
        if (counts.isEmpty) return

        reportMutex.withLock {
            val currentTracks = _report.value.tracks
            if (currentTracks.isEmpty()) return@withLock
            var changedCount = 0
            val updatedTracks = currentTracks.map { track ->
                val resolved = counts.resolve(track.trackId, track.audioHash, track.playCount)
                if (resolved != track.playCount) {
                    changedCount++
                    track.copy(playCount = resolved)
                } else {
                    track
                }
            }
            if (changedCount > 0) {
                store.saveAuditCache(updatedTracks)
                _report.value = LibraryAuditor.buildReport(updatedTracks)
                PluginLog.info(
                    "已从 SPW Listen 播放记录同步 $changedCount 首曲目的真实播放次数（累计有播放记录曲目：${counts.byTrackId.size} 首）"
                )
            }
        }
    }

    private suspend fun upsertSmartPlaylistLocked(definition: SmartPlaylistDefinition) {
        playlistMutex.withLock {
            val list = _smartPlaylists.value.toMutableList()
            val idx = list.indexOfFirst { it.id == definition.id }
            if (idx >= 0) {
                val existing = list[idx]
                // Preserve host-managed sync links/stats if the UI draft did not carry newer ones.
                val merged = definition.copy(
                    linkedNativePlaylistId = definition.linkedNativePlaylistId ?: existing.linkedNativePlaylistId,
                    lastSyncedAtMs = maxOf(definition.lastSyncedAtMs, existing.lastSyncedAtMs),
                    lastMatchedCount = if (definition.lastSyncedAtMs >= existing.lastSyncedAtMs && definition.lastSyncedAtMs > 0L) {
                        definition.lastMatchedCount
                    } else {
                        existing.lastMatchedCount
                    }
                )
                list[idx] = merged
            } else {
                list.add(0, definition)
            }
            _smartPlaylists.value = list
            store.saveSmartPlaylists(list)
        }
    }

    private suspend fun refreshDiagnosticsInternal() {
        withContext(Dispatchers.IO) {
            HostPlaylistBridge.initialize()
            val bassOk = bassBridge.isAvailable
            _diagnostics.update {
                it.copy(
                    spwVersion = spwVersion,
                    nativePlaylistReady = HostPlaylistBridge.isNativePlaylistReady(),
                    nativePlaylistStatus = HostPlaylistBridge.nativePlaylistStatus(),
                    trackRepoReady = HostPlaylistBridge.isTrackRepoReady(),
                    trackRepoStatus = HostPlaylistBridge.trackRepoStatus(),
                    bassDecoderReady = bassOk,
                    bassDecoderStatus = bassBridge.statusMessage,
                    bassLoadedPlugins = bassBridge.loadedPlugins
                )
            }
        }
    }

    private suspend fun loadTrackSources(): List<TrackSourceSnapshot> {
        val mediaItems = WorkshopApi.library.getAllTracks().await()
        if (!HostPlaylistBridge.isTrackRepoReady()) {
            HostPlaylistBridge.initialize()
        }
        val enrichedById = if (HostPlaylistBridge.isTrackRepoReady()) {
            HostPlaylistBridge.loadEnrichedHostTracks()
        } else {
            emptyMap()
        }
        return mediaItems.map { item ->
            val host = enrichedById[item.id]
            mergeSource(item, host)
        }
    }

    private fun mergeSource(
        item: PlaybackExtensionPoint.MediaItem,
        host: TrackSourceSnapshot?
    ): TrackSourceSnapshot {
        val preferredPath = AudioPathResolver.normalizePathString(
            item.path.ifBlank { host?.path.orEmpty() }
        )
        if (host != null) {
            return host.copy(
                title = item.title.ifBlank { host.title },
                artist = item.artist.ifBlank { host.artist },
                album = item.album.ifBlank { host.album },
                albumArtist = item.albumArtist.ifBlank { host.albumArtist },
                genre = item.genre.ifBlank { host.genre },
                year = if (item.year > 0) item.year else host.year,
                trackNumber = if (item.number > 0) item.number else host.trackNumber,
                durationMs = if (item.duration > 0) item.duration else host.durationMs,
                isFavorite = item.isFavorite || host.isFavorite,
                readable = item.readable,
                path = preferredPath
            )
        }
        return TrackSourceSnapshot(
            id = item.id,
            title = item.title,
            artist = item.artist,
            album = item.album,
            albumArtist = item.albumArtist,
            genre = item.genre,
            year = item.year,
            trackNumber = item.number,
            durationMs = item.duration,
            isFavorite = item.isFavorite,
            readable = item.readable,
            path = preferredPath
        )
    }

    private suspend fun syncAllAutoPlaylistsInternal() {
        val targets = playlistMutex.withLock {
            _smartPlaylists.value.filter { it.autoSyncOnScan }
        }
        if (targets.isEmpty()) {
            _statusBanner.value = "没有勾选「扫描后自动同步」的智能歌单"
            return
        }
        var syncedCount = 0
        for (def in targets) {
            val res = syncOneDefinition(def)
            if (res.nativeSynced || res.m3u8Path != null) syncedCount++
        }
        _statusBanner.value = "批量同步完成：共处理 $syncedCount / ${targets.size} 个自动歌单"
    }

    private suspend fun syncOneDefinition(def: SmartPlaylistDefinition): PlaylistSyncResult {
        if (_report.value.totalTracks == 0) {
            val guardResult = PlaylistSyncResult(
                definitionId = def.id,
                playlistName = def.name,
                matchedCount = 0,
                nativeSynced = false,
                message = "曲库尚未扫描，已取消同步以避免误清空已有歌单。请先执行一次「增量扫描曲库」。"
            )
            _lastSyncResult.value = guardResult
            _statusBanner.value = guardResult.message
            toast(guardResult.message, WorkshopApi.Ui.ToastType.Warning)
            return guardResult
        }

        val matched = previewSmartPlaylist(def)
        val result = HostPlaylistBridge.syncSmartPlaylist(
            definition = def,
            matchedTracks = matched,
            m3u8Dir = config.resolvedM3u8Dir()
        )
        _lastSyncResult.value = result
        _statusBanner.value = result.message

        val updated = def.copy(
            linkedNativePlaylistId = result.nativePlaylistId ?: def.linkedNativePlaylistId,
            lastSyncedAtMs = System.currentTimeMillis(),
            lastMatchedCount = result.matchedCount
        )
        upsertSmartPlaylistLocked(updated)
        toast(
            result.message,
            if (result.nativeSynced) WorkshopApi.Ui.ToastType.Success else WorkshopApi.Ui.ToastType.Warning
        )
        return result
    }

    private fun toast(message: String, type: WorkshopApi.Ui.ToastType) {
        runCatching { WorkshopApi.ui.toast(message, type) }
    }

    override fun close() {
        scanJob?.cancel()
        scope.cancel()
    }
}

private suspend fun <T> CompletionStage<T>.await(): T = suspendCancellableCoroutine { cont ->
    whenComplete { value, err ->
        if (err != null) {
            cont.resumeWithException(err.cause ?: err)
        } else {
            cont.resume(value)
        }
    }
}
