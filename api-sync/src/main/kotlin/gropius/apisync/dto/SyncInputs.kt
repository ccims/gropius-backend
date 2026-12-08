@file:Suppress("EnumEntryName")

package gropius.apisync.dto

import gropius.model.sync.*
import com.expediagroup.graphql.generator.annotations.GraphQLDescription
import com.expediagroup.graphql.generator.annotations.GraphQLType
import java.time.OffsetDateTime

/*
 * GraphQL input types of api-sync. Field names mirror the DTOs of `gropius.sync.core.api` (GropiusSyncApi.kt).
 * JSON typed fields receive Jackson JsonNodes.
 */

@GraphQLDescription("Template definitions for one IMS type. Field maps: templated field name -> JTD schema (JSON string)")
class SyncImsTemplateSpecInput(
    val imsType: String,
    val name: String,
    val description: String,
    @GraphQLDescription("Object: field name -> JTD schema string")
    @GraphQLType("JSON")
    val imsFields: Any?,
    @GraphQLType("JSON")
    val imsProjectFields: Any?,
    @GraphQLType("JSON")
    val imsIssueFields: Any?,
    @GraphQLType("JSON")
    val imsUserFields: Any?
)

@GraphQLDescription("Create or update (by projectId, kind, nativeId) a SyncLink")
class SyncLinkInput(
    val projectId: String,
    val kind: SyncLinkKind,
    val nodeId: String,
    val issueNodeId: String?,
    val nativeId: String?,
    val nativeNumber: String?,
    val nativeUrl: String?,
    val nativeIssueId: String?,
    val origin: String,
    val path: List<String>?,
    val hops: Int?,
    val owned: Boolean,
    val trust: SyncLinkTrust?,
    val state: SyncLinkState?,
    val decision: SyncIdentityDecision,
    val fingerprint: String?,
    @GraphQLType("JSON")
    val base: Any?,
    val nativeAuthorIsBot: Boolean?,
    val nativeCreatedAt: OffsetDateTime?,
    val lastSyncedAt: OffsetDateTime?,
    @GraphQLType("JSON")
    val meta: Any?
)

@GraphQLDescription("Type of an incoming change (same names as the serial names of IncomingChange in sync-core)")
enum class SyncIncomingChangeType {
    title, body, state, labelAdded, labelRemoved, assigneeAdded, assigneeRemoved, commentAdded, commentEdited, commentDeleted
}

@GraphQLDescription("Link data for a comment created by a commentAdded change")
class SyncCommentLinkInput(
    val nativeId: String,
    val nativeUrl: String?,
    val nativeIssueId: String,
    val path: List<String>?,
    val owned: Boolean?,
    val trust: SyncLinkTrust?,
    val decision: SyncIdentityDecision,
    val fingerprint: String?,
    val nativeAuthorIsBot: Boolean?,
    val nativeCreatedAt: OffsetDateTime?,
    @GraphQLType("JSON")
    val base: Any?
)

@GraphQLDescription(
    """A change coming from the IMS. `type` selects which of the optional fields are used:
    title: title; body: body; state: open; labelAdded: name, color, description; labelRemoved: name;
    assigneeAdded / assigneeRemoved: assigneeImsUserId; commentAdded: body, origin, link;
    commentEdited: commentId, body; commentDeleted: commentId.
    """
)
class SyncIncomingChangeInput(
    val type: SyncIncomingChangeType,
    @GraphQLDescription("When the change happened on the IMS (may be before existing timeline items)")
    val at: OffsetDateTime,
    @GraphQLDescription("IMSUser who made the change; null = unknown user of the IMS")
    val actorImsUserId: String?,
    @GraphQLDescription("Native id of the event / comment (provenance)")
    val nativeId: String?,
    @GraphQLDescription("Hops of the source item (provenance), default 0")
    val hops: Int?,
    val title: String?,
    val body: String?,
    val open: Boolean?,
    val name: String?,
    val color: String?,
    val description: String?,
    val assigneeImsUserId: String?,
    val origin: String?,
    val link: SyncCommentLinkInput?,
    val commentId: String?
)

@GraphQLDescription("A native issue to import with its history")
class SyncImportIssueInput(
    val nativeId: String,
    val nativeNumber: String?,
    val nativeUrl: String?,
    val origin: String,
    val path: List<String>?,
    val hops: Int?,
    val trust: SyncLinkTrust?,
    val decision: SyncIdentityDecision,
    val createdAt: OffsetDateTime,
    @GraphQLDescription("IMSUser id of the native author")
    val authorImsUserId: String,
    val title: String,
    val body: String,
    val open: Boolean?,
    val fingerprint: String?,
    val nativeAuthorIsBot: Boolean?,
    val changes: List<SyncIncomingChangeInput>?,
    @GraphQLType("JSON")
    val base: Any?,
    @GraphQLType("JSON")
    val meta: Any?
)

@GraphQLDescription("A native IMS account")
class SyncNativeUserInput(
    val id: String,
    val username: String,
    val displayName: String?,
    val email: String?,
    val isBot: Boolean?,
    val avatarUrl: String?,
    val nodeId: String?
)

@GraphQLDescription("A Gropius actor (GropiusUser or IMSUser)")
class SyncGropiusActorInput(
    val kind: SyncActorKind,
    val id: String?,
    val username: String?,
    val displayName: String?,
    val imsId: String?,
    val nativeUserId: String?,
    val isBot: Boolean?
)

@GraphQLDescription("A notification of a sync service, scoped to an IMSProject and optionally an Issue")
class SyncNotificationInput(
    val projectId: String,
    val issueId: String?,
    val severity: SyncNotificationSeverity,
    @GraphQLDescription("Machine-readable code, e.g. BREAKER_TRIPPED")
    val code: String,
    val message: String
)
