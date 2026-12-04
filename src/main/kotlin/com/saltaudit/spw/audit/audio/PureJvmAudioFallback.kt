package com.saltaudit.spw.audit.audio

import com.saltaudit.spw.audit.PluginLog
import java.io.EOFException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioInputStream
import javax.sound.sampled.AudioSystem

/**
 * Pure JVM audio inspection, PCM WAV/AIFF sampling fallback, and low-I/O partial SHA-256 hashing.
 * Used when BASS is unavailable (e.g., headless unit tests or non-Windows environments).
 */
object PureJvmAudioFallback {

    private const val HASH_CHUNK_BYTES = 64 * 1024
    private const val MAX_FRAMES_PER_SEGMENT = 192000 * 3

    private val LOSSLESS_FORMATS = setOf("FLAC", "ALAC", "WAV", "AIFF", "AIF", "APE", "WV", "TTA", "DSF", "DFF", "PCM")
    private val LOSSY_FORMATS = setOf("MP3", "OGG", "OPUS", "AAC", "M4A", "WMA", "MPC")

    data class ContainerInfo(
        val format: String,
        val isLosslessContainer: Boolean,
        val sampleRate: Int = 0,
        val channels: Int = 0,
        val bitsPerSample: Int = 0,
        val bitrateKbps: Int = 0,
        val durationMs: Long = 0L
    )

    fun isLosslessFormat(format: String): Boolean {
        val norm = format.trim().uppercase()
        return norm in LOSSLESS_FORMATS
    }

    /**
     * Identifies container format by magic bytes + extension and extracts header metadata for
     * FLAC (`STREAMINFO`) and WAV/AIFF when available.
     */
    fun inspectContainer(path: Path): ContainerInfo {
        if (!Files.isRegularFile(path)) {
            return ContainerInfo(format = "UNKNOWN", isLosslessContainer = false)
        }
        val ext = path.fileName?.toString()?.substringAfterLast('.', "")?.uppercase().orEmpty()
        val fileSize = runCatching { Files.size(path) }.getOrDefault(0L)

        val header = readHeaderBytes(path, 4096)
        if (header.size >= 4) {
            // Handle FLAC (optionally preceded by ID3v2 tag)
            val flacOffset = findFlacMagicOffset(path, header)
            if (flacOffset >= 0L) {
                val streamInfo = parseFlacStreamInfo(path, flacOffset, fileSize)
                if (streamInfo != null) return streamInfo
                return ContainerInfo(format = "FLAC", isLosslessContainer = true)
            }

            // RIFF....WAVE
            if (header.size >= 12 &&
                header[0] == 'R'.code.toByte() && header[1] == 'I'.code.toByte() &&
                header[2] == 'F'.code.toByte() && header[3] == 'F'.code.toByte() &&
                header[8] == 'W'.code.toByte() && header[9] == 'A'.code.toByte() &&
                header[10] == 'V'.code.toByte() && header[11] == 'E'.code.toByte()
            ) {
                return inspectJavaSoundHeader(path, "WAV", fileSize)
                    ?: ContainerInfo(format = "WAV", isLosslessContainer = true)
            }

            // FORM....AIFF / AIFC
            if (header.size >= 12 &&
                header[0] == 'F'.code.toByte() && header[1] == 'O'.code.toByte() &&
                header[2] == 'R'.code.toByte() && header[3] == 'M'.code.toByte() &&
                header[8] == 'A'.code.toByte() && header[9] == 'I'.code.toByte() &&
                header[10] == 'F'.code.toByte()
            ) {
                return inspectJavaSoundHeader(path, "AIFF", fileSize)
                    ?: ContainerInfo(format = "AIFF", isLosslessContainer = true)
            }

            // OggS -> Opus vs Vorbis
            if (header[0] == 'O'.code.toByte() && header[1] == 'g'.code.toByte() &&
                header[2] == 'g'.code.toByte() && header[3] == 'S'.code.toByte()
            ) {
                val asText = String(header, Charsets.ISO_8859_1)
                val fmt = if (asText.contains("OpusHead")) "OPUS" else "OGG"
                return ContainerInfo(format = fmt, isLosslessContainer = false)
            }

            // Monkey's Audio APE ("MAC ")
            if (header[0] == 'M'.code.toByte() && header[1] == 'A'.code.toByte() &&
                header[2] == 'C'.code.toByte() && header[3] == ' '.code.toByte()
            ) {
                return ContainerInfo(format = "APE", isLosslessContainer = true)
            }

            // DSD ("DSD " or "FRM8....DSD ")
            if (header[0] == 'D'.code.toByte() && header[1] == 'S'.code.toByte() &&
                header[2] == 'D'.code.toByte() && header[3] == ' '.code.toByte()
            ) {
                return ContainerInfo(format = "DSF", isLosslessContainer = true)
            }
            if (header.size >= 12 &&
                header[0] == 'F'.code.toByte() && header[1] == 'R'.code.toByte() &&
                header[2] == 'M'.code.toByte() && header[3] == '8'.code.toByte() &&
                header[8] == 'D'.code.toByte() && header[9] == 'S'.code.toByte() &&
                header[10] == 'D'.code.toByte() && header[11] == ' '.code.toByte()
            ) {
                return ContainerInfo(format = "DFF", isLosslessContainer = true)
            }

            // MP4 / M4A / ALAC ("ftyp" at offset 4)
            if (header.size >= 12 &&
                header[4] == 'f'.code.toByte() && header[5] == 't'.code.toByte() &&
                header[6] == 'y'.code.toByte() && header[7] == 'p'.code.toByte()
            ) {
                val headStr = String(header, Charsets.ISO_8859_1)
                val isAlac = headStr.contains("alac")
                return ContainerInfo(
                    format = if (isAlac) "ALAC" else "M4A",
                    isLosslessContainer = isAlac
                )
            }

            // ID3 or MPEG sync -> MP3 (unless .aac ADTS)
            val b0 = header[0].toInt() and 0xFF
            val b1 = header[1].toInt() and 0xFF
            if (header[0] == 'I'.code.toByte() && header[1] == 'D'.code.toByte() && header[2] == '3'.code.toByte()) {
                val fmt = if (ext == "AAC") "AAC" else "MP3"
                return ContainerInfo(format = fmt, isLosslessContainer = false)
            }
            if (b0 == 0xFF && (b1 and 0xE0) == 0xE0) {
                val fmt = if (ext == "AAC") "AAC" else "MP3"
                return ContainerInfo(format = fmt, isLosslessContainer = false)
            }
        }

        val fallbackFormat = ext.ifBlank { "AUDIO" }
        val lossless = when (fallbackFormat) {
            in LOSSLESS_FORMATS -> true
            in LOSSY_FORMATS -> false
            else -> false
        }
        return ContainerInfo(format = fallbackFormat, isLosslessContainer = lossless)
    }

    /**
     * Reads normalized mono float segments from WAV/AIFF via `javax.sound.sampled.AudioSystem`
     * in a single forward pass with bounded memory usage.
     */
    fun samplePcmFile(
        path: Path,
        samplePoints: Int = 3,
        segmentSeconds: Double = 2.0
    ): BassDecodeBridge.DecodedAudioSamples? {
        if (!Files.isRegularFile(path)) return null
        val points = samplePoints.coerceIn(1, 5)
        val segSec = segmentSeconds.coerceIn(0.5, 5.0)

        return runCatching {
            AudioSystem.getAudioInputStream(path.toFile()).use { ais ->
                val fmt = ais.format
                val sampleRate = fmt.sampleRate.toInt()
                val channels = fmt.channels
                val bits = fmt.sampleSizeInBits
                val frameSize = fmt.frameSize
                if (sampleRate <= 0 || channels <= 0 || bits <= 0 || frameSize <= 0) {
                    return@use null
                }

                val encoding = fmt.encoding
                val supportedEncoding = encoding == AudioFormat.Encoding.PCM_SIGNED ||
                    encoding == AudioFormat.Encoding.PCM_UNSIGNED ||
                    encoding == AudioFormat.Encoding.PCM_FLOAT
                if (!supportedEncoding) return@use null

                val totalFrames = ais.frameLength
                val targetFramesPerSegment = (sampleRate * segSec).toInt().coerceIn(4096, MAX_FRAMES_PER_SEGMENT)
                val totalSeconds = if (totalFrames > 0) totalFrames.toDouble() / sampleRate.toDouble() else 0.0

                val startFrames: List<Long> = if (totalFrames <= 0L || totalSeconds <= segSec * 1.25) {
                    listOf(0L)
                } else {
                    (1..points).map { idx ->
                        val frac = idx.toDouble() / (points + 1).toDouble()
                        val maxStartFrame = (totalFrames - targetFramesPerSegment).coerceAtLeast(0L)
                        (totalFrames * frac).toLong().coerceIn(0L, maxStartFrame)
                    }.distinct().sorted()
                }

                val segments = ArrayList<FloatArray>(startFrames.size)
                var currentFrame = 0L

                for (targetFrame in startFrames) {
                    if (targetFrame > currentFrame) {
                        val bytesToSkip = (targetFrame - currentFrame) * frameSize.toLong()
                        val skipped = skipFully(ais, bytesToSkip)
                        currentFrame += skipped / frameSize
                    }
                    val seg = readPcmSegment(ais, fmt, targetFramesPerSegment)
                    if (seg.isNotEmpty()) {
                        segments.add(seg)
                        currentFrame += seg.size
                    }
                }

                if (segments.isEmpty()) return@use null
                val fileSize = runCatching { Files.size(path) }.getOrDefault(0L)
                val bitrateKbps = if (totalSeconds > 0.1 && fileSize > 0L) {
                    ((fileSize * 8.0) / totalSeconds / 1000.0).toInt()
                } else {
                    (sampleRate * channels * bits) / 1000
                }
                val ext = path.fileName?.toString()?.substringAfterLast('.', "")?.uppercase().orEmpty()
                val formatName = if (ext == "AIFF" || ext == "AIF") "AIFF" else "WAV"

                BassDecodeBridge.DecodedAudioSamples(
                    format = formatName,
                    sampleRate = sampleRate,
                    channels = channels,
                    bitsPerSample = bits,
                    bitrateKbps = bitrateKbps,
                    segments = segments
                )
            }
        }.onFailure { err ->
            PluginLog.warn("PureJvmAudioFallback failed to decode PCM for $path", err)
        }.getOrNull()
    }

    /**
     * Computes a fast partial SHA-256 fingerprint over fileSize + first 64KB + middle 64KB + last 64KB.
     * Avoids reading full 100MB+ lossless files while reliably matching exact duplicate files.
     */
    fun computePartialFileHash(path: Path): String {
        if (!Files.isRegularFile(path)) return ""
        return runCatching {
            FileChannel.open(path, StandardOpenOption.READ).use { ch ->
                val size = ch.size()
                val digest = MessageDigest.getInstance("SHA-256")
                val sizeBytes = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(size).array()
                digest.update(sizeBytes)

                val buf = ByteBuffer.allocate(HASH_CHUNK_BYTES)
                if (size <= HASH_CHUNK_BYTES * 3L) {
                    var pos = 0L
                    while (pos < size) {
                        buf.clear()
                        val read = ch.read(buf, pos)
                        if (read <= 0) break
                        buf.flip()
                        digest.update(buf)
                        pos += read
                    }
                } else {
                    val offsets = longArrayOf(
                        0L,
                        (size - HASH_CHUNK_BYTES) / 2L,
                        size - HASH_CHUNK_BYTES
                    )
                    for (offset in offsets) {
                        var remaining = HASH_CHUNK_BYTES
                        var cursor = offset
                        while (remaining > 0) {
                            buf.clear()
                            if (remaining < buf.capacity()) {
                                buf.limit(remaining)
                            }
                            val read = ch.read(buf, cursor)
                            if (read <= 0) break
                            buf.flip()
                            digest.update(buf)
                            cursor += read
                            remaining -= read
                        }
                    }
                }

                digest.digest().joinToString("") { "%02x".format(it) }
            }
        }.getOrDefault("")
    }

    private fun readHeaderBytes(path: Path, maxBytes: Int): ByteArray {
        return runCatching {
            Files.newInputStream(path).use { input ->
                val buf = ByteArray(maxBytes)
                var total = 0
                while (total < maxBytes) {
                    val read = input.read(buf, total, maxBytes - total)
                    if (read <= 0) break
                    total += read
                }
                if (total == maxBytes) buf else buf.copyOf(total)
            }
        }.getOrDefault(ByteArray(0))
    }

    private fun findFlacMagicOffset(path: Path, header: ByteArray): Long {
        if (header.size >= 4 &&
            header[0] == 'f'.code.toByte() && header[1] == 'L'.code.toByte() &&
            header[2] == 'a'.code.toByte() && header[3] == 'C'.code.toByte()
        ) {
            return 0L
        }
        if (header.size >= 10 &&
            header[0] == 'I'.code.toByte() && header[1] == 'D'.code.toByte() &&
            header[2] == '3'.code.toByte()
        ) {
            val tagSize = ((header[6].toInt() and 0x7F) shl 21) or
                ((header[7].toInt() and 0x7F) shl 14) or
                ((header[8].toInt() and 0x7F) shl 7) or
                (header[9].toInt() and 0x7F)
            val candidateOffset = 10L + tagSize.toLong()
            val probe = ByteArray(4)
            val matched = runCatching {
                FileChannel.open(path, StandardOpenOption.READ).use { ch ->
                    val bb = ByteBuffer.wrap(probe)
                    ch.read(bb, candidateOffset) == 4 &&
                        probe[0] == 'f'.code.toByte() && probe[1] == 'L'.code.toByte() &&
                        probe[2] == 'a'.code.toByte() && probe[3] == 'C'.code.toByte()
                }
            }.getOrDefault(false)
            if (matched) return candidateOffset
        }
        return -1L
    }

    private fun parseFlacStreamInfo(path: Path, flacOffset: Long, fileSize: Long): ContainerInfo? {
        return runCatching {
            FileChannel.open(path, StandardOpenOption.READ).use { ch ->
                // 4 bytes "fLaC" + 4 bytes metadata block header + 34 bytes STREAMINFO
                val buf = ByteBuffer.allocate(42).order(ByteOrder.BIG_ENDIAN)
                var pos = flacOffset
                while (buf.hasRemaining()) {
                    val read = ch.read(buf, pos)
                    if (read <= 0) break
                    pos += read
                }
                if (buf.position() < 42) return@use null
                buf.flip()
                buf.position(4) // skip "fLaC"
                val blockHeader = buf.int
                val blockType = (blockHeader ushr 24) and 0x7F
                val blockLen = blockHeader and 0x00FFFFFF
                if (blockType != 0 || blockLen < 34) return@use null

                // Skip minBlockSize(2), maxBlockSize(2), minFrameSize(3), maxFrameSize(3) = 10 bytes
                buf.position(buf.position() + 10)
                val packed = buf.long
                val sampleRate = ((packed ushr 44) and 0xFFFFFL).toInt()
                val channels = (((packed ushr 41) and 0x7L) + 1L).toInt()
                val bitsPerSample = (((packed ushr 36) and 0x1FL) + 1L).toInt()
                val totalSamples = packed and 0xFFFFFFFFFL

                val durationMs = if (sampleRate > 0 && totalSamples > 0L) {
                    (totalSamples * 1000L) / sampleRate.toLong()
                } else {
                    0L
                }
                val bitrateKbps = if (durationMs > 100L && fileSize > 0L) {
                    ((fileSize * 8.0) / (durationMs / 1000.0) / 1000.0).toInt()
                } else {
                    0
                }
                ContainerInfo(
                    format = "FLAC",
                    isLosslessContainer = true,
                    sampleRate = sampleRate,
                    channels = channels,
                    bitsPerSample = bitsPerSample,
                    bitrateKbps = bitrateKbps,
                    durationMs = durationMs
                )
            }
        }.getOrNull()
    }

    private fun inspectJavaSoundHeader(path: Path, formatName: String, fileSize: Long): ContainerInfo? {
        return runCatching {
            AudioSystem.getAudioFileFormat(path.toFile()).let { fileFormat ->
                val af = fileFormat.format
                val sr = af.sampleRate.toInt().coerceAtLeast(0)
                val ch = af.channels.coerceAtLeast(0)
                val bits = af.sampleSizeInBits.coerceAtLeast(0)
                val frames = fileFormat.frameLength.toLong()
                val durationMs = if (sr > 0 && frames > 0L) (frames * 1000L) / sr else 0L
                val bitrateKbps = if (durationMs > 100L && fileSize > 0L) {
                    ((fileSize * 8.0) / (durationMs / 1000.0) / 1000.0).toInt()
                } else if (sr > 0 && ch > 0 && bits > 0) {
                    (sr * ch * bits) / 1000
                } else {
                    0
                }
                ContainerInfo(
                    format = formatName,
                    isLosslessContainer = true,
                    sampleRate = sr,
                    channels = ch,
                    bitsPerSample = bits,
                    bitrateKbps = bitrateKbps,
                    durationMs = durationMs
                )
            }
        }.getOrNull()
    }

    private fun skipFully(input: InputStream, bytesToSkip: Long): Long {
        var remaining = bytesToSkip
        val scratch = ByteArray(8192)
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                val read = input.read(scratch, 0, minOf(scratch.size.toLong(), remaining).toInt())
                if (read <= 0) break
                remaining -= read
            }
        }
        return bytesToSkip - remaining
    }

    private fun readPcmSegment(
        ais: AudioInputStream,
        fmt: AudioFormat,
        targetFrames: Int
    ): FloatArray {
        val frameSize = fmt.frameSize
        val channels = fmt.channels
        val bits = fmt.sampleSizeInBits
        val bigEndian = fmt.isBigEndian
        val encoding = fmt.encoding

        val chunkFrames = 4096
        val byteBuf = ByteArray(chunkFrames * frameSize)
        val out = FloatArray(targetFrames)
        var framesReadTotal = 0

        while (framesReadTotal < targetFrames) {
            val framesWant = minOf(chunkFrames, targetFrames - framesReadTotal)
            val bytesWant = framesWant * frameSize
            var offset = 0
            while (offset < bytesWant) {
                val n = ais.read(byteBuf, offset, bytesWant - offset)
                if (n <= 0) break
                offset += n
            }
            val actualFrames = offset / frameSize
            if (actualFrames <= 0) break

            val bytesPerSample = frameSize / channels
            val invChannels = 1f / channels.toFloat()

            var f = 0
            while (f < actualFrames) {
                val frameBase = f * frameSize
                var sum = 0f
                var ch = 0
                while (ch < channels) {
                    val sampleOffset = frameBase + ch * bytesPerSample
                    sum += decodeSample(byteBuf, sampleOffset, bits, bigEndian, encoding)
                    ch++
                }
                out[framesReadTotal + f] = sum * invChannels
                f++
            }
            framesReadTotal += actualFrames
            if (offset < bytesWant) break
        }

        return if (framesReadTotal == out.size) out else out.copyOf(framesReadTotal)
    }

    private fun decodeSample(
        buf: ByteArray,
        offset: Int,
        bits: Int,
        bigEndian: Boolean,
        encoding: AudioFormat.Encoding
    ): Float {
        return when {
            encoding == AudioFormat.Encoding.PCM_FLOAT && bits == 32 -> {
                val raw = readInt32(buf, offset, bigEndian)
                Float.fromBits(raw).coerceIn(-1f, 1f)
            }
            encoding == AudioFormat.Encoding.PCM_FLOAT && bits == 64 -> {
                val raw = readInt64(buf, offset, bigEndian)
                Double.fromBits(raw).toFloat().coerceIn(-1f, 1f)
            }
            encoding == AudioFormat.Encoding.PCM_UNSIGNED && bits == 8 -> {
                ((buf[offset].toInt() and 0xFF) - 128) / 128f
            }
            bits == 8 -> {
                buf[offset].toFloat() / 128f
            }
            bits == 16 -> {
                val lo = buf[offset].toInt() and 0xFF
                val hi = buf[offset + 1].toInt() and 0xFF
                val signed = if (bigEndian) {
                    ((lo shl 8) or hi).toShort()
                } else {
                    ((hi shl 8) or lo).toShort()
                }
                signed.toFloat() / 32768f
            }
            bits == 24 -> {
                val b0 = buf[offset].toInt() and 0xFF
                val b1 = buf[offset + 1].toInt() and 0xFF
                val b2 = buf[offset + 2].toInt() and 0xFF
                val raw24 = if (bigEndian) {
                    (b0 shl 16) or (b1 shl 8) or b2
                } else {
                    (b2 shl 16) or (b1 shl 8) or b0
                }
                val signed24 = (raw24 shl 8) shr 8
                signed24.toFloat() / 8388608f
            }
            bits == 32 -> {
                val signed32 = readInt32(buf, offset, bigEndian)
                (signed32.toDouble() / 2147483648.0).toFloat()
            }
            else -> throw EOFException("Unsupported PCM bit depth: $bits")
        }
    }

    private fun readInt32(buf: ByteArray, offset: Int, bigEndian: Boolean): Int {
        val b0 = buf[offset].toInt() and 0xFF
        val b1 = buf[offset + 1].toInt() and 0xFF
        val b2 = buf[offset + 2].toInt() and 0xFF
        val b3 = buf[offset + 3].toInt() and 0xFF
        return if (bigEndian) {
            (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
        } else {
            (b3 shl 24) or (b2 shl 16) or (b1 shl 8) or b0
        }
    }

    private fun readInt64(buf: ByteArray, offset: Int, bigEndian: Boolean): Long {
        var acc = 0L
        if (bigEndian) {
            for (i in 0 until 8) {
                acc = (acc shl 8) or (buf[offset + i].toLong() and 0xFFL)
            }
        } else {
            for (i in 7 downTo 0) {
                acc = (acc shl 8) or (buf[offset + i].toLong() and 0xFFL)
            }
        }
        return acc
    }
}
