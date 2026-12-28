package gropius.attachment

import gropius.model.attachment.AttachmentReason
import gropius.model.attachment.AttachmentState.PENDING
import gropius.model.attachment.AttachmentState.REMOVED
import gropius.model.attachment.AttachmentState.STORED
import gropius.repository.issue.IssueRepository
import gropius.service.attachment.AttachmentError
import gropius.service.attachment.AttachmentException
import gropius.service.attachment.AttachmentWriter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.springframework.beans.factory.annotation.Autowired
import tools.jackson.databind.JsonNode
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A person removes an image at once */
class AttachmentRemovalTest : AttachmentTestBase() {

    @Autowired
    lateinit var issueRepository: IssueRepository

    private val month = Duration.ofDays(30)

    private fun removeRaw(user: User, id: String): JsonNode = graphqlRaw(
        user, "mutation(\$id: ID!) { removeAttachment(input: { attachment: \$id }) { attachment { id state sourceUrl } } }", mapOf("id" to id)
    )

    private fun remove(user: User, image: Image) {
        val answer = removeRaw(user, image.id)
        assertEquals(0, answer.path("errors").size(), "$answer")
        assertEquals("REMOVED", answer.path("data").path("removeAttachment").path("attachment").path("state").asString())
    }

    /** What the frontend asks before it offers the action: `null` = not allowed, else whether a tracker has the image */
    private fun removal(user: User, image: Image): Boolean? = graphql(
        user, "query(\$id: ID!) { node(id: \$id) { ... on Attachment { removal { isOnIMS } } } }", mapOf("id" to image.id)
    ).path("node").path("removal").let { if (it.isObject) it.path("isOnIMS").asBoolean() else null }

    /** @return whether the user was allowed to; the image is there or gone accordingly, and [removal] agreed */
    private fun tryToRemove(user: User, image: Image): Boolean {
        val offered = removal(user, image) != null
        val answer = removeRaw(user, image.id)
        val done = answer.path("errors").size() == 0
        assertEquals(offered, done, "$answer")
        assertEquals(if (done) REMOVED else STORED, state(image))
        assertEquals(!done, objectExists(image.id))
        return done
    }

    private fun assertShownAsRemoved(user: User, image: Image) {
        val response = download(user, image.id)
        assertEquals(409, response.statusCode())
        assertEquals("no-store", response.headers().firstValue("Cache-Control").get())
        assertEquals(listOf("NO_CONTENT", "REMOVED"), listOf("code", "state").map { response.json().path(it).asString() })
        assertTrue(response.json().path("sourceUrl").isNull, "no link to the same image elsewhere")
    }

    @Test
    fun `who may remove an image`() {
        val author = createUser()
        val moderator = createUser()
        val manager = createUser()
        val reader = createUser()
        val stranger = createUser()
        val admin = createUser(admin = true)
        val project = createProject(author)
        grant(project, moderator, "READ", "MODERATOR")
        grant(project, manager, "READ", "COMMENT", "MANAGE_ISSUES")
        grant(project, reader, "READ")
        fun allowed(vararg users: User) = users.map { user ->
            tryToRemove(user, upload(author).also { createIssue(author, it.markdown, project) })
        }
        assertEquals(
            listOf(true, true, false, false, false, true), allowed(author, moderator, manager, reader, stranger, admin)
        )
        // the same as for the comments of others
        val issue = createIssue(author, "x", project)
        val comments = listOf(moderator, manager, reader).map {
            graphqlRaw(it, "mutation(\$id: ID!) { deleteIssueComment(input: { id: \$id }) { __typename } }", mapOf("id" to comment(author, issue, "y")))
        }
        assertEquals(listOf(true, false, false), comments.map { it.path("errors").size() == 0 })

        // in no text yet: only the uploader can see it
        assertEquals(listOf(false, true), listOf(moderator, author).map { tryToRemove(it, upload(author)) })
        assertTrue(tryToRemove(admin, upload(author)))
    }

    @Test
    fun `an image in several issues`() {
        val author = createUser()
        val first = createUser()
        val both = createUser()
        val (here, there) = createProject(author, first, both) to createProject(author, both)
        fun shared() = upload(author).also { createIssue(author, it.markdown, here); createIssue(author, it.markdown, there) }

        // the answer is the same as for a reader without the right: that there is another issue is not told
        val image = shared()
        val refused = removeRaw(first, image.id)
        assertFalse(tryToRemove(first, image))
        val reader = createUser().also { grant(here, it, "READ") }
        assertEquals(removeRaw(reader, image.id), refused)
        assertTrue(tryToRemove(both, image))
        assertTrue(tryToRemove(author, shared()))
        assertTrue(tryToRemove(createUser(admin = true), shared()))

        // moderating an own issue with the image of somebody else gives no right on it
        val theirs = upload(author).also { createIssue(author, it.markdown, here) }
        val copier = createUser().also { grant(here, it, "READ") }
        createIssue(copier, theirs.markdown, createProject(copier))
        assertFalse(tryToRemove(copier, theirs))

        // an issue that dropped the image counts until its readers have lost access
        val dropped = upload(author).also { createIssue(author, it.markdown, here) }
        val old = createIssue(author, dropped.markdown, there)
        editBody(author, old, "without")
        cleanup()
        assertFalse(tryToRemove(first, dropped))
        cleanUpAfter(month + Duration.ofMinutes(1))
        assertTrue(tryToRemove(first, dropped))
    }

    @Test
    fun `an image that cannot be read is like an unknown one`() {
        val author = createUser()
        val stranger = createUser()
        val image = upload(author).also { createIssue(author, it.markdown, createProject(author)) }
        val unknown = removeRaw(stranger, UUID.randomUUID().toString())
        assertTrue(unknown.path("errors").size() > 0)
        assertEquals(unknown, removeRaw(stranger, image.id))
        assertEquals(unknown, removeRaw(stranger, "x' OR 1=1"))
        assertEquals(unknown, removeRaw(createUser(), upload(author).id))
        // also after it was removed
        remove(author, image)
        assertEquals(unknown, removeRaw(stranger, image.id))
        assertEquals(404, status(stranger, image))
        assertNull(removal(stranger, image))
    }

    @Test
    fun `nobody gets a removed image, and the texts stay`() {
        val author = createUser()
        val reader = createUser()
        val project = createProject(author, reader)
        val image = upload(author)
        val issue = createIssue(author, "see ${image.markdown}", project)
        val other = createIssue(author, image.markdown, project)
        val known = download(reader, image.id)
        assertEquals("private, no-cache", known.headers().firstValue("Cache-Control").get())
        val etag = known.headers().firstValue("ETag").get()
        fun cached(user: User) = send("GET", "/attachments/${image.id}", user.token, null, "If-None-Match" to etag).statusCode()
        assertEquals(304, cached(reader))

        remove(reader, image)
        assertFalse(objectExists(image.id))
        for (user in listOf(author, reader, createUser(admin = true))) {
            assertShownAsRemoved(user, image)
            assertEquals(409, cached(user), "a browser that has the image must not show it")
            assertEquals(409, send("HEAD", "/attachments/${image.id}", user.token).statusCode())
            assertNull(removal(user, image))
        }
        fun body(issue: Issue) = graphql(
            reader, "query(\$id: ID!) { node(id: \$id) { ... on Issue { body { body unavailableAttachments } } } }", mapOf("id" to issue.id)
        ).path("node").path("body")
        assertEquals("see ${image.markdown}", body(issue).path("body").asString())
        // whoever saves the text again need not be told each time, the text says it
        assertEquals(0, body(issue).path("unavailableAttachments").size())
        editBody(author, other, "again ${image.markdown}")
        val copy = createIssue(author, image.markdown, project)
        assertShownAsRemoved(reader, image)
        assertEquals(0, body(copy).path("unavailableAttachments").size())

        // once more is no error, and it stays like this as long as a text has it
        remove(author, image)
        cleanUpAfter(Duration.ofDays(400))
        assertShownAsRemoved(reader, image)
        val removedBy = cypher("MATCH (a:Attachment {id: \$id}) RETURN a.removedBy AS id", "id" to image.id).single()["id"]
        assertEquals(reader.id, removedBy)
        // the same picture can be uploaded again on purpose, as another image
        val again = upload(author, image.bytes)
        assertEquals(listOf(200, 409), listOf(again, image).map { status(author, it) })
    }

    @Test
    fun `the node goes when nothing refers to it any more`() {
        val author = createUser()
        val image = upload(author)
        val issue = createIssue(author, image.markdown, createProject(author))
        val draft = upload(author)
        listOf(image, draft).forEach { remove(author, it) }
        editBody(author, issue, "without")
        cleanup()
        assertEquals(listOf(REMOVED, REMOVED), listOf(image, draft).map(::state))
        cleanUpAfter(Duration.ofHours(2))
        assertEquals(listOf(REMOVED, null), listOf(image, draft).map(::state))
        cleanUpAfter(month + Duration.ofMinutes(1))
        assertNull(state(image))
    }

    @Test
    fun `without an answer of the storage the image is blocked, and deleted later`() {
        val author = createUser()
        val image = upload(author)
        createIssue(author, image.markdown, createProject(author))
        for (failure in listOf<suspend () -> Unit>(
            { throw AttachmentException(AttachmentError.STORAGE_UNAVAILABLE, "gone") }, { error("unexpected") }, { awaitCancellation() }
        )) {
            blobs.onDelete = failure
            remove(author, image)
            assertTrue(objectExists(image.id))
            assertShownAsRemoved(author, image)
        }
        blobs.onDelete = { throw AttachmentException(AttachmentError.STORAGE_UNAVAILABLE, "gone") }
        assertFailsWith<AttachmentException> { cleanup() }
        assertTrue(objectExists(image.id))
        blobs.onDelete = {}
        cleanup()
        assertFalse(objectExists(image.id))
        assertShownAsRemoved(author, image)
    }

    @Test
    fun `what a person removed is deleted even if the clean-up does not trust the storage`() {
        val author = createUser()
        val image = upload(author)
        blobs.onDelete = { throw AttachmentException(AttachmentError.STORAGE_UNAVAILABLE, "gone") }
        remove(author, image)
        blobs.onDelete = {}
        cleanup()
        blobs.onDelete = { throw AttachmentException(AttachmentError.STORAGE_UNAVAILABLE, "gone") }
        val second = upload(author).also { remove(author, it) }
        blobs.onDelete = {}
        val mark = cypher("MATCH (c:AttachmentCleanup {key: 'objects'}) RETURN c.installationId AS id").single()["id"]
        try {
            cypher("MATCH (c:AttachmentCleanup {key: 'objects'}) SET c.installationId = 'other'")
            cleanup()
            assertFalse(objectExists(second.id))
        } finally {
            cypher("MATCH (c:AttachmentCleanup {key: 'objects'}) SET c.installationId = \$id", "id" to mark)
        }
    }

    /** An image of a tracker that belongs to an issue of [author] */
    private fun imported(author: User, project: String): Pair<Image, Issue> {
        val image = Image(runBlocking { attachmentService.createPending("a.png", "https://tracker.example.org/a.png") }.id, png())
        syncLink(image, project, owned = false)
        val issue = createIssue(author, "x", createProject(author))
        syncWrites(issue, image, project)
        return image to issue
    }

    private fun syncWrites(issue: Issue, image: Image, project: String, text: String = image.markdown) {
        cypher("MATCH (i:Issue {id: \$id})-[:BODY]->(b) SET i.bodyBody = \$text, b.bodyProvenanceKind = 'IMPORTED'", "id" to issue.id, "text" to text)
        runBlocking { attachmentService.bind(issueRepository.findById(issue.id).awaitSingle(), AttachmentWriter.Sync(project, listOf(image.id), emptyMap())) }
    }

    @Test
    fun `an image of a tracker does not come back`() {
        val moderator = createUser()
        val project = UUID.randomUUID().toString()
        val (image, issue) = imported(moderator, project)
        assertEquals(PENDING, state(image))
        runBlocking { attachmentService.store(image.id, image.bytes.asFlow()) }
        assertEquals(true, removal(moderator, image))
        remove(moderator, image)

        fun assertStaysRemoved() {
            assertEquals(REMOVED, state(image))
            assertEquals(
                AttachmentError.NOT_FOUND,
                assertFailsWith<AttachmentException> { runBlocking { attachmentService.store(image.id, image.bytes.asFlow()) } }.error
            )
            runBlocking { attachmentService.markMissing(image.id, AttachmentReason.UNAVAILABLE, OffsetDateTime.now()) }
            assertShownAsRemoved(moderator, image)
            assertFalse(objectExists(image.id))
        }
        assertStaysRemoved()
        // the same text again, without the image, and with it again, also in another issue and after the clean-up
        syncWrites(issue, image, project)
        assertStaysRemoved()
        syncWrites(issue, image, project, "without")
        syncWrites(issue, image, project)
        assertStaysRemoved()
        syncWrites(issue, image, project, "without")
        cleanup()
        cleanUpAfter(month + Duration.ofMinutes(1))
        cleanUpAfter(Duration.ofDays(400))
        syncWrites(issue, image, project)
        assertStaysRemoved()
        syncWrites(createIssue(moderator, "x", createProject(moderator)), image, project)
        assertStaysRemoved()
    }

    @Test
    fun `an image that was not fetched yet is not fetched after its removal`() {
        val moderator = createUser()
        val (image, _) = imported(moderator, UUID.randomUUID().toString())
        remove(moderator, image)
        assertFailsWith<AttachmentException> { runBlocking { attachmentService.store(image.id, image.bytes.asFlow()) } }
        assertShownAsRemoved(moderator, image)
    }

    @Test
    fun `content that arrives during or after the removal is deleted`() {
        val moderator = createUser()
        for (removeBeforeWrite in listOf(true, false)) {
            val (image, _) = imported(moderator, UUID.randomUUID().toString())
            blobs.onPut = { written -> if (written != removeBeforeWrite) withContext(Dispatchers.IO) { remove(moderator, image) } }
            assertFailsWith<AttachmentException> { runBlocking { attachmentService.store(image.id, image.bytes.asFlow()) } }
            assertFalse(objectExists(image.id))
            assertShownAsRemoved(moderator, image)
        }
        // the request that writes the object dies, and the storage completes the object afterwards
        val (image, _) = imported(moderator, UUID.randomUUID().toString())
        blobs.onPut = { written ->
            if (!written) {
                withContext(Dispatchers.IO) { remove(moderator, image) }
                throw AttachmentException(AttachmentError.STORAGE_UNAVAILABLE, "no answer")
            }
        }
        assertFailsWith<AttachmentException> { runBlocking { attachmentService.store(image.id, image.bytes.asFlow()) } }
        blobs.onPut = {}
        runBlocking { blobs.put("attachments/${image.id}", "image/png", 3, byteArrayOf(1, 2, 3).asFlow()) }
        assertShownAsRemoved(moderator, image)
        cleanup()
        assertFalse(objectExists(image.id))
    }

    @Test
    fun `a lost object is not wanted again if the image is removed`() {
        val moderator = createUser()
        val (image, _) = imported(moderator, UUID.randomUUID().toString())
        runBlocking { attachmentService.store(image.id, image.bytes.asFlow()) }
        runBlocking { blobs.delete("attachments/${image.id}") }
        assertEquals("MISSING", download(moderator, image.id).json().path("state").asString())
        remove(moderator, image)
        // even if a backup brings the object back
        runBlocking { blobs.put("attachments/${image.id}", "image/png", image.bytes.size.toLong(), image.bytes.asFlow()) }
        assertShownAsRemoved(moderator, image)
    }

    @Test
    fun `whether a tracker has the image`() {
        val author = createUser()
        val image = upload(author).also { createIssue(author, it.markdown, createProject(author)) }
        assertEquals(false, removal(author, image))
        fun link(state: String) = cypher(
            "MATCH (l:SyncAttachmentLink)-[:SYNC_ATTACHMENT]->(:Attachment {id: \$id}) SET l.state = \$state", "id" to image.id, "state" to state
        )
        syncLink(image, UUID.randomUUID().toString(), owned = true)
        assertEquals(true, removal(author, image))
        link("UPLOADING")
        assertEquals(true, removal(author, image))
        link("FAILED")
        assertEquals(false, removal(author, image))
        // nobody else gets to know it
        val reader = createUser()
        createIssue(author, image.markdown, createProject(author).also { grant(it, reader, "READ") })
        link("ACTIVE")
        assertEquals(200, status(reader, image))
        assertNull(removal(reader, image))
    }

    /** Whatever overlaps, the image is gone in the end, for everyone and in the storage */
    @Test
    fun `removals, a store, writes of the text and a clean-up at the same time`() = runBlocking {
        val moderator = createUser()
        repeat(25) { round ->
            val project = UUID.randomUUID().toString()
            val (image, issue) = imported(moderator, project)
            val start = CompletableDeferred<Unit>()
            withContext(Dispatchers.IO) {
                fun late(block: suspend () -> Unit) = launch { start.await(); delay(Random.nextLong(40)); block() }
                repeat(2) { late { remove(moderator, image) } }
                late { runCatching { attachmentService.store(image.id, image.bytes.asFlow()) } }
                late { attachmentService.bind(issueRepository.findById(issue.id).awaitSingle(), AttachmentWriter.Sync(project, listOf(image.id), emptyMap())) }
                late { cleanup.run() }
                late { download(moderator, image.id) }
                start.complete(Unit)
            }
            assertEquals(REMOVED, state(image), "round $round")
            assertFalse(objectExists(image.id), "round $round: object left")
            assertShownAsRemoved(moderator, image)
        }
    }

    @Test
    fun `an unused image that the clean-up removed can still be removed by its uploader`() {
        val author = createUser()
        val image = upload(author)
        cleanUpAfter(Duration.ofDays(7) + Duration.ofMinutes(1))
        assertEquals(REMOVED, state(image))
        assertNull(removal(author, image))
        remove(author, image)
        assertContentEquals(emptyList(), cypher("MATCH (a:Attachment {id: \$id}) WHERE a.removedBy IS NULL RETURN a", "id" to image.id))
    }

    private fun cleanup() = cleanUpAfter(Duration.ZERO)
}
