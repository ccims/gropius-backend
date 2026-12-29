package gropius.model.issue

import com.expediagroup.graphql.generator.annotations.GraphQLDescription
import com.expediagroup.graphql.generator.annotations.GraphQLIgnore
import gropius.model.architecture.AffectedByIssue
import gropius.model.architecture.IMSIssue
import gropius.model.architecture.IMSProject
import gropius.model.architecture.Trackable
import gropius.model.attachment.Attachment
import gropius.model.common.AuditedNode
import gropius.authorization.checkPermission
import gropius.authorization.gropiusAuthorizationContext
import gropius.model.sync.IssueSyncLink
import gropius.model.sync.SyncNotification
import gropius.model.sync.SyncProvenance
import gropius.service.sync.SyncReadScope
import gropius.service.sync.SyncReadService
import graphql.schema.DataFetchingEnvironment
import org.springframework.beans.factory.annotation.Autowired
import gropius.model.issue.timeline.*
import gropius.model.template.*
import gropius.model.user.User
import gropius.model.user.permission.NodePermission
import gropius.model.user.permission.TrackablePermission
import io.github.graphglue.model.*
import org.springframework.data.neo4j.core.schema.CompositeProperty
import java.time.OffsetDateTime

@DomainNode(searchQueryName = "searchIssues")
@GraphQLDescription(
    """An Issue in the Gropius system.
    Issues can be used to report bugs, request features, ask questions, ...
    Issues are synced to all IMSProjects of Trackables they are part of.
    All changes to the Issue are reflected by the timeline.
    READ is granted if READ is granted on any Trackable in `trackables`.
    Caution: due to confidentiality reasons, updates to `incomingRelations` do not cause updates on `lastModifiedBy`
    and `participants`, however, `lastModifiedAt` and `lastUpdatedAt` is still changed.
    The same applies to RelatedByIssueEvent, RemovedIncomingRelationEvent and IncomingRelationTypeChangedEvent.
    """
)
@Authorization(NodePermission.READ, allowFromRelated = ["trackables"])
@Authorization(TrackablePermission.MODERATOR, allowFromRelated = ["trackables"])
@Authorization(TrackablePermission.COMMENT, allowFromRelated = ["trackables"])
@Authorization(TrackablePermission.MANAGE_ISSUES, allowFromRelated = ["trackables"])
@Authorization(TrackablePermission.EXPORT_ISSUES, allowFromRelated = ["trackables"])
class Issue(
    createdAt: OffsetDateTime,
    lastModifiedAt: OffsetDateTime,
    @property:GraphQLIgnore
    @CompositeProperty
    override val templatedFields: MutableMap<String, String>,
    @property:GraphQLDescription("Title of the Issue, usually a short description of the Issue.")
    @FilterProperty
    @OrderProperty
    @SearchProperty
    var title: String,
    @property:GraphQLIgnore
    @SearchProperty
    var bodyBody: String,
    @property:GraphQLDescription("The DateTime when the Issue was last updated, this includes a changed timeline.")
    @FilterProperty
    @OrderProperty
    var lastUpdatedAt: OffsetDateTime
) : AuditedNode(createdAt, lastModifiedAt), MutableTemplatedNode {

    companion object {
        const val TIMELINE = "TIMELINE"
        const val ISSUE_COMMENT = "ISSUE_COMMENT"
        const val BODY = "BODY"
        const val TYPE = "TYPE"
        const val STATE = "STATE"
        const val PRIORITY = "PRIORITY"
        const val LABEL = "LABEL"
        const val ARTEFACT = "ARTEFACT"
        const val PARTICIPANT = "PARTICIPANT"
        const val INCOMING_RELATION = "INCOMING_RELATION"
        const val OUTGOING_RELATION = "OUTGOING_RELATION"
        const val ASSIGNMENT = "ASSIGNMENT"
        const val PINNED_ON = "PINNED_ON"
        const val AFFECTS = "AFFECTS"
        const val ISSUE_BOARD_ITEM = "ISSUE_BOARD_ITEM"
        const val IMPORTED_FROM = "IMPORTED_FROM"
        const val PUBLISHED_TO = "PUBLISHED_TO"
        const val ATTACHMENT = "ATTACHMENT"
    }

    @property:GraphQLDescription(
        """Family identity of the Issue (origin id), set by the sync for imported Issues,
        e.g. `github:github.com:issue:123`. Null for Issues created in this Gropius instance
        (their origin is `gropius:<instanceId>:issue:<id>`).
        """
    )
    @FilterProperty
    var origin: String? = null

    /**
     * Additional origin ids of the same family (family union), stored list
     */
    @property:GraphQLIgnore
    var originAliases: List<String>? = null

    /**
     * Provenance kind, `null` = LOCAL, see [SyncProvenance]
     */
    @property:GraphQLIgnore
    var provenanceKind: String? = null

    /**
     * Id of the IMSProject this Issue was imported from (kept even if the IMSProject is deleted)
     */
    @property:GraphQLIgnore
    var provenanceProjectId: String? = null

    /**
     * Native id of the source issue
     */
    @property:GraphQLIgnore
    var provenanceNativeId: String? = null

    /**
     * Hops of the source issue
     */
    @property:GraphQLIgnore
    var provenanceHops: Int? = null

    /**
     * Global change sequence, stamped on every save of this Issue (see SyncChangeService)
     */
    @property:GraphQLIgnore
    var syncSequence: Long? = null

    @GraphQLDescription("Additional origin ids of the same family (set by the sync).")
    fun originAliases(): List<String> = originAliases ?: emptyList()

    @GraphQLDescription("Provenance of the creation of this Issue (LOCAL or IMPORTED by a sync).")
    fun provenance(): SyncProvenance =
        SyncProvenance.fromStored(provenanceKind, provenanceProjectId, provenanceNativeId, provenanceHops)

    @GraphQLDescription(
        """Sync links of this Issue and its IssueComments: the native copies in IMSProjects.
        Only links of IMSProjects the user can read are returned."""
    )
    suspend fun syncLinks(
        dfe: DataFetchingEnvironment,
        @GraphQLIgnore
        @Autowired
        syncReadService: SyncReadService
    ): List<IssueSyncLink> {
        return syncReadService.issueLinks(
            this, if (dfe.checkPermission) dfe.gropiusAuthorizationContext else null, SyncReadScope.of(dfe)
        )
    }

    @GraphQLDescription(
        """Sync notifications about this Issue, latest first.
        Only notifications of IMSProjects the user can read are returned."""
    )
    suspend fun syncNotifications(
        @GraphQLDescription("If true, also acknowledged notifications are returned, defaults to false")
        includeAcknowledged: Boolean?,
        @GraphQLDescription("Maximum number of notifications, defaults to 50")
        first: Int?,
        dfe: DataFetchingEnvironment,
        @GraphQLIgnore
        @Autowired
        syncReadService: SyncReadService
    ): List<SyncNotification> {
        return syncReadService.notifications(
            rawId, null, includeAcknowledged ?: false, first ?: 50,
            if (dfe.checkPermission) dfe.gropiusAuthorizationContext else null, SyncReadScope.of(dfe)
        )
    }

    @NodeRelationship(IMPORTED_FROM, Direction.OUTGOING)
    @GraphQLDescription("The IMSProject this Issue was imported from by a sync, null if created locally.")
    @FilterProperty
    val importedFrom by NodeProperty<IMSProject?>()

    @NodeRelationship(PUBLISHED_TO, Direction.OUTGOING)
    @GraphQLDescription(
        """IMSProjects a user explicitly published this Issue to.
        Allows the sync to export the Issue to IMSProjects with export policy LOCAL_ONLY.
        """
    )
    @FilterProperty
    val publishedTo by NodeSetProperty<IMSProject>()

    @NodeRelationship(BaseTemplate.USED_IN, Direction.INCOMING)
    @GraphQLDescription("The Template of this Issue.")
    @FilterProperty
    @OrderProperty
    override val template by NodeProperty<IssueTemplate>()

    @NodeRelationship(AFFECTS, Direction.OUTGOING)
    @GraphQLDescription("Entities which are in some regard affected by this Issue.")
    @FilterProperty
    val affects by NodeSetProperty<AffectedByIssue>()

    @NodeRelationship(Trackable.ISSUE, Direction.INCOMING)
    @GraphQLDescription("Trackables this Issue is part of.")
    @FilterProperty
    val trackables by NodeSetProperty<Trackable>()

    @NodeRelationship(TIMELINE, Direction.OUTGOING)
    @GraphQLDescription("Timeline of the Issue, shows how the Issue changed over time.")
    @FilterProperty
    val timelineItems by NodeSetProperty<TimelineItem>()

    @NodeRelationship(ISSUE_COMMENT, Direction.OUTGOING)
    @GraphQLDescription("Comments on the Issue, subset of the timeline.")
    @FilterProperty
    val issueComments by NodeSetProperty<IssueComment>()

    @NodeRelationship(BODY, Direction.OUTGOING)
    @GraphQLDescription("The Body of the Issue, a Comment directly associated with the Issue.")
    @FilterProperty
    val body by NodeProperty<Body>()

    @NodeRelationship(TYPE, Direction.OUTGOING)
    @GraphQLDescription("The type of the Issue, e.g. BUG. Allowed IssueTypes are defined by the template.")
    @FilterProperty
    @OrderProperty
    val type by NodeProperty<IssueType>()

    @NodeRelationship(STATE, Direction.OUTGOING)
    @GraphQLDescription(
        """The state of the Issue, e.g. OPEN. Allowed IssueStates are defined by the template.
        The state also defines if this Issue is considered open or closed.
        """
    )
    @FilterProperty
    @OrderProperty
    val state by NodeProperty<IssueState>()

    @NodeRelationship(PRIORITY, Direction.OUTGOING)
    @GraphQLDescription("The priority of the Issue, e.g. HIGH. Allowed IssuePriorities are defined by the template.")
    @FilterProperty
    @OrderProperty
    val priority by NodeProperty<IssuePriority?>()

    @NodeRelationship(LABEL, Direction.OUTGOING)
    @GraphQLDescription("Labels currently assigned to the Issue. For the history, see timelineItems.")
    @FilterProperty
    val labels by NodeSetProperty<Label>()

    @NodeRelationship(ARTEFACT, Direction.OUTGOING)
    @GraphQLDescription("Artefacts currently assigned to the Issue. For the history, see timelineItems.")
    @FilterProperty
    val artefacts by NodeSetProperty<Artefact>()

    @NodeRelationship(PARTICIPANT, Direction.OUTGOING)
    @GraphQLDescription("Users who participated on the Issue, e.g. commented, added Labels, ...")
    @FilterProperty
    val participants by NodeSetProperty<User>()

    @NodeRelationship(INCOMING_RELATION, Direction.OUTGOING)
    @GraphQLDescription("Current IssueRelations which have this Issue as end point.")
    @FilterProperty
    val incomingRelations by NodeSetProperty<IssueRelation>()

    @NodeRelationship(OUTGOING_RELATION, Direction.OUTGOING)
    @GraphQLDescription("Current IssueRelations which have this Issue as start point.")
    @FilterProperty
    val outgoingRelations by NodeSetProperty<IssueRelation>()

    @NodeRelationship(ASSIGNMENT, Direction.OUTGOING)
    @GraphQLDescription("Current Assignments to this Issue. For the history, see timelineItems.")
    @FilterProperty
    val assignments by NodeSetProperty<Assignment>()

    @NodeRelationship(PINNED_ON, Direction.OUTGOING)
    @GraphQLDescription("Trackables this Issue is currently pinned on. For the history, see timelineItems.")
    @FilterProperty
    val pinnedOn by NodeSetProperty<Trackable>()

    @NodeRelationship(IMSIssue.ISSUE, Direction.INCOMING)
    @GraphQLDescription(
        """Descriptions of each IMSProject this issue is synced to containing information specified by the sync
        """
    )
    @FilterProperty
    val imsIssues by NodeSetProperty<IMSIssue>()

    @NodeRelationship(AggregatedIssue.ISSUE, Direction.INCOMING)
    @GraphQLDescription("AggregatedIssues which aggregate this Issue.")
    @FilterProperty
    val aggregatedBy by NodeSetProperty<AggregatedIssue>()

    @NodeRelationship(ATTACHMENT, Direction.OUTGOING)
    @GraphQLDescription(
        """Images in the body and the comments of this Issue.
        An image which is not used any more is only removed after some time.
        """
    )
    @FilterProperty
    val attachments by NodeSetProperty<Attachment>()
}