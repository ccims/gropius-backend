package gropius.model.issue.timeline

import com.expediagroup.graphql.generator.annotations.GraphQLDescription
import com.expediagroup.graphql.generator.annotations.GraphQLIgnore
import gropius.model.architecture.IMSProject
import gropius.model.common.AuditedNode
import gropius.model.sync.SyncProvenance
import gropius.model.issue.Issue
import io.github.graphglue.model.*
import java.time.OffsetDateTime

/**
 * Name of the bean defining the templatedFields filter
 */
const val TIMELINE_ITEM_TYPE_FILTER_BEAN = "timelineItemTypeFilter"

@DomainNode
@GraphQLDescription("Supertype of all timeline items. Always part of an Issue.")
@AdditionalFilter(TIMELINE_ITEM_TYPE_FILTER_BEAN)
abstract class TimelineItem(
    createdAt: OffsetDateTime, lastModifiedAt: OffsetDateTime
) : AuditedNode(createdAt, lastModifiedAt) {

    @NodeRelationship(Issue.TIMELINE, Direction.INCOMING)
    @GraphQLDescription("The Issue this TimelineItem is part of.")
    @GraphQLNullable
    @FilterProperty
    val issue by NodeProperty<Issue>()

    @NodeRelationship(ParentTimelineItem.CHILD_ITEMS, Direction.INCOMING)
    @GraphQLDescription("If existing, the parent TimelineItem")
    @FilterProperty
    val parentItem by NodeProperty<ParentTimelineItem?>()

    /**
     * Provenance kind, `null` = LOCAL, see [SyncProvenance]
     */
    @property:GraphQLIgnore
    var provenanceKind: String? = null

    /**
     * Id of the IMSProject this item was imported from (kept even if the IMSProject is deleted)
     */
    @property:GraphQLIgnore
    var provenanceProjectId: String? = null

    /**
     * Native id of the source event / item
     */
    @property:GraphQLIgnore
    var provenanceNativeId: String? = null

    /**
     * Hops of the source item
     */
    @property:GraphQLIgnore
    var provenanceHops: Int? = null

    /**
     * Global change sequence, stamped on every save of this item (see SyncChangeService)
     */
    @property:GraphQLIgnore
    var syncSequence: Long? = null

    @GraphQLDescription("Provenance of this TimelineItem (LOCAL or IMPORTED by a sync).")
    fun provenance(): SyncProvenance =
        SyncProvenance.fromStored(provenanceKind, provenanceProjectId, provenanceNativeId, provenanceHops)

    @NodeRelationship(Issue.IMPORTED_FROM, Direction.OUTGOING)
    @GraphQLDescription("The IMSProject this TimelineItem was imported from by a sync, null if created locally.")
    @FilterProperty
    val importedFrom by NodeProperty<IMSProject?>()

}