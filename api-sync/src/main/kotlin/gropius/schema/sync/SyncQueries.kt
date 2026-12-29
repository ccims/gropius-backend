package gropius.schema.sync

import com.expediagroup.graphql.generator.annotations.GraphQLDescription
import com.expediagroup.graphql.server.operations.Query
import gropius.apisync.ApiSyncFeatures
import gropius.apisync.GropiusSyncApiConfigurationProperties
import gropius.apisync.dto.*
import gropius.model.sync.*
import gropius.apisync.service.SyncAccessService
import gropius.apisync.service.SyncIssueService
import gropius.apisync.service.SyncSnapshotService
import gropius.apisync.service.SyncUserService
import gropius.apisync.store.SyncStore
import gropius.service.attachment.AttachmentOperations
import graphql.schema.DataFetchingEnvironment
import org.springframework.stereotype.Component

/**
 * Queries of api-sync (all prefixed with `sync`), see `GropiusSyncApi` in sync-core for the semantics.
 * Every operation runs with the request's [gropius.apisync.SyncPrincipal] (scope checks in [SyncAccessService]).
 */
@Component
class SyncQueries(
    private val properties: GropiusSyncApiConfigurationProperties,
    private val store: SyncStore,
    private val access: SyncAccessService,
    private val issues: SyncIssueService,
    private val snapshots: SyncSnapshotService,
    private val users: SyncUserService,
    private val attachments: AttachmentOperations
) : Query {

    @GraphQLDescription("Identity of this Gropius instance (the instance id is created on first use)")
    suspend fun syncInstance(dfe: DataFetchingEnvironment): SyncInstanceInfo = access.withPrincipal(dfe) {
        SyncInstanceInfo(
            store.instanceId(), properties.instanceName, ApiSyncFeatures.features(attachments = attachments.limits != null)
        )
    }

    @GraphQLDescription("All IMSProjects whose IMS uses an IMSTemplate registered for the IMS type")
    suspend fun syncProjects(imsType: String, dfe: DataFetchingEnvironment): List<SyncRawImsProject> =
        access.withPrincipal(dfe) {
            access.checkImsType(imsType)
            store.projectsOfType(imsType)
        }

    @GraphQLDescription("Opaque per-IMSProject state value")
    suspend fun syncState(projectId: String, key: String, dfe: DataFetchingEnvironment): String? =
        access.withPrincipal(dfe) {
            access.project(projectId)
            store.getState(projectId, key)
        }

    @GraphQLDescription("Link by native id")
    suspend fun syncLinkByNative(
        projectId: String, kind: SyncLinkKind, nativeId: String, dfe: DataFetchingEnvironment
    ): SyncLink? = access.withPrincipal(dfe) {
        access.project(projectId)
        store.findLinkByNative(projectId, kind, nativeId)
    }

    @GraphQLDescription("All links of a node (issue or comment) across all IMSProjects (of the IMS types of the token)")
    suspend fun syncLinksByNode(nodeId: String, dfe: DataFetchingEnvironment): List<SyncLink> =
        access.withPrincipal(dfe) {
            access.filterLinks(store.findLinksByNode(nodeId))
        }

    @GraphQLDescription("All links in the IMSProject with the given origin (incl. DUPLICATE / TOMBSTONE)")
    suspend fun syncLinksByOrigin(projectId: String, origin: String, dfe: DataFetchingEnvironment): List<SyncLink> =
        access.withPrincipal(dfe) {
            access.project(projectId)
            store.findLinksByOrigin(projectId, origin)
        }

    @GraphQLDescription(
        """All links, in any IMSProject of this Gropius instance (of the IMS types of the token), whose
        meta.claimedOrigin equals origin: items whose untrusted marker claimed this origin (sync-core engine,
        CLAIMED_ORIGIN check). Oldest first."""
    )
    suspend fun syncLinksByClaimedOrigin(origin: String, dfe: DataFetchingEnvironment): List<SyncLink> =
        access.withPrincipal(dfe) {
            access.filterLinks(store.findLinksByClaimedOrigin(origin))
        }

    @GraphQLDescription("All links of the IMSProject in a state, oldest first (e.g. PENDING create intents)")
    suspend fun syncLinksByState(projectId: String, state: SyncLinkState, dfe: DataFetchingEnvironment): List<SyncLink> =
        access.withPrincipal(dfe) {
            access.project(projectId)
            store.findLinksByState(projectId, state)
        }

    @GraphQLDescription(
        "Issue whose origin (or an origin alias) equals origin; null if none (or not in scope of the token)"
    )
    suspend fun syncIssueByOrigin(origin: String, dfe: DataFetchingEnvironment): String? = access.withPrincipal(dfe) {
        issues.findIssueByOrigin(origin)?.takeIf { access.isIssueInScope(it) }
    }

    @GraphQLDescription("Comment within the issue whose origin equals origin")
    suspend fun syncCommentByOrigin(issueId: String, origin: String, dfe: DataFetchingEnvironment): String? =
        access.withPrincipal(dfe) {
            access.checkIssueInCallerScope(issueId)
            issues.findCommentByOrigin(issueId, origin)
        }

    @GraphQLDescription(
        """Issues of the IMSProject changed after afterSequence (exclusive), ascending by sequence.
        Includes issues on the Trackable, issues linked to the IMSProject, issues removed from the Trackable and
        deleted issues (deleted = true). limit is capped at 1000.
        """
    )
    suspend fun syncChanges(
        projectId: String, afterSequence: Long, limit: Int, dfe: DataFetchingEnvironment
    ): SyncChangesPage = access.withPrincipal(dfe) {
        snapshots.changes(projectId, afterSequence, limit)
    }

    @GraphQLDescription(
        """Full state of an issue with per-field last-change provenance; null if it does not exist.
        Error if the issue is not in scope of the token."""
    )
    suspend fun syncIssueSnapshot(issueId: String, dfe: DataFetchingEnvironment): SyncIssueSnapshot? =
        access.withPrincipal(dfe) {
            access.checkIssueInCallerScope(issueId)
            snapshots.snapshot(issueId)
        }

    @GraphQLDescription("The native account (on the IMS) of a Gropius actor, if known")
    suspend fun syncNativeAccountFor(
        imsId: String, actor: SyncGropiusActorInput, dfe: DataFetchingEnvironment
    ): SyncNativeUser? = access.withPrincipal(dfe) {
        users.nativeAccountFor(imsId, actor)
    }
}
