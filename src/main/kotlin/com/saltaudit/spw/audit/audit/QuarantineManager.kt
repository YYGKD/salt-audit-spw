package com.saltaudit.spw.audit.audit

import com.saltaudit.spw.audit.PluginLog
import com.saltaudit.spw.audit.audio.AudioPathResolver
import com.saltaudit.spw.audit.data.AuditStore
import com.saltaudit.spw.audit.model.AuditedTrack
import com.saltaudit.spw.audit.model.QuarantineRecord
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * Safe file quarantine manager with reversible move/restore manifest persisted in [AuditStore].
 * Handles cross-volume moves cleanly via copy + size verification + source delete.
 */
class QuarantineManager(private val store: AuditStore) {

    private val lock = Any()

    fun listRecords(): List<QuarantineRecord> = synchronized(lock) {
        store.loadQuarantineRecords().sortedByDescending { it.quarantinedAtMs }
    }

    fun quarantineTrack(
        track: AuditedTrack,
        quarantineDir: Path,
        reason: String
    ): Result<QuarantineRecord> = synchronized(lock) {
        runCatching {
            val source = AudioPathResolver.toLocalPath(track.path)
                ?: throw IllegalArgumentException("无法解析音频文件路径: ${track.path}")
            require(Files.isRegularFile(source)) { "源文件不存在或不是常规文件: $source" }

            Files.createDirectories(quarantineDir)
            val recordId = UUID.randomUUID().toString()
            val safeName = source.fileName?.toString().orEmpty().ifBlank { "track.audio" }
            val target = quarantineDir.resolve("${recordId.take(8)}_$safeName")
            val fileSize = Files.size(source)

            moveSafely(source, target)

            val record = QuarantineRecord(
                id = recordId,
                originalPath = source.toAbsolutePath().toString(),
                quarantinedPath = target.toAbsolutePath().toString(),
                title = track.title,
                artist = track.artist,
                fileSize = fileSize,
                reason = reason,
                quarantinedAtMs = System.currentTimeMillis()
            )
            val updated = store.loadQuarantineRecords().toMutableList().apply {
                add(record)
            }
            store.saveQuarantineRecords(updated)
            PluginLog.info("Quarantined track '${track.title}' -> $target ($reason)")
            record
        }
    }

    fun restoreRecord(recordId: String): Result<Path> = synchronized(lock) {
        runCatching {
            val existing = store.loadQuarantineRecords()
            val record = existing.firstOrNull { it.id == recordId }
                ?: throw IllegalArgumentException("未找到隔离记录: $recordId")

            val quarantinedPath = Path.of(record.quarantinedPath)
            val originalPath = Path.of(record.originalPath)

            require(Files.isRegularFile(quarantinedPath)) {
                "隔离区文件不存在，无法恢复: $quarantinedPath"
            }
            if (Files.exists(originalPath)) {
                throw IllegalStateException("原路径已存在同名文件，已取消恢复以避免覆盖: $originalPath")
            }

            originalPath.parent?.let { Files.createDirectories(it) }
            moveSafely(quarantinedPath, originalPath)

            val updated = existing.filterNot { it.id == recordId }
            store.saveQuarantineRecords(updated)
            PluginLog.info("Restored quarantined track -> $originalPath")
            originalPath
        }
    }

    fun permanentlyDelete(recordId: String): Result<Unit> = synchronized(lock) {
        runCatching {
            val existing = store.loadQuarantineRecords()
            val record = existing.firstOrNull { it.id == recordId }
                ?: throw IllegalArgumentException("未找到隔离记录: $recordId")

            val quarantinedPath = Path.of(record.quarantinedPath)
            Files.deleteIfExists(quarantinedPath)

            val updated = existing.filterNot { it.id == recordId }
            store.saveQuarantineRecords(updated)
            PluginLog.info("Permanently deleted quarantined file: $quarantinedPath")
        }
    }

    private fun moveSafely(source: Path, target: Path) {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE)
            return
        } catch (_: AtomicMoveNotSupportedException) {
            // Fall through to standard move or copy+delete
        } catch (_: IOException) {
            // Fall through to standard move or copy+delete
        }

        try {
            Files.move(source, target)
            return
        } catch (_: IOException) {
            // Cross-volume or locked fallback: copy + verify + delete
        }

        val expectedSize = Files.size(source)
        try {
            Files.copy(source, target, StandardCopyOption.COPY_ATTRIBUTES)
            val copiedSize = Files.size(target)
            if (copiedSize != expectedSize) {
                runCatching { Files.deleteIfExists(target) }
                throw IOException("跨卷复制校验失败: 期望 $expectedSize 字节，实际 $copiedSize 字节")
            }
            Files.delete(source)
        } catch (ex: Throwable) {
            runCatching { Files.deleteIfExists(target) }
            throw ex
        }
    }
}
