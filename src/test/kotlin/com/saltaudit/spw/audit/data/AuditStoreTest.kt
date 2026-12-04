package com.saltaudit.spw.audit.data

import com.saltaudit.spw.audit.model.SmartPlaylistDefinition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class AuditStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `missing playlist file returns Missing`() {
        val store = AuditStore(tempFolder.newFolder("missing").toPath())
        val result = store.loadSmartPlaylistsResult()
        assertEquals(AuditStore.PlaylistLoadResult.Missing, result)
    }

    @Test
    fun `v1 file omitting schemaVersion migrates builtin presets from 500 to unlimited`() {
        val dir = tempFolder.newFolder("migrate-no-ver").toPath()
        val raw = """
            {
              "definitions": [
                {
                  "id": "preset-hires",
                  "name": "真 Hi-Res 无损精选",
                  "maxTracks": 500,
                  "isBuiltInPreset": true
                },
                {
                  "id": "custom-1",
                  "name": "自定义 500 首",
                  "maxTracks": 500,
                  "isBuiltInPreset": false
                },
                {
                  "id": "preset-custom-cap",
                  "name": "用户改过上限的预设",
                  "maxTracks": 120,
                  "isBuiltInPreset": true
                }
              ]
            }
        """.trimIndent()
        Files.writeString(dir.resolve("smart-playlists-v1.json"), raw)

        val store = AuditStore(dir)
        val result = store.loadSmartPlaylistsResult()
        assertTrue(result is AuditStore.PlaylistLoadResult.Loaded)
        val defs = (result as AuditStore.PlaylistLoadResult.Loaded).definitions
        assertEquals(3, defs.size)
        assertEquals(0, defs.first { it.id == "preset-hires" }.maxTracks)
        assertEquals(500, defs.first { it.id == "custom-1" }.maxTracks)
        assertEquals(120, defs.first { it.id == "preset-custom-cap" }.maxTracks)

        // Verify migrated file was persisted with schemaVersion 2.
        val persisted = Files.readString(dir.resolve("smart-playlists-v1.json"))
        assertTrue(persisted.contains("\"schemaVersion\": 2"))
    }

    @Test
    fun `corrupt playlist file creates backup and does not wipe original`() {
        val dir = tempFolder.newFolder("corrupt").toPath()
        val brokenJson = "{ \"schemaVersion\": 2, \"definitions\": [ { broken "
        val file = dir.resolve("smart-playlists-v1.json")
        Files.writeString(file, brokenJson)

        val store = AuditStore(dir)
        val result = store.loadSmartPlaylistsResult()
        assertTrue(result is AuditStore.PlaylistLoadResult.Corrupted)
        val corrupted = result as AuditStore.PlaylistLoadResult.Corrupted
        assertNotNull(corrupted.backupPath)
        assertTrue(Files.isRegularFile(corrupted.backupPath!!))
        assertEquals(brokenJson, Files.readString(corrupted.backupPath))
        assertEquals(brokenJson, Files.readString(file))
    }

    @Test
    fun `saveSmartPlaylists writes schemaVersion 2 and roundtrips unlimited maxTracks`() {
        val dir = tempFolder.newFolder("roundtrip").toPath()
        val store = AuditStore(dir)
        val def = SmartPlaylistDefinition(id = "p1", name = "无限歌单", maxTracks = 0)
        store.saveSmartPlaylists(listOf(def))

        val loaded = store.loadSmartPlaylistsResult()
        assertTrue(loaded is AuditStore.PlaylistLoadResult.Loaded)
        assertEquals(listOf(def), (loaded as AuditStore.PlaylistLoadResult.Loaded).definitions)
    }
}
