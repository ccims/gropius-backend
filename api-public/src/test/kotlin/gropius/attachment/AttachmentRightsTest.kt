package gropius.attachment

import gropius.model.attachment.AttachmentReason
import gropius.model.attachment.AttachmentState
import gropius.service.attachment.AttachmentOperations
import gropius.service.attachment.AttachmentWriter
import gropius.repository.issue.IssueRepository
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.runBlocking
import org.springframework.beans.factory.annotation.Autowired
import tools.jackson.databind.JsonNode
import java.time.Duration
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Who may read an image, and how it gets into an issue */
class AttachmentRightsTest : AttachmentTestBase() {

    @Autowired
    lateinit var operations: AttachmentOperations

    @Autowired
    lateinit var issueRepository: IssueRepository

    private fun boundTo(issue: Issue): Set<String> =
        cypher("MATCH (:Issue {id: \$id})-[:ATTACHMENT]->(a) RETURN a.id AS id", "id" to issue.id).map { it["id"] as String }.toSet()

    private fun attachmentsOf(user: User, issue: Issue): List<String> = graphql(
        user, "query(\$id: ID!) { node(id: \$id) { ... on Issue { attachments { nodes { id } } } } }", mapOf("id" to issue.id)
    ).path("node").path("attachments").path("nodes").toList().map { it.path("id").asString() }

    @Test
    fun `whoever may read the issue may read its image`() {
        val author = createUser()
        val reader = createUser()
        val stranger = createUser()
        val admin = createUser(admin = true)
        val project = createProject(author)
        grant(project, reader, "READ")
        val image = upload(author)
        assertEquals(listOf(200, 404, 404, 200), listOf(author, reader, stranger, admin).map { status(it, image) })

        val issue = createIssue(author, "Look: ${image.markdown}", project)
        assertEquals(listOf(200, 200, 404, 200), listOf(author, reader, stranger, admin).map { status(it, image) })
        assertContentEquals(image.bytes, download(reader, image.id).body())
        assertEquals(listOf(image.id), attachmentsOf(reader, issue))
        assertTrue(attachmentsOf(stranger, issue).isEmpty())

        // in a comment and in edited texts
        val second = upload(author)
        val comment = comment(author, issue, second.markdown)
        val third = upload(author)
        editComment(author, comment, "${second.markdown} <img width=10 src=\"gropius-attachment:${third.id}\">")
        val fourth = upload(author)
        editBody(author, issue, "[file](gropius-attachment:${fourth.id})")
        assertEquals(List(3) { 200 }, listOf(second, third, fourth).map { status(reader, it) })
        assertEquals(setOf(image, second, third, fourth).map { it.id }.toSet(), boundTo(issue))
        // the issue is not changed otherwise
        val body = graphql(reader, "query(\$id: ID!) { node(id: \$id) { ... on Issue { body { body } } } }", mapOf("id" to issue.id))
        assertEquals("[file](gropius-attachment:${fourth.id})", body.path("node").path("body").path("body").asString())
    }

    @Test
    fun `an image that may not be read looks like one that does not exist`() {
        val owner = createUser()
        val stranger = createUser()
        val image = upload(owner)
        createIssue(owner, image.markdown, createProject(owner))
        val missing = UUID.randomUUID().toString()
        for (method in listOf("GET", "HEAD")) {
            val (hidden, absent) = listOf(image.id, missing).map { send(method, "/attachments/$it", stranger.token) }
            assertEquals(absent.statusCode(), hidden.statusCode())
            assertContentEquals(absent.body(), hidden.body())
            assertEquals(absent.headers().map() - "date", hidden.headers().map() - "date")
        }
        fun node(id: String) = graphql(stranger, "query(\$id: ID!) { node(id: \$id) { id } }", mapOf("id" to id)).toString()
        assertEquals(node(missing), node(image.id))
    }

    @Test
    fun `a foreign id in a text gives no access, even if an admin saves the text later`() {
        val owner = createUser()
        val attacker = createUser()
        val admin = createUser(admin = true)
        val image = upload(owner)
        createIssue(owner, image.markdown, createProject(owner))

        val project = createProject(attacker)
        val issue = createIssue(attacker, "a ${image.markdown}", project)
        val comment = comment(attacker, issue, "b ${image.markdown}")
        val edited = comment(attacker, issue, "c")
        editComment(attacker, edited, "c ${image.markdown}")
        editBody(attacker, issue, "a2 ${image.markdown}")
        assertEquals(404, status(attacker, image))

        // the admin may read the image, but did not add it
        editComment(admin, comment, "b, typo corrected ${image.markdown}")
        editBody(admin, issue, "a3 ${image.markdown}")
        comment(admin, issue, "I corrected a typo")
        assertEquals(404, status(attacker, image))
        assertTrue(boundTo(issue).isEmpty() && attachmentsOf(admin, issue).isEmpty())

        // somebody who may use it adds it himself
        comment(admin, issue, image.markdown)
        assertEquals(200, status(attacker, image))
    }

    @Test
    fun `an image can be used in a second issue by everyone who can read it`() {
        val author = createUser()
        val both = createUser()
        val other = createUser()
        val image = upload(author)
        createIssue(author, image.markdown, createProject(author, both))
        createIssue(both, image.markdown, createProject(both, other))
        assertEquals(List(3) { 200 }, listOf(author, both, other).map { status(it, image) })
    }

    @Test
    fun `an issue that moves takes its images along`() {
        val mover = createUser()
        val before = createUser()
        val after = createUser()
        val (first, second) = createProject(mover, before) to createProject(mover, after)
        val image = upload(mover)
        val issue = createIssue(mover, image.markdown, first)
        assertEquals(listOf(200, 404), listOf(before, after).map { status(it, image) })
        mutate(mover, "addIssueToTrackable", "addedToTrackableEvent { id }", mapOf("issue" to issue.id, "trackable" to second))
        assertEquals(listOf(200, 200), listOf(before, after).map { status(it, image) })
        mutate(mover, "removeIssueFromTrackable", "removedFromTrackableEvent { id }", mapOf("issue" to issue.id, "trackable" to first))
        assertEquals(listOf(404, 200), listOf(before, after).map { status(it, image) })
        assertEquals(setOf(image.id), boundTo(issue))
    }

    @Test
    fun `a deleted issue gives no access any more`() {
        val author = createUser()
        val reader = createUser()
        val project = createProject(author, reader)
        val image = upload(author)
        val issue = createIssue(author, image.markdown, project)
        val copy = createIssue(author, image.markdown, project)
        mutate(author, "deleteIssue", "id", mapOf("id" to issue.id))
        assertEquals(200, status(reader, image))
        mutate(author, "deleteIssue", "id", mapOf("id" to copy.id))
        assertEquals(listOf(200, 404), listOf(author, reader).map { status(it, image) })
    }

    /** Texts that a program reading Markdown may take for code, a comment or something too large to look at */
    @Test
    fun `an image counts wherever it is in the text`() {
        val user = createUser()
        val reader = createUser()
        val project = createProject(user, reader)
        val texts = listOf<(Image) -> String>(
            { "```npm test``` fails\n\n${it.markdown}" },
            { "It`s broken. ${it.markdown} That`s all" },
            { "- item\n\n  ```\n  code\n    ```\n\n${it.markdown}" },
            { "`<!--` starts a comment\n\n${it.markdown}\n\nand `-->` ends it" },
            { "\\`not code ${it.markdown} \\`" },
            { "\u001b[31m[ERROR]\u001b[0m [main] a[0][1]: [x](\n".repeat(60) + it.markdown },
            { "![a][1]\n\n[1]: gropius-attachment:${it.id}" },
            { "![a](gropius-attachment:${it.id} (title))" },
            { "![a](\ngropius-attachment:${it.id})" },
            { "`${it.markdown}`" }
        )
        val images = texts.map { text -> upload(user).also { createIssue(user, text(it), project) } }
        assertEquals(List(texts.size) { 200 }, images.map { status(reader, it) })
        cleanUpAfter(Duration.ofDays(1000))
        assertEquals(List(texts.size) { 200 }, images.map { status(reader, it) })
    }

    @Test
    fun `broken references bind nothing`() {
        val user = createUser()
        val image = upload(user)
        val issue = createIssue(user, "![x](gropius-attachment:${image.id.uppercase()}) ![x](gropius-attachment:x) ${image.id}", createProject(user))
        comment(user, issue, "![x](gropius-attachment:${UUID.randomUUID()})")
        assertTrue(boundTo(issue).isEmpty())
    }

    @Test
    fun `saving a text says which of its images are not available`() {
        val user = createUser()
        val stranger = createUser()
        val project = createProject(user, stranger)
        val (usable, removed) = upload(user) to upload(user)
        cypher("MATCH (a:Attachment {id: \$id}) SET a.state = 'REMOVED', a.removedAt = datetime(), a.contentRemoved = false", "id" to removed.id)
        val foreign = upload(createUser())
        val waiting = Image(runBlocking { operations.createPending("a.png", null) }.id, png())
        val imsProject = UUID.randomUUID().toString().also { syncLink(waiting, it, owned = false) }
        val gone = UUID.randomUUID().toString()
        val text = "${usable.markdown} ${removed.markdown} ${foreign.markdown} ![x](gropius-attachment:$gone)"
        val missing = setOf(removed.id, foreign.id, gone)
        val field = "unavailableAttachments"
        fun JsonNode.missing() = path(field).also { assertTrue(it.isArray) }.toList().map { it.asString() }.also { assertEquals(it.size, it.toSet().size) }.toSet()

        val issue = createIssue(user, "x", project)
        assertEquals(emptySet(), mutate(user, "updateBody", "body { $field }", mapOf("id" to issue.bodyId, "body" to usable.markdown)).path("body").missing())
        assertEquals(missing, mutate(user, "updateBody", "body { $field }", mapOf("id" to issue.bodyId, "body" to text)).path("body").missing())
        val comment = mutate(user, "createIssueComment", "issueComment { id $field }", mapOf("issue" to issue.id, "body" to text)).path("issueComment")
        assertEquals(missing, comment.missing())
        val edit = mapOf("id" to comment.path("id").asString(), "body" to "$text!")
        assertEquals(missing, mutate(user, "updateIssueComment", "issueComment { $field }", edit).path("issueComment").missing())
        val created = createIssue(user, text, project)
        fun ask(who: User) = graphql(who, "query(\$id: ID!) { node(id: \$id) { ... on Issue { body { $field } } } }", mapOf("id" to created.id)).path("node").path("body")
        assertEquals(missing, ask(user).missing())
        assertEquals(missing, ask(stranger).missing())

        // the content of a tracker's image comes later
        cypher("MATCH (i:Issue {id: \$id})-[:BODY]->(b) SET i.bodyBody = \$text, b.bodyProvenanceKind = 'IMPORTED'", "id" to created.id, "text" to waiting.markdown)
        runBlocking { operations.bind(issueRepository.findById(created.id).awaitSingle(), AttachmentWriter.Sync(imsProject, listOf(waiting.id), emptyMap())) }
        assertEquals(emptySet(), ask(stranger).missing())
        // a deleted comment has no text
        mutate(user, "deleteIssueComment", "issueComment { id }", mapOf("id" to comment.path("id").asString()))
        val deleted = graphql(user, "query(\$id: ID!) { node(id: \$id) { ... on IssueComment { $field } } }", mapOf("id" to comment.path("id").asString()))
        assertEquals(emptySet(), deleted.path("node").missing())
    }

    @Test
    fun `the sync may bind only what its project knows`() {
        val user = createUser()
        val reader = createUser()
        val issue = createIssue(user, "x", createProject(user, reader))
        val (known, unknown) = upload(user) to upload(user)
        val imsProject = UUID.randomUUID().toString()
        syncLink(known, imsProject, owned = false)
        syncLink(unknown, "another project", owned = false)
        // a text written by a sync, as api-sync does it
        cypher(
            "MATCH (i:Issue {id: \$id})-[:BODY]->(b) SET i.bodyBody = \$text, b.bodyProvenanceKind = 'IMPORTED'",
            "id" to issue.id, "text" to known.markdown + unknown.markdown
        )
        // a user's comment does not decide about the references of the sync
        comment(user, issue, "hello")
        assertTrue(boundTo(issue).isEmpty())
        runBlocking { operations.bind(issueRepository.findById(issue.id).awaitSingle(), AttachmentWriter.Sync(imsProject, listOf(known.id, unknown.id), emptyMap())) }
        assertEquals(setOf(known.id), boundTo(issue))
        assertEquals(listOf(200, 404), listOf(known, unknown).map { status(reader, it) })
    }

    @Test
    fun `graphql shows the attachment and the limits`() {
        val user = createUser()
        val image = upload(user)
        val fields = "id name state reason sourceUrl contentType size sha256 width height createdAt unreferencedSince createdBy { id } issues { nodes { id } }"
        fun node() = graphql(user, "query(\$id: ID!) { node(id: \$id) { ... on Attachment { $fields } } }", mapOf("id" to image.id)).path("node")
        assertEquals(user.id, node().path("createdBy").path("id").asString())
        val issue = createIssue(user, image.markdown, createProject(user))
        // in this second project the user has no rights, so the issue must not show up
        createIssue(createUser(admin = true), image.markdown, createProject(createUser()))
        assertEquals(listOf(issue.id), node().path("issues").path("nodes").toList().map { it.path("id").asString() })
        // the page of an attachment in the frontend
        val page = graphql(
            user, """query(${'$'}id: ID!) { node(id: ${'$'}id) { ... on Attachment { name size width height
            issues(first: 10) { nodes { id title trackables(first: 1) { nodes { id name } } } } } } }""", mapOf("id" to image.id)
        ).path("node")
        assertEquals("Issue", page.path("issues").path("nodes").single().path("title").asString())
        assertEquals(1, page.path("issues").path("nodes").single().path("trackables").path("nodes").size())
        assertEquals("STORED", node().path("state").asString())
        assertEquals(image.bytes.size, node().path("size").asInt())
        val limits = graphql(user, "{ attachmentLimits { maxBytes contentTypes } }").path("attachmentLimits")
        assertEquals(1_000_000, limits.path("maxBytes").asInt())
        assertEquals(listOf("image/png", "image/jpeg", "image/gif", "image/webp"), limits.path("contentTypes").toList().map { it.asString() })
    }

    @Test
    fun `an attachment without content says so to readers only`() {
        val user = createUser()
        val pending = runBlocking { operations.createPending("a.png", "https://tracker.example.org/a.png") }
        assertNull(runBlocking { operations.createPending("a.png", "javascript:alert(1)") }.sourceUrl)
        val issue = createIssue(user, "x", createProject(user))
        cypher(
            "MATCH (i:Issue {id: \$i}), (a:Attachment {id: \$a}) CREATE (i)-[:ATTACHMENT]->(a)-[:_ATTACHMENT {READ: true}]->(i)",
            "i" to issue.id, "a" to pending.id
        )
        fun check(state: String, reason: String?) {
            val response = download(user, pending.id)
            assertEquals(409, response.statusCode())
            val json = response.json()
            assertEquals(listOf("NO_CONTENT", state), listOf("code", "state").map { json.path(it).asString() })
            assertEquals(reason, json.path("reason").takeUnless { it.isNull }?.asString())
            assertEquals("https://tracker.example.org/a.png", json.path("sourceUrl").asString())
            assertEquals(404, download(createUser(), pending.id).statusCode())
        }
        check("PENDING", null)
        runBlocking { operations.markMissing(pending.id, AttachmentReason.TOO_LARGE, null) }
        check("MISSING", "TOO_LARGE")
        val bytes = png()
        assertEquals(AttachmentState.STORED, runBlocking { operations.store(pending.id, bytes.asFlow()) }.state)
        assertContentEquals(bytes, download(user, pending.id).body())
    }
}
