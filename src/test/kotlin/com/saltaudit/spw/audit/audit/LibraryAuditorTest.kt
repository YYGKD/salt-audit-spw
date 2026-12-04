package com.saltaudit.spw.audit.audit

import com.saltaudit.spw.audit.audio.BassDecodeBridge
import com.saltaudit.spw.audit.data.AuditStore
import com.saltaudit.spw.audit.model.AuditIssueKind
import com.saltaudit.spw.audit.model.AuditedTrack
import com.saltaudit.spw.audit.model.CoverAuditInfo
import com.saltaudit.spw.audit.model.CoverIssue
import com.saltaudit.spw.audit.model.DuplicateKind
import com.saltaudit.spw.audit.model.LosslessVerdict
import com.saltaudit.spw.audit.model.TrackSourceSnapshot
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path

class LibraryAuditorTest {

    private lateinit var tempDir: Path
    private lateinit var store: AuditStore

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("saltaudit-auditor-test")
        store = AuditStore(tempDir.resolve("store"))
    }

    @After
    fun tearDown() {
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun `detects exact and metadata duplicates and recommends highest quality track`() {
        val t1Lossy = track(
            id = "t1",
            title = "稻香",
            artist = "周杰伦",
            durationMs = 223_000L,
            verdict = LosslessVerdict.LOSSY_SOURCE,
            sampleRate = 44100,
            bitsPerSample = 0,
            bitrateKbps = 320,
            partialFileHash = "hash-lossy",
            fileSize = 8_000_000L
        )
        val t2TrueLossless = track(
            id = "t2",
            title = "稻香 (CD)",
            artist = "周杰伦",
            durationMs = 223_500L,
            verdict = LosslessVerdict.TRUE_LOSSLESS,
            sampleRate = 44100,
            bitsPerSample = 16,
            bitrateKbps = 950,
            partialFileHash = "hash-cd-1",
            fileSize = 28_000_000L
        )
        // Exact duplicate of t2 (same partialFileHash + fileSize), should only appear in Tier 1
        val t3ExactCopyOfT2 = track(
            id = "t3",
            title = "稻香 (CD)",
            artist = "周杰伦",
            durationMs = 223_500L,
            verdict = LosslessVerdict.TRUE_LOSSLESS,
            sampleRate = 44100,
            bitsPerSample = 16,
            bitrateKbps = 950,
            partialFileHash = "hash-cd-1",
            fileSize = 28_000_000L,
            isFavorite = true
        )
        // Different title formatting, matches t1 via metadata
        val t4HiRes = track(
            id = "t4",
            title = "稻 香",
            artist = "周杰伦",
            durationMs = 224_000L,
            verdict = LosslessVerdict.TRUE_HIRES,
            sampleRate = 96000,
            bitsPerSample = 24,
            bitrateKbps = 2800,
            partialFileHash = "hash-hires",
            fileSize = 85_000_000L
        )
        // Same title+artist but 15s longer -> should NOT match metadata duplicate
        val t5LiveVersion = track(
            id = "t5",
            title = "稻香",
            artist = "周杰伦",
            durationMs = 240_000L,
            verdict = LosslessVerdict.TRUE_LOSSLESS,
            sampleRate = 44100,
            bitsPerSample = 16,
            bitrateKbps = 900,
            partialFileHash = "hash-live",
            fileSize = 31_000_000L
        )

        val report = LibraryAuditor.buildReport(listOf(t1Lossy, t2TrueLossless, t3ExactCopyOfT2, t4HiRes, t5LiveVersion))

        assertEquals(5, report.totalTracks)
        assertEquals(2, report.duplicateGroups.size)

        val exactGroup = report.duplicateGroups.first { it.kind == DuplicateKind.EXACT_AUDIO }
        assertEquals(setOf("t2", "t3"), exactGroup.trackIds.toSet())
        // t2 and t3 tie on qualityRankScore, tie-breaker picks favorite t3
        assertEquals("t3", exactGroup.recommendedKeepId)

        val metaGroup = report.duplicateGroups.first { it.kind == DuplicateKind.METADATA_MATCH }
        assertEquals(setOf("t1", "t4"), metaGroup.trackIds.toSet())
        // TRUE_HIRES outranks LOSSY_SOURCE
        assertEquals("t4", metaGroup.recommendedKeepId)

        assertFalse("t5 should not be flagged as duplicate", "t5" in report.duplicateTrackIds)
        val auditedT1 = report.tracks.first { it.trackId == "t1" }
        assertTrue(AuditIssueKind.DUPLICATE_METADATA in auditedT1.issues)
        val auditedT2 = report.tracks.first { it.trackId == "t2" }
        assertTrue(AuditIssueKind.DUPLICATE_EXACT in auditedT2.issues)
    }

    @Test
    fun `computes issue flags and weighted health score accurately`() {
        val cleanTrack = track(
            id = "clean",
            title = "Clean",
            artist = "Artist",
            album = "Album",
            genre = "Rock",
            year = 2022,
            verdict = LosslessVerdict.TRUE_LOSSLESS
        )
        val cleanReport = LibraryAuditor.buildReport(listOf(cleanTrack))
        assertEquals(100, cleanReport.healthScore)
        assertTrue(cleanReport.issueCounts.isEmpty())

        val badTrack = track(
            id = "bad",
            title = "Fake",
            artist = "Artist",
            album = "",
            genre = "",
            year = 0,
            readable = false,
            verdict = LosslessVerdict.LIKELY_FAKE_LOSSLESS,
            coverInfo = CoverAuditInfo(hasCover = false, issue = CoverIssue.MISSING)
        )
        val mixedReport = LibraryAuditor.buildReport(listOf(cleanTrack, badTrack))
        assertTrue("Mixed report health score should drop well below 100", mixedReport.healthScore in 1..60)
        assertEquals(1, mixedReport.fakeLosslessCount)
        assertEquals(1, mixedReport.unreadableCount)

        val badIssues = mixedReport.tracks.first { it.trackId == "bad" }.issues
        assertTrue(AuditIssueKind.FAKE_LOSSLESS in badIssues)
        assertTrue(AuditIssueKind.UNREADABLE_FILE in badIssues)
        assertTrue(AuditIssueKind.MISSING_COVER in badIssues)
        assertTrue(AuditIssueKind.MISSING_ALBUM in badIssues)
        assertTrue(AuditIssueKind.MISSING_YEAR in badIssues)
        assertTrue(AuditIssueKind.MISSING_GENRE in badIssues)
    }

    @Test
    fun `quarantine manager moves restores prevents overwrite and permanently deletes`() {
        val musicDir = tempDir.resolve("music").also { Files.createDirectories(it) }
        val quarantineDir = tempDir.resolve("quarantine")
        val audioFile = musicDir.resolve("fake_track.flac")
        Files.writeString(audioFile, "dummy-audio-payload")

        val manager = QuarantineManager(store)
        val audited = track(
            id = "q1",
            path = audioFile.toString(),
            title = "Fake Track",
            artist = "Tester",
            fileSize = Files.size(audioFile),
            verdict = LosslessVerdict.LIKELY_FAKE_LOSSLESS
        )

        val qResult = manager.quarantineTrack(audited, quarantineDir, "假无损测试隔离")
        assertTrue(qResult.isSuccess)
        val record = qResult.getOrThrow()
        assertFalse(Files.exists(audioFile))
        assertTrue(Files.isRegularFile(Path.of(record.quarantinedPath)))
        assertEquals(1, manager.listRecords().size)

        // Create blocking file at original path -> restore must refuse to overwrite
        Files.writeString(audioFile, "new-file-do-not-overwrite")
        val blockedRestore = manager.restoreRecord(record.id)
        assertTrue(blockedRestore.isFailure)
        assertTrue(Files.isRegularFile(Path.of(record.quarantinedPath)))

        // Remove blocker and restore cleanly
        Files.delete(audioFile)
        val restoreOk = manager.restoreRecord(record.id)
        assertTrue(restoreOk.isSuccess)
        assertTrue(Files.isRegularFile(audioFile))
        assertFalse(Files.exists(Path.of(record.quarantinedPath)))
        assertTrue(manager.listRecords().isEmpty())

        // Quarantine again and permanently delete
        val secondRecord = manager.quarantineTrack(audited, quarantineDir, "彻底清理").getOrThrow()
        assertTrue(manager.permanentlyDelete(secondRecord.id).isSuccess)
        assertFalse(Files.exists(Path.of(secondRecord.quarantinedPath)))
        assertTrue(manager.listRecords().isEmpty())
    }

    @Test
    fun `scanner uses incremental cache when file metadata is unchanged`() = runBlocking {
        val wav = tempDir.resolve("cached.wav")
        writeSilenceWav(wav, sampleRate = 44100, durationSec = 1.0)
        val size = Files.size(wav)
        val mtime = Files.getLastModifiedTime(wav).toMillis()

        val snap1 = TrackSourceSnapshot(
            id = "s1",
            title = "Song 1",
            artist = "Artist",
            album = "Album",
            albumArtist = "Artist",
            genre = "Pop",
            year = 2024,
            trackNumber = 1,
            durationMs = 1000L,
            isFavorite = false,
            readable = true,
            path = wav.toString(),
            playCount = 1,
            fileSizeBytes = size,
            modifiedTimeMs = mtime
        )

        val scanner = TrackAuditScanner(BassDecodeBridge(), store)
        var lastProgressPhase = ""
        val firstScan = scanner.scan(
            sources = listOf(snap1),
            samplePoints = 2,
            concurrency = 1,
            checkCover = false,
            coverLoader = { null },
            forceRescan = false
        ) { progress ->
            lastProgressPhase = progress.phase
        }
        assertEquals(1, firstScan.size)
        assertEquals("扫描完成", lastProgressPhase)

        // Second scan with updated dynamic metadata (isFavorite=true, playCount=9) should hit cache
        val snap2 = snap1.copy(isFavorite = true, playCount = 9)
        var cachedHitProgress = 0
        val secondScan = scanner.scan(
            sources = listOf(snap2),
            samplePoints = 2,
            concurrency = 1,
            checkCover = false,
            coverLoader = { null },
            forceRescan = false
        ) { progress ->
            cachedHitProgress = progress.cachedHits
        }
        assertEquals(1, cachedHitProgress)
        assertEquals(true, secondScan.single().isFavorite)
        assertEquals(9, secondScan.single().playCount)
    }

    private fun track(
        id: String,
        path: String = "C:\\music\\$id.flac",
        title: String = "Track $id",
        artist: String = "Artist",
        album: String = "Album",
        genre: String = "Pop",
        year: Int = 2023,
        durationMs: Long = 200_000L,
        isFavorite: Boolean = false,
        readable: Boolean = true,
        playCount: Int = 0,
        addedTimeMs: Long = 1_000L,
        audioHash: String = "",
        sampleRate: Int = 44100,
        bitsPerSample: Int = 16,
        bitrateKbps: Int = 900,
        fileSize: Long = 20_000_000L,
        verdict: LosslessVerdict = LosslessVerdict.TRUE_LOSSLESS,
        coverInfo: CoverAuditInfo = CoverAuditInfo(hasCover = true, width = 600, height = 600, sizeBytes = 100_000, issue = CoverIssue.NONE),
        partialFileHash: String = "pf-$id"
    ): AuditedTrack = AuditedTrack(
        trackId = id,
        path = path,
        fileSize = fileSize,
        fileModifiedTime = 1_000L,
        title = title,
        artist = artist,
        album = album,
        albumArtist = artist,
        genre = genre,
        year = year,
        trackNumber = 1,
        durationMs = durationMs,
        isFavorite = isFavorite,
        readable = readable,
        playCount = playCount,
        addedTimeMs = addedTimeMs,
        audioHash = audioHash,
        format = "FLAC",
        sampleRate = sampleRate,
        bitsPerSample = bitsPerSample,
        bitrateKbps = bitrateKbps,
        channels = 2,
        verdict = verdict,
        coverInfo = coverInfo,
        partialFileHash = partialFileHash,
        scannedAtMs = 1_000L
    )

    private fun writeSilenceWav(target: Path, sampleRate: Int, durationSec: Double) {
        val frames = (sampleRate * durationSec).toInt()
        val dataBytes = frames * 2 * 2
        val buf = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN).apply {
            put('R'.code.toByte()); put('I'.code.toByte()); put('F'.code.toByte()); put('F'.code.toByte())
            putInt(36 + dataBytes)
            put('W'.code.toByte()); put('A'.code.toByte()); put('V'.code.toByte()); put('E'.code.toByte())
            put('f'.code.toByte()); put('m'.code.toByte()); put('t'.code.toByte()); put(' '.code.toByte())
            putInt(16)
            putShort(1)
            putShort(2)
            putInt(sampleRate)
            putInt(sampleRate * 4)
            putShort(4)
            putShort(16)
            put('d'.code.toByte()); put('a'.code.toByte()); put('t'.code.toByte()); put('a'.code.toByte())
            putInt(dataBytes)
        }
        Files.write(target, buf.array())
    }
}
