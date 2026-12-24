package gropius.schema.sync

import com.expediagroup.graphql.generator.annotations.GraphQLDescription
import com.expediagroup.graphql.server.operations.Query
import gropius.apisync.dto.*
import gropius.apisync.service.SyncAccessService
import gropius.apisync.service.SyncAttachmentService
import graphql.schema.DataFetchingEnvironment
import org.springframework.stereotype.Component

/**
 * Attachment queries of api-sync (feature `attachments-v1`), see [SyncAttachmentService].
 * Errors that concern an attachment have an `extensions.code`.
 */
@Component
class SyncAttachmentQueries(
    private val access: SyncAccessService, private val attachments: SyncAttachmentService
) : Query {

    @GraphQLDescription("What this Gropius stores, and where its attachment pages are")
    suspend fun syncAttachmentSettings(dfe: DataFetchingEnvironment): SyncAttachmentSettings =
        access.withPrincipal(dfe) { attachments.settings() }

    @GraphQLDescription("Links of the IMSProject by native key or attachment, only the ones that exist")
    suspend fun syncAttachmentLinks(
        projectId: String, keys: List<String>, attachmentIds: List<String>, dfe: DataFetchingEnvironment
    ): List<SyncAttachmentLink> = access.withPrincipal(dfe) { attachments.links(projectId, keys, attachmentIds) }

    @GraphQLDescription(
        """Files found on the tracker whose content is wanted: never stored, wanted again after it was removed, or due for
        a retry. Only files a text of an issue refers to. Oldest first; limit is capped at 1000."""
    )
    suspend fun syncWantedAttachments(
        projectId: String, limit: Int, dfe: DataFetchingEnvironment
    ): List<SyncAttachmentLink> = access.withPrincipal(dfe) { attachments.wanted(projectId, limit) }
}
