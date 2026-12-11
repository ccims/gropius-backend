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
    val existed: Boolean
)

@GraphQLDescription("Result of syncApplyChanges")
class SyncApplyChangesResult(
    @GraphQLDescription("Comment ids created (or already linked) for commentAdded changes, by index of the change")
    val createdComments: List<SyncIndexedId>,
    @GraphQLDescription("Change sequence of the issue after the changes")
    val sequence: Long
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
    val deleted: Boolean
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
