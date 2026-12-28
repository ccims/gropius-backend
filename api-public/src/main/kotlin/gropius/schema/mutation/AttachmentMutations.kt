package gropius.schema.mutation

import com.expediagroup.graphql.generator.annotations.GraphQLDescription
import com.expediagroup.graphql.server.operations.Mutation
import graphql.schema.DataFetchingEnvironment
import gropius.authorization.gropiusAuthorizationContext
import gropius.dto.input.attachment.RemoveAttachmentInput
import gropius.graphql.AutoPayloadType
import gropius.model.attachment.Attachment
import gropius.service.attachment.AttachmentService
import org.springframework.stereotype.Component

/**
 * Contains all attachment-related mutations. Not transactional: the state has to be saved before the content is deleted.
 *
 * @param attachmentService used to remove attachments
 */
@Component
class AttachmentMutations(private val attachmentService: AttachmentService) : Mutation {

    @GraphQLDescription(
        """Removes the image of an Attachment at once and for good, for everybody and in all texts. The texts are not changed,
        the Attachment stays with the state REMOVED. Copies on an IMS are not deleted.
        Requires to be the user who uploaded it, or MODERATOR on all Issues with it. If the Attachment cannot be read, the
        answer is the same as if it did not exist.
        """
    )
    @AutoPayloadType("The removed Attachment")
    suspend fun removeAttachment(
        @GraphQLDescription("Defines the Attachment to remove")
        input: RemoveAttachmentInput, dfe: DataFetchingEnvironment
    ): Attachment {
        input.validate()
        return attachmentService.remove(dfe.gropiusAuthorizationContext, input.attachment.value)
    }

}
