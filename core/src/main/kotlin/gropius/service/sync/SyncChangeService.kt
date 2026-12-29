package gropius.service.sync

import gropius.model.issue.Issue
import gropius.model.sync.SyncGraph
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.slf4j.LoggerFactory
import org.springframework.data.neo4j.core.ReactiveNeo4jClient
import org.springframework.stereotype.Service
import org.springframework.transaction.NoTransactionException
import org.springframework.transaction.reactive.TransactionSynchronization
import org.springframework.transaction.reactive.TransactionSynchronizationManager
import reactor.core.publisher.Mono

/**
 * Maintains the global change sequence used by the sync change feed (api-sync).
 *
 * Design: a single counter node ([SyncGraph.COUNTER]) is incremented once per writing transaction (lazily, on the
 * first save of an Issue or TimelineItem, see [SyncSequenceCallback], or explicitly at the start of api-sync
 * mutations). The increment takes a write lock on the counter node which is held until commit, so all writing
 * transactions that touch issues are serialized on the counter and the sequence order equals the commit order:
 * a reader which has seen sequence `n` can never later observe a commit with a sequence `<= n`.
 * Every saved Issue / TimelineItem gets `syncSequence` = the sequence of its transaction, independent of
 * `createdAt`, so back-dated inserts are found by the feed.
 * Hard deleted Issues leave a [SyncGraph.TOMBSTONE] node with the sequence of the deleting transaction.
 *
 * @param neo4jClient used to execute Cypher in the current (reactive) transaction
 */
@Service
class SyncChangeService(private val neo4jClient: ReactiveNeo4jClient) {

    private val logger = LoggerFactory.getLogger(SyncChangeService::class.java)

    /**
     * Key used to cache the sequence of the current transaction
     */
    private object SequenceKey

    /**
     * Gets the change sequence of the current transaction, allocating it if necessary.
     * Outside a transaction, each call allocates a new sequence.
     *
     * @return the sequence
     */
    fun currentSequence(): Mono<Long> {
        return TransactionSynchronizationManager.forCurrentTransaction().flatMap { tsm ->
            if (!tsm.isActualTransactionActive) {
                allocate()
            } else {
                // several nodes of one transaction may be saved concurrently: the first caller binds a cached
                // allocation (synchronously, under a lock), all others share it
                synchronized(this) {
                    @Suppress("UNCHECKED_CAST")
                    tsm.getResource(SequenceKey) as Mono<Long>? ?: allocate().cache().also { sequence ->
                        tsm.bindResource(SequenceKey, sequence)
                        if (tsm.isSynchronizationActive) {
                            tsm.registerSynchronization(SequenceSynchronization(tsm, sequence))
                        }
                    }
                }
            }
        }.onErrorResume(NoTransactionException::class.java) { allocate() }
    }

    /**
     * Suspending variant of [currentSequence]
     *
     * @return the sequence of the current transaction
     */
    suspend fun sequence(): Long = currentSequence().awaitSingle()

    /**
     * Increments the global counter
     *
     * @return the new value
     */
    private fun allocate(): Mono<Long> {
        return neo4jClient.query(
            """
            MERGE (c:${SyncGraph.COUNTER} {key: 'global'})
            ON CREATE SET c.value = 0
            SET c.value = c.value + 1
            RETURN c.value AS value
            """.trimIndent()
        ).fetchAs(Long::class.java).mappedBy { _, record -> record["value"].asLong() }.one()
    }

    /**
     * Records the hard deletion of an [Issue]: creates a tombstone (so the change feed reports the deletion) and marks
     * all sync links of the issue and its comments as TOMBSTONE (PENDING create intents are deleted) (so the native items are never re-imported).
     * Must be called inside the deleting transaction, before the issue is deleted.
     *
     * @param issue the issue which will be deleted
     */
    suspend fun recordIssueDeletion(issue: Issue) {
        val sequence = sequence()
        val trackableIds = issue.trackables().mapNotNull { it.rawId }
        // create intents (PENDING links) of the issue are dropped, all other links become tombstones
        neo4jClient.query(
            """
            MATCH (l:${SyncGraph.LINK} {state: 'PENDING'}) WHERE l.nodeId = ${'$'}id OR l.issueNodeId = ${'$'}id
            DETACH DELETE l
            """.trimIndent()
        ).bind(issue.rawId).to("id").run().awaitSingleOrNull()
        neo4jClient.query(
            """
            OPTIONAL MATCH (l:${SyncGraph.LINK}) WHERE l.nodeId = ${'$'}id OR l.issueNodeId = ${'$'}id
            WITH collect(l) AS links
            FOREACH (l IN links | SET l.state = 'TOMBSTONE', l.updatedAt = datetime())
            CREATE (t:${SyncGraph.TOMBSTONE} {
                id: randomUUID(), kind: 'ISSUE', nodeId: ${'$'}id, origin: ${'$'}origin,
                trackableIds: ${'$'}trackableIds,
                projectIds: [l IN links WHERE l.kind = 'ISSUE' | l.projectId],
                syncSequence: ${'$'}sequence, deletedAt: datetime()
            })
            RETURN t.id AS id
            """.trimIndent()
        ).bind(issue.rawId).to("id").bind(issue.origin).to("origin").bind(trackableIds).to("trackableIds")
            .bind(sequence).to("sequence").run().awaitSingleOrNull()
    }

    /**
     * Creates indices / constraints and the counter node needed by the change feed.
     * Idempotent, blocking; called on startup.
     */
    fun ensureSchema() {
        val statements = listOf(
            "CREATE CONSTRAINT sync_counter_key IF NOT EXISTS FOR (c:${SyncGraph.COUNTER}) REQUIRE c.key IS UNIQUE",
            "CREATE INDEX sync_issue_sequence IF NOT EXISTS FOR (n:Issue) ON (n.syncSequence)",
            "CREATE INDEX sync_timeline_item_sequence IF NOT EXISTS FOR (n:TimelineItem) ON (n.syncSequence)",
            "CREATE INDEX sync_issue_origin IF NOT EXISTS FOR (n:Issue) ON (n.origin)",
            "CREATE INDEX sync_issue_comment_origin IF NOT EXISTS FOR (n:IssueComment) ON (n.origin)",
            "CREATE INDEX sync_tombstone_sequence IF NOT EXISTS FOR (n:${SyncGraph.TOMBSTONE}) ON (n.syncSequence)",
            "MERGE (c:${SyncGraph.COUNTER} {key: 'global'}) ON CREATE SET c.value = 0"
        )
        for (statement in statements) {
            try {
                neo4jClient.query(statement).run().block()
            } catch (e: Exception) {
                logger.warn("Could not execute sync schema statement '$statement': ${e.message}")
            }
        }
    }

    /**
     * Unbinds the cached sequence when the transaction completes or is suspended
     *
     * @param tsm the synchronization manager of the transaction
     * @param sequence the cached sequence
     */
    private class SequenceSynchronization(
        private val tsm: TransactionSynchronizationManager, private val sequence: Mono<Long>
    ) : TransactionSynchronization {
        override fun suspend(): Mono<Void> = Mono.fromRunnable { tsm.unbindResourceIfPossible(SequenceKey) }

        override fun resume(): Mono<Void> = Mono.fromRunnable {
            if (!tsm.hasResource(SequenceKey)) {
                tsm.bindResource(SequenceKey, sequence)
            }
        }

        override fun afterCompletion(status: Int): Mono<Void> =
            Mono.fromRunnable { tsm.unbindResourceIfPossible(SequenceKey) }
    }
}
