package gropius.apisync.service

import gropius.apisync.dto.*
import gropius.apisync.store.SyncAttachmentStore
import gropius.model.attachment.AttachmentLinkState
import gropius.model.attachment.AttachmentReason
import gropius.service.attachment.AttachmentData
import gropius.service.attachment.AttachmentDatabase
import gropius.service.attachment.AttachmentDownload
import gropius.service.attachment.AttachmentError
import gropius.service.attachment.AttachmentException
import gropius.service.attachment.AttachmentOperations
import kotlinx.coroutines.flow.Flow
import org.springframework.stereotype.Service
import java.nio.ByteBuffer
import java.time.OffsetDateTime

/**
 * Attachments for the sync (gropius-sync `AttachmentSyncApi`): files found on a tracker, copies of attachments on a
 * tracker, and their content.
 *
 * The id of an attachment proves nothing, because anybody can type one into a text on a tracker. So a project gets
 * - content and uploads only for attachments that belong to an issue in its scope, which only a writer who may use the
 *   attachment can bring about (see [AttachmentOperations.bind]);
 * - to deliver content only for files it registered itself.
 *
 * Everything else is [AttachmentError.NOT_FOUND], the same as an attachment that does not exist. All changes of links are
 * transactions of their own, repeated after a deadlock.
 *
 * @param access used to check that the token may use the project
 * @param store the links
 * @param database used for transactions
 * @param attachments the attachments themselves
 */
@Service
class SyncAttachmentService(
    private val access: SyncAccessService,
    private val store: SyncAttachmentStore,
    private val database: AttachmentDatabase,
    private val attachments: AttachmentOperations
) {

    /** What is stored here, and where */
    fun settings(): SyncAttachmentSettings {
        val limits = attachments.limits ?: throw AttachmentException(
            AttachmentError.STORAGE_UNAVAILABLE, "No storage for attachments is configured"
        )
        return SyncAttachmentSettings(limits.publicUrl, limits.maxBytes.toString(), limits.contentTypes)
    }

    /** Attachments for files found on the tracker, in the order of [files]; a known file keeps its attachment */
    suspend fun register(projectId: String, files: List<SyncRegisterAttachmentInput>): List<SyncAttachmentLink> {
        access.project(projectId)
        return database.transaction {
            // sorted, so that two requests with the same files do not wait for each other
            for ((key, file) in files.associateBy { it.ref.key }.toSortedMap()) {
                if (store.claim(projectId, file) == null) {
                    store.connect(projectId, key, attachments.createPending(file.name, file.sourceUrl).id)
                }
            }
            val links = store.find(projectId, files.map { it.ref.key }, emptyList()).associateBy { it.ref!!.key }
            files.map { links.getValue(it.ref.key) }
        }
    }

    /**
     * The links of the project that exist for native keys, or for attachments in a text of the issue [issueId].
     *
     * A text can refer to an attachment its writer may not use. If such a reference got the address of the file on the
     * tracker, it would come back as an image of the tracker, which everybody there may use. So a link is only given for
     * attachments that belong to the issue.
     */
    suspend fun links(
        projectId: String, keys: List<String>, attachmentIds: List<String>, issueId: String?
    ): List<SyncAttachmentLink> {
        access.project(projectId)
        if (attachmentIds.isEmpty()) return store.find(projectId, keys, emptyList())
        requireNotNull(issueId) { "issueId is required with attachmentIds" }
        return store.find(projectId, keys, store.inIssue(projectId, attachmentIds, issueId))
    }

    /** Files of the tracker whose content should be fetched, oldest first */
    suspend fun wanted(projectId: String, limit: Int): List<SyncAttachmentLink> {
        access.project(projectId)
        return store.wanted(projectId, limit.coerceIn(0, MAX_WANTED), OffsetDateTime.now())
    }

    /** Creates or replaces the link of an upload to the tracker */
    suspend fun upsertLink(input: SyncAttachmentLinkInput): SyncAttachmentLink {
        access.project(input.projectId)
        require((input.state == AttachmentLinkState.ACTIVE) == (input.ref != null)) {
            "ref is required for ACTIVE and must be null otherwise"
        }
        return database.transaction {
            // under the lock the clean-up cannot take the attachment away from the issue
            if (!database.lock("Attachment", input.attachmentId) ||
                !store.isInScope(input.projectId, input.attachmentId, input.issueId)
            ) {
                throw notFound()
            }
            if (store.isTaken(input.projectId, input.attachmentId, input.ref?.key)) {
                // with a code: it concerns this file, not the project
                throw AttachmentException(
                    AttachmentError.NOT_FOUND, "The file is known in this IMSProject as another attachment, or was found there"
                )
            }
            store.upsert(input)
        }
    }

    /** The content of a registered file cannot be had */
    suspend fun reportMissing(
        projectId: String, attachmentId: String, reason: SyncAttachmentReason, retryAt: OffsetDateTime?
    ): SyncAttachmentInfo {
        access.project(projectId)
        checkRegistered(projectId, attachmentId)
        return info(attachments.markMissing(attachmentId, AttachmentReason.valueOf(reason.name), retryAt))
    }

    /** Stores the content of a registered file */
    suspend fun store(projectId: String, attachmentId: String, content: Flow<ByteBuffer>): SyncAttachmentInfo {
        checkProject(projectId)
        checkRegistered(projectId, attachmentId)
        return info(attachments.store(attachmentId, content))
    }

    /** The content of an attachment of an issue in the scope of the project */
    suspend fun open(projectId: String, attachmentId: String): AttachmentDownload {
        checkProject(projectId)
        if (!store.isInScope(projectId, attachmentId, null)) throw notFound()
        return attachments.open(attachmentId)
    }

    private suspend fun checkRegistered(projectId: String, attachmentId: String) {
        if (!store.isRegistered(projectId, attachmentId)) throw notFound()
    }

    /** For the endpoints, whose only answer to what may not be used is "not found" */
    private suspend fun checkProject(projectId: String) {
        try {
            access.project(projectId)
        } catch (_: IllegalArgumentException) {
            throw notFound()
        }
    }

    private fun notFound() = AttachmentException(AttachmentError.NOT_FOUND, "There is no such attachment in this IMSProject")

    private fun info(data: AttachmentData) = SyncAttachmentInfo(
        data.id, data.name, data.state, data.reason?.let { SyncAttachmentReason.valueOf(it.name) }, data.contentType,
        data.size?.toString(), data.sha256, data.sourceUrl
    )

    private companion object {
        const val MAX_WANTED = 1000
    }
}
