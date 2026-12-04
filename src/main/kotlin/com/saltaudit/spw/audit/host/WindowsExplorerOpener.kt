package com.saltaudit.spw.audit.host

import com.saltaudit.spw.audit.PluginLog
import java.awt.Desktop
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Reliable Windows Explorer file reveal helper.
 *
 * Uses Win32 `SHOpenFolderAndSelectItems` (`ole32.dll` + `shell32.dll`) via Java 25 FFM so
 * SMB/NAS UNC paths (`\\host\share\...`), spaces, commas, and Unicode filenames are selected
 * accurately without `explorer.exe`'s broken command-line quoting parser falling back to "Documents".
 */
internal object WindowsExplorerOpener {

    private const val COINIT_APARTMENTTHREADED = 0x2
    private const val S_OK = 0
    private const val S_FALSE = 1

    private class NativeHandles(
        val coInitializeEx: MethodHandle,
        val coUninitialize: MethodHandle,
        val ilCreateFromPathW: MethodHandle,
        val shOpenFolderAndSelectItems: MethodHandle,
        val ilFree: MethodHandle
    )

    private val nativeHandles: NativeHandles? by lazy { loadNativeHandles() }

    fun isWindows(): Boolean =
        System.getProperty("os.name").lowercase().contains("win")

    fun revealPath(target: Path): Boolean {
        val absolute = target.toAbsolutePath()
        val exists = Files.exists(absolute)
        val fallbackDir = absolute.parent?.takeIf { Files.exists(it) }

        if (isWindows()) {
            if (exists) {
                if (selectWithShellApi(absolute)) return true
                // Fallback: pass "/select," and the path as TWO separate args so ProcessBuilder
                // never wraps the "/select," switch inside quotes when the path contains spaces.
                return runCatching {
                    ProcessBuilder("explorer.exe", "/select,", absolute.toString()).start()
                    true
                }.onFailure {
                    PluginLog.warn("explorer.exe fallback failed for $absolute", it)
                }.getOrDefault(false)
            }
            if (fallbackDir != null) {
                return runCatching {
                    ProcessBuilder("explorer.exe", fallbackDir.toString()).start()
                    true
                }.onFailure {
                    PluginLog.warn("explorer.exe folder fallback failed for $fallbackDir", it)
                }.getOrDefault(false)
            }
            return false
        }

        if (Desktop.isDesktopSupported()) {
            val dir = if (Files.isDirectory(absolute)) absolute else fallbackDir
            if (dir != null && Files.exists(dir)) {
                return runCatching {
                    Desktop.getDesktop().open(dir.toFile())
                    true
                }.getOrDefault(false)
            }
        }
        return false
    }

    /**
     * Verifies Win32 `ILCreateFromPathW` can construct a valid PIDL for [path] (used by unit tests
     * without popping open an Explorer window).
     */
    internal fun canResolveShellPidl(path: Path): Boolean {
        if (!isWindows()) return false
        val handles = nativeHandles ?: return false
        return runOnStaThread {
            Arena.ofConfined().use { arena ->
                val wide = allocateWideString(arena, path.toAbsolutePath().toString())
                val pidl = handles.ilCreateFromPathW.invokeExact(wide) as MemorySegment
                if (pidl == MemorySegment.NULL || pidl.address() == 0L) {
                    false
                } else {
                    handles.ilFree.invokeExact(pidl)
                    true
                }
            }
        }
    }

    private fun selectWithShellApi(absolutePath: Path): Boolean {
        val handles = nativeHandles ?: return false
        return runOnStaThread {
            Arena.ofConfined().use { arena ->
                val wide = allocateWideString(arena, absolutePath.toString())
                val pidl = handles.ilCreateFromPathW.invokeExact(wide) as MemorySegment
                if (pidl == MemorySegment.NULL || pidl.address() == 0L) {
                    PluginLog.warn("ILCreateFromPathW returned NULL for: $absolutePath")
                    return@runOnStaThread false
                }
                try {
                    val hr = handles.shOpenFolderAndSelectItems.invokeExact(
                        pidl,
                        0,
                        MemorySegment.NULL,
                        0
                    ) as Int
                    if (hr < 0) {
                        PluginLog.warn("SHOpenFolderAndSelectItems failed (hr=0x${hr.toUInt().toString(16)}) for: $absolutePath")
                        false
                    } else {
                        true
                    }
                } finally {
                    handles.ilFree.invokeExact(pidl)
                }
            }
        }
    }

    private fun runOnStaThread(block: () -> Boolean): Boolean {
        val handles = nativeHandles ?: return false
        val ok = AtomicBoolean(false)
        val latch = CountDownLatch(1)
        val worker = Thread({
            var shouldUninit = false
            try {
                val hr = handles.coInitializeEx.invokeExact(MemorySegment.NULL, COINIT_APARTMENTTHREADED) as Int
                shouldUninit = (hr == S_OK || hr == S_FALSE)
                ok.set(block())
            } catch (t: Throwable) {
                PluginLog.warn("Win32 Shell API call failed", t)
            } finally {
                if (shouldUninit) {
                    runCatching { handles.coUninitialize.invokeExact() }
                }
                latch.countDown()
            }
        }, "SaltAudit-ShellReveal").apply { isDaemon = true }
        worker.start()
        latch.await(8, TimeUnit.SECONDS)
        return ok.get()
    }

    private fun allocateWideString(arena: Arena, value: String): MemorySegment {
        val bytes = (value + "\u0000").toByteArray(StandardCharsets.UTF_16LE)
        val seg = arena.allocate(bytes.size.toLong(), 2L)
        MemorySegment.copy(bytes, 0, seg, ValueLayout.JAVA_BYTE, 0L, bytes.size)
        return seg
    }

    private fun loadNativeHandles(): NativeHandles? {
        if (!isWindows()) return null
        return runCatching {
            val linker = Linker.nativeLinker()
            val ole32 = SymbolLookup.libraryLookup("ole32.dll", Arena.global())
            val shell32 = SymbolLookup.libraryLookup("shell32.dll", Arena.global())

            val coInitializeEx = linker.downcallHandle(
                ole32.find("CoInitializeEx").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT)
            )
            val coUninitialize = linker.downcallHandle(
                ole32.find("CoUninitialize").orElseThrow(),
                FunctionDescriptor.ofVoid()
            )
            val ilCreateFromPathW = linker.downcallHandle(
                shell32.find("ILCreateFromPathW").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS)
            )
            val shOpenFolderAndSelectItems = linker.downcallHandle(
                shell32.find("SHOpenFolderAndSelectItems").orElseThrow(),
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS,
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS,
                    ValueLayout.JAVA_INT
                )
            )
            val ilFree = linker.downcallHandle(
                shell32.find("ILFree").orElseThrow(),
                FunctionDescriptor.ofVoid(ValueLayout.ADDRESS)
            )

            NativeHandles(
                coInitializeEx = coInitializeEx,
                coUninitialize = coUninitialize,
                ilCreateFromPathW = ilCreateFromPathW,
                shOpenFolderAndSelectItems = shOpenFolderAndSelectItems,
                ilFree = ilFree
            )
        }.onFailure {
            PluginLog.warn("Unable to bind Win32 Shell FFM handles; will use explorer.exe fallback", it)
        }.getOrNull()
    }
}
