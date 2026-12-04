package com.saltaudit.spw.audit.playlist

import com.saltaudit.spw.audit.model.RuleCombinator
import com.saltaudit.spw.audit.model.RuleField
import com.saltaudit.spw.audit.model.RuleGroup
import com.saltaudit.spw.audit.model.RuleOperator
import com.saltaudit.spw.audit.model.SmartPlaylistCondition
import com.saltaudit.spw.audit.model.SmartPlaylistDefinition
import com.saltaudit.spw.audit.model.SortDirection
import com.saltaudit.spw.audit.model.SortField

/**
 * Six practical audiophile smart playlists shipped as built-in presets.
 *
 * Every preset is pure data; the user can clone and tweak them in the rule builder without
 * mutating the built-in definitions (they are rebuilt from scratch on each call).
 */
object SmartPlaylistPresets {

    /** 0 表示不限数量，完整收录全部匹配曲目 */
    const val PRESET_MAX_TRACKS = 0

    fun defaultPresets(): List<SmartPlaylistDefinition> = listOf(
        SmartPlaylistDefinition(
            id = "preset-hires",
            name = "真 Hi-Res 无损精选",
            description = "通过频谱鉴伪确认为真 Hi-Res，且采样率不低于 96kHz 的高规格曲目。",
            rootGroup = RuleGroup(
                combinator = RuleCombinator.AND,
                conditions = listOf(
                    SmartPlaylistCondition(
                        field = RuleField.VERDICT,
                        operator = RuleOperator.EQUALS,
                        value = "TRUE_HIRES"
                    ),
                    SmartPlaylistCondition(
                        field = RuleField.SAMPLE_RATE,
                        operator = RuleOperator.GREATER_OR_EQUAL,
                        value = "96000"
                    )
                )
            ),
            sortField = SortField.SAMPLE_RATE,
            sortDirection = SortDirection.DESC,
            maxTracks = PRESET_MAX_TRACKS,
            isBuiltInPreset = true
        ),

        SmartPlaylistDefinition(
            id = "preset-fake-lossless",
            name = "疑似假无损待核查",
            description = "频谱检测判定为疑似升频转码或高度疑似假无损的曲目，建议人工复听确认。",
            rootGroup = RuleGroup(
                combinator = RuleCombinator.AND,
                conditions = listOf(
                    SmartPlaylistCondition(
                        field = RuleField.VERDICT,
                        operator = RuleOperator.IN_LIST,
                        value = "LIKELY_FAKE_LOSSLESS,SUSPECT_TRANSCODE"
                    )
                )
            ),
            sortField = SortField.QUALITY_RANK,
            sortDirection = SortDirection.ASC,
            maxTracks = PRESET_MAX_TRACKS,
            isBuiltInPreset = true
        ),

        SmartPlaylistDefinition(
            id = "preset-duplicates",
            name = "重复曲目对比清单",
            description = "命中精确重复或元数据重复的曲目，便于逐组对比后保留最佳版本。",
            rootGroup = RuleGroup(
                combinator = RuleCombinator.AND,
                conditions = listOf(
                    SmartPlaylistCondition(
                        field = RuleField.IS_DUPLICATE,
                        operator = RuleOperator.IS_TRUE,
                        value = ""
                    )
                )
            ),
            sortField = SortField.TITLE,
            sortDirection = SortDirection.ASC,
            maxTracks = PRESET_MAX_TRACKS,
            isBuiltInPreset = true
        ),

        SmartPlaylistDefinition(
            id = "preset-recent-lossless",
            name = "最近 30 天新增无损",
            description = "近 30 天内入库、且频谱确认为真无损或真 Hi-Res 的新曲目。",
            rootGroup = RuleGroup(
                combinator = RuleCombinator.AND,
                conditions = listOf(
                    SmartPlaylistCondition(
                        field = RuleField.ADDED_DAYS_AGO,
                        operator = RuleOperator.LESS_OR_EQUAL,
                        value = "30"
                    ),
                    SmartPlaylistCondition(
                        field = RuleField.VERDICT,
                        operator = RuleOperator.IN_LIST,
                        value = "TRUE_HIRES,TRUE_LOSSLESS"
                    )
                )
            ),
            sortField = SortField.ADDED_TIME,
            sortDirection = SortDirection.DESC,
            maxTracks = PRESET_MAX_TRACKS,
            isBuiltInPreset = true
        ),

        SmartPlaylistDefinition(
            id = "preset-unplayed",
            name = "冷宫捞歌（从未播放）",
            description = "文件可读但从未播放过的曲目，适合重新发现被遗忘的收藏。",
            rootGroup = RuleGroup(
                combinator = RuleCombinator.AND,
                conditions = listOf(
                    SmartPlaylistCondition(
                        field = RuleField.PLAY_COUNT,
                        operator = RuleOperator.EQUALS,
                        value = "0"
                    ),
                    SmartPlaylistCondition(
                        field = RuleField.IS_READABLE,
                        operator = RuleOperator.IS_TRUE,
                        value = ""
                    )
                )
            ),
            sortField = SortField.ADDED_TIME,
            sortDirection = SortDirection.DESC,
            maxTracks = PRESET_MAX_TRACKS,
            isBuiltInPreset = true
        ),

        SmartPlaylistDefinition(
            id = "preset-incomplete-meta",
            name = "元数据待完善",
            description = "缺少封面、年份、流派或专辑信息的曲目，便于集中补全标签。",
            rootGroup = RuleGroup(
                combinator = RuleCombinator.AND,
                conditions = listOf(
                    SmartPlaylistCondition(
                        field = RuleField.HAS_ISSUE,
                        operator = RuleOperator.IN_LIST,
                        value = "MISSING_COVER,MISSING_YEAR,MISSING_GENRE,MISSING_ALBUM"
                    )
                )
            ),
            sortField = SortField.ARTIST,
            sortDirection = SortDirection.ASC,
            maxTracks = PRESET_MAX_TRACKS,
            isBuiltInPreset = true
        )
    )
}
