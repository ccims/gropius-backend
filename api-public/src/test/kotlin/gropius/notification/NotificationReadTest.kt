package gropius.notification

import gropius.model.notification.NotificationPlaceKind
import gropius.service.notification.ReadRules
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import kotlin.test.assertEquals

/**
 * Nobody learns anything about what they cannot read: all kinds of nodes, all ways to get READ, all places that check it
 */
class NotificationReadTest : NotificationTestBase() {

    @Autowired
    lateinit var readRules: ReadRules

    /** A Component in a Project, both with an IMSProject of the same IMS, and an Issue on the Component */
    private inner class Nodes {
        val author = createUser(admin = true)
        val project = createProject()
        val component = createComponent(project)
        val ofComponent = createIMSProject(component)
        val ims = ofComponent.imsId
        val issue = createIssue(author, "Text", component)

        val all = mapOf(
            NotificationPlaceKind.COMPONENT to component, NotificationPlaceKind.PROJECT to project, NotificationPlaceKind.IMS to ims,
            NotificationPlaceKind.IMS_PROJECT to ofComponent.id, NotificationPlaceKind.ISSUE to issue.id
        )

        fun name(id: String) = cypher(
            "MATCH (n:Node {id: ${'$'}id}) RETURN coalesce(n.name, n.title) AS name", "id" to id
        ).single()["name"] as String
    }

    private val component = setOf(NotificationPlaceKind.COMPONENT, NotificationPlaceKind.IMS_PROJECT, NotificationPlaceKind.ISSUE)
    private val ims = setOf(NotificationPlaceKind.IMS)

    /** Users with each way to get READ, and what they can read of [nodes] */
    private fun users(nodes: Nodes, others: Nodes): Map<String, Pair<User, Set<NotificationPlaceKind>>> {
        fun user(vararg grants: Pair<String, String>) = createUser().also { user -> grants.forEach { (id, entry) -> grantOn(id, user, entry) } }
        return mapOf(
            "without" to (user() to emptySet()),
            "only the other nodes" to (user(others.component to "READ", others.project to "READ", others.ims to "ADMIN") to emptySet()),
            "another permission" to (user(nodes.component to "COMMENT", nodes.project to "COMMENT") to emptySet()),
            "component" to (user(nodes.component to "READ") to component),
            "through the project" to (user(nodes.project to "READ") to component + NotificationPlaceKind.PROJECT),
            "ims" to (user(nodes.ims to "READ") to ims),
            "admin of the ims" to (user(nodes.ims to "ADMIN") to setOf(NotificationPlaceKind.IMS_PROJECT)),
            "admin" to (createUser(admin = true) to NotificationPlaceKind.entries.toSet())
        )
    }

    private fun readable(user: User, nodes: Nodes) = nodes.all.filter { (kind, id) ->
        cypher(
            "MATCH (u:GropiusUser {id: ${'$'}user}) MATCH (n:Node {id: ${'$'}id}) RETURN ${readRules.canRead(kind, "n")} AS readable",
            *readRules.parameters.toList().toTypedArray(), "user" to user.id, "id" to id
        ).single()["readable"] as Boolean
    }.keys

    /** What the API lets the user read, checked by GraphGlue itself */
    private fun readableInApi(user: User, nodes: Nodes) = nodes.all.filterValues { id ->
        val body = objectMapper.writeValueAsString(mapOf("query" to "{ node(id: \"$id\") { id } }"))
        val answer = send("POST", "/graphql", user.token, body.toByteArray(), "Content-Type" to "application/json").json()
        answer.path("data").path("node").path("id").let { !it.isMissingNode && it.asString() == id }
    }.keys

    /** Settings for all nodes but the Issue, also for those the user cannot read */
    private fun watchAll(user: User, nodes: Nodes) = cypher(
        """
        MATCH (u:GropiusUser {id: ${'$'}user}) MATCH (n:Node) WHERE n.id IN ${'$'}ids
        CREATE (u)-[:NOTIFICATION_SETTING {level: 'ALL', topics: []}]->(n)
        """, "user" to user.id, "ids" to (nodes.all - NotificationPlaceKind.ISSUE).values.toList()
    )

    /** What is stored for the user: `COMMENT`, or the code of a problem */
    private fun stored(user: User) = cypher(
        "MATCH (n:UserNotification {userId: ${'$'}id}) RETURN coalesce(n.code, n.kind) AS kind", "id" to user.id
    ).map { it["kind"] as String }.toSet()

    private fun expected(kinds: Set<NotificationPlaceKind>) = setOfNotNull(
        "COMMENT".takeIf { NotificationPlaceKind.ISSUE in kinds }, "CONFIG_INVALID".takeIf { NotificationPlaceKind.IMS_PROJECT in kinds }
    )

    @Test
    fun `the rules`() {
        val (nodes, others) = List(2) { Nodes() }
        for ((name, value) in users(nodes, others)) {
            assertEquals(value.second, readable(value.first, nodes), name)
            assertEquals(value.second, readableInApi(value.first, nodes), "$name in the API")
        }
    }

    @Test
    fun `permissions for all users`() {
        val (nodes, others) = List(2) { Nodes() }
        val user = createUser()
        assertEquals(emptySet(), readable(user, nodes))
        grantOn(nodes.component, null, "READ")
        assertEquals(component, readable(user, nodes))
        grantOn(nodes.project, null, "READ")
        assertEquals(component + NotificationPlaceKind.PROJECT, readable(user, nodes))
        grantOn(nodes.ims, null, "READ")
        assertEquals(NotificationPlaceKind.entries.toSet(), readable(user, nodes))
        assertEquals(emptySet(), readable(user, others))
        watchAll(user, nodes)
        watchAll(user, others)
        listOf(nodes, others).forEach { comment(it.author, it.issue, "Text") }
        assertEquals(listOf(nodes.issue.id), nodes(user).map { it.path("issue").text("id") })
        assertEquals(1, unread(user))
    }

    @Test
    fun `writing`() {
        val (nodes, others) = List(2) { Nodes() }
        val users = users(nodes, others)
        users.values.forEach { watchAll(it.first, nodes) }
        comment(nodes.author, nodes.issue, "Text")
        report(nodes.ofComponent, "CONFIG_INVALID")
        check()
        for ((name, value) in users) assertEquals(expected(value.second), stored(value.first), name)
    }

    @Test
    fun `reading, counting and searching`() {
        val (nodes, others) = List(2) { Nodes() }
        for ((name, value) in users(nodes, others)) {
            val (user, kinds) = value
            // as if they could read everything before
            cypher(
                """
                MATCH (i:Issue {id: ${'$'}issue}) MATCH (p:IMSProject {id: ${'$'}project})
                CREATE (a:UserNotification {id: randomUUID(), key: randomUUID(), kind: 'COMMENT', onIssue: true})-[:NOTIFICATION_ISSUE]->(i)
                CREATE (b:UserNotification {id: randomUUID(), key: randomUUID(), kind: 'SYNC_PROBLEM', onIssue: false, code: 'CONFIG_INVALID'})
                    -[:NOTIFICATION_IMS_PROJECT]->(p)
                FOREACH (n IN [a, b] | SET n.userId = ${'$'}user, n.reason = 'RESPONSIBLE', n.rank = 5, n.state = 'UNREAD', n.count = 1,
                    n.createdAt = datetime(), n.updatedAt = datetime())
                """, "issue" to nodes.issue.id, "project" to nodes.ofComponent.id, "user" to user.id
            )
            fun shown(filter: Map<String, Any?>? = null) = nodes(user, filter)
                .map { if (it.path("syncCode").isNull) it.text("kind") else it.text("syncCode") }.toSet()

            val expected = expected(kinds)
            assertEquals(expected, shown(), name)
            assertEquals(expected.size, inbox(user).path("totalCount").asInt(), name)
            assertEquals(expected.size, unread(user), name)
            assertEquals(expected intersect setOf("COMMENT"), shown(mapOf("search" to "issue")), name)
            assertEquals(expected intersect setOf("CONFIG_INVALID"), shown(mapOf("search" to nodes.name(nodes.ofComponent.id))), name)
            // no name of anything else appears
            val answer = inbox(user).toString()
            for ((kind, id) in nodes.all - kinds) assertEquals(false, nodes.name(id) in answer || id in answer, "$name: $kind")
        }
    }

    @Test
    fun `settings and where they come from`() {
        val (nodes, others) = List(2) { Nodes() }
        for ((name, value) in users(nodes, others)) {
            val (user, kinds) = value
            watchAll(user, nodes)
            val listed = settings(user).path("nodes").toList().map { it.path("target").text("id") }.toSet()
            assertEquals((nodes.all.filterKeys { it in kinds } - NotificationPlaceKind.ISSUE).values.toSet(), listed, name)

            // only what is passed on
            cypher(
                "MATCH (:GropiusUser {id: ${'$'}user})-[s:NOTIFICATION_SETTING]->(n) WHERE n.id IN ${'$'}ids DELETE s",
                "user" to user.id, "ids" to listOf(nodes.component, nodes.ofComponent.id)
            )
            fun inherited(kind: NotificationPlaceKind, from: NotificationPlaceKind) {
                if (kind !in kinds) return
                val sources = if (from in kinds) setOf(nodes.all.getValue(from)) else emptySet()
                val level = if (from in kinds) "ALL" else "PARTICIPATING"
                assertEquals(Triple(level, emptyList(), sources), level(user, nodes.all.getValue(kind)), "$name: $kind")
            }
            inherited(NotificationPlaceKind.COMPONENT, NotificationPlaceKind.PROJECT)
            inherited(NotificationPlaceKind.ISSUE, NotificationPlaceKind.PROJECT)
            inherited(NotificationPlaceKind.IMS_PROJECT, NotificationPlaceKind.IMS)
        }
    }

    @Test
    fun `each user only gets what they can read`() {
        val (first, second) = List(2) { Nodes() }
        val (a, b) = createUser().also { grantOn(first.component, it, "READ") } to createUser().also { grantOn(second.component, it, "READ") }
        for (nodes in listOf(first, second)) {
            listOf(a, b).forEach { watchAll(it, nodes) }
            comment(nodes.author, nodes.issue, "Hi @${name(a)} and @${name(b)}")
            report(nodes.ofComponent, "CONFIG_INVALID")
        }
        check()
        for ((user, nodes) in listOf(a to first, b to second)) {
            val entries = nodes(user)
            assertEquals(listOf(nodes.issue.id), entries.filter { it.path("syncCode").isNull }.map { it.path("issue").text("id") })
            assertEquals(
                listOf(nodes.ofComponent.id),
                entries.filter { !it.path("syncCode").isNull }.flatMap { it.path("imsProjects").toList() }.map { it.text("id") }
            )
            assertEquals(2, unread(user))
            assertEquals(setOf("COMMENT", "CONFIG_INVALID"), stored(user))
        }
    }
}
