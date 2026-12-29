package gropius.service.attachment

import gropius.model.attachment.AttachmentGraph
import gropius.service.common.CypherDatabase
import org.springframework.data.neo4j.core.ReactiveNeo4jClient
import org.springframework.stereotype.Component
import org.springframework.transaction.ReactiveTransactionManager

/**
 * Cypher and transactions for attachments
 */
@Component
class AttachmentDatabase(
    neo4jClient: ReactiveNeo4jClient, transactionManager: ReactiveTransactionManager
) : CypherDatabase(neo4jClient, transactionManager) {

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
