package gropius.model.issue.timeline

import com.expediagroup.graphql.generator.annotations.GraphQLDescription
import com.expediagroup.graphql.generator.annotations.GraphQLIgnore
import com.expediagroup.graphql.generator.scalars.ID
import graphql.schema.DataFetchingEnvironment
import gropius.authorization.checkPermission
import gropius.authorization.gropiusAuthorizationContext
import gropius.model.sync.SyncProvenance
import gropius.model.user.User
import gropius.service.attachment.AttachmentService
import io.github.graphglue.model.*
import org.springframework.beans.factory.annotation.Autowired
import java.time.OffsetDateTime

/**
 * Name of the bean which provides the body extension field
 */
const val BODY_FIELD_BEAN = "bodyFieldBean"

@DomainNode
@GraphQLDescription(
    """Supertype for IssueComment and Body.
    Represents a text block in the Timeline.
    Keeps track when it was last edited and by who, but does not keep track of the change history.
    READ is granted if READ is granted on `issue`.
    """
)
@ExtensionField(BODY_FIELD_BEAN)
abstract class Comment(
    createdAt: OffsetDateTime,
    lastModifiedAt: OffsetDateTime,
    @property:GraphQLDescription(
        """Keep track when the body of the Comment was last updated.
        If not updated yet, the DateTime of creation.
        """
    )
    @FilterProperty
    @OrderProperty
    var bodyLastEditedAt: OffsetDateTime
) : PublicTimelineItem(createdAt, lastModifiedAt) {

    companion object {
        const val BODY_LAST_EDITED_BY = "BODY_LAST_EDITED_BY"
    }

    @NodeRelationship(IssueComment.ANSWERS, Direction.INCOMING)
    @GraphQLDescription("IssueComments which answer this Comment.")
    @FilterProperty
    val answeredBy by NodeSetProperty<IssueComment>()

    @NodeRelationship(BODY_LAST_EDITED_BY, Direction.OUTGOING)
    @GraphQLDescription(
        """The User who last edited the body of this Comment.
        If not edited yet, the creator of the Comment.
        """
    )
    @FilterProperty
    val bodyLastEditedBy by NodeProperty<User>()

    /**
     * Provenance kind of the latest body version, `null` = LOCAL.
     * Reset to `null` whenever the body is changed by a LOCAL edit.
     */
    @property:GraphQLIgnore
    var bodyProvenanceKind: String? = null

    /**
     * IMSProject id of the latest imported body version
     */
    @property:GraphQLIgnore
    var bodyProvenanceProjectId: String? = null

    /**
     * Native id of the latest imported body version
     */
    @property:GraphQLIgnore
    var bodyProvenanceNativeId: String? = null

    /**
     * Hops of the latest imported body version
     */
    @property:GraphQLIgnore
    var bodyProvenanceHops: Int? = null

    @GraphQLDescription("Provenance of the current body text (LOCAL or IMPORTED by a sync).")
    fun bodyProvenance(): SyncProvenance = SyncProvenance.fromStored(
        bodyProvenanceKind, bodyProvenanceProjectId, bodyProvenanceNativeId, bodyProvenanceHops
    )

    @GraphQLDescription(
        """Ids of the Attachments the body refers to that are not available: removed, never existed, or not readable by the
        current user. It is not told which of these applies. Attachments whose content was not fetched from an IMS yet are
        not included. To be shown to the author after a change of the body, which is saved in any case."""
    )
    suspend fun unavailableAttachments(
        dfe: DataFetchingEnvironment,
        @GraphQLIgnore
        @Autowired
        attachmentService: AttachmentService
    ): List<ID> {
        return attachmentService.unavailableIn(rawId!!, if (dfe.checkPermission) dfe.gropiusAuthorizationContext else null)
            .map(::ID)
    }

    /**
     * Marks the current body version as LOCAL
     */
    @GraphQLIgnore
    fun resetBodyProvenance() {
        bodyProvenanceKind = null
        bodyProvenanceProjectId = null
        bodyProvenanceNativeId = null
        bodyProvenanceHops = null
    }

}