package gropius.apisync

import gropius.authorization.GropiusAuthorizationContext
import gropius.dto.input.issue.ChangeIssueStateInput
import gropius.model.user.GropiusUser
import gropius.model.user.IMSUser
import gropius.service.issue.IssueService
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.neo4j.core.ReactiveNeo4jClient
import tools.jackson.databind.JsonNode
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.*
import kotlin.test.*

/**
 * Notifications of users about changes from a tracker: who is told, and which changes are news
 */
class NotificationSyncTest : ApiSyncTestBase() {

    @Autowired
    lateinit var issueService: IssueService

    @Autowired
    lateinit var neo4jClient: ReactiveNeo4jClient

    /** Origins are global: unique host per test instance */
    private val host = "n" + UUID.randomUUID().toString().take(8) + ".example.org"

    private val t0 = OffsetDateTime.of(2020, 1, 1, 10, 0, 0, 0, ZoneOffset.UTC)

    private fun old(hours: Long) = t0.plusHours(hours).toString()

    private fun now() = OffsetDateTime.now(ZoneOffset.UTC)

    private data class Entry(
        val userId: String, val kind: String, val reason: String, val count: Long, val commentId: String?, val state: String
    )

    private fun cypher(statement: String, vararg parameters: Pair<String, Any>): List<Map<String, Any?>> =
        neo4jClient.query(statement).bindAll(parameters.toMap()).fetch().all().collectList().block()!!

    /** All entries about an issue */
    private fun entries(issueId: String): List<Entry> = cypher(
        "MATCH (n:UserNotification)-[:NOTIFICATION_ISSUE]->(:Issue {id: ${'$'}id}) RETURN n {.*} AS n ORDER BY n.userId",
        "id" to issueId
    ).map {
        val n = it["n"] as Map<*, *>
        Entry(
            n["userId"] as String, n["kind"] as String, n["reason"] as String, n["count"] as Long,
            n["commentId"] as String?, n["state"] as String
        )
    }

    private fun assertEntry(
        issueId: String, user: GropiusAuthorizationContext, kind: String, reason: String, count: Long = 1,
        commentId: String? = null
    ) = assertEquals(
        Entry(user.userId, kind, reason, count, commentId, "UNREAD"), entries(issueId).singleOrNull { it.userId == user.userId }
    )

    private fun clearEntries(issueId: String) {
        cypher("MATCH (n:UserNotification)-[:NOTIFICATION_ISSUE]->(:Issue {id: ${'$'}id}) DETACH DELETE n", "id" to issueId)
    }

    private fun watch(user: GropiusAuthorizationContext, projectId: String) {
        val created = cypher(
            """
            MATCH (u:GropiusUser {id: ${'$'}user}) MATCH (p:Project {id: ${'$'}project})
            CREATE (u)-[:NOTIFICATION_SETTING {level: 'ALL', topics: []}]->(p) RETURN 1 AS created
            """.trimIndent(), "user" to user.userId, "project" to projectId
        )
        assertEquals(1, created.size)
    }

    /** A user who can read the Project */
    private fun reader(fixture: Fixture, name: String = "reader") =
        createUser(name).also { grantProject(fixture.projectId, it, "READ") }

    /** A user who can read the Project and watches it */
    private fun watcher(fixture: Fixture) = reader(fixture, "watcher").also { watch(it, fixture.projectId) }

    private fun usernameOf(user: GropiusAuthorizationContext) =
        cypher("MATCH (u:GropiusUser {id: ${'$'}id}) RETURN u.username AS name", "id" to user.userId).single()["name"] as String

    private fun link(imsUserId: String, user: GropiusAuthorizationContext): Unit = runBlocking {
        val imsUser = nodeRepository.findById(imsUserId).awaitSingle() as IMSUser
        imsUser.gropiusUser().value = nodeRepository.findById(user.userId).awaitSingle() as GropiusUser
        nodeRepository.save(imsUser).awaitSingle()
    }

    /** Since when changes of the IMSProject notify, null before the first change */
    private fun syncStart(fixture: Fixture) =
        cypher("MATCH (s:NotificationSyncStart {projectId: ${'$'}id}) RETURN s.at AS at", "id" to fixture.imsProjectId)
            .singleOrNull()?.get("at")

    /** As if the IMSProject was synced for the first time long ago */
    private fun syncedLongAgo(fixture: Fixture) {
        cypher(
            "MERGE (s:NotificationSyncStart {projectId: ${'$'}id}) SET s.at = datetime() - duration('P365D') RETURN s",
            "id" to fixture.imsProjectId
        )
    }

    private fun change(type: String, at: String, actor: String?, vararg fields: Pair<String, Any?>): Map<String, Any?> =
        mapOf("type" to type, "at" to at, "actorImsUserId" to actor, "nativeId" to "ev-$type-$at") + fields

    private fun commentAdded(at: String, actor: String, nativeId: String, body: String = "Text $nativeId") = change(
        "commentAdded", at, actor, "body" to body, "origin" to "testims:$host:comment:$nativeId",
        "link" to mapOf("nativeId" to nativeId, "nativeIssueId" to "x", "decision" to "NEW_ORIGINAL")
    )

    private fun importIssue(
        fixture: Fixture, nativeId: String, author: String, changes: List<Map<String, Any?>> = emptyList(),
        createdAt: String = old(0), body: String = "Body $nativeId"
    ): JsonNode {
        val result = graphql(
            """
            mutation(${'$'}projectId: String!, ${'$'}input: SyncImportIssueInput!) {
              syncImportIssue(projectId: ${'$'}projectId, input: ${'$'}input) { issueId existed createdComments { index id } }
            }
            """.trimIndent(),
            mapOf(
                "projectId" to fixture.imsProjectId,
                "input" to mapOf(
                    "nativeId" to nativeId, "nativeNumber" to "1", "nativeUrl" to "https://testims.example.org/i/$nativeId",
                    "origin" to "testims:$host:issue:${fixture.imsProjectId}:$nativeId", "decision" to "NEW_ORIGINAL",
                    "createdAt" to createdAt, "authorImsUserId" to author, "title" to "Title $nativeId", "body" to body,
                    "open" to true, "changes" to changes, "base" to mapOf("title" to "Title $nativeId")
                )
            )
        ).path("syncImportIssue")
        assertFalse(result.path("existed").asBoolean())
        return result
    }

    private fun JsonNode.issueId() = path("issueId").asString()

    /** Applies changes, returns the ids of the new comments by the index of the change */
    private fun applyChanges(issueId: String, fixture: Fixture, vararg changes: Map<String, Any?>): Map<Int, String> = graphql(
        """
        mutation(${'$'}issueId: String!, ${'$'}projectId: String!, ${'$'}changes: [SyncIncomingChangeInput!]!) {
          syncApplyChanges(issueId: ${'$'}issueId, projectId: ${'$'}projectId, changes: ${'$'}changes) {
            createdComments { index id }
          }
        }
        """.trimIndent(), mapOf("issueId" to issueId, "projectId" to fixture.imsProjectId, "changes" to changes.toList())
    ).path("syncApplyChanges").path("createdComments").items().associate { it.path("index").asInt() to it.path("id").asString() }

    private fun snapshot(issueId: String): JsonNode = graphql(
        "query(${'$'}id: String!) { syncIssueSnapshot(issueId: ${'$'}id) { open { value } comments { id body } } }",
        mapOf("id" to issueId)
    ).path("syncIssueSnapshot")

    private fun isOpen(issueId: String) = snapshot(issueId).path("open").path("value").asBoolean()

    @Test
    fun `a first import with history notifies nobody`() {
        val fixture = createFixture()
        val watcher = watcher(fixture)
        val assigned = reader(fixture, "assigned")
        val alice = ensureUser(fixture, "1", "alice")
        val bob = ensureUser(fixture, "2", "bob")
        link(bob, assigned)
        assertNull(syncStart(fixture))
        // the second one is only silent because it is from before the first import, it is not older than 7 days
        val issues = listOf(t0, now().minusDays(1)).mapIndexed { number, start ->
            fun at(hours: Long) = start.plusHours(hours).toString()
            importIssue(
                fixture, "h$number", alice, createdAt = at(0), body = "Hello @bob", changes = listOf(
                    commentAdded(at(1), alice, "h$number-c1", "For @bob"),
                    change("assigneeAdded", at(2), alice, "assigneeImsUserId" to bob),
                    change("state", at(3), alice, "open" to false),
                    commentAdded(at(4), alice, "h$number-c2")
                )
            ).issueId()
        }
        for (issue in issues) {
            assertFalse(isOpen(issue))
            assertEquals(emptyList(), entries(issue))
        }
        assertNotNull(syncStart(fixture))

        // the same users are told about news
        applyChanges(issues[0], fixture, commentAdded(now().toString(), alice, "h-new"))
        assertEquals(setOf(watcher.userId, assigned.userId), entries(issues[0]).map { it.userId }.toSet())
    }

    @Test
    fun `new issues and comments after the first import notify those who watch the project`() {
        val fixture = createFixture()
        val watcher = watcher(fixture)
        val alice = ensureUser(fixture, "1", "alice")
        val first = importIssue(fixture, "w1", alice).issueId()
        assertEquals(emptyList(), entries(first))

        val new = importIssue(fixture, "w2", alice, createdAt = now().toString()).issueId()
        assertEquals(listOf(Entry(watcher.userId, "NEW_ISSUE", "WATCHING", 1, null, "UNREAD")), entries(new))

        val comment = applyChanges(first, fixture, commentAdded(now().toString(), alice, "w1-c1")).getValue(0)
        assertEquals(listOf(Entry(watcher.userId, "COMMENT", "WATCHING", 1, comment, "UNREAD")), entries(first))
        applyChanges(first, fixture, change("state", now().toString(), alice, "open" to false))
        assertEntry(first, watcher, "STATE_CHANGE", "WATCHING", count = 2, commentId = comment)
    }

    @Test
    fun `a comment written during the first import notifies`() {
        val fixture = createFixture()
        val watcher = watcher(fixture)
        val alice = ensureUser(fixture, "1", "alice")
        importIssue(fixture, "d1", alice)
        // an old issue, imported later in the same first import, with a comment written in the meantime
        val result = importIssue(
            fixture, "d2", alice, changes = listOf(
                commentAdded(old(1), alice, "d2-c1"), commentAdded(now().toString(), alice, "d2-c2")
            )
        )
        val written = result.path("createdComments").items().single { it.path("index").asInt() == 1 }.path("id").asString()
        assertEquals(
            listOf(Entry(watcher.userId, "COMMENT", "WATCHING", 1, written, "UNREAD")), entries(result.issueId())
        )
    }

    /** The sync reports that the last cycle of the IMSProject succeeded */
    private fun succeeded(fixture: Fixture, at: OffsetDateTime) {
        cypher(
            "MERGE (s:SyncState {key: ${'$'}id + '|status'}) SET s.projectId = ${'$'}id, s.name = 'status', s.value = ${'$'}value RETURN s",
            "id" to fixture.imsProjectId, "value" to """{"lastCycleAt":"$at","lastSuccessAt":"$at","consecutiveFailures":0}"""
        )
    }

    @Test
    fun `the first issue of an empty project notifies`() {
        val fixture = createFixture()
        val watcher = watcher(fixture)
        succeeded(fixture, now().minusMinutes(2))
        val alice = ensureUser(fixture, "1", "alice")
        val issue = importIssue(fixture, "e1", alice, createdAt = now().minusSeconds(30).toString()).issueId()
        assertEntry(issue, watcher, "NEW_ISSUE", "WATCHING")
    }

    @Test
    fun `the first change after an update to a version with notifications notifies`() {
        val quiet = createFixture()
        val quietWatcher = watcher(quiet)
        succeeded(quiet, now().minusMinutes(1))
        assertNull(syncStart(quiet))
        val bob = ensureUser(quiet, "2", "bob")
        val old = importIssue(quiet, "q2", bob).issueId()
        assertEquals(emptyList(), entries(old))
        val comment = applyChanges(old, quiet, commentAdded(now().toString(), bob, "q2-c1")).getValue(0)
        assertEntry(old, quietWatcher, "COMMENT", "WATCHING", commentId = comment)
    }

    @Test
    fun `mentions of Jira, and names in other case`() {
        val fixture = createFixture()
        val (byName, byId) = reader(fixture, "name") to reader(fixture, "id")
        val alice = ensureUser(fixture, "1", "alice")
        link(ensureUser(fixture, "2", "OctoCat"), byName)
        link(ensureUser(fixture, "5B10-aB", "Somebody"), byId)
        val issue = importIssue(fixture, "j1", alice).issueId()
        applyChanges(issue, fixture, commentAdded(now().toString(), alice, "j1-c1", "Hi [~octocat] and [~accountid:5b10-ab]"))
        assertEntry(issue, byName, "COMMENT", "MENTIONED", commentId = entries(issue).first().commentId)
        assertEntry(issue, byId, "COMMENT", "MENTIONED", commentId = entries(issue).first().commentId)
        val other = importIssue(fixture, "j2", alice).issueId()
        applyChanges(other, fixture, commentAdded(now().toString(), alice, "j2-c1", "Hi @OCTOCAT"))
        assertEquals(listOf(byName.userId), entries(other).map { it.userId })
    }

    @Test
    fun `changes older than 7 days are silent`() {
        val fixture = createFixture()
        val watcher = watcher(fixture)
        val alice = ensureUser(fixture, "1", "alice")
        syncedLongAgo(fixture)
        val issue = importIssue(
            fixture, "o1", alice, createdAt = now().minusDays(9).toString(),
            changes = listOf(commentAdded(now().minusDays(8).toString(), alice, "o1-c1"))
        ).issueId()
        applyChanges(issue, fixture, change("state", now().minusDays(7).minusHours(1).toString(), alice, "open" to false))
        assertFalse(isOpen(issue))
        assertEquals(emptyList(), entries(issue))

        val comment = applyChanges(issue, fixture, commentAdded(now().minusDays(6).toString(), alice, "o1-c2")).getValue(0)
        assertEntry(issue, watcher, "COMMENT", "WATCHING", commentId = comment)
    }

    @Test
    fun `users of the tracker count as the linked GropiusUser`() {
        val fixture = createFixture()
        val linked = reader(fixture, "linked")
        val alice = ensureUser(fixture, "1", "alice")
        val lin = ensureUser(fixture, "2", "lin")
        link(lin, linked)

        val assigned = importIssue(fixture, "l1", alice).issueId()
        val author = importIssue(fixture, "l2", lin).issueId()
        val participant = importIssue(fixture, "l3", alice, listOf(commentAdded(old(1), lin, "l3-c1"))).issueId()
        val mentioned = importIssue(fixture, "l4", alice).issueId()
        val unconcerned = importIssue(fixture, "l5", alice).issueId()

        applyChanges(assigned, fixture, change("assigneeAdded", now().toString(), alice, "assigneeImsUserId" to lin))
        assertEntry(assigned, linked, "ASSIGNMENT", "ASSIGNED")
        val c1 = applyChanges(assigned, fixture, commentAdded(now().toString(), alice, "l1-c1")).getValue(0)
        assertEntry(assigned, linked, "COMMENT", "ASSIGNED", count = 2, commentId = c1)

        val c2 = applyChanges(author, fixture, commentAdded(now().toString(), alice, "l2-c1")).getValue(0)
        assertEntry(author, linked, "COMMENT", "AUTHOR", commentId = c2)

        applyChanges(participant, fixture, change("state", now().toString(), alice, "open" to false))
        assertEntry(participant, linked, "STATE_CHANGE", "PARTICIPATING")

        val c4 = applyChanges(mentioned, fixture, commentAdded(now().toString(), alice, "l4-c1", "Ask @lin.")).getValue(0)
        assertEntry(mentioned, linked, "COMMENT", "MENTIONED", commentId = c4)

        val new = importIssue(fixture, "l6", alice, createdAt = now().toString(), body = "Hi @lin").issueId()
        assertEntry(new, linked, "NEW_ISSUE", "MENTIONED")

        applyChanges(unconcerned, fixture, commentAdded(now().toString(), alice, "l5-c1"))
        assertEquals(emptyList(), entries(unconcerned))
    }

    @Test
    fun `own actions of a linked account do not notify the user`() {
        val fixture = createFixture()
        val linked = watcher(fixture)
        val other = watcher(fixture)
        val lin = ensureUser(fixture, "2", "lin")
        link(lin, linked)
        importIssue(fixture, "s0", lin)
        val issue = importIssue(fixture, "s1", lin, createdAt = now().toString(), body = "I am @lin").issueId()
        val comment = applyChanges(
            issue, fixture, commentAdded(now().toString(), lin, "s1-c1", "Me again, @lin"),
            change("assigneeAdded", now().toString(), lin, "assigneeImsUserId" to lin),
            change("state", now().toString(), lin, "open" to false)
        ).getValue(0)
        assertEquals(listOf(Entry(other.userId, "STATE_CHANGE", "WATCHING", 3, comment, "UNREAD")), entries(issue))
    }

    @Test
    fun `users of the tracker without a GropiusUser lead to nothing`() {
        val fixture = createFixture()
        val alice = ensureUser(fixture, "1", "alice")
        val bob = ensureUser(fixture, "2", "bob")
        importIssue(fixture, "u0", alice)
        val issue = importIssue(fixture, "u1", bob, createdAt = now().toString(), body = "Hi @alice").issueId()
        applyChanges(
            issue, fixture, commentAdded(now().toString(), alice, "u1-c1", "Hi @bob"),
            change("assigneeAdded", now().toString(), alice, "assigneeImsUserId" to bob),
            change("state", now().toString(), alice, "open" to false)
        )
        assertFalse(isOpen(issue))
        assertEquals(emptyList(), entries(issue))
    }

    @Test
    fun `mentions are user names of the IMS, not of Gropius`() {
        val fixture = createFixture()
        val linked = reader(fixture, "linked")
        val sameName = reader(fixture, "same")
        val name = usernameOf(sameName)
        val alice = ensureUser(fixture, "1", "alice")
        link(ensureUser(fixture, "2", name), linked)
        // the same name in another IMS
        val elsewhere = reader(fixture, "elsewhere")
        link(ensureUser(createFixture(), "2", name), elsewhere)

        val issue = importIssue(fixture, "m1", alice).issueId()
        val comment = applyChanges(issue, fixture, commentAdded(now().toString(), alice, "m1-c1", "Hi @$name")).getValue(0)
        assertEquals(listOf(Entry(linked.userId, "COMMENT", "MENTIONED", 1, comment, "UNREAD")), entries(issue))

        val other = importIssue(fixture, "m2", alice).issueId()
        applyChanges(other, fixture, commentAdded(now().toString(), alice, "m2-c1", "Hi @${usernameOf(linked)}"))
        assertEquals(emptyList(), entries(other))
    }

    @Test
    fun `a state change that is overruled by a newer local one is silent`() {
        val fixture = createFixture()
        val watcher = watcher(fixture)
        val alice = ensureUser(fixture, "1", "alice")
        val issue = importIssue(fixture, "z1", alice).issueId()
        syncedLongAgo(fixture)
        inTransaction { issueService.changeIssueState(fixture.admin, ChangeIssueStateInput(id(issue), id(fixture.closedStateId))) }
        assertEntry(issue, watcher, "STATE_CHANGE", "WATCHING")
        clearEntries(issue)

        applyChanges(issue, fixture, change("state", now().minusHours(1).toString(), alice, "open" to true))
        assertFalse(isOpen(issue))
        assertEquals(emptyList(), entries(issue))

        applyChanges(issue, fixture, change("state", now().toString(), alice, "open" to true))
        assertTrue(isOpen(issue))
        assertEntry(issue, watcher, "STATE_CHANGE", "WATCHING")
    }

    @Test
    fun `commentId is the id of the comment, also with several comments in a batch`() {
        val fixture = createFixture()
        val names = listOf("ann", "ben", "cid")
        val users = names.map { name -> reader(fixture, name).also { link(ensureUser(fixture, name, name), it) } }
        val watcher = watcher(fixture)
        val alice = ensureUser(fixture, "1", "alice")
        val issue = importIssue(fixture, "b1", alice).issueId()
        val at = now()
        // not in the order of their timestamps
        val created = applyChanges(
            issue, fixture,
            commentAdded(at.plusNanos(3_000_000).toString(), alice, "b1-ann", "First for @ann"),
            commentAdded(at.plusNanos(1_000_000).toString(), alice, "b1-ben", "Second for @ben"),
            commentAdded(at.plusNanos(2_000_000).toString(), alice, "b1-cid", "Third for @cid")
        )
        val bodies = snapshot(issue).path("comments").items().associate { it.path("id").asString() to it.path("body").asString() }
        assertEquals(3, bodies.size)
        for ((index, user) in users.withIndex()) {
            assertEntry(issue, user, "COMMENT", "MENTIONED", commentId = created.getValue(index))
            assertTrue(bodies.getValue(created.getValue(index)).endsWith("@${names[index]}"))
        }
        // the first unread one
        assertEntry(issue, watcher, "COMMENT", "WATCHING", count = 3, commentId = created.getValue(1))
    }

    @Test
    fun `an edit that adds a mention only notifies the mentioned user`() {
        val fixture = createFixture()
        val watcher = watcher(fixture)
        val ann = reader(fixture, "ann").also { link(ensureUser(fixture, "2", "ann"), it) }
        val ben = reader(fixture, "ben").also { link(ensureUser(fixture, "3", "ben"), it) }
        val author = reader(fixture, "author")
        val alice = ensureUser(fixture, "1", "alice").also { link(it, author) }
        val editor = ensureUser(fixture, "4", "editor")
        val result = importIssue(
            fixture, "e1", alice, body = "For @ben", changes = listOf(commentAdded(old(1), alice, "e1-c1", "Hi @ben"))
        )
        val issue = result.issueId()
        val comment = result.path("createdComments")[0].path("id").asString()

        applyChanges(
            issue, fixture, change("commentEdited", now().toString(), editor, "commentId" to comment, "body" to "Hi @ben!")
        )
        assertEquals(emptyList(), entries(issue))
        applyChanges(
            issue, fixture,
            change("commentEdited", now().toString(), editor, "commentId" to comment, "body" to "Hi @ben and @ann")
        )
        assertEquals("Hi @ben and @ann", snapshot(issue).path("comments")[0].path("body").asString())
        assertEquals(listOf(Entry(ann.userId, "MENTION", "MENTIONED", 1, comment, "UNREAD")), entries(issue))
        clearEntries(issue)

        applyChanges(issue, fixture, change("body", now().toString(), editor, "body" to "For @ben and @ann"))
        assertEquals(listOf(Entry(ann.userId, "MENTION", "MENTIONED", 1, null, "UNREAD")), entries(issue))
        // they would be told about a comment
        applyChanges(issue, fixture, commentAdded(now().toString(), editor, "e1-c2", "Hi @ben"))
        assertEquals(
            setOf(ann.userId, ben.userId, watcher.userId, author.userId), entries(issue).map { it.userId }.toSet()
        )
    }

    @Test
    fun `users without READ get nothing`() {
        val fixture = createFixture()
        val stranger = createUser("stranger").also { watch(it, fixture.projectId) }
        val alice = ensureUser(fixture, "1", "alice")
        val lin = ensureUser(fixture, "2", "lin")
        link(lin, stranger)
        val issue = importIssue(fixture, "r1", lin).issueId()
        applyChanges(
            issue, fixture, commentAdded(now().toString(), alice, "r1-c1", "Hi @lin"),
            change("assigneeAdded", now().toString(), alice, "assigneeImsUserId" to lin)
        )
        assertEquals(emptyList(), entries(issue))

        grantProject(fixture.projectId, stranger, "READ")
        val comment = applyChanges(issue, fixture, commentAdded(now().toString(), alice, "r1-c2", "Hi @lin")).getValue(0)
        assertEntry(issue, stranger, "COMMENT", "MENTIONED", commentId = comment)
    }

    @Test
    fun `an error while notifications are written does not stop the import`() {
        val fixture = createFixture()
        val watcher = watcher(fixture)
        val alice = ensureUser(fixture, "1", "alice")
        val known = importIssue(fixture, "x1", alice).issueId()
        // with this constraint a second entry of the watcher cannot be written (userId alone already has an index)
        cypher("MATCH (n:UserNotification) DETACH DELETE n")
        applyChanges(known, fixture, commentAdded(now().toString(), alice, "x1-c1"))
        assertEquals(1, entries(known).size)
        cypher("CREATE CONSTRAINT test_one_entry FOR (n:UserNotification) REQUIRE (n.userId, n.onIssue) IS UNIQUE")
        val issue = try {
            val issue = importIssue(
                fixture, "x2", alice, createdAt = now().toString(), changes = listOf(commentAdded(now().toString(), alice, "x2-c1"))
            ).issueId()
            applyChanges(issue, fixture, commentAdded(now().toString(), alice, "x2-c2"))
            assertEquals(
                listOf("Text x2-c1", "Text x2-c2"), snapshot(issue).path("comments").items().map { it.path("body").asString() }
            )
            assertEquals(emptyList(), entries(issue))
            issue
        } finally {
            cypher("DROP CONSTRAINT test_one_entry")
        }
        val comment = applyChanges(issue, fixture, commentAdded(now().toString(), alice, "x2-c3")).getValue(0)
        assertEntry(issue, watcher, "COMMENT", "WATCHING", commentId = comment)
    }
}
