package com.saltaudit.spw.audit.hostui

import com.xuncorp.spw.workshop.api.WorkshopApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import java.lang.classfile.ClassFile
import java.lang.classfile.instruction.FieldInstruction
import java.lang.classfile.instruction.InvokeInstruction
import java.lang.constant.MethodTypeDesc
import java.net.JarURLConnection
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarFile

@Serializable
data class HostMethodKey(
    val owner: String,
    val name: String,
    val descriptor: String
) {
    val className: String get() = owner.replace('/', '.')

    @Transient
    val parameters: List<String> =
        MethodTypeDesc.ofDescriptor(descriptor).parameterList().map { toJvmBinaryName(it.descriptorString()) }

    @Transient
    val beforeComposerParameters: List<String> = run {
        val composerIdx = parameters.indexOf("androidx.compose.runtime.Composer")
        if (composerIdx >= 0) parameters.subList(0, composerIdx) else parameters
    }

    @Transient
    val returnDescriptor: String = MethodTypeDesc.ofDescriptor(descriptor).returnType().descriptorString()

    companion object {
        fun toJvmBinaryName(desc: String): String = when (desc) {
            "Z" -> "boolean"
            "B" -> "byte"
            "C" -> "char"
            "S" -> "short"
            "I" -> "int"
            "J" -> "long"
            "F" -> "float"
            "D" -> "double"
            "V" -> "void"
            else -> if (desc.startsWith("L") && desc.endsWith(";")) {
                desc.substring(1, desc.length - 1).replace('/', '.')
            } else {
                desc.replace('/', '.')
            }
        }
    }
}

@Serializable
data class HostSiteKey(
    val target: HostMethodKey,
    val callerOwner: String
) {
    val callerClassName: String get() = callerOwner.replace('/', '.')
}

@Serializable
data class HostFieldKey(
    val owner: String,
    val name: String,
    val descriptor: String
)

@Serializable
data class HostSidebarTargets(
    val entry: HostSiteKey,
    val control: HostMethodKey,
    val routeGetter: HostMethodKey
)

@Serializable
data class HostNavigationTargets(
    val pageSite: HostSiteKey,
    val navigationTriggers: List<HostMethodKey>,
    val navigatorLocalField: HostFieldKey? = null,
    val navigatorCollapsePlayerMethod: HostMethodKey? = null
)

@Serializable
data class HostAuditUiTargets(
    val sidebar: HostSidebarTargets,
    val navigation: HostNavigationTargets?
)

/**
 * Structural bytecode discovery over SPW's host JAR using JDK 25's ClassFile API.
 * Avoids hardcoding obfuscated names so hooks survive SPW updates across Windows and Linux.
 */
object HostSidebarDiscovery {

    private const val COMPOSE_ZERO_ARG = "(Landroidx/compose/runtime/Composer;I)V"
    private const val NAV_STACK = "Landroidx/navigation3/runtime/NavBackStack;"

    // SPW's own UI classes live under com/xuncorp/voxzen/ or R8-repackaged androidx/compose/ui/.
    private fun isCandidateEntry(name: String): Boolean {
        if (!name.endsWith(".class") || name.startsWith("META-INF/")) return false
        return name.startsWith("com/xuncorp/voxzen/") || name.startsWith("androidx/compose/ui/")
    }

    private data class MethodBody(
        val method: HostMethodKey,
        val flags: Int,
        val calls: List<HostMethodKey>,
        val fieldReads: List<HostFieldKey>
    ) {
        val isStatic: Boolean get() = (flags and 0x0008) != 0
        val isPublic: Boolean get() = (flags and 0x0001) != 0
    }

    fun locateHostArchive(): Path {
        val hostClass = WorkshopApi.instance.javaClass
        val location = hostClass.protectionDomain?.codeSource?.location
        if (location?.protocol == "file") {
            return Path.of(location.toURI())
        }
        val resName = hostClass.name.replace('.', '/') + ".class"
        val res = hostClass.getResource("/$resName")
        if (res?.protocol == "jar") {
            val conn = res.openConnection() as JarURLConnection
            conn.useCaches = false
            val archive = conn.jarFileURL
            if (archive.protocol == "file") return Path.of(archive.toURI())
        }
        error("无法定位 SPW 宿主程序集: ${hostClass.name}")
    }

    fun discover(hostArchive: Path): HostAuditUiTargets {
        val bodies = ArrayList<MethodBody>(12_000)
        val fields = ArrayList<HostFieldKey>(4_000)
        val cf = ClassFile.of()

        fun parseBytes(bytes: ByteArray) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException("Host UI discovery cancelled")
            val raw = String(bytes, StandardCharsets.ISO_8859_1)
            val relevant = raw.contains("androidx/compose/runtime/") ||
                raw.contains("androidx/navigation3/runtime/NavBackStack")
            if (!relevant) return

            val cm = cf.parse(bytes)
            val owner = cm.thisClass().asInternalName()
            for (f in cm.fields()) {
                fields += HostFieldKey(owner, f.fieldName().stringValue(), f.fieldType().stringValue())
            }
            for (mm in cm.methods()) {
                val calls = ArrayList<HostMethodKey>()
                val fReads = ArrayList<HostFieldKey>()
                mm.code().ifPresent { code ->
                    for (el in code) {
                        when (el) {
                            is InvokeInstruction -> calls += HostMethodKey(
                                el.owner().asInternalName(),
                                el.name().stringValue(),
                                el.type().stringValue()
                            )
                            is FieldInstruction -> fReads += HostFieldKey(
                                el.owner().asInternalName(),
                                el.name().stringValue(),
                                el.type().stringValue()
                            )
                            else -> Unit
                        }
                    }
                }
                bodies += MethodBody(
                    method = HostMethodKey(owner, mm.methodName().stringValue(), mm.methodType().stringValue()),
                    flags = mm.flags().flagsMask(),
                    calls = calls,
                    fieldReads = fReads
                )
            }
        }

        if (Files.isDirectory(hostArchive)) {
            Files.walk(hostArchive).use { stream ->
                stream.filter { it.toString().endsWith(".class") }.forEach {
                    parseBytes(Files.readAllBytes(it))
                }
            }
        } else {
            JarFile(hostArchive.toFile()).use { jar ->
                val entries = jar.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (!entry.isDirectory && isCandidateEntry(entry.name)) {
                        jar.getInputStream(entry).use { parseBytes(it.readBytes()) }
                    }
                }
            }
        }

        val sidebar = discoverSidebar(bodies)
        val navigation = runCatching { discoverNavigation(bodies, fields) }.getOrNull()
        return HostAuditUiTargets(sidebar = sidebar, navigation = navigation)
    }

    private fun discoverSidebar(bodies: List<MethodBody>): HostSidebarTargets {
        val byMethod = bodies.associateBy { it.method }

        fun isSidebarRow(m: HostMethodKey): Boolean {
            val mtd = runCatching { MethodTypeDesc.ofDescriptor(m.descriptor) }.getOrNull() ?: return false
            if (mtd.parameterCount() != 11 || mtd.returnType().descriptorString() != "V") return false
            val p = mtd.parameterList()
            val ok = p[0].descriptorString() == "Ljava/lang/String;" &&
                p[1].descriptorString() == "Z" &&
                p[2].descriptorString() == "Landroidx/compose/ui/Modifier;" &&
                p[3].descriptorString() == "Z" &&
                p[4].descriptorString() == "Landroidx/compose/ui/Modifier;" &&
                p[7].descriptorString() == "Lkotlin/jvm/functions/Function3;" &&
                p[8].descriptorString() == "Landroidx/compose/runtime/Composer;" &&
                p[9].descriptorString() == "I" &&
                p[10].descriptorString() == "I"
            return ok && byMethod[m]?.isStatic == true
        }

        val routeRow = unique(
            bodies.filter { b ->
                b.isStatic &&
                    b.method.descriptor.endsWith(";Landroidx/compose/runtime/Composer;I)V") &&
                    MethodTypeDesc.ofDescriptor(b.method.descriptor).parameterCount() == 3 &&
                    b.calls.any(::isSidebarRow) &&
                    b.calls.any {
                        it.owner == "org/jetbrains/compose/resources/StringResourcesKt" &&
                            it.name == "stringResource"
                    }
            },
            "sidebar route row"
        )
        val param0Owner = MethodTypeDesc.ofDescriptor(routeRow.method.descriptor)
            .parameterType(0).descriptorString().removePrefix("L").removeSuffix(";")
        val routeGetter = unique(
            routeRow.calls.filter { it.owner == param0Owner && it.descriptor.startsWith("()L") }.distinct(),
            "sidebar route getter"
        )
        val accessor = unique(
            bodies.filter { b ->
                b.isStatic &&
                    b.isPublic &&
                    b.method.owner == routeRow.method.owner &&
                    b.method.descriptor == routeRow.method.descriptor &&
                    routeRow.method in b.calls
            },
            "sidebar route accessor"
        )
        val lazyCaller = unique(
            bodies.filter { b ->
                b.method.owner != accessor.method.owner &&
                    accessor.method in b.calls &&
                    b.method.descriptor == "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"
            }.map { it.method.owner }.distinct(),
            "sidebar lazy-item caller"
        )
        val rowControl = unique(routeRow.calls.filter(::isSidebarRow).distinct(), "sidebar row control")
        return HostSidebarTargets(
            entry = HostSiteKey(accessor.method, lazyCaller),
            control = rowControl,
            routeGetter = routeGetter
        )
    }

    private fun discoverNavigation(
        bodies: List<MethodBody>,
        fields: List<HostFieldKey>
    ): HostNavigationTargets {
        val content = unique(
            bodies.filter { b ->
                b.method.descriptor == COMPOSE_ZERO_ARG && b.calls.any {
                    it.owner.startsWith("androidx/navigation3/ui/") &&
                        it.descriptor.contains("Landroidx/compose/runtime/Composer;")
                }
            },
            "navigation content"
        )

        val root = unique(
            bodies.filter { b ->
                b.method.owner == content.method.owner &&
                    b.method.descriptor == COMPOSE_ZERO_ARG &&
                    b.isStatic &&
                    b.calls.any { it.owner == "androidx/compose/animation/SharedTransitionScopeKt" }
            },
            "navigation root"
        )
        val rootCallers = bodies.filter { b ->
            b.method.owner != root.method.owner && root.method in b.calls
        }.map { it.method.owner }.distinct()
        val pageSite = HostSiteKey(root.method, unique(rootCallers, "navigation root caller"))

        val stackRead = content.calls.filter { it.descriptor == "()$NAV_STACK" }.distinct()
        var navTriggers: List<HostMethodKey> = emptyList()
        var collapseMethod: HostMethodKey? = null
        if (stackRead.size == 1) {
            val navOwner = stackRead.single().owner
            val stackFieldSet = fields.filter { it.owner == navOwner && it.descriptor == NAV_STACK }.toSet()
            navTriggers = bodies.filter { b ->
                b.method.owner == navOwner &&
                    !b.isStatic &&
                    b.isPublic &&
                    b.method.returnDescriptor == "V" &&
                    !b.method.name.startsWith("<") &&
                    b.fieldReads.any { it in stackFieldSet }
            }.map { it.method }
            collapseMethod = bodies.firstOrNull { b ->
                b.method.owner == navOwner &&
                    !b.isStatic &&
                    b.isPublic &&
                    b.method.name == "collapsePlayer" &&
                    b.method.descriptor == "()V"
            }?.method
        }

        val localNavigatorField = fields.firstOrNull {
            it.owner == root.method.owner &&
                it.descriptor == "Landroidx/compose/runtime/ProvidableCompositionLocal;" &&
                it.name.contains("Navigator", ignoreCase = true)
        } ?: fields.firstOrNull {
            it.owner == root.method.owner &&
                it.descriptor == "Landroidx/compose/runtime/ProvidableCompositionLocal;"
        }

        return HostNavigationTargets(
            pageSite = pageSite,
            navigationTriggers = navTriggers,
            navigatorLocalField = localNavigatorField,
            navigatorCollapsePlayerMethod = collapseMethod
        )
    }

    private fun <T> unique(matches: List<T>, role: String): T {
        check(matches.size == 1) { "$role: expected 1 match, found ${matches.size}" }
        return matches.single()
    }
}
