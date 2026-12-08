package gropius.apisync.service

import gropius.model.issue.timeline.TimelineItem
import gropius.model.sync.ProvenanceKind

/**
 * Order of timeline items used to fold derived issue state (ARCHITECTURE.md §5): by `createdAt`; on equal timestamps
 * IMPORTED items come before LOCAL ones (so the LOCAL change wins), then by timeline item id (items which are not
 * saved yet come last). The snapshot queries use the same order ([cypherOrderDesc]).
 */
object SyncTimelineOrder : Comparator<TimelineItem> {

    /** Sorts after every id */
    private const val UNSAVED = "￿"

    /** 0 for IMPORTED, 1 for LOCAL (null provenance = LOCAL) */
    fun provenanceRank(item: TimelineItem): Int = if (item.provenanceKind == ProvenanceKind.IMPORTED.name) 0 else 1

    /**
     * The order with a custom id extractor (used by tests, ids are assigned by GraphGlue on save)
     */
    fun comparator(idOf: (TimelineItem) -> String?): Comparator<TimelineItem> = compareBy(
        { it.createdAt.toInstant() }, { provenanceRank(it) }, { idOf(it) ?: UNSAVED }
    )

    private val comparator = comparator { it.rawId }

    override fun compare(a: TimelineItem, b: TimelineItem): Int = comparator.compare(a, b)

    /**
     * Cypher ORDER BY expression (descending, i.e. latest first) for timeline item variable [v]
     */
    fun cypherOrderDesc(v: String) =
        "$v.createdAt DESC, CASE WHEN $v.provenanceKind = 'IMPORTED' THEN 0 ELSE 1 END DESC, $v.id DESC"
}
