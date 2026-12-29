package gropius.service.sync

import gropius.authorization.GropiusAuthorizationContext
import gropius.model.architecture.IMSProject
import gropius.model.issue.Issue
import gropius.model.sync.*
import gropius.model.user.permission.NodePermission
import gropius.model.user.permission.TrackablePermission
import gropius.repository.architecture.IMSProjectRepository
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
 * Read access (for api-public) to the sync data written by api-sync: SyncLinks, SyncNotifications and the sync state of
 * IMSProjects. These are plain Neo4j nodes (not GraphGlue nodes), so permissions are checked here: link and notification
 * data of an IMSProject is only returned if the user has READ on that IMSProject; detailed error texts (notification
 * messages, `lastError` of the status) additionally need MANAGE_IMS on the Trackable of the IMSProject.
 *
 * @param repository used to load IMSProjects
 * @param neo4jClient used to read the sync nodes
 * @param objectMapper used to parse the status state value
 */
@Service
class SyncReadService(
    repository: IMSProjectRepository,
    private val neo4jClient: ReactiveNeo4jClient,
    private val objectMapper: ObjectMapper
) : NodeService<IMSProject, IMSProjectRepository>(repository) {

    /**
     * Links of an Issue and its IssueComments, only of IMSProjects the user can read
     *
     * @param issue the Issue
     * @param authorizationContext the user, null = no permission check
     * @param scope the request scope (bounded concurrency, memoized permission checks)
     * @return the links, issue links first
     */
    suspend fun issueLinks(
        issue: Issue, authorizationContext: GropiusAuthorizationContext?, scope: SyncReadScope = SyncReadScope()
    ): List<IssueSyncLink> {
        val records = query(
            scope,
            """
            MATCH (l:${SyncGraph.LINK}) WHERE l.nodeId = ${'$'}id OR l.issueNodeId = ${'$'}id
            RETURN l {.*} AS l ORDER BY l.kind DESC, l.projectId, l.createdAt
            """.trimIndent(), mapOf("id" to issue.rawId)
        ).map { map(it["l"]) }
        val projects = readableProjects(
            records.mapNotNull { it["projectId"] as String? }.toSet(), authorizationContext, scope
        )
        return records.mapNotNull { l ->
            val project = projects[l["projectId"]] ?: return@mapNotNull null
            IssueSyncLink(
                id = l["id"] as String,
                kind = enumValueOf(l["kind"] as String),
                nodeId = l["nodeId"] as String,
                imsProject = project,
                nativeId = l["nativeId"] as String?,
                nativeNumber = l["nativeNumber"] as String?,
                nativeUrl = l["nativeUrl"] as String?,
                origin = l["origin"] as String,
                state = enumValueOf((l["state"] as String?) ?: SyncLinkState.ACTIVE.name),
                trust = enumValueOf((l["trust"] as String?) ?: SyncLinkTrust.TRUSTED.name),
                owned = l["owned"] as Boolean? ?: false,
                decision = enumValueOf(l["decision"] as String),
                hops = (l["hops"] as Number?)?.toInt() ?: 0,
                lastSyncedAt = toOffsetDateTime(l["lastSyncedAt"]),
                retiredFrom = metaText(l["meta"], RETIRED_FROM)
            )
        }
    }

    /**
     * Notifications about an Issue (only of IMSProjects the user can read) or about an IMSProject, latest first
     *
     * @param issueId the Issue, or null
     * @param imsProjectId the IMSProject, or null
     * @param includeAcknowledged if true, acknowledged notifications are included
     * @param limit maximum number of notifications
     * @param authorizationContext the user, null = no permission check
     * @param scope the request scope (bounded concurrency, memoized permission checks)
     * @return the notifications
     */
    suspend fun notifications(
        issueId: String?,
        imsProjectId: String?,
        includeAcknowledged: Boolean,
        limit: Int,
        authorizationContext: GropiusAuthorizationContext?,
        scope: SyncReadScope = SyncReadScope()
    ): List<SyncNotification> {
        // separate conditions instead of `${'$'}issueId IS NULL OR ...`, so the planner can use the indices on
        // issueId / projectId (sync_notification_issue / sync_notification_project, created by api-sync)
        val conditions = listOfNotNull(
            "n.issueId = ${'$'}issueId".takeIf { issueId != null },
            "n.projectId = ${'$'}projectId".takeIf { imsProjectId != null },
            "n.acknowledgedAt IS NULL".takeIf { !includeAcknowledged }
        )
        val records = query(
            scope,
            """
            MATCH (n:${SyncGraph.NOTIFICATION})
            ${if (conditions.isEmpty()) "" else conditions.joinToString(" AND ", prefix = "WHERE ")}
            RETURN n {.*} AS n ORDER BY n.createdAt DESC LIMIT ${'$'}limit
            """.trimIndent(),
            mapOf("issueId" to issueId, "projectId" to imsProjectId, "limit" to limit.coerceIn(1, 1000).toLong())
        ).map { map(it["n"]) }
        val readable = readableProjects(
            records.mapNotNull { it["projectId"] as String? }.toSet(), authorizationContext, scope
        )
        val managed = readable.filterValues { canSeeDetails(it, authorizationContext, scope) }.keys
        return records.filter { it["projectId"] in readable }.map { toNotification(it, it["projectId"] in managed) }
    }

    /**
     * True if the user may see detailed sync error texts (notification messages, `lastError`) of the IMSProject:
     * MANAGE_IMS on its Trackable. These texts can contain raw responses of the IMS.
     *
     * @param project the IMSProject
     * @param authorizationContext the user, null = no permission check
     * @param scope the request scope, the result is memoized per IMSProject in it
     * @return true if allowed
     */
    suspend fun canSeeDetails(
        project: IMSProject, authorizationContext: GropiusAuthorizationContext?, scope: SyncReadScope = SyncReadScope()
    ): Boolean {
        if (authorizationContext == null) {
            return true
        }
        return scope.memo("details|${memoUser(authorizationContext)}|${project.rawId}") {
            scope.limited {
                evaluatePermission(
                    project.trackable().value, Permission(TrackablePermission.MANAGE_IMS, authorizationContext)
                )
            }
        }
    }

    /**
     * Sync status of an IMSProject: state `status` written by the sync service + link / notification counts
     *
     * @param imsProjectId the IMSProject (the caller must have checked READ)
     * @param authorizationContext the user, null = no permission check; `lastError` is only returned with MANAGE_IMS
     *   on the Trackable of the IMSProject ([canSeeDetails])
     * @param scope the request scope (bounded concurrency, memoized permission checks)
     * @return the status
     */
    suspend fun status(
        imsProjectId: String,
        authorizationContext: GropiusAuthorizationContext? = null,
        scope: SyncReadScope = SyncReadScope()
    ): IMSProjectSyncStatus {
        val showDetails = authorizationContext == null || canSeeDetails(
            scope.limited { repository.findById(imsProjectId).awaitSingle() }, authorizationContext, scope
        )
        val record = query(
            scope,
            """
            OPTIONAL MATCH (s:${SyncGraph.STATE} {key: ${'$'}stateKey})
            CALL {
                MATCH (l:${SyncGraph.LINK} {projectId: ${'$'}id})
                RETURN collect(l.kind + '|' + coalesce(l.state, 'ACTIVE')) AS links
            }
            CALL {
                MATCH (n:${SyncGraph.NOTIFICATION} {projectId: ${'$'}id})
                RETURN sum(CASE WHEN n.acknowledgedAt IS NULL THEN 1 ELSE 0 END) AS open, max(n.createdAt) AS last
            }
            RETURN s.value AS status, links, open, last
            """.trimIndent(), mapOf("id" to imsProjectId, "stateKey" to "$imsProjectId|$STATUS_KEY")
        ).single()
        val reported = parseStatus(record["status"] as String?)
        val links = (record["links"] as List<*>).map { it as String }
        val issueCounts = links.filter { it.startsWith("ISSUE|") }.groupingBy { it.substringAfter('|') }.eachCount()
        return IMSProjectSyncStatus(
            lastCycleAt = reported.lastCycleAt,
            lastError = reported.lastError?.takeIf { showDetails },
            lastErrorAt = reported.lastErrorAt,
            lastSuccessAt = reported.lastSuccessAt,
            consecutiveFailures = reported.consecutiveFailures,
            failing = reported.consecutiveFailures > 0,
            issueLinks = issueCounts.mapNotNull { (state, count) ->
                runCatching { SyncLinkStateCount(enumValueOf(state), count) }.getOrNull()
            }.sortedBy { it.state },
            commentLinks = links.count { it.startsWith("COMMENT|") },
            openNotifications = (record["open"] as Number?)?.toInt() ?: 0,
            lastNotificationAt = toOffsetDateTime(record["last"])
        )
    }

    /**
     * The engine report of an IMSProject (state key [REPORT_KEY], see gropius-sync `SyncStateKeys.REPORT` and
     * notes/cohort-sync/report-schema.json). Users without MANAGE_IMS on the Trackable of the IMSProject
     * ([canSeeDetails]) only get the top-level keys [REPORT_PUBLIC_KEYS] (`summary` holds no issue / trackable ids).
     *
     * @param project the IMSProject (the caller must have checked READ)
     * @param authorizationContext the user, null = no permission check
     * @param scope the request scope (bounded concurrency, memoized permission checks)
     * @return the report, null if none was written or the stored value is not a JSON object
     */
    suspend fun report(
        project: IMSProject,
        authorizationContext: GropiusAuthorizationContext? = null,
        scope: SyncReadScope = SyncReadScope()
    ): JsonNode? {
        val value = query(
            scope, "MATCH (s:${SyncGraph.STATE} {key: ${'$'}key}) RETURN s.value AS value",
            mapOf("key" to "${project.rawId}|$REPORT_KEY")
        ).firstOrNull()?.get("value") as String?
        val report = value?.let { runCatching { objectMapper.readTree(it) }.getOrNull() } as? ObjectNode ?: return null
        if (canSeeDetails(project, authorizationContext, scope)) {
            return report
        }
        val redacted = JsonNodeFactory.instance.objectNode()
        for (key in REPORT_PUBLIC_KEYS) {
            report.get(key)?.let { redacted.set(key, it) }
        }
        return redacted
    }

    /**
     * The part of the sync status reported by the sync service (state key [STATUS_KEY])
     */
    data class ReportedStatus(
        val lastCycleAt: OffsetDateTime?,
        val lastError: String?,
        val lastErrorAt: OffsetDateTime?,
        val lastSuccessAt: OffsetDateTime?,
        val consecutiveFailures: Int
    )

    /**
     * Parses the value of the state key [STATUS_KEY]. Values written by older sync services lack `lastSuccessAt` and
     * `consecutiveFailures`; there a non-null `lastError` meant "the last cycle failed" (the error was cleared by the
     * next successful cycle), so they are derived from it.
     *
     * @param value the raw JSON value, may be null or malformed
     * @return the parsed status, all null / 0 if unknown
     */
    fun parseStatus(value: String?): ReportedStatus {
        val status = value?.let { runCatching { objectMapper.readTree(it) }.getOrNull() }?.takeIf { it.isObject }
        fun text(name: String) = status?.get(name)?.takeIf { it.isString }?.asString()
        fun time(name: String) = text(name)?.let { runCatching { OffsetDateTime.parse(it) }.getOrNull() }
        val lastError = text("lastError")
        val lastCycleAt = time("lastCycleAt")
        val failures = status?.get("consecutiveFailures")?.takeIf { it.isNumber }?.asInt()
        val legacy = status != null && failures == null && !status.has("lastSuccessAt")
        return ReportedStatus(
            lastCycleAt = lastCycleAt,
            lastError = lastError,
            lastErrorAt = time("lastErrorAt"),
            lastSuccessAt = time("lastSuccessAt") ?: if (legacy && lastError == null) lastCycleAt else null,
            consecutiveFailures = (failures ?: if (lastError != null && legacy) 1 else 0).coerceAtLeast(0)
        )
    }

    /**
     * Acknowledges (dismisses) a notification. Requires MANAGE_IMS on the IMSProject of the notification.
     *
     * @param authorizationContext the user
     * @param id the notification
     * @return the acknowledged notification
     */
    suspend fun acknowledgeNotification(
        authorizationContext: GropiusAuthorizationContext, id: String
    ): SyncNotification {
        val scope = SyncReadScope()
        val projectId = query(
            scope,
            "MATCH (n:${SyncGraph.NOTIFICATION} {id: ${'$'}id}) RETURN n.projectId AS projectId", mapOf("id" to id)
        ).firstOrNull()?.get("projectId") as String? ?: throw IllegalArgumentException("Notification $id not found")
        val project = repository.findById(projectId).awaitSingle()
        checkPermission(
            project, Permission(TrackablePermission.MANAGE_IMS, authorizationContext),
            "acknowledge sync notifications of the IMSProject"
        )
        val record = query(
            scope,
            """
            MATCH (n:${SyncGraph.NOTIFICATION} {id: ${'$'}id})
            SET n.acknowledgedAt = coalesce(n.acknowledgedAt, datetime()),
                n.acknowledgedById = coalesce(n.acknowledgedById, ${'$'}userId)
            RETURN n {.*} AS n
            """.trimIndent(), mapOf("id" to id, "userId" to authorizationContext.userId)
        ).single()
        return toNotification(map(record["n"]), true)
    }

    /**
     * Loads the IMSProjects with the given ids which the user can read (memoized per IMSProject in [scope])
     */
    private suspend fun readableProjects(
        ids: Set<String>, authorizationContext: GropiusAuthorizationContext?, scope: SyncReadScope
    ): Map<String, IMSProject> {
        val result = mutableMapOf<String, IMSProject>()
        for (id in ids) {
            val project = scope.memo("readable|${memoUser(authorizationContext)}|$id") {
                val project = scope.limited { repository.findById(id).awaitSingleOrNull() }
                project?.takeIf {
                    authorizationContext == null || scope.limited {
                        evaluatePermission(it, Permission(NodePermission.READ, authorizationContext))
                    }
                }
            }
            if (project != null) {
                result[id] = project
            }
        }
        return result
    }

    /**
     * The part of the memo keys that identifies the user, so a scope never mixes the results of different users
     */
    private fun memoUser(authorizationContext: GropiusAuthorizationContext?): String =
        authorizationContext?.let { "${it.userId}|${it.checkPermission}" } ?: "-"

    /**
     * Converts a stored notification
     *
     * @param n the stored properties
     * @param showDetails if false, the message is replaced by [REDACTED_MESSAGE]
     */
    private fun toNotification(n: Map<String, Any?>, showDetails: Boolean) = SyncNotification(
        id = n["id"] as String,
        severity = runCatching { enumValueOf<SyncNotificationSeverity>(n["severity"] as String) }
            .getOrDefault(SyncNotificationSeverity.INFO),
        code = n["code"] as String? ?: "",
        message = if (showDetails) n["message"] as String? ?: "" else REDACTED_MESSAGE,
        createdAt = toOffsetDateTime(n["createdAt"]) ?: OffsetDateTime.now(),
        imsProjectId = n["projectId"] as String,
        issueId = n["issueId"] as String?,
        acknowledgedAt = toOffsetDateTime(n["acknowledgedAt"]),
        acknowledgedById = n["acknowledgedById"] as String?
    )

    private suspend fun query(
        scope: SyncReadScope, cypher: String, params: Map<String, Any?>
    ): List<Map<String, Any?>> {
        var spec: ReactiveNeo4jClient.RunnableSpec = neo4jClient.query(cypher)
        for ((name, value) in params) {
            spec = spec.bind(value).to(name)
        }
        return scope.limited { spec.fetch().all().collectList().awaitSingle() }
    }

    @Suppress("UNCHECKED_CAST")
    private fun map(value: Any?): Map<String, Any?> = value as Map<String, Any?>

    /**
     * A string value of the stored link meta (JSON string), null if missing, not a string or the meta is invalid
     */
    private fun metaText(meta: Any?, key: String): String? {
        val node = (meta as? String)?.let { runCatching { objectMapper.readTree(it) }.getOrNull() } ?: return null
        return node.get(key)?.takeIf { it.isString }?.asString()
    }

    private fun toOffsetDateTime(value: Any?): OffsetDateTime? = when (value) {
        null -> null
        is OffsetDateTime -> value
        is ZonedDateTime -> value.toOffsetDateTime()
        is String -> runCatching { OffsetDateTime.parse(value) }.getOrNull()
        else -> null
    }

    companion object {
        /**
         * State key (per IMSProject, see api-sync `syncSetState`) under which sync services report their status as JSON:
         * `{"lastCycleAt": ISO-8601, "lastError": string|null, "lastErrorAt": ISO-8601|null,
         * "lastSuccessAt": ISO-8601|null, "consecutiveFailures": int}` (the last two since 2026-12; see [parseStatus])
         */
        const val STATUS_KEY = "status"

        /** Message of notifications for users without MANAGE_IMS on the Trackable of the IMSProject */
        const val REDACTED_MESSAGE = ""

        /**
         * State key (per IMSProject) of the engine report (gropius-sync `SyncStateKeys.REPORT`), size-capped by
         * api-sync ([REPORT_MAX_BYTES])
         */
        const val REPORT_KEY = "report"

        /** Size cap of the [REPORT_KEY] value in UTF-8 bytes (gropius-sync `SyncStateKeys.REPORT_MAX_BYTES`) */
        const val REPORT_MAX_BYTES = 262_144

        /** Top-level report keys visible without MANAGE_IMS (no issue / trackable ids in them) */
        val REPORT_PUBLIC_KEYS = listOf("schema", "generatedAt", "cycle", "summary")

        /** Issue link meta key set by the engine when an IMSProject was re-pointed (gropius-sync `Meta.RETIRED_FROM`) */
        const val RETIRED_FROM = "retiredFrom"
    }
}
