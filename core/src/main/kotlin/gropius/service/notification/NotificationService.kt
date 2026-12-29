package gropius.service.notification

import gropius.authorization.GropiusAuthorizationContext
import gropius.dto.input.notification.MarkAllNotificationsReadInput
import gropius.dto.input.notification.MarkIssueNotificationsReadInput
import gropius.dto.input.notification.UpdateNotificationSettingInput
import gropius.dto.input.notification.UpdateNotificationsInput
import gropius.dto.input.notification.UserNotificationFilterInput
import gropius.dto.input.orElse
import gropius.model.notification.*
import gropius.model.notification.NotificationGraph.IMS_PROJECT
import gropius.model.notification.NotificationGraph.ISSUE
import gropius.model.notification.NotificationGraph.NOTIFICATION
import gropius.model.notification.NotificationGraph.SETTING
import gropius.model.sync.SyncGraph
import gropius.repository.user.UserRepository
import kotlinx.coroutines.reactor.awaitSingle
import org.springframework.stereotype.Service
import java.time.OffsetDateTime
import java.time.ZonedDateTime

/**
 * The inbox of a user, and what they want to be notified about. Everything only for the user of the authorization context,
 * also for admins. Entries and settings of nodes the user cannot read (any more) are left out.
 *
 * @param database used for all statements
 * @param readRules used to check READ
 * @param settingsReader used to read the settings for Components and Projects
 * @param userRepository used to load who caused an event
 */
@Service
class NotificationService(
    private val database: NotificationDatabase,
    private val readRules: ReadRules,
    private val settingsReader: TrackableSettingsReader,
    private val userRepository: UserRepository
) {

    // ------------------------------------------------------------------ inbox

    /**
     * A part of the inbox, latest first
     */
    suspend fun notifications(
        context: GropiusAuthorizationContext, filter: UserNotificationFilterInput?, first: Int, skip: Int
    ): UserNotificationPage {
        val states = filter?.states?.orElse(null) ?: DEFAULT_STATES
        val parameters = arrayOf(
            "states" to states.map { it.name },
            "reasons" to filter?.reasons?.orElse(null)?.map { it.name }?.takeIf { it.isNotEmpty() },
            "kinds" to filter?.kinds?.orElse(null)?.map { it.name }?.takeIf { it.isNotEmpty() },
            "search" to filter?.search?.orElse(null)?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        )
        val found = """
            MATCH (u:GropiusUser {id: ${'$'}userId}) MATCH (n:$NOTIFICATION {userId: ${'$'}userId})
            WHERE n.state IN ${'$'}states AND (${'$'}reasons IS NULL OR n.reason IN ${'$'}reasons)
                AND (${'$'}kinds IS NULL OR n.kind IN ${'$'}kinds)
                AND (${'$'}search IS NULL OR EXISTS { MATCH (n)-[:$ISSUE]->(i:Issue) WHERE toLower(i.title) CONTAINS ${'$'}search }
                    OR EXISTS { $PROJECTS WHERE toLower(p.name) CONTAINS ${'$'}search AND $canReadProject })
                AND $visible
        """
        val total = query(context, "$found RETURN count(n) AS count", *parameters).single()["count"] as Long
        val rows = query(
            context,
            """
            $found
            WITH u, n ORDER BY n.updatedAt DESC, n.id SKIP ${'$'}skip LIMIT ${'$'}first
            OPTIONAL MATCH (n)-[:$ISSUE]->(i:Issue)
            WITH u, n, i, COLLECT { $PROJECTS WHERE $canReadProject RETURN p } AS projects
            CALL (u, i) {
                OPTIONAL MATCH (i)<-[:ISSUE]-(t:Trackable) WHERE ${readRules.canReadTrackable("t")}
                RETURN t ORDER BY t.name, t.id LIMIT 1
            }
            RETURN n {.*} AS n, i { .id, .title,
                state: head([(i)-[:STATE]->(s) | s { .name, .isOpen }]), icon: head([(i)-[:TYPE]->(type) | type.iconPath]),
                trackable: ${place("t")} } AS issue,
                COLLECT { UNWIND projects AS p RETURN ${imsProject("p")} AS project ORDER BY p.name, p.id } AS projects,
                COUNT {
                    UNWIND projects AS p MATCH (s:${SyncGraph.NOTIFICATION} {projectId: p.id})
                    WHERE s.code = n.code AND s.acknowledgedAt IS NULL RETURN s
                } AS open
            ORDER BY n.updatedAt DESC, n.id
            """,
            *parameters, "skip" to skip.coerceAtLeast(0).toLong(), "first" to first.coerceIn(1, MAX_PAGE).toLong()
        )
        val actors = userRepository.findAllById(rows.mapNotNull { map(it["n"])["actorId"] as String? }.toSet())
            .collectList().awaitSingle().associateBy { it.rawId }
        return UserNotificationPage(rows.map { row ->
            val n = map(row["n"])
            val code = n["code"] as String?
            val projects = (row["projects"] as List<*>).map { toPlace(it)!! }
            UserNotification(
                id = n["id"] as String,
                kind = enumValueOf(n["kind"] as String),
                reason = enumValueOf(n["reason"] as String),
                state = enumValueOf(n["state"] as String),
                count = (n["count"] as Number).toInt(),
                createdAt = time(n["createdAt"])!!,
                updatedAt = time(n["updatedAt"])!!,
                actor = actors[n["actorId"]],
                issue = row["issue"]?.let { toIssue(map(it)) },
                commentId = n["commentId"] as String?,
                syncCode = code,
                imsProjects = projects,
                openProblems = (row["open"] as Number).toInt()
                    .takeIf { projects.isNotEmpty() && SyncProblem.facts.any { fact -> fact.name == code } },
                resolvedAt = time(n["resolvedAt"])
            )
        }, total.toInt())
    }

    /** Number of unread notifications, not more than [MAX_UNREAD]: it is asked for often, and READ is checked for each */
    suspend fun unreadCount(context: GropiusAuthorizationContext): Int = (query(
        context,
        """
        MATCH (u:GropiusUser {id: ${'$'}userId}) MATCH (n:$NOTIFICATION {userId: ${'$'}userId})
        WHERE n.state = 'UNREAD' AND $visible
        WITH n LIMIT $MAX_UNREAD
        RETURN count(n) AS count
        """
    ).single()["count"] as Long).toInt()

    /** Changes the state of notifications of the user */
    suspend fun update(context: GropiusAuthorizationContext, input: UpdateNotificationsInput): Int {
        input.validate()
        setState(context, "n.id IN ${'$'}ids", input.state, "ids" to input.ids)
        return unreadCount(context)
    }

    /** Marks all notifications of the user as read */
    suspend fun markAllRead(context: GropiusAuthorizationContext, input: MarkAllNotificationsReadInput): Int {
        input.validate()
        setState(context, "n.state = 'UNREAD' AND n.updatedAt <= ${'$'}until", NotificationState.READ, "until" to input.until)
        return unreadCount(context)
    }

    /** Marks all notifications about an Issue as read */
    suspend fun markIssueRead(context: GropiusAuthorizationContext, input: MarkIssueNotificationsReadInput): Int {
        input.validate()
        setState(
            context, "n.state = 'UNREAD' AND EXISTS { (n)-[:$ISSUE]->(:Issue {id: ${'$'}issue}) }", NotificationState.READ,
            "issue" to input.issue.value
        )
        return unreadCount(context)
    }

    private suspend fun setState(
        context: GropiusAuthorizationContext, condition: String, state: NotificationState, parameter: Pair<String, Any?>
    ) {
        database.query(
            "MATCH (n:$NOTIFICATION {userId: ${'$'}userId}) WHERE $condition SET n.state = ${'$'}state",
            "userId" to context.userId, "state" to state.name, parameter
        )
    }

    /** Condition that the user `u` can read the IMSProject `p` */
    private val canReadProject get() = canRead(NotificationPlaceKind.IMS_PROJECT, "p")

    /**
     * Condition that the user `u` can see their notification `n`: they can read what it is about. The owner of the account
     * the sync uses can also see that the account does not work any more, without the IMSProjects.
     */
    private val visible
        get() = """
            (NOT n.onIssue OR EXISTS { MATCH (n)-[:$ISSUE]->(i:Issue) WHERE ${canRead(NotificationPlaceKind.ISSUE, "i")} })
            AND (n.code IS NULL OR EXISTS { $PROJECTS WHERE $canReadProject }
                OR (n.code = '${SyncProblem.AUTH_FAILED}' AND n.reason = '${NotificationReason.RESPONSIBLE}'
                    AND EXISTS { $PROJECTS<-[:PROJECT]-(ims:IMS) WHERE ${SyncProblem.ownsAccount("ims", "u")} }))
        """

    // ------------------------------------------------------------------ settings

    /**
     * What the user is notified about for a node
     *
     * @throws IllegalArgumentException if the node does not exist, cannot be read, or has no notifications
     */
    suspend fun setting(context: GropiusAuthorizationContext, target: String): NotificationSetting {
        val row = query(
            context,
            """
            MATCH (u:GropiusUser {id: ${'$'}userId}) MATCH (t:Node {id: ${'$'}target}) WHERE ${canReadTarget("t")}
            RETURN head([(u)-[s:$SETTING]->(t) | s {.*}]) AS own, ${targetPlace("t")} AS place, head(COLLECT {
                MATCH (t)<-[:PROJECT]-(ims:IMS)<-[s:$SETTING]-(u) WHERE t:IMSProject AND ${canRead(NotificationPlaceKind.IMS, "ims")}
                RETURN s { .*, id: ims.id }
            }) AS ofIMS
            """, "target" to target
        ).firstOrNull() ?: throw IllegalArgumentException("There are no notifications for $target, or it cannot be read")
        val place = toPlace(row["place"])!!
        val own = row["own"]?.let(::toSetting)
        val (used, sources) = when {
            own != null -> own to emptySet()
            place.kind == NotificationPlaceKind.ISSUE -> {
                val trackables = settingsReader.ofIssue(target, listOf(context.userId))[context.userId].orEmpty()
                val used = NotificationLevels.fromTrackables(trackables.map { it.used })
                used to trackables.filter { it.used.level == used.level }.flatMap { it.sources }.toSet()
            }

            place.kind == NotificationPlaceKind.COMPONENT ->
                settingsReader.ofTrackable(target, context.userId)?.let { it.used to it.sources }
                    ?: (LevelSetting.DEFAULT to emptySet())

            else -> row["ofIMS"]?.let { toSetting(it) to setOf(map(it)["id"] as String) } ?: (LevelSetting.DEFAULT to emptySet())
        }
        return NotificationSetting(place, own?.level, used.level, used.topics.sorted(), places(context, sources))
    }

    private suspend fun places(context: GropiusAuthorizationContext, ids: Set<String>): List<NotificationPlace> =
        if (ids.isEmpty()) emptyList() else query(
            context,
            """
            MATCH (u:GropiusUser {id: ${'$'}userId}) MATCH (t:Node) WHERE t.id IN ${'$'}ids AND ${canReadTarget("t")}
            RETURN ${place("t")} AS place ORDER BY toLower(t.name), t.id
            """, "ids" to ids.toList()
        ).map { toPlace(it["place"])!! }

    /** The own settings of the user, ordered by the name of the node */
    suspend fun settings(
        context: GropiusAuthorizationContext, search: String?, first: Int, skip: Int
    ): NotificationSettingPage {
        val found = """
            MATCH (u:GropiusUser {id: ${'$'}userId})-[s:$SETTING]->(t) WHERE ${canReadTarget("t")}
            WITH u, s, t, coalesce(t.title, t.name) AS name
            WHERE ${'$'}search IS NULL OR toLower(name) CONTAINS ${'$'}search
        """
        val parameter = "search" to search?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val total = query(context, "$found RETURN count(t) AS count", parameter).single()["count"] as Long
        val rows = query(
            context,
            """
            $found
            WITH u, s, t, name ORDER BY toLower(name), t.id SKIP ${'$'}skip LIMIT ${'$'}first
            RETURN s {.*} AS setting, ${targetPlace("t")} AS place ORDER BY toLower(name), t.id
            """, parameter, "skip" to skip.coerceAtLeast(0).toLong(), "first" to first.coerceIn(1, MAX_PAGE).toLong()
        )
        return NotificationSettingPage(rows.map { row ->
            val setting = toSetting(row["setting"])
            NotificationSetting(toPlace(row["place"])!!, setting.level, setting.level, setting.topics.sorted(), emptyList())
        }, total.toInt())
    }

    /**
     * Changes or removes the own setting for a node
     *
     * @return the setting that is used now
     */
    suspend fun updateSetting(
        context: GropiusAuthorizationContext, input: UpdateNotificationSettingInput
    ): NotificationSetting {
        input.validate()
        val target = input.target.value
        val kind = setting(context, target).target.kind
        val topics = input.topics.orElse(null).orEmpty().distinct()
        require(topics.all { it in topicsOf(kind) }) { "Possible topics are ${topicsOf(kind)}" }
        require(kind != NotificationPlaceKind.ISSUE || input.level in ISSUE_LEVELS) { "Possible levels are IGNORE and ALL" }
        if (input.level == null) {
            database.query(
                "MATCH (:GropiusUser {id: ${'$'}userId})-[s:$SETTING]->(:Node {id: ${'$'}target}) DELETE s",
                "userId" to context.userId, "target" to target
            )
        } else {
            database.query(
                """
                MATCH (u:GropiusUser {id: ${'$'}userId}) MATCH (t:Node {id: ${'$'}target})
                MERGE (u)-[s:$SETTING]->(t)
                SET s.level = ${'$'}level, s.topics = ${'$'}topics, s.updatedAt = datetime()
                """,
                "userId" to context.userId, "target" to target, "level" to input.level.name, "topics" to topics.map { it.name }
            )
        }
        return setting(context, target)
    }

    private fun topicsOf(kind: NotificationPlaceKind): Set<NotificationTopic> = when (kind) {
        NotificationPlaceKind.COMPONENT, NotificationPlaceKind.PROJECT -> setOf(
            NotificationTopic.NEW_ISSUES, NotificationTopic.COMMENTS, NotificationTopic.STATE_CHANGES
        )

        NotificationPlaceKind.IMS, NotificationPlaceKind.IMS_PROJECT -> setOf(
            NotificationTopic.SYNC_FAILURES, NotificationTopic.SYNC_ISSUES
        )

        NotificationPlaceKind.ISSUE -> emptySet()
    }

    // ------------------------------------------------------------------ Cypher

    /** Runs a statement with the parameters of the user and of the rules for READ */
    private suspend fun query(
        context: GropiusAuthorizationContext, cypher: String, vararg parameters: Pair<String, Any?>
    ): List<Map<String, Any?>> = database.query(
        cypher, *readRules.parameters.toList().toTypedArray(), "userId" to context.userId,
        "readAll" to !context.checkPermission, *parameters
    )

    private fun canRead(kind: NotificationPlaceKind, node: String): String =
        "(${'$'}readAll OR ${readRules.canRead(kind, node)})"

    /** Condition that a node can have a setting and that the user can read it */
    private fun canReadTarget(node: String): String =
        NotificationPlaceKind.entries.joinToString(" OR ", "(", ")") { "($node:${it.label} AND ${canRead(it, node)})" }

    /** A Component, Project or IMS as [NotificationPlace], null for null */
    private fun place(node: String): String = "$node { .id, .name, kind: ${kind(node)} }"

    private fun kind(node: String): String = NotificationPlaceKind.entries
        .joinToString(" ", "CASE ", " END") { "WHEN $node:${it.label} THEN '${it.name}'" }

    /** An IMSProject with where it can be opened */
    private fun imsProject(node: String): String = """
        $node { .id, .name, kind: 'IMS_PROJECT', parent: coalesce(
            head(COLLECT { MATCH ($node)<-[:PROJECT]-(ims:IMS) WHERE ${canRead(NotificationPlaceKind.IMS, "ims")} RETURN ${place("ims")} }),
            head(COLLECT { MATCH ($node)<-[:SYNCS_TO]-(st:Trackable) WHERE ${readRules.canReadTrackable("st")} RETURN ${place("st")} })
        ) }
    """

    /** Any node with a setting */
    private fun targetPlace(node: String): String = """
        CASE WHEN $node:IMSProject THEN ${imsProject(node)}
        WHEN $node:Issue THEN $node { .id, name: $node.title, kind: 'ISSUE', parent: head(COLLECT {
            MATCH ($node)<-[:ISSUE]-(it:Trackable) WHERE ${readRules.canReadTrackable("it")} RETURN ${place("it")} ORDER BY it.name, it.id LIMIT 1
        }) }
        ELSE ${place(node)} END
    """

    @Suppress("UNCHECKED_CAST")
    private fun map(value: Any?): Map<String, Any?> = value as Map<String, Any?>

    private fun toSetting(value: Any?): LevelSetting = map(value).let { LevelSetting.fromStored(it["level"], it["topics"]) }

    private fun toPlace(value: Any?): NotificationPlace? = value?.let(::map)?.let {
        NotificationPlace(it["id"] as String, enumValueOf(it["kind"] as String), it["name"] as String, toPlace(it["parent"]))
    }

    private fun toIssue(issue: Map<String, Any?>): NotificationIssue {
        val state = map(issue["state"])
        return NotificationIssue(
            issue["id"] as String, issue["title"] as String, state["isOpen"] as Boolean, state["name"] as String,
            issue["icon"] as String, toPlace(issue["trackable"])
        )
    }

    private fun time(value: Any?): OffsetDateTime? = when (value) {
        is OffsetDateTime -> value
        is ZonedDateTime -> value.toOffsetDateTime()
        else -> null
    }

    companion object {
        private const val MAX_PAGE = 100

        /** Highest number of unread notifications that is returned, it means "or more" */
        const val MAX_UNREAD = 100

        /** The IMSProjects `p` of the notification `n` */
        private const val PROJECTS = "MATCH (n)-[:$IMS_PROJECT]->(p:IMSProject)"
        private val DEFAULT_STATES = listOf(NotificationState.UNREAD, NotificationState.READ)
        private val ISSUE_LEVELS = setOf(null, NotificationLevel.IGNORE, NotificationLevel.ALL)
    }
}
