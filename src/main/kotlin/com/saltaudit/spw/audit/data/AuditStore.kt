package com.saltaudit.spw.audit.data

import com.saltaudit.spw.audit.PluginLog
import com.saltaudit.spw.audit.model.AuditedTrack
import com.saltaudit.spw.audit.model.QuarantineRecord
import com.saltaudit.spw.audit.model.SmartPlaylistDefinition
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Lightweight atomic JSON store for incremental audit cache, smart playlist definitions,
 * and quarantine records. Uses temp-file + atomic replace to avoid corruption.
 */
class AuditStore(val dataDir: Path) {

    sealed interface PlaylistLoadResult {
        data object Missing : PlaylistLoadResult
        data class Loaded(val definitions: List<SmartPlaylistDefinition>) : PlaylistLoadResult
        data class Corrupted(val backupPath: Path?, val error: Throwable) : PlaylistLoadResult
    }

    @Serializable
    private data class AuditCachePayload(
        val schemaVersion: Int = 1,
        val updatedAtMs: Long = 0L,
        val tracks: List<AuditedTrack> = emptyList()
    )

    @Serializable
    private data class PlaylistStorePayload(
        // Default to 1 on decode so legacy v1 files that omit schemaVersion still trigger v1 -> v2 migration.
        val schemaVersion: Int = 1,
        val definitions: List<SmartPlaylistDefinition> = emptyList()
    )

    @Serializable
    private data class QuarantineStorePayload(
        val schemaVersion: Int = 1,
        val records: List<QuarantineRecord> = emptyList()
    )

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    private val prettyJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    private val ioLock = Any()

    init {
        runCatching { Files.createDirectories(dataDir) }
    }

    fun loadAuditCache(): Map<String, AuditedTrack> = synchronized(ioLock) {
        val file = dataDir.resolve("audit-cache-v1.json")
        if (!Files.isRegularFile(file)) return emptyMap()
        return runCatching {
            val payload = json.decodeFromString<AuditCachePayload>(Files.readString(file))
            payload.tracks.associateBy { it.path.lowercase() }
        }.onFailure {
            PluginLog.warn("Failed to load audit cache, starting fresh", it)
        }.getOrDefault(emptyMap())
    }

    fun saveAuditCache(tracks: List<AuditedTrack>) = synchronized(ioLock) {
        val file = dataDir.resolve("audit-cache-v1.json")
        val payload = AuditCachePayload(
            updatedAtMs = System.currentTimeMillis(),
            tracks = tracks
        )
        writeAtomically(file, json.encodeToString(payload))
    }

    fun loadSmartPlaylists(): List<SmartPlaylistDefinition>? =
        (loadSmartPlaylistsResult() as? PlaylistLoadResult.Loaded)?.definitions

    fun loadSmartPlaylistsResult(): PlaylistLoadResult = synchronized(ioLock) {
        val file = dataDir.resolve("smart-playlists-v1.json")
        if (!Files.isRegularFile(file)) return PlaylistLoadResult.Missing
        return runCatching {
            val payload = prettyJson.decodeFromString<PlaylistStorePayload>(Files.readString(file))
            if (payload.schemaVersion < 2) {
                // Upgrade v1 built-in presets from the old 500-track cap to unlimited (0).
                val migrated = payload.definitions.map { def ->
                    if (def.isBuiltInPreset && def.maxTracks == 500) def.copy(maxTracks = 0) else def
                }
                writeAtomically(file, prettyJson.encodeToString(PlaylistStorePayload(schemaVersion = 2, definitions = migrated)))
                PlaylistLoadResult.Loaded(migrated)
            } else {
                PlaylistLoadResult.Loaded(payload.definitions)
            }
        }.getOrElse { err ->
            val backupPath = backupCorruptedFile(file)
            PluginLog.warn("Failed to load smart playlists (backup=$backupPath)", err)
            PlaylistLoadResult.Corrupted(backupPath = backupPath, error = err)
        }
    }

    fun saveSmartPlaylists(definitions: List<SmartPlaylistDefinition>) = synchronized(ioLock) {
        val file = dataDir.resolve("smart-playlists-v1.json")
        val payload = PlaylistStorePayload(schemaVersion = 2, definitions = definitions)
        writeAtomically(file, prettyJson.encodeToString(payload))
    }

    fun loadQuarantineRecords(): List<QuarantineRecord> = synchronized(ioLock) {
        val file = dataDir.resolve("quarantine-manifest-v1.json")
        if (!Files.isRegularFile(file)) return emptyList()
        return runCatching {
            prettyJson.decodeFromString<QuarantineStorePayload>(Files.readString(file)).records
        }.onFailure {
            PluginLog.warn("Failed to load quarantine manifest", it)
        }.getOrDefault(emptyList())
    }

    fun saveQuarantineRecords(records: List<QuarantineRecord>) = synchronized(ioLock) {
        val file = dataDir.resolve("quarantine-manifest-v1.json")
        val payload = QuarantineStorePayload(records = records)
        writeAtomically(file, prettyJson.encodeToString(payload))
    }

    private fun backupCorruptedFile(target: Path): Path? = runCatching {
        val backup = target.resolveSibling("${target.fileName}.bak.${System.currentTimeMillis()}")
        Files.copy(target, backup, StandardCopyOption.REPLACE_EXISTING)
        backup
    }.getOrNull()

    private fun writeAtomically(target: Path, content: String) {
        runCatching {
            Files.createDirectories(target.parent)
            val tmp = target.resolveSibling("${target.fileName}.tmp")
            Files.writeString(tmp, content)
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Exception) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
            }
        }.onFailure {
            PluginLog.error("Failed to write store file $target", it)
        }
    }
}
