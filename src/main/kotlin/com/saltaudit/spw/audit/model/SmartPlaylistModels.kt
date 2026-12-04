package com.saltaudit.spw.audit.model

import kotlinx.serialization.Serializable

@Serializable
enum class RuleCombinator(val displayName: String) {
    AND("满足全部条件 (AND)"),
    OR("满足任一条件 (OR)")
}

@Serializable
enum class RuleField(val displayName: String, val valueKind: RuleValueKind) {
    TITLE("歌曲标题", RuleValueKind.TEXT),
    ARTIST("艺术家", RuleValueKind.TEXT),
    ALBUM("专辑名称", RuleValueKind.TEXT),
    GENRE("流派", RuleValueKind.TEXT),
    PATH("文件路径", RuleValueKind.TEXT),
    FORMAT("音频格式 (FLAC/WAV/MP3...)", RuleValueKind.TEXT),
    YEAR("发行年份", RuleValueKind.NUMBER),
    DURATION_SEC("时长 (秒)", RuleValueKind.NUMBER),
    PLAY_COUNT("播放次数", RuleValueKind.NUMBER),
    ADDED_DAYS_AGO("入库距今天数", RuleValueKind.NUMBER),
    SAMPLE_RATE("采样率 (Hz)", RuleValueKind.NUMBER),
    BIT_DEPTH("位深 (bit)", RuleValueKind.NUMBER),
    BITRATE_KBPS("码率 (kbps)", RuleValueKind.NUMBER),
    FILE_SIZE_MB("文件大小 (MB)", RuleValueKind.NUMBER),
    IS_FAVORITE("已收藏", RuleValueKind.BOOLEAN),
    IS_READABLE("文件可读", RuleValueKind.BOOLEAN),
    IS_DUPLICATE("属于重复曲目", RuleValueKind.BOOLEAN),
    VERDICT("无损鉴伪结论", RuleValueKind.ENUM_VERDICT),
    HAS_ISSUE("包含体检问题", RuleValueKind.ENUM_ISSUE)
}

@Serializable
enum class RuleValueKind {
    TEXT,
    NUMBER,
    BOOLEAN,
    ENUM_VERDICT,
    ENUM_ISSUE
}

@Serializable
enum class RuleOperator(val displayName: String) {
    EQUALS("等于"),
    NOT_EQUALS("不等于"),
    CONTAINS("包含"),
    NOT_CONTAINS("不包含"),
    GREATER_THAN("大于"),
    GREATER_OR_EQUAL("大于等于"),
    LESS_THAN("小于"),
    LESS_OR_EQUAL("小于等于"),
    IN_LIST("属于任一项 (逗号分隔)"),
    IS_EMPTY("为空"),
    IS_NOT_EMPTY("非空"),
    IS_TRUE("为真"),
    IS_FALSE("为假")
}

@Serializable
data class SmartPlaylistCondition(
    val field: RuleField,
    val operator: RuleOperator,
    val value: String = ""
)

@Serializable
data class RuleGroup(
    val combinator: RuleCombinator = RuleCombinator.AND,
    val conditions: List<SmartPlaylistCondition> = emptyList(),
    val nestedGroups: List<RuleGroup> = emptyList()
)

@Serializable
enum class SortField(val displayName: String) {
    TITLE("歌曲标题"),
    ARTIST("艺术家"),
    ALBUM("专辑"),
    YEAR("发行年份"),
    ADDED_TIME("入库时间"),
    PLAY_COUNT("播放次数"),
    SAMPLE_RATE("采样率"),
    BITRATE("码率"),
    DURATION("时长"),
    QUALITY_RANK("综合音质评分"),
    RANDOM("随机打乱")
}

@Serializable
enum class SortDirection(val displayName: String) {
    ASC("升序"),
    DESC("降序")
}

@Serializable
data class SmartPlaylistDefinition(
    val id: String,
    val name: String,
    val description: String = "",
    val rootGroup: RuleGroup = RuleGroup(),
    val sortField: SortField = SortField.ADDED_TIME,
    val sortDirection: SortDirection = SortDirection.DESC,
    /** 0 表示不限曲目数量（匹配全库），> 0 表示按排序截取前 N 首 */
    val maxTracks: Int = 0,
    val autoSyncOnScan: Boolean = false,
    val linkedNativePlaylistId: String? = null,
    val isBuiltInPreset: Boolean = false,
    val lastSyncedAtMs: Long = 0L,
    val lastMatchedCount: Int = 0
)

data class PlaylistSyncResult(
    val definitionId: String,
    val playlistName: String,
    val matchedCount: Int,
    val nativeSynced: Boolean,
    val nativePlaylistId: String? = null,
    val addedCount: Int = 0,
    val removedCount: Int = 0,
    val m3u8Path: String? = null,
    val message: String = ""
)

data class HostBridgeDiagnostics(
    val spwVersion: String = "unknown",
    val sidebarHookReady: Boolean = false,
    val sidebarStatus: String = "初始化中",
    val nativePlaylistReady: Boolean = false,
    val nativePlaylistStatus: String = "待探测",
    val trackRepoReady: Boolean = false,
    val trackRepoStatus: String = "待探测",
    val bassDecoderReady: Boolean = false,
    val bassDecoderStatus: String = "待探测",
    val bassLoadedPlugins: List<String> = emptyList()
)
