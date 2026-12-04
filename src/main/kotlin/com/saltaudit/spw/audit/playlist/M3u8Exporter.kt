package com.saltaudit.spw.audit.playlist

import com.saltaudit.spw.audit.model.AuditedTrack
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Exports a matched smart playlist to a standards-compliant UTF-8 `.m3u8` file.
 *
 * This is always produced *before* any native SPW playlist mutation, so the user retains a
 * portable fallback even if the host bridge is unavailable or the host playlist is deleted.
 *
 * The file is written to a temporary sibling and atomically moved into place; a half-written
 * playlist file is never observable.
 */
object M3u8Exporter {

    /** Windows forbids `<>:"/\|?*` plus control characters in file names. */
    private val INVALID_FILE_NAME_CHARS = Regex("[<>:\"/\\\\|?*\\x00-\\x1F]")

    private const val MAX_BASE_NAME_LENGTH = 100

    fun export(playlistName: String, tracks: List<AuditedTrack>, outputDir: Path): Path {
        Files.createDirectories(outputDir)

        val baseName = sanitizeFileName(playlistName)
        val target = outputDir.resolve("$baseName.m3u8")

        val content = buildString {
            append("#EXTM3U").append("\r\n")
            for (track in tracks) {
                val seconds = (track.durationMs / 1000L).coerceAtLeast(0L)
                val artist = oneLine(track.artist.ifBlank { "未知艺术家" })
                val title = oneLine(
                    track.title.ifBlank {
                        runCatching { Path.of(track.path).fileName?.toString() }.getOrNull().orEmpty()
                            .ifBlank { "未知曲目" }
                    }
                )
                append("#EXTINF:")
                append(seconds)
                append(',')
                append(artist)
                append(" - ")
                append(title)
                append("\r\n")
                append(absolutePathOf(track.path))
                append("\r\n")
            }
        }

        val temp = Files.createTempFile(outputDir, ".salt-audit-m3u8-", ".tmp")
        try {
            Files.writeString(temp, content, StandardCharsets.UTF_8)
            try {
                Files.move(
                    temp,
                    target,
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temp)
        }
        return target
    }

    fun sanitizeFileName(raw: String): String {
        var name = raw.trim().replace(INVALID_FILE_NAME_CHARS, "_")
        // Windows also rejects trailing dots/spaces.
        name = name.trimEnd('.', ' ')
        if (name.isBlank()) name = "playlist"
        if (name.length > MAX_BASE_NAME_LENGTH) {
            name = name.take(MAX_BASE_NAME_LENGTH).trimEnd('.', ' ')
        }
        return name.ifBlank { "playlist" }
    }

    private fun oneLine(value: String): String =
        value.replace('\r', ' ').replace('\n', ' ')

    private fun absolutePathOf(rawPath: String): String {
        if (rawPath.isBlank()) return rawPath
        return runCatching {
            Path.of(rawPath).toAbsolutePath().normalize().toString()
        }.getOrDefault(rawPath)
    }
}
