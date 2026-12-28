package gropius.service.notification

import gropius.model.notification.NotificationGraph.SETTING
import gropius.model.notification.NotificationGraph.SYNC_START
import gropius.model.notification.NotificationKind
import gropius.model.notification.NotificationReason
import gropius.model.notification.NotificationTopic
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
 */
@Component
class IssueNotifier(private val database: NotificationDatabase, private val writer: NotificationWriter) {

    private val logger = LoggerFactory.getLogger(IssueNotifier::class.java)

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
            database.transaction {
                for (event in events) {
                    if (isRecent(event)) write(event)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Could not write notifications for Issue {}", events.first().issueId, e)
        }
    }

    /**
     * False for the history a tracker brings: changes from before the IMSProject was synced for the first time, and
     * changes that are too old to be news
     */
    private suspend fun isRecent(event: IssueEvent): Boolean {
        if (event.imsProjectId == null) return true
        val start = database.query(
            """
            MERGE (s:$SYNC_START {projectId: ${'$'}projectId}) ON CREATE SET s.at = datetime()
            RETURN ${'$'}at >= s.at AS after
            """, "projectId" to event.imsProjectId, "at" to event.at
        ).single()
        return start["after"] as Boolean && event.at >= OffsetDateTime.now().minusDays(MAX_AGE_DAYS)
    }

    private suspend fun write(event: IssueEvent) {
        val actor = gropiusUser(event.actorId)
        val personal = personalReasons(event)
        val settings = settings(event.issueId)
        val topic = when (event.kind) {
            NotificationKind.NEW_ISSUE -> NotificationTopic.NEW_ISSUES
            NotificationKind.COMMENT -> NotificationTopic.COMMENTS
            NotificationKind.STATE_CHANGE -> NotificationTopic.STATE_CHANGES
            else -> null
        }
        val recipients = (personal.keys + settings.users - setOfNotNull(actor)).filter { user ->
            settings.admits(user, topic, user in personal, event.trackableId)
        }.associateWith { personal[it] ?: NotificationReason.WATCHING }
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
            val names = Mentions.find(text) - Mentions.find(event.oldText.orEmpty())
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

    /** In texts from a tracker the names are the ones of the tracker */
    private suspend fun mentioned(names: Set<String>, imsProjectId: String?): List<String> = when {
        names.isEmpty() -> emptyList()
        imsProjectId == null -> database.query(
            "MATCH (u:GropiusUser) WHERE u.username IN ${'$'}names RETURN u.id AS id", "names" to names.toList()
        )

        else -> database.query(
            """
            MATCH (:IMSProject {id: ${'$'}projectId})<-[:PROJECT]-(:IMS)-[:USER]->(x:IMSUser)-[:GROPIUS_USER]->(u:GropiusUser)
            WHERE x.username IN ${'$'}names
            RETURN DISTINCT u.id AS id
            """, "names" to names.toList(), "projectId" to imsProjectId
        )
    }.map { it["id"] as String }

    /** All settings that can count for an Issue */
    private suspend fun settings(issueId: String): IssueSettings {
        val rows = database.query(
            """
            MATCH (i:Issue {id: ${'$'}id})
            CALL (i) {
                MATCH (i)<-[s:$SETTING]-(u:GropiusUser) RETURN 'ISSUE' AS place, i.id AS id, u, s
                UNION MATCH (i)<-[:ISSUE]-(t:Trackable) OPTIONAL MATCH (t)<-[s:$SETTING]-(u:GropiusUser)
                RETURN 'TRACKABLE' AS place, t.id AS id, u, s
                UNION MATCH (i)<-[:ISSUE]-(c:Component)-[:VERSION]->(:ComponentVersion)<-[:COMPONENT]-(:Project)<-[s:$SETTING]-(u:GropiusUser)
                RETURN 'PROJECT' AS place, c.id AS id, u, s
            }
            RETURN place, id, u.id AS user, s.level AS level, s.topics AS topics
            """, "id" to issueId
        )
        val stored = rows.filter { it["user"] != null }.map {
            StoredSetting(
                it["place"] as String, it["id"] as String, it["user"] as String,
                LevelSetting.fromStored(it["level"], it["topics"])
            )
        }
        return IssueSettings(rows.filter { it["place"] == "TRACKABLE" }.map { it["id"] as String }.toSet(), stored)
    }

    /** A setting of [user], [placeId] is the Component for the setting of a Project that is passed on to it */
    private class StoredSetting(val place: String, val placeId: String, val user: String, val setting: LevelSetting)

    private class IssueSettings(private val trackables: Set<String>, settings: List<StoredSetting>) {
        private val byUser = settings.groupBy { it.user }

        /** Everybody with a setting */
        val users: Set<String> get() = byUser.keys

        fun admits(user: String, topic: NotificationTopic?, personal: Boolean, onlyTrackable: String?): Boolean {
            val own = byUser[user].orEmpty()
            val issue = own.firstOrNull { it.place == "ISSUE" }?.setting
            if (onlyTrackable != null && issue != null) return false
            val effective = trackables.filter { onlyTrackable == null || it == onlyTrackable }.map { trackable ->
                own.firstOrNull { it.place == "TRACKABLE" && it.placeId == trackable }?.setting
                    ?: NotificationLevels.fromProjects(own.filter { it.place == "PROJECT" && it.placeId == trackable }.map { it.setting })
            }
            return NotificationLevels.admits(issue, effective, topic, personal)
        }
    }

    companion object {
        /** Older changes from a tracker are no news, for example after a long outage */
        const val MAX_AGE_DAYS = 7L

        /** Id of the GropiusUser of the User x */
        internal const val GROPIUS_USER =
            "CASE WHEN x:GropiusUser THEN x.id ELSE head([(x)-[:GROPIUS_USER]->(linked:GropiusUser) | linked.id]) END"
    }
}
