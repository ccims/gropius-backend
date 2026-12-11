package gropius.service.sync

import gropius.authorization.GropiusAuthorizationContext
import gropius.dto.input.sync.AddTrackableToSyncScopeInput
import gropius.dto.input.sync.RemoveTrackableFromSyncScopeInput
import gropius.model.architecture.Component
import gropius.model.architecture.IMSProject
import gropius.model.user.permission.NodePermission
import gropius.model.user.permission.TrackablePermission
import gropius.repository.architecture.ComponentRepository
import gropius.repository.architecture.IMSProjectRepository
import gropius.repository.architecture.TrackableRepository
import gropius.repository.findById
import gropius.service.common.NodeService
import io.github.graphglue.authorization.Permission
import kotlinx.coroutines.reactor.awaitSingle
import org.springframework.data.neo4j.core.ReactiveNeo4jClient
import org.springframework.stereotype.Service

/**
 * Sync scope of IMSProjects (cohort sync, design §2.2): besides its own Trackable (`SYNCS_TO`, the *primary*
 * Trackable), an IMSProject syncs the issues of the Trackables in its scope (`IMSProject -[:SYNC_SCOPE]-> Trackable`).
 * api-sync uses primary ∪ scope wherever it used the primary Trackable (change feed, issue scope checks, labels,
 * import targets, scoped tokens).
 *
 * Permissions (design §3.7): adding a Trackable needs MANAGE_IMS on the IMSProject's Trackable **and** MANAGE_IMS +
 * EXPORT_ISSUES on the added Trackable (otherwise a user could export another team's issues into a native project
 * they control); removing needs MANAGE_IMS on either. New components of a Project are only proposed
 * ([scopeCandidates]), never added automatically (design answer Q2).
 *
 * @param repository used to load / save IMSProjects
 * @param trackableRepository used to load Trackables
 * @param componentRepository used to load Components (scope candidates)
 * @param neo4jClient used for the scope queries
 * @param syncChangeService provides the change sequence of the current transaction (see [touchIssues])
 */
@Service
class SyncScopeService(
    repository: IMSProjectRepository,
    private val trackableRepository: TrackableRepository,
    private val componentRepository: ComponentRepository,
    private val neo4jClient: ReactiveNeo4jClient,
    private val syncChangeService: SyncChangeService
) : NodeService<IMSProject, IMSProjectRepository>(repository) {

    /**
     * Adds a Trackable to the sync scope of an IMSProject (no-op if it is already in scope)
     *
     * @param authorizationContext used to check for the required permissions
     * @param input defines the IMSProject and the Trackable
     * @return the IMSProject
     * @throws IllegalArgumentException if a permission is missing or the Trackable is the IMSProject's own
     */
    suspend fun addTrackableToSyncScope(
        authorizationContext: GropiusAuthorizationContext, input: AddTrackableToSyncScopeInput
    ): IMSProject {
        input.validate()
        val project = repository.findById(input.imsProject)
        checkPermission(
            project.trackable().value, Permission(TrackablePermission.MANAGE_IMS, authorizationContext),
            "change the sync scope of the IMSProject (requires MANAGE_IMS on the Trackable of the IMSProject)"
        )
        val trackable = trackableRepository.findById(input.trackable)
        if (trackable.rawId == project.trackable().value.rawId) {
            throw IllegalArgumentException("The Trackable is the IMSProject's own Trackable, it is always synced")
        }
        checkPermission(
            trackable, Permission(TrackablePermission.MANAGE_IMS, authorizationContext),
            "add the Trackable to a sync scope (requires MANAGE_IMS on the added Trackable)"
        )
        checkPermission(
            trackable, Permission(TrackablePermission.EXPORT_ISSUES, authorizationContext),
            "add the Trackable to a sync scope (requires EXPORT_ISSUES on the added Trackable)"
        )
        if (trackable !in project.syncScope()) {
            project.syncScope() += trackable
            val saved = repository.save(project).awaitSingle()
            touchIssues(listOf(trackable.rawId!!))
            return saved
        }
        return project
    }

    /**
     * Removes a Trackable from the sync scope of an IMSProject (no-op if it is not in scope). Issues of the
     * Trackable keep their links; the sync engine stops syncing them unless they are on another scope Trackable.
     *
     * @param authorizationContext used to check for the required permission
     * @param input defines the IMSProject and the Trackable
     * @return the IMSProject
     * @throws IllegalArgumentException if the user has MANAGE_IMS neither on the IMSProject's nor on the Trackable
     */
    suspend fun removeTrackableFromSyncScope(
        authorizationContext: GropiusAuthorizationContext, input: RemoveTrackableFromSyncScopeInput
    ): IMSProject {
        input.validate()
        val project = repository.findById(input.imsProject)
        val trackable = trackableRepository.findById(input.trackable)
        val permission = Permission(TrackablePermission.MANAGE_IMS, authorizationContext)
        if (!evaluatePermission(project.trackable().value, permission) && !evaluatePermission(trackable, permission)) {
            throw IllegalArgumentException(
                "User does not have permission to remove the Trackable from the sync scope (requires MANAGE_IMS on " +
                        "the Trackable of the IMSProject or on the removed Trackable)"
            )
        }
        if (trackable in project.syncScope()) {
            project.syncScope() -= trackable
            val saved = repository.save(project).awaitSingle()
            touchIssues(listOf(trackable.rawId!!))
            return saved
        }
        return project
    }

    /**
     * Sets the change sequence of all issues on the Trackables to the sequence of the current transaction, so that
     * they enter the change feed of IMSProjects whose scope just gained them (the issues of an added Trackable are
     * usually older than the sync's cursor) and the sync re-evaluates linked issues of a removed Trackable
     * (`OUT_OF_SCOPE`). Other IMSProjects syncing these issues just see an unchanged issue once.
     *
     * @param trackableIds the Trackables
     */
    private suspend fun touchIssues(trackableIds: Collection<String>) {
        if (trackableIds.isEmpty()) {
            return
        }
        val sequence = syncChangeService.sequence()
        query(
            """
            MATCH (t:Trackable)-[:ISSUE]->(i:Issue) WHERE t.id IN ${'$'}ids
            SET i.syncSequence = ${'$'}seq
            """.trimIndent(), mapOf("ids" to trackableIds.distinct(), "seq" to sequence)
        )
    }

    /**
     * Ids of the scope Trackables of an IMSProject (without the primary Trackable), sorted
     *
     * @param projectId the IMSProject
     * @return the ids, empty if none or the IMSProject does not exist
     */
    suspend fun scopeTrackableIds(projectId: String): List<String> {
        return query(
            """
            MATCH (:IMSProject {id: ${'$'}id})-[:${IMSProject.SYNC_SCOPE}]->(t:Trackable)
            RETURN t.id AS id ORDER BY t.id
            """.trimIndent(), mapOf("id" to projectId)
        ).map { it["id"] as String }
    }

    /**
     * Ids of the scope candidates of an IMSProject: if its primary Trackable is a Project, the Components of the
     * Project's ComponentVersions that are neither the primary Trackable nor in scope (ordered by name, then id);
     * empty otherwise
     *
     * @param projectId the IMSProject
     * @return the Component ids
     */
    suspend fun scopeCandidateIds(projectId: String): List<String> {
        return query(
            """
            MATCH (p:IMSProject {id: ${'$'}id})<-[:SYNCS_TO]-(t:Project)-[:COMPONENT]->(:ComponentVersion)
                  <-[:VERSION]-(c:Component)
            WHERE c.id <> t.id AND NOT (p)-[:${IMSProject.SYNC_SCOPE}]->(c)
            WITH DISTINCT c
            RETURN c.id AS id ORDER BY c.name, c.id
            """.trimIndent(), mapOf("id" to projectId)
        ).map { it["id"] as String }
    }

    /**
     * Scope candidates ([scopeCandidateIds]) the user can READ, as Components (api-public)
     *
     * @param projectId the IMSProject
     * @param authorizationContext the user, null = no permission check
     * @return the Components, ordered by name
     */
    suspend fun scopeCandidates(projectId: String, authorizationContext: GropiusAuthorizationContext?): List<Component> {
        val ids = scopeCandidateIds(projectId)
        if (ids.isEmpty()) {
            return emptyList()
        }
        val byId = componentRepository.findAllById(ids).collectList().awaitSingle().associateBy { it.rawId!! }
        return ids.mapNotNull { byId[it] }.filter {
            authorizationContext == null || evaluatePermission(it, Permission(NodePermission.READ, authorizationContext))
        }
    }

    /**
     * Replaces the sync scope of an IMSProject without permission checks (admin path of the migration, api-sync
     * `syncMigrateScope`, WP1c). Unknown ids and the IMSProject's own Trackable are ignored.
     *
     * @param projectId the IMSProject
     * @param trackableIds the new scope
     * @return the ids of the new scope, sorted
     */
    suspend fun replaceScope(projectId: String, trackableIds: Collection<String>): List<String> {
        val before = scopeTrackableIds(projectId).toSet()
        query(
            """
            MATCH (p:IMSProject {id: ${'$'}id})
            OPTIONAL MATCH (p)-[r:${IMSProject.SYNC_SCOPE}]->(old:Trackable) WHERE NOT old.id IN ${'$'}ids
            DELETE r
            WITH DISTINCT p
            MATCH (t:Trackable) WHERE t.id IN ${'$'}ids AND NOT (t)-[:SYNCS_TO]->(p)
            MERGE (p)-[:${IMSProject.SYNC_SCOPE}]->(t)
            """.trimIndent(), mapOf("id" to projectId, "ids" to trackableIds.distinct())
        )
        val after = scopeTrackableIds(projectId)
        touchIssues((after - before) + (before - after.toSet()))
        return after
    }

    private suspend fun query(cypher: String, params: Map<String, Any?>): List<Map<String, Any?>> {
        var spec: ReactiveNeo4jClient.RunnableSpec = neo4jClient.query(cypher)
        for ((name, value) in params) {
            spec = spec.bind(value).to(name)
        }
        return spec.fetch().all().collectList().awaitSingle()
    }
}
