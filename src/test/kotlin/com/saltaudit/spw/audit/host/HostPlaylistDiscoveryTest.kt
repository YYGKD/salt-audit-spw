package com.saltaudit.spw.audit.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * Live structural verification against a real SPW 1.19.3 installation.
 *
 * The test is skipped (not failed) on machines/CI without SPW installed. It intentionally uses
 * [HostPlaylistDiscovery.discover] (bytecode only) so it does not require SPW to be running.
 */
class HostPlaylistDiscoveryTest {

    private val spwArchive: Path = Path.of(
        "D:\\Program Files (x86)\\Steam\\steamapps\\common\\Salt Player for Windows\\app\\ffmpeg-x64.dll"
    )

    private fun requireArchive(): Path {
        assumeTrue("SPW 1.19.3 宿主包不存在，跳过真实字节码验证", Files.isRegularFile(spwArchive))
        return spwArchive
    }

    @Test
    fun discoversAllNativeRepositoriesAndMethods() {
        val targets = HostPlaylistDiscovery.discover(requireArchive())

        assertTrue(targets.playlistRepositoryClass.isNotBlank())
        assertTrue(targets.trackRepositoryClass.isNotBlank())
        assertNotEquals(targets.playlistRepositoryClass, targets.trackRepositoryClass)
        assertFalse(targets.playlistRepositoryClass.contains('$'))
        assertFalse(targets.trackRepositoryClass.contains('$'))

        assertMethodRef(targets.observeAllPlaylists)
        assertMethodRef(targets.observePlaylistWithTracks)
        assertMethodRef(targets.createPlaylist)
        assertMethodRef(targets.addTracksToPlaylist)
        assertMethodRef(targets.removeTracksFromPlaylist)
        assertMethodRef(targets.updatePlaylist)
        assertMethodRef(targets.deletePlaylist)
        assertMethodRef(targets.observeAllTracks)
        assertSingleton(targets.playlistSingletonGetter, targets.playlistSingletonInstanceField)
        assertSingleton(targets.trackSingletonGetter, targets.trackSingletonInstanceField)

        // observeAllPlaylists / observeAllTracks are Flow-returning no-arg flows.
        assertEquals("()Lkotlinx/coroutines/flow/Flow;", targets.observeAllPlaylists.descriptor)
        assertEquals("()Lkotlinx/coroutines/flow/Flow;", targets.observeAllTracks.descriptor)

        // observePlaylistWithTracks takes the playlist id (generic payload lives in Signature).
        assertEquals(
            "(Ljava/lang/String;)Lkotlinx/coroutines/flow/Flow;",
            targets.observePlaylistWithTracks.descriptor
        )

        // add/remove/update/delete must be callable with a standard Continuation.
        listOf(
            targets.addTracksToPlaylist,
            targets.removeTracksFromPlaylist,
            targets.updatePlaylist,
            targets.deletePlaylist
        ).forEach { ref ->
            assertEquals(
                "方法 ${ref.name} 应以标准 Continuation 结尾",
                "Lkotlin/coroutines/Continuation;",
                HostPlaylistDiscovery.lastParameterDescriptor(ref.descriptor)
            )
        }

        // Singleton getters are static zero-arg accessors returning the repository type
        // (or, for a Kotlin object, a static INSTANCE field).
        assertTrue(targets.playlistSingletonGetterStatic)
        assertTrue(targets.trackSingletonGetterStatic)
        targets.playlistSingletonGetter?.let {
            assertEquals("()L${targets.playlistRepositoryClass};", it.descriptor)
        }
        targets.trackSingletonGetter?.let {
            assertEquals("()L${targets.trackRepositoryClass};", it.descriptor)
        }
        if (targets.playlistSingletonGetter == null) {
            assertNotNull(targets.playlistSingletonInstanceField)
        }
        if (targets.trackSingletonGetter == null) {
            assertNotNull(targets.trackSingletonInstanceField)
        }
    }

    @Test
    fun createPlaylistContinuationCompatibilityIsHandledSafely() {
        val targets = HostPlaylistDiscovery.discover(requireArchive())

        val erasedLast = HostPlaylistDiscovery.lastParameterDescriptor(targets.createPlaylist.descriptor)
        assertEquals(
            "createPlaylistContinuationCompatible 必须与真实描述符一致",
            targets.createPlaylistContinuationCompatible,
            erasedLast == "Lkotlin/coroutines/Continuation;"
        )

        if (targets.createPlaylistContinuationCompatible) {
            // Direct invocation is safe; no DAO fallback required.
            assertEquals("Lkotlin/coroutines/Continuation;", erasedLast)
        } else {
            // SPW 1.19.3: R8 narrowed the parameter to a SuspendLambda subtype. A DAO-level
            // createPlaylist(title, description) must be available as the safe fallback.
            assertFalse(
                "窄化的 Continuation 参数必须不是标准 Continuation",
                erasedLast == "Lkotlin/coroutines/Continuation;"
            )
            val fallback = targets.createPlaylistFallback
            assertNotNull("未发现可安全调用的 DAO createPlaylist 回退方法", fallback)
            requireNotNull(fallback)

            assertEquals(
                "(Ljava/lang/String;Ljava/lang/String;Lkotlin/coroutines/Continuation;)Ljava/lang/Object;",
                fallback.descriptor
            )
            assertEquals(
                "Lkotlin/coroutines/Continuation;",
                HostPlaylistDiscovery.lastParameterDescriptor(fallback.descriptor)
            )
            assertNotEquals(targets.playlistRepositoryClass, fallback.owner)
            assertNotNull("DAO 回退方法必须能通过仓库字段取得 DAO 实例", targets.playlistDaoField)
        }
    }

    @Test
    fun observeAllTracksIsUnfilteredAllTracksQuery() {
        val targets = HostPlaylistDiscovery.discover(requireArchive())

        // TrackRepository exposes both observeAllTracks() and observeUnreadableTracks() with an
        // identical erased generic signature. The discovery must pick the unfiltered query.
        assertEquals("SELECT * FROM Track", targets.observeAllTracksQuery)
        assertFalse(targets.observeAllTracksQuery.orEmpty().contains("WHERE", ignoreCase = true))
    }

    @Test
    fun missingArchiveIsRejectedExplicitly() {
        val missing = Path.of(System.getProperty("java.io.tmpdir"), "salt-audit-missing-${System.nanoTime()}.jar")
        val error = runCatching { HostPlaylistDiscovery.discover(missing) }.exceptionOrNull()
        assertNotNull(error)
    }

    @Test
    fun parameterDescriptorParsingHandlesArraysAndPrimitives() {
        assertEquals(
            listOf("Ljava/lang/String;", "I", "[Ljava/util/List;", "J"),
            HostPlaylistDiscovery.parameterDescriptors("(Ljava/lang/String;I[Ljava/util/List;J)V")
        )
        assertEquals(
            "Lkotlin/coroutines/Continuation;",
            HostPlaylistDiscovery.lastParameterDescriptor(
                "(Ljava/lang/String;Lkotlin/coroutines/Continuation;)Ljava/lang/Object;"
            )
        )
        assertEquals(null, HostPlaylistDiscovery.lastParameterDescriptor("()V"))
    }

    private fun assertSingleton(
        getter: HostPlaylistDiscovery.MethodRef?,
        instanceField: String?
    ) {
        if (getter != null) {
            assertMethodRef(getter)
        } else {
            assertNotNull("单例既无访问器也无 INSTANCE 字段", instanceField)
        }
    }

    private fun assertMethodRef(ref: HostPlaylistDiscovery.MethodRef) {
        assertTrue("MethodRef owner 为空: $ref", ref.owner.isNotBlank())
        assertTrue("MethodRef name 为空: $ref", ref.name.isNotBlank())
        assertTrue("MethodRef descriptor 为空: $ref", ref.descriptor.isNotBlank())
        assertTrue("MethodRef descriptor 格式错误: $ref", ref.descriptor.startsWith("("))
    }
}
