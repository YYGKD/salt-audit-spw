package com.saltaudit.spw.audit.ui

import com.saltaudit.spw.audit.AuditSettings
import com.saltaudit.spw.audit.model.AuditReport
import com.saltaudit.spw.audit.model.AuditedTrack
import com.saltaudit.spw.audit.model.HostBridgeDiagnostics
import com.saltaudit.spw.audit.model.PlaylistSyncResult
import com.saltaudit.spw.audit.model.QuarantineRecord
import com.saltaudit.spw.audit.model.ScanProgress
import com.saltaudit.spw.audit.model.SmartPlaylistDefinition
import com.saltaudit.spw.audit.playlist.RuleEvaluator
import kotlinx.coroutines.flow.StateFlow

/**
 * Decoupled UI contract between Compose screens and AuditEngine.
 */
interface AuditUiController {
    val report: StateFlow<AuditReport>
    val scanProgress: StateFlow<ScanProgress>
    val smartPlaylists: StateFlow<List<SmartPlaylistDefinition>>
    val quarantineRecords: StateFlow<List<QuarantineRecord>>
    val diagnostics: StateFlow<HostBridgeDiagnostics>
    val settings: StateFlow<AuditSettings>
    val lastSyncResult: StateFlow<PlaylistSyncResult?>
    val statusBanner: StateFlow<String?>

    fun startScan(forceRescan: Boolean = false)
    fun cancelScan()

    fun quarantineTrack(track: AuditedTrack, reason: String)
    fun restoreQuarantineRecord(recordId: String)
    fun deleteQuarantineRecord(recordId: String)
    fun openInExplorer(path: String)

    fun previewSmartPlaylist(definition: SmartPlaylistDefinition): List<AuditedTrack>
    fun previewSmartPlaylistWithTotal(definition: SmartPlaylistDefinition): RuleEvaluator.EvaluationResult
    fun saveSmartPlaylist(definition: SmartPlaylistDefinition)
    fun saveAndSyncSmartPlaylist(definition: SmartPlaylistDefinition)
    fun deleteSmartPlaylist(definitionId: String)
    fun syncSmartPlaylist(definitionId: String)
    fun syncAllAutoPlaylists()
    fun resetBuiltInPresets()

    fun updateSettings(transform: (AuditSettings) -> AuditSettings)
    fun refreshDiagnostics()
    fun openStandaloneWindow()
    fun dismissBanner()
}
