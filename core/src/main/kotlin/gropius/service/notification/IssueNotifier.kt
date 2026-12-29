package gropius.service.notification

import gropius.model.notification.NotificationGraph.SETTING
import gropius.model.notification.NotificationGraph.SYNC_START
import gropius.model.notification.NotificationKind
import gropius.model.notification.NotificationReason
import gropius.model.notification.NotificationTopic
import gropius.model.sync.SyncGraph
import gropius.service.sync.SyncReadService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.reactor.awaitSingleOrNull
import kotlinx.coroutines.reactor.mono
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.NoTransactionException
import org.springframework.transaction.reactive.TransactionSynchronization
import org.springframework.transaction.reactive.TransactionSynchronizationManager
import reactor.core.publisher.Mono
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.util.concurrent.ConcurrentHashMap

/**
 * Something that happened in an Issue
 *
 * @param issueId the Issue
 * @param kind what happened
 * @param actorId id of the User who did it, a GropiusUser or an IMSUser
 * @param at when it happened, only used with [imsProjectId]
 * @param commentId the new Comment, for [NotificationKind.COMMENT]
 * @param assigneeId id of the assigned User, for [NotificationKind.ASSIGNMENT]
 * @param text a new text, users mentioned in it are told
 * @param oldText the text before it was edited, users who were already mentioned in it are not told again
 * @param trackableId set if the Issue was added to this Trackable: only those who watch it are told
 * @param imsProjectId the IMSProject the change comes from, null if it was made in Gropius
 */
class IssueEvent(
    val issueId: String,
    val kind: NotificationKind,
    val actorId: String?,
    val at: OffsetDateTime = OffsetDateTime.now(),
    val commentId: String? = null,
    val assigneeId: String? = null,
    val text: String? = null,
    val oldText: String? = null,
    val trackableId: String? = null,
    val imsProjectId: String? = null
)

/**
 * Tells users about changes of Issues
 *
 * @param database used to find the users
 * @param writer used to write the entries
 * @param settingsReader used to read what users want to know
 * @param syncReadService used to parse the status of the sync
 */
@Component
class IssueNotifier(
    private val database: NotificationDatabase,
    private val writer: NotificationWriter,
    private val settingsReader: TrackableSettingsReader,
    private val syncReadService: SyncReadService
) {

    private val logger = LoggerFactory.getLogger(IssueNotifier::class.java)

    /** Since when changes from an IMSProject notify, by its id. This never changes. */
    private val syncStarts = ConcurrentHashMap<String, OffsetDateTime>()

    /**
     * Tells users about [events] after the current transaction was committed, in a transaction of its own.
     * An error is only logged: the change of the Issue must not depend on it.
     */
    suspend fun notify(events: List<IssueEvent>) {
        if (events.isEmpty()) return
        val manager = try {
            TransactionSynchronizationManager.forCurrentTransaction().awaitSingleOrNull()
        } catch (_: NoTransactionException) {
            null
        }
        if (manager != null && manager.isSynchronizationActive) {
            manager.registerSynchronization(object : TransactionSynchronization {
                override fun afterCommit(): Mono<Void> = mono { write(events) }.then()
            })
        } else {
            write(events)
        }
    }

    private suspend fun write(events: List<IssueEvent>) {
        try {
            val news = events.filter { it.imsProjectId == null || isNews(it, it.imsProjectId) }
            if (news.isEmpty()) return
            database.transaction {
                for (event in news) write(event)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Could not write notifications for Issue {}", events.first().issueId, e)
        }
    }

    /**
     * False for the history a tracker brings: changes from before the first import of the IMSProject, and changes that are
     * too old to be news
     */
    private suspend fun isNews(event: IssueEvent, imsProjectId: String): Boolean {
        // first, as it also has to be stored by the first import of old Issues
        val start = syncStarts[imsProjectId] ?: syncStart(imsProjectId).also { syncStarts[imsProjectId] = it }
        return event.at >= start && event.at >= OffsetDateTime.now().minusDays(MAX_AGE_DAYS)
    }

    /**
     * Since when changes from an IMSProject notify. Stored when it is needed for the first time: if the sync already
     * succeeded, what comes now is new, else the first import is running.
     */
    private suspend fun syncStart(imsProjectId: String): OffsetDateTime = database.transaction {
        val status = database.query(
            "MATCH (s:${SyncGraph.STATE} {key: ${'$'}key}) RETURN s.value AS value",
            "key" to "$imsProjectId|${SyncReadService.STATUS_KEY}"
        ).firstOrNull()?.get("value") as String?
        // a bit earlier, for changes made while the last cycle was running
        val lastSuccess = syncReadService.parseStatus(status).lastSuccessAt?.minusHours(1)
        val at = database.query(
            """
            MERGE (s:$SYNC_START {projectId: ${'$'}projectId})
            ON CREATE SET s.at = coalesce(${'$'}lastSuccess, datetime())
            RETURN s.at AS at
            """, "projectId" to imsProjectId, "lastSuccess" to lastSuccess
        ).single()["at"]
        (at as? ZonedDateTime)?.toOffsetDateTime() ?: at as OffsetDateTime
    }

    private suspend fun write(event: IssueEvent) {
        val actor = gropiusUser(event.actorId)
        val personal = personalReasons(event)
        val topic = when (event.kind) {
            NotificationKind.NEW_ISSUE -> NotificationTopic.NEW_ISSUES
            NotificationKind.COMMENT -> NotificationTopic.COMMENTS
            NotificationKind.STATE_CHANGE -> NotificationTopic.STATE_CHANGES
            else -> null
        }
        val ofIssue = issueSettings(event.issueId)
        val ofTrackables = settingsReader.ofIssue(event.issueId, personal.keys + ofIssue.keys)
        val recipients = ofTrackables.filter { (user, trackables) ->
            val own = ofIssue[user]
            val added = event.trackableId
            val setting = when {
                user == actor -> null
                added == null -> own ?: NotificationLevels.fromTrackables(trackables.map { it.used })
                // who already gets everything or nothing about the Issue does not need to know
                own != null -> null
                else -> trackables.firstOrNull { it.trackableId == added }?.used
            }
            setting?.admits(topic, user in personal) == true
        }.keys.associateWith { personal[it] ?: NotificationReason.WATCHING }
        writer.issueEvent(event.issueId, event.kind, recipients, event.actorId, event.commentId)
    }

    /** The GropiusUser of a User, null if an IMSUser is not linked */
    private suspend fun gropiusUser(id: String?): String? = id?.let {
        database.query("MATCH (x:User {id: ${'$'}id}) RETURN $GROPIUS_USER AS id", "id" to it).firstOrNull()?.get("id") as String?
    }

    /** The GropiusUsers the event concerns, with the strongest reason */
    private suspend fun personalReasons(event: IssueEvent): Map<String, NotificationReason> {
        val reasons = mutableListOf<Pair<String, NotificationReason>>()
        event.text?.let { text ->
            val fromTracker = event.imsProjectId != null
            val names = Mentions.find(text, fromTracker) - Mentions.find(event.oldText.orEmpty(), fromTracker)
            reasons += mentioned(names, event.imsProjectId).map { it to NotificationReason.MENTIONED }
        }
        gropiusUser(event.assigneeId)?.let { reasons += it to NotificationReason.ASSIGNED }
        if (event.kind == NotificationKind.COMMENT || event.kind == NotificationKind.STATE_CHANGE) {
            reasons += database.query(
                """
                MATCH (i:Issue {id: ${'$'}id})
                CALL (i) {
                    MATCH (i)-[:ASSIGNMENT]->()-[:USER]->(x:User) RETURN x, 'ASSIGNED' AS reason
                    UNION MATCH (i)-[:CREATED_BY]->(x:User) RETURN x, 'AUTHOR' AS reason
                    UNION MATCH (i)-[:PARTICIPANT]->(x:User) RETURN x, 'PARTICIPATING' AS reason
                }
                WITH $GROPIUS_USER AS id, reason WHERE id IS NOT NULL
                RETURN DISTINCT id, reason
                """, "id" to event.issueId
            ).map { it["id"] as String to NotificationReason.valueOf(it["reason"] as String) }
        }
        return reasons.groupBy({ it.first }, { it.second }).mapValues { it.value.min() }
    }

    /**
     * In texts from a tracker the names are the ones of the tracker, where upper and lower case are the same. Jira Cloud
     * has no names, the sync writes the id of the account.
     */
    private suspend fun mentioned(names: Set<String>, imsProjectId: String?): List<String> = when {
        names.isEmpty() -> emptyList()
        imsProjectId == null -> database.query(
            "MATCH (u:GropiusUser) WHERE u.username IN ${'$'}names RETURN u.id AS id", "names" to names.toList()
        )

        else -> database.query(
            """
            MATCH (:IMSProject {id: ${'$'}projectId})<-[:PROJECT]-(:IMS)-[:USER]->(x:IMSUser)-[:GROPIUS_USER]->(u:GropiusUser)
            WHERE toLower(x.username) IN ${'$'}names OR 'accountid:' + toLower(x.syncNativeId) IN ${'$'}names
            RETURN DISTINCT u.id AS id
            """, "names" to names.map { it.lowercase() }, "projectId" to imsProjectId
        )
    }.map { it["id"] as String }

    /** The settings for the Issue itself, by user */
    private suspend fun issueSettings(issueId: String): Map<String, LevelSetting> = database.query(
        """
        MATCH (:Issue {id: ${'$'}id})<-[s:$SETTING]-(u:GropiusUser)
        RETURN u.id AS user, s.level AS level, s.topics AS topics
        """, "id" to issueId
    ).associate { it["user"] as String to LevelSetting.fromStored(it["level"], it["topics"]) }

    companion object {
        /** Older changes from a tracker are no news, for example after a long outage */
        const val MAX_AGE_DAYS = 7L

        /** Id of the GropiusUser of the User x */
        internal const val GROPIUS_USER =
            "CASE WHEN x:GropiusUser THEN x.id ELSE head([(x)-[:GROPIUS_USER]->(linked:GropiusUser) | linked.id]) END"
    }
}
