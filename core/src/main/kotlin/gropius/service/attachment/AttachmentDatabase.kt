package gropius.service.attachment

import gropius.model.attachment.AttachmentGraph
import kotlinx.coroutines.delay
import kotlinx.coroutines.reactor.awaitSingle
import org.neo4j.driver.exceptions.RetryableException
import org.springframework.data.neo4j.core.ReactiveNeo4jClient
import org.springframework.stereotype.Component
import org.springframework.transaction.ReactiveTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.reactive.TransactionalOperator
import org.springframework.transaction.reactive.executeAndAwait
import org.springframework.transaction.support.DefaultTransactionDefinition

/**
 * Cypher and transactions for attachments
 */
@Component
class AttachmentDatabase(
    private val neo4jClient: ReactiveNeo4jClient, transactionManager: ReactiveTransactionManager
) {

    private val newTransaction = TransactionalOperator.create(
        transactionManager, DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_REQUIRES_NEW)
    )

    @Volatile
    private var prepared = false

    /** Makes sure that there is only one node [AttachmentGraph.CLEANUP] per key. Must not be called in a transaction. */
    suspend fun prepare() {
        if (prepared) return
        transaction {
            query("CREATE CONSTRAINT attachment_cleanup_key IF NOT EXISTS FOR (c:${AttachmentGraph.CLEANUP}) REQUIRE c.key IS UNIQUE")
        }
        prepared = true
    }

    /** Runs a statement in the current transaction, if there is one */
    suspend fun query(cypher: String, vararg parameters: Pair<String, Any?>): List<Map<String, Any?>> {
        @Suppress("UNCHECKED_CAST") // null is allowed, but not declared
        val values = parameters.toMap() as Map<String, Any>
        return neo4jClient.query(cypher.trimIndent()).bindAll(values).fetch().all().collectList().awaitSingle()
    }

    /** Runs [block] in its own transaction, again after a temporary error such as a deadlock */
    suspend fun <T> transaction(block: suspend () -> T): T {
        var attempt = 1
        while (true) {
            try {
                // the result is wrapped, because a transaction cannot return null
                return newTransaction.executeAndAwait { listOf(block()) }.single()
            } catch (e: Exception) {
                if (attempt++ == 3 || generateSequence<Throwable>(e) { it.cause }.none { it is RetryableException }) throw e
                delay(100L * attempt)
            }
        }
    }

    /**
     * Takes the write lock on a node until the end of the transaction. What is read afterwards does not change any more.
     *
     * @return `false` if it does not exist
     */
    suspend fun lock(label: String, id: String): Boolean = query(
        """
        MATCH (n:$label {id: ${'$'}id}) SET n.${AttachmentGraph.LOCK} = true REMOVE n.${AttachmentGraph.LOCK}
        RETURN n.id AS id
        """, "id" to id
    ).isNotEmpty()
}
