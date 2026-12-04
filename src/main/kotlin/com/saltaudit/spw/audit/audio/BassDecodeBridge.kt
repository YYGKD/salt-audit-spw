package com.saltaudit.spw.audit.audio

import com.saltaudit.spw.audit.PluginLog
import com.xuncorp.spw.workshop.api.WorkshopApi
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
import java.util.Optional

/**
 * Low-memory Java 25 FFM bridge to Salt Player for Windows' bundled BASS engine and decoder plugins.
 *
 * Uses decode-only float streams (`BASS_STREAM_DECODE | BASS_SAMPLE_FLOAT | BASS_UNICODE`) and only
 * initializes BASS's no-sound device (`BASS_Init(0, ...)`) if SPW has not already initialized BASS.
 */
class BassDecodeBridge {

    data class DecodedAudioSamples(
        val format: String,
        val sampleRate: Int,
        val channels: Int,
        val bitsPerSample: Int,
        val bitrateKbps: Int,
        val segments: List<FloatArray>
    )

    private class NativeBindings(
        bassLookup: SymbolLookup,
        val resourcesDir: Path?,
        val loadedPlugins: List<String>
    ) {
        val getDevice: MethodHandle = bind(bassLookup, "BASS_GetDevice", FunctionDescriptor.of(ValueLayout.JAVA_INT))
        val setDevice: MethodHandle = bind(
            bassLookup,
            "BASS_SetDevice",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT)
        )
        val init: MethodHandle = bind(
            bassLookup,
            "BASS_Init",
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS
            )
        )
        val errorGetCode: MethodHandle = bind(bassLookup, "BASS_ErrorGetCode", FunctionDescriptor.of(ValueLayout.JAVA_INT))
        val pluginLoad: MethodHandle = bind(
            bassLookup,
            "BASS_PluginLoad",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT)
        )
        val streamCreateFile: MethodHandle = bind(
            bassLookup,
            "BASS_StreamCreateFile",
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_LONG,
                ValueLayout.JAVA_LONG,
                ValueLayout.JAVA_INT
            )
        )
        val streamFree: MethodHandle = bind(
            bassLookup,
            "BASS_StreamFree",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT)
        )
        val channelGetInfo: MethodHandle = bind(
            bassLookup,
            "BASS_ChannelGetInfo",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS)
        )
        val channelGetAttribute: MethodHandle = bind(
            bassLookup,
            "BASS_ChannelGetAttribute",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS)
        )
        val channelGetLength: MethodHandle = bind(
            bassLookup,
            "BASS_ChannelGetLength",
            FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT)
        )
        val channelSetPosition: MethodHandle = bind(
            bassLookup,
            "BASS_ChannelSetPosition",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT)
        )
        val channelBytes2Seconds: MethodHandle = bind(
            bassLookup,
            "BASS_ChannelBytes2Seconds",
            FunctionDescriptor.of(ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG)
        )
        val channelSeconds2Bytes: MethodHandle = bind(
            bassLookup,
            "BASS_ChannelSeconds2Bytes",
            FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT, ValueLayout.JAVA_DOUBLE)
        )
        val channelGetData: MethodHandle = bind(
            bassLookup,
            "BASS_ChannelGetData",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT)
        )
    }

    private data class InitState(
        val bindings: NativeBindings?,
        val available: Boolean,
        val status: String,
        val plugins: List<String>
    )

    @Volatile
    private var initState: InitState? = null
    private val initLock = Any()

    val isAvailable: Boolean
        get() = ensureInitialized().available

    val statusMessage: String
        get() = ensureInitialized().status

    val loadedPlugins: List<String>
        get() = ensureInitialized().plugins

    fun warmUp() {
        ensureInitialized()
    }

    /**
     * Decodes [samplePoints] evenly spaced interior mono-downmixed float PCM segments from [path].
     * Uses a bounded native transfer buffer to keep heap and native allocations well within -Xmx512M.
     */
    fun sampleAudioFile(
        path: Path,
        samplePoints: Int = 3,
        segmentSeconds: Double = 2.0
    ): DecodedAudioSamples? {
        val state = ensureInitialized()
        val native = state.bindings ?: return null
        if (!Files.isRegularFile(path)) return null

        val points = samplePoints.coerceIn(1, 5)
        val segSec = segmentSeconds.coerceIn(0.5, 5.0)
        val flags = BASS_STREAM_DECODE or BASS_SAMPLE_FLOAT or BASS_UNICODE

        var channel = 0
        return Arena.ofConfined().use { arena ->
            try {
                val pathSeg = arena.allocateFrom(path.toAbsolutePath().toString(), StandardCharsets.UTF_16LE)
                channel = native.streamCreateFile.invokeExact(0, pathSeg, 0L, 0L, flags) as Int
                if (channel == 0) {
                    val err = native.errorGetCode.invokeExact() as Int
                    if (err == BASS_ERROR_INIT) {
                        // Thread-local fallback: ensure no-sound device 0 is ready if BASS wasn't initialized on this thread.
                        safeInitNoSoundDevice(native)
                        channel = native.streamCreateFile.invokeExact(0, pathSeg, 0L, 0L, flags) as Int
                    }
                    if (channel == 0) {
                        return null
                    }
                }

                val infoSeg = arena.allocate(CHANNEL_INFO_SIZE, 8L)
                if ((native.channelGetInfo.invokeExact(channel, infoSeg) as Int) == 0) {
                    return null
                }

                val sampleRate = infoSeg.get(ValueLayout.JAVA_INT, 0L)
                val channels = infoSeg.get(ValueLayout.JAVA_INT, 4L)
                val ctype = infoSeg.get(ValueLayout.JAVA_INT, 12L)
                val origRes = infoSeg.get(ValueLayout.JAVA_INT, 16L) and 0xFFFF
                if (sampleRate <= 0 || channels !in 1..32) return null

                val lengthBytes = native.channelGetLength.invokeExact(channel, BASS_POS_BYTE) as Long
                val totalSeconds = if (lengthBytes > 0L) {
                    native.channelBytes2Seconds.invokeExact(channel, lengthBytes) as Double
                } else {
                    0.0
                }

                val attrSeg = arena.allocate(ValueLayout.JAVA_FLOAT)
                val hasBitrate = (native.channelGetAttribute.invokeExact(channel, BASS_ATTRIB_BITRATE, attrSeg) as Int) != 0
                val bassBitrate = if (hasBitrate) attrSeg.get(ValueLayout.JAVA_FLOAT, 0L).toInt() else 0
                val fileSize = runCatching { Files.size(path) }.getOrDefault(0L)
                val bitrateKbps = when {
                    bassBitrate > 0 -> bassBitrate
                    totalSeconds > 0.1 && fileSize > 0L -> ((fileSize * 8.0) / totalSeconds / 1000.0).toInt()
                    else -> 0
                }

                val format = detectFormatName(ctype, path)
                val bitsPerSample = if (origRes in 8..64) origRes else inferDefaultBits(format)

                val targetFramesPerSegment = (sampleRate * segSec).toInt().coerceIn(4096, MAX_FRAMES_PER_SEGMENT)
                val chunkFrames = 8192
                val chunkBytes = chunkFrames * channels * 4
                val nativeChunk = arena.allocate(chunkBytes.toLong(), 8L)

                val seekTargetsSec: List<Double> = if (totalSeconds <= segSec * 1.25) {
                    listOf(0.0)
                } else {
                    (1..points).map { idx ->
                        val frac = idx.toDouble() / (points + 1).toDouble()
                        (totalSeconds * frac).coerceIn(0.0, (totalSeconds - segSec).coerceAtLeast(0.0))
                    }
                }

                val segments = ArrayList<FloatArray>(seekTargetsSec.size)
                for (targetSec in seekTargetsSec) {
                    if (targetSec > 0.0) {
                        val bytePos = native.channelSeconds2Bytes.invokeExact(channel, targetSec) as Long
                        if (bytePos >= 0L) {
                            native.channelSetPosition.invokeExact(channel, bytePos, BASS_POS_BYTE) as Int
                        }
                    } else {
                        native.channelSetPosition.invokeExact(channel, 0L, BASS_POS_BYTE) as Int
                    }

                    val monoOut = FloatArray(targetFramesPerSegment)
                    var framesCollected = 0
                    while (framesCollected < targetFramesPerSegment) {
                        val remainingFrames = targetFramesPerSegment - framesCollected
                        val toReadFrames = minOf(chunkFrames, remainingFrames)
                        val bytesToRead = toReadFrames * channels * 4
                        val readBytes = native.channelGetData.invokeExact(channel, nativeChunk, bytesToRead) as Int
                        if (readBytes <= 0) break
                        val readFrames = readBytes / (channels * 4)
                        if (readFrames <= 0) break

                        if (channels == 1) {
                            var f = 0
                            while (f < readFrames) {
                                monoOut[framesCollected + f] = nativeChunk.get(ValueLayout.JAVA_FLOAT, f.toLong() * 4L)
                                f++
                            }
                        } else {
                            val invCh = 1f / channels.toFloat()
                            var f = 0
                            while (f < readFrames) {
                                val baseIdx = f * channels
                                var sum = 0f
                                var ch = 0
                                while (ch < channels) {
                                    sum += nativeChunk.get(ValueLayout.JAVA_FLOAT, (baseIdx + ch).toLong() * 4L)
                                    ch++
                                }
                                monoOut[framesCollected + f] = sum * invCh
                                f++
                            }
                        }
                        framesCollected += readFrames
                    }

                    if (framesCollected > 0) {
                        segments.add(
                            if (framesCollected == monoOut.size) monoOut else monoOut.copyOf(framesCollected)
                        )
                    }
                }

                if (segments.isEmpty()) return null
                DecodedAudioSamples(
                    format = format,
                    sampleRate = sampleRate,
                    channels = channels,
                    bitsPerSample = bitsPerSample,
                    bitrateKbps = bitrateKbps,
                    segments = segments
                )
            } catch (t: Throwable) {
                PluginLog.warn("BASS decode failed for $path", t)
                null
            } finally {
                if (channel != 0) {
                    runCatching { native.streamFree.invokeExact(channel) as Int }
                }
            }
        }
    }

    private fun ensureInitialized(): InitState {
        initState?.let { return it }
        synchronized(initLock) {
            initState?.let { return it }
            val created = initializeInternal()
            initState = created
            return created
        }
    }

    private fun initializeInternal(): InitState {
        val osName = System.getProperty("os.name").orEmpty()
        if (!osName.contains("win", ignoreCase = true)) {
            return InitState(
                bindings = null,
                available = false,
                status = "非 Windows 环境 ($osName)，已回退纯 JVM 解码",
                plugins = emptyList()
            )
        }

        return runCatching {
            val resourcesDir = findSpwResourcesDir()
            val kernel = SymbolLookup.libraryLookup("kernel32.dll", Arena.global())
            val getModuleHandleW = bind(
                kernel,
                "GetModuleHandleW",
                FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS)
            )
            val loadLibraryW = bind(
                kernel,
                "LoadLibraryW",
                FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS)
            )
            val getProcAddress = bind(
                kernel,
                "GetProcAddress",
                FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS)
            )

            val bassModule = resolveOrLoadDll(
                getModuleHandleW,
                loadLibraryW,
                "bass.dll",
                resourcesDir?.resolve("bass.dll")
            ) ?: return InitState(
                bindings = null,
                available = false,
                status = "未找到 bass.dll，已回退纯 JVM 解码",
                plugins = emptyList()
            )

            val bassLookup = moduleLookup(bassModule, getProcAddress)
            val tempBindings = NativeBindings(bassLookup, resourcesDir, emptyList())

            // Never disrupt SPW's active audio output device: only initialize no-sound device 0 if needed.
            safeInitNoSoundDevice(tempBindings)
            val plugins = loadDecoderPlugins(tempBindings, resourcesDir)

            val finalBindings = NativeBindings(bassLookup, resourcesDir, plugins)
            val dirHint = resourcesDir?.toString() ?: "已加载宿主进程内 bass.dll"
            PluginLog.info("BassDecodeBridge initialized ($dirHint), plugins=$plugins")
            InitState(
                bindings = finalBindings,
                available = true,
                status = "BASS 就绪 (${plugins.size} 个解码插件)",
                plugins = plugins
            )
        }.getOrElse { err ->
            PluginLog.warn("BassDecodeBridge initialization failed, falling back to pure JVM", err)
            InitState(
                bindings = null,
                available = false,
                status = "BASS 初始化失败 (${err.message ?: err.javaClass.simpleName})，已回退纯 JVM 解码",
                plugins = emptyList()
            )
        }
    }

    private fun safeInitNoSoundDevice(bindings: NativeBindings) {
        val currentDev = bindings.getDevice.invokeExact() as Int
        if (currentDev >= 0) {
            return
        }
        val ok = bindings.init.invokeExact(0, 44100, 0, MemorySegment.NULL, MemorySegment.NULL) as Int
        if (ok == 0) {
            val err = bindings.errorGetCode.invokeExact() as Int
            if (err == BASS_ERROR_ALREADY) {
                bindings.setDevice.invokeExact(0) as Int
            } else {
                throw IllegalStateException("BASS_Init(0) failed with error code $err")
            }
        }
    }

    private fun loadDecoderPlugins(bindings: NativeBindings, resourcesDir: Path?): List<String> {
        val dir = resourcesDir ?: return emptyList()
        val loaded = ArrayList<String>()
        Arena.ofConfined().use { arena ->
            for (pluginName in DECODER_PLUGINS) {
                val dllPath = dir.resolve(pluginName)
                if (!Files.isRegularFile(dllPath)) continue
                val pathSeg = arena.allocateFrom(dllPath.toAbsolutePath().toString(), StandardCharsets.UTF_16LE)
                val handle = runCatching {
                    bindings.pluginLoad.invokeExact(pathSeg, BASS_UNICODE) as Int
                }.getOrDefault(0)
                if (handle != 0) {
                    loaded.add(pluginName)
                } else {
                    val err = runCatching { bindings.errorGetCode.invokeExact() as Int }.getOrDefault(-1)
                    if (err == BASS_ERROR_ALREADY) {
                        loaded.add(pluginName)
                    }
                }
            }
        }
        return loaded
    }

    private fun detectFormatName(ctype: Int, path: Path): String {
        val ext = path.fileName?.toString()?.substringAfterLast('.', "")?.uppercase().orEmpty()
        return when (ctype) {
            0x10900 -> "FLAC"
            0x10e00 -> "ALAC"
            0x10700 -> "APE"
            0x11200 -> "OPUS"
            0x11700 -> if (ext == "DFF") "DFF" else "DSF"
            0x10f00 -> "DTS"
            0x10002 -> "OGG"
            0x10003, 0x10004, 0x10005 -> "MP3"
            0x10006 -> "AIFF"
            0x50001, 0x50003 -> "WAV"
            0x10b00, 0x10b01 -> if (ext == "M4A") "M4A" else "AAC"
            else -> ext.ifBlank { "AUDIO" }
        }
    }

    private fun inferDefaultBits(format: String): Int = when (format) {
        "MP3", "OGG", "OPUS", "AAC", "M4A", "WMA" -> 0
        "DSF", "DFF" -> 1
        else -> 16
    }

    companion object {
        private const val BASS_SAMPLE_FLOAT = 0x100
        private const val BASS_STREAM_DECODE = 0x200000
        private const val BASS_UNICODE = 0x80000000.toInt()
        private const val BASS_POS_BYTE = 0
        private const val BASS_ATTRIB_BITRATE = 12
        private const val BASS_ERROR_INIT = 8
        private const val BASS_ERROR_ALREADY = 14
        private const val CHANNEL_INFO_SIZE = 40L
        private const val MAX_FRAMES_PER_SEGMENT = 192000 * 3

        private val DECODER_PLUGINS = listOf(
            "bassflac.dll",
            "bassalac.dll",
            "bassape.dll",
            "bassdsd.dll",
            "bassopus.dll",
            "bass_dts.dll"
        )

        private val LINKER: Linker = Linker.nativeLinker()

        internal fun findSpwResourcesDir(): Path? {
            val candidates = ArrayList<Path>()
            System.getProperty("compose.application.resources.dir")?.let {
                candidates.add(Path.of(it))
            }
            System.getProperty("java.home")?.let { jh ->
                Path.of(jh).parent?.resolve("app/resources")?.let { candidates.add(it) }
            }
            runCatching {
                WorkshopApi::class.java.protectionDomain?.codeSource?.location?.toURI()?.let { uri ->
                    val hostArchive = Path.of(uri)
                    hostArchive.parent?.resolve("resources")?.let { candidates.add(it) }
                    hostArchive.parent?.parent?.resolve("resources")?.let { candidates.add(it) }
                }
            }
            candidates.add(Path.of("C:\\Program Files (x86)\\Steam\\steamapps\\common\\Salt Player for Windows\\app\\resources"))
            candidates.add(Path.of("D:\\Program Files (x86)\\Steam\\steamapps\\common\\Salt Player for Windows\\app\\resources"))
            candidates.add(Path.of("E:\\Program Files (x86)\\Steam\\steamapps\\common\\Salt Player for Windows\\app\\resources"))
            return candidates.firstOrNull { Files.isRegularFile(it.resolve("bass.dll")) }
        }

        private fun resolveOrLoadDll(
            getModuleHandleW: MethodHandle,
            loadLibraryW: MethodHandle,
            moduleName: String,
            explicitPath: Path?
        ): MemorySegment? {
            Arena.ofConfined().use { arena ->
                if (explicitPath != null && Files.isRegularFile(explicitPath)) {
                    val pathSeg = arena.allocateFrom(explicitPath.toAbsolutePath().toString(), StandardCharsets.UTF_16LE)
                    val loaded = getModuleHandleW.invokeExact(pathSeg) as MemorySegment
                    if (loaded.address() != 0L) return loaded
                }
                val nameSeg = arena.allocateFrom(moduleName, StandardCharsets.UTF_16LE)
                val existing = getModuleHandleW.invokeExact(nameSeg) as MemorySegment
                if (existing.address() != 0L) return existing

                if (explicitPath != null && Files.isRegularFile(explicitPath)) {
                    val pathSeg = arena.allocateFrom(explicitPath.toAbsolutePath().toString(), StandardCharsets.UTF_16LE)
                    val loaded = loadLibraryW.invokeExact(pathSeg) as MemorySegment
                    if (loaded.address() != 0L) return loaded
                }
            }
            return null
        }

        private fun moduleLookup(module: MemorySegment, getProcAddress: MethodHandle): SymbolLookup {
            return SymbolLookup { symbolName ->
                Arena.ofConfined().use { arena ->
                    val symSeg = arena.allocateFrom(symbolName, StandardCharsets.US_ASCII)
                    val ptr = getProcAddress.invokeExact(module, symSeg) as MemorySegment
                    if (ptr.address() == 0L) Optional.empty() else Optional.of(ptr)
                }
            }
        }

        private fun bind(lookup: SymbolLookup, name: String, descriptor: FunctionDescriptor): MethodHandle {
            val addr = lookup.find(name).orElseThrow {
                UnsatisfiedLinkError("Missing native symbol: $name")
            }
            return LINKER.downcallHandle(addr, descriptor)
        }
    }
}
