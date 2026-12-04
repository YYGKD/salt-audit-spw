package com.saltaudit.spw.audit

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

object PluginLog {
    private val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")
    private val lock = Any()

    @Volatile
    private var logFile: Path? = null

    fun init(dataDir: Path) {
        runCatching {
            Files.createDirectories(dataDir)
            logFile = dataDir.resolve("salt-audit.log")
        }
    }

    fun info(message: String) = write("INFO", message, null)
    fun warn(message: String, t: Throwable? = null) = write("WARN", message, t)
    fun error(message: String, t: Throwable? = null) = write("ERROR", message, t)

    private fun write(level: String, message: String, t: Throwable?) {
        val line = buildString {
            append('[')
            append(LocalDateTime.now().format(fmt))
            append("] [")
            append(level)
            append("] [SaltAudit] ")
            append(message)
            if (t != null) {
                append('\n')
                append(t.stackTraceToString())
            }
            append('\n')
        }
        val target = logFile ?: return
        synchronized(lock) {
            runCatching {
                if (Files.exists(target) && Files.size(target) > 4L * 1024 * 1024) {
                    val rotated = target.resolveSibling("salt-audit.log.old")
                    Files.deleteIfExists(rotated)
                    Files.move(target, rotated)
                }
                Files.writeString(
                    target,
                    line,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND
                )
            }
        }
    }
}
