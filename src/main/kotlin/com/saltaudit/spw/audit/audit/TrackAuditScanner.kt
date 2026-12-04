package com.saltaudit.spw.audit.audit

import com.saltaudit.spw.audit.PluginLog
import com.saltaudit.spw.audit.audio.AudioPathResolver
import com.saltaudit.spw.audit.audio.BassDecodeBridge
import com.saltaudit.spw.audit.audio.FftSpectrumAnalyzer
import com.saltaudit.spw.audit.audio.PureJvmAudioFallback
import com.saltaudit.spw.audit.data.AuditStore
import com.saltaudit.spw.audit.model.AuditedTrack
import com.saltaudit.spw.audit.model.CoverAuditInfo
import com.saltaudit.spw.audit.model.CoverIssue
import com.saltaudit.spw.audit.model.LosslessVerdict
import com.saltaudit.spw.audit.model.ScanProgress
import com.saltaudit.spw.audit.model.SpectrumProfile
import com.saltaudit.spw.audit.model.TrackSourceSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO
import kotlin.coroutines.coroutineContext

/**
 * Concurrent, incremental, low-memory library scanner.
 *
 * Uses bounded concurrency (`Semaphore(1..2)`) on `Dispatchers.IO`, reuses cached [AuditedTrack]
 * results when `(path, fileSize, fileModifiedTime)` remain unchanged, and checkpoints cache
 * periodically to keep memory and restart recovery safe on large libraries.
 */
class TrackAuditScanner(
    private val bassBridge: BassDecodeBridge,
    private val store: AuditStore
) {

    suspend fun scan(
        sources: List<TrackSourceSnapshot>,
        samplePoints: Int,
        concurrency: Int,
        checkCover: Boolean,
        coverLoader: suspend (String) -> ByteArray?,
        forceRescan: Boolean = false,
        onProgress: (ScanProgress) -> Unit
    ): List<AuditedTrack> {
        val total = sources.size
        if (total == 0) {
            onProgress(
                ScanProgress(
                    running = false,
                    completed = 0,
                    total = 0,
                    phase = "曲库为空"
                )
            )
            return emptyList()
        }

        val clampedPoints = samplePoints.coerceIn(2, 5)
        val clampedConcurrency = concurrency.coerceIn(1, 2)
        val cachedMap = if (forceRescan) emptyMap() else store.loadAuditCache()
        val mergedCache = cachedMap.toMutableMap()
        val cacheLock = Any()

        onProgress(
            ScanProgress(
                running = true,
                completed = 0,
                total = total,
                phase = "正在初始化扫描 (${bassBridge.statusMessage})..."
            )
        )

        val results = arrayOfNulls<AuditedTrack>(total)
        val completedCount = AtomicInteger(0)
        val cachedHits = AtomicInteger(0)
        val analyzedFresh = AtomicInteger(0)
        val scanStartMs = System.currentTimeMillis()
        var completedFreshSinceCheckpoint = 0
        val semaphore = Semaphore(clampedConcurrency)

        try {
            coroutineScope {
                for ((index, snapshot) in sources.withIndex()) {
                    coroutineContext.ensureActive()
                    launch(Dispatchers.IO) {
                        semaphore.withPermit {
                            coroutineContext.ensureActive()
                            val audited = processOneTrack(
                                snapshot = snapshot,
                                cachedMap = cachedMap,
                                forceRescan = forceRescan,
                                samplePoints = clampedPoints,
                                checkCover = checkCover,
                                coverLoader = coverLoader,
                                cachedHits = cachedHits,
                                analyzedFresh = analyzedFresh
                            )
                            val wasFresh = audited.scannedAtMs >= scanStartMs
                            results[index] = audited

                            val freshSnapshot: List<AuditedTrack>? = synchronized(cacheLock) {
                                mergedCache[audited.path.lowercase()] = audited
                                if (wasFresh) completedFreshSinceCheckpoint++
                                if (completedFreshSinceCheckpoint >= CHECKPOINT_INTERVAL) {
                                    completedFreshSinceCheckpoint = 0
                                    mergedCache.values.toList()
                                } else {
                                    null
                                }
                            }
                            if (freshSnapshot != null) {
                                store.saveAuditCache(freshSnapshot)
                            }

                            val done = completedCount.incrementAndGet()
                            onProgress(
                                ScanProgress(
                                    running = true,
                                    completed = done,
                                    total = total,
                                    currentTrackTitle = snapshot.title.ifBlank { snapshot.path },
                                    cachedHits = cachedHits.get(),
                                    analyzedFresh = analyzedFresh.get(),
                                    phase = "正在扫描曲库 ($done/$total)"
                                )
                            )
                        }
                    }
                }
            }
        } catch (ce: CancellationException) {
            val partialSnapshot = synchronized(cacheLock) { mergedCache.values.toList() }
            runCatching { store.saveAuditCache(partialSnapshot) }
            onProgress(
                ScanProgress(
                    running = false,
                    completed = completedCount.get(),
                    total = total,
                    cachedHits = cachedHits.get(),
                    analyzedFresh = analyzedFresh.get(),
                    phase = "扫描已取消（已保存增量进度）"
                )
            )
            throw ce
        }

        val finalList = results.filterNotNull()
        store.saveAuditCache(finalList)
        onProgress(
            ScanProgress(
                running = false,
                completed = total,
                total = total,
                cachedHits = cachedHits.get(),
                analyzedFresh = analyzedFresh.get(),
                phase = "扫描完成"
            )
        )
        return finalList
    }

    private suspend fun processOneTrack(
        snapshot: TrackSourceSnapshot,
        cachedMap: Map<String, AuditedTrack>,
        forceRescan: Boolean,
        samplePoints: Int,
        checkCover: Boolean,
        coverLoader: suspend (String) -> ByteArray?,
        cachedHits: AtomicInteger,
        analyzedFresh: AtomicInteger
    ): AuditedTrack {
        val normalizedPath = AudioPathResolver.normalizePathString(snapshot.path)
        val pathObj = AudioPathResolver.toLocalPath(normalizedPath)

        val fileExists = pathObj != null && runCatching { Files.isRegularFile(pathObj) }.getOrDefault(false)
        val fileReadable = fileExists && runCatching { Files.isReadable(pathObj) }.getOrDefault(false)
        val actualSize = if (fileExists) {
            runCatching { Files.size(pathObj) }.getOrDefault(snapshot.fileSizeBytes)
        } else {
            snapshot.fileSizeBytes
        }
        val actualMtime = if (fileExists) {
            runCatching { Files.getLastModifiedTime(pathObj).toMillis() }.getOrDefault(snapshot.modifiedTimeMs)
        } else {
            snapshot.modifiedTimeMs
        }

        if (!forceRescan && fileReadable) {
            val cached = cachedMap[normalizedPath.lowercase()]
            if (cached != null &&
                cached.fileSize == actualSize &&
                cached.fileModifiedTime == actualMtime &&
                cached.verdict != LosslessVerdict.PENDING &&
                cached.verdict != LosslessVerdict.UNREADABLE
            ) {
                cachedHits.incrementAndGet()
                return cached.copy(
                    trackId = snapshot.id,
                    path = normalizedPath,
                    title = snapshot.title,
                    artist = snapshot.artist,
                    album = snapshot.album,
                    albumArtist = snapshot.albumArtist,
                    genre = snapshot.genre,
                    year = snapshot.year,
                    trackNumber = snapshot.trackNumber,
                    durationMs = snapshot.durationMs,
                    isFavorite = snapshot.isFavorite,
                    readable = true,
                    playCount = snapshot.playCount,
                    addedTimeMs = snapshot.addedTimeMs,
                    audioHash = snapshot.hostAudioHash.ifBlank { cached.audioHash }
                )
            }
        }

        analyzedFresh.incrementAndGet()
        val nowMs = System.currentTimeMillis()

        if (pathObj == null || !fileReadable) {
            return AuditedTrack(
                trackId = snapshot.id,
                path = normalizedPath,
                fileSize = actualSize,
                fileModifiedTime = actualMtime,
                title = snapshot.title,
                artist = snapshot.artist,
                album = snapshot.album,
                albumArtist = snapshot.albumArtist,
                genre = snapshot.genre,
                year = snapshot.year,
                trackNumber = snapshot.trackNumber,
                durationMs = snapshot.durationMs,
                isFavorite = snapshot.isFavorite,
                readable = false,
                playCount = snapshot.playCount,
                addedTimeMs = snapshot.addedTimeMs,
                audioHash = snapshot.hostAudioHash,
                format = snapshot.path.substringAfterLast('.', "").uppercase(),
                sampleRate = snapshot.hostSampleRate,
                bitsPerSample = snapshot.hostBitsPerSample,
                bitrateKbps = snapshot.hostBitrateKbps.toInt(),
                verdict = LosslessVerdict.UNREADABLE,
                coverInfo = CoverAuditInfo(),
                scannedAtMs = nowMs
            )
        }

        val partialHash = PureJvmAudioFallback.computePartialFileHash(pathObj)
        val container = PureJvmAudioFallback.inspectContainer(pathObj)

        val decoded = (if (bassBridge.isAvailable) {
            bassBridge.sampleAudioFile(pathObj, samplePoints = samplePoints, segmentSeconds = DEFAULT_SEGMENT_SECONDS)
        } else {
            null
        }) ?: PureJvmAudioFallback.samplePcmFile(
            pathObj,
            samplePoints = samplePoints,
            segmentSeconds = DEFAULT_SEGMENT_SECONDS
        )

        val format = decoded?.format?.takeIf { it.isNotBlank() } ?: container.format
        val isLosslessContainer = PureJvmAudioFallback.isLosslessFormat(format)
        val sampleRate = decoded?.sampleRate?.takeIf { it > 0 }
            ?: container.sampleRate.takeIf { it > 0 }
            ?: snapshot.hostSampleRate
        val channels = decoded?.channels?.takeIf { it > 0 }
            ?: container.channels.takeIf { it > 0 }
            ?: 2
        val bitsPerSample = decoded?.bitsPerSample?.takeIf { it > 0 }
            ?: container.bitsPerSample.takeIf { it > 0 }
            ?: snapshot.hostBitsPerSample
        val bitrateKbps = decoded?.bitrateKbps?.takeIf { it > 0 }
            ?: container.bitrateKbps.takeIf { it > 0 }
            ?: snapshot.hostBitrateKbps.toInt()

        var verdict: LosslessVerdict
        var spectrum: SpectrumProfile? = null

        if (decoded != null && decoded.segments.isNotEmpty() && sampleRate > 0) {
            val analyzed = FftSpectrumAnalyzer.analyze(
                sampleRate = sampleRate,
                segments = decoded.segments,
                format = format,
                isLosslessContainer = isLosslessContainer
            )
            verdict = analyzed.first
            spectrum = analyzed.second
        } else {
            verdict = if (!isLosslessContainer) {
                LosslessVerdict.LOSSY_SOURCE
            } else {
                LosslessVerdict.UNSUPPORTED
            }
        }

        val coverInfo = if (checkCover) {
            auditCover(snapshot.id, coverLoader)
        } else {
            CoverAuditInfo()
        }

        return AuditedTrack(
            trackId = snapshot.id,
            path = normalizedPath,
            fileSize = actualSize,
            fileModifiedTime = actualMtime,
            title = snapshot.title,
            artist = snapshot.artist,
            album = snapshot.album,
            albumArtist = snapshot.albumArtist,
            genre = snapshot.genre,
            year = snapshot.year,
            trackNumber = snapshot.trackNumber,
            durationMs = snapshot.durationMs,
            isFavorite = snapshot.isFavorite,
            readable = true,
            playCount = snapshot.playCount,
            addedTimeMs = snapshot.addedTimeMs,
            audioHash = snapshot.hostAudioHash,
            format = format,
            sampleRate = sampleRate,
            bitsPerSample = bitsPerSample,
            bitrateKbps = bitrateKbps,
            channels = channels,
            verdict = verdict,
            spectrum = spectrum,
            coverInfo = coverInfo,
            partialFileHash = partialHash,
            scannedAtMs = nowMs
        )
    }

    private suspend fun auditCover(
        trackId: String,
        coverLoader: suspend (String) -> ByteArray?
    ): CoverAuditInfo {
        val bytes = runCatching { coverLoader(trackId) }.getOrNull()
        if (bytes == null || bytes.isEmpty()) {
            return CoverAuditInfo(hasCover = false, issue = CoverIssue.MISSING)
        }
        val sizeBytes = bytes.size
        val (width, height) = readImageDimensionsSafely(bytes)

        val issue = when {
            sizeBytes > OVERSIZED_COVER_BYTES -> CoverIssue.OVERSIZED
            width > 0 && height > 0 && minOf(width, height) < LOW_RES_THRESHOLD_PX -> CoverIssue.LOW_RES
            else -> CoverIssue.NONE
        }
        return CoverAuditInfo(
            hasCover = true,
            width = width,
            height = height,
            sizeBytes = sizeBytes,
            issue = issue
        )
    }

    private fun readImageDimensionsSafely(bytes: ByteArray): Pair<Int, Int> {
        // Prefer ImageReader header-only decoding to avoid allocating full bitmap buffers under -Xmx512M.
        runCatching {
            ImageIO.createImageInputStream(ByteArrayInputStream(bytes))?.use { iis ->
                val readers = ImageIO.getImageReaders(iis)
                if (readers.hasNext()) {
                    val reader = readers.next()
                    try {
                        reader.input = iis
                        val w = reader.getWidth(0)
                        val h = reader.getHeight(0)
                        if (w > 0 && h > 0) return w to h
                    } finally {
                        reader.dispose()
                    }
                }
            }
        }
        return runCatching {
            val img = ImageIO.read(ByteArrayInputStream(bytes)) ?: return 0 to 0
            try {
                img.width to img.height
            } finally {
                img.flush()
            }
        }.onFailure { err ->
            PluginLog.warn("Failed to inspect cover dimensions", err)
        }.getOrDefault(0 to 0)
    }

    companion object {
        private const val CHECKPOINT_INTERVAL = 500
        private const val DEFAULT_SEGMENT_SECONDS = 2.0
        private const val LOW_RES_THRESHOLD_PX = 300
        private const val OVERSIZED_COVER_BYTES = 2 * 1024 * 1024
    }
}
