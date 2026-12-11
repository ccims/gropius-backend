@file:Suppress("EnumEntryName")

package gropius.apisync.dto

import com.expediagroup.graphql.generator.annotations.GraphQLDescription
import com.expediagroup.graphql.generator.annotations.GraphQLType
import gropius.apisync.ApiSyncFeatures
import gropius.model.sync.*
import tools.jackson.databind.JsonNode
import java.time.OffsetDateTime

/*
 * GraphQL output types of api-sync. Field names mirror the DTOs of `gropius.sync.core.api` (GropiusSyncApi.kt), so that
 * clients can decode results directly into those DTOs.
 * The link / notification enums are shared with api-public and live in core (`gropius.model.sync.SyncEnums`).
 */

@GraphQLDescription("Kind of a Gropius actor")
enum class SyncActorKind { GROPIUS_USER, IMS_USER, UNKNOWN }

@GraphQLDescription("Identity of this Gropius instance")
class SyncInstanceInfo(
    @GraphQLDescription("Stable UUID of this instance, created on first use")
    val instanceId: String,
    @GraphQLDescription("Configured name of this instance")
    val name: String
) {
    @GraphQLDescription(
        "Optional api-sync features, e.g. \"cohort-v1\" (cohort sync contract, see ApiSyncFeatures). Old clients do not ask."
    )
    val features: List<String> get() = ApiSyncFeatures.features
}

@GraphQLDescription("An IMSProject of a registered sync IMS type, with raw templated fields")
class SyncRawImsProject(
    val projectId: String,
    val imsId: String,
    val imsType: String,
    val trackableId: String,
    val name: String,
    @GraphQLDescription("Templated fields of the IMS (name -> JSON value)")
    @GraphQLType("JSON")
    val imsFields: JsonNode,
    @GraphQLDescription("Templated fields of the IMSProject (name -> JSON value)")
    @GraphQLType("JSON")
    val projectFields: JsonNode,
    @GraphQLDescription("Ids of the sync scope Trackables besides trackableId (SYNC_SCOPE), sorted; empty = primary only")
    val scopeTrackableIds: List<String> = emptyList()
)

@GraphQLDescription("Result of syncEnsureTemplates")
class SyncEnsureTemplatesResult(
    val imsTemplateId: String,
    val created: Boolean,
    val updated: Boolean,
    val message: String?
)

@GraphQLDescription(
    """Mapping of a Gropius node (Issue or IssueComment) to a native item in an IMSProject.
    Unique per (projectId, kind, nativeId); PENDING links without nativeId are unique per (projectId, kind, nodeId).
    """
)
class SyncLink(
    val id: String,
    val projectId: String,
    val kind: SyncLinkKind,
    val nodeId: String,
    val issueNodeId: String?,
    @GraphQLDescription("Native id; null only for PENDING links (create intent not completed yet)")
    val nativeId: String?,
    val nativeNumber: String?,
    val nativeUrl: String?,
    val nativeIssueId: String?,
    val origin: String,
    val path: List<String>,
    val hops: Int,
    val owned: Boolean,
    val trust: SyncLinkTrust,
    val state: SyncLinkState,
    val decision: SyncIdentityDecision,
    val fingerprint: String?,
    @GraphQLType("JSON")
    val base: JsonNode,
    val nativeAuthorIsBot: Boolean,
    val nativeCreatedAt: OffsetDateTime?,
    val lastSyncedAt: OffsetDateTime?,
    @GraphQLType("JSON")
    val meta: JsonNode
)

@GraphQLDescription("An id with the index of the change which created it")
class SyncIndexedId(val index: Int, val id: String)

@GraphQLDescription("Result of syncImportIssue")
class SyncImportIssueResult(
    val issueId: String,
    val link: SyncLink,
    @GraphQLDescription("Comment ids created for commentAdded changes, by index of the change in the input")
    val createdComments: List<SyncIndexedId>,
    @GraphQLDescription("True if the issue already existed (idempotent replay)")
    val existed: Boolean,
    @GraphQLDescription("Assignment ids created (or already existing with the key) for assignmentAdded changes, by change index")
    val createdAssignments: List<SyncIndexedId> = emptyList(),
    @GraphQLDescription("IssueRelation ids created (or already existing with the key) for relationAdded changes, by change index")
    val createdRelations: List<SyncIndexedId> = emptyList()
)

@GraphQLDescription("Result of syncApplyChanges")
class SyncApplyChangesResult(
    @GraphQLDescription("Comment ids created (or already linked) for commentAdded changes, by index of the change")
    val createdComments: List<SyncIndexedId>,
    @GraphQLDescription("Change sequence of the issue after the changes")
    val sequence: Long,
    @GraphQLDescription("Assignment ids created (or already existing with the key) for assignmentAdded changes, by change index")
    val createdAssignments: List<SyncIndexedId> = emptyList(),
    @GraphQLDescription("IssueRelation ids created (or already existing with the key) for relationAdded changes, by change index")
    val createdRelations: List<SyncIndexedId> = emptyList()
)

@GraphQLDescription("An issue changed after the requested sequence")
class SyncChangedIssue(
    val issueId: String,
    val sequence: Long,
    @GraphQLDescription("True if the issue was deleted (tombstone)")
    val deleted: Boolean
)

@GraphQLDescription("A page of the change feed")
class SyncChangesPage(
    val items: List<SyncChangedIssue>,
    @GraphQLDescription("Highest sequence in this page (persist as cursor); the requested cursor if the page is empty")
    val lastSequence: Long,
    val hasMore: Boolean
)

@GraphQLDescription("A user (GropiusUser or IMSUser) as seen by the sync")
class SyncGropiusActor(
    val kind: SyncActorKind,
    val id: String?,
    val username: String?,
    val displayName: String?,
    val imsId: String?,
    val nativeUserId: String?,
    val isBot: Boolean,
    @GraphQLDescription("For IMS users: name of the IMS the user belongs to (the tracker named in attribution lines)")
    val imsName: String? = null
)

@GraphQLDescription("Current value of a String field with its last change")
class SyncFieldStateString(
    val value: String,
    val changedAt: OffsetDateTime,
    val provenance: SyncProvenance,
    val actor: SyncGropiusActor?
)

@GraphQLDescription("Current value of a Boolean field with its last change")
class SyncFieldStateBoolean(
    val value: Boolean,
    val changedAt: OffsetDateTime,
    val provenance: SyncProvenance,
    val actor: SyncGropiusActor?
)

@GraphQLDescription("A label of an issue (color without '#')")
class SyncLabelState(
    val name: String,
    val color: String?,
    val description: String?,
    val addedAt: OffsetDateTime,
    val provenance: SyncProvenance
)

@GraphQLDescription("An active assignment")
class SyncAssigneeState(
    val actor: SyncGropiusActor,
    val assignedAt: OffsetDateTime,
    val provenance: SyncProvenance
)

@GraphQLDescription("An IssueComment as seen by the sync")
class SyncComment(
    val id: String,
    val origin: String,
    @GraphQLDescription("The body; empty if deleted")
    val body: String,
    val author: SyncGropiusActor,
    val createdAt: OffsetDateTime,
    val bodyEditedAt: OffsetDateTime,
    val provenance: SyncProvenance,
    val bodyProvenance: SyncProvenance,
    val deleted: Boolean
)

@GraphQLDescription("Full state of an issue for outgoing sync, with per-field last-change provenance")
class SyncIssueSnapshot(
    val id: String,
    val origin: String,
    val originAliases: List<String>,
    val provenance: SyncProvenance,
    val author: SyncGropiusActor,
    val createdAt: OffsetDateTime,
    val title: SyncFieldStateString,
    val body: SyncFieldStateString,
    val open: SyncFieldStateBoolean,
    val labels: List<SyncLabelState>,
    val assignees: List<SyncAssigneeState>,
    val comments: List<SyncComment>,
    val publishedTo: List<String>,
    val trackableIds: List<String>,
    val sequence: Long,
    val deleted: Boolean,
    @GraphQLDescription("IssueTemplate id (cohort sync; always set by this api-sync)")
    val template: SyncFieldStateString? = null,
    @GraphQLDescription("IssueType id")
    val type: SyncFieldStateString? = null,
    @GraphQLDescription("Exact IssueState")
    val state: SyncFieldStateIssueState? = null,
    @GraphQLDescription("IssuePriority id, value null = no priority")
    val priority: SyncFieldStateNullableString? = null,
    @GraphQLDescription("Templated fields of the issue's template, one entry per field (value null = unset)")
    val templatedFields: List<SyncFieldStateTemplatedField>? = null,
    @GraphQLDescription("All current trackables of the issue (same set as trackableIds) with the provenance of joining")
    val trackables: List<SyncTrackableState>? = null,
    @GraphQLDescription("Active (typed) assignments")
    val assignments: List<SyncAssignmentState>? = null,
    @GraphQLDescription("Active outgoing relations")
    val relations: List<SyncRelationState>? = null
)

@GraphQLDescription("An IssueState with its open flag")
class SyncIssueStateRef(val id: String, val open: Boolean)

@GraphQLDescription("A templated field value (value null = unset)")
class SyncTemplatedFieldValue(
    val name: String,
    @GraphQLType("JSON")
    val value: JsonNode?
)

@GraphQLDescription("Current exact state with its last change")
class SyncFieldStateIssueState(
    val value: SyncIssueStateRef,
    val changedAt: OffsetDateTime,
    val provenance: SyncProvenance,
    val actor: SyncGropiusActor?
)

@GraphQLDescription("Current value of a nullable String field (e.g. a node id) with its last change")
class SyncFieldStateNullableString(
    val value: String?,
    val changedAt: OffsetDateTime,
    val provenance: SyncProvenance,
    val actor: SyncGropiusActor?
)

@GraphQLDescription("Current value of a templated field with its last change")
class SyncFieldStateTemplatedField(
    val value: SyncTemplatedFieldValue,
    val changedAt: OffsetDateTime,
    val provenance: SyncProvenance,
    val actor: SyncGropiusActor?
)

@GraphQLDescription("A trackable the issue is on")
class SyncTrackableState(
    val trackableId: String,
    @GraphQLDescription("When the issue joined (its creation for the initial trackables)")
    val addedAt: OffsetDateTime,
    @GraphQLDescription("Provenance of joining (of the issue's creation for the initial trackables)")
    val provenance: SyncProvenance
)

@GraphQLDescription("An active (typed) assignment")
class SyncAssignmentState(
    @GraphQLDescription("Assignment id")
    val id: String,
    @GraphQLDescription("The assigned user")
    val actor: SyncGropiusActor,
    @GraphQLDescription("AssignmentType id, null = untyped")
    val typeId: String?,
    val assignedAt: OffsetDateTime,
    val provenance: SyncProvenance,
    @GraphQLDescription("Latest type change, null if never changed")
    val typeChangedAt: OffsetDateTime?,
    @GraphQLDescription("Provenance of the latest type change, null if never changed (then provenance applies)")
    val typeProvenance: SyncProvenance?
)

@GraphQLDescription("An active outgoing IssueRelation")
class SyncRelationState(
    @GraphQLDescription("IssueRelation id")
    val id: String,
    val targetIssueId: String,
    @GraphQLDescription("Origin (family identity) of the target issue")
    val targetOrigin: String?,
    @GraphQLDescription("IssueRelationType id, null = untyped")
    val typeId: String?,
    val createdAt: OffsetDateTime,
    val provenance: SyncProvenance,
    val typeChangedAt: OffsetDateTime?,
    val typeProvenance: SyncProvenance?
)

@GraphQLDescription("A native IMS account")
class SyncNativeUser(
    val id: String,
    val username: String,
    val displayName: String?,
    val email: String?,
    val isBot: Boolean,
    val avatarUrl: String?,
    val nodeId: String?
)
