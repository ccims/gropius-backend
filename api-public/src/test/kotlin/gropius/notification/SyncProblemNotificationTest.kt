package gropius.notification

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.OffsetDateTime
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Problems of the sync: who is told, when again, and when the entries end
 */
class SyncProblemNotificationTest : NotificationTestBase() {

    /** A user who manages the sync of [projects] */
    private fun manager(vararg projects: String) =
        createUser().also { user -> projects.forEach { grant(it, user, "READ", "MANAGE_IMS") } }

    private fun projectNames(user: User) = nodes(user).flatMap { it.path("imsProjects").toList() }.map { it.text("id") }.toSet()

    @Test
    fun `who manages an IMSProject is told after five minutes, until the problem is solved`() {
        val project = createProject()
        val (manager, reader) = manager(project) to reader(project)
        val repository = createIMSProject(project)
        report(repository, "CONFIG_INVALID", minutes = 4)
        check()
        assertEquals(emptyList(), entries(manager))
        report(repository, "CONFIG_INVALID", minutes = 6)
        // only shown on the Sync page
        report(repository, "UNKNOWN_CODE", minutes = 6)
        check()
        assertEquals(listOf("CONFIG_INVALID RESPONSIBLE"), entries(manager))
        assertEquals(emptyList(), entries(reader))
        val entry = nodes(manager).single()
        assertEquals("SYNC_PROBLEM", entry.text("kind"))
        assertEquals(2, entry.path("openProblems").asInt())
        assertEquals(repository.id, entry.path("imsProjects").toList().single().text("id"))
        // the IMS cannot be read
        assertEquals(project, entry.path("imsProjects").toList().single().path("parent").text("id"))
        assertTrue(entry.path("issue").isNull && entry.path("actor").isNull)

        resolve(repository, "CONFIG_INVALID")
        check()
        assertEquals(emptyList(), entries(manager))
        val done = nodes(manager, mapOf("states" to listOf("DONE"))).single()
        assertFalse(done.path("resolvedAt").isNull)
        assertEquals(repository.id, done.path("imsProjects").toList().single().text("id"))

        report(repository, "CONFIG_INVALID")
        check()
        assertEquals(1, unread(manager))
        assertTrue(nodes(manager).single().path("resolvedAt").isNull)
    }

    @Test
    fun `what happens on the same day is told a day later`() {
        val project = createProject()
        val manager = manager(project)
        val repository = createIMSProject(project)
        report(repository, "MAPPING_INVALID")
        check()
        setAll(manager, "DONE")
        // nothing new: never again
        check(hours = 30)
        assertEquals(0, unread(manager))

        report(repository, "MAPPING_INVALID", minutes = 5)
        check()
        assertEquals(0, unread(manager))
        check(hours = 25)
        assertEquals(1, unread(manager))
        setAll(manager, "READ")
        check(hours = 60)
        assertEquals(0, unread(manager))
    }

    @Test
    fun `who has not read the entry is not told again about what it already shows`() {
        val project = createProject()
        val manager = manager(project)
        val repository = createIMSProject(project)
        report(repository, "MAPPING_INVALID")
        check()
        report(repository, "MAPPING_INVALID", minutes = 5)
        check()
        setAll(manager, "READ")
        check(hours = 30)
        assertEquals(0, unread(manager))
    }

    @Test
    fun `another project of the IMS with the same problem is told a day later`() {
        val (first, second) = List(2) { createProject() }
        val manager = manager(first, second)
        val a = createIMSProject(first)
        val b = createIMSProject(second, a.imsId)
        status(a, cycle = 1, success = 90, failures = 90, error = "HTTP 502")
        status(b, cycle = 1, success = 1)
        check()
        assertEquals(listOf("SYNC_FAILING RESPONSIBLE"), entries(manager))
        assertTrue(nodes(manager).single().path("openProblems").isNull)
        setAll(manager, "READ")
        status(b, cycle = 1, success = 90, failures = 90, error = "HTTP 502")
        check()
        assertEquals(0, unread(manager))
        val later = OffsetDateTime.now().plusHours(25)
        for (project in listOf(a, b)) status(project, cycle = 1, success = 90, failures = 90, error = "HTTP 502", now = later)
        check(hours = 25)
        assertEquals(1, unread(manager))
        assertEquals(setOf(a.id, b.id), projectNames(manager))
        // one of them works again
        status(a, cycle = 1, success = 1, now = later)
        check(hours = 25)
        assertEquals(setOf(b.id), projectNames(manager))
    }

    @Test
    fun `old problems are not told`() {
        val project = createProject()
        val manager = manager(project)
        val repository = createIMSProject(project)
        report(repository, "CONFIG_INVALID", minutes = Duration.ofDays(8).toMinutes())
        check()
        assertEquals(emptyList(), entries(manager))
        report(repository, "MAPPING_INVALID", minutes = Duration.ofDays(6).toMinutes())
        check()
        assertEquals(listOf("MAPPING_INVALID RESPONSIBLE"), entries(manager))
    }

    @Test
    fun `an IMS that does not accept the account gives one entry`() {
        val (first, second) = List(2) { createProject() }
        val manager = manager(first, second)
        val onlyFirst = manager(first)
        val a = createIMSProject(first)
        val b = createIMSProject(second, a.imsId)
        listOf(a, b).forEach { report(it, "AUTH_FAILED") }
        check()
        assertEquals(listOf("AUTH_FAILED RESPONSIBLE"), entries(manager))
        assertEquals(setOf(a.id, b.id), projectNames(manager))
        assertEquals(2, nodes(manager).single().path("openProblems").asInt())
        assertEquals(setOf(a.id), projectNames(onlyFirst))
        assertEquals(1, nodes(onlyFirst).single().path("openProblems").asInt())
    }

    // ------------------------------------------------------------------ owner of the account

    @Test
    fun `the owner of the account is told without the names of what they cannot read`() {
        val project = createProject()
        val repository = createIMSProject(project)
        val owner = createUser()
        useAccountOf(owner, repository)
        report(repository, "AUTH_FAILED")
        // only for this problem
        report(repository, "CONFIG_INVALID")
        check()
        assertEquals(listOf("AUTH_FAILED RESPONSIBLE"), entries(owner))
        assertEquals(1, unread(owner))
        val entry = nodes(owner).single()
        assertEquals(0, entry.path("imsProjects").size())
        assertTrue(entry.path("openProblems").isNull && entry.path("issue").isNull)
        val name = cypher("MATCH (p:IMSProject {id: ${'$'}id}) RETURN p.name AS name", "id" to repository.id).single()["name"]
        assertFalse(name as String in inbox(owner).toString())
        assertEquals(emptyList(), entries(owner, mapOf("search" to "repository")))
        assertEquals(1, setState(owner, "UNREAD", entry.text("id")))

        // who can read it sees the name
        grant(project, owner, "READ")
        assertEquals(repository.id, nodes(owner).single().path("imsProjects").toList().single().text("id"))
        assertEquals(1, entries(owner, mapOf("search" to "repository")).size)
        revoke(owner)

        resolve(repository, "AUTH_FAILED")
        check()
        assertEquals(emptyList(), entries(owner))
        assertEquals(1, entries(owner, mapOf("states" to listOf("DONE"))).size)
    }

    @Test
    fun `who does not own the account any more does not see the entry`() {
        val repository = createIMSProject(createProject())
        val (owner, successor) = List(2) { createUser() }
        useAccountOf(owner, repository)
        report(repository, "AUTH_FAILED")
        check()
        assertEquals(1, unread(owner))
        useAccountOf(successor, repository)
        assertEquals(0, unread(owner))
        assertEquals(emptyList(), entries(owner))
        assertEquals(emptyList(), entries(successor))
    }

    @Test
    fun `managers and watchers who lose READ do not see the entry`() {
        val project = createProject()
        val (manager, watcher) = manager(project) to reader(project)
        val repository = createIMSProject(project)
        watch(watcher, repository.id, "CUSTOM", "SYNC_FAILURES")
        report(repository, "AUTH_FAILED")
        check()
        assertEquals(listOf("AUTH_FAILED RESPONSIBLE"), entries(manager))
        assertEquals(listOf("AUTH_FAILED WATCHING"), entries(watcher))
        listOf(manager, watcher).forEach {
            revoke(it)
            assertEquals(0, unread(it))
            assertEquals(emptyList(), entries(it))
        }
    }

    @Test
    fun `the owner of the account can only ignore what they can read`() {
        val project = createProject()
        val repository = createIMSProject(project)
        val owner = reader(project)
        useAccountOf(owner, repository)
        watch(owner, repository.id, "IGNORE")
        report(repository, "AUTH_FAILED")
        check()
        assertEquals(emptyList(), entries(owner))
        // the setting stays, but nobody could remove it now
        revoke(owner)
        report(repository, "AUTH_FAILED", minutes = 5)
        check()
        assertEquals(listOf("AUTH_FAILED RESPONSIBLE"), entries(owner))
    }

    // ------------------------------------------------------------------ issues

    @Test
    fun `who made a refused change is told, managers get one entry`() {
        val (author, other) = List(2) { createUser() }
        val project = createProject(author, other)
        val manager = manager(project)
        val repository = createIMSProject(project)
        val (issue, second) = List(2) { createIssue(other, "Text", project) }
        comment(author, issue, "Refused")
        for (it in listOf(issue, second)) report(repository, "WRITE_REJECTED", it, minutes = 0, now = OffsetDateTime.now().plusSeconds(1))
        // changed after the problem was reported
        Thread.sleep(1100)
        comment(other, issue, "Later")
        setAll(author, "DONE")
        setAll(other, "DONE")
        check(hours = 1)
        assertEquals(listOf("WRITE_REJECTED PARTICIPATING"), entries(author))
        val entry = nodes(author).single()
        assertEquals(issue.id, entry.path("issue").text("id"))
        assertEquals(repository.id, entry.path("imsProjects").toList().single().text("id"))
        assertEquals(listOf(second.id), nodes(other).map { it.path("issue").text("id") })
        assertEquals(listOf("WRITE_REJECTED RESPONSIBLE"), entries(manager))
        assertTrue(nodes(manager).single().path("issue").isNull)
        assertEquals(2, nodes(manager).single().path("openProblems").asInt())
    }

    @Test
    fun `with many problems in a day only managers are told`() {
        val author = createUser()
        val project = createProject(author)
        val manager = manager(project)
        val repository = createIMSProject(project)
        val issue = createIssue(author, "Text", project)
        // old ones do not count
        repeat(30) { report(repository, "NATIVE_DELETED", issue, minutes = Duration.ofDays(3).toMinutes()) }
        report(repository, "NATIVE_DELETED", issue)
        check()
        assertEquals(listOf("NATIVE_DELETED PARTICIPATING"), entries(author))
        repeat(21) { report(repository, "WRITE_REJECTED", issue) }
        check()
        assertEquals(1, entries(author).size)
        assertEquals(setOf("NATIVE_DELETED RESPONSIBLE", "WRITE_REJECTED RESPONSIBLE"), entries(manager).toSet())
    }

    @Test
    fun `a manager with an entry for each issue gets no other one`() {
        val manager = createUser()
        val project = createProject(manager)
        grant(project, manager, "MANAGE_IMS")
        val repository = createIMSProject(project)
        val issue = createIssue(manager, "Text", project)
        report(repository, "NATIVE_DELETED", issue)
        check()
        assertEquals(listOf(issue.id), nodes(manager).map { it.path("issue").text("id") })

        // but one if there is an Issue they were not told about
        val muted = createIssue(manager, "Text", project)
        watch(manager, muted.id, "IGNORE")
        report(repository, "NATIVE_DELETED", muted)
        check()
        assertEquals(setOf(issue.id, null), nodes(manager).map { it.path("issue").path("id").let { id -> if (id.isMissingNode) null else id.asString() } }.toSet())
    }

    // ------------------------------------------------------------------ settings

    @Test
    fun `the setting for an IMSProject counts before the one for the IMS`() {
        val project = createProject()
        val repository = createIMSProject(project)
        val (watcher, muted) = reader(project) to manager(project)
        // to set something for the IMS, they need to read it
        cypher(
            """
            MATCH (i:IMS {id: ${'$'}ims}) MATCH (u:GropiusUser) WHERE u.id IN ${'$'}users
            CREATE (p:IMSPermission:NodePermission:BasePermission:NamedNode:BaseNode:Node
                {id: randomUUID(), name: 'p', description: '', entries: ['READ'], allUsers: false})
            CREATE (p)-[:NODE]->(i) CREATE (u)-[:PERMISSION]->(p)
            """, "ims" to repository.imsId, "users" to listOf(watcher.id, muted.id)
        )
        watch(watcher, repository.imsId, "CUSTOM", "SYNC_FAILURES")
        watch(muted, repository.imsId, "IGNORE")
        assertEquals(Triple("CUSTOM", listOf("SYNC_FAILURES"), setOf(repository.imsId)), level(watcher, repository.id))
        report(repository, "CONFIG_INVALID")
        report(repository, "PROJECTION_INVALID")
        check()
        assertEquals(listOf("CONFIG_INVALID WATCHING"), entries(watcher))
        assertEquals(repository.imsId, nodes(watcher).single().path("imsProjects").toList().single().path("parent").text("id"))
        assertEquals(emptyList(), entries(muted))

        watch(watcher, repository.id, "IGNORE")
        watch(muted, repository.id, "PARTICIPATING")
        report(repository, "MAPPING_INVALID")
        check()
        assertEquals(1, entries(watcher).size)
        assertEquals(listOf("MAPPING_INVALID RESPONSIBLE"), entries(muted))
    }

    // ------------------------------------------------------------------ status

    @Test
    fun `a service that does not run is told once for the IMS`() {
        val project = createProject()
        val manager = manager(project)
        val a = createIMSProject(project)
        val b = createIMSProject(project, a.imsId)
        status(a, cycle = 200, success = 200)
        status(b, cycle = 10, success = 10)
        check()
        assertEquals(emptyList(), entries(manager))
        status(b, cycle = 130, success = 130)
        check()
        assertEquals(listOf("SYNC_STALE RESPONSIBLE"), entries(manager))
        assertEquals(setOf(a.id, b.id), projectNames(manager))
        listOf(a, b).forEach { status(it, cycle = 1, success = 1) }
        check()
        assertEquals(emptyList(), entries(manager))
    }

    // ------------------------------------------------------------------ actions and jobs

    @Test
    fun `who requested a sync action is told when it fails, each time`() {
        val project = createProject()
        val (requester, manager) = manager(project) to manager(project)
        val repository = createIMSProject(project)
        fun fail() = cypher(
            """
            CREATE (:SyncAction { id: randomUUID(), projectId: ${'$'}project, kind: 'RESYNC', requestedById: ${'$'}user,
                requestedAt: datetime(), completedAt: datetime(), state: 'FAILED' })
            """, "project" to repository.id, "user" to requester.id
        )
        fail()
        check()
        assertEquals(listOf("SYNC_ACTION_FAILED REQUESTED"), entries(requester))
        assertEquals(emptyList(), entries(manager))
        setAll(requester, "DONE")
        check()
        assertEquals(0, unread(requester))
        fail()
        check()
        assertEquals(1, unread(requester))
    }

    @Test
    fun `an error with one project does not stop the others`() {
        val (broken, project) = List(2) { createProject() }
        val manager = manager(project)
        manager(broken).also { user ->
            // cannot be read by the notifier
            cypher(
                "MATCH (u:GropiusUser {id: ${'$'}user}) MATCH (t:IMSProject {id: ${'$'}target}) " +
                        "CREATE (u)-[:NOTIFICATION_SETTING {level: 'WRONG', topics: []}]->(t)",
                "user" to user.id, "target" to createIMSProject(broken).also { report(it, "CONFIG_INVALID") }.id
            )
        }
        val repository = createIMSProject(project)
        report(repository, "CONFIG_INVALID")
        status(repository, cycle = 200, success = 200)
        check()
        assertEquals(setOf("CONFIG_INVALID RESPONSIBLE", "SYNC_STALE RESPONSIBLE"), entries(manager).toSet())
        cypher("MATCH (:GropiusUser)-[s:NOTIFICATION_SETTING {level: 'WRONG'}]->() DELETE s")
    }

    @Test
    fun `only one of several instances runs a job`() {
        val project = createProject()
        val manager = manager(project)
        val repository = createIMSProject(project)
        fun runAll() = runBlocking(Dispatchers.IO) { List(5) { async { jobs.checkSync(Duration.ofMinutes(5)) } }.awaitAll() }
        cypher("MATCH (j:NotificationJob {key: 'sync'}) DELETE j")
        runAll()
        report(repository, "CONFIG_INVALID")
        runAll()
        assertEquals(emptyList(), entries(manager))
        cypher("MATCH (j:NotificationJob {key: 'sync'}) SET j.runAt = j.runAt - duration('PT5M')")
        runAll()
        assertEquals(listOf("CONFIG_INVALID RESPONSIBLE"), entries(manager))
    }
}
