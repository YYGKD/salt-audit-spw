package com.saltaudit.spw.audit.audit

import com.saltaudit.spw.audit.model.AuditIssueKind
import com.saltaudit.spw.audit.model.AuditReport
import com.saltaudit.spw.audit.model.AuditedTrack
import com.saltaudit.spw.audit.model.CoverIssue
import com.saltaudit.spw.audit.model.DuplicateGroup
import com.saltaudit.spw.audit.model.DuplicateKind
import com.saltaudit.spw.audit.model.LosslessVerdict
import java.util.EnumMap
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Post-scan library auditor that runs two-tier duplicate detection, tags per-track issues,
 * and computes the overall weighted library health score.
 */
object LibraryAuditor {

    private const val METADATA_DURATION_TOLERANCE_MS = 2500L

    fun buildReport(rawTracks: List<AuditedTrack>): AuditReport {
        if (rawTracks.isEmpty()) {
            return AuditReport(
                tracks = emptyList(),
                totalTracks = 0,
                healthScore = 100,
                generatedAtMs = System.currentTimeMillis()
            )
        }

        val duplicateGroups = ArrayList<DuplicateGroup>()
        val exactDuplicateIds = HashSet<String>()
        val metadataDuplicateIds = HashSet<String>()

        // Tier 1: Exact duplicates via matching audioHash or (partialFileHash + fileSize)
        val exactComponents = findExactDuplicateComponents(rawTracks)
        var exactSeq = 1
        for (component in exactComponents) {
            val tracksInGroup = component.map { rawTracks[it] }
            val keepTrack = selectRecommendedKeep(tracksInGroup)
            val ids = tracksInGroup.map { it.trackId }
            exactDuplicateIds.addAll(ids)
            val displayName = keepTrack.title.ifBlank { keepTrack.path.substringAfterLast('\\').substringAfterLast('/') }
            duplicateGroups.add(
                DuplicateGroup(
                    groupId = "exact-${exactSeq++}",
                    kind = DuplicateKind.EXACT_AUDIO,
                    label = "$displayName (${tracksInGroup.size} 个精确重复)",
                    recommendedKeepId = keepTrack.trackId,
                    trackIds = ids
                )
            )
        }

        // Tier 2: Metadata match (normalized title + artist, duration within +-2500ms), excluding Tier 1 tracks
        val remainingTracks = rawTracks.filter { it.trackId !in exactDuplicateIds }
        val byMetaKey = LinkedHashMap<Pair<String, String>, MutableList<AuditedTrack>>()
        for (track in remainingTracks) {
            val normTitle = normalizeMetadataText(track.title)
            if (normTitle.isEmpty()) continue
            val normArtist = normalizeMetadataText(track.artist)
            byMetaKey.getOrPut(normTitle to normArtist) { ArrayList() }.add(track)
        }

        var metaSeq = 1
        for ((_, candidates) in byMetaKey) {
            if (candidates.size < 2) continue
            val sorted = candidates.sortedBy { it.durationMs }
            val clusters = ArrayList<MutableList<AuditedTrack>>()
            for (track in sorted) {
                val targetCluster = clusters.lastOrNull()?.takeIf { cluster ->
                    abs(track.durationMs - cluster.first().durationMs) <= METADATA_DURATION_TOLERANCE_MS
                }
                if (targetCluster != null) {
                    targetCluster.add(track)
                } else {
                    clusters.add(mutableListOf(track))
                }
            }

            for (cluster in clusters) {
                if (cluster.size < 2) continue
                val keepTrack = selectRecommendedKeep(cluster)
                val ids = cluster.map { it.trackId }
                metadataDuplicateIds.addAll(ids)
                val artistLabel = keepTrack.artist.ifBlank { "未知艺术家" }
                val titleLabel = keepTrack.title.ifBlank { "未知曲目" }
                duplicateGroups.add(
                    DuplicateGroup(
                        groupId = "meta-${metaSeq++}",
                        kind = DuplicateKind.METADATA_MATCH,
                        label = "$artistLabel - $titleLabel (${cluster.size} 个曲目版本)",
                        recommendedKeepId = keepTrack.trackId,
                        trackIds = ids
                    )
                )
            }
        }

        val issueCounts = EnumMap<AuditIssueKind, Int>(AuditIssueKind::class.java)
        val enrichedTracks = ArrayList<AuditedTrack>(rawTracks.size)

        for (track in rawTracks) {
            val issues = ArrayList<AuditIssueKind>(6)
            if (!track.readable || track.verdict == LosslessVerdict.UNREADABLE) {
                issues.add(AuditIssueKind.UNREADABLE_FILE)
            }
            when (track.verdict) {
                LosslessVerdict.LIKELY_FAKE_LOSSLESS -> issues.add(AuditIssueKind.FAKE_LOSSLESS)
                LosslessVerdict.SUSPECT_TRANSCODE -> issues.add(AuditIssueKind.SUSPECT_TRANSCODE)
                else -> Unit
            }
            if (track.trackId in exactDuplicateIds) {
                issues.add(AuditIssueKind.DUPLICATE_EXACT)
            } else if (track.trackId in metadataDuplicateIds) {
                issues.add(AuditIssueKind.DUPLICATE_METADATA)
            }
            when (track.coverInfo.issue) {
                CoverIssue.MISSING -> issues.add(AuditIssueKind.MISSING_COVER)
                CoverIssue.LOW_RES -> issues.add(AuditIssueKind.LOW_RES_COVER)
                CoverIssue.OVERSIZED -> issues.add(AuditIssueKind.OVERSIZED_COVER)
                CoverIssue.NONE -> Unit
            }
            if (track.year <= 0) issues.add(AuditIssueKind.MISSING_YEAR)
            if (track.genre.isBlank()) issues.add(AuditIssueKind.MISSING_GENRE)
            if (track.album.isBlank()) issues.add(AuditIssueKind.MISSING_ALBUM)

            for (issue in issues) {
                issueCounts[issue] = (issueCounts[issue] ?: 0) + 1
            }

            enrichedTracks.add(track.copy(issues = issues))
        }

        val allDuplicateIds = HashSet<String>(exactDuplicateIds.size + metadataDuplicateIds.size).apply {
            addAll(exactDuplicateIds)
            addAll(metadataDuplicateIds)
        }

        val healthScore = computeHealthScore(enrichedTracks.size, issueCounts)

        return AuditReport(
            tracks = enrichedTracks,
            totalTracks = enrichedTracks.size,
            losslessCount = enrichedTracks.count { it.verdict.isLosslessContainer },
            hiresCount = enrichedTracks.count { it.verdict == LosslessVerdict.TRUE_HIRES },
            trueLosslessCount = enrichedTracks.count { it.verdict == LosslessVerdict.TRUE_LOSSLESS },
            suspectCount = enrichedTracks.count { it.verdict == LosslessVerdict.SUSPECT_TRANSCODE },
            fakeLosslessCount = enrichedTracks.count { it.verdict == LosslessVerdict.LIKELY_FAKE_LOSSLESS },
            lossyCount = enrichedTracks.count { it.verdict == LosslessVerdict.LOSSY_SOURCE },
            unreadableCount = enrichedTracks.count { !it.readable || it.verdict == LosslessVerdict.UNREADABLE },
            duplicateGroups = duplicateGroups,
            duplicateTrackIds = allDuplicateIds,
            issueCounts = issueCounts.toMap(),
            healthScore = healthScore,
            generatedAtMs = System.currentTimeMillis()
        )
    }

    private fun findExactDuplicateComponents(tracks: List<AuditedTrack>): List<List<Int>> {
        val n = tracks.size
        val parent = IntArray(n) { it }

        fun find(x: Int): Int {
            var cur = x
            while (parent[cur] != cur) {
                parent[cur] = parent[parent[cur]]
                cur = parent[cur]
            }
            return cur
        }

        fun union(a: Int, b: Int) {
            val ra = find(a)
            val rb = find(b)
            if (ra != rb) parent[rb] = ra
        }

        val byAudioHash = HashMap<String, Int>()
        val byPartialFile = HashMap<Pair<String, Long>, Int>()

        for (i in tracks.indices) {
            val t = tracks[i]
            if (t.audioHash.isNotBlank()) {
                val key = t.audioHash.trim().lowercase()
                val prev = byAudioHash.putIfAbsent(key, i)
                if (prev != null) union(prev, i)
            }
            if (t.partialFileHash.isNotBlank() && t.fileSize > 0L) {
                val key = t.partialFileHash to t.fileSize
                val prev = byPartialFile.putIfAbsent(key, i)
                if (prev != null) union(prev, i)
            }
        }

        val groups = LinkedHashMap<Int, MutableList<Int>>()
        for (i in tracks.indices) {
            val root = find(i)
            groups.getOrPut(root) { ArrayList(2) }.add(i)
        }
        return groups.values.filter { it.size >= 2 }
    }

    internal fun selectRecommendedKeep(candidates: List<AuditedTrack>): AuditedTrack {
        return candidates.maxWith(
            Comparator { a, b ->
                var cmp = a.qualityRankScore.compareTo(b.qualityRankScore)
                if (cmp != 0) return@Comparator cmp

                cmp = a.isFavorite.compareTo(b.isFavorite)
                if (cmp != 0) return@Comparator cmp

                cmp = a.playCount.compareTo(b.playCount)
                if (cmp != 0) return@Comparator cmp

                // Earliest positive addedTimeMs wins (so larger timestamp loses)
                val aAdded = if (a.addedTimeMs > 0L) a.addedTimeMs else Long.MAX_VALUE
                val bAdded = if (b.addedTimeMs > 0L) b.addedTimeMs else Long.MAX_VALUE
                cmp = bAdded.compareTo(aAdded)
                if (cmp != 0) return@Comparator cmp

                b.trackId.compareTo(a.trackId)
            }
        )
    }

    internal fun normalizeMetadataText(raw: String): String {
        if (raw.isBlank()) return ""
        val sb = StringBuilder(raw.length)
        for (ch in raw.lowercase()) {
            if (ch.isLetterOrDigit()) {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun computeHealthScore(totalTracks: Int, issueCounts: Map<AuditIssueKind, Int>): Int {
        if (totalTracks <= 0) return 100
        if (issueCounts.isEmpty()) return 100

        val weights = mapOf(
            AuditIssueKind.UNREADABLE_FILE to 80.0,
            AuditIssueKind.FAKE_LOSSLESS to 65.0,
            AuditIssueKind.SUSPECT_TRANSCODE to 35.0,
            AuditIssueKind.DUPLICATE_EXACT to 25.0,
            AuditIssueKind.DUPLICATE_METADATA to 15.0,
            AuditIssueKind.MISSING_COVER to 12.0,
            AuditIssueKind.LOW_RES_COVER to 8.0,
            AuditIssueKind.OVERSIZED_COVER to 6.0,
            AuditIssueKind.MISSING_ALBUM to 6.0,
            AuditIssueKind.MISSING_YEAR to 4.0,
            AuditIssueKind.MISSING_GENRE to 3.0
        )

        var totalPenalty = 0.0
        var totalIssues = 0
        for ((kind, count) in issueCounts) {
            if (count <= 0) continue
            totalIssues += count
            val weight = weights[kind] ?: 5.0
            totalPenalty += weight * (count.toDouble() / totalTracks.toDouble())
        }

        val score = (100.0 - totalPenalty).roundToInt().coerceIn(0, 100)
        return if (totalIssues > 0 && score == 100) 99 else score
    }
}
