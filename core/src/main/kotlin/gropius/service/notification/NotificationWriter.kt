package gropius.service.notification

import gropius.model.notification.NotificationGraph.IMS_PROJECT
import gropius.model.notification.NotificationGraph.ISSUE
import gropius.model.notification.NotificationGraph.NOTIFICATION
import gropius.model.notification.NotificationKind
import gropius.model.notification.NotificationPlaceKind
import gropius.model.notification.NotificationReason
import org.springframework.stereotype.Component
import java.time.OffsetDateTime

/**
 * Writes entries into the inbox of users. Users who cannot read what it is about get none.
 *
 * @param database used to write
 * @param readRules used to check READ
 */
@Component
class NotificationWriter(private val database: NotificationDatabase, private val readRules: ReadRules) {

    /** When an entry about a problem that is still open becomes unread again */
    enum class Repeat { NEVER, DAILY, ALWAYS }

    /**
     * Something happened in an Issue
     *
     * @param issueId the Issue
     * @param recipients ids of GropiusUsers and why they are told
     * @param actorId the User who did it
     * @param commentId the Comment, if it is one
     */
    suspend fun issueEvent(
        issueId: String, kind: NotificationKind, recipients: Map<String, NotificationReason>, actorId: String?,
        commentId: String?
    ) {
        if (recipients.isEmpty()) return
        // always in the same order, so that two transactions do not wait for each other
        database.query(
            """
            UNWIND ${'$'}recipients AS r
            MATCH (i:Issue {id: ${'$'}issueId}) MATCH (u:GropiusUser {id: r.userId})
            WHERE ${readRules.canRead(NotificationPlaceKind.ISSUE, "i")}
            WITH i, r ORDER BY r.userId
            MERGE (n:$NOTIFICATION {key: r.userId + '|' + ${'$'}issueId})
            ON CREATE SET n.id = randomUUID(), n.userId = r.userId, n.createdAt = datetime(), n.state = 'READ', n.onIssue = true
            WITH n, i, r, n.state = 'UNREAD' AS unread
            SET n.count = CASE WHEN unread THEN n.count + 1 ELSE 1 END,
                n.reason = CASE WHEN unread AND n.rank <= r.rank THEN n.reason ELSE r.reason END,
                n.rank = CASE WHEN unread AND n.rank <= r.rank THEN n.rank ELSE r.rank END,
                n.commentId = CASE WHEN unread THEN coalesce(n.commentId, ${'$'}commentId) ELSE ${'$'}commentId END,
                n.kind = ${'$'}kind, n.actorId = ${'$'}actorId, n.state = 'UNREAD', n.updatedAt = datetime()
            MERGE (n)-[:$ISSUE]->(i)
            """,
            *readRules.parameters.toList().toTypedArray(),
            "issueId" to issueId, "kind" to kind.name, "actorId" to actorId, "commentId" to commentId,
            "recipients" to recipients.toParameter()
        )
    }

    /**
     * The sync has a problem
     *
     * @param imsProjectId the IMSProject with the problem
     * @param issueId the Issue with the problem, null if the entry is about the IMSProject
     * @param code code of the problem
     * @param recipients ids of GropiusUsers and why they are told
     * @param perIMS true for one entry for all IMSProjects of the IMS
     * @param repeat what happens if the user already has an entry about it
     * @param now the current time
     */
    suspend fun syncProblem(
        imsProjectId: String, issueId: String?, code: String, recipients: Map<String, NotificationReason>, perIMS: Boolean,
        repeat: Repeat, now: OffsetDateTime
    ) {
        if (recipients.isEmpty()) return
        val again = when (repeat) {
            Repeat.NEVER -> null
            Repeat.DAILY -> now.minusDays(1)
            Repeat.ALWAYS -> now
        }
        val issueRead = if (issueId == null) "true" else "i IS NOT NULL AND ${readRules.canRead(NotificationPlaceKind.ISSUE, "i")}"
        database.query(
            """
            UNWIND ${'$'}recipients AS r
            MATCH (p:IMSProject {id: ${'$'}projectId})<-[:PROJECT]-(ims:IMS) MATCH (u:GropiusUser {id: r.userId})
            OPTIONAL MATCH (i:Issue {id: ${'$'}issueId})
            WITH p, ims, u, r, i
            WHERE ${readRules.canRead(NotificationPlaceKind.IMS_PROJECT, "p")} AND $issueRead
            WITH p, i, r, r.userId + '|' + ${'$'}code + '|' +
                CASE WHEN i IS NOT NULL THEN i.id WHEN ${'$'}perIMS THEN ims.id ELSE p.id END AS key ORDER BY r.userId
            MERGE (n:$NOTIFICATION {key: key})
            ON CREATE SET n.id = randomUUID(), n.userId = r.userId, n.code = ${'$'}code, n.kind = 'SYNC_PROBLEM', n.count = 1,
                n.createdAt = ${'$'}now, n.onIssue = i IS NOT NULL
            WITH n, p, i, r, n.state IS NULL OR n.resolvedAt IS NOT NULL OR coalesce(n.updatedAt <= ${'$'}again, false) AS tell
            FOREACH (_ IN CASE WHEN tell THEN [1] ELSE [] END |
                SET n.state = 'UNREAD', n.reason = r.reason, n.rank = r.rank, n.updatedAt = ${'$'}now, n.resolvedAt = null)
            MERGE (n)-[:$IMS_PROJECT]->(p)
            FOREACH (issue IN CASE WHEN i IS NULL THEN [] ELSE [i] END | MERGE (n)-[:$ISSUE]->(issue))
            """,
            *readRules.parameters.toList().toTypedArray(),
            "projectId" to imsProjectId, "issueId" to issueId, "code" to code, "perIMS" to perIMS, "now" to now,
            "again" to again, "recipients" to recipients.toParameter()
        )
    }

    private fun Map<String, NotificationReason>.toParameter(): List<Map<String, Any>> =
        map { (userId, reason) -> mapOf("userId" to userId, "reason" to reason.name, "rank" to reason.ordinal) }
}
