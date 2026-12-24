package gropius.apisync.store

import gropius.apisync.dto.*
import gropius.model.sync.*
import gropius.model.sync.SyncGraph
import gropius.model.architecture.IMSProject
import gropius.model.attachment.AttachmentGraph
import gropius.service.sync.SyncActionService
import gropius.service.sync.SyncReadService
import kotlinx.coroutines.reactor.awaitSingle
import org.springframework.data.neo4j.core.ReactiveNeo4jClient
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.JsonNodeFactory
import java.time.OffsetDateTime
import java.time.ZonedDateTime

/**
 * Data of a link to store, see [SyncLink]
 */
data class LinkData(
    val projectId: String,
    val kind: SyncLinkKind,
    val nodeId: String,
    val issueNodeId: String?,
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
    val base: JsonNode?,
    val nativeAuthorIsBot: Boolean,
    val nativeCreatedAt: OffsetDateTime?,
    val lastSyncedAt: OffsetDateTime?,
    val meta: JsonNode?
)

/**
 * Cypher based storage of the plain (non-GraphGlue) sync nodes: SyncLink, SyncState, SyncNotification,
 * the instance id and the IMS type registry. All operations join the current reactive transaction.
 *
 * Node schema (see also [SyncGraph]):
 * - `(:SyncLink {id, key, projectId, kind, nodeId, issueNodeId, nativeId, ..., base, meta (JSON strings)})`
 *   `-[:SYNC_LINK_PROJECT]->(:IMSProject)`, `-[:SYNC_LINK_NODE]->(:Issue|IssueComment)`; `key` =
 *   `projectId|kind|nativeId` is unique. `claimedOrigin` (indexed) mirrors `meta.claimedOrigin` (see [upsertLink]).
 * - `(:SyncState {key: projectId|name, projectId, name, value})`, `key` unique.
 * - `(:SyncNotification {id, projectId, issueId, severity, code, message, createdAt})`
 *   `-[:SYNC_NOTIFICATION_TARGET]->(:IMSProject|Issue)`.
 * - `(:GropiusSyncInstance {key: 'instance', instanceId})`.
 * - `(:SyncImsType {imsType})-[:SYNC_IMS_TYPE_TEMPLATE]->(:IMSTemplate)`.
 * - `(:SyncAction {...})-[:SYNC_ACTION_PROJECT]->(:IMSProject)`, managed by core `SyncActionService` (indices here).
 * - `(:SyncAttachmentLink {...})-[:SYNC_ATTACHMENT]->(:Attachment)`, see [SyncAttachmentStore] (constraints here).
 * - scope: `(:IMSProject)-[:SYNC_SCOPE]->(:Trackable)` (core relation, cohort sync).
 *
 * @param client used to execute Cypher
 * @param objectMapper used to (de)serialize JSON values
 */
@Component
class SyncStore(private val client: ReactiveNeo4jClient, private val objectMapper: ObjectMapper) {

    /**
     * Executes a query and returns all records as maps
     *
     * @param cypher the query
     * @param params the parameters (null values allowed)
     * @return the records
     */
    suspend fun query(cypher: String, params: Map<String, Any?> = emptyMap()): List<Map<String, Any?>> {
        var spec: ReactiveNeo4jClient.RunnableSpec = client.query(cypher)
        for ((name, value) in params) {
            spec = spec.bind(value).to(name)
        }
        return spec.fetch().all().collectList().awaitSingle()
    }

    /**
     * Creates the constraints / indices of the sync nodes. Blocking, idempotent.
     */
    fun ensureSchema() {
        val statements = listOf(
            "CREATE CONSTRAINT sync_link_key IF NOT EXISTS FOR (l:${SyncGraph.LINK}) REQUIRE l.key IS UNIQUE",
            "CREATE CONSTRAINT sync_link_pending_key IF NOT EXISTS FOR (l:${SyncGraph.LINK}) REQUIRE l.pendingKey IS UNIQUE",
            "CREATE INDEX sync_link_project_state IF NOT EXISTS FOR (l:${SyncGraph.LINK}) ON (l.projectId, l.state)",
            "CREATE INDEX sync_link_node IF NOT EXISTS FOR (l:${SyncGraph.LINK}) ON (l.nodeId)",
            "CREATE INDEX sync_link_issue_node IF NOT EXISTS FOR (l:${SyncGraph.LINK}) ON (l.issueNodeId)",
            "CREATE INDEX sync_link_origin IF NOT EXISTS FOR (l:${SyncGraph.LINK}) ON (l.projectId, l.origin)",
            "CREATE INDEX sync_link_claimed_origin IF NOT EXISTS FOR (l:${SyncGraph.LINK}) ON (l.claimedOrigin)",
            "CREATE CONSTRAINT sync_state_key IF NOT EXISTS FOR (s:${SyncGraph.STATE}) REQUIRE s.key IS UNIQUE",
            "CREATE CONSTRAINT sync_instance_key IF NOT EXISTS FOR (s:${SyncGraph.INSTANCE}) REQUIRE s.key IS UNIQUE",
            "CREATE CONSTRAINT sync_ims_type_key IF NOT EXISTS FOR (s:${SyncGraph.IMS_TYPE}) REQUIRE s.imsType IS UNIQUE",
            "CREATE INDEX sync_notification_project IF NOT EXISTS FOR (n:${SyncGraph.NOTIFICATION}) ON (n.projectId)",
            "CREATE INDEX sync_notification_issue IF NOT EXISTS FOR (n:${SyncGraph.NOTIFICATION}) ON (n.issueId)",
            "CREATE CONSTRAINT sync_ims_user_key IF NOT EXISTS FOR (u:IMSUser) REQUIRE u.syncKey IS UNIQUE",
            "CREATE CONSTRAINT sync_attachment_link_key IF NOT EXISTS FOR (l:${AttachmentGraph.SYNC_LINK}) REQUIRE l.key IS UNIQUE",
            "CREATE CONSTRAINT sync_attachment_link_attachment IF NOT EXISTS FOR (l:${AttachmentGraph.SYNC_LINK}) REQUIRE l.attachmentKey IS UNIQUE",
            "CREATE INDEX sync_attachment_link_project IF NOT EXISTS FOR (l:${AttachmentGraph.SYNC_LINK}) ON (l.projectId)",
            "CREATE CONSTRAINT sync_action_id IF NOT EXISTS FOR (a:${SyncActionService.LABEL}) REQUIRE a.id IS UNIQUE",
            "CREATE INDEX sync_action_project_state IF NOT EXISTS FOR (a:${SyncActionService.LABEL}) ON (a.projectId, a.state)"
        )
        for (statement in statements) {
            client.query(statement).run().block()
        }
    }

    // ------------------------------------------------------------------ instance

    /**
     * Gets (creating if necessary) the stable instance id
     *
     * @return the instance id
     */
    suspend fun instanceId(): String {
        return query(
            """
            MERGE (i:${SyncGraph.INSTANCE} {key: 'instance'})
            ON CREATE SET i.instanceId = randomUUID(), i.createdAt = datetime()
            RETURN i.instanceId AS id
            """.trimIndent()
        ).single()["id"] as String
    }

    // ------------------------------------------------------------------ IMS type registry

    /**
     * Registers an IMSTemplate for an IMS type
     *
     * @param imsType the type, e.g. `github`
     * @param templateId the id of the IMSTemplate
     */
    suspend fun registerTemplate(imsType: String, templateId: String) {
        query(
            """
            MERGE (r:${SyncGraph.IMS_TYPE} {imsType: ${'$'}type})
            WITH r MATCH (t:IMSTemplate {id: ${'$'}templateId})
            MERGE (r)-[:${SyncGraph.IMS_TYPE_TEMPLATE}]->(t)
            """.trimIndent(), mapOf("type" to imsType, "templateId" to templateId)
        )
    }

    /**
     * Ids of the IMSTemplates registered for a type, oldest first
     *
     * @param imsType the type
     * @return the template ids
     */
    suspend fun registeredTemplates(imsType: String): List<String> {
        return query(
            """
            MATCH (:${SyncGraph.IMS_TYPE} {imsType: ${'$'}type})-[:${SyncGraph.IMS_TYPE_TEMPLATE}]->(t:IMSTemplate)
            RETURN t.id AS id ORDER BY t.name
            """.trimIndent(), mapOf("type" to imsType)
        ).map { it["id"] as String }
    }

    /**
     * IMS type of an IMSTemplate, if registered
     *
     * @param templateId the IMSTemplate id
     * @return the type or null
     */
    suspend fun imsTypeOfTemplate(templateId: String): String? {
        return query(
            """
            MATCH (r:${SyncGraph.IMS_TYPE})-[:${SyncGraph.IMS_TYPE_TEMPLATE}]->(:IMSTemplate {id: ${'$'}id})
            RETURN r.imsType AS type LIMIT 1
            """.trimIndent(), mapOf("id" to templateId)
        ).firstOrNull()?.get("type") as String?
    }

    /**
     * All IMSProjects of IMSs using a template registered for [imsType]
     *
     * @param imsType the type
     * @return the projects
     */
    suspend fun projectsOfType(imsType: String): List<SyncRawImsProject> {
        return query(
            """
            MATCH (:${SyncGraph.IMS_TYPE} {imsType: ${'$'}type})-[:${SyncGraph.IMS_TYPE_TEMPLATE}]->(:IMSTemplate)
                  -[:USED_IN]->(ims:IMS)-[:PROJECT]->(p:IMSProject)<-[:SYNCS_TO]-(t:Trackable)
            RETURN DISTINCT p.id AS projectId, ims.id AS imsId, t.id AS trackableId, p.name AS name,
                   properties(ims) AS imsProps, properties(p) AS projectProps,
                   [(p)-[:${IMSProject.SYNC_SCOPE}]->(s:Trackable) WHERE s.id <> t.id | s.id] AS scopeIds
            ORDER BY p.id
            """.trimIndent(), mapOf("type" to imsType)
        ).map {
            @Suppress("UNCHECKED_CAST")
            SyncRawImsProject(
                projectId = it["projectId"] as String,
                imsId = it["imsId"] as String,
                imsType = imsType,
                trackableId = it["trackableId"] as String,
                name = it["name"] as String,
                imsFields = templatedFields(it["imsProps"] as Map<String, Any?>),
                projectFields = templatedFields(it["projectProps"] as Map<String, Any?>),
                scopeTrackableIds = (it["scopeIds"] as List<String>).distinct().sorted()
            )
        }
    }

    /**
     * Extracts the templated fields (stored as `templatedFields.<name>` JSON strings) from node properties
     *
     * @param props the node properties
     * @return JSON object name -> parsed value
     */
    fun templatedFields(props: Map<String, Any?>): JsonNode {
        val result = JsonNodeFactory.instance.objectNode()
        for ((key, value) in props) {
            if (key.startsWith(TEMPLATED_FIELDS_PREFIX) && value is String) {
                val parsed = try {
                    objectMapper.readTree(value)
                } catch (_: Exception) {
                    JsonNodeFactory.instance.stringNode(value)
                }
                result.set(key.removePrefix(TEMPLATED_FIELDS_PREFIX), parsed)
            }
        }
        return result
    }

    // ------------------------------------------------------------------ state

    /**
     * Gets a state value
     *
     * @param projectId the IMSProject
     * @param key the key
     * @return the value or null
     */
    suspend fun getState(projectId: String, key: String): String? {
        return query(
            "MATCH (s:${SyncGraph.STATE} {key: ${'$'}key}) RETURN s.value AS value",
            mapOf("key" to "$projectId|$key")
        ).firstOrNull()?.get("value") as String?
    }

    /**
     * Compare-and-set of a state value. Takes a write lock on the state node before comparing.
     *
     * @param projectId the IMSProject
     * @param key the key
     * @param value the new value
     * @param expected the expected current value, null = must not exist
     * @return true if set
     * @throws IllegalArgumentException if [key] is the engine report ([SyncReadService.REPORT_KEY]) and [value] is
     *   larger than [SyncReadService.REPORT_MAX_BYTES] UTF-8 bytes
     */
    suspend fun setState(projectId: String, key: String, value: String, expected: String?): Boolean {
        if (key == SyncReadService.REPORT_KEY) {
            val size = value.toByteArray(Charsets.UTF_8).size
            require(size <= SyncReadService.REPORT_MAX_BYTES) {
                "State key ${SyncReadService.REPORT_KEY} is limited to ${SyncReadService.REPORT_MAX_BYTES} bytes (got $size)"
            }
        }
        val result = query(
            """
            MERGE (s:${SyncGraph.STATE} {key: ${'$'}key})
            ON CREATE SET s.projectId = ${'$'}projectId, s.name = ${'$'}name
            SET s.lock = coalesce(s.lock, 0) + 1
            WITH s, s.value AS old
            WITH s, CASE WHEN ${'$'}expected IS NULL THEN old IS NULL ELSE old = ${'$'}expected END AS ok
            FOREACH (_ IN CASE WHEN ok THEN [1] ELSE [] END | SET s.value = ${'$'}value, s.updatedAt = datetime())
            RETURN ok
            """.trimIndent(),
            mapOf(
                "key" to "$projectId|$key",
                "projectId" to projectId,
                "name" to key,
                "value" to value,
                "expected" to expected
            )
        )
        return result.single()["ok"] as Boolean
    }

    // ------------------------------------------------------------------ links

    /**
     * Creates or updates (by projectId, kind, nativeId) a link and (re)attaches it to the project and node
     *
     * @param data the link data
     * @return the stored link
     */
    suspend fun upsertLink(data: LinkData): SyncLink {
        val props = mapOf(
            "projectId" to data.projectId,
            "kind" to data.kind.name,
            "nodeId" to data.nodeId,
            "issueNodeId" to data.issueNodeId,
            "nativeId" to data.nativeId,
            "nativeNumber" to data.nativeNumber,
            "nativeUrl" to data.nativeUrl,
            "nativeIssueId" to data.nativeIssueId,
            "origin" to data.origin,
            "path" to data.path,
            "hops" to data.hops.toLong(),
            "owned" to data.owned,
            "trust" to data.trust.name,
            "state" to data.state.name,
            "decision" to data.decision.name,
            "fingerprint" to data.fingerprint,
            "base" to objectMapper.writeValueAsString(data.base ?: JsonNodeFactory.instance.objectNode()),
            "nativeAuthorIsBot" to data.nativeAuthorIsBot,
            "nativeCreatedAt" to data.nativeCreatedAt,
            "lastSyncedAt" to data.lastSyncedAt,
            "meta" to objectMapper.writeValueAsString(data.meta ?: JsonNodeFactory.instance.objectNode()),
            "claimedOrigin" to claimedOrigin(data.meta)
        )
        val pendingKey = pendingKey(data.projectId, data.kind, data.nodeId)
        val key = data.nativeId?.let { linkKey(data.projectId, data.kind, it) }
        require(key != null || data.state == SyncLinkState.PENDING) { "nativeId may only be null for PENDING links" }
        if (key != null) {
            // completes a pending create intent of the same node: the PENDING link becomes this link (same id);
            // if a link with this native id exists already, the intent is dropped
            val exists = query(
                "MATCH (k:${SyncGraph.LINK} {key: ${'$'}key}) RETURN k.id AS id", mapOf("key" to key)
            ).isNotEmpty()
            val completion = if (exists) {
                "MATCH (q:${SyncGraph.LINK} {pendingKey: ${'$'}pendingKey}) DETACH DELETE q"
            } else {
                "MATCH (q:${SyncGraph.LINK} {pendingKey: ${'$'}pendingKey}) SET q.key = ${'$'}key REMOVE q.pendingKey"
            }
            query(completion, mapOf("pendingKey" to pendingKey, "key" to key))
        }
        val mergeOn = if (key != null) "key: ${'$'}key" else "pendingKey: ${'$'}pendingKey"
        val result = query(
            """
            MATCH (p:IMSProject {id: ${'$'}projectId})
            MERGE (l:${SyncGraph.LINK} {$mergeOn})
            ON CREATE SET l.id = randomUUID(), l.createdAt = datetime()
            SET l += ${'$'}props, l.updatedAt = datetime()
            MERGE (l)-[:${SyncGraph.LINK_PROJECT}]->(p)
            WITH l
            OPTIONAL MATCH (l)-[old:${SyncGraph.LINK_NODE}]->(o) WHERE o.id <> ${'$'}nodeId
            DELETE old
            WITH DISTINCT l
            OPTIONAL MATCH (n:BaseNode {id: ${'$'}nodeId})
            FOREACH (x IN CASE WHEN n IS NULL THEN [] ELSE [n] END | MERGE (l)-[:${SyncGraph.LINK_NODE}]->(x))
            RETURN l {.*} AS link
            """.trimIndent(),
            mapOf(
                "projectId" to data.projectId,
                "key" to key,
                "pendingKey" to pendingKey,
                "props" to props,
                "nodeId" to data.nodeId
            )
        )
        if (result.isEmpty()) {
            throw IllegalArgumentException("IMSProject ${data.projectId} not found")
        }
        return toLink(result.single())
    }

    /**
     * Finds a link by native id
     */
    suspend fun findLinkByNative(projectId: String, kind: SyncLinkKind, nativeId: String): SyncLink? {
        return query(
            "MATCH (l:${SyncGraph.LINK} {key: ${'$'}key}) RETURN l {.*} AS link",
            mapOf("key" to linkKey(projectId, kind, nativeId))
        ).firstOrNull()?.let { toLink(it) }
    }

    /**
     * All links of a node, across all projects
     */
    suspend fun findLinksByNode(nodeId: String): List<SyncLink> {
        return query(
            "MATCH (l:${SyncGraph.LINK} {nodeId: ${'$'}id}) RETURN l {.*} AS link ORDER BY l.projectId, l.nativeId",
            mapOf("id" to nodeId)
        ).map { toLink(it) }
    }

    /**
     * All links of a project with a given origin
     */
    suspend fun findLinksByOrigin(projectId: String, origin: String): List<SyncLink> {
        return query(
            """
            MATCH (l:${SyncGraph.LINK}) WHERE l.projectId = ${'$'}projectId AND l.origin = ${'$'}origin
            RETURN l {.*} AS link ORDER BY l.nativeCreatedAt, l.nativeId
            """.trimIndent(), mapOf("projectId" to projectId, "origin" to origin)
        ).map { toLink(it) }
    }

    /**
     * The origin an untrusted marker claimed (`meta.claimedOrigin`, written by the engine), stored as an indexed
     * property so that claims can be looked up instance-wide ([findLinksByClaimedOrigin])
     */
    private fun claimedOrigin(meta: JsonNode?): String? =
        meta?.get(CLAIMED_ORIGIN)?.takeIf { it.isString }?.asString()?.takeIf { it.isNotEmpty() }

    /**
     * All links, in any IMSProject of this instance, whose `meta.claimedOrigin` equals the origin
     */
    suspend fun findLinksByClaimedOrigin(origin: String): List<SyncLink> {
        return query(
            """
            MATCH (l:${SyncGraph.LINK} {claimedOrigin: ${'$'}origin})
            RETURN l {.*} AS link ORDER BY l.createdAt, l.id
            """.trimIndent(), mapOf("origin" to origin)
        ).map { toLink(it) }
    }

    /**
     * Sets `claimedOrigin` on links written before it was stored as a property (startup back-fill)
     *
     * @return the number of updated links
     */
    suspend fun backfillClaimedOrigins(): Int {
        val records = query(
            """
            MATCH (l:${SyncGraph.LINK}) WHERE l.claimedOrigin IS NULL AND l.meta CONTAINS '"$CLAIMED_ORIGIN"'
            RETURN l.id AS id, l.meta AS meta
            """.trimIndent()
        )
        var count = 0
        for (record in records) {
            val origin = claimedOrigin((record["meta"] as String?)?.let { readJson(it) }) ?: continue
            query(
                "MATCH (l:${SyncGraph.LINK} {id: ${'$'}id}) SET l.claimedOrigin = ${'$'}origin",
                mapOf("id" to record["id"], "origin" to origin)
            )
            count++
        }
        return count
    }

    /**
     * True if an issue has a (non tombstoned) link in the project
     */
    suspend fun hasIssueLink(projectId: String, issueId: String): Boolean {
        return query(
            """
            MATCH (l:${SyncGraph.LINK} {nodeId: ${'$'}issueId})
            WHERE l.projectId = ${'$'}projectId AND l.kind = 'ISSUE' AND l.state <> 'TOMBSTONE'
            RETURN count(l) AS c
            """.trimIndent(), mapOf("projectId" to projectId, "issueId" to issueId)
        ).single()["c"] as Long > 0
    }

    /**
     * Key of a link
     */
    private fun linkKey(projectId: String, kind: SyncLinkKind, nativeId: String) = "$projectId|${kind.name}|$nativeId"

    private fun pendingKey(projectId: String, kind: SyncLinkKind, nodeId: String) =
        "$projectId|${kind.name}|pending|$nodeId"

    /**
     * All links of a project in a state (e.g. the PENDING create intents)
     */
    suspend fun findLinksByState(projectId: String, state: SyncLinkState): List<SyncLink> {
        return query(
            """
            MATCH (l:${SyncGraph.LINK} {projectId: ${'$'}projectId, state: ${'$'}state})
            RETURN l {.*} AS link ORDER BY l.createdAt, l.id
            """.trimIndent(),
            mapOf("projectId" to projectId, "state" to state.name)
        ).map { toLink(it) }
    }

    /**
     * Finds a link by id
     */
    suspend fun findLinkById(id: String): SyncLink? {
        return query("MATCH (l:${SyncGraph.LINK} {id: ${'$'}id}) RETURN l {.*} AS link", mapOf("id" to id))
            .firstOrNull()?.let { toLink(it) }
    }

    /**
     * Deletes a link, returns false if it does not exist
     */
    suspend fun deleteLink(id: String): Boolean {
        return query(
            "MATCH (l:${SyncGraph.LINK} {id: ${'$'}id}) DETACH DELETE l RETURN count(*) AS deleted",
            mapOf("id" to id)
        ).any { (it["deleted"] as Number).toLong() > 0 }
    }

    /**
     * Maps a record with a `link` map to a [SyncLink]
     */
    private fun toLink(record: Map<String, Any?>): SyncLink {
        @Suppress("UNCHECKED_CAST") val l = record["link"] as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        return SyncLink(
            id = l["id"] as String,
            projectId = l["projectId"] as String,
            kind = SyncLinkKind.valueOf(l["kind"] as String),
            nodeId = l["nodeId"] as String,
            issueNodeId = l["issueNodeId"] as String?,
            nativeId = l["nativeId"] as String?,
            nativeNumber = l["nativeNumber"] as String?,
            nativeUrl = l["nativeUrl"] as String?,
            nativeIssueId = l["nativeIssueId"] as String?,
            origin = l["origin"] as String,
            path = (l["path"] as List<String>?) ?: emptyList(),
            hops = (l["hops"] as Long? ?: 0L).toInt(),
            owned = l["owned"] as Boolean? ?: false,
            trust = SyncLinkTrust.valueOf(l["trust"] as String? ?: "TRUSTED"),
            state = SyncLinkState.valueOf(l["state"] as String? ?: "ACTIVE"),
            decision = SyncIdentityDecision.valueOf(l["decision"] as String? ?: "NEW_ORIGINAL"),
            fingerprint = l["fingerprint"] as String?,
            base = readJson(l["base"] as String?),
            nativeAuthorIsBot = l["nativeAuthorIsBot"] as Boolean? ?: false,
            nativeCreatedAt = toOffsetDateTime(l["nativeCreatedAt"]),
            lastSyncedAt = toOffsetDateTime(l["lastSyncedAt"]),
            meta = readJson(l["meta"] as String?)
        )
    }

    /**
     * Parses a stored JSON string, empty object if null
     */
    private fun readJson(value: String?): JsonNode {
        return value?.let { objectMapper.readTree(it) } ?: JsonNodeFactory.instance.objectNode()
    }

    // ------------------------------------------------------------------ notifications

    /**
     * Records a notification. Also sets the `last-notification` templated field of the IMSProject / IMSIssue if their
     * template has one, so that existing frontends can show it. Templated fields are readable with plain READ, so
     * they only get severity and code; the message (may contain raw error text) is only readable with MANAGE_IMS via
     * the sync notifications of the public API.
     */
    suspend fun notify(input: SyncNotificationInput) {
        val lastNotification = objectMapper.writeValueAsString(
            mapOf(
                "title" to "${input.severity}: ${input.code}",
                "content" to "Details: sync notifications of the IMSProject (requires MANAGE_IMS)"
            )
        )
        query(
            """
            MATCH (p:IMSProject {id: ${'$'}projectId})
            CREATE (n:${SyncGraph.NOTIFICATION} {
                id: randomUUID(), projectId: ${'$'}projectId, issueId: ${'$'}issueId, severity: ${'$'}severity,
                code: ${'$'}code, message: ${'$'}message, createdAt: datetime()
            })
            CREATE (n)-[:${SyncGraph.NOTIFICATION_TARGET}]->(p)
            FOREACH (_ IN CASE WHEN p.`templatedFields.last-notification` IS NOT NULL THEN [1] ELSE [] END |
                SET p.`templatedFields.last-notification` = ${'$'}last)
            WITH n, p
            OPTIONAL MATCH (i:Issue {id: ${'$'}issueId})
            FOREACH (x IN CASE WHEN i IS NULL THEN [] ELSE [i] END | CREATE (n)-[:${SyncGraph.NOTIFICATION_TARGET}]->(x))
            WITH i, p
            OPTIONAL MATCH (ii:IMSIssue)-[:ISSUE]->(i) WHERE (ii)-[:PROJECT]->(p)
            FOREACH (x IN CASE WHEN ii IS NULL OR ii.`templatedFields.last-notification` IS NULL THEN [] ELSE [ii] END |
                SET x.`templatedFields.last-notification` = ${'$'}last)
            RETURN count(*) AS c
            """.trimIndent(),
            mapOf(
                "projectId" to input.projectId,
                "issueId" to input.issueId,
                "severity" to input.severity.name,
                "code" to input.code,
                "message" to input.message,
                "last" to lastNotification
            )
        )
    }

    /**
     * Acknowledges the open notifications of [projectId] with [code]: those of [issueId], or project-level ones (no
     * issue) if [issueId] is null. `acknowledgedById` stays null (resolved by the sync service, not by a user).
     *
     * @return the number of notifications resolved
     */
    suspend fun resolveNotifications(projectId: String, issueId: String?, code: String): Int {
        val record = query(
            """
            MATCH (n:${SyncGraph.NOTIFICATION} {projectId: ${'$'}projectId, code: ${'$'}code})
            WHERE n.acknowledgedAt IS NULL
                AND ((${'$'}issueId IS NULL AND n.issueId IS NULL) OR n.issueId = ${'$'}issueId)
            SET n.acknowledgedAt = datetime()
            RETURN count(n) AS c
            """.trimIndent(),
            mapOf("projectId" to projectId, "issueId" to issueId, "code" to code)
        ).single()
        return (record["c"] as Number).toInt()
    }

    companion object {
        /** Prefix of composite templated field properties */
        const val TEMPLATED_FIELDS_PREFIX = "templatedFields."

        /** Link meta key of the origin an untrusted marker claimed (sync-core engine `Meta.CLAIMED_ORIGIN`) */
        const val CLAIMED_ORIGIN = "claimedOrigin"

        /**
         * Converts a value returned by the driver to an [OffsetDateTime]
         */
        fun toOffsetDateTime(value: Any?): OffsetDateTime? = when (value) {
            null -> null
            is OffsetDateTime -> value
            is ZonedDateTime -> value.toOffsetDateTime()
            else -> throw IllegalStateException("Unexpected date time value $value")
        }
    }
}
