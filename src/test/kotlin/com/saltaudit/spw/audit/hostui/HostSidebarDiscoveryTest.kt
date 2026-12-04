package com.saltaudit.spw.audit.hostui

import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

class HostSidebarDiscoveryTest {

    @Test
    fun discoverRealSpw1193SidebarAndNavigationTargets() {
        val spwJar = Path.of(
            "D:\\Program Files (x86)\\Steam\\steamapps\\common\\Salt Player for Windows\\app\\ffmpeg-x64.dll"
        )
        Assume.assumeTrue("Local SPW 1.19.3 installation not present", Files.isRegularFile(spwJar))

        val targets = HostSidebarDiscovery.discover(spwJar)
        assertTrue(targets.sidebar.entry.target.name.isNotBlank())
        assertTrue(targets.sidebar.control.name.isNotBlank())
        assertTrue(targets.sidebar.routeGetter.name.isNotBlank())

        val nav = targets.navigation
        assertTrue("Expected navigation content pane target to be discovered", nav != null)
        assertTrue("Expected at least one Navigator trigger", nav!!.navigationTriggers.isNotEmpty())
        assertTrue("Expected LocalNavigator field", nav.navigatorLocalField != null)
        assertTrue("Expected Navigator.collapsePlayer method", nav.navigatorCollapsePlayerMethod != null)
    }
}
