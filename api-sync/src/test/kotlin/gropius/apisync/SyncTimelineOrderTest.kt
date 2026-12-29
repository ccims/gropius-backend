package gropius.apisync

import gropius.apisync.service.SyncTimelineOrder
import gropius.model.issue.timeline.TitleChangedEvent
import gropius.model.sync.ProvenanceKind
import org.junit.jupiter.api.Test
import java.time.OffsetDateTime
import java.time.ZoneOffset
import kotlin.test.assertEquals

/**
 * Fold order (ARCHITECTURE.md §5): createdAt, then IMPORTED before LOCAL, then id.
 */
class SyncTimelineOrderTest {

    private val t = OffsetDateTime.of(2024, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC)

    private fun event(title: String, at: OffsetDateTime, kind: ProvenanceKind?, id: String?): TitleChangedEvent {
        val event = TitleChangedEvent(at, at, "", title)
        event.provenanceKind = kind?.name
        ids[event] = id
        return event
    }

    /** ids by event (rawId is assigned by GraphGlue on save) */
    private val ids = java.util.IdentityHashMap<TitleChangedEvent, String?>()

    private val order = SyncTimelineOrder.comparator { ids[it] }

    @Test
    fun `equal timestamps - imported first, then local, each by id`() {
        val local2 = event("local2", t, null, "b")
        val local1 = event("local1", t, ProvenanceKind.LOCAL, "a")
        val imported2 = event("imported2", t, ProvenanceKind.IMPORTED, "z")
        val imported1 = event("imported1", t, ProvenanceKind.IMPORTED, "c")
        val unsaved = event("unsaved", t, ProvenanceKind.IMPORTED, null)
        val earlierLocal = event("earlier", t.minusNanos(1), null, "y")
        val laterImported = event("later", t.plusSeconds(1), ProvenanceKind.IMPORTED, "0")
        val sorted = listOf(local2, laterImported, imported2, unsaved, local1, earlierLocal, imported1)
            .sortedWith(order)
        assertEquals(
            listOf("earlier", "imported1", "imported2", "unsaved", "local1", "local2", "later"),
            sorted.map { it.newTitle }
        )
    }

    @Test
    fun `timestamps compare as instants across offsets`() {
        val imported = event("imported", t.withOffsetSameInstant(ZoneOffset.ofHours(2)), ProvenanceKind.IMPORTED, "z")
        val local = event("local", t, null, "a")
        assertEquals(listOf("imported", "local"), listOf(local, imported).sortedWith(order).map { it.newTitle })
    }
}
