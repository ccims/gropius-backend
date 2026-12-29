package gropius.schema.query

import com.expediagroup.graphql.generator.annotations.GraphQLDescription
import com.expediagroup.graphql.generator.annotations.GraphQLName
import com.expediagroup.graphql.server.operations.Query
import gropius.service.attachment.AttachmentOperations
import org.springframework.stereotype.Component

/**
 * Contains all attachment-related queries
 *
 * @param attachmentOperations used to get the limits
 */
@Component
class AttachmentQueries(private val attachmentOperations: AttachmentOperations) : Query {

    @GraphQLDescription("What can be uploaded to `/attachments`, null if uploads are not possible")
    fun attachmentLimits(): AttachmentLimitsInfo? = attachmentOperations.limits?.let {
        AttachmentLimitsInfo(it.maxBytes.toInt(), it.contentTypes)
    }

}

@GraphQLName("AttachmentLimits")
@GraphQLDescription("What can be uploaded")
class AttachmentLimitsInfo(
    @GraphQLDescription("The largest allowed size of a file in bytes")
    val maxBytes: Int,
    @GraphQLDescription("The allowed content types")
    val contentTypes: List<String>
)
