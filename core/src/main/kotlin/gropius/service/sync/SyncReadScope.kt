package gropius.service.sync

import graphql.schema.DataFetchingEnvironment
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.ConcurrentHashMap

/**
 * Per-request state of the sync reads of [SyncReadService] (one per GraphQL operation, see [of]).
 *
 * The sync fields (`Issue.syncNotifications`, `Issue.syncLinks`, `IMSProject.syncStatus`, ...) are resolved once per
 * node, and graphql-kotlin resolves the nodes of a list concurrently. Without this scope, a list of 200 issues asking
 * for `syncNotifications` started 200 × 5 database calls at once (notification query, IMSProject load, READ check,
 * Trackable load, MANAGE_IMS check). The Neo4j driver's pool has at most 100 connections and a fixed (not
 * configurable) queue of 100 pending acquisitions, so the request failed with "Connection pool pending acquisition
 * queue is full". With the scope:
 * - permission checks are done once per IMSProject and request (memoized), not once per node;
 * - at most [maxConcurrentQueries] database calls of the request run at the same time, the others wait (suspended)
 *   for a permit instead of in the driver's queue.
 *
 * Permits are only held around single database calls, never while waiting for a memoized value, so the bound cannot
 * deadlock.
 *
 * @param maxConcurrentQueries the maximum number of concurrent database calls
 */
class SyncReadScope(maxConcurrentQueries: Int = DEFAULT_MAX_CONCURRENT_QUERIES) {

    private val permits = Semaphore(maxConcurrentQueries)
    private val memos = ConcurrentHashMap<String, CompletableDeferred<Any?>>()

    /**
     * Runs one database call [block] with a permit
     */
    suspend fun <T> limited(block: suspend () -> T): T = permits.withPermit { block() }

    /**
     * Returns the memoized value for [key], computing it with [compute] if this is the first call for the key.
     * Concurrent callers for the same key wait for the first one. A failed computation is not memoized.
     *
     * @param key the key, should include everything the value depends on
     * @param compute computes the value, must not wait for another memo while holding a permit
     * @return the value
     */
    @Suppress("UNCHECKED_CAST")
    suspend fun <T> memo(key: String, compute: suspend () -> T): T {
        val fresh = CompletableDeferred<Any?>()
        val existing = memos.putIfAbsent(key, fresh)
        if (existing != null) {
            return existing.await() as T
        }
        try {
            val value = compute()
            fresh.complete(value)
            return value
        } catch (e: Throwable) {
            memos.remove(key, fresh)
            fresh.completeExceptionally(e)
            throw e
        }
    }

    companion object {
        /**
         * Default bound of concurrent database calls per request. Small compared to the driver's pool (100), so a few
         * large requests at once do not exhaust it, large enough that the cheap per-node queries stay fast.
         */
        const val DEFAULT_MAX_CONCURRENT_QUERIES = 8

        private val CONTEXT_KEY = SyncReadScope::class.java.name

        /**
         * The scope of the GraphQL operation of [dfe] (created on first use, stored in the GraphQL context)
         *
         * @param dfe the environment of the field
         * @return the scope shared by all sync fields of the operation
         */
        fun of(dfe: DataFetchingEnvironment): SyncReadScope =
            dfe.graphQlContext.computeIfAbsent(CONTEXT_KEY) { SyncReadScope() }
    }
}
