package gropius.apisync.service

import gropius.model.issue.timeline.TimelineItem
import gropius.model.sync.ProvenanceKind

/**
 * Order of timeline items used to fold derived issue state (ARCHITECTURE.md §5): by `createdAt`; on equal timestamps
 * IMPORTED items come before LOCAL ones (so the LOCAL change wins), then by insertion ([ORDER]: the sync sequence of the
 * api-sync batch which created the item, Cypher-only, 0 if absent; items which are not saved yet come last, in insertion
 * order), then by timeline item id. The snapshot queries use the same order ([cypherOrderDesc]).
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

    /** Cypher-only property: insertion order of IMPORTED items (sync sequence of the creating batch) */
    const val ORDER = "syncOrder"

    /**
     * The order including the insertion order [orders] (by item id) of saved items; unsaved items come last and keep
     * their list order (stable sort)
     */
    fun withOrders(orders: Map<String, Long>): Comparator<TimelineItem> = compareBy(
        { it.createdAt.toInstant() }, { provenanceRank(it) },
        { it.rawId?.let { id -> orders[id] ?: 0L } ?: Long.MAX_VALUE }, { it.rawId ?: UNSAVED }
    )

    override fun compare(a: TimelineItem, b: TimelineItem): Int = comparator.compare(a, b)

    /**
     * Cypher ORDER BY expression (descending, i.e. latest first) for timeline item variable [v]
     */
    fun cypherOrderDesc(v: String) =
        "$v.createdAt DESC, CASE WHEN $v.provenanceKind = 'IMPORTED' THEN 0 ELSE 1 END DESC, coalesce($v.$ORDER, 0) DESC, $v.id DESC"
}
