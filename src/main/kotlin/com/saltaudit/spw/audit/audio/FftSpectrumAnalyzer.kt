package com.saltaudit.spw.audit.audio

import com.saltaudit.spw.audit.model.LosslessVerdict
import com.saltaudit.spw.audit.model.SpectrumProfile
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Pure Kotlin Radix-2 Cooley-Tukey FFT spectrum analyzer for lossless authenticity auditing.
 *
 * Computes Welch-averaged PSD across sampled mono segments with a 4096-point Hann window and
 * detects brick-wall codec low-pass shelves vs. natural acoustic roll-off vs. true Hi-Res content.
 */
object FftSpectrumAnalyzer {

    const val FFT_SIZE = 4096
    private const val HOP_SIZE = FFT_SIZE / 2
    private const val DISPLAY_BINS = 96
    private const val MIN_POWER = 1e-12
    private const val FLOOR_DB = -120f

    private val hannWindow: DoubleArray = DoubleArray(FFT_SIZE) { n ->
        0.5 * (1.0 - cos(2.0 * PI * n.toDouble() / (FFT_SIZE - 1).toDouble()))
    }
    private val windowCoherentSum: Double = hannWindow.sum()

    private val bitReverseTable: IntArray = IntArray(FFT_SIZE).also { table ->
        val bits = Integer.numberOfTrailingZeros(FFT_SIZE)
        for (i in 0 until FFT_SIZE) {
            table[i] = Integer.reverse(i) ushr (32 - bits)
        }
    }

    private data class ShelfDetection(
        val detected: Boolean,
        val cutoffHz: Int,
        val preShelfDb: Float,
        val postShelfDb: Float,
        val dropDb: Float,
        val slopeDbPerKhz: Float
    )

    /**
     * Analyzes [segments] at [sampleRate] Hz and classifies the track into a [LosslessVerdict]
     * alongside its 96-bin [SpectrumProfile].
     */
    fun analyze(
        sampleRate: Int,
        segments: List<FloatArray>,
        format: String = "FLAC",
        isLosslessContainer: Boolean = PureJvmAudioFallback.isLosslessFormat(format)
    ): Pair<LosslessVerdict, SpectrumProfile> {
        require(sampleRate > 0) { "sampleRate must be positive: $sampleRate" }

        val nyquistHz = sampleRate / 2
        val halfBins = FFT_SIZE / 2 + 1
        val powerSum = DoubleArray(halfBins)
        val silentPowerSum = DoubleArray(halfBins)
        var activeFrames = 0
        var totalFrames = 0

        val real = DoubleArray(FFT_SIZE)
        val imag = DoubleArray(FFT_SIZE)

        for (segment in segments) {
            if (segment.isEmpty()) continue
            var start = 0
            while (start < segment.size) {
                val remaining = segment.size - start
                if (remaining < FFT_SIZE / 2 && totalFrames > 0) break

                var meanSquare = 0.0
                val copyLen = min(remaining, FFT_SIZE)
                for (i in 0 until copyLen) {
                    val s = segment[start + i].toDouble()
                    meanSquare += s * s
                    real[i] = s * hannWindow[i]
                    imag[i] = 0.0
                }
                for (i in copyLen until FFT_SIZE) {
                    real[i] = 0.0
                    imag[i] = 0.0
                }
                meanSquare /= max(copyLen, 1).toDouble()

                fftInPlace(real, imag)

                val isSilentFrame = meanSquare < 2e-8 // ~ -77 dBFS RMS
                val targetSum = if (isSilentFrame) silentPowerSum else powerSum
                if (isSilentFrame) {
                    totalFrames++
                } else {
                    activeFrames++
                    totalFrames++
                }

                // Single-sided amplitude normalization so a full-scale sine wave maps to 0 dBFS.
                val dcMag = kotlin.math.hypot(real[0], imag[0]) / windowCoherentSum
                targetSum[0] += dcMag * dcMag

                val scale = 2.0 / windowCoherentSum
                for (k in 1 until halfBins - 1) {
                    val re = real[k]
                    val im = imag[k]
                    val amp = kotlin.math.hypot(re, im) * scale
                    targetSum[k] += amp * amp
                }
                val nyqIdx = halfBins - 1
                val nyqMag = kotlin.math.hypot(real[nyqIdx], imag[nyqIdx]) / windowCoherentSum
                targetSum[nyqIdx] += nyqMag * nyqMag

                if (start + FFT_SIZE >= segment.size) break
                start += HOP_SIZE
            }
        }

        val averagedPower = DoubleArray(halfBins)
        val denom = when {
            activeFrames > 0 -> {
                for (k in 0 until halfBins) averagedPower[k] = powerSum[k] / activeFrames.toDouble()
                activeFrames
            }
            totalFrames > 0 -> {
                for (k in 0 until halfBins) averagedPower[k] = silentPowerSum[k] / totalFrames.toDouble()
                totalFrames
            }
            else -> 0
        }

        if (denom == 0) {
            val emptyProfile = SpectrumProfile(
                sampleRate = sampleRate,
                nyquistHz = nyquistHz,
                cutoffHz = 0,
                estimatedSourceLabel = "无有效音频样本",
                midBandDb = FLOOR_DB,
                band16To18Db = FLOOR_DB,
                band18To20Db = FLOOR_DB,
                band20To22Db = FLOOR_DB,
                above22Db = FLOOR_DB,
                dropoffSlopeDbPerKhz = 0f,
                confidence = 0f,
                binsDb = List(DISPLAY_BINS) { FLOOR_DB },
                reason = "未采集到有效的音频帧"
            )
            return LosslessVerdict.UNREADABLE to emptyProfile
        }

        val binHz = sampleRate.toDouble() / FFT_SIZE.toDouble()
        val displayBinsDb = buildDisplayBins(averagedPower, binHz, nyquistHz)

        val midBandDb = bandAverageDb(averagedPower, binHz, 1000.0, min(10000.0, nyquistHz.toDouble()))
        val band16To18Db = bandAverageDb(averagedPower, binHz, 16000.0, 18000.0)
        val band18To20Db = bandAverageDb(averagedPower, binHz, 18000.0, 20000.0)
        val band20To22Db = bandAverageDb(averagedPower, binHz, 20000.0, min(22000.0, nyquistHz.toDouble()))
        val above22Db = if (nyquistHz > 22050) {
            bandAverageDb(averagedPower, binHz, 22050.0, min(35000.0, nyquistHz.toDouble()))
        } else {
            FLOOR_DB
        }

        val shelf = detectBrickWallShelf(averagedPower, binHz, nyquistHz, midBandDb)
        val effectiveCutoffHz = if (shelf.detected) {
            shelf.cutoffHz
        } else {
            estimateNaturalCutoffHz(averagedPower, binHz, nyquistHz, midBandDb)
        }
        val slopeDbPerKhz = if (shelf.detected) {
            shelf.slopeDbPerKhz
        } else {
            estimateGentleSlope(averagedPower, binHz, nyquistHz, effectiveCutoffHz)
        }

        val (verdict, sourceLabel, confidence, reason) = classify(
            sampleRate = sampleRate,
            nyquistHz = nyquistHz,
            isLosslessContainer = isLosslessContainer,
            format = format,
            midBandDb = midBandDb,
            band16To18Db = band16To18Db,
            band18To20Db = band18To20Db,
            band20To22Db = band20To22Db,
            above22Db = above22Db,
            shelf = shelf,
            cutoffHz = effectiveCutoffHz
        )

        val profile = SpectrumProfile(
            sampleRate = sampleRate,
            nyquistHz = nyquistHz,
            cutoffHz = effectiveCutoffHz,
            estimatedSourceLabel = sourceLabel,
            midBandDb = midBandDb,
            band16To18Db = band16To18Db,
            band18To20Db = band18To20Db,
            band20To22Db = band20To22Db,
            above22Db = above22Db,
            dropoffSlopeDbPerKhz = slopeDbPerKhz,
            confidence = confidence,
            binsDb = displayBinsDb,
            reason = reason
        )

        return verdict to profile
    }

    private data class ClassificationOutcome(
        val verdict: LosslessVerdict,
        val sourceLabel: String,
        val confidence: Float,
        val reason: String
    )

    private fun classify(
        sampleRate: Int,
        nyquistHz: Int,
        isLosslessContainer: Boolean,
        format: String,
        midBandDb: Float,
        band16To18Db: Float,
        band18To20Db: Float,
        band20To22Db: Float,
        above22Db: Float,
        shelf: ShelfDetection,
        cutoffHz: Int
    ): ClassificationOutcome {
        if (!isLosslessContainer) {
            val label = if (shelf.detected) {
                "$format 有损格式 (截止约 ${cutoffHz / 1000.0} kHz)"
            } else {
                "$format 有损编码"
            }
            return ClassificationOutcome(
                verdict = LosslessVerdict.LOSSY_SOURCE,
                sourceLabel = label,
                confidence = 0.99f,
                reason = "容器为有损编码格式 $format"
            )
        }

        // Guard against false positives on ultra-quiet / silent recordings.
        if (midBandDb < -72f) {
            return ClassificationOutcome(
                verdict = LosslessVerdict.TRUE_LOSSLESS,
                sourceLabel = "极低电平录音 (保留判定为无损)",
                confidence = 0.35f,
                reason = "中频电平过低 (${midBandDb.roundToInt()} dBFS)，避免对安静曲目误报"
            )
        }

        // Hi-Res container check (sampleRate > 48kHz, Nyquist > 24kHz)
        if (sampleRate > 48000) {
            val hasTrueAbove22Energy = above22Db > -82f && (midBandDb - above22Db) < 42f
            val hasUpsampleShelf = shelf.detected && shelf.cutoffHz in 19500..23500 &&
                above22Db < band18To20Db - 20f

            if (hasUpsampleShelf || (!hasTrueAbove22Energy && band18To20Db > -70f && above22Db < band18To20Db - 24f)) {
                val cutoffDisp = if (shelf.detected) shelf.cutoffHz else cutoffHz
                return ClassificationOutcome(
                    verdict = LosslessVerdict.SUSPECT_TRANSCODE,
                    sourceLabel = "疑似 44.1kHz CD 升频至 Hi-Res",
                    confidence = if (shelf.detected) 0.90f else 0.78f,
                    reason = "采样率 ${sampleRate}Hz，但约 ${cutoffDisp}Hz 处存在硬截止且 22kHz 以上能量跌落 (${above22Db.roundToInt()} dBFS)"
                )
            }

            if (shelf.detected && shelf.cutoffHz < 19500) {
                val severe = shelf.cutoffHz <= 17200
                return ClassificationOutcome(
                    verdict = if (severe) LosslessVerdict.LIKELY_FAKE_LOSSLESS else LosslessVerdict.SUSPECT_TRANSCODE,
                    sourceLabel = if (severe) "疑似 MP3 128k / 低码率升频至 Hi-Res" else "疑似有损音源升频至 Hi-Res",
                    confidence = 0.92f,
                    reason = "Hi-Res 容器中检测到约 ${shelf.cutoffHz}Hz 的砖墙式低通截止 (落差 ${shelf.dropDb.roundToInt()} dB)"
                )
            }

            if (hasTrueAbove22Energy) {
                return ClassificationOutcome(
                    verdict = LosslessVerdict.TRUE_HIRES,
                    sourceLabel = "真 Hi-Res 无损 (${sampleRate / 1000.0}kHz)",
                    confidence = 0.95f,
                    reason = "22kHz 以上高频能量充沛 (${above22Db.roundToInt()} dBFS)，频谱自然延伸至超高频"
                )
            }

            // Quiet upper harmonics in Hi-Res container without a sharp brick-wall shelf -> treat as true lossless CD-grade master in Hi-Res wrapper
            return ClassificationOutcome(
                verdict = LosslessVerdict.TRUE_LOSSLESS,
                sourceLabel = "自然高频滚降无损 (未见升频砖墙)",
                confidence = 0.70f,
                reason = "未发现明显砖墙截断，22kHz 以上天然能量较弱 (${above22Db.roundToInt()} dBFS)"
            )
        }

        // Standard CD / 44.1kHz - 48kHz container checks
        if (sampleRate < 44100) {
            return ClassificationOutcome(
                verdict = LosslessVerdict.SUSPECT_TRANSCODE,
                sourceLabel = "低采样率无损 (${sampleRate}Hz)",
                confidence = 0.80f,
                reason = "采样率低于标准 CD 44.1kHz ($sampleRate Hz)"
            )
        }

        if (shelf.detected) {
            val fc = shelf.cutoffHz
            if (fc <= 17200) {
                val conf = (0.85f + ((shelf.dropDb - 20f) / 60f).coerceIn(0f, 0.13f)).coerceAtMost(0.98f)
                return ClassificationOutcome(
                    verdict = LosslessVerdict.LIKELY_FAKE_LOSSLESS,
                    sourceLabel = "疑似 MP3 128k / 低码率转无损",
                    confidence = conf,
                    reason = "频谱在 ${fc}Hz 处存在陡峭砖墙截断 (落差 ${shelf.dropDb.roundToInt()} dB，斜率 ${shelf.slopeDbPerKhz.roundToInt()} dB/kHz)"
                )
            }
            if (fc <= 19300) {
                val verySharpLow = fc <= 18200 && shelf.dropDb >= 28f && shelf.slopeDbPerKhz >= 18f
                val conf = (0.76f + ((shelf.dropDb - 20f) / 70f).coerceIn(0f, 0.18f)).coerceAtMost(0.94f)
                return ClassificationOutcome(
                    verdict = if (verySharpLow) LosslessVerdict.LIKELY_FAKE_LOSSLESS else LosslessVerdict.SUSPECT_TRANSCODE,
                    sourceLabel = "疑似 MP3 192k–256k / AAC 转无损",
                    confidence = conf,
                    reason = "频谱在 ${fc}Hz 处存在疑似编码器截止台阶 (落差 ${shelf.dropDb.roundToInt()} dB，斜率 ${shelf.slopeDbPerKhz.roundToInt()} dB/kHz)"
                )
            }
            if (fc in 19301..20150 && shelf.dropDb >= 32f && shelf.slopeDbPerKhz >= 22f) {
                return ClassificationOutcome(
                    verdict = LosslessVerdict.SUSPECT_TRANSCODE,
                    sourceLabel = "疑似 MP3 320k / 高码率转无损",
                    confidence = 0.68f,
                    reason = "频谱在 ${fc}Hz 处存在较陡截断 (落差 ${shelf.dropDb.roundToInt()} dB)，接近高码率 MP3 低通特征"
                )
            }
        }

        // Fallback band-level sanity check for high-contrast brickwalls not caught above
        if (band16To18Db < midBandDb - 42f && band18To20Db < -90f && band20To22Db < -95f && midBandDb > -45f) {
            return ClassificationOutcome(
                verdict = LosslessVerdict.SUSPECT_TRANSCODE,
                sourceLabel = "疑似早期低通录音或低码率转码",
                confidence = 0.62f,
                reason = "16kHz 以上高频能量骤降至本底 (${band16To18Db.roundToInt()} dBFS)"
            )
        }

        val reachLabel = if (cutoffHz >= 20200 || band20To22Db > -78f) {
            "全频带真无损 (高频延伸至 ${(cutoffHz / 1000.0).let { "%.1f".format(it) }} kHz)"
        } else {
            "自然高频滚降真无损 (无硬切痕迹)"
        }
        return ClassificationOutcome(
            verdict = LosslessVerdict.TRUE_LOSSLESS,
            sourceLabel = reachLabel,
            confidence = if (cutoffHz >= 20200) 0.94f else 0.78f,
            reason = "频谱过渡自然，未检测到有损编码器砖墙低通特征"
        )
    }

    /**
     * Scans 250 Hz sub-bands from 14 kHz up to Nyquist to detect a steep codec brick-wall low-pass shelf
     * where energy stays flat near the digital floor all the way to Nyquist.
     */
    private fun detectBrickWallShelf(
        psd: DoubleArray,
        binHz: Double,
        nyquistHz: Int,
        midBandDb: Float
    ): ShelfDetection {
        if (nyquistHz < 16500) {
            return ShelfDetection(false, nyquistHz, midBandDb, midBandDb, 0f, 0f)
        }

        val stepHz = 250
        val startHz = 12000
        val count = ((nyquistHz - startHz) / stepHz).coerceAtLeast(0)
        if (count < 12) {
            return ShelfDetection(false, nyquistHz, midBandDb, midBandDb, 0f, 0f)
        }

        val subBandDb = FloatArray(count) { idx ->
            val lo = (startHz + idx * stepHz).toDouble()
            val hi = (startHz + (idx + 1) * stepHz).toDouble()
            bandAverageDb(psd, binHz, lo, hi)
        }

        var bestScore = -1f
        var bestResult: ShelfDetection? = null

        val minIdx = ((14000 - startHz) / stepHz).coerceAtLeast(5)
        val maxSearchHz = min(nyquistHz - 1000, 24000)
        val maxIdx = ((maxSearchHz - startHz) / stepHz).coerceAtMost(count - 4)

        for (i in minIdx..maxIdx) {
            val preStart = max(0, i - 6)
            val preEnd = i - 1
            if (preEnd < preStart) continue

            var preSum = 0f
            for (j in preStart..preEnd) preSum += subBandDb[j]
            val preAvg = preSum / (preEnd - preStart + 1)

            // Pre-shelf band must carry real music signal rather than already sitting at noise floor.
            if (preAvg < -68f || preAvg < midBandDb - 30f) continue

            val postStart = min(count - 1, i + 2)
            var postSum = 0f
            var postMax = FLOOR_DB
            for (j in postStart until count) {
                postSum += subBandDb[j]
                if (subBandDb[j] > postMax) postMax = subBandDb[j]
            }
            val postAvg = postSum / (count - postStart)

            val drop = preAvg - postAvg
            val dropFromMax = preAvg - postMax
            if (drop < 20f || dropFromMax < 16f) continue

            // Local transition slope across [fc - 500Hz .. fc + 750Hz] (1.25 kHz span)
            val leftDb = subBandDb[max(0, i - 2)]
            val rightDb = subBandDb[min(count - 1, i + 3)]
            val localSlope = (leftDb - rightDb) / 1.25f
            if (localSlope < 11f) continue

            // Refine exact cutoff index within [i-2 .. i+2] at threshold (preAvg - 12 dB)
            val threshold = preAvg - 12f
            var refinedIdx = i
            for (j in max(0, i - 2)..min(count - 1, i + 2)) {
                if (subBandDb[j] <= threshold) {
                    refinedIdx = j
                    break
                }
            }
            val cutoffHz = startHz + refinedIdx * stepHz

            val score = drop + localSlope * 1.5f
            if (score > bestScore) {
                bestScore = score
                bestResult = ShelfDetection(
                    detected = true,
                    cutoffHz = cutoffHz,
                    preShelfDb = preAvg,
                    postShelfDb = postAvg,
                    dropDb = drop,
                    slopeDbPerKhz = localSlope
                )
            }
        }

        return bestResult ?: ShelfDetection(false, nyquistHz, midBandDb, midBandDb, 0f, 0f)
    }

    private fun estimateNaturalCutoffHz(
        psd: DoubleArray,
        binHz: Double,
        nyquistHz: Int,
        midBandDb: Float
    ): Int {
        val threshold = max(midBandDb - 36f, -86f)
        val stepHz = 500
        var lastActiveHz = 0
        var f = 1000
        while (f + stepHz <= nyquistHz) {
            val db = bandAverageDb(psd, binHz, f.toDouble(), (f + stepHz).toDouble())
            if (db > threshold) {
                lastActiveHz = f + stepHz
            }
            f += stepHz
        }
        return lastActiveHz.coerceIn(0, nyquistHz)
    }

    private fun estimateGentleSlope(
        psd: DoubleArray,
        binHz: Double,
        nyquistHz: Int,
        cutoffHz: Int
    ): Float {
        if (nyquistHz <= 14000) return 0f
        val anchorLo = max(8000, cutoffHz - 4000).toDouble()
        val anchorHi = min(nyquistHz - 500, cutoffHz).toDouble()
        if (anchorHi <= anchorLo + 1000.0) return 0f
        val dbLo = bandAverageDb(psd, binHz, anchorLo, anchorLo + 1000.0)
        val dbHi = bandAverageDb(psd, binHz, anchorHi - 1000.0, anchorHi)
        val spanKhz = (anchorHi - anchorLo) / 1000.0
        return ((dbLo - dbHi) / spanKhz.toFloat()).coerceAtLeast(0f)
    }

    private fun buildDisplayBins(
        psd: DoubleArray,
        binHz: Double,
        nyquistHz: Int
    ): List<Float> {
        val out = ArrayList<Float>(DISPLAY_BINS)
        val span = nyquistHz.toDouble() / DISPLAY_BINS.toDouble()
        for (i in 0 until DISPLAY_BINS) {
            val lo = i * span
            val hi = (i + 1) * span
            out.add(bandAverageDb(psd, binHz, lo, hi))
        }
        return out
    }

    private fun bandAverageDb(
        psd: DoubleArray,
        binHz: Double,
        lowHz: Double,
        highHz: Double
    ): Float {
        if (highHz <= lowHz) return FLOOR_DB
        val maxIdx = psd.size - 1
        val rawStart = kotlin.math.ceil(lowHz / binHz).toInt()
        if (rawStart > maxIdx) return FLOOR_DB
        val kStart = rawStart.coerceAtLeast(0)
        val kEnd = kotlin.math.floor(highHz / binHz).toInt().coerceIn(kStart, maxIdx)
        var sum = 0.0
        for (k in kStart..kEnd) {
            sum += psd[k]
        }
        val avg = sum / (kEnd - kStart + 1).toDouble()
        return powerToDb(avg)
    }

    private fun powerToDb(power: Double): Float {
        val safe = max(power, MIN_POWER)
        return (10.0 * log10(safe)).toFloat().coerceIn(FLOOR_DB, 0f)
    }

    /**
     * Standard iterative Radix-2 Cooley-Tukey in-place complex FFT on arrays of length [FFT_SIZE].
     */
    internal fun fftInPlace(real: DoubleArray, imag: DoubleArray) {
        val n = real.size
        for (i in 0 until n) {
            val j = bitReverseTable[i]
            if (i < j) {
                val tr = real[i]
                val ti = imag[i]
                real[i] = real[j]
                imag[i] = imag[j]
                real[j] = tr
                imag[j] = ti
            }
        }

        var len = 2
        while (len <= n) {
            val halfLen = len ushr 1
            val angleStep = -2.0 * PI / len.toDouble()
            val wStepRe = cos(angleStep)
            val wStepIm = sin(angleStep)

            var i = 0
            while (i < n) {
                var wRe = 1.0
                var wIm = 0.0
                for (j in 0 until halfLen) {
                    val evenIdx = i + j
                    val oddIdx = evenIdx + halfLen
                    val oRe = real[oddIdx]
                    val oIm = imag[oddIdx]
                    val tRe = oRe * wRe - oIm * wIm
                    val tIm = oRe * wIm + oIm * wRe

                    real[oddIdx] = real[evenIdx] - tRe
                    imag[oddIdx] = imag[evenIdx] - tIm
                    real[evenIdx] += tRe
                    imag[evenIdx] += tIm

                    val nextWRe = wRe * wStepRe - wIm * wStepIm
                    wIm = wRe * wStepIm + wIm * wStepRe
                    wRe = nextWRe
                }
                i += len
            }
            len = len shl 1
        }
    }
}
