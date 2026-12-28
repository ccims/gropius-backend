package gropius.model.attachment

import com.expediagroup.graphql.generator.annotations.GraphQLDescription
import com.expediagroup.graphql.generator.annotations.GraphQLIgnore
import graphql.schema.DataFetchingEnvironment
import gropius.authorization.ATTACHMENT_UPLOADER_RULE
import gropius.authorization.checkPermission
import gropius.authorization.gropiusAuthorizationContext
import gropius.model.common.BaseNode
import gropius.model.issue.Issue
import gropius.model.user.GropiusUser
import gropius.model.user.permission.NodePermission
import gropius.service.attachment.AttachmentService
import io.github.graphglue.model.*
import org.springframework.beans.factory.annotation.Autowired
import java.time.OffsetDateTime

@DomainNode
@GraphQLDescription(
    """An image in the texts of Issues, which refer to it as `gropius-attachment:<id>`.
    The content is not part of the API, it is available at `/attachments/<id>`.
    Attachments are removed some time after no text refers to them any more, or at once with `removeAttachment`.
    READ is granted if READ is granted on any Issue in `issues`, and to the user who uploaded it.
    """
)
@Authorization(
    NodePermission.READ, allowFromRelated = ["issues"], allow = [Rule(ATTACHMENT_UPLOADER_RULE)]
)
class Attachment(
    @property:GraphQLDescription("The DateTime this Attachment was created at.")
    @FilterProperty
    @OrderProperty
    val createdAt: OffsetDateTime,
    @property:GraphQLDescription("The name of the file, for display only.")
    @FilterProperty
    @OrderProperty
    var name: String,
    @property:GraphQLDescription("State of the content.")
    var state: AttachmentState,
    @property:GraphQLDescription("Why the content is missing, if the state is MISSING.")
    var reason: AttachmentReason?,
    @property:GraphQLDescription("The address of the file on the IMS it was imported from, if any.")
    var sourceUrl: String?,
    @property:GraphQLDescription("The type of the content, found from the content itself.")
    var contentType: String?,
    @property:GraphQLDescription("The size of the content in bytes.")
    var size: Int?,
    @property:GraphQLDescription("SHA-256 of the content.")
    var sha256: String?,
    @property:GraphQLDescription("The width of the image in pixels.")
    var width: Int?,
    @property:GraphQLDescription("The height of the image in pixels.")
    var height: Int?,
    @property:GraphQLDescription("Since when no text refers to this Attachment. Determined from time to time.")
    var unreferencedSince: OffsetDateTime?
) : BaseNode() {

    companion object {
        const val UPLOADED_BY = "UPLOADED_BY"
    }

    @NodeRelationship(UPLOADED_BY, Direction.OUTGOING)
    @GraphQLDescription("The user who uploaded this Attachment, null if it was imported by a sync.")
    @FilterProperty
    val createdBy by NodeProperty<GropiusUser?>()

    @NodeRelationship(Issue.ATTACHMENT, Direction.INCOMING)
    @GraphQLDescription("Issues with a text that refers, or recently referred, to this Attachment.")
    @FilterProperty
    val issues by NodeSetProperty<Issue>()

    @GraphQLDescription(
        """What to know before `removeAttachment`, null if the current user may not remove this Attachment, or if it was
        removed already."""
    )
    suspend fun removal(
        dfe: DataFetchingEnvironment,
        @GraphQLIgnore
        @Autowired
        attachmentService: AttachmentService
    ): AttachmentRemoval? =
        attachmentService.removal(rawId!!, if (dfe.checkPermission) dfe.gropiusAuthorizationContext else null)

}

@GraphQLDescription("What to know before an Attachment is removed")
class AttachmentRemoval(
    @GraphQLDescription("An IMS has, or may have, the image as well. It is not deleted there.")
    val isOnIMS: Boolean
)
