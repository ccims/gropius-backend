package gropius.service.notification

import gropius.model.notification.NotificationGraph.JOB
import gropius.model.notification.NotificationGraph.NOTIFICATION
import gropius.model.notification.NotificationGraph.SYNC_START
import gropius.model.sync.SyncGraph
import gropius.service.common.CypherDatabase
import org.slf4j.LoggerFactory
import org.springframework.data.neo4j.core.ReactiveNeo4jClient
import org.springframework.stereotype.Component
import org.springframework.transaction.ReactiveTransactionManager

/**
 * Cypher and transactions for notifications
 */
@Component
class NotificationDatabase(
    private val neo4jClient: ReactiveNeo4jClient, transactionManager: ReactiveTransactionManager
) : CypherDatabase(neo4jClient, transactionManager) {

    private val logger = LoggerFactory.getLogger(NotificationDatabase::class.java)

    /** Creates the constraints and indices. Idempotent, blocking; called on startup. */
    fun ensureSchema() {
        val statements = listOf(
            "CREATE CONSTRAINT user_notification_key IF NOT EXISTS FOR (n:$NOTIFICATION) REQUIRE n.key IS UNIQUE",
            "CREATE INDEX user_notification_user IF NOT EXISTS FOR (n:$NOTIFICATION) ON (n.userId)",
            "CREATE INDEX user_notification_code IF NOT EXISTS FOR (n:$NOTIFICATION) ON (n.code)",
            "CREATE CONSTRAINT notification_job_key IF NOT EXISTS FOR (j:$JOB) REQUIRE j.key IS UNIQUE",
            "CREATE CONSTRAINT notification_sync_start_key IF NOT EXISTS FOR (s:$SYNC_START) REQUIRE s.projectId IS UNIQUE",
            "CREATE INDEX sync_notification_project_code IF NOT EXISTS FOR (n:${SyncGraph.NOTIFICATION}) ON (n.projectId, n.code)",
            "CREATE INDEX sync_notification_created IF NOT EXISTS FOR (n:${SyncGraph.NOTIFICATION}) ON (n.createdAt)"
        )
        for (statement in statements) {
            try {
                neo4jClient.query(statement).run().block()
            } catch (e: Exception) {
                logger.warn("Could not execute notification schema statement '$statement': ${e.message}")
            }
        }
    }
}
