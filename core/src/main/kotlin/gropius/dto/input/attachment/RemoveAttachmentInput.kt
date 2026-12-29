package gropius.dto.input.attachment

import com.expediagroup.graphql.generator.annotations.GraphQLDescription
import com.expediagroup.graphql.generator.scalars.ID
import gropius.dto.input.common.Input

@GraphQLDescription("Input for the removeAttachment mutation")
class RemoveAttachmentInput(
    @GraphQLDescription("The id of the Attachment to remove")
    val attachment: ID
) : Input()
