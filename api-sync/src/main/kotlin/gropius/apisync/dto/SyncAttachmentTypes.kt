package gropius.apisync.dto

import com.expediagroup.graphql.generator.annotations.GraphQLDescription
import gropius.model.attachment.AttachmentLinkState
import gropius.model.attachment.AttachmentState
import java.time.OffsetDateTime

/*
 * GraphQL types of the attachment operations of api-sync (feature `attachments-v1`). Field names mirror
 * `gropius.sync.core.attachment` and `AttachmentSyncApi` in sync-core.
 */

@GraphQLDescription("What this Gropius stores, and where its attachment pages are")
class SyncAttachmentSettings(
    @GraphQLDescription("Address of the frontend; null = not configured, nothing is exported")
    val publicUrl: String?,
    @GraphQLDescription("Largest file in bytes (decimal number)")
    val maxBytes: String,
    val contentTypes: List<String>
)

@GraphQLDescription("Identity of a file on a tracker, and how texts of the IMSProject refer to it")
class SyncNativeAttachmentRef(val key: String, val address: String)

/** [gropius.model.attachment.AttachmentReason] under a name of its own, as the sync uses it in the types of variables */
@GraphQLDescription("Why the content of an attachment is missing, or was not taken by an IMS; only UNAVAILABLE is temporary")
enum class SyncAttachmentReason {
    TOO_LARGE, TYPE_NOT_ALLOWED, NOT_FOUND, NO_ACCESS, QUOTA, UNSUPPORTED, UNAVAILABLE
}

@GraphQLDescription("A native issue")
class SyncNativeIssueKey(val id: String, val number: String)

@GraphQLDescription("An attachment as the sync sees it")
class SyncAttachmentInfo(
    val id: String,
    val name: String,
    val state: AttachmentState,
    val reason: SyncAttachmentReason?,
    val contentType: String?,
    @GraphQLDescription("Bytes (decimal number)")
    val size: String?,
    val sha256: String?,
    val sourceUrl: String?
)

@GraphQLDescription("An attachment in one IMSProject")
class SyncAttachmentLink(
    val projectId: String,
    val attachment: SyncAttachmentInfo,
    val ref: SyncNativeAttachmentRef?,
    val state: AttachmentLinkState,
    @GraphQLDescription("Uploaded by the sync, else found on the tracker")
    val owned: Boolean,
    val reason: SyncAttachmentReason?,
    val retryAt: OffsetDateTime?,
    @GraphQLDescription("The native issue the file was found in or uploaded to; null if it was uploaded to the project")
    val issue: SyncNativeIssueKey?
)

@GraphQLDescription("Identity of a file on a tracker, and how texts of the IMSProject refer to it")
class SyncNativeAttachmentRefInput(val key: String, val address: String)

@GraphQLDescription("A native issue")
class SyncNativeIssueKeyInput(val id: String, val number: String)

@GraphQLDescription("A file found on a tracker")
class SyncRegisterAttachmentInput(
    val ref: SyncNativeAttachmentRefInput,
    val name: String,
    val sourceUrl: String?,
    @GraphQLDescription("The native issue whose text refers to the file")
    val issue: SyncNativeIssueKeyInput
)

@GraphQLDescription("The state of an upload; ref is required for ACTIVE and must be null otherwise")
class SyncAttachmentLinkInput(
    val projectId: String,
    val attachmentId: String,
    @GraphQLDescription("The Gropius issue whose text refers to the attachment")
    val issueId: String,
    val state: AttachmentLinkState,
    @GraphQLDescription("The native issue the file was uploaded to; null if it belongs to the project")
    val issue: SyncNativeIssueKeyInput?,
    val ref: SyncNativeAttachmentRefInput?,
    val reason: SyncAttachmentReason?,
    val retryAt: OffsetDateTime?
)
