package gropius.service.notification

import gropius.model.notification.NotificationGraph.IMS_PROJECT
import gropius.model.notification.NotificationGraph.ISSUE
import gropius.model.notification.NotificationGraph.NOTIFICATION
import gropius.model.notification.NotificationGraph.SETTING
import gropius.model.notification.NotificationReason
import gropius.model.sync.SyncGraph
import gropius.model.user.permission.NodePermission
import gropius.model.user.permission.TrackablePermission
import gropius.service.notification.NotificationWriter.Repeat
import gropius.service.sync.SyncActionService
import gropius.service.sync.SyncReadService
import org.springframework.stereotype.Component
import java.time.OffsetDateTime

/**
 * Tells users about problems of the sync, and ends the entries of problems that are gone.
 *
 * Compares the current state with the entries instead of reacting to each SyncNotification: the sync resolves and raises
 * them again when it restarts, and many refused writes succeed a minute later. So only what is open for some time is told.
 *
 * @param database used to read the problems
 * @param writer used to write the entries
 * @param syncReadService used to parse the status of the sync
 */
@Component
class SyncProblemNotifier(
    private val database: NotificationDatabase,
    private val writer: NotificationWriter,
    private val syncReadService: SyncReadService
) {

    /**
     * Compares once. Must not run twice at the same time, see [NotificationJobs].
     *
     * @param now the current time, for tests
     */
    suspend fun run(now: OffsetDateTime = OffsetDateTime.now()) {
        val status = statusProblems(now)
        database.transaction { endFacts(now) }
        database.transaction { endStatusProblems(status, now) }
        for (group in newFacts(now)) {
            database.transaction { tell(group, now) }
        }
        for ((project, problem) in status) {
            database.transaction {
                writer.syncProblem(
                    project, null, problem.name, recipients(project, problem, emptySet()), problem.perIMS, Repeat.NEVER, now
                )
            }
        }
        database.transaction { tellFailedActions(now) }
    }

    // ------------------------------------------------------------------ SyncNotifications

    /** SyncNotifications with one code in an IMSProject nobody was told about */
    private class FactGroup(val projectId: String, val problem: SyncProblem, val open: Int)

    private suspend fun newFacts(now: OffsetDateTime): List<FactGroup> = database.query(
        """
        MATCH (s:${SyncGraph.NOTIFICATION}) WHERE s.code IN ${'$'}codes AND s.acknowledgedAt IS NULL
        WITH s.projectId AS projectId, s.code AS code, count(s) AS open,
            count(CASE WHEN s.toldAt IS NULL AND s.createdAt <= ${'$'}until THEN 1 END) AS new
        WHERE new > 0
        RETURN projectId, code, open
        """, "codes" to SyncProblem.facts.map { it.name }, "until" to now.minusMinutes(MIN_AGE_MINUTES)
    ).map { FactGroup(it["projectId"] as String, SyncProblem.valueOf(it["code"] as String), (it["open"] as Number).toInt()) }

    private suspend fun tell(group: FactGroup, now: OffsetDateTime) {
        val problem = group.problem
        val issues = database.query(
            """
            MATCH (s:${SyncGraph.NOTIFICATION} {projectId: ${'$'}projectId, code: ${'$'}code})
            WHERE s.acknowledgedAt IS NULL AND s.toldAt IS NULL AND s.createdAt <= ${'$'}until
            SET s.toldAt = ${'$'}now
            WITH s WHERE s.issueId IS NOT NULL AND s.createdAt >= ${'$'}since
            RETURN DISTINCT s.issueId AS id
            """,
            "projectId" to group.projectId, "code" to problem.name, "now" to now,
            "until" to now.minusMinutes(MIN_AGE_MINUTES), "since" to now.minusDays(1)
        ).map { it["id"] as String }
        val concerned = if (problem.audience == IssueAudience.NONE || group.open > MAX_SINGLE_ISSUES) {
            emptyList()
        } else {
            issues.map { it to concerned(it, problem.audience, now) }
        }
        for ((issue, users) in concerned) {
            val recipients = users - muted(issue) - ignoring(group.projectId)
            writer.syncProblem(group.projectId, issue, problem.name, recipients, false, Repeat.DAILY, now)
        }
        // who has an entry for each of the Issues does not need another one
        val told = concerned.map { it.second.keys }.reduceOrNull { a, b -> a intersect b }.orEmpty()
        writer.syncProblem(
            group.projectId, null, problem.name, recipients(group.projectId, problem, told), problem.perIMS, Repeat.DAILY, now
        )
    }

    /** The GropiusUsers a problem of an Issue concerns */
    private suspend fun concerned(
        issueId: String, audience: IssueAudience, now: OffsetDateTime
    ): Map<String, NotificationReason> {
        val rows = if (audience == IssueAudience.PARTICIPANTS) {
            database.query(
                """
                MATCH (:Issue {id: ${'$'}id})-[:PARTICIPANT]->(x:User)
                WITH ${IssueNotifier.GROPIUS_USER} AS id WHERE id IS NOT NULL
                RETURN DISTINCT id
                """, "id" to issueId
            )
        } else {
            val type = if (audience == IssueAudience.LAST_STATE_CHANGE) "StateChangedEvent" else "TimelineItem"
            database.query(
                """
                MATCH (:Issue {id: ${'$'}id})-[:TIMELINE]->(t:$type)-[:LAST_MODIFIED_BY]->(u:GropiusUser)
                WHERE coalesce(t.provenanceKind, 'LOCAL') = 'LOCAL' AND t.lastModifiedAt >= ${'$'}since
                RETURN u.id AS id ORDER BY t.lastModifiedAt DESC LIMIT 1
                """, "id" to issueId, "since" to now.minusDays(IssueNotifier.MAX_AGE_DAYS)
            )
        }
        return rows.associate { it["id"] as String to NotificationReason.PARTICIPATING }
    }

    /** Users who do not want to know anything about the Issue */
    private suspend fun muted(issueId: String): Set<String> = database.query(
        "MATCH (:Issue {id: ${'$'}id})<-[:$SETTING {level: 'IGNORE'}]-(u:GropiusUser) RETURN u.id AS id", "id" to issueId
    ).map { it["id"] as String }.toSet()

    /** Users who do not want to know anything about the IMSProject */
    private suspend fun ignoring(projectId: String): Set<String> =
        settings(projectId).filterValues { !it.admits(null, true) }.keys

    // ------------------------------------------------------------------ who is told

    /**
     * Who is told about a problem of an IMSProject: users who manage it, the owner of the account if that is the problem,
     * and users who watch it
     */
    private suspend fun recipients(
        projectId: String, problem: SyncProblem, except: Set<String>
    ): Map<String, NotificationReason> {
        val responsible = database.query(
            """
            MATCH (p:IMSProject {id: ${'$'}id})<-[:SYNCS_TO]-(:Trackable)<-[:NODE]-(permission)<-[:PERMISSION]-(u:GropiusUser)
            WHERE any(entry IN permission.entries WHERE entry IN ${'$'}entries)
            RETURN DISTINCT u.id AS id
            UNION
            MATCH (p:IMSProject {id: ${'$'}id})<-[:PROJECT]-(ims:IMS) WHERE ${'$'}owner
            MATCH (ims)-[:USER]->(x:IMSUser)-[:GROPIUS_USER]->(u:GropiusUser)
            WHERE ims.`templatedFields.sync-user` = '"' + x.id + '"'
            RETURN DISTINCT u.id AS id
            """,
            "id" to projectId, "entries" to listOf(NodePermission.ADMIN, TrackablePermission.MANAGE_IMS),
            "owner" to (problem == SyncProblem.AUTH_FAILED)
        ).map { it["id"] as String }.toSet()
        val settings = settings(projectId)
        return (responsible + settings.keys - except).filter {
            (settings[it] ?: LevelSetting.DEFAULT).admits(problem.topic, it in responsible)
        }.associateWith { if (it in responsible) NotificationReason.RESPONSIBLE else NotificationReason.WATCHING }
    }

    /** The settings for an IMSProject by user, those of its IMS if there is none for itself */
    private suspend fun settings(projectId: String): Map<String, LevelSetting> = database.query(
        """
        MATCH (p:IMSProject {id: ${'$'}id})
        CALL (p) {
            MATCH (p)<-[s:$SETTING]-(u:GropiusUser) RETURN u, s, 1 AS distance
            UNION MATCH (p)<-[:PROJECT]-(:IMS)<-[s:$SETTING]-(u:GropiusUser) RETURN u, s, 0 AS distance
        }
        RETURN u.id AS id, s.level AS level, s.topics AS topics ORDER BY distance
        """, "id" to projectId
    ).associate { it["id"] as String to LevelSetting.fromStored(it["level"], it["topics"]) }

    // ------------------------------------------------------------------ status of the sync

    /** IMSProjects that were not synced for some time */
    private suspend fun statusProblems(now: OffsetDateTime): List<Pair<String, SyncProblem>> = database.query(
        """
        MATCH (s:${SyncGraph.STATE} {name: ${'$'}name}) MATCH (p:IMSProject {id: s.projectId})
        RETURN p.id AS id, s.value AS value
        """, "name" to SyncReadService.STATUS_KEY
    ).mapNotNull { row ->
        statusProblem(syncReadService.parseStatus(row["value"] as String?), now)?.let { row["id"] as String to it }
    }

    /** Ends the entries of IMSProjects that work again */
    private suspend fun endStatusProblems(open: List<Pair<String, SyncProblem>>, now: OffsetDateTime) = end(
        "MATCH (n:$NOTIFICATION) WHERE n.code IN ${'$'}codes AND n.resolvedAt IS NULL",
        "n.code + '|' + p.id IN ${'$'}open", now,
        "codes" to SyncProblem.entries.filter { !it.isFact }.map { it.name },
        "open" to open.map { (project, problem) -> "${problem.name}|$project" }
    )

    /** Ends the entries of problems without an open SyncNotification */
    private suspend fun endFacts(now: OffsetDateTime) = end(
        "MATCH (n:$NOTIFICATION) WHERE n.code IN ${'$'}codes AND n.resolvedAt IS NULL",
        """
        EXISTS {
            MATCH (s:${SyncGraph.NOTIFICATION} {projectId: p.id, code: n.code})
            WHERE s.acknowledgedAt IS NULL AND (NOT n.onIssue OR EXISTS { (n)-[:$ISSUE]->(:Issue {id: s.issueId}) })
        }
        """, now, "codes" to SyncProblem.facts.map { it.name }
    )

    /**
     * Removes the IMSProjects without the problem from the entries. If none is left, the entry is done; it keeps its
     * IMSProjects, so that it can still be shown.
     */
    private suspend fun end(match: String, isOpen: String, now: OffsetDateTime, vararg parameters: Pair<String, Any?>) {
        database.query(
            """
            $match
            MATCH (n)-[r:$IMS_PROJECT]->(p:IMSProject)
            WITH n, r, $isOpen AS open
            WITH n, collect(CASE WHEN open THEN null ELSE r END) AS gone, count(CASE WHEN open THEN 1 END) AS left
            FOREACH (r IN CASE WHEN left > 0 THEN gone ELSE [] END | DELETE r)
            FOREACH (_ IN CASE WHEN left = 0 THEN [1] ELSE [] END | SET n.resolvedAt = ${'$'}now, n.state = 'DONE')
            """, "now" to now, *parameters
        )
    }

    // ------------------------------------------------------------------ actions

    private suspend fun tellFailedActions(now: OffsetDateTime) {
        val actions = database.query(
            """
            MATCH (a:${SyncActionService.LABEL}) WHERE a.state = 'FAILED' AND a.toldAt IS NULL AND a.completedAt >= ${'$'}since
            SET a.toldAt = ${'$'}now
            RETURN a.projectId AS project, a.requestedById AS user ORDER BY a.completedAt
            """, "since" to now.minusDays(1), "now" to now
        )
        for (action in actions) {
            val user = action["user"] as String? ?: continue
            val project = action["project"] as String
            if (user in ignoring(project)) continue
            writer.syncProblem(
                project, null, SyncProblem.ACTION_FAILED, mapOf(user to NotificationReason.REQUESTED), false, Repeat.ALWAYS, now
            )
        }
    }

    companion object {
        /** Younger SyncNotifications are not told yet: the next cycle may solve them */
        const val MIN_AGE_MINUTES = 5L

        /** With more open problems of one kind in an IMSProject, single users are not told about their Issues */
        const val MAX_SINGLE_ISSUES = 20

        private const val FAILING_AFTER_HOURS = 1L
        private const val RATE_LIMITED_AFTER_HOURS = 24L
        private const val STALE_AFTER_HOURS = 2L

        /** Without any success so far there is no time to compare with. A cycle takes about a minute. */
        private const val FAILING_AFTER_CYCLES = 60

        /** What the errors of failures with a SyncNotification of their own start with, as in gropius-sync */
        private val OTHER_PROBLEMS = listOf("auth:", "CONFIG_INVALID", "MAPPING_INVALID")
        private const val RATE_LIMITED = "rate limited:"

        /** The problem a status shows, null if there is none */
        fun statusProblem(status: SyncReadService.ReportedStatus, now: OffsetDateTime): SyncProblem? {
            val lastCycle = status.lastCycleAt ?: return null
            if (lastCycle < now.minusHours(STALE_AFTER_HOURS)) return SyncProblem.SYNC_STALE
            val error = status.lastError.orEmpty()
            if (status.consecutiveFailures == 0 || OTHER_PROBLEMS.any { error.startsWith(it) }) return null
            val hours = if (error.startsWith(RATE_LIMITED)) RATE_LIMITED_AFTER_HOURS else FAILING_AFTER_HOURS
            val failing = status.lastSuccessAt?.let { it < now.minusHours(hours) }
                ?: (status.consecutiveFailures >= FAILING_AFTER_CYCLES * hours)
            return if (failing) SyncProblem.SYNC_FAILING else null
        }
    }
}
