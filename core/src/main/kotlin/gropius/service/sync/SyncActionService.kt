package gropius.service.sync

import gropius.authorization.GropiusAuthorizationContext
import gropius.dto.input.sync.CancelSyncActionInput
import gropius.dto.input.sync.RequestSyncActionInput
import gropius.model.architecture.IMSProject
import gropius.model.issue.Issue
import gropius.model.sync.SyncAction
import gropius.model.sync.SyncActionState
import gropius.model.sync.SyncGraph
import gropius.model.user.permission.NodePermission
import gropius.model.user.permission.TrackablePermission
import gropius.repository.architecture.IMSProjectRepository
import gropius.repository.findById
import gropius.repository.issue.IssueRepository
import gropius.service.common.NodeService
import io.github.graphglue.authorization.Permission
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.springframework.data.neo4j.core.ReactiveNeo4jClient
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.time.OffsetDateTime
import java.time.ZonedDateTime

/**
 * Operator actions of IMSProjects (cohort sync, design §2.13 / §3.5, wp0-contract D14): plain Cypher nodes
 * `(:SyncAction {id, projectId, kind, issueId, args, requestedById, requestedAt, state, result, completedAt})`
 * `-[:SYNC_ACTION_PROJECT]->(:IMSProject)` (`args` / `result` stored as JSON strings), invisible to GraphGlue.
 *
 * Users (api-public) request ([request]), list ([actions]) and cancel ([cancel]) actions with MANAGE_IMS on the
 * IMSProject's Trackable; the sync engine (api-sync) reads the PENDING ones ([pending]) and completes them
 * ([complete]). States: PENDING -> DONE | FAILED (engine) or CANCELLED (user); final states never change. Kinds and
 * args are opaque to the backend (engine vocabulary: gropius-sync `SyncActionKinds`).
 *
 * @param repository used to load IMSProjects
 * @param issueRepository used to load Issues
 * @param neo4jClient used for the action nodes
 * @param objectMapper used to (de)serialize args / result
 * @param syncReadService used for the MANAGE_IMS check when listing
 */
@Service
class SyncActionService(
    repository: IMSProjectRepository,
    private val issueRepository: IssueRepository,
    private val neo4jClient: ReactiveNeo4jClient,
    private val objectMapper: ObjectMapper,
    private val syncReadService: SyncReadService
) : NodeService<IMSProject, IMSProjectRepository>(repository) {

    /**
     * Requests an action (state PENDING). Requires MANAGE_IMS on the Trackable of the IMSProject; an issue must be on
     * the primary or a scope Trackable of the IMSProject, or linked to it, and readable by the user. Without an issue the
     * action is about the whole IMSProject, whose issues the user may not all be able to read: it returns none of them.
     *
     * @param authorizationContext the user
     * @param input the action
     * @return the created action
     */
    suspend fun request(authorizationContext: GropiusAuthorizationContext, input: RequestSyncActionInput): SyncAction {
        input.validate()
        val project = repository.findById(input.imsProject)
        checkManage(project, authorizationContext)
        val args = parseObject(input.args, "args") ?: JsonNodeFactory.instance.objectNode()
        val argsJson = objectMapper.writeValueAsString(args)
        require(argsJson.toByteArray(Charsets.UTF_8).size <= MAX_ARGS_BYTES) {
            "args must be at most $MAX_ARGS_BYTES bytes (serialized JSON)"
        }
        val issueId = input.issue?.let { id ->
            val issue = issueRepository.findById(id.value).awaitSingleOrNull()
                ?: throw IllegalArgumentException("Issue ${id.value} not found")
            checkPermission(issue, Permission(NodePermission.READ, authorizationContext), "read the Issue")
            require(isIssueInProjectScope(project.rawId!!, issue)) {
                "Issue ${id.value} is neither on the Trackable or a sync scope Trackable of the IMSProject nor linked to it"
            }
            issue.rawId!!
        }
        val record = query(
            """
            MATCH (p:IMSProject {id: ${'$'}projectId})
            CREATE (a:$LABEL {
                id: randomUUID(), projectId: ${'$'}projectId, kind: ${'$'}kind, issueId: ${'$'}issueId, args: ${'$'}args,
                requestedById: ${'$'}userId, requestedAt: datetime(), state: 'PENDING'
            })-[:$PROJECT_RELATIONSHIP]->(p)
            RETURN a {.*} AS a
            """.trimIndent(),
            mapOf(
                "projectId" to project.rawId, "kind" to input.kind, "issueId" to issueId, "args" to argsJson,
                "userId" to authorizationContext.userId
            )
        ).single()
        return toAction(map(record["a"]))
    }

    /**
     * Cancels a PENDING action. Requires MANAGE_IMS on the Trackable of its IMSProject.
     *
     * @param authorizationContext the user
     * @param input the action
     * @return the cancelled action
     * @throws IllegalArgumentException if not found, not permitted or not PENDING any more
     */
    suspend fun cancel(authorizationContext: GropiusAuthorizationContext, input: CancelSyncActionInput): SyncAction {
        input.validate()
        val existing = find(input.id) ?: throw IllegalArgumentException("SyncAction ${input.id} not found")
        val project = repository.findById(existing.projectId).awaitSingle()
        checkManage(project, authorizationContext)
        val record = query(
            """
            MATCH (a:$LABEL {id: ${'$'}id}) WHERE a.state = 'PENDING'
            SET a.state = 'CANCELLED', a.completedAt = datetime()
            RETURN a {.*} AS a
            """.trimIndent(), mapOf("id" to input.id)
        ).firstOrNull() ?: throw IllegalArgumentException(
            "SyncAction ${input.id} is not PENDING any more (${find(input.id)?.state})"
        )
        return toAction(map(record["a"]))
    }

    /**
     * Actions of an IMSProject, newest first; empty unless the user has MANAGE_IMS on its Trackable
     *
     * @param project the IMSProject (READ checked by the caller)
     * @param includeDone true = all states, false = only PENDING
     * @param first maximum number of actions (clamped to 1..[MAX_LIST])
     * @param authorizationContext the user, null = no permission check
     * @param scope the request scope
     * @return the actions
     */
    suspend fun actions(
        project: IMSProject,
        includeDone: Boolean,
        first: Int,
        authorizationContext: GropiusAuthorizationContext?,
        scope: SyncReadScope = SyncReadScope()
    ): List<SyncAction> {
        if (!syncReadService.canSeeDetails(project, authorizationContext, scope)) {
            return emptyList()
        }
        return scope.limited {
            query(
                """
                MATCH (a:$LABEL {projectId: ${'$'}projectId})
                WHERE ${'$'}includeDone OR a.state = 'PENDING'
                RETURN a {.*} AS a ORDER BY a.requestedAt DESC, a.id DESC LIMIT ${'$'}limit
                """.trimIndent(),
                mapOf("projectId" to project.rawId, "includeDone" to includeDone, "limit" to first.coerceIn(1, MAX_LIST).toLong())
            )
        }.map { toAction(map(it["a"])) }
    }

    /**
     * PENDING actions of an IMSProject, oldest first (api-sync `syncPendingActions`; no permission check)
     *
     * @param projectId the IMSProject
     * @return the actions
     */
    suspend fun pending(projectId: String): List<SyncAction> {
        return query(
            """
            MATCH (a:$LABEL {projectId: ${'$'}projectId, state: 'PENDING'})
            RETURN a {.*} AS a ORDER BY a.requestedAt, a.id
            """.trimIndent(), mapOf("projectId" to projectId)
        ).map { toAction(map(it["a"])) }
    }

    /**
     * Finds an action by id (no permission check)
     *
     * @param id the action
     * @return the action or null
     */
    suspend fun find(id: String): SyncAction? {
        return query("MATCH (a:$LABEL {id: ${'$'}id}) RETURN a {.*} AS a", mapOf("id" to id))
            .firstOrNull()?.let { toAction(map(it["a"])) }
    }

    /**
     * Completes a PENDING action (api-sync `syncCompleteAction`; no permission check)
     *
     * @param id the action
     * @param state DONE or FAILED
     * @param result engine result (JSON object or null)
     * @return false if the action is not PENDING any more (completed or cancelled before)
     * @throws IllegalArgumentException if the action does not exist, the state is not DONE / FAILED or the result is
     *   not an object / too large
     */
    suspend fun complete(id: String, state: SyncActionState, result: Any?): Boolean {
        require(state == SyncActionState.DONE || state == SyncActionState.FAILED) { "state must be DONE or FAILED" }
        val resultJson = parseObject(result, "result")?.let { objectMapper.writeValueAsString(it) }
        require(resultJson == null || resultJson.toByteArray(Charsets.UTF_8).size <= MAX_RESULT_BYTES) {
            "result must be at most $MAX_RESULT_BYTES bytes (serialized JSON)"
        }
        val record = query(
            """
            MATCH (a:$LABEL {id: ${'$'}id})
            WITH a, a.state = 'PENDING' AS pending
            FOREACH (_ IN CASE WHEN pending THEN [1] ELSE [] END |
                SET a.state = ${'$'}state, a.result = ${'$'}result, a.completedAt = datetime())
            RETURN pending
            """.trimIndent(), mapOf("id" to id, "state" to state.name, "result" to resultJson)
        ).firstOrNull() ?: throw IllegalArgumentException("SyncAction $id not found")
        return record["pending"] as Boolean
    }

    /**
     * True if the issue is on the primary or a scope Trackable of the IMSProject, or linked to it (any link state)
     */
    private suspend fun isIssueInProjectScope(projectId: String, issue: Issue): Boolean {
        return query(
            """
            MATCH (i:Issue {id: ${'$'}issueId}), (p:IMSProject {id: ${'$'}projectId})
            RETURN EXISTS { (p)-[:SYNCS_TO|${IMSProject.SYNC_SCOPE}]-(:Trackable)-[:ISSUE]->(i) }
                OR EXISTS { (i)<-[:${SyncGraph.LINK_NODE}]-(:${SyncGraph.LINK} {projectId: p.id, kind: 'ISSUE'}) } AS ok
            """.trimIndent(), mapOf("issueId" to issue.rawId, "projectId" to projectId)
        ).firstOrNull()?.get("ok") as Boolean? ?: false
    }

    /**
     * Checks MANAGE_IMS on the Trackable of the IMSProject
     */
    private suspend fun checkManage(project: IMSProject, authorizationContext: GropiusAuthorizationContext) {
        checkPermission(
            project.trackable().value, Permission(TrackablePermission.MANAGE_IMS, authorizationContext),
            "manage sync actions of the IMSProject (requires MANAGE_IMS on the Trackable of the IMSProject)"
        )
    }

    /**
     * Converts a JSON input (already parsed JSON, a map, or null) to an object node; null / JSON null = null
     *
     * @throws IllegalArgumentException if it is not an object
     */
    private fun parseObject(value: Any?, name: String): ObjectNode? {
        val node: JsonNode = when (value) {
            null -> return null
            is JsonNode -> value
            else -> objectMapper.valueToTree(value)
        }
        if (node.isNull || node.isMissingNode) {
            return null
        }
        require(node is ObjectNode) { "$name must be a JSON object" }
        return node
    }

    /**
     * Converts the stored properties of an action
     */
    private fun toAction(a: Map<String, Any?>) = SyncAction(
        id = a["id"] as String,
        projectId = a["projectId"] as String,
        kind = a["kind"] as String,
        issueId = a["issueId"] as String?,
        args = (a["args"] as String?)?.let { runCatching { objectMapper.readTree(it) }.getOrNull() }
            ?: JsonNodeFactory.instance.objectNode(),
        requestedById = a["requestedById"] as String?,
        requestedAt = date(a["requestedAt"]) ?: OffsetDateTime.now(),
        state = runCatching { SyncActionState.valueOf(a["state"] as String) }.getOrDefault(SyncActionState.PENDING),
        result = (a["result"] as String?)?.let { runCatching { objectMapper.readTree(it) }.getOrNull() },
        completedAt = date(a["completedAt"])
    )

    private fun date(value: Any?): OffsetDateTime? = when (value) {
        is OffsetDateTime -> value
        is ZonedDateTime -> value.toOffsetDateTime()
        else -> null
    }

    @Suppress("UNCHECKED_CAST")
    private fun map(value: Any?): Map<String, Any?> = value as Map<String, Any?>

    private suspend fun query(cypher: String, params: Map<String, Any?>): List<Map<String, Any?>> {
        var spec: ReactiveNeo4jClient.RunnableSpec = neo4jClient.query(cypher)
        for ((name, value) in params) {
            spec = spec.bind(value).to(name)
        }
        return spec.fetch().all().collectList().awaitSingle()
    }

    companion object {
        /** Label of the action nodes */
        const val LABEL = "SyncAction"

        /** SyncAction -> IMSProject */
        const val PROJECT_RELATIONSHIP = "SYNC_ACTION_PROJECT"

        /** Maximum size of `args` (UTF-8 bytes of the serialized JSON) */
        const val MAX_ARGS_BYTES = 16_384

        /** Maximum size of `result` (UTF-8 bytes of the serialized JSON) */
        const val MAX_RESULT_BYTES = 65_536

        /** Maximum number of actions returned by [actions] */
        const val MAX_LIST = 500
    }
}
