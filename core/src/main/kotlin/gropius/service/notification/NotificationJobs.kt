package gropius.service.notification

import gropius.model.notification.NotificationGraph.IMS_PROJECT
import gropius.model.notification.NotificationGraph.ISSUE
import gropius.model.notification.NotificationGraph.JOB
import gropius.model.notification.NotificationGraph.NOTIFICATION
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.OffsetDateTime

/**
 * What has to be done from time to time. Several instances can ask for it: a job only runs if it was not run by another
 * one shortly before.
 *
 * @param database used to remember when a job ran, and to remove old entries
 * @param syncProblemNotifier tells users about problems of the sync
 */
@Component
class NotificationJobs(
    private val database: NotificationDatabase, private val syncProblemNotifier: SyncProblemNotifier
) {

    /** Tells users about problems of the sync, at most once per [interval] */
    suspend fun checkSync(interval: Duration) {
        if (claim("sync", interval)) syncProblemNotifier.run()
    }

    /** Removes old entries, at most once per [interval] */
    suspend fun cleanUp(interval: Duration) {
        if (claim("cleanup", interval)) removeOld()
    }

    private suspend fun claim(key: String, interval: Duration): Boolean = database.transaction {
        // the write takes the lock before the time is read
        database.query(
            """
            MERGE (j:$JOB {key: ${'$'}key}) SET j.lock = true REMOVE j.lock
            WITH j WHERE j.runAt IS NULL OR j.runAt < ${'$'}before
            SET j.runAt = ${'$'}now
            RETURN j.key AS key
            """,
            "key" to key, "now" to OffsetDateTime.now(),
            // a bit less, as the time between two runs of one instance is not exact
            "before" to OffsetDateTime.now().minus(interval.multipliedBy(9).dividedBy(10))
        ).isNotEmpty()
    }

    /**
     * Removes entries that are too old, that are too many for one user, or whose Issue or IMSProject was deleted
     *
     * @param now the current time, for tests
     * @param maxPerUser how many entries a user can have, for tests
     */
    suspend fun removeOld(now: OffsetDateTime = OffsetDateTime.now(), maxPerUser: Int = MAX_PER_USER) {
        database.transaction {
            database.query(
                """
                MATCH (n:$NOTIFICATION)
                WHERE (n.state = 'DONE' AND n.updatedAt < ${'$'}done) OR (n.state = 'READ' AND n.updatedAt < ${'$'}read)
                    OR n.updatedAt < ${'$'}unread
                    OR (n.onIssue AND NOT EXISTS { (n)-[:$ISSUE]->() })
                    OR (n.code IS NOT NULL AND NOT EXISTS { (n)-[:$IMS_PROJECT]->() })
                DETACH DELETE n
                """,
                "done" to now.minusDays(DONE_DAYS), "read" to now.minusDays(READ_DAYS), "unread" to now.minusDays(UNREAD_DAYS)
            )
        }
        database.transaction {
            database.query(
                """
                MATCH (n:$NOTIFICATION) WITH n.userId AS user, count(n) AS entries WHERE entries > ${'$'}max
                CALL (user) {
                    MATCH (n:$NOTIFICATION {userId: user}) WITH n ORDER BY n.updatedAt DESC SKIP ${'$'}max
                    DETACH DELETE n
                }
                """, "max" to maxPerUser.toLong()
            )
        }
    }

    companion object {
        private const val DONE_DAYS = 30L
        private const val READ_DAYS = 90L
        private const val UNREAD_DAYS = 180L
        private const val MAX_PER_USER = 1000
    }
}
