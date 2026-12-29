package gropius.schema.sync

import com.expediagroup.graphql.generator.annotations.GraphQLDescription
import com.expediagroup.graphql.server.operations.Mutation
import gropius.apisync.dto.*
import gropius.apisync.service.SyncAccessService
import gropius.apisync.service.SyncAttachmentService
import graphql.schema.DataFetchingEnvironment
import org.springframework.stereotype.Component
import java.time.OffsetDateTime

/**
 * Attachment mutations of api-sync (feature `attachments-v1`), see [SyncAttachmentService], which also starts the
 * transactions. Errors that concern an attachment have an `extensions.code`.
 */
@Component
class SyncAttachmentMutations(
    private val access: SyncAccessService, private val attachments: SyncAttachmentService
) : Mutation {

    @GraphQLDescription(
        """Creates attachments without content for files found on the tracker, in the order of files. Idempotent by
        (projectId, ref.key): a known file keeps its attachment and gets the new address and name."""
    )
    suspend fun syncRegisterAttachments(
        projectId: String, files: List<SyncRegisterAttachmentInput>, dfe: DataFetchingEnvironment
    ): List<SyncAttachmentLink> = access.withPrincipal(dfe) { attachments.register(projectId, files) }

    @GraphQLDescription(
        """Creates or replaces the link of an upload, by (projectId, attachmentId). NOT_FOUND unless the attachment belongs
        to issueId and this issue is in the scope of the IMSProject, or if ref.key belongs to another attachment."""
    )
    suspend fun syncUpsertAttachmentLink(
        link: SyncAttachmentLinkInput, dfe: DataFetchingEnvironment
    ): SyncAttachmentLink = access.withPrincipal(dfe) { attachments.upsertLink(link) }

    @GraphQLDescription(
        """The content of a file found on the tracker cannot be had now (retryAt) or at all (null). Changes nothing if it is
        there already."""
    )
    suspend fun syncReportAttachmentMissing(
        projectId: String, attachmentId: String, reason: SyncAttachmentReason, retryAt: OffsetDateTime?,
        dfe: DataFetchingEnvironment
    ): SyncAttachmentInfo =
        access.withPrincipal(dfe) { attachments.reportMissing(projectId, attachmentId, reason, retryAt) }
}
