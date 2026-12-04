package com.saltaudit.spw.audit.host

import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class WindowsExplorerOpenerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun resolvesShellPidlForPathWithSpacesCommasAndUnicode() {
        Assume.assumeTrue(WindowsExplorerOpener.isWindows())
        val dir = tempFolder.newFolder("测试 文件夹, 示例").toPath()
        val file = dir.resolve("歌手 - 示例曲目 (Hi-Res, 24bit).flac")
        Files.writeString(file, "dummy")

        assertTrue(
            "Expected Win32 ILCreateFromPathW to resolve PIDL for complex path: $file",
            WindowsExplorerOpener.canResolveShellPidl(file)
        )
    }
}
