package gropius.apisync.dto

import com.expediagroup.graphql.generator.annotations.GraphQLDescription
import gropius.model.attachment.AttachmentLinkState
import gropius.model.attachment.AttachmentReason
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

@GraphQLDescription("An attachment as the sync sees it")
class SyncAttachmentInfo(
    val id: String,
    val name: String,
    val state: AttachmentState,
    val reason: AttachmentReason?,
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
    val owned: Boolean,
    val reason: AttachmentReason?,
    val retryAt: OffsetDateTime?
)

@GraphQLDescription("Identity of a file on a tracker, and how texts of the IMSProject refer to it")
class SyncNativeAttachmentRefInput(val key: String, val address: String)

@GraphQLDescription("A file found on a tracker")
class SyncRegisterAttachmentInput(val ref: SyncNativeAttachmentRefInput, val name: String, val sourceUrl: String?)

@GraphQLDescription("The state of an upload; ref is required for ACTIVE and must be null otherwise")
class SyncAttachmentLinkInput(
    val projectId: String,
    val attachmentId: String,
    val state: AttachmentLinkState,
    val ref: SyncNativeAttachmentRefInput?,
    val reason: AttachmentReason?,
    val retryAt: OffsetDateTime?
)
