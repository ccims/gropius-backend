package gropius.service.common

import kotlinx.coroutines.delay
import kotlinx.coroutines.reactor.awaitSingle
import org.neo4j.driver.exceptions.RetryableException
import org.springframework.data.neo4j.core.ReactiveNeo4jClient
import org.springframework.transaction.ReactiveTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.reactive.TransactionalOperator
import org.springframework.transaction.reactive.executeAndAwait
import org.springframework.transaction.support.DefaultTransactionDefinition

/**
 * Cypher and transactions for nodes that are not mapped by GraphGlue
 *
 * @param neo4jClient used to run statements
 * @param transactionManager used for [transaction]
 */
abstract class CypherDatabase(
    private val neo4jClient: ReactiveNeo4jClient, transactionManager: ReactiveTransactionManager
) {

    private val newTransaction = TransactionalOperator.create(
        transactionManager, DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_REQUIRES_NEW)
    )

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
}
