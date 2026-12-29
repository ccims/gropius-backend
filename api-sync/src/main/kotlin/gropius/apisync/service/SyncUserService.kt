package gropius.apisync.service

import gropius.apisync.LoginSyncProperties
import gropius.apisync.dto.SyncActorKind
import gropius.apisync.dto.SyncGropiusActorInput
import gropius.apisync.dto.SyncNativeUser
import gropius.apisync.dto.SyncNativeUserInput
import gropius.apisync.store.SyncStore
import gropius.model.architecture.IMS
import gropius.model.user.IMSUser
import gropius.repository.user.IMSUserRepository
import gropius.util.JsonNodeMapper
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.NoTransactionException
import org.springframework.transaction.reactive.TransactionSynchronization
import org.springframework.transaction.reactive.TransactionSynchronizationManager
import reactor.core.publisher.Mono
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * IMSUser handling of api-sync.
 * IMSUsers created by the sync are identified by `(ims, native user id)`, stored as the extra (non-model) properties
 * `syncKey` (`<imsId>|<nativeId>`, unique constraint), `syncNativeId`, `syncNodeId` and `syncIsBot` on the IMSUser node.
 * Spring Data Neo4j writes nodes with `SET n += $props`, so these properties survive saves by other apps.
 *
 * @param imsUserRepository used to load / save IMSUsers
 * @param access used to check IMS scope
 * @param store used for Cypher
 * @param jsonNodeMapper used to serialize templated field values
 * @param objectMapper used to convert JSON
 * @param loginSyncProperties optional login-service connection
 */
@Service
class SyncUserService(
    private val imsUserRepository: IMSUserRepository,
    private val access: SyncAccessService,
    private val store: SyncStore,
    private val jsonNodeMapper: JsonNodeMapper,
    private val objectMapper: ObjectMapper,
    private val loginSyncProperties: LoginSyncProperties
) {

    private val logger = LoggerFactory.getLogger(SyncUserService::class.java)

    private val httpClient by lazy { HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build() }

    /**
     * Finds (by `(imsId, user.id)`) or creates the IMSUser for a native account and updates its profile and templated
     * fields. Calls the login service (link-ims-users) after commit for created users, best effort.
     *
     * @param imsId the IMS
     * @param user the native account
     * @param templatedFields IMSUser templated field values (name -> JSON value), unknown names are ignored
     * @return the IMSUser id
     */
    suspend fun ensureImsUser(imsId: String, user: SyncNativeUserInput, templatedFields: Any?): String {
        val ims = access.ims(imsId)
        val fields = (templatedFields as? JsonNode) ?: objectMapper.valueToTree<JsonNode>(templatedFields)
        val key = syncKey(imsId, user.id)
        val existingId = store.query(
            "MATCH (u:IMSUser {syncKey: ${'$'}key}) RETURN u.id AS id", mapOf("key" to key)
        ).firstOrNull()?.get("id") as String? ?: findLegacyUser(imsId, fields)
        val imsUser: IMSUser
        val created: Boolean
        if (existingId != null) {
            imsUser = imsUserRepository.findById(existingId).awaitSingle()
            created = false
        } else {
            val template = ims.template().value.imsUserTemplate().value
            imsUser = IMSUser(
                user.displayName ?: user.username, user.email, null, user.username,
                template.templateFieldSpecifications.keys.associateWith { "null" }.toMutableMap()
            )
            imsUser.template().value = template
            imsUser.ims().value = ims
            created = true
        }
        imsUser.displayName = user.displayName ?: user.username
        imsUser.email = user.email ?: imsUser.email
        imsUser.username = user.username
        imsUser.avatar = user.avatarUrl?.let { runCatching { URI(it) }.getOrNull() } ?: imsUser.avatar
        if (fields != null && fields.isObject) {
            val specs = imsUser.template().value.templateFieldSpecifications
            for ((name, value) in fields.properties()) {
                if (name in specs) {
                    imsUser.templatedFields[name] = jsonNodeMapper.jsonNodeToDeterministicString(value)
                }
            }
        }
        val saved = imsUserRepository.save(imsUser).awaitSingle()
        store.query(
            """
            MATCH (u:IMSUser {id: ${'$'}id})
            SET u.syncKey = ${'$'}key, u.syncNativeId = ${'$'}nativeId, u.syncNodeId = ${'$'}nodeId,
                u.syncIsBot = ${'$'}isBot
            """.trimIndent(),
            mapOf(
                "id" to saved.rawId, "key" to key, "nativeId" to user.id, "nodeId" to user.nodeId,
                "isBot" to (user.isBot ?: false)
            )
        )
        if (created) {
            afterCommit { advertiseImsUser(saved.rawId!!) }
        }
        return saved.rawId!!
    }

    /**
     * Finds an IMSUser of the IMS without sync key that represents the same native account: users created by the
     * login service at login / registration (they only carry the type's id field(s), e.g. `github_id` +
     * `github_node_id`, `gitea_id`, `gitlab_id`) and users created by the old sync.
     *
     * Only the provided non-null `*_id` templated fields are compared, as strings (`github_id` may be stored as a
     * number). A candidate matches if it has at least one of these fields and all fields it has are equal; fields it
     * lacks are ignored. Username / display name are never used. Candidates with more equal fields win.
     */
    private suspend fun findLegacyUser(imsId: String, fields: JsonNode?): String? {
        if (fields == null || !fields.isObject) {
            return null
        }
        val idFields = fields.properties().filter { (name, value) -> name.endsWith("_id") && !value.isNull }
            .associate { (name, value) ->
                SyncStore.TEMPLATED_FIELDS_PREFIX + name to if (value.isString) value.asString() else value.toString()
            }
        if (idFields.isEmpty()) {
            return null
        }
        return store.query(
            """
            MATCH (:IMS {id: ${'$'}imsId})-[:USER]->(u:IMSUser)
            WHERE u.syncKey IS NULL
            WITH u, [k IN keys(${'$'}fields) WHERE u[k] IS NOT NULL AND toString(u[k]) <> 'null' | [k, toString(u[k])]] AS present
            WITH u, present, [p IN present WHERE
                CASE WHEN p[1] STARTS WITH '"' AND p[1] ENDS WITH '"' AND size(p[1]) >= 2
                     THEN substring(p[1], 1, size(p[1]) - 2) ELSE p[1] END = ${'$'}fields[p[0]]] AS equal
            WHERE size(present) > 0 AND size(equal) = size(present)
            RETURN u.id AS id ORDER BY size(equal) DESC, u.id LIMIT 1
            """.trimIndent(), mapOf("imsId" to imsId, "fields" to idFields)
        ).firstOrNull()?.get("id") as String?
    }

    /**
     * The IMSUser used for changes without known actor on an IMS (created on demand)
     *
     * @param ims the IMS
     * @return the ghost IMSUser
     */
    suspend fun ghostUser(ims: IMS): IMSUser {
        val key = syncKey(ims.rawId!!, GHOST_ID)
        val existingId = store.query(
            "MATCH (u:IMSUser {syncKey: ${'$'}key}) RETURN u.id AS id", mapOf("key" to key)
        ).firstOrNull()?.get("id") as String?
        if (existingId != null) {
            return imsUserRepository.findById(existingId).awaitSingle()
        }
        val template = ims.template().value.imsUserTemplate().value
        val user = IMSUser(
            "Unknown user (${ims.name})", null, null, null,
            template.templateFieldSpecifications.keys.associateWith { "null" }.toMutableMap()
        )
        user.template().value = template
        user.ims().value = ims
        val saved = imsUserRepository.save(user).awaitSingle()
        store.query(
            "MATCH (u:IMSUser {id: ${'$'}id}) SET u.syncKey = ${'$'}key, u.syncNativeId = ${'$'}nativeId",
            mapOf("id" to saved.rawId, "key" to key, "nativeId" to GHOST_ID)
        )
        return saved
    }

    /**
     * Loads an IMSUser and checks it belongs to [ims]
     *
     * @param id the IMSUser id
     * @param ims the expected IMS
     * @return the IMSUser
     */
    suspend fun imsUserOf(id: String, ims: IMS): IMSUser {
        val user = imsUserRepository.findById(id).awaitSingleOrNull()
            ?: throw IllegalArgumentException("IMSUser $id not found")
        if (user.ims().value != ims) {
            throw IllegalArgumentException("IMSUser $id is not a user of IMS ${ims.rawId}")
        }
        return user
    }

    /**
     * The native account (on [imsId]) of a Gropius actor, if known
     *
     * @param imsId the IMS
     * @param actor the actor
     * @return the native account or null
     */
    suspend fun nativeAccountFor(imsId: String, actor: SyncGropiusActorInput): SyncNativeUser? {
        access.ims(imsId)
        val rows = when (actor.kind) {
            SyncActorKind.IMS_USER -> if (actor.id != null) {
                store.query(
                    """
                    MATCH (u:IMSUser {id: ${'$'}id})
                    OPTIONAL MATCH (u)-[:GROPIUS_USER]->(:GropiusUser)<-[:GROPIUS_USER]-(o:IMSUser)<-[:USER]-(:IMS {id: ${'$'}imsId})
                    WITH u, collect(o) AS others
                    WITH CASE WHEN EXISTS { (:IMS {id: ${'$'}imsId})-[:USER]->(u) } THEN [u] ELSE [] END + others AS candidates
                    UNWIND candidates AS c
                    WITH c WHERE c.syncNativeId IS NOT NULL AND c.syncNativeId <> '$GHOST_ID'
                    RETURN c {.*} AS u LIMIT 1
                    """.trimIndent(), mapOf("id" to actor.id, "imsId" to imsId)
                )
            } else if (actor.imsId == imsId && actor.nativeUserId != null) {
                store.query(
                    "MATCH (u:IMSUser {syncKey: ${'$'}key}) RETURN u {.*} AS u",
                    mapOf("key" to syncKey(imsId, actor.nativeUserId))
                )
            } else {
                emptyList()
            }

            SyncActorKind.GROPIUS_USER -> if (actor.id != null) {
                store.query(
                    """
                    MATCH (:GropiusUser {id: ${'$'}id})<-[:GROPIUS_USER]-(c:IMSUser)<-[:USER]-(:IMS {id: ${'$'}imsId})
                    WHERE c.syncNativeId IS NOT NULL AND c.syncNativeId <> '$GHOST_ID'
                    RETURN c {.*} AS u ORDER BY c.id LIMIT 1
                    """.trimIndent(), mapOf("id" to actor.id, "imsId" to imsId)
                )
            } else {
                emptyList()
            }

            SyncActorKind.UNKNOWN -> emptyList()
        }
        @Suppress("UNCHECKED_CAST")
        val u = rows.firstOrNull()?.get("u") as Map<String, Any?>? ?: return null
        return SyncNativeUser(
            id = u["syncNativeId"] as String,
            username = u["username"] as String? ?: u["syncNativeId"] as String,
            displayName = u["displayName"] as String?,
            email = u["email"] as String?,
            isBot = u["syncIsBot"] as Boolean? ?: false,
            avatarUrl = u["avatar"]?.toString(),
            nodeId = u["syncNodeId"] as String?
        )
    }

    /**
     * Runs [action] after the current transaction committed (immediately if there is no transaction)
     */
    private suspend fun afterCommit(action: () -> Unit) {
        val tsm = try {
            TransactionSynchronizationManager.forCurrentTransaction().awaitSingleOrNull()
        } catch (_: NoTransactionException) {
            null
        }
        if (tsm != null && tsm.isSynchronizationActive) {
            tsm.registerSynchronization(object : TransactionSynchronization {
                override fun afterCommit(): Mono<Void> = Mono.fromRunnable(action)
            })
        } else {
            action()
        }
    }

    /**
     * Asks the login service to link a new IMSUser to GropiusUsers (best effort, asynchronous)
     *
     * @param imsUserId the IMSUser id
     */
    private fun advertiseImsUser(imsUserId: String) {
        val baseUrl = loginSyncProperties.apiUrl?.takeIf { it.isNotBlank() } ?: return
        val secret = loginSyncProperties.apiSecret ?: ""
        val trimmed = baseUrl.trimEnd('/')
        val syncApi = if (trimmed.endsWith("/auth/api/sync")) trimmed else "$trimmed/auth/api/sync"
        try {
            val request = HttpRequest.newBuilder(URI("$syncApi/link-ims-users"))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer $secret")
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(mapOf("imsUserIds" to listOf(imsUserId)))))
                .build()
            httpClient.sendAsync(request, HttpResponse.BodyHandlers.discarding()).whenComplete { response, error ->
                if (error != null) {
                    logger.warn("link-ims-users for $imsUserId failed: ${error.message}")
                } else if (response.statusCode() >= 300) {
                    logger.warn("link-ims-users for $imsUserId returned ${response.statusCode()}")
                }
            }
        } catch (e: Exception) {
            logger.warn("link-ims-users for $imsUserId failed: ${e.message}")
        }
    }

    companion object {
        /** Native id of the per-IMS "unknown user" */
        const val GHOST_ID = "__unknown__"

        /**
         * Unique key of an IMSUser created by the sync
         */
        fun syncKey(imsId: String, nativeId: String) = "$imsId|$nativeId"
    }
}
