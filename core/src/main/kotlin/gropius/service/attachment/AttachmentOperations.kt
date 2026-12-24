package gropius.service.attachment

import gropius.authorization.GropiusAuthorizationContext
import gropius.model.attachment.AttachmentReason
import gropius.model.attachment.AttachmentState
import gropius.model.issue.Issue
import kotlinx.coroutines.flow.Flow
import java.nio.ByteBuffer
import java.time.OffsetDateTime

/**
 * What api-public, api-sync and the services that write texts need from the attachment service. Type and size are always
 * found from the bytes. Failures are [AttachmentException]s.
 */
interface AttachmentOperations {

    /** `null` if no storage is configured: uploads are refused, and api-sync does not offer the feature. */
    val limits: AttachmentLimits?

    /** Upload by a user. Until a text refers to it, only the uploader can read it. */
    suspend fun upload(user: GropiusAuthorizationContext, name: String, content: Flow<ByteBuffer>): AttachmentData

    /**
     * Content for a user: READ on an issue it is bound to, or the uploader. [AttachmentError.NOT_FOUND] if it may not be read.
     */
    suspend fun open(user: GropiusAuthorizationContext, id: String): AttachmentDownload

    /** A new attachment without content, for a file found on a tracker. */
    suspend fun createPending(name: String, sourceUrl: String?): AttachmentData

    /** Stores the content of an existing attachment. The same content again changes nothing. */
    suspend fun store(id: String, content: Flow<ByteBuffer>): AttachmentData

    /** The content cannot be had. Does not change an attachment that has content. */
    suspend fun markMissing(id: String, reason: AttachmentReason, retryAt: OffsetDateTime?): AttachmentData

    /** Content without a check of permissions; the caller has checked the scope. */
    suspend fun open(id: String): AttachmentDownload

    /**
     * Binds the attachments in the texts of [issue] to it, after every write of a body or comment and in the same
     * transaction. References to attachments the writer may not use are left alone and stay unreadable.
     */
    suspend fun bind(issue: Issue, writer: AttachmentWriter)
}

/** Who wrote a text, and thus which attachments it may bring into an issue */
sealed interface AttachmentWriter {

    /** May bind own uploads and what the user can read */
    class User(val context: GropiusAuthorizationContext) : AttachmentWriter

    /**
     * May bind only attachments that belong to the issue already, or that the sync itself wrote into the text in place of an
     * address and whose file is on the tracker of this IMSProject. An id alone proves nothing, because anybody can type one
     * on the tracker, and the sync changes a text after it has looked for such ids.
     *
     * @param body ids the sync wrote into the body of the issue in this transaction
     * @param comments the same for comments, by their id
     */
    class Sync(
        val imsProjectId: String, val body: Collection<String>, val comments: Map<String, Collection<String>>
    ) : AttachmentWriter
}

data class AttachmentLimits(val maxBytes: Long, val contentTypes: List<String>, val publicUrl: String?)

data class AttachmentData(
    val id: String,
    val name: String,
    val state: AttachmentState,
    val reason: AttachmentReason?,
    val contentType: String?,
    val size: Long?,
    val sha256: String?,
    val width: Int?,
    val height: Int?,
    val sourceUrl: String?
)

class AttachmentDownload(val data: AttachmentData, val content: Flow<ByteBuffer>)
