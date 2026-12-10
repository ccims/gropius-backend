package gropius.apisync

import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.security.MessageDigest
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * The authenticated caller of an api-sync request. Available in the GraphQL context and, while an operation runs, in
 * the coroutine context (see `SyncAccessService.withPrincipal`).
 *
 * @param name name for logs / error messages (never the token)
 * @param imsTypes the IMS types the caller may touch, null = all (legacy token, admin token)
 * @param admin true for the admin token (migration mutations)
 */
class SyncPrincipal(val name: String, val imsTypes: Set<String>?, val admin: Boolean) :
    AbstractCoroutineContextElement(SyncPrincipal) {

    /** Key in the coroutine context */
    companion object Key : CoroutineContext.Key<SyncPrincipal>

    /** True if the caller is not restricted to IMS types */
    val unscoped: Boolean get() = imsTypes == null

    /**
     * True if the caller may touch IMSs of [imsType]
     */
    fun allows(imsType: String): Boolean = imsTypes == null || imsType in imsTypes

    override fun toString(): String = name
}

/**
 * The configured bearer tokens of api-sync (legacy [GropiusSyncApiConfigurationProperties.apiToken], scoped
 * [GropiusSyncApiConfigurationProperties.tokens], [GropiusSyncApiConfigurationProperties.adminToken]).
 * Refuses to start on malformed or ambiguous configuration.
 *
 * @param properties the api-sync configuration
 */
@Component
class SyncTokenRegistry(properties: GropiusSyncApiConfigurationProperties) {

    private val logger = LoggerFactory.getLogger(SyncTokenRegistry::class.java)

    /**
     * A token and its principal
     */
    private class Entry(val token: ByteArray, val principal: SyncPrincipal)

    private val entries: List<Entry>

    init {
        val entries = mutableListOf<Entry>()
        properties.apiToken?.trim()?.takeIf { it.isNotEmpty() }?.let {
            entries += Entry(it.toByteArray(), SyncPrincipal("legacy-token", null, false))
            logger.warn(
                "api-sync: GROPIUS_API_SYNC_API_TOKEN is an unscoped token (all IMS types). Configure one scoped " +
                        "token per sync service with GROPIUS_API_SYNC_TOKENS (e.g. github=<token>;gitlab=<token>) " +
                        "and remove GROPIUS_API_SYNC_API_TOKEN."
            )
        }
        properties.adminToken?.trim()?.takeIf { it.isNotEmpty() }?.let {
            entries += Entry(it.toByteArray(), SyncPrincipal("admin-token", null, true))
        }
        for ((token, types) in parseScopedTokens(properties.tokens)) {
            entries += Entry(token.toByteArray(), SyncPrincipal("token[${types.sorted().joinToString(",")}]", types, false))
        }
        val distinct = entries.map { String(it.token) }.toSet()
        require(distinct.size == entries.size) {
            "api-sync: GROPIUS_API_SYNC_API_TOKEN, GROPIUS_API_SYNC_ADMIN_TOKEN and the tokens of " +
                    "GROPIUS_API_SYNC_TOKENS must be pairwise different"
        }
        require(entries.any { !it.principal.admin }) { "api-sync requires a non-admin API token" }
        this.entries = entries
    }

    /**
     * Authenticates a bearer token. Compares against all configured tokens in constant time per token.
     *
     * @param token the presented token
     * @return the principal or null if the token is unknown
     */
    fun authenticate(token: String): SyncPrincipal? {
        val presented = token.toByteArray()
        var result: SyncPrincipal? = null
        for (entry in entries) {
            if (MessageDigest.isEqual(presented, entry.token)) {
                result = entry.principal
            }
        }
        return result
    }

    companion object {
        private val IMS_TYPE = Regex("[a-z0-9][a-z0-9_-]*")

        /**
         * Parses `GROPIUS_API_SYNC_TOKENS`: `;`-separated entries `<imsType>[,<imsType>...]=<token>`. Whitespace
         * around entries, types and tokens is ignored; empty entries are skipped. A token listed in several entries
         * gets the union of the types.
         *
         * @param value the configured value, may be null
         * @return token -> IMS types
         * @throws IllegalArgumentException if malformed
         */
        fun parseScopedTokens(value: String?): Map<String, Set<String>> {
            val result = linkedMapOf<String, Set<String>>()
            for ((index, raw) in (value ?: "").split(';').withIndex()) {
                val entry = raw.trim()
                if (entry.isEmpty()) {
                    continue
                }
                val separator = entry.indexOf('=')
                require(separator > 0) {
                    "GROPIUS_API_SYNC_TOKENS entry ${index + 1}: expected <imsType>[,<imsType>...]=<token>"
                }
                val types = entry.substring(0, separator).split(',').map { it.trim() }.toSet()
                val token = entry.substring(separator + 1).trim()
                require(types.all { it.matches(IMS_TYPE) }) {
                    "GROPIUS_API_SYNC_TOKENS entry ${index + 1}: invalid IMS type (allowed: [a-z0-9][a-z0-9_-]*)"
                }
                require(token.isNotEmpty()) { "GROPIUS_API_SYNC_TOKENS entry ${index + 1}: empty token" }
                result[token] = (result[token] ?: emptySet()) + types
            }
            return result
        }
    }
}
