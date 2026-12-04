package com.saltaudit.spw.audit.audio

import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Path

/**
 * Resolves SPW track paths across local Windows/Linux paths, `file:///C:/...` URIs,
 * and SMB/NAS UNC URIs such as `file://192.0.2.10/nas/Music/Song.flac`.
 */
object AudioPathResolver {

    fun toLocalPath(rawPath: String): Path? {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty()) return null

        val normalized = normalizePathString(trimmed)
        return runCatching { Path.of(normalized) }.getOrNull()
    }

    fun normalizePathString(rawPath: String): String {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty()) return trimmed

        if (trimmed.startsWith("file://", ignoreCase = true)) {
            val rest = trimmed.substring(7)
            val isWindows = System.getProperty("os.name").lowercase().contains("win")

            // Case 1: file:///C:/Music/... or file:///home/user/...
            if (rest.startsWith("/")) {
                val decoded = decodePercentSafe(rest)
                return if (isWindows && decoded.length >= 3 && decoded[0] == '/' && decoded[2] == ':') {
                    decoded.substring(1).replace('/', '\\')
                } else if (isWindows) {
                    decoded.replace('/', '\\')
                } else {
                    decoded
                }
            }

            // Case 2: file://192.0.2.10/nas/Music/... -> Windows UNC \\192.0.2.10\nas\Music\...
            // or file://C:/Music/... (non-standard 2-slash drive URI)
            val decoded = decodePercentSafe(rest)
            if (isWindows) {
                if (decoded.length >= 2 && decoded[1] == ':') {
                    return decoded.replace('/', '\\')
                }
                return "\\\\" + decoded.replace('/', '\\')
            }
            return "/" + decoded
        }

        if (trimmed.startsWith("file:/", ignoreCase = true)) {
            val viaUri = runCatching { Path.of(URI(trimmed)).toString() }.getOrNull()
            if (viaUri != null) return viaUri
            val rest = decodePercentSafe(trimmed.substring(5))
            val isWindows = System.getProperty("os.name").lowercase().contains("win")
            return if (isWindows && rest.length >= 3 && rest[0] == '/' && rest[2] == ':') {
                rest.substring(1).replace('/', '\\')
            } else {
                rest
            }
        }

        return trimmed
    }

    /**
     * Decodes valid `%XX` URL escape sequences while preserving literal `%` signs (e.g. "100% Love.flac")
     * and raw spaces/Chinese/brackets that SPW stores unencoded in `file://` VRIs.
     */
    private fun decodePercentSafe(input: String): String {
        if ('%' !in input) return input
        val sb = StringBuilder(input.length)
        var i = 0
        while (i < input.length) {
            val ch = input[i]
            if (ch == '%' && i + 2 < input.length &&
                isHex(input[i + 1]) && isHex(input[i + 2])
            ) {
                // Collect consecutive %XX triplets so multi-byte UTF-8 sequences decode intact
                val start = i
                while (i + 2 < input.length && input[i] == '%' &&
                    isHex(input[i + 1]) && isHex(input[i + 2])
                ) {
                    i += 3
                }
                val chunk = input.substring(start, i)
                val decoded = runCatching { URLDecoder.decode(chunk, StandardCharsets.UTF_8) }.getOrDefault(chunk)
                sb.append(decoded)
            } else {
                sb.append(ch)
                i++
            }
        }
        return sb.toString()
    }

    private fun isHex(c: Char): Boolean =
        c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'
}
