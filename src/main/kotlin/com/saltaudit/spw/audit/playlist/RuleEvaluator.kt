package com.saltaudit.spw.audit.playlist

import com.saltaudit.spw.audit.model.AuditIssueKind
import com.saltaudit.spw.audit.model.AuditedTrack
import com.saltaudit.spw.audit.model.LosslessVerdict
import com.saltaudit.spw.audit.model.RuleCombinator
import com.saltaudit.spw.audit.model.RuleField
import com.saltaudit.spw.audit.model.RuleGroup
import com.saltaudit.spw.audit.model.RuleOperator
import com.saltaudit.spw.audit.model.RuleValueKind
import com.saltaudit.spw.audit.model.SmartPlaylistCondition
import com.saltaudit.spw.audit.model.SmartPlaylistDefinition
import com.saltaudit.spw.audit.model.SortDirection
import com.saltaudit.spw.audit.model.SortField
import kotlin.random.Random

/**
 * Pure, side-effect-free rule engine for smart playlists.
 *
 * Design notes:
 * - Every [RuleField] is evaluated explicitly; unsupported operator/field combinations return
 *   `false` rather than silently matching (fail-closed), so a misconfigured rule never leaks
 *   the whole library into a playlist.
 * - An empty [RuleGroup] (no conditions, no nested groups) matches every track, which lets the
 *   UI start from "all tracks" and add constraints incrementally.
 * - [SortField.RANDOM] is seeded from the definition id + `nowMs`, so repeated evaluation with
 *   the same inputs is reproducible (important for tests and sync diffs).
 */
object RuleEvaluator {

    private const val MILLIS_PER_DAY = 86_400_000.0
    private const val BYTES_PER_MB = 1024.0 * 1024.0

    data class EvaluationResult(
        val totalMatched: Int,
        val tracks: List<AuditedTrack>
    )

    fun evaluate(
        definition: SmartPlaylistDefinition,
        tracks: List<AuditedTrack>,
        duplicateTrackIds: Set<String> = emptySet(),
        nowMs: Long = System.currentTimeMillis()
    ): List<AuditedTrack> = evaluateWithTotal(definition, tracks, duplicateTrackIds, nowMs).tracks

    fun evaluateWithTotal(
        definition: SmartPlaylistDefinition,
        tracks: List<AuditedTrack>,
        duplicateTrackIds: Set<String> = emptySet(),
        nowMs: Long = System.currentTimeMillis()
    ): EvaluationResult {
        val matched = tracks.filter { matchesGroup(definition.rootGroup, it, duplicateTrackIds, nowMs) }
        val sorted = if (definition.sortField == SortField.RANDOM) {
            matched.shuffled(Random(randomSeed(definition, nowMs)))
        } else {
            matched.sortedWith(comparatorFor(definition.sortField, definition.sortDirection))
        }
        val capped = if (definition.maxTracks > 0) sorted.take(definition.maxTracks) else sorted
        return EvaluationResult(totalMatched = matched.size, tracks = capped)
    }

    /** Operators exposed to the UI rule builder for the given field kind. */
    fun operatorsFor(kind: RuleValueKind): List<RuleOperator> = when (kind) {
        RuleValueKind.TEXT -> listOf(
            RuleOperator.EQUALS,
            RuleOperator.NOT_EQUALS,
            RuleOperator.CONTAINS,
            RuleOperator.NOT_CONTAINS,
            RuleOperator.IN_LIST,
            RuleOperator.IS_EMPTY,
            RuleOperator.IS_NOT_EMPTY
        )

        RuleValueKind.NUMBER -> listOf(
            RuleOperator.EQUALS,
            RuleOperator.NOT_EQUALS,
            RuleOperator.GREATER_THAN,
            RuleOperator.GREATER_OR_EQUAL,
            RuleOperator.LESS_THAN,
            RuleOperator.LESS_OR_EQUAL
        )

        RuleValueKind.BOOLEAN -> listOf(
            RuleOperator.IS_TRUE,
            RuleOperator.IS_FALSE,
            RuleOperator.EQUALS
        )

        RuleValueKind.ENUM_VERDICT -> listOf(
            RuleOperator.EQUALS,
            RuleOperator.NOT_EQUALS,
            RuleOperator.IN_LIST
        )

        RuleValueKind.ENUM_ISSUE -> listOf(
            RuleOperator.EQUALS,
            RuleOperator.NOT_EQUALS,
            RuleOperator.CONTAINS,
            RuleOperator.NOT_CONTAINS,
            RuleOperator.IN_LIST,
            RuleOperator.IS_EMPTY,
            RuleOperator.IS_NOT_EMPTY
        )
    }

    // ---------------------------------------------------------------------
    // Group / condition evaluation
    // ---------------------------------------------------------------------

    private fun matchesGroup(
        group: RuleGroup,
        track: AuditedTrack,
        duplicateTrackIds: Set<String>,
        nowMs: Long
    ): Boolean {
        val hasConditions = group.conditions.isNotEmpty()
        val hasNested = group.nestedGroups.isNotEmpty()
        if (!hasConditions && !hasNested) return true

        fun conditionMatches(condition: SmartPlaylistCondition) =
            matchesCondition(condition, track, duplicateTrackIds, nowMs)

        fun nestedMatches(nested: RuleGroup) =
            matchesGroup(nested, track, duplicateTrackIds, nowMs)

        return when (group.combinator) {
            RuleCombinator.AND -> group.conditions.all(::conditionMatches) &&
                group.nestedGroups.all(::nestedMatches)

            RuleCombinator.OR -> group.conditions.any(::conditionMatches) ||
                group.nestedGroups.any(::nestedMatches)
        }
    }

    private fun matchesCondition(
        condition: SmartPlaylistCondition,
        track: AuditedTrack,
        duplicateTrackIds: Set<String>,
        nowMs: Long
    ): Boolean {
        val field = condition.field
        val operator = condition.operator
        val rawValue = condition.value
        return when (field.valueKind) {
            RuleValueKind.TEXT -> matchText(textValue(field, track), operator, rawValue)
            RuleValueKind.NUMBER -> matchNumber(numberValue(field, track, nowMs), operator, rawValue)
            RuleValueKind.BOOLEAN -> matchBoolean(booleanValue(field, track, duplicateTrackIds), operator, rawValue)
            RuleValueKind.ENUM_VERDICT -> matchVerdict(track.verdict, operator, rawValue)
            RuleValueKind.ENUM_ISSUE -> matchIssues(track.issues, operator, rawValue)
        }
    }

    private fun textValue(field: RuleField, track: AuditedTrack): String = when (field) {
        RuleField.TITLE -> track.title
        RuleField.ARTIST -> track.artist
        RuleField.ALBUM -> track.album
        RuleField.GENRE -> track.genre
        RuleField.PATH -> track.path
        RuleField.FORMAT -> track.format
        else -> ""
    }

    private fun numberValue(field: RuleField, track: AuditedTrack, nowMs: Long): Double = when (field) {
        RuleField.YEAR -> track.year.toDouble()
        RuleField.DURATION_SEC -> track.durationMs / 1000.0
        RuleField.PLAY_COUNT -> track.playCount.toDouble()
        RuleField.ADDED_DAYS_AGO -> if (track.addedTimeMs > 0L) {
            (nowMs - track.addedTimeMs) / MILLIS_PER_DAY
        } else {
            Double.MAX_VALUE
        }

        RuleField.SAMPLE_RATE -> track.sampleRate.toDouble()
        RuleField.BIT_DEPTH -> track.bitsPerSample.toDouble()
        RuleField.BITRATE_KBPS -> track.bitrateKbps.toDouble()
        RuleField.FILE_SIZE_MB -> track.fileSize / BYTES_PER_MB
        else -> Double.NaN
    }

    private fun booleanValue(field: RuleField, track: AuditedTrack, duplicateTrackIds: Set<String>): Boolean =
        when (field) {
            RuleField.IS_FAVORITE -> track.isFavorite
            RuleField.IS_READABLE -> track.readable
            RuleField.IS_DUPLICATE -> track.trackId in duplicateTrackIds
            else -> false
        }

    // ---------------------------------------------------------------------
    // Operator implementations
    // ---------------------------------------------------------------------

    private fun matchText(actual: String, operator: RuleOperator, rawValue: String): Boolean {
        val expected = rawValue.trim()
        return when (operator) {
            RuleOperator.EQUALS -> actual.equals(expected, ignoreCase = true)
            RuleOperator.NOT_EQUALS -> !actual.equals(expected, ignoreCase = true)
            RuleOperator.CONTAINS -> expected.isNotEmpty() && actual.contains(expected, ignoreCase = true)
            RuleOperator.NOT_CONTAINS -> expected.isEmpty() || !actual.contains(expected, ignoreCase = true)
            RuleOperator.IN_LIST -> {
                val candidates = splitList(rawValue)
                candidates.isNotEmpty() && candidates.any { actual.equals(it, ignoreCase = true) }
            }

            RuleOperator.IS_EMPTY -> actual.isBlank()
            RuleOperator.IS_NOT_EMPTY -> actual.isNotBlank()
            else -> false
        }
    }

    private fun matchNumber(actual: Double, operator: RuleOperator, rawValue: String): Boolean {
        if (actual.isNaN()) return false
        val expected = rawValue.trim().toDoubleOrNull() ?: return false
        return when (operator) {
            RuleOperator.EQUALS -> actual == expected
            RuleOperator.NOT_EQUALS -> actual != expected
            RuleOperator.GREATER_THAN -> actual > expected
            RuleOperator.GREATER_OR_EQUAL -> actual >= expected
            RuleOperator.LESS_THAN -> actual < expected
            RuleOperator.LESS_OR_EQUAL -> actual <= expected
            else -> false
        }
    }

    private fun matchBoolean(actual: Boolean, operator: RuleOperator, rawValue: String): Boolean =
        when (operator) {
            RuleOperator.IS_TRUE -> actual
            RuleOperator.IS_FALSE -> !actual
            RuleOperator.EQUALS -> parseBoolean(rawValue)?.let { actual == it } ?: false
            else -> false
        }

    private fun matchVerdict(actual: LosslessVerdict, operator: RuleOperator, rawValue: String): Boolean {
        val candidates = splitList(rawValue).mapNotNull(::parseVerdict)
        return when (operator) {
            RuleOperator.EQUALS -> candidates.any { it == actual }
            RuleOperator.NOT_EQUALS -> candidates.isNotEmpty() && candidates.none { it == actual }
            RuleOperator.IN_LIST -> candidates.any { it == actual }
            else -> false
        }
    }

    private fun matchIssues(actual: List<AuditIssueKind>, operator: RuleOperator, rawValue: String): Boolean {
        val tokens = splitList(rawValue)
        val exact = tokens.mapNotNull(::parseIssue).toSet()
        val containsToken = { token: String ->
            token.isNotEmpty() && actual.any { issue ->
                issue.name.contains(token, ignoreCase = true) ||
                    issue.displayName.contains(token, ignoreCase = true)
            }
        }
        return when (operator) {
            RuleOperator.EQUALS -> exact.any { it in actual }
            RuleOperator.NOT_EQUALS -> exact.isNotEmpty() && exact.none { it in actual }
            RuleOperator.CONTAINS -> tokens.any(containsToken)
            RuleOperator.NOT_CONTAINS -> tokens.none(containsToken)
            RuleOperator.IN_LIST -> exact.any { it in actual }
            RuleOperator.IS_EMPTY -> actual.isEmpty()
            RuleOperator.IS_NOT_EMPTY -> actual.isNotEmpty()
            else -> false
        }
    }

    private fun splitList(rawValue: String): List<String> =
        rawValue.split(',', ';')
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    private fun parseBoolean(rawValue: String): Boolean? = when (rawValue.trim().lowercase()) {
        "true", "1", "yes", "y", "是", "真" -> true
        "false", "0", "no", "n", "否", "假" -> false
        else -> null
    }

    private fun parseVerdict(rawValue: String): LosslessVerdict? {
        val token = rawValue.trim()
        if (token.isEmpty()) return null
        return LosslessVerdict.entries.firstOrNull {
            it.name.equals(token, ignoreCase = true) ||
                it.displayName.equals(token, ignoreCase = true)
        }
    }

    private fun parseIssue(rawValue: String): AuditIssueKind? {
        val token = rawValue.trim()
        if (token.isEmpty()) return null
        return AuditIssueKind.entries.firstOrNull {
            it.name.equals(token, ignoreCase = true) ||
                it.displayName.equals(token, ignoreCase = true)
        }
    }

    // ---------------------------------------------------------------------
    // Sorting
    // ---------------------------------------------------------------------

    private fun randomSeed(definition: SmartPlaylistDefinition, nowMs: Long): Int =
        definition.id.hashCode() * 31 + (nowMs xor (nowMs ushr 32)).toInt()

    private fun comparatorFor(field: SortField, direction: SortDirection): Comparator<AuditedTrack> {
        val base: Comparator<AuditedTrack> = when (field) {
            SortField.TITLE -> compareBy(String.CASE_INSENSITIVE_ORDER) { it.title }
            SortField.ARTIST -> compareBy(String.CASE_INSENSITIVE_ORDER) { it.artist }
            SortField.ALBUM -> compareBy(String.CASE_INSENSITIVE_ORDER) { it.album }
            SortField.YEAR -> compareBy { it.year }
            SortField.ADDED_TIME -> compareBy { it.addedTimeMs }
            SortField.PLAY_COUNT -> compareBy { it.playCount }
            SortField.SAMPLE_RATE -> compareBy { it.sampleRate }
            SortField.BITRATE -> compareBy { it.bitrateKbps }
            SortField.DURATION -> compareBy { it.durationMs }
            SortField.QUALITY_RANK -> compareBy { it.qualityRankScore }
            // RANDOM is handled before this point; keep a stable deterministic order for safety.
            SortField.RANDOM -> compareBy(String.CASE_INSENSITIVE_ORDER) { it.title }
        }
        return if (direction == SortDirection.DESC) base.reversed() else base
    }
}
