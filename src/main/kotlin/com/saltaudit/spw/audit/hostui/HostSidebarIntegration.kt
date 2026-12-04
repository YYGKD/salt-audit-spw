@file:OptIn(
    androidx.compose.runtime.InternalComposeApi::class,
    com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class
)

package com.saltaudit.spw.audit.hostui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocal
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.saltaudit.spw.audit.PluginLog
import com.xuncorp.spw.workshop.api.PluginPermission
import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.hook.ComposableHook
import com.xuncorp.spw.workshop.api.hook.HookHandle
import com.xuncorp.spw.workshop.api.hook.MethodHook
import com.xuncorp.spw.workshop.api.hook.MethodHookParam
import com.xuncorp.spw.workshop.api.hook.UiHookCall
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.awt.EventQueue
import java.lang.invoke.MethodType
import java.lang.reflect.Method
import java.lang.reflect.Modifier as JavaModifier
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Integrates "盐检 · SaltAudit" natively inside SPW's left sidebar and right-side content pane,
 * keeping SPW's native sidebar, window frame, and bottom MiniPlayer completely intact.
 *
 * Uses `afterComposable` on `AppNavigation` inside its outer `BoxScope` container (never replacing
 * `AppNavigation` or retransforming `AppNavigationKt.Content`), so SPW's `SaveableStateHolder`
 * keys and scroll states are never disturbed or duplicated.
 *
 * Registers hooks SYNCHRONOUSLY inside `MainPlugin.start()` with a <2ms disk target cache so the
 * overlay is live from frame 1 on SPW startup.
 */
class HostSidebarIntegration(
    private val dataDir: Path,
    private val pluginVersion: String,
    private val sidebarLabelProvider: () -> String,
    private val sidebarEnabledProvider: () -> Boolean,
    private val embeddedContent: @Composable (isDarkTheme: Boolean, onClose: () -> Unit) -> Unit,
    private val onFallbackOpenStandalone: () -> Unit,
    private val onStatusChanged: (ready: Boolean, message: String) -> Unit
) : AutoCloseable {

    @Serializable
    private data class CachedUiTargets(
        val pluginVersion: String,
        val archiveSize: Long,
        val archiveMtimeMs: Long,
        val targets: HostAuditUiTargets
    )

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val cacheFile: Path = dataDir.resolve("host-ui-targets-v3.json")

    private val stopped = AtomicBoolean(false)
    private val handlesLock = Any()
    private val handles = ArrayList<HookHandle>()

    val embeddedActive: MutableState<Boolean> = mutableStateOf(false)
    val hostIsDark: MutableState<Boolean> = mutableStateOf(true)
    val pageHosted: MutableState<Boolean> = mutableStateOf(false)

    private val sidebarEnabledState: MutableState<Boolean> = mutableStateOf(sidebarEnabledProvider())
    private val sidebarLabelState: MutableState<String> = mutableStateOf(sidebarLabelProvider().ifBlank { "盐检" })

    @Volatile
    private var navigationReady: Boolean = false

    @Volatile
    private var activeBridge: PreparedBridge? = null

    @Volatile
    private var capturedNavigator: Any? = null

    @Volatile
    private var replayingNavigation: Boolean = false

    @Volatile
    private var invokingOwnSidebarRow: Boolean = false

    private val loggedHighlightSuppress = AtomicBoolean(false)

    fun updateSidebarConfig(enabled: Boolean, label: String) {
        runOnEdt {
            sidebarEnabledState.value = enabled
            sidebarLabelState.value = label.ifBlank { "盐检" }
            if (!enabled && embeddedActive.value) {
                embeddedActive.value = false
            }
        }
    }

    /**
     * Runs synchronously inside `MainPlugin.start()` so SPW installs the hooks BEFORE composing
     * the main window on startup. Uses disk target cache (<2ms) or filtered discovery (~450ms).
     */
    fun start() {
        if (!WorkshopApi.manager.isPermissionGranted(PluginPermission.CLASS_TRANSFORM)) {
            onStatusChanged(false, "未授予类变换 (CLASS_TRANSFORM) 权限，可使用独立窗口打开")
            return
        }
        try {
            val t0 = System.nanoTime()
            val archive = HostSidebarDiscovery.locateHostArchive()
            val (targets, cacheHit) = loadOrDiscoverTargets(archive)
            if (stopped.get()) return

            val loader = WorkshopApi.instance.javaClass.classLoader
            val bridge = PreparedBridge(targets, loader)
            installHooks(bridge)
            activeBridge = bridge

            val elapsedMs = (System.nanoTime() - t0) / 1_000_000
            val msg = if (navigationReady) {
                "已原生嵌入 SPW 左侧栏与主内容区（${if (cacheHit) "缓存秒载" else "结构发现"} ${elapsedMs}ms）"
            } else {
                "已嵌入 SPW 左侧栏入口（导航位点未匹配，可在设置中用独立窗口打开）"
            }
            PluginLog.info("HostSidebarIntegration ready in ${elapsedMs}ms (cacheHit=$cacheHit, navReady=$navigationReady)")
            onStatusChanged(true, msg)
        } catch (t: Throwable) {
            rollbackHandles()
            PluginLog.error("Failed to initialize HostSidebarIntegration", t)
            onStatusChanged(false, "左侧栏嵌入失败：${t.message ?: t::class.simpleName}")
        }
    }

    fun openWorkbench() {
        if (stopped.get()) return
        PluginLog.info("Sidebar entry clicked: navReady=$navigationReady, pageHosted=${pageHosted.value}")
        if (!navigationReady) {
            onFallbackOpenStandalone()
            return
        }

        runOnEdt {
            if (stopped.get()) return@runOnEdt
            collapseHostPlayerIfNeeded()
            if (pageHosted.value) {
                embeddedActive.value = true
            } else {
                // Only happens immediately after a hot-install/upgrade before restarting SPW once,
                // because the outer BoxScope lambda containing AppNavigation has already composed.
                runCatching {
                    WorkshopApi.ui.toast(
                        "盐检已就绪！首次安装或更新后请完全重启一次 SPW 即可在主界面原生内嵌打开",
                        WorkshopApi.Ui.ToastType.Warning
                    )
                }
            }
        }
    }

    fun closeEmbedded() {
        runOnEdt { embeddedActive.value = false }
    }

    private fun loadOrDiscoverTargets(archive: Path): Pair<HostAuditUiTargets, Boolean> {
        val size = runCatching { Files.size(archive) }.getOrDefault(-1L)
        val mtime = runCatching { Files.getLastModifiedTime(archive).toMillis() }.getOrDefault(-1L)

        if (Files.isRegularFile(cacheFile) && size > 0L) {
            val cached = runCatching {
                json.decodeFromString<CachedUiTargets>(Files.readString(cacheFile))
            }.getOrNull()
            if (cached != null &&
                cached.pluginVersion == pluginVersion &&
                cached.archiveSize == size &&
                cached.archiveMtimeMs == mtime
            ) {
                return cached.targets to true
            }
        }

        val discovered = HostSidebarDiscovery.discover(archive)
        if (size > 0L) {
            runCatching {
                Files.createDirectories(cacheFile.parent)
                val tmp = cacheFile.resolveSibling("${cacheFile.fileName}.tmp")
                Files.writeString(
                    tmp,
                    json.encodeToString(CachedUiTargets(pluginVersion, size, mtime, discovered))
                )
                Files.move(tmp, cacheFile, StandardCopyOption.REPLACE_EXISTING)
            }.onFailure {
                PluginLog.warn("Failed to cache host UI targets", it)
            }
        }
        return discovered to false
    }

    private fun collapseHostPlayerIfNeeded() {
        val nav = capturedNavigator ?: return
        val collapse = activeBridge?.navigation?.collapsePlayerMethod ?: return
        runCatching {
            replayingNavigation = true
            try {
                collapse.invoke(nav)
            } finally {
                replayingNavigation = false
            }
        }
    }

    private fun installHooks(bridge: PreparedBridge) {
        if (stopped.get() || !WorkshopApi.manager.isPermissionGranted(PluginPermission.CLASS_TRANSFORM)) return
        val registrar = WorkshopApi.hookRegistrar
        val installed = ArrayList<HookHandle>()

        try {
            // 1. Insert SaltAudit entry right below "音乐库" (MusicLibrary) in SPW's left sidebar
            val entrySite = bridge.targets.sidebar.entry
            installed += registrar.afterComposable(
                className = entrySite.target.className,
                methodName = entrySite.target.name,
                inClass = entrySite.callerClassName,
                parameterTypes = entrySite.target.beforeComposerParameters,
                priority = 28,
                content = object : ComposableHook() {
                    @Composable
                    override fun Content(call: UiHookCall) {
                        if (!sidebarEnabledState.value) return
                        val item = call.getArgument(0) ?: return
                        val routeName = bridge.routeGetter.invoke(item)?.javaClass?.name ?: return
                        if (routeName == "com.xuncorp.voxzen.ui.navigation.ScreenRoute\$MusicLibrary") {
                            val navLocal = bridge.navigation?.localNavigator
                            if (navLocal != null && capturedNavigator == null) {
                                val composer = currentComposer
                                val resolved = runCatching { composer.consume(navLocal) }.getOrNull()
                                if (resolved != null) {
                                    capturedNavigator = resolved
                                }
                            }

                            val label = sidebarLabelState.value.ifBlank { "盐检" }
                            val isSelected = embeddedActive.value
                            val style = bridge.sidebarStyleLocal.current
                            val inferredDark = remember(style) {
                                val normalColor = bridge.sidebarIconColor(style, active = false)
                                val lum = 0.2126f * normalColor.red + 0.7152f * normalColor.green + 0.0722f * normalColor.blue
                                lum > 0.45f
                            }
                            SideEffect {
                                if (hostIsDark.value != inferredDark) {
                                    hostIsDark.value = inferredDark
                                }
                            }
                            val iconTint = remember(style, isSelected) {
                                resolveOwnIconColor(bridge, style, active = isSelected)
                            }
                            val modifier = Modifier
                                .semantics {
                                    contentDescription = label
                                    selected = isSelected
                                }
                                .clickable { openWorkbench() }
                            val icon: @Composable BoxScope.() -> Unit = {
                                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                    AuditSidebarIcon(color = iconTint)
                                }
                            }
                            invokeOwnSidebarRow(
                                bridge = bridge,
                                label = label,
                                isSelected = isSelected,
                                modifier = modifier,
                                icon = icon,
                                composer = currentComposer
                            )
                        }
                    }
                }
            )

            // 1b. Suppress host sidebar highlight (gray background pill & left blue indicator bar)
            // while SaltAudit is active.
            // Note: SPW 1.20.0's R8-optimized WorkshopMethodAdvice returns the JVM zero value when
            // MethodHookParam.setResult(...) skips the original method:
            //   - backgroundColor(Boolean, Boolean): Long -> 0L == Compose Color.Transparent (hides gray pill)
            //   - showIndicator(): Boolean               -> false (hides blue indicator bar)
            // We intentionally do NOT skip TextStyle (would return null -> NPE) or contentColor (0L -> invisible text).
            runCatching {
                var hookedCount = 0
                val bgMethod = bridge.styleBackgroundMethod
                if (bgMethod != null) {
                    installed += registrar.hookMethod(
                        className = bgMethod.declaringClass.name,
                        methodName = bgMethod.name,
                        parameterTypes = bgMethod.parameterTypes.map { it.name },
                        callback = object : MethodHook(60) {
                            override fun before(call: MethodHookParam) {
                                if (invokingOwnSidebarRow) return
                                // Always read embeddedActive.value inside sidebarRowMethod so every host
                                // sidebar row's Compose recompose scope subscribes to enter/exit transitions.
                                val active = embeddedActive.value
                                if (!active) return
                                val args = call.args
                                if (args.isNotEmpty() && args[0] == true) {
                                    call.setResult(0L)
                                    if (loggedHighlightSuppress.compareAndSet(false, true)) {
                                        PluginLog.info("Host sidebar active highlight suppressed cleanly")
                                    }
                                }
                            }
                        }
                    )
                    hookedCount++
                }

                val indicatorMethod = bridge.styleIndicatorMethod
                if (indicatorMethod != null) {
                    installed += registrar.hookMethod(
                        className = indicatorMethod.declaringClass.name,
                        methodName = indicatorMethod.name,
                        parameterTypes = emptyList(),
                        callback = object : MethodHook(60) {
                            override fun before(call: MethodHookParam) {
                                if (invokingOwnSidebarRow) return
                                val active = embeddedActive.value
                                if (active) {
                                    call.setResult(false)
                                }
                            }
                        }
                    )
                    hookedCount++
                }
                PluginLog.info(
                    "Sidebar single-selection highlight hook active (bgHook=${bgMethod != null}, indicatorHook=${indicatorMethod != null}, total=$hookedCount)"
                )
            }.onFailure { err ->
                PluginLog.warn("Optional host sidebar highlight suppression hook skipped", err)
            }

            // 2. Append SaltAudit overlay inside the outer BoxScope right after AppNavigation.
            // Never replaces AppNavigation or touches AppNavigationKt.Content, keeping SaveableStateHolder 100% intact.
            val nav = bridge.navigation
            if (nav != null) {
                for (trigger in nav.targets.navigationTriggers) {
                    installed += registrar.hookMethod(
                        className = trigger.className,
                        methodName = trigger.name,
                        parameterTypes = trigger.parameters,
                        callback = object : MethodHook(75) {
                            override fun before(call: MethodHookParam) {
                                if (!replayingNavigation && embeddedActive.value) {
                                    embeddedActive.value = false
                                }
                            }
                        }
                    )
                }

                val pageSite = nav.targets.pageSite
                installed += registrar.afterComposable(
                    className = pageSite.target.className,
                    methodName = pageSite.target.name,
                    inClass = pageSite.callerClassName,
                    parameterTypes = pageSite.target.beforeComposerParameters,
                    priority = 65,
                    content = object : ComposableHook() {
                        @Composable
                        override fun Content(call: UiHookCall) {
                            SideEffect {
                                if (!pageHosted.value) {
                                    pageHosted.value = true
                                    PluginLog.info("Embedded AppNavigation BoxScope overlay is live")
                                }
                            }
                            if (embeddedActive.value) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .pointerInput(Unit) {}
                                ) {
                                    embeddedContent(hostIsDark.value) {
                                        embeddedActive.value = false
                                    }
                                }
                            }
                        }
                    }
                )
                navigationReady = true
            }

            synchronized(handlesLock) {
                if (stopped.get()) {
                    installed.asReversed().forEach { runCatching { it.close() } }
                    navigationReady = false
                } else {
                    handles.addAll(installed)
                }
            }
        } catch (t: Throwable) {
            installed.asReversed().forEach { runCatching { it.close() } }
            navigationReady = false
            throw t
        }
    }

    private fun resolveOwnIconColor(bridge: PreparedBridge, style: Any?, active: Boolean): Color {
        invokingOwnSidebarRow = true
        return try {
            bridge.sidebarIconColor(style, active = active)
        } finally {
            invokingOwnSidebarRow = false
        }
    }

    private fun invokeOwnSidebarRow(
        bridge: PreparedBridge,
        label: String,
        isSelected: Boolean,
        modifier: Modifier,
        icon: @Composable BoxScope.() -> Unit,
        composer: androidx.compose.runtime.Composer
    ) {
        invokingOwnSidebarRow = true
        try {
            bridge.sidebarRowMethod.invoke(
                null,
                label,
                isSelected,
                null,
                false,
                modifier,
                null,
                null,
                icon,
                composer,
                0,
                108
            )
        } finally {
            invokingOwnSidebarRow = false
        }
    }

    private fun runOnEdt(block: () -> Unit) {
        if (EventQueue.isDispatchThread()) block() else EventQueue.invokeLater(block)
    }

    private fun rollbackHandles() {
        val copy = synchronized(handlesLock) {
            val list = handles.toList()
            handles.clear()
            navigationReady = false
            pageHosted.value = false
            activeBridge = null
            capturedNavigator = null
            list
        }
        copy.asReversed().forEach { runCatching { it.close() } }
    }

    override fun close() {
        stopped.set(true)
        val hasAny = synchronized(handlesLock) { handles.isNotEmpty() }
        if (!hasAny && !embeddedActive.value) return
        if (EventQueue.isDispatchThread()) {
            embeddedActive.value = false
            rollbackHandles()
        } else {
            runCatching {
                EventQueue.invokeAndWait {
                    embeddedActive.value = false
                    rollbackHandles()
                }
            }.onFailure {
                embeddedActive.value = false
                rollbackHandles()
            }
        }
    }

    private class PreparedNavigation(
        val targets: HostNavigationTargets,
        val localNavigator: CompositionLocal<*>?,
        val collapsePlayerMethod: Method?
    )

    private class PreparedBridge(
        val targets: HostAuditUiTargets,
        private val loader: ClassLoader
    ) {
        val sidebarRowMethod: Method = reflectMethod(targets.sidebar.control)
        val routeGetter: Method = reflectMethod(targets.sidebar.routeGetter)

        private val styleOwner = sidebarRowMethod.declaringClass
        private val styleType: Class<*> = styleOwner.declaredMethods.single {
            JavaModifier.isStatic(it.modifiers) &&
                it.parameterTypes.toList() == listOf(androidx.compose.runtime.Composer::class.java) &&
                !it.returnType.isPrimitive
        }.returnType

        @Suppress("UNCHECKED_CAST")
        val sidebarStyleLocal: ProvidableCompositionLocal<Any?> = styleOwner.declaredMethods.single {
            JavaModifier.isStatic(it.modifiers) &&
                it.parameterCount == 0 &&
                it.returnType == ProvidableCompositionLocal::class.java
        }.invoke(null) as ProvidableCompositionLocal<Any?>

        private val styleColor = styleType.declaredMethods.single {
            it.parameterTypes.toList() == listOf(Boolean::class.javaPrimitiveType) &&
                it.returnType == Long::class.javaPrimitiveType
        }

        // Unique (Boolean, Boolean) -> Long method on styleType returning the item background Color.
        val styleBackgroundMethod: Method? = styleType.declaredMethods.firstOrNull { m ->
            !JavaModifier.isStatic(m.modifiers) &&
                !m.isSynthetic &&
                !m.isBridge &&
                m.parameterTypes.toList() == listOf(Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType) &&
                m.returnType == Long::class.javaPrimitiveType
        }?.also { it.trySetAccessible() }

        // Unique () -> Boolean method on styleType controlling the left blue selection indicator bar.
        val styleIndicatorMethod: Method? = styleType.declaredMethods.firstOrNull { m ->
            !JavaModifier.isStatic(m.modifiers) &&
                !m.isSynthetic &&
                !m.isBridge &&
                m.parameterCount == 0 &&
                m.returnType == Boolean::class.javaPrimitiveType
        }?.also { it.trySetAccessible() }

        val navigation: PreparedNavigation? = targets.navigation?.let { nav ->
            runCatching {
                reflectMethod(nav.pageSite.target)
                Class.forName(nav.pageSite.callerClassName, false, loader)
                val localNav = nav.navigatorLocalField?.let { fk ->
                    runCatching {
                        val f = Class.forName(fk.owner.replace('/', '.'), false, loader)
                            .getDeclaredField(fk.name)
                            .also { it.trySetAccessible() }
                        f.get(null) as? CompositionLocal<*>
                    }.getOrNull()
                }
                val collapseMethod = nav.navigatorCollapsePlayerMethod?.let { mk ->
                    runCatching { reflectMethod(mk) }.getOrNull()
                }
                PreparedNavigation(
                    targets = nav,
                    localNavigator = localNav,
                    collapsePlayerMethod = collapseMethod
                )
            }.getOrNull()
        }

        init {
            reflectMethod(targets.sidebar.entry.target)
            Class.forName(targets.sidebar.entry.callerClassName, false, loader)
        }

        fun sidebarIconColor(style: Any?, active: Boolean): Color {
            if (style == null || !styleType.isInstance(style)) return Color(0xFF94A3B8)
            val rawLong = styleColor.invoke(style, active) as? Long ?: return Color(0xFF94A3B8)
            return Color(rawLong.toULong())
        }

        private fun reflectMethod(key: HostMethodKey): Method {
            val mt = MethodType.fromMethodDescriptorString(key.descriptor, loader)
            return Class.forName(key.className, false, loader)
                .getDeclaredMethod(key.name, *mt.parameterArray())
                .also { it.trySetAccessible() }
        }
    }
}

/**
 * Crisp 5-bar audio spectrum vector icon for SPW's left sidebar.
 */
@Composable
private fun AuditSidebarIcon(color: Color) {
    Canvas(modifier = Modifier.size(16.dp)) {
        val w = size.width
        val h = size.height
        val stroke = 1.65.dp.toPx()
        val bars = floatArrayOf(0.32f, 0.72f, 0.92f, 0.56f, 0.28f)
        val xs = floatArrayOf(0.14f, 0.32f, 0.50f, 0.68f, 0.86f)
        for (i in bars.indices) {
            val half = (h * bars[i] * 0.42f)
            val cy = h * 0.50f
            drawLine(
                color = color,
                start = Offset(w * xs[i], cy - half),
                end = Offset(w * xs[i], cy + half),
                strokeWidth = stroke,
                cap = StrokeCap.Round
            )
        }
    }
}
