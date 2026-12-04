package com.saltaudit.spw.audit.playlist

import com.saltaudit.spw.audit.model.AuditIssueKind
import com.saltaudit.spw.audit.model.AuditedTrack
import com.saltaudit.spw.audit.model.LosslessVerdict
import com.saltaudit.spw.audit.model.RuleCombinator
import com.saltaudit.spw.audit.model.RuleField
import com.saltaudit.spw.audit.model.RuleGroup
import com.saltaudit.spw.audit.model.RuleOperator
import com.saltaudit.spw.audit.model.RuleValueKind
import com.saltaudit.spw.audit.model.SmartPlaylistCondition
import com.saltaudit.spw.audit.model.SmartPlaylistDefinition
import com.saltaudit.spw.audit.model.SortDirection
import com.saltaudit.spw.audit.model.SortField
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

class RuleEvaluatorTest {

    private companion object {
        const val NOW = 1_700_000_000_000L
        const val DAY = 86_400_000L
    }

    private fun track(
        id: String,
        title: String = id,
        artist: String = "Artist",
        album: String = "Album",
        genre: String = "Pop",
        format: String = "FLAC",
        path: String = "C:\\Music\\$id.flac",
        year: Int = 2020,
        durationMs: Long = 240_000L,
        playCount: Int = 0,
        addedTimeMs: Long = NOW - 10 * DAY,
        isFavorite: Boolean = false,
        readable: Boolean = true,
        fileSize: Long = 50L * 1024 * 1024,
        sampleRate: Int = 44100,
        bitsPerSample: Int = 16,
        bitrateKbps: Int = 900,
        verdict: LosslessVerdict = LosslessVerdict.TRUE_LOSSLESS,
        issues: List<AuditIssueKind> = emptyList()
    ) = AuditedTrack(
        trackId = id,
        path = path,
        fileSize = fileSize,
        fileModifiedTime = NOW - 30 * DAY,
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
        format = format,
        sampleRate = sampleRate,
        bitsPerSample = bitsPerSample,
        bitrateKbps = bitrateKbps,
        verdict = verdict,
        issues = issues
    )

    private fun definition(
        root: RuleGroup,
        sort: SortField = SortField.ADDED_TIME,
        direction: SortDirection = SortDirection.DESC,
        maxTracks: Int = 200
    ) = SmartPlaylistDefinition(
        id = "test-definition",
        name = "Test",
        rootGroup = root,
        sortField = sort,
        sortDirection = direction,
        maxTracks = maxTracks
    )

    private fun condition(field: RuleField, operator: RuleOperator, value: String = "") =
        SmartPlaylistCondition(field, operator, value)

    private fun ids(tracks: List<AuditedTrack>) = tracks.map { it.trackId }

    // ------------------------------------------------------------------
    // Group semantics
    // ------------------------------------------------------------------

    @Test
    fun emptyGroupMatchesAllTracks() {
        val tracks = listOf(track("a"), track("b"), track("c"))
        val result = RuleEvaluator.evaluate(definition(RuleGroup()), tracks, nowMs = NOW)
        assertEquals(listOf("a", "b", "c"), ids(result))
    }

    @Test
    fun nestedAndOrGroups() {
        val tracks = listOf(
            track("a", title = "Alpha", artist = "X", album = "Y"),
            track("b", title = "Alpha", artist = "Other", album = "Y"),
            track("c", title = "Beta", artist = "X", album = "Y"),
            track("d", title = "Alpha", artist = "X", album = "Z")
        )
        val root = RuleGroup(
            combinator = RuleCombinator.AND,
            conditions = listOf(condition(RuleField.TITLE, RuleOperator.CONTAINS, "alph")),
            nestedGroups = listOf(
                RuleGroup(
                    combinator = RuleCombinator.OR,
                    conditions = listOf(
                        condition(RuleField.ARTIST, RuleOperator.EQUALS, "x"),
                        condition(RuleField.ALBUM, RuleOperator.EQUALS, "y")
                    )
                )
            )
        )
        val result = RuleEvaluator.evaluate(definition(root), tracks, nowMs = NOW)
        assertEquals(listOf("a", "b", "d"), ids(result))
    }

    @Test
    fun orGroupWithEmptyNestedGroupMatchesAll() {
        val tracks = listOf(track("a"), track("b"))
        val root = RuleGroup(
            combinator = RuleCombinator.OR,
            nestedGroups = listOf(RuleGroup())
        )
        assertEquals(listOf("a", "b"), ids(RuleEvaluator.evaluate(definition(root), tracks, nowMs = NOW)))
    }

    // ------------------------------------------------------------------
    // TEXT operators
    // ------------------------------------------------------------------

    @Test
    fun textOperators() {
        val t = track("a", title = "Bohemian Rhapsody", artist = "Queen", album = "", genre = "Rock")

        assertTrue(matches(t, RuleField.TITLE, RuleOperator.EQUALS, "bohemian rhapsody"))
        assertTrue(matches(t, RuleField.TITLE, RuleOperator.NOT_EQUALS, "Other"))
        assertTrue(matches(t, RuleField.TITLE, RuleOperator.CONTAINS, "RHAPS"))
        assertFalse(matches(t, RuleField.TITLE, RuleOperator.CONTAINS, ""))
        assertTrue(matches(t, RuleField.TITLE, RuleOperator.NOT_CONTAINS, "jazz"))
        assertTrue(matches(t, RuleField.ARTIST, RuleOperator.IN_LIST, "Beatles, queen; ABBA"))
        assertFalse(matches(t, RuleField.ARTIST, RuleOperator.IN_LIST, "Beatles; ABBA"))
        assertTrue(matches(t, RuleField.ALBUM, RuleOperator.IS_EMPTY, ""))
        assertFalse(matches(t, RuleField.ALBUM, RuleOperator.IS_NOT_EMPTY, ""))
        assertTrue(matches(t, RuleField.GENRE, RuleOperator.IS_NOT_EMPTY, ""))
    }

    // ------------------------------------------------------------------
    // NUMBER operators + derived fields
    // ------------------------------------------------------------------

    @Test
    fun numberOperatorsAndDerivedFields() {
        val t = track(
            "a",
            year = 1997,
            durationMs = 245_500L,
            playCount = 7,
            addedTimeMs = NOW - 5 * DAY,
            sampleRate = 96_000,
            bitsPerSample = 24,
            bitrateKbps = 2_304,
            fileSize = 100L * 1024 * 1024
        )

        assertTrue(matches(t, RuleField.YEAR, RuleOperator.EQUALS, "1997"))
        assertTrue(matches(t, RuleField.YEAR, RuleOperator.NOT_EQUALS, "2000"))
        assertTrue(matches(t, RuleField.YEAR, RuleOperator.GREATER_THAN, "1990"))
        assertTrue(matches(t, RuleField.YEAR, RuleOperator.GREATER_OR_EQUAL, "1997"))
        assertTrue(matches(t, RuleField.YEAR, RuleOperator.LESS_THAN, "2000"))
        assertTrue(matches(t, RuleField.YEAR, RuleOperator.LESS_OR_EQUAL, "1997"))
        assertFalse(matches(t, RuleField.YEAR, RuleOperator.EQUALS, "not-a-number"))

        assertTrue(matches(t, RuleField.DURATION_SEC, RuleOperator.EQUALS, "245.5"))
        assertTrue(matches(t, RuleField.PLAY_COUNT, RuleOperator.GREATER_OR_EQUAL, "7"))
        assertTrue(matches(t, RuleField.ADDED_DAYS_AGO, RuleOperator.EQUALS, "5"))
        assertTrue(matches(t, RuleField.SAMPLE_RATE, RuleOperator.GREATER_OR_EQUAL, "96000"))
        assertTrue(matches(t, RuleField.BIT_DEPTH, RuleOperator.EQUALS, "24"))
        assertTrue(matches(t, RuleField.BITRATE_KBPS, RuleOperator.GREATER_THAN, "2000"))
        assertTrue(matches(t, RuleField.FILE_SIZE_MB, RuleOperator.EQUALS, "100"))
    }

    @Test
    fun addedDaysAgoIsMaxValueWhenTimestampMissing() {
        val t = track("a", addedTimeMs = 0L)
        assertTrue(matches(t, RuleField.ADDED_DAYS_AGO, RuleOperator.GREATER_THAN, "999999"))
    }

    // ------------------------------------------------------------------
    // BOOLEAN operators
    // ------------------------------------------------------------------

    @Test
    fun booleanOperators() {
        val favorite = track("fav", isFavorite = true, readable = true)
        val broken = track("broken", readable = false)

        assertTrue(matches(favorite, RuleField.IS_FAVORITE, RuleOperator.IS_TRUE))
        assertFalse(matches(favorite, RuleField.IS_FAVORITE, RuleOperator.IS_FALSE))
        assertTrue(matches(favorite, RuleField.IS_FAVORITE, RuleOperator.EQUALS, "true"))
        assertTrue(matches(favorite, RuleField.IS_FAVORITE, RuleOperator.EQUALS, "1"))
        assertTrue(matches(broken, RuleField.IS_READABLE, RuleOperator.IS_FALSE))
        assertTrue(matches(favorite, RuleField.IS_DUPLICATE, RuleOperator.IS_FALSE))
        assertTrue(matches(favorite, RuleField.IS_DUPLICATE, RuleOperator.IS_TRUE, "", setOf("fav")))
    }

    // ------------------------------------------------------------------
    // ENUM_VERDICT / ENUM_ISSUE
    // ------------------------------------------------------------------

    @Test
    fun verdictOperators() {
        val fake = track("fake", verdict = LosslessVerdict.LIKELY_FAKE_LOSSLESS)
        val hires = track("hires", verdict = LosslessVerdict.TRUE_HIRES)

        assertTrue(matches(fake, RuleField.VERDICT, RuleOperator.EQUALS, "LIKELY_FAKE_LOSSLESS"))
        assertTrue(matches(fake, RuleField.VERDICT, RuleOperator.EQUALS, LosslessVerdict.LIKELY_FAKE_LOSSLESS.displayName))
        assertFalse(matches(fake, RuleField.VERDICT, RuleOperator.EQUALS, "TRUE_HIRES"))
        assertTrue(matches(fake, RuleField.VERDICT, RuleOperator.NOT_EQUALS, "TRUE_HIRES"))
        assertTrue(matches(hires, RuleField.VERDICT, RuleOperator.IN_LIST, "TRUE_HIRES,TRUE_LOSSLESS"))
        assertFalse(matches(hires, RuleField.VERDICT, RuleOperator.IN_LIST, "LOSSY_SOURCE"))
        assertFalse(matches(fake, RuleField.VERDICT, RuleOperator.NOT_EQUALS, "NOT_A_VERDICT"))
    }

    @Test
    fun issueOperators() {
        val dirty = track(
            "dirty",
            issues = listOf(AuditIssueKind.MISSING_COVER, AuditIssueKind.MISSING_YEAR)
        )
        val clean = track("clean")

        assertTrue(matches(dirty, RuleField.HAS_ISSUE, RuleOperator.EQUALS, "MISSING_COVER"))
        assertTrue(matches(dirty, RuleField.HAS_ISSUE, RuleOperator.EQUALS, AuditIssueKind.MISSING_YEAR.displayName))
        assertTrue(matches(dirty, RuleField.HAS_ISSUE, RuleOperator.CONTAINS, "cover"))
        assertTrue(matches(dirty, RuleField.HAS_ISSUE, RuleOperator.IN_LIST, "MISSING_GENRE,MISSING_YEAR"))
        assertTrue(matches(dirty, RuleField.HAS_ISSUE, RuleOperator.NOT_CONTAINS, "MISSING_GENRE"))
        assertFalse(matches(dirty, RuleField.HAS_ISSUE, RuleOperator.NOT_CONTAINS, "MISSING_COVER"))
        assertTrue(matches(clean, RuleField.HAS_ISSUE, RuleOperator.IS_EMPTY))
        assertTrue(matches(dirty, RuleField.HAS_ISSUE, RuleOperator.IS_NOT_EMPTY))
        assertTrue(matches(clean, RuleField.HAS_ISSUE, RuleOperator.NOT_EQUALS, "MISSING_COVER"))
    }

    // ------------------------------------------------------------------
    // Sorting / cap / random
    // ------------------------------------------------------------------

    @Test
    fun sortingAndMaxTracks() {
        val tracks = listOf(
            track("a", title = "Charlie", sampleRate = 44_100),
            track("b", title = "alpha", sampleRate = 96_000),
            track("c", title = "Bravo", sampleRate = 192_000)
        )

        val titleAsc = RuleEvaluator.evaluate(
            definition(RuleGroup(), sort = SortField.TITLE, direction = SortDirection.ASC),
            tracks,
            nowMs = NOW
        )
        assertEquals(listOf("b", "c", "a"), ids(titleAsc))

        val srDesc = RuleEvaluator.evaluate(
            definition(RuleGroup(), sort = SortField.SAMPLE_RATE, direction = SortDirection.DESC, maxTracks = 2),
            tracks,
            nowMs = NOW
        )
        assertEquals(listOf("c", "b"), ids(srDesc))
    }

    @Test
    fun randomSortIsDeterministicForSameInputs() {
        val tracks = (1..20).map { track("t$it") }
        val def = definition(RuleGroup(), sort = SortField.RANDOM)
        val first = RuleEvaluator.evaluate(def, tracks, nowMs = NOW)
        val second = RuleEvaluator.evaluate(def, tracks, nowMs = NOW)
        assertEquals(ids(first), ids(second))
        assertEquals(tracks.map { it.trackId }.toSet(), first.map { it.trackId }.toSet())
    }

    @Test
    fun operatorsForEveryKindAreNonEmptyAndValid() {
        RuleValueKind.entries.forEach { kind ->
            val operators = RuleEvaluator.operatorsFor(kind)
            assertTrue("operatorsFor($kind) 不应为空", operators.isNotEmpty())
            assertTrue(operators.size == operators.toSet().size)
        }
        assertEquals(
            listOf(
                RuleOperator.EQUALS,
                RuleOperator.NOT_EQUALS,
                RuleOperator.CONTAINS,
                RuleOperator.NOT_CONTAINS,
                RuleOperator.IN_LIST,
                RuleOperator.IS_EMPTY,
                RuleOperator.IS_NOT_EMPTY
            ),
            RuleEvaluator.operatorsFor(RuleValueKind.TEXT)
        )
        assertEquals(
            listOf(
                RuleOperator.EQUALS,
                RuleOperator.NOT_EQUALS,
                RuleOperator.GREATER_THAN,
                RuleOperator.GREATER_OR_EQUAL,
                RuleOperator.LESS_THAN,
                RuleOperator.LESS_OR_EQUAL
            ),
            RuleEvaluator.operatorsFor(RuleValueKind.NUMBER)
        )
        assertEquals(
            listOf(RuleOperator.IS_TRUE, RuleOperator.IS_FALSE, RuleOperator.EQUALS),
            RuleEvaluator.operatorsFor(RuleValueKind.BOOLEAN)
        )
    }

    // ------------------------------------------------------------------
    // Presets
    // ------------------------------------------------------------------

    @Test
    fun defaultPresetsAreSixUniqueBuiltIns() {
        val presets = SmartPlaylistPresets.defaultPresets()
        assertEquals(6, presets.size)
        assertEquals(presets.size, presets.map { it.id }.toSet().size)
        presets.forEach {
            assertTrue(it.isBuiltInPreset)
            assertTrue(it.name.isNotBlank())
            assertTrue(it.description.isNotBlank())
            assertEquals("Built-in presets should default to unlimited (0)", 0, it.maxTracks)
        }
    }

    @Test
    fun evaluateWithTotalSupportsUnlimitedOver500AndReportsCap() {
        val bigLibrary = (1..750).map { idx ->
            track("t-$idx", title = "Song $idx", artist = "Artist", playCount = 0, readable = true)
        }
        val unlimitedDef = SmartPlaylistDefinition(
            id = "test-unlimited",
            name = "Unlimited",
            rootGroup = RuleGroup(),
            maxTracks = 0
        )
        val unlimitedRes = RuleEvaluator.evaluateWithTotal(unlimitedDef, bigLibrary)
        assertEquals(750, unlimitedRes.totalMatched)
        assertEquals(750, unlimitedRes.tracks.size)

        val cappedDef = unlimitedDef.copy(maxTracks = 250)
        val cappedRes = RuleEvaluator.evaluateWithTotal(cappedDef, bigLibrary)
        assertEquals(750, cappedRes.totalMatched)
        assertEquals(250, cappedRes.tracks.size)
    }

    @Test
    fun presetHiresMatchesTrueHiresAtLeast96kSortedBySampleRateDesc() {
        val result = evaluatePreset("preset-hires")
        assertEquals(listOf("e", "a"), ids(result))
    }

    @Test
    fun presetFakeLosslessMatchesSuspiciousVerdictsSortedByQualityAsc() {
        val result = evaluatePreset("preset-fake-lossless")
        assertEquals(listOf("b", "f"), ids(result))
    }

    @Test
    fun presetDuplicatesMatchesDuplicateIds() {
        val result = evaluatePreset("preset-duplicates")
        assertEquals(listOf("b"), ids(result))
    }

    @Test
    fun presetRecentLosslessMatchesLast30Days() {
        val result = evaluatePreset("preset-recent-lossless")
        assertEquals(listOf("a", "c"), ids(result))
    }

    @Test
    fun presetUnplayedMatchesNeverPlayedReadableTracks() {
        val result = evaluatePreset("preset-unplayed")
        assertEquals(listOf("f", "b", "e", "d"), ids(result))
    }

    @Test
    fun presetIncompleteMetaMatchesMetadataIssues() {
        val result = evaluatePreset("preset-incomplete-meta")
        assertEquals(listOf("d", "f"), ids(result))
    }

    // ------------------------------------------------------------------
    // M3U8 exporter
    // ------------------------------------------------------------------

    @Test
    fun m3u8ExporterWritesUtf8NoBomAndExpectedEntries() {
        val dir = Files.createTempDirectory("salt-audit-m3u8-")
        try {
            val tracks = listOf(
                track("a", title = "Alpha", artist = "Queen", durationMs = 245_000L, path = "C:\\Music\\a.flac"),
                track("b", title = "Beta", artist = "ABBA", durationMs = 61_000L, path = "C:\\Music\\b.flac")
            )
            val exported = M3u8Exporter.export("真 Hi-Res 精选", tracks, dir)

            assertTrue(Files.isRegularFile(exported))
            assertEquals("真 Hi-Res 精选.m3u8", exported.fileName.toString())

            val bytes = Files.readAllBytes(exported)
            assertTrue(bytes.isNotEmpty())
            assertFalse("M3U8 不应带 UTF-8 BOM", bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte())

            val text = String(bytes, StandardCharsets.UTF_8)
            assertTrue(text.startsWith("#EXTM3U\r\n"))
            assertTrue(text.contains("#EXTINF:245,Queen - Alpha"))
            assertTrue(text.contains("#EXTINF:61,ABBA - Beta"))
            assertTrue(text.contains(Path.of("C:\\Music\\a.flac").toAbsolutePath().normalize().toString()))

            val leftovers = Files.list(dir).use { stream ->
                stream.filter { it.fileName.toString().endsWith(".tmp") }.count()
            }
            assertEquals(0L, leftovers)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun m3u8SanitizesWindowsForbiddenCharacters() {
        val sanitized = M3u8Exporter.sanitizeFileName("bad<>:\"/\\|?*name. ")
        assertFalse(sanitized.any { it in "<>:\"/\\|?*" })
        assertFalse(sanitized.endsWith("."))
        assertFalse(sanitized.endsWith(" "))
        assertEquals("playlist", M3u8Exporter.sanitizeFileName("   "))
        assertNotNull(sanitized)
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun matches(
        track: AuditedTrack,
        field: RuleField,
        operator: RuleOperator,
        value: String = "",
        duplicates: Set<String> = emptySet()
    ): Boolean {
        val def = definition(RuleGroup(conditions = listOf(condition(field, operator, value))))
        return RuleEvaluator.evaluate(def, listOf(track), duplicates, NOW).isNotEmpty()
    }

    private fun evaluatePreset(id: String): List<AuditedTrack> {
        val preset = SmartPlaylistPresets.defaultPresets().first { it.id == id }
        return RuleEvaluator.evaluate(preset, sampleLibrary(), setOf("b"), NOW)
    }

    private fun sampleLibrary(): List<AuditedTrack> = listOf(
        track(
            id = "a",
            title = "Alpha",
            artist = "Alpha",
            verdict = LosslessVerdict.TRUE_HIRES,
            sampleRate = 96_000,
            bitsPerSample = 24,
            addedTimeMs = NOW - 5 * DAY,
            playCount = 3
        ),
        track(
            id = "b",
            title = "Bravo",
            artist = "Bravo",
            verdict = LosslessVerdict.LIKELY_FAKE_LOSSLESS,
            sampleRate = 44_100,
            addedTimeMs = NOW - 40 * DAY,
            playCount = 0
        ),
        track(
            id = "c",
            title = "Charlie",
            artist = "Charlie",
            verdict = LosslessVerdict.TRUE_LOSSLESS,
            sampleRate = 44_100,
            addedTimeMs = NOW - 10 * DAY,
            playCount = 1
        ),
        track(
            id = "d",
            title = "Delta",
            artist = "Delta",
            verdict = LosslessVerdict.LOSSY_SOURCE,
            sampleRate = 44_100,
            addedTimeMs = NOW - 100 * DAY,
            playCount = 0,
            issues = listOf(AuditIssueKind.MISSING_COVER, AuditIssueKind.MISSING_YEAR)
        ),
        track(
            id = "e",
            title = "Echo",
            artist = "Echo",
            verdict = LosslessVerdict.TRUE_HIRES,
            sampleRate = 192_000,
            bitsPerSample = 24,
            addedTimeMs = NOW - 60 * DAY,
            playCount = 0,
            isFavorite = true
        ),
        track(
            id = "f",
            title = "Foxtrot",
            artist = "Foxtrot",
            verdict = LosslessVerdict.SUSPECT_TRANSCODE,
            sampleRate = 48_000,
            addedTimeMs = NOW - 2 * DAY,
            playCount = 0,
            issues = listOf(AuditIssueKind.MISSING_GENRE)
        )
    )
}
