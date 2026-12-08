package gropius.schema.sync

import com.expediagroup.graphql.generator.annotations.GraphQLDescription
import com.expediagroup.graphql.server.operations.Query
import gropius.apisync.GropiusSyncApiConfigurationProperties
import gropius.apisync.dto.*
import gropius.model.sync.*
import gropius.apisync.service.SyncAccessService
import gropius.apisync.service.SyncIssueService
import gropius.apisync.service.SyncSnapshotService
import gropius.apisync.service.SyncUserService
import gropius.apisync.store.SyncStore
import org.springframework.stereotype.Component

/**
 * Queries of api-sync (all prefixed with `sync`), see `GropiusSyncApi` in sync-core for the semantics
 */
@Component
class SyncQueries(
    private val properties: GropiusSyncApiConfigurationProperties,
    private val store: SyncStore,
    private val access: SyncAccessService,
    private val issues: SyncIssueService,
    private val snapshots: SyncSnapshotService,
    private val users: SyncUserService
) : Query {

    @GraphQLDescription("Identity of this Gropius instance (the instance id is created on first use)")
    suspend fun syncInstance(): SyncInstanceInfo = SyncInstanceInfo(store.instanceId(), properties.instanceName)

    @GraphQLDescription("All IMSProjects whose IMS uses an IMSTemplate registered for the IMS type")
    suspend fun syncProjects(imsType: String): List<SyncRawImsProject> = store.projectsOfType(imsType)

    @GraphQLDescription("Opaque per-IMSProject state value")
    suspend fun syncState(projectId: String, key: String): String? {
        access.project(projectId)
        return store.getState(projectId, key)
    }

    @GraphQLDescription("Link by native id")
    suspend fun syncLinkByNative(projectId: String, kind: SyncLinkKind, nativeId: String): SyncLink? =
        store.findLinkByNative(projectId, kind, nativeId)

    @GraphQLDescription("All links of a node (issue or comment) across all IMSProjects")
    suspend fun syncLinksByNode(nodeId: String): List<SyncLink> = store.findLinksByNode(nodeId)

    @GraphQLDescription("All links in the IMSProject with the given origin (incl. DUPLICATE / TOMBSTONE)")
    suspend fun syncLinksByOrigin(projectId: String, origin: String): List<SyncLink> =
        store.findLinksByOrigin(projectId, origin)

    @GraphQLDescription(
        """All links, in any IMSProject of this Gropius instance, whose meta.claimedOrigin equals origin: items whose
        untrusted marker claimed this origin (sync-core engine, CLAIMED_ORIGIN check). Oldest first."""
    )
    suspend fun syncLinksByClaimedOrigin(origin: String): List<SyncLink> = store.findLinksByClaimedOrigin(origin)

    @GraphQLDescription("All links of the IMSProject in a state, oldest first (e.g. PENDING create intents)")
    suspend fun syncLinksByState(projectId: String, state: SyncLinkState): List<SyncLink> {
        access.project(projectId)
        return store.findLinksByState(projectId, state)
    }

    @GraphQLDescription("Issue whose origin (or an origin alias) equals origin")
    suspend fun syncIssueByOrigin(origin: String): String? = issues.findIssueByOrigin(origin)

    @GraphQLDescription("Comment within the issue whose origin equals origin")
    suspend fun syncCommentByOrigin(issueId: String, origin: String): String? =
        issues.findCommentByOrigin(issueId, origin)

    @GraphQLDescription(
        """Issues of the IMSProject changed after afterSequence (exclusive), ascending by sequence.
        Includes issues on the Trackable, issues linked to the IMSProject, issues removed from the Trackable and
        deleted issues (deleted = true).
        """
    )
    suspend fun syncChanges(projectId: String, afterSequence: Long, limit: Int): SyncChangesPage =
        snapshots.changes(projectId, afterSequence, limit)

    @GraphQLDescription("Full state of an issue with per-field last-change provenance; null if it does not exist")
    suspend fun syncIssueSnapshot(issueId: String): SyncIssueSnapshot? = snapshots.snapshot(issueId)

    @GraphQLDescription("The native account (on the IMS) of a Gropius actor, if known")
    suspend fun syncNativeAccountFor(imsId: String, actor: SyncGropiusActorInput): SyncNativeUser? =
        users.nativeAccountFor(imsId, actor)
}
