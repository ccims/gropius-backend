package gropius.model.sync

import com.expediagroup.graphql.generator.annotations.GraphQLDescription
import com.expediagroup.graphql.generator.annotations.GraphQLType
import gropius.model.architecture.IMSProject
import tools.jackson.databind.JsonNode
import java.time.OffsetDateTime

@GraphQLDescription(
    """A SyncLink: maps an Issue (or one of its IssueComments) to a native item (issue / comment) in an IMSProject.
    Written by sync services through api-sync. Only links of IMSProjects the user can read are returned."""
)
class IssueSyncLink(
    @GraphQLDescription("Id of the link")
    val id: String,
    @GraphQLDescription("Kind of the linked node: ISSUE (the Issue itself) or COMMENT (an IssueComment of the Issue)")
    val kind: SyncLinkKind,
    @GraphQLDescription("Id of the linked Gropius node (the Issue or the IssueComment)")
    val nodeId: String,
    @GraphQLDescription("The IMSProject of the native item")
    val imsProject: IMSProject,
    @GraphQLDescription("Id of the native item, null while the link is PENDING")
    val nativeId: String?,
    @GraphQLDescription("Number of the native issue (e.g. GitHub issue number, GitLab iid), if known")
    val nativeNumber: String?,
    @GraphQLDescription("Web url of the native item, if known")
    val nativeUrl: String?,
    @GraphQLDescription("Family origin id of the linked item")
    val origin: String,
    @GraphQLDescription("State of the link")
    val state: SyncLinkState,
    @GraphQLDescription("Trust of the link")
    val trust: SyncLinkTrust,
    @GraphQLDescription("True if this Gropius instance created the native item (copy), false if it is the original")
    val owned: Boolean,
    @GraphQLDescription("How the identity of the native item was determined")
    val decision: SyncIdentityDecision,
    @GraphQLDescription("Number of hops of the native item from its original (0 = original)")
    val hops: Int,
    @GraphQLDescription("When the sync last synced the native item")
    val lastSyncedAt: OffsetDateTime?,
    @GraphQLDescription(
        """Link meta `retiredFrom` (`<previous project> (<identity>)`): set by the sync engine when the IMSProject was
        re-pointed to another native project; the link (TOMBSTONE) belongs to the previous project and is not synced.
        Null otherwise."""
    )
    val retiredFrom: String? = null
)

@GraphQLDescription("A notification of a sync service about an IMSProject (and optionally an Issue)")
class SyncNotification(
    @GraphQLDescription("Id of the notification, used to acknowledge it")
    val id: String,
    @GraphQLDescription("Severity of the notification")
    val severity: SyncNotificationSeverity,
    @GraphQLDescription("Machine readable code, e.g. BREAKER_TRIPPED, HOP_LIMIT, UNTRUSTED_MARKER, AUTH_FAILED")
    val code: String,
    @GraphQLDescription("Human readable message; empty unless the user has MANAGE_IMS on the Trackable of the IMSProject")
    val message: String,
    @GraphQLDescription("When the notification was created")
    val createdAt: OffsetDateTime,
    @GraphQLDescription("Id of the IMSProject the notification is about")
    val imsProjectId: String,
    @GraphQLDescription("Id of the Issue the notification is about, if any")
    val issueId: String?,
    @GraphQLDescription("When the notification was acknowledged, null if not acknowledged")
    val acknowledgedAt: OffsetDateTime?,
    @GraphQLDescription("Id of the GropiusUser who acknowledged the notification")
    val acknowledgedById: String?
)

@GraphQLDescription("Sync status of an IMSProject")
class IMSProjectSyncStatus(
    @GraphQLDescription(
        """End of the last sync cycle (successful or not), as reported by the sync service (state key `status`),
        null if unknown"""
    )
    val lastCycleAt: OffsetDateTime?,
    @GraphQLDescription(
        """Last error reported by the sync service, null if no cycle failed so far (or unknown).
        Kept after later successful cycles: use `failing` to tell a current failure from a past one.
        Null unless the user has MANAGE_IMS on the Trackable of the IMSProject (may contain raw IMS responses)."""
    )
    val lastError: String?,
    @GraphQLDescription("When the last error occurred")
    val lastErrorAt: OffsetDateTime?,
    @GraphQLDescription("End of the last successful sync cycle, null if unknown or no cycle succeeded so far")
    val lastSuccessAt: OffsetDateTime?,
    @GraphQLDescription("Number of failed cycles since the last successful cycle (0 if the last cycle succeeded)")
    val consecutiveFailures: Int,
    @GraphQLDescription("True if the last reported cycle failed (consecutiveFailures > 0)")
    val failing: Boolean,
    @GraphQLDescription("Number of issue links per state")
    val issueLinks: List<SyncLinkStateCount>,
    @GraphQLDescription("Number of comment links")
    val commentLinks: Int,
    @GraphQLDescription("Number of notifications which are not acknowledged")
    val openNotifications: Int,
    @GraphQLDescription("When the last notification was created")
    val lastNotificationAt: OffsetDateTime?
)

@GraphQLDescription("Number of links in a state")
class SyncLinkStateCount(
    @GraphQLDescription("The state")
    val state: SyncLinkState,
    @GraphQLDescription("The number of links")
    val count: Int
)

// ---------------------------------------------------------------- cohort sync: catalog (design §3.3)
// Shared by api-sync (`syncCatalog`) and api-public (`IMSProject.syncCatalog`); field names mirror the DTOs of
// gropius-sync `SyncCatalog` / `CatalogTemplate` / ... so the engine decodes them directly.

@GraphQLDescription("Kind of a trackable in the sync catalog")
enum class SyncTrackableKind { PROJECT, COMPONENT }

@GraphQLDescription("A named node of the sync catalog (IssueType, AssignmentType)")
class SyncCatalogEntry(val id: String, val name: String)

@GraphQLDescription("An IssueState of the sync catalog")
class SyncCatalogState(val id: String, val name: String, val open: Boolean)

@GraphQLDescription("An IssuePriority of the sync catalog")
class SyncCatalogPriority(val id: String, val name: String, val value: Double)

@GraphQLDescription("An IssueRelationType of the sync catalog")
class SyncCatalogRelationType(val id: String, val name: String, val inverseName: String)

@GraphQLDescription("An IssueTemplate of the sync catalog with its effective (incl. inherited) vocabulary")
class SyncCatalogTemplate(
    val id: String,
    val name: String,
    val deprecated: Boolean,
    @GraphQLDescription("Abstract templates are never an import / template-change target")
    val abstract: Boolean,
    @GraphQLDescription("True if an issue on the primary or a scope trackable uses this template")
    val inUse: Boolean,
    @GraphQLDescription("Templated field name -> JTD schema (object)")
    @GraphQLType("JSON")
    val fieldSpecs: JsonNode,
    val states: List<SyncCatalogState>,
    val types: List<SyncCatalogEntry>,
    val priorities: List<SyncCatalogPriority>,
    val assignmentTypes: List<SyncCatalogEntry>,
    val relationTypes: List<SyncCatalogRelationType>
)

@GraphQLDescription("A trackable of the sync catalog")
class SyncCatalogTrackable(
    val id: String,
    val name: String,
    val kind: SyncTrackableKind,
    @GraphQLDescription("True for the IMSProject's own (SYNCS_TO) trackable")
    val primary: Boolean
)

@GraphQLDescription(
    """The Gropius vocabulary the sync-mapping of an IMSProject may reference: IssueTemplates (non-deprecated ones plus
    those used by issues on the primary / scope trackables), the primary and scope trackables, scope candidates."""
)
class SyncCatalog(
    val projectId: String,
    @GraphQLDescription("Content hash (hex SHA-256); equal revision = equal catalog")
    val revision: String,
    val templates: List<SyncCatalogTemplate>,
    @GraphQLDescription("Primary trackable first, then the scope trackables")
    val trackables: List<SyncCatalogTrackable>,
    @GraphQLDescription("Components of a Project primary trackable that are not in scope")
    val scopeCandidates: List<SyncCatalogTrackable>
)

// ---------------------------------------------------------------- cohort sync: actions (design §3.5)

@GraphQLDescription("State of a SyncAction")
enum class SyncActionState {
    @GraphQLDescription("Requested, not executed yet")
    PENDING,

    @GraphQLDescription("Executed by the sync engine")
    DONE,

    @GraphQLDescription("The sync engine could not execute it (see result)")
    FAILED,

    @GraphQLDescription("Cancelled by a user before the sync engine executed it")
    CANCELLED
}

@GraphQLDescription(
    """An operator action of an IMSProject (e.g. DETACH, RESOLVE, REFRESH), requested by a user and executed by the sync
    engine at the start of its next cycle. kind and args are opaque to the backend (engine vocabulary)."""
)
class SyncAction(
    val id: String,
    @GraphQLDescription("Id of the IMSProject")
    val projectId: String,
    @GraphQLDescription("Kind of the action (1..64 characters)")
    val kind: String,
    @GraphQLDescription("Id of the Issue the action is about, if any")
    val issueId: String?,
    @GraphQLDescription("Kind-specific arguments (JSON object)")
    @GraphQLType("JSON")
    val args: JsonNode,
    @GraphQLDescription("Id of the GropiusUser who requested the action")
    val requestedById: String?,
    val requestedAt: OffsetDateTime,
    val state: SyncActionState,
    @GraphQLDescription("Result written by the sync engine (JSON object), null while PENDING or if CANCELLED")
    @GraphQLType("JSON")
    val result: JsonNode?,
    @GraphQLDescription("When the action was completed or cancelled")
    val completedAt: OffsetDateTime?
)
