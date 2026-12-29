package gropius.notification

import gropius.attachment.ApiPublicTestBase
import gropius.model.architecture.*
import gropius.model.template.*
import gropius.model.template.style.ShapeType
import gropius.model.user.GropiusUser
import gropius.model.user.IMSUser
import gropius.model.user.permission.ComponentPermission
import gropius.model.user.permission.IMSPermission
import gropius.model.user.permission.ProjectPermission
import gropius.service.notification.NotificationJobs
import gropius.service.notification.SyncProblemNotifier
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.runBlocking
import org.springframework.beans.factory.annotation.Autowired
import tools.jackson.databind.JsonNode
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Helpers for the inbox, the settings and the problems of the sync
 */
abstract class NotificationTestBase : ApiPublicTestBase() {

    @Autowired
    lateinit var jobs: NotificationJobs

    @Autowired
    lateinit var syncProblemNotifier: SyncProblemNotifier

    fun cypher(statement: String, vararg parameters: Pair<String, Any?>): List<Map<String, Any?>> =
        runBlocking { database.query(statement, *parameters) }

    private fun id() = UUID.randomUUID().toString().take(8)

    fun name(user: User) =
        cypher("MATCH (u:GropiusUser {id: ${'$'}id}) RETURN u.username AS name", "id" to user.id).single()["name"] as String

    /** A user who can only read [projects] */
    fun reader(vararg projects: String): User = createUser().also { user -> projects.forEach { grant(it, user, "READ") } }

    /** Grants [entries] on a Component, Project or IMS, to all users if [user] is null */
    fun grantOn(node: String, user: User?, vararg entries: String): Unit = runBlocking {
        val list = entries.toMutableList()
        val permission = when (val target = nodeRepository.findById(node).awaitSingle()) {
            is Component -> ComponentPermission("perm", "", list, user == null).also { it.nodesWithPermission() += target }
            is Project -> ProjectPermission("perm", "", list, user == null).also { it.nodesWithPermission() += target }
            else -> IMSPermission("perm", "", list, user == null).also { it.nodesWithPermission() += target as IMS }
        }
        if (user != null) permission.users() += nodeRepository.findById(user.id).awaitSingle() as GropiusUser
        nodeRepository.save(permission).awaitSingle()
    }

    /** Takes all permissions */
    fun revoke(user: User) {
        cypher("MATCH (:GropiusUser {id: ${'$'}id})-[r:PERMISSION]->(:NodePermission) DELETE r", "id" to user.id)
    }

    /** A Component with a version that is part of [projects] */
    fun createComponent(vararg projects: String): String = runBlocking {
        val template = ComponentTemplate("Template ${id()}", "", mutableMapOf(), false, false, null, ShapeType.RECT)
        template.componentVersionTemplate().value = ComponentVersionTemplate("Version", "", mutableMapOf())
        val savedTemplate = nodeRepository.save(template).awaitSingle() as ComponentTemplate
        val component = Component("Component ${id()}", "", null, mutableMapOf())
        component.template().value = savedTemplate
        val saved = nodeRepository.save(component).awaitSingle() as Component
        val version = ComponentVersion("1", emptyList(), mutableMapOf())
        version.template().value = savedTemplate.componentVersionTemplate().value
        version.component().value = saved
        version.includingProjects() += projects.map { nodeRepository.findById(it).awaitSingle() as Project }
        nodeRepository.save(version).awaitSingle()
        saved.rawId!!
    }

    // ------------------------------------------------------------------ issues

    fun assign(user: User, issue: Issue, assignee: User) =
        mutate(user, "createAssignment", "assignment { id }", mapOf("issue" to issue.id, "user" to assignee.id))

    fun addTo(user: User, issue: Issue, trackable: String) =
        mutate(user, "addIssueToTrackable", "__typename", mapOf("issue" to issue.id, "trackable" to trackable))

    /** Changes the state of the Issue to a closed one */
    fun close(user: User, issue: Issue) {
        val state = runBlocking {
            val template = cypher(
                "MATCH (:Issue {id: ${'$'}id})<-[:USED_IN]-(t:IssueTemplate) RETURN t.id AS id", "id" to issue.id
            ).single()["id"] as String
            val state = IssueState("Closed", "", false)
            state.partOf() += nodeRepository.findById(template).awaitSingle() as IssueTemplate
            nodeRepository.save(state).awaitSingle().rawId!!
        }
        mutate(user, "changeIssueState", "__typename", mapOf("issue" to issue.id, "state" to state))
    }

    // ------------------------------------------------------------------ inbox

    fun inbox(user: User, filter: Map<String, Any?>? = null, first: Int? = null, skip: Int? = null): JsonNode = graphql(
        user,
        """
        query(${'$'}filter: UserNotificationFilterInput, ${'$'}first: Int, ${'$'}skip: Int) {
          notifications(filter: ${'$'}filter, first: ${'$'}first, skip: ${'$'}skip) {
            totalCount
            nodes {
              id kind reason state count createdAt updatedAt actor { id } commentId syncCode openProblems resolvedAt
              issue { id title isOpen stateName iconPath trackable { id name kind } }
              imsProjects { id name kind parent { id name kind } }
            }
          }
        }
        """.trimIndent(), mapOf("filter" to filter, "first" to first, "skip" to skip)
    ).path("notifications")

    fun nodes(user: User, filter: Map<String, Any?>? = null): List<JsonNode> = inbox(user, filter).path("nodes").toList()

    /** The inbox as `KIND REASON count`, `CODE REASON` for problems of the sync; latest first */
    fun entries(user: User, filter: Map<String, Any?>? = null): List<String> = nodes(user, filter).map {
        val code = it.path("syncCode")
        if (code.isNull) "${it.text("kind")} ${it.text("reason")} ${it.path("count").asInt()}" else "${code.asString()} ${it.text("reason")}"
    }

    fun JsonNode.text(field: String): String = path(field).asString()

    fun unread(user: User): Int = graphql(user, "{ unreadNotificationCount }").path("unreadNotificationCount").asInt()

    /** @return the number of unread notifications */
    fun setState(user: User, state: String, vararg ids: String): Int =
        mutate(user, "updateNotifications", "unreadCount", mapOf("ids" to ids.toList(), "state" to state)).path("unreadCount").asInt()

    fun setAll(user: User, state: String) = setState(user, state, *nodes(user).map { it.text("id") }.toTypedArray())

    // ------------------------------------------------------------------ settings

    private val settingFields =
        "target { id name kind parent { id name } } ownLevel level topics inheritedFrom { id name kind }"

    fun watch(user: User, target: String, level: String?, vararg topics: String): JsonNode {
        val input = mapOf("target" to target, "level" to level, "topics" to topics.toList())
        return mutate(user, "updateNotificationSetting", "notificationSetting { $settingFields }", input).path("notificationSetting")
    }

    fun setting(user: User, target: String): JsonNode =
        graphql(user, "query(${'$'}id: ID!) { notificationSetting(target: ${'$'}id) { $settingFields } }", mapOf("id" to target))
            .path("notificationSetting")

    fun settings(user: User, search: String? = null, first: Int? = null, skip: Int? = null): JsonNode = graphql(
        user,
        """
        query(${'$'}search: String, ${'$'}first: Int, ${'$'}skip: Int) {
          notificationSettings(search: ${'$'}search, first: ${'$'}first, skip: ${'$'}skip) { totalCount nodes { $settingFields } }
        }
        """.trimIndent(), mapOf("search" to search, "first" to first, "skip" to skip)
    ).path("notificationSettings")

    /** The level that is used for [target], the topics, and the ids it comes from */
    fun level(user: User, target: String): Triple<String, List<String>, Set<String>> = setting(user, target).let { setting ->
        Triple(
            setting.text("level"), setting.path("topics").toList().map { it.asString() },
            setting.path("inheritedFrom").toList().map { it.text("id") }.toSet()
        )
    }

    // ------------------------------------------------------------------ sync

    class SyncedProject(val id: String, val imsId: String)

    /** An IMSProject of a Component or Project, in a new IMS with a template of its own if [ims] is null */
    fun createIMSProject(trackable: String, ims: String? = null): SyncedProject = runBlocking {
        val savedIMS = if (ims != null) nodeRepository.findById(ims).awaitSingle() as IMS else {
            val template = IMSTemplate("Template ${id()}", "", mutableMapOf(), false, false)
            template.imsProjectTemplate().value = IMSProjectTemplate("Project", "", mutableMapOf())
            template.imsIssueTemplate().value = IMSIssueTemplate("Issue", "", mutableMapOf())
            template.imsUserTemplate().value = IMSUserTemplate("User", "", mutableMapOf())
            val new = IMS("IMS ${id()}", "", mutableMapOf("sync-user" to "null"))
            new.template().value = nodeRepository.save(template).awaitSingle() as IMSTemplate
            nodeRepository.save(new).awaitSingle() as IMS
        }
        val project = IMSProject("Repository ${id()}", "", mutableMapOf())
        project.template().value = savedIMS.template().value.imsProjectTemplate().value
        project.trackable().value = nodeRepository.findById(trackable).awaitSingle() as Trackable
        project.ims().value = savedIMS
        SyncedProject(nodeRepository.save(project).awaitSingle().rawId!!, savedIMS.rawId!!)
    }

    /** Lets the sync use an account of [user] for the IMS */
    fun useAccountOf(user: User, project: SyncedProject): Unit = runBlocking {
        val ims = nodeRepository.findById(project.imsId).awaitSingle() as IMS
        val account = IMSUser("Account", null, null, "account-${id()}", mutableMapOf())
        account.ims().value = ims
        account.template().value = ims.template().value.imsUserTemplate().value
        account.gropiusUser().value = nodeRepository.findById(user.id).awaitSingle() as GropiusUser
        val accountId = nodeRepository.save(account).awaitSingle().rawId!!
        cypher(
            "MATCH (i:IMS {id: ${'$'}id}) SET i.`templatedFields.sync-user` = ${'$'}account",
            "id" to project.imsId, "account" to "\"$accountId\""
        )
    }

    /** The sync reports a problem, [minutes] ago */
    fun report(project: SyncedProject, code: String, issue: Issue? = null, minutes: Long = 10, now: OffsetDateTime = OffsetDateTime.now()) {
        cypher(
            """
            CREATE (:SyncNotification { id: randomUUID(), projectId: ${'$'}project, issueId: ${'$'}issue, severity: 'ERROR',
                code: ${'$'}code, message: 'secret', createdAt: ${'$'}at })
            """, "project" to project.id, "issue" to issue?.id, "code" to code, "at" to now.minusMinutes(minutes)
        )
    }

    /** The sync reports that a problem is solved */
    fun resolve(project: SyncedProject, code: String) {
        cypher(
            "MATCH (s:SyncNotification {projectId: ${'$'}project, code: ${'$'}code}) SET s.acknowledgedAt = datetime()",
            "project" to project.id, "code" to code
        )
    }

    /** The sync reports its status, all times in minutes before [now] */
    fun status(
        project: SyncedProject, cycle: Long, success: Long, failures: Int = 0, error: String? = null,
        now: OffsetDateTime = OffsetDateTime.now()
    ) {
        val value = mapOf(
            "lastCycleAt" to now.minusMinutes(cycle).toString(), "lastSuccessAt" to now.minusMinutes(success).toString(),
            "lastError" to error, "consecutiveFailures" to failures
        )
        cypher(
            "MERGE (s:SyncState {key: ${'$'}id + '|status'}) SET s.projectId = ${'$'}id, s.name = 'status', s.value = ${'$'}value",
            "id" to project.id, "value" to objectMapper.writeValueAsString(value)
        )
    }

    /** Looks for problems, [hours] after now */
    fun check(hours: Long = 0): Unit = runBlocking { syncProblemNotifier.run(OffsetDateTime.now().plusHours(hours)) }
}
