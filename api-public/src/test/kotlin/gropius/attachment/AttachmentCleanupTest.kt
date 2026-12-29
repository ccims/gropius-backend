package gropius.attachment

import gropius.model.attachment.AttachmentReason
import gropius.model.attachment.AttachmentState
import gropius.model.attachment.AttachmentState.MISSING
import gropius.model.attachment.AttachmentState.PENDING
import gropius.model.attachment.AttachmentState.REMOVED
import gropius.model.attachment.AttachmentState.STORED
import gropius.repository.issue.IssueRepository
import gropius.service.attachment.AttachmentError
import gropius.service.attachment.AttachmentException
import gropius.service.attachment.AttachmentService
import gropius.service.attachment.AttachmentWriter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.springframework.beans.factory.annotation.Autowired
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

/** What is removed when, crashes, and texts that are saved at the same moment */
class AttachmentCleanupTest : AttachmentTestBase() {

    @Autowired
    lateinit var issueRepository: IssueRepository

    private val minute = Duration.ofMinutes(1)
    private val week = Duration.ofDays(7)
    private val month = Duration.ofDays(30)

    private fun assertKept(image: Image) {
        assertEquals(STORED, state(image))
        assertTrue(objectExists(image.id))
    }

    private fun assertGone(image: Image) {
        assertNull(state(image))
        assertFalse(objectExists(image.id))
    }

    /** Removed, but the node is still there for an hour */
    private fun assertRemoved(image: Image) {
        assertEquals(REMOVED, state(image))
        assertFalse(objectExists(image.id))
    }

    @Test
    fun `an upload that is never used goes after a week`() {
        val user = createUser()
        val image = upload(user)
        cleanUpAfter(week - minute)
        assertKept(image)
        cleanUpAfter(week + minute)
        assertRemoved(image)
        assertEquals(409, status(user, image))
        cleanUpAfter(week + Duration.ofHours(1) + minute.multipliedBy(2))
        assertGone(image)
    }

    @Test
    fun `an image in a text stays, and goes 30 days after its last use`() {
        val user = createUser()
        val reader = createUser()
        val image = upload(user)
        val issue = createIssue(user, "x", createProject(user, reader))
        val comment = comment(user, issue, image.markdown)
        cleanUpAfter(Duration.ofDays(1000))
        assertKept(image)

        editComment(user, comment, "without")
        cleanUpAfter(Duration.ZERO)
        cleanUpAfter(month - minute)
        assertKept(image)
        // still readable, so that a reader can undo the change
        assertEquals(200, status(reader, image))
        editComment(reader, comment, "again ${image.markdown}")
        cleanUpAfter(month + minute)
        cleanUpAfter(Duration.ofDays(1000))
        assertKept(image)

        mutate(user, "deleteIssueComment", "issueComment { id }", mapOf("id" to comment))
        cleanUpAfter(Duration.ZERO)
        cleanUpAfter(month - minute)
        assertKept(image)
        cleanUpAfter(month + minute)
        assertRemoved(image)
        assertEquals(404, status(reader, image))
        cleanUpAfter(month + Duration.ofHours(2))
        assertGone(image)
    }

    @Test
    fun `a deleted issue starts the 30 days`() {
        val user = createUser()
        val image = upload(user)
        val issue = createIssue(user, image.markdown, createProject(user))
        mutate(user, "deleteIssue", "id", mapOf("id" to issue.id))
        cleanUpAfter(Duration.ZERO)
        cleanUpAfter(month - minute)
        assertKept(image)
        cleanUpAfter(month + minute)
        assertRemoved(image)
    }

    @Test
    fun `an issue that dropped an image gives no access to it later, although another one uses it`() {
        val user = createUser()
        val reader = createUser()
        val otherReader = createUser()
        val image = upload(user)
        val issue = createIssue(user, image.markdown, createProject(user, reader))
        createIssue(user, image.markdown, createProject(user, otherReader))
        editBody(user, issue, "without")
        cleanUpAfter(Duration.ZERO)
        assertEquals(200, status(reader, image))
        cleanUpAfter(month + minute)
        cleanUpAfter(Duration.ofDays(1000))
        assertEquals(404, status(reader, image))
        assertKept(image)
        assertContentEquals(image.bytes, download(otherReader, image.id).body())
    }

    @Test
    fun `a text that was written without binding keeps its image`() {
        val user = createUser()
        val image = upload(user)
        val issue = createIssue(user, image.markdown, createProject(user))
        cypher("MATCH (:Issue {id: \$id})-[:BODY]->()-[r:ATTACHMENT_REFERENCE]->() DELETE r", "id" to issue.id)
        cleanUpAfter(Duration.ZERO)
        cleanUpAfter(month + minute)
        cleanUpAfter(Duration.ofDays(100))
        assertKept(image)
    }

    @Test
    fun `leftovers of a crash are removed`() {
        val user = createUser()
        // before the object was written, after it, and after the node was deleted without its object
        val before = upload(user).also { runBlocking { blobs.delete(AttachmentService.key(it.id)) } }
        val after = upload(user)
        for (image in listOf(before, after)) cypher("MATCH (a:Attachment {id: \$id}) SET a.state = 'PENDING'", "id" to image.id)
        val unknown = Image(UUID.randomUUID().toString(), png())
        cypher("MERGE (:AttachmentToken {id: 'own'})")
        runBlocking { blobs.put(AttachmentService.key(unknown.id), "image/png", 3, byteArrayOf(1, 2, 3).asFlow(), "own") }
        assertEquals(409, status(user, after))
        cleanUpAfter(Duration.ofMinutes(59))
        assertEquals(listOf(PENDING, PENDING), listOf(before, after).map(::state))
        cleanUpAfter(Duration.ofMinutes(61))
        assertRemoved(before)
        assertRemoved(after)

        cypher("MATCH (c:AttachmentCleanup) REMOVE c.lastRun")
        cleanUpAfter(Duration.ofHours(2))
        cleanUpAfter(week)
        assertTrue(objectExists(unknown.id))
        cleanUpAfter(week + Duration.ofHours(3))
        assertTrue(objectExists(unknown.id), "searched only once a day")
        cleanUpAfter(week + Duration.ofHours(25))
        assertFalse(objectExists(unknown.id))
    }

    @Test
    fun `a removal that was interrupted is finished`() {
        val user = createUser()
        val image = upload(user)
        cypher("MATCH (a:Attachment {id: \$id}) SET a.state = 'REMOVED', a.removedAt = datetime(), a.contentRemoved = false", "id" to image.id)
        cleanUpAfter(Duration.ofHours(2))
        assertGone(image)
    }

    @Test
    fun `an object that is missing is reported, not an error of the issue`() {
        val user = createUser()
        val image = upload(user)
        createIssue(user, image.markdown, createProject(user))
        runBlocking { blobs.delete(AttachmentService.key(image.id)) }
        val json = download(user, image.id).json()
        assertEquals(listOf("NO_CONTENT", "MISSING", "NOT_FOUND"), listOf("code", "state", "reason").map { json.path(it).asString() })
        assertEquals(STORED, state(image))
    }

    @Test
    fun `an image of a tracker whose object is lost is fetched again, and only the same one`() {
        val user = createUser()
        val image = Image(runBlocking { attachmentService.createPending("a.png", null) }.id, png())
        syncLink(image, UUID.randomUUID().toString(), owned = false)
        createIssue(createUser(admin = true), image.markdown, createProject(user))
        runBlocking { attachmentService.store(image.id, image.bytes.asFlow()) }
        assertEquals(200, status(user, image))

        // nobody looked at it, and the sync delivers the file once more
        runBlocking { blobs.delete(AttachmentService.key(image.id)) }
        runBlocking { attachmentService.store(image.id, image.bytes.asFlow()) }
        assertContentEquals(image.bytes, download(user, image.id).body())

        runBlocking { blobs.put(AttachmentService.key(image.id), "image/png", 3, byteArrayOf(1, 2, 3).asFlow()) }
        val json = download(user, image.id).json()
        assertEquals(listOf("NO_CONTENT", "MISSING", "UNAVAILABLE"), listOf("code", "state", "reason").map { json.path(it).asString() })
        assertEquals(MISSING, state(image))
        assertEquals(true, cypher("MATCH (a:Attachment {id: \$id}) RETURN a.retryAt <= datetime() AS due", "id" to image.id).single()["due"])
        assertEquals(AttachmentError.NOT_FOUND, assertFailsWith<AttachmentException> { runBlocking { attachmentService.store(image.id, png().asFlow()) } }.error)
        assertEquals(MISSING, state(image))
        assertEquals(STORED, runBlocking { attachmentService.store(image.id, image.bytes.asFlow()) }.state)
        assertContentEquals(image.bytes, download(user, image.id).body())

        // the object is back, e.g. from a backup: that is enough, even if the tracker has lost the file
        runBlocking { blobs.delete(AttachmentService.key(image.id)) }
        assertEquals(409, status(user, image))
        runBlocking { attachmentService.markMissing(image.id, AttachmentReason.NOT_FOUND, null) }
        runBlocking { blobs.put(AttachmentService.key(image.id), "image/png", image.bytes.size.toLong(), image.bytes.asFlow()) }
        assertContentEquals(image.bytes, download(user, image.id).body())
        assertEquals(STORED, state(image))
    }

    @Test
    fun `an image a tracker knows keeps its id and comes back`() {
        val user = createUser()
        val bytes = png()
        val project = UUID.randomUUID().toString()
        val image = Image(runBlocking { attachmentService.createPending("a.png", null) }.id, bytes)
        syncLink(image, project, owned = false)
        // no content for a long time, but no upload that was given up
        cleanUpAfter(week - minute)
        assertEquals(PENDING, state(image))
        runBlocking { attachmentService.store(image.id, bytes.asFlow()) }
        val issue = createIssue(user, "x", createProject(user))
        fun syncWrites(text: String) {
            cypher("MATCH (i:Issue {id: \$id})-[:BODY]->(b) SET i.bodyBody = \$text, b.bodyProvenanceKind = 'IMPORTED'", "id" to issue.id, "text" to text)
            runBlocking { attachmentService.bind(issueRepository.findById(issue.id).awaitSingle(), AttachmentWriter.Sync(project, listOf(image.id), emptyMap())) }
        }
        syncWrites(image.markdown)
        assertEquals(200, status(user, image))
        syncWrites("without")
        cleanUpAfter(Duration.ZERO)
        cleanUpAfter(month + minute)
        cleanUpAfter(Duration.ofDays(100))
        assertRemoved(image)
        assertEquals(AttachmentError.NOT_FOUND, assertFailsWith<AttachmentException> { runBlocking { attachmentService.store(image.id, bytes.asFlow()) } }.error)
        syncWrites(image.markdown)
        assertEquals(PENDING, state(image))
        runBlocking { attachmentService.store(image.id, bytes.asFlow()) }
        cleanUpAfter(Duration.ofDays(200))
        assertKept(image)
        assertContentEquals(bytes, download(user, image.id).body())
    }

    @Test
    fun `storing is idempotent, and content and metadata belong together`() = repeat(10) { storeConcurrently() }

    private fun storeConcurrently() = runBlocking {
        val id = attachmentService.createPending("a.png", null).id
        val pictures = List(6) { png() }
        val results = withContext(Dispatchers.IO) {
            pictures.map { async { runCatching { attachmentService.store(id, it.asFlow()) } } }.awaitAll()
        }
        for (failure in results.mapNotNull { it.exceptionOrNull() }) {
            assertEquals(AttachmentError.STORAGE_UNAVAILABLE, (failure as AttachmentException).error)
        }
        val stored = results.mapNotNull { it.getOrNull() }.toSet().single()
        val bytes = attachmentService.open(id).content.toList()
        val hash = java.security.MessageDigest.getInstance("SHA-256").also { bytes.forEach(it::update) }.digest().toHexString()
        assertEquals(hash, stored.sha256)
        assertEquals(stored, attachmentService.store(id, png().asFlow()))
        assertEquals(stored, attachmentService.markMissing(id, AttachmentReason.NOT_FOUND, null))
        assertEquals(STORED, attachmentRepository.findById(id).awaitSingle().state)
    }

    @Test
    fun `a failed store can be repeated`() = runBlocking {
        val id = attachmentService.createPending("a.png", null).id
        blobs.onPut = { throw AttachmentException(AttachmentError.STORAGE_UNAVAILABLE, "gone") }
        assertFailsWith<AttachmentException> { attachmentService.store(id, png().asFlow()) }
        blobs.onPut = {}
        assertEquals(AttachmentError.TYPE_NOT_ALLOWED, assertFailsWith<AttachmentException> { attachmentService.store(id, byteArrayOf(1).asFlow()) }.error)
        assertEquals(PENDING, attachmentRepository.findById(id).awaitSingle().state)
        assertEquals(STORED, attachmentService.store(id, png().asFlow()).state)
    }

    @Test
    fun `an upload the clean-up overtakes is not half there`() = runBlocking {
        val id = attachmentService.createPending("a.png", null).id
        val image = Image(id, png())
        // the object is written, the clean-up removes the attachment before it becomes STORED
        blobs.onPut = { written ->
            if (written) {
                cypher("MATCH (a:Attachment {id: \$id}) REMOVE a.storingUntil", "id" to id)
                cleanup.run(OffsetDateTime.now() + Duration.ofHours(2))
                assertEquals(REMOVED, state(image))
                blobs.onPut = {}
                blobs.put(AttachmentService.key(id), "image/png", 3, byteArrayOf(1, 2, 3).asFlow())
            }
        }
        assertEquals(AttachmentError.NOT_FOUND, assertFailsWith<AttachmentException> { attachmentService.store(id, image.bytes.asFlow()) }.error)
        cleanup.run(OffsetDateTime.now() + Duration.ofHours(2))
        assertRemoved(image)
    }

    /**
     * Two clean-ups run while users put images back into texts at the last moment. Afterwards an image is either there for
     * everyone, or removed completely. Never may it be removed from the storage, but not in the database.
     */
    @Test
    fun `saving a text and several clean-ups at the same time`() = runBlocking {
        val user = createUser()
        val reader = createUser()
        val project = createProject(user, reader)
        var kept = 0
        val rounds = 40
        repeat(rounds) { round ->
            val image = upload(user)
            cypher("MATCH (:GropiusUser {id: \$id})<-[r:UPLOADED_BY]-(a) SET a.createdAt = datetime() - duration('P1D')", "id" to user.id)
            val issue = createIssue(user, image.markdown, project)
            editBody(user, issue, "without")
            cleanup.run()
            val start = CompletableDeferred<Unit>()
            val later = OffsetDateTime.now() + month + minute
            withContext(Dispatchers.IO) {
                repeat(2) { launch { start.await(); delay(Random.nextLong(120)); cleanup.run(later) } }
                launch { start.await(); delay(Random.nextLong(40)); editBody(user, issue, "again ${image.markdown}") }
                start.complete(Unit)
            }
            val exists = objectExists(image.id)
            when (state(image)) {
                STORED -> {
                    assertTrue(exists, "round $round: no object")
                    assertEquals(200, status(reader, image), "round $round")
                    cleanup.run(later + month)
                    assertKept(image)
                    kept++
                }

                REMOVED -> assertFalse(exists, "round $round: object left")
                else -> throw AssertionError("round $round: ${state(image)}")
            }
        }
        println("saving a text against two clean-ups: kept $kept of $rounds")
    }
}
