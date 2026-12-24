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
    title, body, state, labelAdded, labelRemoved, assigneeAdded, assigneeRemoved, commentAdded, commentEdited, commentDeleted,

    // cohort sync (fold scope extension)
    @GraphQLDescription(
        "templateId (+ typeId, stateId, fields): template change with type/state/fields of the target template; never back-dated"
    )
    template,
    @GraphQLDescription("typeId (IssueType)")
    type,
    @GraphQLDescription("stateId (exact IssueState)")
    issueState,
    @GraphQLDescription("priorityId (null = remove the priority)")
    priority,
    @GraphQLDescription("name + value: templated field (JSON null clears)")
    field,
    @GraphQLDescription("trackableId (primary or scope trackable of the IMSProject)")
    trackableAdded,
    @GraphQLDescription("trackableId (primary or scope trackable); the issue must keep at least one trackable")
    trackableRemoved,
    @GraphQLDescription("key + userId (+ typeId = AssignmentType); idempotent per (issue, IMSProject, key)")
    assignmentAdded,
    @GraphQLDescription("assignmentId + typeId (null = untyped)")
    assignmentTypeChanged,
    @GraphQLDescription("assignmentId")
    assignmentRemoved,
    @GraphQLDescription("key + targetIssueId (+ typeId = IssueRelationType); outgoing; idempotent per (issue, IMSProject, key)")
    relationAdded,
    @GraphQLDescription("relationId + typeId (null = untyped)")
    relationTypeChanged,
    @GraphQLDescription("relationId")
    relationRemoved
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
    commentEdited: commentId, body; commentDeleted: commentId. With body also attachmentIds.
    Cohort sync: template: templateId, typeId, stateId, fields; type: typeId; issueState: stateId; priority: priorityId;
    field: name, value; trackableAdded / trackableRemoved: trackableId; assignmentAdded: key, userId, typeId;
    assignmentTypeChanged: assignmentId, typeId; assignmentRemoved: assignmentId; relationAdded: key, targetIssueId,
    typeId; relationTypeChanged: relationId, typeId; relationRemoved: relationId. `typeId` is an IssueType,
    AssignmentType or IssueRelationType id depending on `type`.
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
    val commentId: String?,
    val templateId: String? = null,
    val typeId: String? = null,
    val stateId: String? = null,
    val priorityId: String? = null,
    @GraphQLDescription("template: templated field values of the target template (field name -> value)")
    @GraphQLType("JSON")
    val fields: Any? = null,
    @GraphQLDescription("field: the new value (JSON null clears)")
    @GraphQLType("JSON")
    val value: Any? = null,
    val trackableId: String? = null,
    @GraphQLDescription("assignmentAdded / relationAdded: idempotency key chosen by the sync service (unique per issue and IMSProject)")
    val key: String? = null,
    @GraphQLDescription("assignmentAdded: IMSUser of this IMS, or GropiusUser with READ on one of the issue's trackables")
    val userId: String? = null,
    val assignmentId: String? = null,
    val targetIssueId: String? = null,
    val relationId: String? = null,
    @GraphQLDescription(
        """body, commentAdded, commentEdited: ids of the attachments the sync itself wrote into this body in place of an
        address of the tracker. Only these, and those that belong to the issue already, can be used by the text."""
    )
    val attachmentIds: List<String>? = null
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
    val meta: Any?,
    @GraphQLDescription("Trackables to create the issue on (primary and / or scope trackables); null = the primary trackable")
    val trackableIds: List<String>? = null,
    @GraphQLDescription("IssueTemplate; null = default-template / fallback")
    val templateId: String? = null,
    @GraphQLDescription("IssueType of the template; null = default-type / first type")
    val typeId: String? = null,
    @GraphQLDescription("Exact IssueState of the template; null = derived from open. Must agree with open")
    val stateId: String? = null,
    @GraphQLDescription("IssuePriority of the template; null = no priority")
    val priorityId: String? = null,
    @GraphQLDescription("Templated field values (field name -> value); missing fields are null")
    @GraphQLType("JSON")
    val fields: Any? = null,
    @GraphQLDescription("As in SyncIncomingChangeInput, for body")
    val attachmentIds: List<String>? = null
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
