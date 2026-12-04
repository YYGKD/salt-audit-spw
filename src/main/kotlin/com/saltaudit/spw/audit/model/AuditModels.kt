package com.saltaudit.spw.audit.model

import kotlinx.serialization.Serializable

/**
 * Snapshot of a library track combined from WorkshopApi.library and optional SPW TrackRepository enrichment.
 */
data class TrackSourceSnapshot(
    val id: String,
    val title: String,
    val artist: String,
    val album: String,
    val albumArtist: String,
    val genre: String,
    val year: Int,
    val trackNumber: Int,
    val durationMs: Long,
    val isFavorite: Boolean,
    val readable: Boolean,
    val path: String,
    val playCount: Int = 0,
    val addedTimeMs: Long = 0L,
    val modifiedTimeMs: Long = 0L,
    val fileSizeBytes: Long = 0L,
    val hostSampleRate: Int = 0,
    val hostBitsPerSample: Int = 0,
    val hostBitrateKbps: Float = 0f,
    val hostAudioHash: String = ""
)

@Serializable
enum class LosslessVerdict(val displayName: String, val isLosslessContainer: Boolean) {
    TRUE_HIRES("真 Hi-Res 无损", true),
    TRUE_LOSSLESS("真无损", true),
    SUSPECT_TRANSCODE("疑似升频/假无损", true),
    LIKELY_FAKE_LOSSLESS("高度疑似假无损", true),
    LOSSY_SOURCE("有损格式", false),
    UNSUPPORTED("格式暂不支持频谱", true),
    UNREADABLE("文件不可读", false),
    PENDING("待检测", false);

    val isSuspicious: Boolean
        get() = this == SUSPECT_TRANSCODE || this == LIKELY_FAKE_LOSSLESS

    val isVerifiedLossless: Boolean
        get() = this == TRUE_HIRES || this == TRUE_LOSSLESS
}

@Serializable
enum class CoverIssue(val displayName: String) {
    NONE("正常"),
    MISSING("缺失封面"),
    LOW_RES("封面过糊 (<300px)"),
    OVERSIZED("封面过大 (>2MB)")
}

@Serializable
data class CoverAuditInfo(
    val hasCover: Boolean = false,
    val width: Int = 0,
    val height: Int = 0,
    val sizeBytes: Int = 0,
    val issue: CoverIssue = CoverIssue.NONE
)

@Serializable
data class SpectrumProfile(
    val sampleRate: Int,
    val nyquistHz: Int,
    val cutoffHz: Int,
    val estimatedSourceLabel: String,
    val midBandDb: Float,
    val band16To18Db: Float,
    val band18To20Db: Float,
    val band20To22Db: Float,
    val above22Db: Float,
    val dropoffSlopeDbPerKhz: Float,
    val confidence: Float,
    val binsDb: List<Float>,
    val reason: String
)

@Serializable
enum class AuditIssueKind(val displayName: String) {
    FAKE_LOSSLESS("高度疑似假无损"),
    SUSPECT_TRANSCODE("疑似升频转码"),
    DUPLICATE_EXACT("完全重复文件"),
    DUPLICATE_METADATA("疑似重复曲目"),
    MISSING_COVER("缺失封面"),
    LOW_RES_COVER("低清封面"),
    OVERSIZED_COVER("超大封面"),
    MISSING_YEAR("缺少年份"),
    MISSING_GENRE("缺少流派"),
    MISSING_ALBUM("缺少专辑"),
    UNREADABLE_FILE("文件失效/不可读")
}

@Serializable
data class AuditedTrack(
    val trackId: String,
    val path: String,
    val fileSize: Long,
    val fileModifiedTime: Long,
    val title: String,
    val artist: String,
    val album: String,
    val albumArtist: String,
    val genre: String,
    val year: Int,
    val trackNumber: Int,
    val durationMs: Long,
    val isFavorite: Boolean,
    val readable: Boolean,
    val playCount: Int = 0,
    val addedTimeMs: Long = 0L,
    val audioHash: String = "",
    val format: String = "",
    val sampleRate: Int = 0,
    val bitsPerSample: Int = 0,
    val bitrateKbps: Int = 0,
    val channels: Int = 0,
    val verdict: LosslessVerdict = LosslessVerdict.PENDING,
    val spectrum: SpectrumProfile? = null,
    val coverInfo: CoverAuditInfo = CoverAuditInfo(),
    val partialFileHash: String = "",
    val issues: List<AuditIssueKind> = emptyList(),
    val scannedAtMs: Long = 0L
) {
    val qualityRankScore: Int
        get() {
            val verdictWeight = when (verdict) {
                LosslessVerdict.TRUE_HIRES -> 600
                LosslessVerdict.TRUE_LOSSLESS -> 500
                LosslessVerdict.UNSUPPORTED -> 350
                LosslessVerdict.SUSPECT_TRANSCODE -> 250
                LosslessVerdict.LOSSY_SOURCE -> 200
                LosslessVerdict.LIKELY_FAKE_LOSSLESS -> 150
                LosslessVerdict.PENDING -> 100
                LosslessVerdict.UNREADABLE -> 0
            }
            val srBonus = (sampleRate / 1000).coerceAtMost(384)
            val bitBonus = bitsPerSample * 2
            val brBonus = (bitrateKbps / 100).coerceAtMost(50)
            return verdictWeight + srBonus + bitBonus + brBonus
        }
}

@Serializable
enum class DuplicateKind(val displayName: String) {
    EXACT_AUDIO("精确重复（音频哈希/内容一致）"),
    METADATA_MATCH("曲目重复（歌名+歌手+时长相近）")
}

@Serializable
data class DuplicateGroup(
    val groupId: String,
    val kind: DuplicateKind,
    val label: String,
    val recommendedKeepId: String,
    val trackIds: List<String>
)

data class ScanProgress(
    val running: Boolean = false,
    val completed: Int = 0,
    val total: Int = 0,
    val currentTrackTitle: String = "",
    val cachedHits: Int = 0,
    val analyzedFresh: Int = 0,
    val phase: String = "就绪",
    val errorMessage: String? = null
) {
    val fraction: Float
        get() = if (total <= 0) 0f else (completed.toFloat() / total.toFloat()).coerceIn(0f, 1f)
}

data class AuditReport(
    val tracks: List<AuditedTrack> = emptyList(),
    val totalTracks: Int = 0,
    val losslessCount: Int = 0,
    val hiresCount: Int = 0,
    val trueLosslessCount: Int = 0,
    val suspectCount: Int = 0,
    val fakeLosslessCount: Int = 0,
    val lossyCount: Int = 0,
    val unreadableCount: Int = 0,
    val duplicateGroups: List<DuplicateGroup> = emptyList(),
    val duplicateTrackIds: Set<String> = emptySet(),
    val issueCounts: Map<AuditIssueKind, Int> = emptyMap(),
    val healthScore: Int = 100,
    val generatedAtMs: Long = 0L
)

@Serializable
data class QuarantineRecord(
    val id: String,
    val originalPath: String,
    val quarantinedPath: String,
    val title: String,
    val artist: String,
    val fileSize: Long,
    val reason: String,
    val quarantinedAtMs: Long
)
