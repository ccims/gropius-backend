package gropius.apisync.service

import gropius.apisync.SyncPrincipal
import gropius.apisync.dto.SyncLink
import gropius.apisync.store.SyncStore
import gropius.model.architecture.IMS
import gropius.model.architecture.IMSProject
import gropius.model.architecture.Trackable
import gropius.model.issue.Issue
import gropius.model.sync.SyncGraph
import gropius.repository.architecture.IMSProjectRepository
import gropius.repository.architecture.IMSRepository
import gropius.service.sync.SyncScopeService
import graphql.schema.DataFetchingEnvironment
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.reactor.awaitSingleOrNull
import kotlinx.coroutines.withContext
import org.springframework.stereotype.Service

/**
 * An IMSProject of a registered sync IMS type with its IMS and Trackable
 *
 * @param trackable the primary Trackable (`SYNCS_TO`)
 * @param scopeTrackableIds ids of the additional sync scope Trackables (`SYNC_SCOPE`, cohort sync), without the primary
 */
class ProjectContext(
    val project: IMSProject,
    val ims: IMS,
    val trackable: Trackable,
    val imsType: String,
    val scopeTrackableIds: Set<String> = emptySet()
) {
    /** Id of the IMSProject */
    val projectId: String get() = project.rawId!!

    /** Ids of all Trackables the IMSProject syncs: the primary one and the scope Trackables */
    val trackableIds: Set<String> get() = scopeTrackableIds + trackable.rawId!!

    /** True if the Trackable is the primary or a scope Trackable of the IMSProject */
    fun syncs(trackable: Trackable): Boolean = trackable.rawId in trackableIds
}

/**
 * Scoping of api-sync: api-sync bypasses user permissions, but only touches IMSs / IMSProjects whose IMSTemplate is
 * registered for a sync IMS type (via syncEnsureTemplates), their Trackables and the Issues on / linked to them.
 * The existence of the IMSProject is the human authorization (creating it requires SYNC_TRACKABLES on the IMS and
 * MANAGE_IMS on the Trackable).
 *
 * Additionally, a request authenticated with a scoped token ([SyncPrincipal.imsTypes]) may only touch IMSs /
 * IMSProjects of its IMS types, and issues "in scope" of these types (see [isIssueInScope]). The principal of the
 * running operation is taken from the coroutine context ([withPrincipal]); without one every check fails.
 *
 * @param imsProjectRepository used to load IMSProjects
 * @param imsRepository used to load IMSs
 * @param store used to look up the IMS type registry and links
 * @param scopeService used to load the sync scope Trackables of IMSProjects
 */
@Service
class SyncAccessService(
    private val imsProjectRepository: IMSProjectRepository,
    private val imsRepository: IMSRepository,
    private val store: SyncStore,
    private val scopeService: SyncScopeService
) {

    /**
     * Runs [block] with the [SyncPrincipal] of the request (set by the GraphQL context factory) in the coroutine context
     *
     * @param dfe the environment of the operation
     * @param block the operation
     * @return the result of [block]
     */
    suspend fun <T> withPrincipal(dfe: DataFetchingEnvironment, block: suspend () -> T): T {
        val principal = dfe.graphQlContext.get<SyncPrincipal>(SyncPrincipal::class)
            ?: throw IllegalStateException("Request is not authenticated")
        return withContext(principal) { block() }
    }

    /**
     * The principal of the running operation
     *
     * @throws IllegalStateException if there is none
     */
    suspend fun principal(): SyncPrincipal =
        currentCoroutineContext()[SyncPrincipal] ?: throw IllegalStateException("Request is not authenticated")

    /**
     * Checks that the caller is the admin token
     *
     * @param operation name of the operation for the error message
     */
    suspend fun requireAdmin(operation: String) {
        if (!principal().admin) {
            throw IllegalArgumentException(
                "$operation requires the api-sync admin token (GROPIUS_API_SYNC_ADMIN_TOKEN; refused if not configured)"
            )
        }
    }

    /**
     * Checks that the caller may touch IMSs of [imsType]
     *
     * @param imsType the IMS type
     */
    suspend fun checkImsType(imsType: String) {
        val principal = principal()
        if (!principal.allows(imsType)) {
            throw IllegalArgumentException("The token is not allowed to access IMS type '$imsType'")
        }
    }

    /**
     * Loads an IMSProject and checks that it belongs to a registered sync IMS type allowed for the caller
     *
     * @param projectId the id of the IMSProject
     * @return the context
     * @throws IllegalArgumentException if not found or not of a registered (allowed) sync type
     */
    suspend fun project(projectId: String): ProjectContext {
        val project = imsProjectRepository.findById(projectId).awaitSingleOrNull()
            ?: throw IllegalArgumentException("IMSProject $projectId not found")
        val ims = project.ims().value
        val imsType = imsTypeOf(ims)
        return ProjectContext(
            project, ims, project.trackable().value, imsType, scopeService.scopeTrackableIds(projectId).toSet()
        )
    }

    /**
     * Loads an IMS and checks that it belongs to a registered sync IMS type allowed for the caller
     *
     * @param imsId the id of the IMS
     * @return the IMS
     */
    suspend fun ims(imsId: String): IMS {
        val ims = imsRepository.findById(imsId).awaitSingleOrNull()
            ?: throw IllegalArgumentException("IMS $imsId not found")
        imsTypeOf(ims)
        return ims
    }

    /**
     * Gets the registered IMS type of an IMS and checks that the caller may access it
     */
    private suspend fun imsTypeOf(ims: IMS): String {
        val templateId = ims.template().value.rawId!!
        val imsType = store.imsTypeOfTemplate(templateId)
            ?: throw IllegalArgumentException("IMS ${ims.rawId} does not use an IMSTemplate registered for a sync IMS type")
        if (!principal().allows(imsType)) {
            throw IllegalArgumentException("IMS ${ims.rawId} is not of an IMS type allowed for the token")
        }
        return imsType
    }

    /**
     * Checks that an issue may be modified via [context]: it must be on the Trackable or a sync scope Trackable of
     * the IMSProject, or linked to the IMSProject.
     *
     * @param issue the issue
     * @param context the project
     */
    suspend fun checkIssueInScope(issue: Issue, context: ProjectContext) {
        if (issue.trackables().none { context.syncs(it) } && !store.hasIssueLink(context.projectId, issue.rawId!!)) {
            throw IllegalArgumentException(
                "Issue ${issue.rawId} is neither on the Trackable (or a sync scope Trackable) of IMSProject " +
                        "${context.projectId} nor linked to it"
            )
        }
    }

    /**
     * True if the issue is in scope of the caller: always for unscoped callers, else if the issue is on (or was
     * removed from) a Trackable that is the Trackable or a sync scope Trackable of an IMSProject of an allowed IMS
     * type, or has a link in such an IMSProject (the same set of issues the change feed of these IMSProjects
     * contains). False if the issue does not exist.
     *
     * @param issueId the issue
     * @return true if in scope
     */
    suspend fun isIssueInScope(issueId: String): Boolean {
        val principal = principal()
        if (principal.unscoped) {
            return true
        }
        return store.query(
            """
            MATCH (i:Issue {id: ${'$'}id})
            RETURN EXISTS {
                MATCH (r:${SyncGraph.IMS_TYPE})-[:${SyncGraph.IMS_TYPE_TEMPLATE}]->(:IMSTemplate)-[:USED_IN]->(:IMS)
                      -[:PROJECT]->(p:IMSProject)-[:SYNCS_TO|${IMSProject.SYNC_SCOPE}]-(t:Trackable)
                WHERE r.imsType IN ${'$'}types AND (
                    (t)-[:ISSUE]->(i)
                    OR EXISTS { (i)-[:TIMELINE]->(:RemovedFromTrackableEvent)-[:REMOVED_FROM]->(t) }
                    OR EXISTS { (i)<-[:${SyncGraph.LINK_NODE}]-(:${SyncGraph.LINK} {projectId: p.id}) }
                )
            } AS ok
            """.trimIndent(), mapOf("id" to issueId, "types" to principal.imsTypes!!.toList())
        ).firstOrNull()?.get("ok") as Boolean? ?: false
    }

    /**
     * Checks that an existing issue is in scope of the caller ([isIssueInScope])
     *
     * @param issueId the issue
     * @throws IllegalArgumentException if the issue exists and is out of scope
     */
    suspend fun checkIssueInCallerScope(issueId: String) {
        if (!principal().unscoped && issueExists(issueId) && !isIssueInScope(issueId)) {
            throw IllegalArgumentException("Issue $issueId is not in scope of the token")
        }
    }

    /**
     * True if an issue with the id exists
     */
    suspend fun issueExists(issueId: String): Boolean =
        store.query("MATCH (i:Issue {id: ${'$'}id}) RETURN count(i) AS c", mapOf("id" to issueId))
            .single()["c"] as Long > 0

    /**
     * Removes links of IMSProjects whose IMS type is not allowed for the caller
     *
     * @param links the links
     * @return the links the caller may see
     */
    suspend fun filterLinks(links: List<SyncLink>): List<SyncLink> {
        val principal = principal()
        if (principal.unscoped || links.isEmpty()) {
            return links
        }
        val allowed = store.query(
            """
            MATCH (r:${SyncGraph.IMS_TYPE})-[:${SyncGraph.IMS_TYPE_TEMPLATE}]->(:IMSTemplate)-[:USED_IN]->(:IMS)
                  -[:PROJECT]->(p:IMSProject)
            WHERE p.id IN ${'$'}ids AND r.imsType IN ${'$'}types
            RETURN DISTINCT p.id AS id
            """.trimIndent(),
            mapOf("ids" to links.map { it.projectId }.distinct(), "types" to principal.imsTypes!!.toList())
        ).map { it["id"] as String }.toSet()
        return links.filter { it.projectId in allowed }
    }
}
