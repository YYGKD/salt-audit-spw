package com.saltaudit.spw.audit.host

import com.saltaudit.spw.audit.model.AuditedTrack
import com.saltaudit.spw.audit.model.SmartPlaylistDefinition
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
