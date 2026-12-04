@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

package com.saltaudit.spw.audit.host

import com.saltaudit.spw.audit.PluginLog
import java.lang.classfile.Attributes
import java.lang.classfile.ClassFile
import java.lang.classfile.ClassModel
import java.lang.classfile.MethodModel
import java.lang.classfile.constantpool.StringEntry
import java.lang.classfile.instruction.ConstantInstruction
import java.lang.classfile.instruction.InvokeInstruction
import java.lang.reflect.AccessFlag
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile
import kotlin.io.path.isRegularFile
import kotlin.io.path.name

/**
 * Structural (signature-based) discovery of SPW 1.19.3+ native playlist / track repositories.
 *
 * Why bytecode scanning instead of hardcoded names?
 * - SPW is aggressively R8-obfuscated. Repository classes live under `androidx/compose/ui/` with
 *   names like `\u0b9a`; they change every release. Hardcoding them would break on any update.
 * - The generic `Signature` attributes, however, are preserved because they are needed by Kotlin
 *   reflection / Compose. They describe the *shape* of the API (Flow<List<Playlist>>, suspend
 *   createPlaylist(Playlist, Continuation<Unit>), ...) and are stable across releases.
 *
 * This class uses the Java 25 built-in `java.lang.classfile` API and never loads host classes,
 * so [discover] can be unit-tested against the real SPW archive without SPW running.
 */
object HostPlaylistDiscovery {

    // --- Host type names ---------------------------------------------------

    private const val APP_DATABASE = "com/xuncorp/voxzen/data/AppDatabase"
    private const val APP_DATABASE_CTOR = "(L$APP_DATABASE;)V"
    private const val PLAYLIST_ENTITY = "com/xuncorp/voxzen/data/entity/Playlist"
    private const val TRACK_ENTITY = "com/xuncorp/voxzen/data/entity/Track"
    private const val CONTINUATION = "kotlin/coroutines/Continuation"

    const val PLAYLIST_ENTITY_CLASS = "com.xuncorp.voxzen.data.entity.Playlist"
    const val PLAYLIST_WITH_TRACKS_CLASS = "com.xuncorp.voxzen.data.entity.PlaylistWithOrderedTracks"
    const val TRACK_ENTITY_CLASS = "com.xuncorp.voxzen.data.entity.Track"

    // --- Generic signatures (stable, unlike obfuscated names) --------------

    private const val SIG_OBSERVE_ALL_PLAYLISTS =
        "()Lkotlinx/coroutines/flow/Flow<Ljava/util/List<L$PLAYLIST_ENTITY;>;>;"

    private const val SIG_OBSERVE_PLAYLIST_WITH_TRACKS =
        "(Ljava/lang/String;)Lkotlinx/coroutines/flow/Flow<Lcom/xuncorp/voxzen/data/entity/PlaylistWithOrderedTracks;>;"

    private const val SIG_CREATE_PLAYLIST =
        "(L$PLAYLIST_ENTITY;L$CONTINUATION<-Lkotlin/Unit;>;)Ljava/lang/Object;"

    private const val SIG_ADD_TRACKS =
        "(Ljava/util/List<L$TRACK_ENTITY;>;L$PLAYLIST_ENTITY;L$CONTINUATION<-Ljava/util/List<Ljava/lang/Long;>;>;)Ljava/lang/Object;"

    private const val SIG_REMOVE_TRACKS =
        "(Ljava/util/List<L$TRACK_ENTITY;>;Ljava/lang/String;L$CONTINUATION<-Lkotlin/Unit;>;)Ljava/lang/Object;"

    private const val SIG_UPDATE_PLAYLIST =
        "(Lcom/xuncorp/voxzen/data/entity/PlaylistUpdate;L$CONTINUATION<-Lkotlin/Unit;>;)Ljava/lang/Object;"

    private const val SIG_DELETE_PLAYLIST =
        "(Ljava/lang/String;L$CONTINUATION<-Ljava/lang/Boolean;>;)Ljava/lang/Object;"

    private const val SIG_OBSERVE_ALL_TRACKS =
        "()Lkotlinx/coroutines/flow/Flow<Ljava/util/List<L$TRACK_ENTITY;>;>;"

    /** DAO-level `createPlaylist(title, description)` default/@Transaction method. */
    private const val SIG_DAO_CREATE_PLAYLIST =
        "(Ljava/lang/String;Ljava/lang/String;L$CONTINUATION<-L$PLAYLIST_ENTITY;>;)Ljava/lang/Object;"

    private const val NO_ARG_FLOW_DESCRIPTOR = "()Lkotlinx/coroutines/flow/Flow;"
    private const val ALL_TRACKS_QUERY = "SELECT * FROM Track"

    // --- Public model ------------------------------------------------------

    data class MethodRef(val owner: String, val name: String, val descriptor: String) {
        override fun toString(): String = "$owner.$name$descriptor"
    }

    data class HostPlaylistTargets(
        val hostArchive: Path,
        val playlistRepositoryClass: String,
        val trackRepositoryClass: String,
        /** Companion accessor (`fun getInstance()`), or `null` when the class exposes an INSTANCE field. */
        val playlistSingletonGetter: MethodRef?,
        val playlistSingletonGetterStatic: Boolean,
        val playlistCompanionField: String?,
        /** Set when the repository is a Kotlin `object` exposing a static `INSTANCE` field. */
        val playlistSingletonInstanceField: String?,
        val trackSingletonGetter: MethodRef?,
        val trackSingletonGetterStatic: Boolean,
        val trackCompanionField: String?,
        val trackSingletonInstanceField: String?,
        val observeAllPlaylists: MethodRef,
        val observePlaylistWithTracks: MethodRef,
        val createPlaylist: MethodRef,
        val createPlaylistContinuationCompatible: Boolean,
        val createPlaylistFallback: MethodRef?,
        val playlistDaoField: String?,
        val addTracksToPlaylist: MethodRef,
        val removeTracksFromPlaylist: MethodRef,
        val updatePlaylist: MethodRef,
        val deletePlaylist: MethodRef,
        val observeAllTracks: MethodRef,
        /** The SQL executed by the discovered observe-all-tracks flow; `SELECT * FROM Track`. */
        val observeAllTracksQuery: String?,
        val playlistEntityClass: String = PLAYLIST_ENTITY_CLASS,
        val playlistWithTracksClass: String = PLAYLIST_WITH_TRACKS_CLASS,
        val trackEntityClass: String = TRACK_ENTITY_CLASS
    )

    // --- Internal scan model ----------------------------------------------

    private data class MethodInfo(
        val name: String,
        val descriptor: String,
        val signature: String?,
        val isStatic: Boolean,
        val isPublic: Boolean
    )

    private data class FieldInfo(
        val name: String,
        val type: String,
        val isStatic: Boolean,
        val isPublic: Boolean
    )

    private class ClassScan(
        val name: String,
        val isInterface: Boolean,
        val constructors: List<String>,
        val fields: List<FieldInfo>,
        val methods: List<MethodInfo>
    )

    private class TrackRepoCandidate(
        val scan: ClassScan,
        val observeAllTracksCandidates: List<MethodInfo>,
        val invokedFlowMethods: Map<String, List<MethodRef>>
    )

    private class CompanionInfo(
        val getter: MethodRef?,
        val isStatic: Boolean,
        val fieldName: String?,
        val instanceField: String?
    )

    // --- Public entry points ----------------------------------------------

    /**
     * Locates the SPW host archive (a JAR disguised as `ffmpeg-x64.dll`).
     *
     * Primary source: the CodeSource of the live [com.xuncorp.spw.workshop.api.WorkshopApi]
     * implementation (the host app classloader). Fallbacks cover classpath scans, the standard
     * Steam install location and Program Files installs.
     */
    fun locateHostArchive(): Path {
        val candidates = LinkedHashSet<Path>()

        fun addCodeSource(cls: Class<*>) {
            runCatching {
                val location = cls.protectionDomain?.codeSource?.location ?: return
                val uri: URI = location.toURI()
                if (uri.scheme.equals("file", ignoreCase = true)) {
                    candidates.add(Path.of(uri))
                }
            }.onFailure { PluginLog.warn("读取 ${cls.name} 的 CodeSource 失败", it) }
        }

        runCatching { addCodeSource(com.xuncorp.spw.workshop.api.WorkshopApi.instance.javaClass) }
            .onFailure { PluginLog.warn("WorkshopApi.instance 不可用，回退到类路径探测", it) }

        runCatching { addCodeSource(Class.forName(TRACK_ENTITY_CLASS)) }

        runCatching {
            System.getProperty("java.class.path").orEmpty()
                .split(java.io.File.pathSeparatorChar)
                .forEach { entry ->
                    val path = runCatching { Path.of(entry) }.getOrNull() ?: return@forEach
                    if (!path.isRegularFile()) return@forEach
                    val containsHost = runCatching {
                        ZipFile(path.toFile()).use { it.getEntry("${TRACK_ENTITY}.class") != null }
                    }.getOrDefault(false)
                    if (containsHost) candidates.add(path)
                }
        }

        standardInstallCandidates().forEach { candidates.add(it) }

        return candidates.firstOrNull { it.isRegularFile() }
            ?: throw IllegalStateException(
                "无法定位 Salt Player for Windows 宿主包（ffmpeg-x64.dll）。" +
                    "请确认 SPW 1.19.3+ 已安装，或手动传入宿主包路径。"
            )
    }

    /**
     * Discovers the native playlist and track repositories inside [hostArchive].
     *
     * @throws IllegalStateException when a required structural signature is missing (the caller
     *   — [HostPlaylistBridge] — catches this and degrades gracefully to M3U8-only mode).
     */
    fun discover(hostArchive: Path): HostPlaylistTargets {
        require(Files.exists(hostArchive)) { "宿主包不存在: $hostArchive" }

        ClassArchive(hostArchive).use { archive ->
            val playlistRepos = mutableListOf<ClassScan>()
            val trackCandidates = mutableListOf<TrackRepoCandidate>()
            val daoCreateMethods = mutableListOf<MethodRef>()
            val sqlByMethod = HashMap<String, MutableSet<String>>()
            val cf = ClassFile.of()

            archive.forEachClass { internalName, bytes ->
                if (internalName.contains('$')) return@forEachClass
                val model = runCatching { cf.parse(bytes) }.getOrNull() ?: return@forEachClass

                var hasAppDatabaseCtor = false
                var observeAllPlaylists: MethodInfo? = null
                var observePlaylistWithTracks: MethodInfo? = null
                var createPlaylist: MethodInfo? = null
                var addTracks: MethodInfo? = null
                var removeTracks: MethodInfo? = null
                var updatePlaylist: MethodInfo? = null
                var deletePlaylist: MethodInfo? = null
                var daoCreate: MethodInfo? = null
                val observeAllTracksCandidates = mutableListOf<MethodInfo>()

                for (method in model.methods()) {
                    val name = method.methodName().stringValue()
                    val descriptor = method.methodType().stringValue()
                    val signature = signatureOf(method)

                    if (name == "<init>" && descriptor == APP_DATABASE_CTOR) hasAppDatabaseCtor = true

                    when (signature) {
                        SIG_OBSERVE_ALL_PLAYLISTS -> observeAllPlaylists = methodInfo(method, signature)
                        SIG_OBSERVE_PLAYLIST_WITH_TRACKS -> observePlaylistWithTracks = methodInfo(method, signature)
                        SIG_CREATE_PLAYLIST -> createPlaylist = methodInfo(method, signature)
                        SIG_ADD_TRACKS -> addTracks = methodInfo(method, signature)
                        SIG_REMOVE_TRACKS -> removeTracks = methodInfo(method, signature)
                        SIG_UPDATE_PLAYLIST -> updatePlaylist = methodInfo(method, signature)
                        SIG_DELETE_PLAYLIST -> deletePlaylist = methodInfo(method, signature)
                        SIG_OBSERVE_ALL_TRACKS -> observeAllTracksCandidates += methodInfo(method, signature)
                        SIG_DAO_CREATE_PLAYLIST -> daoCreate = methodInfo(method, signature)
                    }

                    if (descriptor == NO_ARG_FLOW_DESCRIPTOR) {
                        collectSqlStrings(method, sqlByMethod)
                    }
                }

                if (daoCreate != null) {
                    daoCreateMethods += MethodRef(internalName, daoCreate.name, daoCreate.descriptor)
                }

                val isPlaylistRepository = hasAppDatabaseCtor &&
                    observeAllPlaylists != null &&
                    observePlaylistWithTracks != null &&
                    createPlaylist != null &&
                    addTracks != null &&
                    removeTracks != null &&
                    updatePlaylist != null &&
                    deletePlaylist != null

                if (isPlaylistRepository) {
                    playlistRepos += ClassScan(
                        name = internalName,
                        isInterface = model.flags().has(AccessFlag.INTERFACE),
                        constructors = model.methods()
                            .filter { it.methodName().stringValue() == "<init>" }
                            .map { it.methodType().stringValue() },
                        fields = model.fields().map {
                            FieldInfo(
                                name = it.fieldName().stringValue(),
                                type = it.fieldType().stringValue(),
                                isStatic = it.flags().has(AccessFlag.STATIC),
                                isPublic = it.flags().has(AccessFlag.PUBLIC)
                            )
                        },
                        methods = model.methods().map { methodInfo(it, signatureOf(it)) }
                    )
                }

                if (hasAppDatabaseCtor && observeAllTracksCandidates.isNotEmpty()) {
                    val invoked = HashMap<String, List<MethodRef>>()
                    for (candidate in observeAllTracksCandidates) {
                        val modelMethod = model.methods().firstOrNull {
                            it.methodName().stringValue() == candidate.name &&
                                it.methodType().stringValue() == candidate.descriptor
                        }
                        if (modelMethod != null) {
                            invoked[methodKey(candidate.name, candidate.descriptor)] =
                                invokedFlowMethods(model, modelMethod)
                        }
                    }
                    trackCandidates += TrackRepoCandidate(
                        scan = ClassScan(
                            name = internalName,
                            isInterface = model.flags().has(AccessFlag.INTERFACE),
                            constructors = model.methods()
                                .filter { it.methodName().stringValue() == "<init>" }
                                .map { it.methodType().stringValue() },
                            fields = model.fields().map {
                                FieldInfo(
                                    name = it.fieldName().stringValue(),
                                    type = it.fieldType().stringValue(),
                                    isStatic = it.flags().has(AccessFlag.STATIC),
                                    isPublic = it.flags().has(AccessFlag.PUBLIC)
                                )
                            },
                            methods = model.methods().map { methodInfo(it, signatureOf(it)) }
                        ),
                        observeAllTracksCandidates = observeAllTracksCandidates,
                        invokedFlowMethods = invoked
                    )
                }
            }

            val playlistRepo = playlistRepos.singleOrNull()
                ?: error(
                    "未能唯一定位 SPW 原生歌单仓库（候选 ${playlistRepos.size} 个：" +
                        "${playlistRepos.joinToString { it.name }}）"
                )

            val (trackRepo, observeAllTracks, allTracksQuery) = pickTrackRepository(trackCandidates, sqlByMethod)
                ?: error("未能定位 SPW 原生曲目仓库 TrackRepository（无 observeAllTracks 候选）")

            val playlistCompanion = resolveCompanion(archive, cf, playlistRepo)
                ?: error("未能定位歌单仓库伴生单例获取方法: ${playlistRepo.name}")
            val trackCompanion = resolveCompanion(archive, cf, trackRepo)
                ?: error("未能定位曲目仓库伴生单例获取方法: ${trackRepo.name}")

            fun requireMethod(signature: String, label: String): MethodInfo =
                playlistRepo.methods.firstOrNull { it.signature == signature }
                    ?: error("歌单仓库缺少方法 $label (Signature=$signature)")

            val createPlaylist = requireMethod(SIG_CREATE_PLAYLIST, "createPlaylist")
            val addTracks = requireMethod(SIG_ADD_TRACKS, "addTracksToPlaylist")
            val removeTracks = requireMethod(SIG_REMOVE_TRACKS, "removeTracksFromPlaylist")
            val updatePlaylist = requireMethod(SIG_UPDATE_PLAYLIST, "updatePlaylist")
            val deletePlaylist = requireMethod(SIG_DELETE_PLAYLIST, "deletePlaylist")
            val observeAllPlaylists = requireMethod(SIG_OBSERVE_ALL_PLAYLISTS, "observeAllPlaylists")
            val observePlaylistWithTracks = requireMethod(SIG_OBSERVE_PLAYLIST_WITH_TRACKS, "observePlaylistWithTracks")

            val createPlaylistCompatible =
                lastParameterDescriptor(createPlaylist.descriptor) == "L$CONTINUATION;"

            // SPW 1.19.3 R8-narrowed createPlaylist's continuation parameter to a SuspendLambda
            // subtype, so it cannot be invoked with a standard Continuation. The DAO exposes a
            // transaction-safe createPlaylist(title, description) that DOES take a standard
            // Continuation; we reach it through the repository's private DAO field.
            val playlistDaoField = playlistRepo.fields.firstOrNull { field ->
                val owner = internalNameOf(field.type)
                owner != null && daoCreateMethods.any { it.owner == owner }
            }
            val createFallback = playlistDaoField?.let { field ->
                val owner = internalNameOf(field.type)
                daoCreateMethods.firstOrNull { it.owner == owner }
            }

            PluginLog.info(
                "SPW 原生桥接发现完成: playlistRepo=${playlistRepo.name}, trackRepo=${trackRepo.name}, " +
                    "createPlaylistCompatible=$createPlaylistCompatible, daoFallback=${createFallback?.owner}"
            )

            return HostPlaylistTargets(
                hostArchive = hostArchive,
                playlistRepositoryClass = playlistRepo.name,
                trackRepositoryClass = trackRepo.name,
                playlistSingletonGetter = playlistCompanion.getter,
                playlistSingletonGetterStatic = playlistCompanion.isStatic,
                playlistCompanionField = playlistCompanion.fieldName,
                playlistSingletonInstanceField = playlistCompanion.instanceField,
                trackSingletonGetter = trackCompanion.getter,
                trackSingletonGetterStatic = trackCompanion.isStatic,
                trackCompanionField = trackCompanion.fieldName,
                trackSingletonInstanceField = trackCompanion.instanceField,
                observeAllPlaylists = MethodRef(playlistRepo.name, observeAllPlaylists.name, observeAllPlaylists.descriptor),
                observePlaylistWithTracks = MethodRef(playlistRepo.name, observePlaylistWithTracks.name, observePlaylistWithTracks.descriptor),
                createPlaylist = MethodRef(playlistRepo.name, createPlaylist.name, createPlaylist.descriptor),
                createPlaylistContinuationCompatible = createPlaylistCompatible,
                createPlaylistFallback = createFallback,
                playlistDaoField = playlistDaoField?.name,
                addTracksToPlaylist = MethodRef(playlistRepo.name, addTracks.name, addTracks.descriptor),
                removeTracksFromPlaylist = MethodRef(playlistRepo.name, removeTracks.name, removeTracks.descriptor),
                updatePlaylist = MethodRef(playlistRepo.name, updatePlaylist.name, updatePlaylist.descriptor),
                deletePlaylist = MethodRef(playlistRepo.name, deletePlaylist.name, deletePlaylist.descriptor),
                observeAllTracks = MethodRef(trackRepo.name, observeAllTracks.name, observeAllTracks.descriptor),
                observeAllTracksQuery = allTracksQuery
            )
        }
    }

    // --- Track repository selection ---------------------------------------

    private fun pickTrackRepository(
        candidates: List<TrackRepoCandidate>,
        sqlByMethod: Map<String, Set<String>>
    ): Triple<ClassScan, MethodInfo, String?>? {
        if (candidates.isEmpty()) return null

        // TrackRepository has exactly one constructor `(AppDatabase)V`. RepoService (also has a
        // no-arg Flow<List<Track>>) has two constructors, so this removes it.
        val strict = candidates.filter {
            it.scan.constructors.size == 1 && it.scan.constructors[0] == APP_DATABASE_CTOR
        }
        val pool = strict.ifEmpty { candidates }

        // TrackRepository exposes BOTH observeAllTracks() and observeUnreadableTracks(), whose
        // erased generic signatures are identical. Disambiguate by the SQL of the DAO method the
        // repository method calls: only observeAllTracks runs `SELECT * FROM Track` (no WHERE).
        for (candidate in pool) {
            for (method in candidate.observeAllTracksCandidates) {
                val invokes = candidate.invokedFlowMethods[methodKey(method.name, method.descriptor)].orEmpty()
                for (invoke in invokes) {
                    val sql = sqlByMethod[methodKey(invoke.name, invoke.descriptor)].orEmpty()
                        .firstOrNull(::isUnfilteredTrackQuery)
                    if (sql != null) {
                        return Triple(candidate.scan, method, sql)
                    }
                }
            }
        }

        // Fallback: first candidate/first method, deterministic and still functional.
        val fallbackCandidate = pool.first()
        val fallbackMethod = fallbackCandidate.observeAllTracksCandidates.first()
        val fallbackSql = fallbackCandidate
            .invokedFlowMethods[methodKey(fallbackMethod.name, fallbackMethod.descriptor)]
            .orEmpty()
            .flatMap { sqlByMethod[methodKey(it.name, it.descriptor)].orEmpty() }
            .firstOrNull()
        return Triple(fallbackCandidate.scan, fallbackMethod, fallbackSql)
    }

    private fun isUnfilteredTrackQuery(sql: String): Boolean {
        val normalized = sql.trim()
        if (normalized.equals(ALL_TRACKS_QUERY, ignoreCase = true)) return true
        return normalized.contains("FROM Track", ignoreCase = true) &&
            !normalized.contains("WHERE", ignoreCase = true)
    }

    // --- Companion / singleton resolution ---------------------------------

    private fun resolveCompanion(archive: ClassArchive, cf: ClassFile, repo: ClassScan): CompanionInfo? {
        val companionField = repo.fields.firstOrNull { field ->
            field.isStatic && internalNameOf(field.type)?.startsWith("${repo.name}\$") == true
        } ?: repo.fields.firstOrNull { field ->
            field.isStatic && field.type.endsWith("\$Companion;")
        }

        val companionName = companionField?.let { internalNameOf(it.type) }
        if (companionName != null) {
            val companionModel = archive.readClass(companionName)?.let {
                runCatching { cf.parse(it) }.getOrNull()
            }
            val companionMethods = companionModel?.methods().orEmpty()
            val getter = companionMethods.firstOrNull { method ->
                method.methodType().stringValue() == "()L${repo.name};" &&
                    method.flags().has(AccessFlag.PUBLIC)
            } ?: companionMethods.firstOrNull { method ->
                method.methodType().stringValue() == "()L${repo.name};"
            }
            if (getter != null) {
                return CompanionInfo(
                    getter = MethodRef(companionName, getter.methodName().stringValue(), getter.methodType().stringValue()),
                    isStatic = getter.flags().has(AccessFlag.STATIC),
                    fieldName = companionField.name,
                    instanceField = null
                )
            }
        }

        // Fallback 1: static zero-arg accessor on the repository class itself.
        val staticGetter = repo.methods.firstOrNull { method ->
            method.isStatic && method.isPublic && method.descriptor == "()L${repo.name};"
        }
        if (staticGetter != null) {
            return CompanionInfo(
                getter = MethodRef(repo.name, staticGetter.name, staticGetter.descriptor),
                isStatic = true,
                fieldName = null,
                instanceField = null
            )
        }

        // Fallback 2: Kotlin `object` exposing a static INSTANCE field of the repository type.
        val instanceField = repo.fields.firstOrNull { field ->
            field.isStatic && field.type == "L${repo.name};"
        }
        return instanceField?.let {
            CompanionInfo(getter = null, isStatic = true, fieldName = null, instanceField = it.name)
        }
    }

    // --- Bytecode helpers --------------------------------------------------

    private fun signatureOf(method: MethodModel): String? =
        method.findAttribute(Attributes.signature())
            .map { it.signature().stringValue() }
            .orElse(null)

    private fun methodInfo(method: MethodModel, signature: String?): MethodInfo = MethodInfo(
        name = method.methodName().stringValue(),
        descriptor = method.methodType().stringValue(),
        signature = signature,
        isStatic = method.flags().has(AccessFlag.STATIC),
        isPublic = method.flags().has(AccessFlag.PUBLIC)
    )

    private fun methodKey(name: String, descriptor: String): String = "$name|$descriptor"

    private fun collectSqlStrings(method: MethodModel, sink: MutableMap<String, MutableSet<String>>) {
        val code = method.code().orElse(null) ?: return
        val sqls = mutableListOf<String>()
        for (element in code) {
            if (element is ConstantInstruction.LoadConstantInstruction) {
                val constant = element.constantEntry()
                if (constant is StringEntry) {
                    val text = constant.stringValue()
                    if (text.startsWith("SELECT", ignoreCase = true) || text.contains(" FROM ", ignoreCase = true)) {
                        sqls += text
                    }
                }
            }
        }
        if (sqls.isNotEmpty()) {
            sink.getOrPut(methodKey(method.methodName().stringValue(), method.methodType().stringValue())) {
                LinkedHashSet()
            }.addAll(sqls)
        }
    }

    private fun invokedFlowMethods(model: ClassModel, method: MethodModel): List<MethodRef> {
        val code = method.code().orElse(null) ?: return emptyList()
        val ownerName = model.thisClass().asInternalName()
        val refs = mutableListOf<MethodRef>()
        for (element in code) {
            if (element !is InvokeInstruction) continue
            val descriptor = element.type().stringValue()
            if (descriptor != NO_ARG_FLOW_DESCRIPTOR) continue
            val owner = element.owner().asInternalName()
            if (owner == ownerName) continue
            refs += MethodRef(owner, element.name().stringValue(), descriptor)
        }
        return refs
    }

    private fun internalNameOf(descriptor: String): String? {
        if (!descriptor.startsWith("L") || !descriptor.endsWith(";")) return null
        return descriptor.substring(1, descriptor.length - 1)
    }

    /** Returns the erased descriptor of the last parameter, e.g. `Lkotlin/coroutines/Continuation;`. */
    fun lastParameterDescriptor(methodDescriptor: String): String? =
        parameterDescriptors(methodDescriptor).lastOrNull()

    fun parameterDescriptors(methodDescriptor: String): List<String> {
        val close = methodDescriptor.indexOf(')')
        if (!methodDescriptor.startsWith("(") || close < 0) return emptyList()
        val body = methodDescriptor.substring(1, close)
        val result = mutableListOf<String>()
        var index = 0
        while (index < body.length) {
            val start = index
            while (index < body.length && body[index] == '[') index++
            when (val tag = body.getOrNull(index)) {
                'L' -> {
                    val end = body.indexOf(';', index)
                    if (end < 0) return result
                    result += body.substring(start, end + 1)
                    index = end + 1
                }

                'Z', 'B', 'C', 'S', 'I', 'J', 'F', 'D' -> {
                    result += body.substring(start, index + 1)
                    index++
                }

                else -> {
                    if (tag == null) return result
                    index++
                }
            }
        }
        return result
    }

    private fun standardInstallCandidates(): List<Path> {
        val result = mutableListOf<Path>()
        val programFilesX86 = System.getenv("ProgramFiles(x86)")
        val programFiles = System.getenv("ProgramFiles")
        val suffixes = listOf(
            "Steam/steamapps/common/Salt Player for Windows/app/ffmpeg-x64.dll",
            "Steam/steamapps/common/Salt Player for Windows/app/Salt Player for Windows.jar"
        )
        for (base in listOfNotNull(programFilesX86, programFiles, "D:\\Program Files (x86)", "C:\\Program Files (x86)")) {
            for (suffix in suffixes) {
                result.add(Path.of(base, *suffix.split('/').toTypedArray()))
            }
        }
        return result
    }

    // --- Archive access ----------------------------------------------------

    private class ClassArchive(private val root: Path) : AutoCloseable {
        private val zip: ZipFile? = if (Files.isRegularFile(root)) ZipFile(root.toFile()) else null

        fun forEachClass(action: (internalName: String, bytes: ByteArray) -> Unit) {
            val zipFile = zip
            if (zipFile != null) {
                val entries = zipFile.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    val name = entry.name
                    if (!name.endsWith(".class")) continue
                    if (name.startsWith("META-INF/")) continue
                    if (name.endsWith("module-info.class")) continue
                    val internalName = name.removeSuffix(".class")
                    val bytes = zipFile.getInputStream(entry).use { it.readBytes() }
                    action(internalName, bytes)
                }
            } else {
                Files.walk(root).use { stream ->
                    stream.filter { Files.isRegularFile(it) && it.toString().endsWith(".class") }
                        .forEach { file ->
                            val relative = root.relativize(file).toString().replace('\\', '/')
                            val internalName = relative.removeSuffix(".class")
                            if (internalName.startsWith("META-INF/") || internalName.endsWith("module-info")) return@forEach
                            action(internalName, Files.readAllBytes(file))
                        }
                }
            }
        }

        fun readClass(internalName: String): ByteArray? {
            val zipFile = zip
            return if (zipFile != null) {
                val entry = zipFile.getEntry("$internalName.class") ?: return null
                zipFile.getInputStream(entry).use { it.readBytes() }
            } else {
                val file = root.resolve("$internalName.class")
                if (Files.isRegularFile(file)) Files.readAllBytes(file) else null
            }
        }

        override fun close() {
            zip?.close()
        }
    }
}
