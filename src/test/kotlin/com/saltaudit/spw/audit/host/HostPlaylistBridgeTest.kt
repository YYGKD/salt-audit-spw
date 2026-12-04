package com.saltaudit.spw.audit.host

import com.saltaudit.spw.audit.model.AuditedTrack
import com.saltaudit.spw.audit.model.SmartPlaylistDefinition
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * Verifies the bridge's fail-safe contract: when the host archive cannot be discovered, every
 * API degrades gracefully and smart-playlist sync still produces a usable M3U8 file.
 */
class HostPlaylistBridgeTest {

    @Test
    fun syncFallsBackToM3u8WhenNativeBridgeIsUnavailable() = runBlocking {
        val root = Files.createTempDirectory("salt-audit-bridge-")
        try {
            val missingArchive = root.resolve("missing-host.dll")
            val (ready, status) = HostPlaylistBridge.initialize(missingArchive)
            // Another test or a live host may have connected the singleton first; then this
            // specific fallback scenario is not applicable.
            org.junit.Assume.assumeFalse(
                "原生桥接已被外部初始化，跳过降级路径测试",
                HostPlaylistBridge.isNativePlaylistReady()
            )
            assertFalse("宿主包不存在时必须降级为未就绪", ready)
            assertTrue(status.isNotBlank())

            assertFalse(HostPlaylistBridge.isNativePlaylistReady())
            assertTrue(HostPlaylistBridge.loadEnrichedHostTracks().isEmpty())
            assertTrue(HostPlaylistBridge.listNativePlaylists().isEmpty())

            val definition = SmartPlaylistDefinition(id = "bridge-test", name = "桥接降级测试")
            val result = HostPlaylistBridge.syncSmartPlaylist(
                definition = definition,
                matchedTracks = listOf(sampleTrack()),
                m3u8Dir = root.resolve("playlists")
            )

            assertFalse(result.nativeSynced)
            assertEquals("bridge-test", result.definitionId)
            assertEquals(1, result.matchedCount)
            assertNotNull("降级时必须仍导出 M3U8", result.m3u8Path)
            assertTrue(result.message.contains("M3U8"))
            assertTrue(Files.isRegularFile(Path.of(result.m3u8Path!!)))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun queryListenPlayCountsReadsRoomUseConnectionAndResolvesWithoutDoubleCounting() = runBlocking {
        val rows = listOf(
            Triple<String?, String?, Long>("track-a", "hash-a", 3L),
            Triple<String?, String?, Long>("track-old-a", "hash-a", 2L),
            Triple<String?, String?, Long>("track-b", null, 4L),
            Triple<String?, String?, Long>(null, "hash-only", 5L)
        )
        val fakeDb = FakeRoomDatabase(rows)

        val counts = HostPlaylistBridge.queryListenPlayCountsFromDatabase(fakeDb)
        assertTrue(fakeDb.usedReadOnly)
        assertTrue(fakeDb.executedSql.contains("FROM Listen"))

        // track-a has 3 by trackId, and 3+2=5 by hash-a -> maxOf(3, 5) = 5 (never 8!)
        assertEquals(5, counts.resolve("track-a", "hash-a", legacyPlayCount = 0))
        // track-b has null audioHash -> matched by trackId = 4
        assertEquals(4, counts.resolve("track-b", "", legacyPlayCount = 0))
        // brand new track id with matching audioHash -> matched by hash = 5
        assertEquals(5, counts.resolve("track-migrated", "hash-only", legacyPlayCount = 0))
        // unplayed track stays 0, or respects legacy Track.playCount if greater
        assertEquals(0, counts.resolve("track-never", "hash-never", legacyPlayCount = 0))
        assertEquals(2, counts.resolve("track-never", "hash-never", legacyPlayCount = 2))
    }

    private class FakeSQLiteStatement(
        private val rows: List<Triple<String?, String?, Long>>
    ) {
        private var idx = -1

        fun step(): Boolean {
            idx++
            return idx < rows.size
        }

        fun isNull(col: Int): Boolean = when (col) {
            0 -> rows[idx].first == null
            1 -> rows[idx].second == null
            else -> false
        }

        fun getText(col: Int): String = when (col) {
            0 -> rows[idx].first ?: ""
            1 -> rows[idx].second ?: ""
            else -> ""
        }

        fun getLong(col: Int): Long = if (col == 2) rows[idx].third else 0L
    }

    private class FakePooledConnection(
        private val rows: List<Triple<String?, String?, Long>>,
        private val onSql: (String) -> Unit
    ) {
        suspend fun <R> usePrepared(sql: String, block: (Any) -> R): R {
            delay(1)
            onSql(sql)
            return block(FakeSQLiteStatement(rows))
        }
    }

    private class FakeRoomDatabase(
        private val rows: List<Triple<String?, String?, Long>>
    ) {
        var usedReadOnly: Boolean = false
        var executedSql: String = ""

        suspend fun <R> useConnection(isReadOnly: Boolean, block: suspend (Any) -> R): R {
            delay(1)
            usedReadOnly = isReadOnly
            return block(FakePooledConnection(rows) { executedSql = it })
        }
    }

    private fun assertEquals(expected: Any?, actual: Any?) =
        org.junit.Assert.assertEquals(expected, actual)

    private fun sampleTrack() = AuditedTrack(
        trackId = "t1",
        path = "C:\\Music\\t1.flac",
        fileSize = 10L * 1024 * 1024,
        fileModifiedTime = 0L,
        title = "Test",
        artist = "Tester",
        album = "Album",
        albumArtist = "Tester",
        genre = "Pop",
        year = 2024,
        trackNumber = 1,
        durationMs = 180_000L,
        isFavorite = false,
        readable = true
    )
}
