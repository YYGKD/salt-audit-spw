package com.saltaudit.spw.audit.audio

import com.saltaudit.spw.audit.model.LosslessVerdict
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class FftSpectrumAnalyzerTest {

    private lateinit var tempDir: Path

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("saltaudit-fft-test")
    }

    @After
    fun tearDown() {
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun `44_1kHz broadband up to 21_5kHz classifies as TRUE_LOSSLESS`() {
        val wav = tempDir.resolve("true_lossless_44k.wav")
        writeMultiToneWav(
            target = wav,
            sampleRate = 44100,
            bitsPerSample = 16,
            channels = 2,
            durationSec = 6.0,
            minFreqHz = 400.0,
            maxFreqHz = 21500.0,
            stepHz = 115.0
        )

        val decoded = PureJvmAudioFallback.samplePcmFile(wav, samplePoints = 3, segmentSeconds = 2.0)
        assertNotNull("WAV decoding via PureJvmAudioFallback should succeed", decoded)
        val (verdict, profile) = FftSpectrumAnalyzer.analyze(
            sampleRate = decoded!!.sampleRate,
            segments = decoded.segments,
            format = "WAV",
            isLosslessContainer = true
        )

        assertEquals(LosslessVerdict.TRUE_LOSSLESS, verdict)
        assertTrue("Expected cutoff >= 20200 Hz, got ${profile.cutoffHz}", profile.cutoffHz >= 20200)
        assertEquals(96, profile.binsDb.size)
        assertTrue("20-22kHz band should have real energy, got ${profile.band20To22Db}", profile.band20To22Db > -70f)
    }

    @Test
    fun `44_1kHz hard brickwall at 15_8kHz classifies as LIKELY_FAKE_LOSSLESS`() {
        val wav = tempDir.resolve("fake_128k_44k.wav")
        writeMultiToneWav(
            target = wav,
            sampleRate = 44100,
            bitsPerSample = 16,
            channels = 2,
            durationSec = 6.0,
            minFreqHz = 400.0,
            maxFreqHz = 15800.0,
            stepHz = 115.0
        )

        val decoded = PureJvmAudioFallback.samplePcmFile(wav, samplePoints = 3, segmentSeconds = 2.0)
        assertNotNull(decoded)
        val (verdict, profile) = FftSpectrumAnalyzer.analyze(
            sampleRate = decoded!!.sampleRate,
            segments = decoded.segments,
            format = "FLAC",
            isLosslessContainer = true
        )

        assertEquals("Unexpected verdict with profile=$profile", LosslessVerdict.LIKELY_FAKE_LOSSLESS, verdict)
        assertTrue("Expected cutoff near 15800 Hz, got ${profile.cutoffHz}", profile.cutoffHz in 15000..16800)
        assertTrue("18-20kHz band should be near noise floor, got ${profile.band18To20Db}", profile.band18To20Db < -85f)
    }

    @Test
    fun `96kHz broadband up to 35kHz classifies as TRUE_HIRES`() {
        val wav = tempDir.resolve("true_hires_96k.wav")
        writeMultiToneWav(
            target = wav,
            sampleRate = 96000,
            bitsPerSample = 24,
            channels = 2,
            durationSec = 5.0,
            minFreqHz = 500.0,
            maxFreqHz = 35000.0,
            stepHz = 190.0
        )

        val decoded = PureJvmAudioFallback.samplePcmFile(wav, samplePoints = 3, segmentSeconds = 1.5)
        assertNotNull(decoded)
        assertEquals(24, decoded!!.bitsPerSample)
        val (verdict, profile) = FftSpectrumAnalyzer.analyze(
            sampleRate = decoded.sampleRate,
            segments = decoded.segments,
            format = "WAV",
            isLosslessContainer = true
        )

        assertEquals(LosslessVerdict.TRUE_HIRES, verdict)
        assertTrue("Above 22kHz energy should be strong, got ${profile.above22Db}", profile.above22Db > -75f)
    }

    @Test
    fun `96kHz CD upsampled cutoff at 21kHz classifies as SUSPECT_TRANSCODE`() {
        val wav = tempDir.resolve("upsampled_96k.wav")
        writeMultiToneWav(
            target = wav,
            sampleRate = 96000,
            bitsPerSample = 24,
            channels = 1,
            durationSec = 5.0,
            minFreqHz = 500.0,
            maxFreqHz = 21000.0,
            stepHz = 140.0
        )

        val decoded = PureJvmAudioFallback.samplePcmFile(wav, samplePoints = 2, segmentSeconds = 1.5)
        assertNotNull(decoded)
        val (verdict, profile) = FftSpectrumAnalyzer.analyze(
            sampleRate = decoded!!.sampleRate,
            segments = decoded.segments,
            format = "FLAC",
            isLosslessContainer = true
        )

        assertEquals("Unexpected verdict with profile=$profile", LosslessVerdict.SUSPECT_TRANSCODE, verdict)
    }

    @Test
    fun `lossy container classifies as LOSSY_SOURCE`() {
        val (verdict, profile) = FftSpectrumAnalyzer.analyze(
            sampleRate = 44100,
            segments = listOf(FloatArray(8192) { i -> 0.5f * sin(2.0 * PI * 1000.0 * i / 44100.0).toFloat() }),
            format = "MP3",
            isLosslessContainer = false
        )
        assertEquals(LosslessVerdict.LOSSY_SOURCE, verdict)
        assertEquals(96, profile.binsDb.size)
    }

    @Test
    fun `PureJvmAudioFallback parses FLAC STREAMINFO and computes partial SHA256`() {
        val flac = tempDir.resolve("header.flac")
        // Build minimal 42-byte FLAC header: "fLaC" + last-metadata-block STREAMINFO(34)
        // 96000 Hz (20 bits), 2 channels -> 1 (3 bits), 24-bit -> 23 (5 bits), 960000 samples (36 bits)
        val packed = (96000L shl 44) or
            (1L shl 41) or
            (23L shl 36) or
            960000L
        val flacBytes = ByteBuffer.allocate(42 + 1024).order(ByteOrder.BIG_ENDIAN).apply {
            put('f'.code.toByte())
            put('L'.code.toByte())
            put('a'.code.toByte())
            put('C'.code.toByte())
            putInt((0x80 shl 24) or 34) // last block, type=0 (STREAMINFO), len=34
            putShort(4096)
            putShort(4096)
            put(0); put(0); put(0)
            put(0); put(0); put(0)
            putLong(packed)
            position(42)
        }.array()
        Files.write(flac, flacBytes)

        val info = PureJvmAudioFallback.inspectContainer(flac)
        assertEquals("FLAC", info.format)
        assertTrue(info.isLosslessContainer)
        assertEquals(96000, info.sampleRate)
        assertEquals(2, info.channels)
        assertEquals(24, info.bitsPerSample)
        assertEquals(10_000L, info.durationMs)

        // Partial file hash test on >256KB files
        val largeA = tempDir.resolve("large_a.bin")
        val largeB = tempDir.resolve("large_b.bin")
        val data = ByteArray(300 * 1024) { (it * 31).toByte() }
        Files.write(largeA, data)
        val modified = data.copyOf()
        modified[150 * 1024] = (modified[150 * 1024].toInt() xor 0x55).toByte()
        Files.write(largeB, modified)

        val hashA1 = PureJvmAudioFallback.computePartialFileHash(largeA)
        val hashA2 = PureJvmAudioFallback.computePartialFileHash(largeA)
        val hashB = PureJvmAudioFallback.computePartialFileHash(largeB)
        assertEquals(64, hashA1.length)
        assertEquals(hashA1, hashA2)
        assertNotEquals(hashA1, hashB)
    }

    private fun writeMultiToneWav(
        target: Path,
        sampleRate: Int,
        bitsPerSample: Int,
        channels: Int,
        durationSec: Double,
        minFreqHz: Double,
        maxFreqHz: Double,
        stepHz: Double
    ) {
        val totalFrames = (sampleRate * durationSec).toInt()
        val freqs = ArrayList<Double>()
        var f = minFreqHz
        while (f <= maxFreqHz) {
            freqs.add(f)
            f += stepHz
        }
        // Use Schroeder phases (quadratic in k) to minimize crest factor and avoid periodic impulse clipping.
        val phases = DoubleArray(freqs.size) { idx ->
            (PI * idx.toDouble() * idx.toDouble() / freqs.size.toDouble().coerceAtLeast(1.0)) % (2.0 * PI)
        }
        val normScale = 0.5 / kotlin.math.sqrt(freqs.size.toDouble().coerceAtLeast(1.0))

        val bytesPerSample = bitsPerSample / 8
        val dataBytes = totalFrames * channels * bytesPerSample
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put('R'.code.toByte()); put('I'.code.toByte()); put('F'.code.toByte()); put('F'.code.toByte())
            putInt(36 + dataBytes)
            put('W'.code.toByte()); put('A'.code.toByte()); put('V'.code.toByte()); put('E'.code.toByte())
            put('f'.code.toByte()); put('m'.code.toByte()); put('t'.code.toByte()); put(' '.code.toByte())
            putInt(16)
            putShort(1) // PCM
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(sampleRate * channels * bytesPerSample)
            putShort((channels * bytesPerSample).toShort())
            putShort(bitsPerSample.toShort())
            put('d'.code.toByte()); put('a'.code.toByte()); put('t'.code.toByte()); put('a'.code.toByte())
            putInt(dataBytes)
        }.array()

        BufferedOutputStream(Files.newOutputStream(target), 65536).use { out ->
            out.write(header)
            val twoPiOverSr = 2.0 * PI / sampleRate.toDouble()
            for (n in 0 until totalFrames) {
                var sum = 0.0
                for (k in freqs.indices) {
                    sum += sin(twoPiOverSr * freqs[k] * n + phases[k])
                }
                val sample = (sum * normScale).coerceIn(-0.98, 0.98)
                for (ch in 0 until channels) {
                    if (bitsPerSample == 16) {
                        val s16 = (sample * 32767.0).toInt().coerceIn(-32768, 32767)
                        out.write(s16 and 0xFF)
                        out.write((s16 ushr 8) and 0xFF)
                    } else if (bitsPerSample == 24) {
                        val s24 = (sample * 8388607.0).toInt().coerceIn(-8388608, 8388607)
                        out.write(s24 and 0xFF)
                        out.write((s24 ushr 8) and 0xFF)
                        out.write((s24 ushr 16) and 0xFF)
                    }
                }
            }
        }
        assertTrue(abs(Files.size(target) - (44L + dataBytes)) == 0L)
    }
}
