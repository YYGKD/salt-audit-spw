@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

package com.saltaudit.spw.audit.host

import com.saltaudit.spw.audit.PluginLog
import com.saltaudit.spw.audit.audio.AudioPathResolver
import com.saltaudit.spw.audit.model.AuditedTrack
import com.saltaudit.spw.audit.model.PlaylistSyncResult
import com.saltaudit.spw.audit.model.SmartPlaylistDefinition
import com.saltaudit.spw.audit.model.TrackSourceSnapshot
import com.saltaudit.spw.audit.playlist.M3u8Exporter
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

/**
 * Safe, reflective bridge to SPW 1.19.3+ native playlists and track repository.
 *
 * Safety contract: **this object never throws into the plugin UI**. Every discovery, class-loading
 * and reflection step is wrapped; when the host changes shape (SPW update, obfuscation changes,
 * missing permission) the bridge degrades to "not ready" and callers fall back to M3U8 export.
 *
 * Coroutine invocation detail (verified against SPW 1.19.3 bytecode):
 * - `addTracksToPlaylist`, `removeTracksFromPlaylist`, `updatePlaylist`, `deletePlaylist` and the
 *   DAO's `createPlaylist(title, description)` all take a standard `kotlin.coroutines.Continuation`
 *   as their last erased parameter, so they can be invoked with our own continuation.
 * - The repository-level `createPlaylist(Playlist, Continuation)` was R8-"narrowed": its erased
 *   second parameter is a `SuspendLambda` subtype (`androidx/compose/ui/<obf>/<obf>`), not
 *   `Continuation`. Passing a standard continuation would throw `IllegalArgumentException:
 *   argument type mismatch`. We therefore detect this at discovery time and use the DAO
 *   transaction method instead (same insert semantics, standard Continuation).
 */
object HostPlaylistBridge {

    data class NativePlaylistInfo(
        val id: String,
        val title: String,
        val description: String
    )

    data class ListenPlayCounts(
        val byTrackId: Map<String, Int>,
        val byAudioHash: Map<String, Int>
    ) {
        fun resolve(trackId: String, audioHash: String, legacyPlayCount: Int = 0): Int {
            val byId = if (trackId.isNotBlank()) byTrackId[trackId] ?: 0 else 0
            val byHash = if (audioHash.isNotBlank()) byAudioHash[audioHash] ?: 0 else 0
            return maxOf(byId, byHash, legacyPlayCount)
        }

        val isEmpty: Boolean
            get() = byTrackId.isEmpty() && byAudioHash.isEmpty()

        companion object {
            val EMPTY = ListenPlayCounts(emptyMap(), emptyMap())
        }
    }

    private const val LISTEN_COUNTS_SQL =
        "SELECT trackId, audioHash, COUNT(*) FROM Listen GROUP BY trackId, audioHash"

    private const val NATIVE_TITLE_PREFIX = "[盐检] "
    private const val NATIVE_DESCRIPTION = "由 盐检 · SaltAudit 智能歌单自动同步"

    private val lock = Any()

    @Volatile
    private var targets: HostPlaylistDiscovery.HostPlaylistTargets? = null

    @Volatile
    private var playlistRepo: Any? = null

    @Volatile
    private var trackRepo: Any? = null

    @Volatile
    private var playlistReady = false

    @Volatile
    private var trackReady = false

    @Volatile
    private var playlistStatusText = "待探测"

    @Volatile
    private var trackStatusText = "待探测"

    private val methodCache = ConcurrentHashMap<String, Method>()
    private val getterCache = ConcurrentHashMap<String, Method>()

    // ------------------------------------------------------------------
    // Initialization / status
    // ------------------------------------------------------------------

    /**
     * Discovers and connects the native repositories.
     *
     * @return `first` = native playlist ready, `second` = human-readable status (Chinese).
     */
    fun initialize(hostArchive: Path? = null): Pair<Boolean, String> = synchronized(lock) {
        // Short-circuit only when both repositories are already bound and ready.
        if (targets != null && playlistReady && trackReady) return playlistReady to playlistStatusText

        try {
            val discovered = targets ?: run {
                val archive = hostArchive ?: HostPlaylistDiscovery.locateHostArchive()
                HostPlaylistDiscovery.discover(archive).also {
                    targets = it
                    PluginLog.info("SPW 宿主桥接目标已定位: ${it.playlistRepositoryClass} / ${it.trackRepositoryClass}")
                }
            }
            val loader = hostClassLoader()

            if (!playlistReady) {
                runCatching {
                    val repoClass = Class.forName(toBinaryClassName(discovered.playlistRepositoryClass), false, loader)
                    playlistRepo = resolveSingleton(
                        repoClass = repoClass,
                        getterRef = discovered.playlistSingletonGetter,
                        companionField = discovered.playlistCompanionField,
                        instanceField = discovered.playlistSingletonInstanceField
                    )
                    playlistReady = true
                    playlistStatusText = "原生歌单仓库已就绪"
                }.onFailure {
                    playlistReady = false
                    playlistStatusText = "原生歌单仓库不可用：${it.message ?: it.javaClass.simpleName}"
                    PluginLog.warn("原生歌单仓库初始化失败", it)
                }
            }

            if (!trackReady) {
                runCatching {
                    val repoClass = Class.forName(toBinaryClassName(discovered.trackRepositoryClass), false, loader)
                    trackRepo = resolveSingleton(
                        repoClass = repoClass,
                        getterRef = discovered.trackSingletonGetter,
                        companionField = discovered.trackCompanionField,
                        instanceField = discovered.trackSingletonInstanceField
                    )
                    trackReady = true
                    trackStatusText = "原生曲目仓库已就绪"
                }.onFailure {
                    trackReady = false
                    trackStatusText = "原生曲目仓库不可用：${it.message ?: it.javaClass.simpleName}"
                    PluginLog.warn("原生曲目仓库初始化失败", it)
                }
            }
        } catch (t: Throwable) {
            playlistReady = false
            trackReady = false
            playlistStatusText = "宿主桥接探测失败：${t.message ?: t.javaClass.simpleName}"
            trackStatusText = playlistStatusText
            PluginLog.warn("SPW 宿主桥接初始化失败，将仅导出 M3U8", t)
        }

        playlistReady to playlistStatusText
    }

    fun isNativePlaylistReady(): Boolean = playlistReady

    fun isTrackRepoReady(): Boolean = trackReady

    fun nativePlaylistStatus(): String = playlistStatusText

    fun trackRepoStatus(): String = trackStatusText

    // ------------------------------------------------------------------
    // Read APIs
    // ------------------------------------------------------------------

    /** Reads the live host track repository and converts it into [TrackSourceSnapshot]s by id. */
    suspend fun loadEnrichedHostTracks(): Map<String, TrackSourceSnapshot> {
        if (!trackReady) return emptyMap()
        val repo = trackRepo ?: return emptyMap()
        val ref = targets?.observeAllTracks ?: return emptyMap()
        val listenCounts = loadListenPlayCounts()
        return runCatching {
            firstListOf(ref, repo)
                .filterNotNull()
                .mapNotNull { snapshotOf(it, listenCounts) }
                .associateBy { it.id }
        }.onFailure {
            PluginLog.warn("读取宿主曲库失败", it)
        }.getOrDefault(emptyMap())
    }

    /**
     * Reads real playback counts from SPW 1.19.3+'s `Listen` table via Room's unobfuscated
     * read-only `RoomDatabase.useConnection(true)` -> `PooledConnection.usePrepared(...)` API.
     *
     * SPW 1.19.3 no longer increments `Track.playCount`; every completed listen is recorded as a
     * row in `Listen(trackId, audioHash, ...)`.
     */
    suspend fun loadListenPlayCounts(): ListenPlayCounts {
        val db = findHostRoomDatabase() ?: return ListenPlayCounts.EMPTY
        return runCatching {
            queryListenPlayCountsFromDatabase(db)
        }.onFailure {
            PluginLog.warn("读取 Listen 播放记录失败，将回退至 Track.playCount", it)
        }.getOrDefault(ListenPlayCounts.EMPTY)
    }

    internal suspend fun queryListenPlayCountsFromDatabase(roomDatabase: Any): ListenPlayCounts {
        val useConnection = findNamedMethod(roomDatabase.javaClass, "useConnection", 3)
            ?: throw NoSuchMethodException("RoomDatabase.useConnection(boolean, Function2, Continuation)")
        useConnection.isAccessible = true

        val block: suspend (Any) -> ListenPlayCounts = { transactor ->
            queryListenPlayCountsFromConnection(transactor)
        }

        val result = suspendCoroutineUninterceptedOrReturn<Any?> { cont ->
            try {
                useConnection.invoke(roomDatabase, true, block, cont)
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        }
        return result as? ListenPlayCounts ?: ListenPlayCounts.EMPTY
    }

    private suspend fun queryListenPlayCountsFromConnection(connection: Any): ListenPlayCounts {
        val usePrepared = findNamedMethod(connection.javaClass, "usePrepared", 3)
            ?: throw NoSuchMethodException("PooledConnection.usePrepared(String, Function1, Continuation)")
        usePrepared.isAccessible = true

        val reader: (Any) -> ListenPlayCounts = { stmt ->
            readListenCountsFromStatement(stmt)
        }

        val result = suspendCoroutineUninterceptedOrReturn<Any?> { cont ->
            try {
                usePrepared.invoke(connection, LISTEN_COUNTS_SQL, reader, cont)
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        }
        return result as? ListenPlayCounts ?: ListenPlayCounts.EMPTY
    }

    private fun readListenCountsFromStatement(stmt: Any): ListenPlayCounts {
        val cls = stmt.javaClass
        val stepMethod = findNamedMethod(cls, "step", 0)
            ?: throw NoSuchMethodException("SQLiteStatement.step()")
        val isNullMethod = findNamedMethod(cls, "isNull", 1)
            ?: throw NoSuchMethodException("SQLiteStatement.isNull(int)")
        val getTextMethod = findNamedMethod(cls, "getText", 1)
            ?: throw NoSuchMethodException("SQLiteStatement.getText(int)")
        val getLongMethod = findNamedMethod(cls, "getLong", 1)
            ?: throw NoSuchMethodException("SQLiteStatement.getLong(int)")

        stepMethod.isAccessible = true
        isNullMethod.isAccessible = true
        getTextMethod.isAccessible = true
        getLongMethod.isAccessible = true

        val byTrackId = HashMap<String, Int>()
        val byAudioHash = HashMap<String, Int>()
        while (stepMethod.invoke(stmt) == true) {
            val trackId = if (isNullMethod.invoke(stmt, 0) == true) {
                ""
            } else {
                (getTextMethod.invoke(stmt, 0) as? String).orEmpty().trim()
            }
            val audioHash = if (isNullMethod.invoke(stmt, 1) == true) {
                ""
            } else {
                (getTextMethod.invoke(stmt, 1) as? String).orEmpty().trim()
            }
            val count = (getLongMethod.invoke(stmt, 2) as? Number)?.toInt() ?: 0
            if (count > 0) {
                if (trackId.isNotEmpty()) {
                    byTrackId[trackId] = (byTrackId[trackId] ?: 0) + count
                }
                if (audioHash.isNotEmpty()) {
                    byAudioHash[audioHash] = (byAudioHash[audioHash] ?: 0) + count
                }
            }
        }
        return ListenPlayCounts(byTrackId = byTrackId, byAudioHash = byAudioHash)
    }

    private fun findHostRoomDatabase(): Any? {
        for (repo in listOfNotNull(trackRepo, playlistRepo)) {
            var current: Class<*>? = repo.javaClass
            while (current != null && current != Any::class.java) {
                for (field in current.declaredFields) {
                    if (Modifier.isStatic(field.modifiers)) continue
                    val value = runCatching {
                        field.isAccessible = true
                        field.get(repo)
                    }.getOrNull() ?: continue
                    if (isRoomDatabaseInstance(value)) return value
                }
                current = current.superclass
            }
        }
        return null
    }

    private fun isRoomDatabaseInstance(obj: Any): Boolean {
        var current: Class<*>? = obj.javaClass
        while (current != null) {
            if (current.name == "androidx.room.RoomDatabase") return true
            current = current.superclass
        }
        return false
    }

    private fun findNamedMethod(owner: Class<*>, name: String, paramCount: Int): Method? {
        var current: Class<*>? = owner
        while (current != null) {
            current.declaredMethods.firstOrNull {
                it.name == name && it.parameterCount == paramCount && !it.isBridge && !it.isSynthetic
            }?.let { return it }
            for (iface in current.interfaces) {
                findNamedMethod(iface, name, paramCount)?.let { return it }
            }
            current = current.superclass
        }
        return null
    }

    suspend fun listNativePlaylists(): List<NativePlaylistInfo> {
        if (!playlistReady) return emptyList()
        val repo = playlistRepo ?: return emptyList()
        val ref = targets?.observeAllPlaylists ?: return emptyList()
        return runCatching {
            firstListOf(ref, repo).filterNotNull().mapNotNull { playlist ->
                val id = callGetter(playlist, "getId") as? String ?: return@mapNotNull null
                NativePlaylistInfo(
                    id = id,
                    title = callGetter(playlist, "getTitle") as? String ?: "",
                    description = callGetter(playlist, "getDescription") as? String ?: ""
                )
            }
        }.onFailure {
            PluginLog.warn("读取原生歌单列表失败", it)
        }.getOrDefault(emptyList())
    }

    // ------------------------------------------------------------------
    // Sync
    // ------------------------------------------------------------------

    /**
     * Exports an M3U8 first (always), then — when the native bridge is ready — creates or updates
     * the linked SPW playlist with an exact add/remove diff.
     */
    suspend fun syncSmartPlaylist(
        definition: SmartPlaylistDefinition,
        matchedTracks: List<AuditedTrack>,
        m3u8Dir: Path
    ): PlaylistSyncResult {
        val m3u8Path = runCatching {
            M3u8Exporter.export(definition.name, matchedTracks, m3u8Dir)
        }.onFailure {
            PluginLog.warn("导出 M3U8 失败", it)
        }.getOrNull()?.toString()

        if (!isNativePlaylistReady() || !isTrackRepoReady()) {
            val reason = if (!isNativePlaylistReady()) playlistStatusText else trackStatusText
            return PlaylistSyncResult(
                definitionId = definition.id,
                playlistName = definition.name,
                matchedCount = matchedTracks.size,
                nativeSynced = false,
                m3u8Path = m3u8Path,
                message = "已导出 M3U8（原生歌单桥接未完全就绪：$reason）"
            )
        }

        return try {
            val discovered = targets ?: throw IllegalStateException("宿主桥接未初始化")
            val repo = playlistRepo ?: throw IllegalStateException("歌单仓库不可用")

            val hostTracksById = loadHostTracksById()
            if (matchedTracks.isNotEmpty() && hostTracksById.isEmpty()) {
                return PlaylistSyncResult(
                    definitionId = definition.id,
                    playlistName = definition.name,
                    matchedCount = matchedTracks.size,
                    nativeSynced = false,
                    m3u8Path = m3u8Path,
                    message = "已导出 M3U8（原生曲目快照为空，为保护歌单已中止原生覆盖）"
                )
            }
            val desiredIds = matchedTracks.map { it.trackId }.toSet()

            val existing = findExistingNativePlaylist(definition)
            val playlistObject: Any
            val nativePlaylistId: String
            val currentTracks: List<Any>

            if (existing != null) {
                val (obj, tracks) = observePlaylistWithTracks(existing.id)
                playlistObject = obj
                nativePlaylistId = existing.id
                currentTracks = tracks
            } else {
                val created = createNativePlaylist(
                    title = NATIVE_TITLE_PREFIX + definition.name,
                    description = NATIVE_DESCRIPTION
                )
                playlistObject = created
                nativePlaylistId = callGetter(created, "getId") as? String
                    ?: throw IllegalStateException("新建原生歌单缺少 id")
                currentTracks = emptyList()
            }

            val currentIds = currentTracks.mapNotNull { callGetter(it, "getId") as? String }.toSet()

            val toRemove = currentTracks.filter { track ->
                val id = callGetter(track, "getId") as? String
                id != null && id !in desiredIds
            }
            val toAdd = desiredIds.asSequence()
                .filter { it !in currentIds }
                .mapNotNull { hostTracksById[it] }
                .toList()

            if (toRemove.isNotEmpty()) {
                invokeSuspend(discovered.removeTracksFromPlaylist, repo, toRemove, nativePlaylistId)
            }
            if (toAdd.isNotEmpty()) {
                invokeSuspend(discovered.addTracksToPlaylist, repo, toAdd, playlistObject)
            }

            PlaylistSyncResult(
                definitionId = definition.id,
                playlistName = definition.name,
                matchedCount = matchedTracks.size,
                nativeSynced = true,
                nativePlaylistId = nativePlaylistId,
                addedCount = toAdd.size,
                removedCount = toRemove.size,
                m3u8Path = m3u8Path,
                message = "已同步原生歌单：新增 ${toAdd.size} 首，移除 ${toRemove.size} 首"
            )
        } catch (t: Throwable) {
            PluginLog.warn("同步原生歌单失败，已保留 M3U8 备份", t)
            PlaylistSyncResult(
                definitionId = definition.id,
                playlistName = definition.name,
                matchedCount = matchedTracks.size,
                nativeSynced = false,
                m3u8Path = m3u8Path,
                message = "已导出 M3U8（原生歌单同步失败：${t.message ?: t.javaClass.simpleName}）"
            )
        }
    }

    // ------------------------------------------------------------------
    // Native playlist helpers
    // ------------------------------------------------------------------

    private suspend fun findExistingNativePlaylist(definition: SmartPlaylistDefinition): NativePlaylistInfo? {
        val playlists = listNativePlaylists()
        definition.linkedNativePlaylistId
            ?.takeIf { it.isNotBlank() }
            ?.let { linked -> playlists.firstOrNull { it.id == linked }?.let { return it } }

        // Only match plugin-prefixed playlists so manual user playlists with the same bare name are never hijacked.
        val prefixedTitle = NATIVE_TITLE_PREFIX + definition.name
        return playlists.firstOrNull { it.title == prefixedTitle }
    }

    private suspend fun createNativePlaylist(title: String, description: String): Any {
        val discovered = targets ?: throw IllegalStateException("宿主桥接未初始化")
        val repo = playlistRepo ?: throw IllegalStateException("歌单仓库不可用")
        val fallback = discovered.createPlaylistFallback
            ?: throw IllegalStateException(
                "未找到可安全调用的原生歌单创建方法" +
                    if (!discovered.createPlaylistContinuationCompatible) {
                        "（仓库 createPlaylist 的 Continuation 参数已被窄化，且未发现 DAO 回退方法）"
                    } else {
                        ""
                    }
            )
        val fieldName = discovered.playlistDaoField
            ?: throw IllegalStateException("未发现歌单仓库内的 DAO 字段")

        val field = findDeclaredField(repo.javaClass, fieldName)
            ?: throw IllegalStateException("歌单仓库缺少字段 $fieldName")
        field.isAccessible = true
        val dao = field.get(repo) ?: throw IllegalStateException("歌单 DAO 为 null")

        return invokeSuspend(fallback, dao, title, description)
            ?: throw IllegalStateException("原生歌单创建返回 null")
    }

    private suspend fun observePlaylistWithTracks(playlistId: String): Pair<Any, List<Any>> {
        val discovered = targets ?: throw IllegalStateException("宿主桥接未初始化")
        val repo = playlistRepo ?: throw IllegalStateException("歌单仓库不可用")
        val method = resolveMethod(repo.javaClass, discovered.observePlaylistWithTracks)
        val flow = method.invoke(repo, playlistId) as? Flow<*>
            ?: throw IllegalStateException("observePlaylistWithTracks 未返回 Flow")
        val container = flow.first() ?: throw IllegalStateException("原生歌单不存在: $playlistId")
        val playlist = callGetter(container, "getPlaylist")
            ?: throw IllegalStateException("原生歌单容器缺少 playlist")
        val tracks = (callGetter(container, "getTracks") as? List<*>).orEmpty()
            .filterNotNull()
            .mapNotNull { callGetter(it, "getTrack") }
        return playlist to tracks
    }

    private suspend fun loadHostTracksById(): Map<String, Any> {
        val repo = trackRepo ?: return emptyMap()
        val ref = targets?.observeAllTracks ?: return emptyMap()
        return firstListOf(ref, repo)
            .filterNotNull()
            .mapNotNull { track -> (callGetter(track, "getId") as? String)?.let { it to track } }
            .toMap()
    }

    // ------------------------------------------------------------------
    // Reflection helpers
    // ------------------------------------------------------------------

    private fun hostClassLoader(): ClassLoader =
        runCatching { com.xuncorp.spw.workshop.api.WorkshopApi.instance.javaClass.classLoader }.getOrNull()
            ?: runCatching { Class.forName(HostPlaylistDiscovery.TRACK_ENTITY_CLASS).classLoader }.getOrNull()
            ?: HostPlaylistBridge::class.java.classLoader
            ?: ClassLoader.getSystemClassLoader()

    /**
     * Resolves a repository singleton via, in order:
     * 1. a companion accessor (static, or an instance method on the companion object);
     * 2. a static `INSTANCE` field (Kotlin `object`).
     */
    internal fun toBinaryClassName(internalOrBinaryName: String): String =
        internalOrBinaryName.replace('/', '.')

    private fun resolveSingleton(
        repoClass: Class<*>,
        getterRef: HostPlaylistDiscovery.MethodRef?,
        companionField: String?,
        instanceField: String?
    ): Any {
        if (getterRef != null) {
            val ownerClass = Class.forName(toBinaryClassName(getterRef.owner), false, repoClass.classLoader)
            val getter = resolveMethod(ownerClass, getterRef)
            val value = if (Modifier.isStatic(getter.modifiers)) {
                getter.invoke(null)
            } else {
                val fieldName = companionField
                    ?: throw IllegalStateException("伴生单例获取方法非静态，但未发现伴生字段")
                val companion = repoClass.getDeclaredField(fieldName)
                    .apply { isAccessible = true }
                    .get(null)
                getter.invoke(companion)
            }
            return value ?: throw IllegalStateException("仓库单例为 null")
        }

        if (instanceField != null) {
            val field = repoClass.getDeclaredField(instanceField).apply { isAccessible = true }
            return field.get(null) ?: throw IllegalStateException("仓库 INSTANCE 字段为 null")
        }

        throw IllegalStateException("未发现仓库单例获取方式（无伴生访问器，也无 INSTANCE 字段）")
    }

    private suspend fun firstListOf(ref: HostPlaylistDiscovery.MethodRef, receiver: Any): List<Any?> {
        val method = resolveMethod(receiver.javaClass, ref)
        val flow = method.invoke(receiver) as? Flow<*> ?: return emptyList()
        @Suppress("UNCHECKED_CAST")
        return flow.first() as? List<Any?> ?: emptyList()
    }

    /**
     * Invokes a host `suspend` function reflectively with a standard [Continuation].
     *
     * Uses `suspendCoroutineUninterceptedOrReturn` so a synchronously-returning suspend function
     * (no actual suspension) does not hang the caller.
     */
    private suspend fun invokeSuspend(
        ref: HostPlaylistDiscovery.MethodRef,
        receiver: Any,
        vararg args: Any?
    ): Any? {
        val method = resolveMethod(receiver.javaClass, ref)
        val parameterTypes = method.parameterTypes
        val continuationType = parameterTypes.lastOrNull()
            ?: throw IllegalStateException("方法 ${ref.name} 没有 Continuation 参数，不是 suspend 方法")
        if (!continuationType.isAssignableFrom(Continuation::class.java)) {
            throw IllegalStateException(
                "方法 ${ref.name} 的 Continuation 参数被宿主混淆窄化为 ${continuationType.name}，" +
                    "无法用标准 Continuation 调用"
            )
        }

        return suspendCoroutineUninterceptedOrReturn { continuation ->
            val callArgs = arrayOfNulls<Any?>(args.size + 1)
            System.arraycopy(args, 0, callArgs, 0, args.size)
            callArgs[args.size] = continuation
            try {
                method.invoke(receiver, *callArgs)
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        }
    }

    private fun resolveMethod(owner: Class<*>, ref: HostPlaylistDiscovery.MethodRef): Method {
        val cacheKey = "${owner.name}#${ref.name}${ref.descriptor}"
        methodCache[cacheKey]?.let { return it }
        val found = findMethod(owner, ref)
            ?: throw NoSuchMethodException("${ref.owner}.${ref.name}${ref.descriptor}")
        found.isAccessible = true
        methodCache[cacheKey] = found
        return found
    }

    private fun findMethod(owner: Class<*>, ref: HostPlaylistDiscovery.MethodRef): Method? {
        var current: Class<*>? = owner
        while (current != null) {
            current.declaredMethods.firstOrNull {
                it.name == ref.name && descriptorOf(it) == ref.descriptor
            }?.let { return it }
            for (iface in current.interfaces) {
                findMethod(iface, ref)?.let { return it }
            }
            current = current.superclass
        }
        return null
    }

    private fun findDeclaredField(owner: Class<*>, name: String): java.lang.reflect.Field? {
        var current: Class<*>? = owner
        while (current != null) {
            current.declaredFields.firstOrNull { it.name == name }?.let { return it }
            current = current.superclass
        }
        return null
    }

    private fun descriptorOf(method: Method): String =
        java.lang.invoke.MethodType.methodType(method.returnType, method.parameterTypes.toList())
            .toMethodDescriptorString()

    private fun callGetter(target: Any, getterName: String): Any? = runCatching {
        getterCache.getOrPut("${target.javaClass.name}#$getterName") {
            target.javaClass.getMethod(getterName)
        }.invoke(target)
    }.getOrNull()

    private fun snapshotOf(
        track: Any,
        listenCounts: ListenPlayCounts = ListenPlayCounts.EMPTY
    ): TrackSourceSnapshot? {
        val id = callGetter(track, "getId") as? String ?: return null
        val rawBitrate = (callGetter(track, "getBitrate") as? Number)?.toFloat() ?: 0f
        val bitrateKbps = if (rawBitrate > 20_000f) rawBitrate / 1000f else rawBitrate
        val rawPath = callGetter(track, "getPath") as? String ?: ""
        val audioHash = callGetter(track, "getAudioHash") as? String ?: ""
        val legacyPlayCount = (callGetter(track, "getPlayCount") as? Number)?.toInt() ?: 0
        val effectivePlayCount = listenCounts.resolve(id, audioHash, legacyPlayCount)
        return TrackSourceSnapshot(
            id = id,
            title = callGetter(track, "getTitle") as? String ?: "",
            artist = callGetter(track, "getArtist") as? String ?: "",
            album = callGetter(track, "getAlbum") as? String ?: "",
            albumArtist = callGetter(track, "getAlbumArtist") as? String ?: "",
            genre = callGetter(track, "getGenre") as? String ?: "",
            year = (callGetter(track, "getYear") as? Number)?.toInt() ?: 0,
            trackNumber = (callGetter(track, "getNumber") as? Number)?.toInt() ?: 0,
            durationMs = (callGetter(track, "getDuration") as? Number)?.toLong() ?: 0L,
            isFavorite = callGetter(track, "isFavorite") as? Boolean ?: false,
            readable = callGetter(track, "getReadable") as? Boolean ?: false,
            path = AudioPathResolver.normalizePathString(rawPath),
            playCount = effectivePlayCount,
            addedTimeMs = (callGetter(track, "getAddedTime") as? Number)?.toLong() ?: 0L,
            modifiedTimeMs = (callGetter(track, "getModifiedTime") as? Number)?.toLong() ?: 0L,
            fileSizeBytes = (callGetter(track, "getSize") as? Number)?.toLong() ?: 0L,
            hostSampleRate = (callGetter(track, "getSampleRate") as? Number)?.toInt() ?: 0,
            hostBitsPerSample = (callGetter(track, "getBitsPerSample") as? Number)?.toInt() ?: 0,
            hostBitrateKbps = bitrateKbps,
            hostAudioHash = audioHash
        )
    }
}
