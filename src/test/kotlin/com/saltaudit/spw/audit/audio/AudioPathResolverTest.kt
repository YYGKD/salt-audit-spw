package com.saltaudit.spw.audit.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assume
import org.junit.Test

class AudioPathResolverTest {

    @Test
    fun resolvesWindowsSmbFileUriToUncPath() {
        Assume.assumeTrue(System.getProperty("os.name").lowercase().contains("win"))
        val raw = "file://192.0.2.10/nas/Music/Artist/Artist - 示例歌曲.flac"
        val normalized = AudioPathResolver.normalizePathString(raw)
        assertEquals("\\\\192.0.2.10\\nas\\Music\\Artist\\Artist - 示例歌曲.flac", normalized)
        assertNotNull(AudioPathResolver.toLocalPath(raw))
    }

    @Test
    fun resolvesWindowsLocalDriveFileUriWithSpacesAndPercent() {
        Assume.assumeTrue(System.getProperty("os.name").lowercase().contains("win"))
        val raw = "file:///D:/Music/100% Love/01%20Test%20Track.flac"
        val normalized = AudioPathResolver.normalizePathString(raw)
        assertEquals("D:\\Music\\100% Love\\01 Test Track.flac", normalized)
        assertNotNull(AudioPathResolver.toLocalPath(raw))
    }

    @Test
    fun preservesPlainWindowsPath() {
        Assume.assumeTrue(System.getProperty("os.name").lowercase().contains("win"))
        val raw = "C:\\Music\\Album\\Track.wav"
        assertEquals(raw, AudioPathResolver.normalizePathString(raw))
    }
}
