package gropius.service.notification

import gropius.model.notification.NotificationGraph.IMS_PROJECT
import gropius.model.notification.NotificationGraph.ISSUE
import gropius.model.notification.NotificationGraph.NOTIFICATION
import gropius.model.notification.NotificationGraph.SETTING
import gropius.model.notification.NotificationPlaceKind
import gropius.model.notification.NotificationReason
import gropius.model.sync.SyncGraph
import gropius.model.user.permission.NodePermission
import gropius.model.user.permission.TrackablePermission
import gropius.service.sync.SyncActionService
import gropius.service.sync.SyncReadService
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.time.OffsetDateTime
import java.time.ZonedDateTime

/**
 * Tells users about problems of the sync, and ends the entries of problems that are gone.
 *
 * Compares the current state with the entries instead of reacting to each SyncNotification: the sync resolves and raises
 * them again when it restarts, and many refused writes succeed a minute later. So only what is open for some time is told.
 *
 * @param database used to read the problems
 * @param readRules used to check READ
 * @param writer used to write the entries
 * @param syncReadService used to parse the status of the sync
 */
@Component
class SyncProblemNotifier(
    private val database: NotificationDatabase,
    private val readRules: ReadRules,
    private val writer: NotificationWriter,
    private val syncReadService: SyncReadService
) {

    private val logger = LoggerFactory.getLogger(SyncProblemNotifier::class.java)

    /**
     * Compares once. Must not run twice at the same time, see [NotificationJobs].
     *
     * @param now the current time, for tests
     */
    suspend fun run(now: OffsetDateTime = OffsetDateTime.now()) {
        val status = statusProblems(statuses(), now)
        step("ended problems") { endFacts(now) }
        step("the status") { endStatusProblems(status, now) }
        for (group in newFacts(now)) {
            step("${group.problem} of IMSProject ${group.projectId}") { tell(group, now) }
        }
        for ((project, problem) in status) {
            step("$problem of IMSProject $project") {
                writer.syncProblem(
                    project, null, problem.name, ONCE, recipients(project, problem, emptySet()), problem.perIMS, false, now
                )
            }
        }
        step("failed actions") { tellFailedActions(now) }
    }

    /** An error must not stop the other steps, all is tried again in the next run */
    private suspend fun step(name: String, block: suspend () -> Unit) {
        try {
            database.transaction(block)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Could not write notifications about {}", name, e)
        }
    }

    // ------------------------------------------------------------------ SyncNotifications

    /**
     * SyncNotifications with one code in an IMSProject, of which some were not told yet
     *
     * @param today how many of the last day are open
     */
    private class FactGroup(val projectId: String, val problem: SyncProblem, val today: Int)

    /** New SyncNotifications about an Issue, or about the IMSProject if [issueId] is null; [at] is when the last was created */
    private class NewFact(val issueId: String?, val at: OffsetDateTime)

    private fun period(now: OffsetDateTime) = arrayOf(
        "oldest" to now.minusDays(IssueNotifier.MAX_AGE_DAYS), "newest" to now.minusMinutes(MIN_AGE_MINUTES), "today" to now.minusDays(1)
    )

    private suspend fun newFacts(now: OffsetDateTime): List<FactGroup> = database.query(
        """
        MATCH (s:${SyncGraph.NOTIFICATION})
        WHERE s.createdAt >= ${'$'}oldest AND s.createdAt <= ${'$'}newest AND s.code IN ${'$'}codes AND s.acknowledgedAt IS NULL
        WITH s.projectId AS projectId, s.code AS code, count(CASE WHEN s.createdAt >= ${'$'}today THEN 1 END) AS today,
            count(CASE WHEN s.toldAt IS NULL THEN 1 END) AS new
        WHERE new > 0
        RETURN projectId, code, today
        """, "codes" to SyncProblem.facts.map { it.name }, *period(now)
    ).map { FactGroup(it["projectId"] as String, SyncProblem.valueOf(it["code"] as String), (it["today"] as Number).toInt()) }

    private suspend fun tell(group: FactGroup, now: OffsetDateTime) {
        val problem = group.problem
        val parameters = arrayOf("projectId" to group.projectId, "code" to problem.name, *period(now))
        val new = """
            MATCH (s:${SyncGraph.NOTIFICATION} {projectId: ${'$'}projectId, code: ${'$'}code})
            WHERE s.createdAt >= ${'$'}oldest AND s.createdAt <= ${'$'}newest AND s.acknowledgedAt IS NULL AND s.toldAt IS NULL
        """
        val facts = database.query("$new RETURN s.issueId AS issue, max(s.createdAt) AS at", *parameters)
            .map { NewFact(it["issue"] as String?, time(it["at"])) }
        if (facts.isEmpty()) return
        var later = false
        if (problem.audience != IssueAudience.NONE && group.today <= MAX_SINGLE_ISSUES) {
            for (fact in facts) {
                val issue = fact.issueId?.takeIf { fact.at >= now.minusDays(1) } ?: continue
                val recipients = concerned(issue, problem.audience, fact.at) - muted(issue) - ignoring(group.projectId)
                later = writer.syncProblem(group.projectId, issue, problem.name, fact.at, recipients, false, false, now) || later
            }
        }
        val recipients = recipients(group.projectId, problem, toldPerIssue(problem, facts))
        later = writer.syncProblem(
            group.projectId, null, problem.name, facts.maxOf { it.at }, recipients, problem.perIMS, false, now
        ) || later
        // if somebody has to be told later, the next run looks at them again
        if (!later) database.query("$new SET s.toldAt = ${'$'}now", *parameters, "now" to now)
    }

    /** Users with an entry for each of the Issues, they do not need another one for the IMSProject */
    private suspend fun toldPerIssue(problem: SyncProblem, facts: List<NewFact>): Set<String> {
        if (problem.audience == IssueAudience.NONE || facts.any { it.issueId == null }) return emptySet()
        return database.query(
            """
            UNWIND ${'$'}issues AS issue
            MATCH (:Issue {id: issue})<-[:$ISSUE]-(n:$NOTIFICATION {code: ${'$'}code}) WHERE n.resolvedAt IS NULL
            WITH n.userId AS user, count(DISTINCT issue) AS issues WHERE issues = size(${'$'}issues)
            RETURN user
            """, "issues" to facts.map { it.issueId }, "code" to problem.name
        ).map { it["user"] as String }.toSet()
    }

    /** The GropiusUsers a problem of an Issue concerns */
    private suspend fun concerned(
        issueId: String, audience: IssueAudience, at: OffsetDateTime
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
                WHERE coalesce(t.provenanceKind, 'LOCAL') = 'LOCAL' AND t.lastModifiedAt >= ${'$'}since AND t.lastModifiedAt <= ${'$'}at
                RETURN u.id AS id ORDER BY t.lastModifiedAt DESC LIMIT 1
                """, "id" to issueId, "at" to at, "since" to at.minusDays(IssueNotifier.MAX_AGE_DAYS)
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
            WHERE ${SyncProblem.ownsAccount("ims", "u")}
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

    /**
     * The settings for an IMSProject by user, those of its IMS if there is none for itself. What a user cannot read (any
     * more) does not count.
     */
    private suspend fun settings(projectId: String): Map<String, LevelSetting> = database.query(
        """
        MATCH (p:IMSProject {id: ${'$'}id})
        CALL (p) {
            MATCH (p)<-[s:$SETTING]-(u:GropiusUser) WHERE ${readRules.canRead(NotificationPlaceKind.IMS_PROJECT, "p")}
            RETURN u, s, 1 AS distance
            UNION
            MATCH (p)<-[:PROJECT]-(ims:IMS)<-[s:$SETTING]-(u:GropiusUser)
            WHERE ${readRules.canRead(NotificationPlaceKind.IMS, "ims")}
            RETURN u, s, 0 AS distance
        }
        RETURN u.id AS id, s.level AS level, s.topics AS topics ORDER BY distance
        """, *readRules.parameters.toList().toTypedArray(), "id" to projectId
    ).associate { it["id"] as String to LevelSetting.fromStored(it["level"], it["topics"]) }

    // ------------------------------------------------------------------ status of the sync

    /**
     * What the sync reported last about an IMSProject
     *
     * @param service the type of the IMS, there is one sync service for each
     */
    class ProjectStatus(val projectId: String, val service: String, val status: SyncReadService.ReportedStatus)

    private suspend fun statuses(): List<ProjectStatus> = database.query(
        """
        MATCH (s:${SyncGraph.STATE} {name: ${'$'}name})
        MATCH (p:IMSProject {id: s.projectId})<-[:PROJECT]-(:IMS)<-[:USED_IN]-(t:IMSTemplate) WHERE (p)<-[:SYNCS_TO]-(:Trackable)
        RETURN p.id AS id, s.value AS value,
            coalesce(head([(r:${SyncGraph.IMS_TYPE})-[:${SyncGraph.IMS_TYPE_TEMPLATE}]->(t) | r.imsType]), t.id) AS service
        """, "name" to SyncReadService.STATUS_KEY
    ).map { ProjectStatus(it["id"] as String, it["service"] as String, syncReadService.parseStatus(it["value"] as String?)) }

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
                project, null, SyncProblem.ACTION_FAILED, now, mapOf(user to NotificationReason.REQUESTED), false, true, now
            )
        }
    }

    private fun time(value: Any?): OffsetDateTime = (value as? ZonedDateTime)?.toOffsetDateTime() ?: value as OffsetDateTime

    companion object {
        /** Younger SyncNotifications are not told yet: the next cycle may solve them */
        const val MIN_AGE_MINUTES = 5L

        /** With more problems of one kind in an IMSProject in a day, single users are not told about their Issues */
        const val MAX_SINGLE_ISSUES = 20

        private const val FAILING_AFTER_HOURS = 1L
        private const val RATE_LIMITED_AFTER_HOURS = 24L
        private const val STALE_AFTER_HOURS = 2L

        /** A single IMSProject can wait long for its turn, for example during the first import of others */
        private const val SKIPPED_AFTER_HOURS = 24L

        /** Without any success so far there is no time to compare with. A cycle takes about a minute. */
        private const val FAILING_AFTER_CYCLES = 60

        /** What the errors of failures with a SyncNotification of their own start with, as in gropius-sync */
        private val OTHER_PROBLEMS = listOf("auth:") + listOf(
            SyncProblem.CONFIG_INVALID, SyncProblem.MAPPING_INVALID, SyncProblem.PROJECT_MOVED,
            SyncProblem.PROJECT_IDENTITY_CHANGED, SyncProblem.INCOMING_CURSOR_REJECTED
        ).map { it.name }
        private const val RATE_LIMITED = "rate limited:"

        /** Status problems have no time: who was told about one is not told again until it was solved */
        private val ONCE = OffsetDateTime.parse("2000-01-01T00:00:00Z")

        /** The IMSProjects with a problem, by their id */
        fun statusProblems(statuses: List<ProjectStatus>, now: OffsetDateTime): List<Pair<String, SyncProblem>> {
            fun ProjectStatus.hadCycle(hours: Long) = status.lastCycleAt?.let { it >= now.minusHours(hours) }
            val running = statuses.filter { it.hadCycle(STALE_AFTER_HOURS) == true }.map { it.service }.toSet()
            return statuses.filter { it.status.lastCycleAt != null }.mapNotNull {
                val problem = when {
                    it.service !in running -> SyncProblem.SYNC_STALE
                    isFailing(it.status, now) || it.hadCycle(SKIPPED_AFTER_HOURS) == false -> SyncProblem.SYNC_FAILING
                    else -> return@mapNotNull null
                }
                it.projectId to problem
            }
        }

        private fun isFailing(status: SyncReadService.ReportedStatus, now: OffsetDateTime): Boolean {
            val error = status.lastError.orEmpty()
            if (status.consecutiveFailures == 0 || OTHER_PROBLEMS.any { error.startsWith(it) }) return false
            val hours = if (error.startsWith(RATE_LIMITED)) RATE_LIMITED_AFTER_HOURS else FAILING_AFTER_HOURS
            return status.lastSuccessAt?.let { it < now.minusHours(hours) }
                ?: (status.consecutiveFailures >= FAILING_AFTER_CYCLES * hours)
        }
    }
}
