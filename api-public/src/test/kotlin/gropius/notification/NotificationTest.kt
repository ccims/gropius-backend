package gropius.notification

import gropius.model.notification.NotificationKind
import gropius.service.notification.IssueEvent
import gropius.service.notification.IssueNotifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.opentest4j.AssertionFailedError
import org.springframework.beans.factory.annotation.Autowired
import java.time.OffsetDateTime
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The inbox and the settings: who is told about changes of Issues in Gropius
 */
class NotificationTest : NotificationTestBase() {

    @Autowired
    lateinit var issueNotifier: IssueNotifier

    // ------------------------------------------------------------------ who is concerned

    @Test
    fun `participants are told about comments, not who wrote it`() {
        val (author, other) = List(2) { createUser() }
        val project = createProject(author, other)
        val unconcerned = reader(project)
        val issue = createIssue(author, "Text", project)
        val first = comment(other, issue, "One")
        comment(other, issue, "Two")

        val entry = nodes(author).single()
        assertEquals(listOf("COMMENT AUTHOR 2"), entries(author))
        assertEquals(listOf(first, other.id, issue.id, "Issue", project, "UNREAD"), listOf(
            entry.text("commentId"), entry.path("actor").text("id"), entry.path("issue").text("id"),
            entry.path("issue").text("title"), entry.path("issue").path("trackable").text("id"), entry.text("state")
        ))
        assertEquals(emptyList(), entries(other))
        assertEquals(emptyList(), entries(unconcerned))
        assertEquals(listOf(1, 0), listOf(unread(author), unread(other)))

        comment(author, issue, "Three")
        assertEquals(listOf("COMMENT PARTICIPATING 1"), entries(other))
        assertEquals(listOf("COMMENT AUTHOR 2"), entries(author))
    }

    @Test
    fun `users are told about their assignment, and then about the state`() {
        val (author, assignee) = List(2) { createUser() }
        val issue = createIssue(author, "Text", createProject(author, assignee))
        assign(author, issue, assignee)
        assertEquals(listOf("ASSIGNMENT ASSIGNED 1"), entries(assignee))
        close(author, issue)
        assertEquals(listOf("STATE_CHANGE ASSIGNED 2"), entries(assignee))
        assertFalse(nodes(assignee).single().path("issue").path("isOpen").asBoolean())
        assertEquals(emptyList(), entries(author))
        assign(author, issue, author)
        assertEquals(emptyList(), entries(author))
    }

    @Test
    fun `mentions in new and edited texts notify once`() {
        val (author, bob, eve) = List(3) { createUser() }
        val project = createProject(author, bob, eve)
        val issue = createIssue(author, "Hi @${name(bob)}, not `@${name(eve)}`", project)
        assertEquals(listOf("NEW_ISSUE MENTIONED 1"), entries(bob))
        assertEquals(emptyList(), entries(eve))

        editBody(author, issue, "Hi @${name(bob)} and @${name(eve)}")
        assertEquals(listOf("NEW_ISSUE MENTIONED 1"), entries(bob))
        assertEquals(listOf("MENTION MENTIONED 1"), entries(eve))

        val comment = comment(author, issue, "Text")
        setAll(eve, "DONE")
        editComment(author, comment, "Text for @${name(eve)}")
        assertEquals(listOf("MENTION MENTIONED 1"), entries(eve))
        // [~name] is only a mention in texts from Jira
        setAll(eve, "DONE")
        comment(author, issue, "[~${name(eve)}]")
        assertEquals(emptyList(), entries(eve))
    }

    @Test
    fun `users without READ are not told`() {
        val author = createUser()
        val project = createProject(author)
        val stranger = createUser()
        val issue = createIssue(author, "Hi @${name(stranger)}", project)
        comment(author, issue, "Hi @${name(stranger)}")
        // nothing appears when they can read it later
        grant(project, stranger, "READ")
        assertEquals(emptyList(), entries(stranger))
    }

    // ------------------------------------------------------------------ settings

    @Test
    fun `watching, topics and ignoring a project`() {
        val author = createUser()
        val project = createProject(author)
        val (all, custom, ignore) = List(3) { reader(project) }
        watch(all, project, "ALL")
        watch(custom, project, "CUSTOM", "NEW_ISSUES", "STATE_CHANGES")
        watch(ignore, project, "IGNORE")
        val issue = createIssue(author, "Hi @${name(ignore)}", project)
        assertEquals(listOf("NEW_ISSUE WATCHING 1"), entries(all))
        assertEquals(listOf("NEW_ISSUE WATCHING 1"), entries(custom))
        comment(author, issue, "Text")
        assertEquals(listOf("COMMENT WATCHING 2"), entries(all))
        assertEquals(listOf("NEW_ISSUE WATCHING 1"), entries(custom))
        close(author, issue)
        assertEquals(listOf("STATE_CHANGE WATCHING 3"), entries(all))
        assertEquals(listOf("STATE_CHANGE WATCHING 2"), entries(custom))
        comment(author, issue, "Only for @${name(custom)}")
        assertEquals(listOf("COMMENT MENTIONED 3"), entries(custom))
        assertEquals(emptyList(), entries(ignore))
        assertEquals("CUSTOM", setting(custom, project).text("ownLevel"))
        assertEquals("PARTICIPATING", watch(custom, project, null).text("level"))
    }

    @Test
    fun `the setting of the issue counts first`() {
        val (author, muted) = List(2) { createUser() }
        val project = createProject(author, muted)
        val subscriber = reader(project)
        watch(muted, project, "ALL")
        watch(subscriber, project, "IGNORE")
        val issue = createIssue(author, "Text", project)
        setAll(muted, "DONE")
        watch(muted, issue.id, "IGNORE")
        watch(subscriber, issue.id, "ALL")
        comment(author, issue, "Hi @${name(muted)}")
        assertEquals(emptyList(), entries(muted))
        assertEquals(listOf("COMMENT WATCHING 1"), entries(subscriber))
    }

    @Test
    fun `a component gets the settings of its projects, except IGNORE`() {
        val author = createUser(admin = true)
        val (first, second) = List(2) { createProject(author) }
        val component = createComponent(first, second)
        val user = reader(first, second)
        watch(user, first, "IGNORE")
        assertEquals(Triple("PARTICIPATING", emptyList(), emptySet()), level(user, component))
        watch(user, first, "CUSTOM", "COMMENTS")
        watch(user, second, "CUSTOM", "NEW_ISSUES")
        assertEquals(Triple("CUSTOM", listOf("NEW_ISSUES", "COMMENTS"), setOf(first, second)), level(user, component))
        createIssue(author, "Text", component)
        assertEquals(listOf("NEW_ISSUE WATCHING 1"), entries(user))
        watch(user, second, "ALL")
        assertEquals(Triple("ALL", emptyList(), setOf(second)), level(user, component))
        watch(user, component, "PARTICIPATING")
        createIssue(author, "Text", component)
        assertEquals(1, entries(user).size)
    }

    @Test
    fun `settings of nodes the user cannot read any more do not count`() {
        val author = createUser(admin = true)
        val (first, second) = List(2) { createProject(author) }
        val component = createComponent(first, second)
        val user = reader(first, second)
        watch(user, first, "ALL")
        assertEquals("ALL", level(user, component).first)
        revoke(user)
        grant(second, user, "READ")
        assertEquals(Triple("PARTICIPATING", emptyList(), emptySet()), level(user, component))
        createIssue(author, "Text", component)
        assertEquals(emptyList(), entries(user))

        // an Issue on an unreadable Project and on one the user ignores: nothing lets it through
        watch(user, second, "IGNORE")
        val issue = createIssue(author, "Text", first, second)
        comment(author, issue, "Hi @${name(user)}")
        assertEquals("IGNORE", level(user, issue.id).first)
        assertEquals(emptyList(), entries(user))
    }

    @Test
    fun `the setting of an issue shows what its trackables pass on`() {
        val author = createUser(admin = true)
        val (first, second) = List(2) { createProject(author) }
        val component = createComponent(first)
        val user = reader(first, second)
        val issue = createIssue(author, "Text", component, second).id
        assertEquals(Triple("PARTICIPATING", emptyList(), emptySet()), level(user, issue))
        watch(user, second, "IGNORE")
        assertEquals(Triple("PARTICIPATING", emptyList(), emptySet()), level(user, issue))
        watch(user, component, "IGNORE")
        assertEquals(Triple("IGNORE", emptyList(), setOf(component, second)), level(user, issue))
        watch(user, component, "CUSTOM", "COMMENTS")
        assertEquals(Triple("CUSTOM", listOf("COMMENTS"), setOf(component)), level(user, issue))
        watch(user, component, null)
        watch(user, first, "ALL")
        assertEquals(Triple("ALL", emptyList(), setOf(first)), level(user, issue))
        watch(user, issue, "IGNORE")
        assertEquals(Triple("IGNORE", emptyList(), emptySet()), level(user, issue))
        assertEquals("ALL", watch(user, issue, null).text("level"))
    }

    @Test
    fun `an issue added to another project is new there`() {
        val author = createUser()
        val (first, second) = List(2) { createProject(author) }
        val (watcher, both, mutes) = List(3) { reader(first, second) }
        val issue = createIssue(author, "Text", first)
        watch(watcher, second, "ALL")
        watch(both, second, "PARTICIPATING")
        watch(both, first, "ALL")
        watch(mutes, second, "ALL")
        watch(mutes, issue.id, "IGNORE")
        addTo(author, issue, second)
        assertEquals(listOf("NEW_ISSUE WATCHING 1"), entries(watcher))
        assertEquals(emptyList(), entries(both))
        assertEquals(emptyList(), entries(mutes))
    }

    @Test
    fun `the list of settings`() {
        val user = createUser()
        val projects = List(3) { createProject(user) }
        val issue = createIssue(user, "Text", projects[0])
        projects.forEach { watch(user, it, "ALL") }
        watch(user, issue.id, "IGNORE")
        val all = settings(user)
        assertEquals(4, all.path("totalCount").asInt())
        val names = all.path("nodes").toList().map { it.path("target").text("name") }
        assertEquals(names.sortedBy { it.lowercase() }, names)
        assertEquals(names.subList(1, 3), settings(user, first = 2, skip = 1).path("nodes").toList().map { it.path("target").text("name") })
        val found = settings(user, names[1].uppercase())
        assertEquals(1, found.path("totalCount").asInt())
        assertEquals(projects[0], settings(user, "issue").path("nodes").single().path("target").path("parent").text("id"))

        revoke(user)
        assertEquals(0, settings(user).path("totalCount").asInt())
        assertFailsWith<AssertionFailedError> { setting(user, projects[0]) }
        assertFailsWith<AssertionFailedError> { watch(user, projects[0], "ALL") }
    }

    @Test
    fun `invalid settings are refused`() {
        val user = createUser()
        val project = createProject(user)
        val issue = createIssue(user, "Text", project)
        assertFailsWith<AssertionFailedError> { watch(user, project, "CUSTOM") }
        assertFailsWith<AssertionFailedError> { watch(user, project, "ALL", "COMMENTS") }
        assertFailsWith<AssertionFailedError> { watch(user, project, "CUSTOM", "SYNC_FAILURES") }
        assertFailsWith<AssertionFailedError> { watch(user, issue.id, "PARTICIPATING") }
        assertFailsWith<AssertionFailedError> { watch(user, user.id, "ALL") }
        assertEquals(0, settings(user).path("totalCount").asInt())
    }

    @Test
    fun `null is the same as leaving it out`() {
        val user = createUser()
        val project = createProject(user)
        val input = mapOf("target" to project, "level" to "ALL", "topics" to null)
        mutate(user, "updateNotificationSetting", "notificationSetting { level }", input)
        createIssue(createUser().also { grant(project, it, "READ", "CREATE_ISSUES") }, "Text", project)
        val filter = mapOf("states" to null, "reasons" to null, "kinds" to null, "search" to null)
        assertEquals(listOf("NEW_ISSUE WATCHING 1"), entries(user, filter))
    }

    // ------------------------------------------------------------------ inbox

    @Test
    fun `read, done and unread again`() {
        val (author, other) = List(2) { createUser() }
        val project = createProject(author, other)
        val issues = List(3) { createIssue(author, "Text", project) }
        issues.forEach { comment(other, it, "Text") }
        val ids = nodes(author).map { it.text("id") }
        assertEquals(issues.map { it.id }.reversed(), nodes(author).map { it.path("issue").text("id") })
        assertEquals(2, setState(author, "READ", ids[0]))
        assertEquals(1, setState(author, "DONE", ids[1]))
        assertEquals(listOf(ids[0], ids[2]).toSet(), nodes(author).map { it.text("id") }.toSet())
        assertEquals(listOf(ids[1]), nodes(author, mapOf("states" to listOf("DONE"))).map { it.text("id") })
        // nobody else can change them
        setState(other, "DONE", *ids.toTypedArray())
        assertEquals(1, unread(author))

        assertEquals(2, setState(author, "UNREAD", ids[0]))
        // a new event brings it back and counts from the start
        val comment = comment(other, issues[1], "Text")
        assertEquals(comment, nodes(author).first().text("commentId"))
        assertEquals("COMMENT AUTHOR 1", entries(author).first())
        val marked = mutate(author, "markIssueNotificationsRead", "unreadCount", mapOf("issue" to issues[1].id))
        assertEquals(2, marked.path("unreadCount").asInt())

        val until = nodes(author, mapOf("states" to listOf("UNREAD"))).last().text("updatedAt")
        val rest = mutate(author, "markAllNotificationsRead", "unreadCount", mapOf("until" to until))
        assertEquals(1, rest.path("unreadCount").asInt())
        assertEquals(
            0, mutate(author, "markAllNotificationsRead", "unreadCount", mapOf("until" to OffsetDateTime.now().toString()))
                .path("unreadCount").asInt()
        )
    }

    @Test
    fun `filter and pages`() {
        val (author, other) = List(2) { createUser() }
        val project = createProject(author, other)
        val issues = List(3) { createIssue(author, "Text", project) }
        issues.forEach { comment(other, it, "Text") }
        assign(other, issues[0], author)
        assertEquals(listOf("ASSIGNMENT ASSIGNED 2"), entries(author, mapOf("reasons" to listOf("ASSIGNED"))))
        assertEquals(2, entries(author, mapOf("kinds" to listOf("COMMENT"))).size)
        assertEquals(3, entries(author, mapOf("search" to "iSSu")).size)
        assertEquals(0, entries(author, mapOf("search" to "another")).size)
        val page = inbox(author, first = 1, skip = 1)
        assertEquals(3, page.path("totalCount").asInt())
        assertEquals(issues[2].id, page.path("nodes").single().path("issue").text("id"))
    }

    @Test
    fun `entries disappear with READ and come back`() {
        val (author, other) = List(2) { createUser() }
        val (first, second) = List(2) { createProject(author, other) }
        comment(other, createIssue(author, "Text", first), "Text")
        val shared = createIssue(author, "Text", first, second)
        comment(other, shared, "Text")
        assertEquals(2, unread(author))
        revoke(author)
        assertEquals(listOf(0, 0, 0), listOf(unread(author), inbox(author).path("totalCount").asInt(), entries(author, mapOf("search" to "issue")).size))
        grant(second, author, "READ")
        // only the name of what the user can read is shown
        assertEquals(second, nodes(author).single().path("issue").path("trackable").text("id"))
        grant(first, author, "READ")
        assertEquals(2, unread(author))
    }

    @Test
    fun `admins only see their own inbox`() {
        val (author, other) = List(2) { createUser() }
        val admin = createUser(admin = true)
        val project = createProject(author, other)
        comment(other, createIssue(author, "Text", project), "Hi @${name(admin)}")
        assertEquals(listOf("COMMENT MENTIONED 1"), entries(admin))
        assertEquals(1, unread(admin))
        comment(other, createIssue(author, "Text", project), "Text")
        assertEquals(1, unread(admin))
    }

    @Test
    fun `at most 100 unread notifications are counted`() {
        val (author, other) = List(2) { createUser() }
        val project = createProject(author, other)
        val issue = createIssue(author, "Text", project)
        cypher(
            """
            MATCH (i:Issue {id: ${'$'}issue}) UNWIND range(1, 120) AS number
            CREATE (:UserNotification { id: randomUUID(), key: randomUUID(), userId: ${'$'}user, kind: 'COMMENT', reason: 'AUTHOR', rank: 2,
                state: 'UNREAD', count: 1, onIssue: true, createdAt: datetime(), updatedAt: datetime() })-[:NOTIFICATION_ISSUE]->(i)
            """, "issue" to issue.id, "user" to author.id
        )
        assertEquals(100, unread(author))
        assertEquals(120, inbox(author).path("totalCount").asInt())
    }

    @Test
    fun `old entries, too many entries and those of deleted issues are removed`() {
        val (author, other) = List(2) { createUser() }
        val project = createProject(author, other)
        val issues = List(5) { createIssue(author, "Text", project).also { comment(other, it, "Text") } }
        val ids = nodes(author).map { it.text("id") }.reversed()
        fun age(id: String, days: Long) = cypher(
            "MATCH (n:UserNotification {id: ${'$'}id}) SET n.updatedAt = ${'$'}at",
            "id" to id, "at" to OffsetDateTime.now().minusDays(days)
        )
        fun left() = cypher("MATCH (n:UserNotification {userId: ${'$'}id}) RETURN n.id AS id", "id" to author.id).map { it["id"] }.toSet()
        setState(author, "DONE", ids[0])
        setState(author, "READ", ids[1])
        age(ids[0], 31)
        age(ids[1], 31)
        mutate(createUser(admin = true), "deleteIssue", "id", mapOf("id" to issues[2].id))
        runBlocking { jobs.removeOld() }
        assertEquals(setOf(ids[1], ids[3], ids[4]), left())
        // only the own ones, as other tests have entries, too
        runBlocking { jobs.removeOld(maxPerUser = 2) }
        assertEquals(setOf(ids[3], ids[4]), left())
    }

    @Test
    fun `events at the same time are all counted`() {
        val (author, other) = List(2) { createUser() }
        val project = createProject(author, other)
        val issue = createIssue(author, "Text", project)
        val watchers = List(3) { reader(project) }
        watchers.forEach { watch(it, project, "ALL") }
        val event = IssueEvent(issue.id, NotificationKind.COMMENT, other.id)
        runBlocking(Dispatchers.IO) { List(8) { async { issueNotifier.notify(listOf(event)) } }.awaitAll() }
        assertEquals(listOf("COMMENT AUTHOR 8"), entries(author))
        assertTrue(watchers.all { entries(it) == listOf("COMMENT WATCHING 8") })
    }
}
