package gropius.attachment

import gropius.model.attachment.AttachmentState.REMOVED
import gropius.model.attachment.AttachmentState.STORED
import gropius.service.attachment.AttachmentError
import gropius.service.attachment.AttachmentException
import gropius.service.attachment.AttachmentObjects
import gropius.service.attachment.AttachmentService
import gropius.service.attachment.AttachmentStorageProperties
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.test.util.ReflectionTestUtils
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** The clean-up with a database and a storage that do not belong together, or not any more */
@ExtendWith(OutputCaptureExtension::class)
class AttachmentRestoreTest : AttachmentTestBase() {

    @Autowired
    lateinit var properties: AttachmentStorageProperties

    @Autowired
    lateinit var attachmentObjects: AttachmentObjects

    private val day = Duration.ofDays(1)

    private fun confirm(code: String?) = ReflectionTestUtils.setField(properties, "confirm", code)

    private fun codes(output: CapturedOutput) =
        output.all.lines().filter { "ERROR" in it }.mapNotNull { Regex("GROPIUS_STORAGE_CONFIRM=(\\w+)").find(it)?.groupValues?.get(1) }

    /** A storage and a database that belong together, without anything unknown */
    @BeforeTest
    fun pair() {
        forget()
        cleanUpAfter(Duration.ZERO)
        assertTrue(marker().isNotEmpty())
    }

    @AfterTest
    fun forget() {
        confirm(null)
        cypher("MATCH (c:AttachmentCleanup) DELETE c")
        cypher("MATCH (u:AttachmentUnknownObject) DELETE u")
        runBlocking { blobs.delete(MARKER) }
        val known = cypher("MATCH (a:Attachment) RETURN a.id AS id").map { it["id"] }.toSet()
        for (id in objects() - known) runBlocking { blobs.delete(AttachmentService.key(id as String)) }
    }

    private fun objects(): Set<Any?> = runBlocking { blobs.list("attachments/").toList().map { it.key.removePrefix("attachments/") }.toSet() }

    private fun marker(): String = runBlocking {
        blobs.get(MARKER)!!.content.toList().joinToString("") { Charsets.UTF_8.decode(it).toString() }
    }

    private fun setMarker(text: String) = runBlocking { blobs.put(MARKER, "text/plain", text.length.toLong(), text.toByteArray().asFlow()) }

    /** An object without an attachment; by default this database wrote it, and lost the node */
    private fun putUnknown(token: String? = "own"): String {
        cypher("MERGE (:AttachmentToken {id: 'own'})")
        val id = UUID.randomUUID().toString()
        runBlocking { blobs.put(AttachmentService.key(id), "image/png", 3, byteArrayOf(1, 2, 3).asFlow(), token) }
        return id
    }

    /** Runs the clean-up for weeks; an unused upload and every object have to stay */
    private fun assertNothingIsRemoved(output: CapturedOutput) {
        val before = objects()
        val states = cypher("MATCH (a:Attachment) RETURN a.id AS id, a.state AS state").toSet()
        val errors = codes(output).size
        for (days in listOf(0L, 2, 9, 17, 40)) cleanUpAfter(day.multipliedBy(days))
        assertEquals(before, objects())
        assertEquals(states, cypher("MATCH (a:Attachment) RETURN a.id AS id, a.state AS state").toSet())
        assertEquals(errors + 5, codes(output).size, "every run says why it did nothing")
        assertEquals(1, codes(output).takeLast(5).toSet().size, "the code stays the same")
    }

    /** The admin confirms that it is meant to be like this: the clean-up works again, and still waits for unknown objects */
    private fun assertConfirmed(output: CapturedOutput) {
        val unused = upload(createUser())
        val unknown = putUnknown()
        cleanUpAfter(Duration.ZERO)
        val code = codes(output).last()
        confirm("wrong")
        cleanUpAfter(day.multipliedBy(9))
        assertEquals(STORED, state(unused))
        confirm(code)
        cleanUpAfter(day.multipliedBy(9))
        assertEquals(REMOVED, state(unused))
        assertTrue(objectExists(unknown))
        confirm(null)
        val errors = codes(output).size
        cleanUpAfter(day.multipliedBy(15))
        assertTrue(objectExists(unknown))
        cleanUpAfter(day.multipliedBy(17))
        assertFalse(objectExists(unknown))
        assertEquals(errors, codes(output).size)
    }

    @Test
    fun `an empty or another database removes nothing`(output: CapturedOutput) {
        val user = createUser()
        val image = upload(user).also { createIssue(user, it.markdown, createProject(user)) }
        cypher("MATCH (c:AttachmentCleanup) DELETE c")
        cypher("MATCH (a:Attachment) SET a:Hidden REMOVE a:Attachment")
        try {
            assertNothingIsRemoved(output)
            // the same if the bucket has no mark, either
            runBlocking { blobs.delete(MARKER) }
            assertNothingIsRemoved(output)
        } finally {
            cypher("MATCH (a:Hidden) SET a:Attachment REMOVE a:Hidden")
        }
        assertTrue(objectExists(image.id))
        cypher("MERGE (c:AttachmentCleanup {key: 'objects'}) SET c.installationId = 'other', c.token = 'x', c.nextToken = 'y'")
        setMarker("${UUID.randomUUID()}:${UUID.randomUUID()}")
        assertNothingIsRemoved(output)
        assertConfirmed(output)
    }

    @Test
    fun `an older database removes nothing`(output: CapturedOutput) {
        upload(createUser())
        val backup = cypher("MATCH (c:AttachmentCleanup) RETURN c {.*} AS c").single()["c"]
        cleanUpAfter(Duration.ofHours(1))
        cypher("MATCH (c:AttachmentCleanup) SET c = \$backup", "backup" to backup)
        assertNothingIsRemoved(output)
        assertConfirmed(output)
    }

    @Test
    fun `an older storage removes nothing`(output: CapturedOutput) {
        upload(createUser())
        val backup = marker()
        cleanUpAfter(Duration.ofHours(1))
        cleanUpAfter(Duration.ofHours(2))
        assertNotEquals(backup, marker())
        assertEquals(backup.substringBefore(':'), marker().substringBefore(':'))
        setMarker(backup)
        assertNothingIsRemoved(output)
        // an empty one
        runBlocking { blobs.delete(MARKER) }
        assertNothingIsRemoved(output)
        assertConfirmed(output)
    }

    @Test
    fun `a crash between the two marks changes nothing`(output: CapturedOutput) {
        val unused = upload(createUser())
        val before = marker()
        cleanUpAfter(Duration.ofHours(1))
        assertNotEquals(before, marker())
        setMarker(before)
        cleanUpAfter(Duration.ofHours(2))
        cleanUpAfter(day.multipliedBy(8))
        assertEquals(REMOVED, state(unused))
        assertTrue(codes(output).isEmpty())
    }

    @Test
    fun `a storage with many unknown objects is left alone`(output: CapturedOutput) {
        val unknown = List(maxOf(30, objects().size)) { putUnknown() }
        for (days in listOf(2L, 10, 18)) cleanUpAfter(day.multipliedBy(days))
        assertTrue(objects().containsAll(unknown))
        assertEquals(3, codes(output).size)
        assertEquals(0, cypher("MATCH (u:AttachmentUnknownObject) RETURN u").size)

        confirm(codes(output).last())
        cleanUpAfter(day.multipliedBy(18))
        confirm(null)
        cleanUpAfter(day.multipliedBy(24))
        assertTrue(objects().containsAll(unknown))
        cleanUpAfter(day.multipliedBy(26))
        assertEquals(emptySet(), objects().intersect(unknown.toSet()))
        assertEquals(3, codes(output).size)
    }

    @Test
    fun `an object that is known again stays`() {
        val user = createUser()
        val image = upload(user).also { createIssue(user, it.markdown, createProject(user)) }
        cypher("MERGE (:AttachmentToken {id: \$t})", "t" to runBlocking { blobs.get(AttachmentService.key(image.id))!!.token })
        cypher("MATCH (a:Attachment {id: \$id}) SET a:Hidden REMOVE a:Attachment", "id" to image.id)
        cleanUpAfter(day.multipliedBy(2))
        assertEquals(1, cypher("MATCH (u:AttachmentUnknownObject {id: \$id}) RETURN u", "id" to image.id).size)
        cypher("MATCH (a:Hidden) SET a:Attachment REMOVE a:Hidden")
        cleanUpAfter(day.multipliedBy(10))
        assertTrue(objectExists(image.id))
        assertEquals(0, cypher("MATCH (u:AttachmentUnknownObject {id: \$id}) RETURN u", "id" to image.id).size)
    }

    /**
     * Production goes on with the same bucket while a fresh copy of its database runs the clean-up. All it uploads carries a
     * token the copy cannot know, even right after the copy was made.
     */
    @Test
    fun `a copy of the database deletes nothing of the original`(output: CapturedOutput) {
        val user = createUser()
        val draft = upload(user)
        val images = mutableListOf<Image>()
        try {
            for (day in 1..12) {
                images += List(15) { upload(if (it == 0) user else createUser()) }
                // the copy does not know them
                cypher("MATCH (a:Attachment) WHERE a.id IN \$ids SET a:Hidden REMOVE a:Attachment", "ids" to images.map { it.id })
                cleanUpAfter(this.day.multipliedBy(day.toLong()))
            }
            cleanUpAfter(day.multipliedBy(30))
            assertEquals(emptyList(), images.filterNot { objectExists(it.id) }.map { it.id })
            // the original may use in a text by now what is unused in the copy
            assertEquals(STORED, state(draft))
            assertTrue(objectExists(draft.id))
            assertEquals(13, codes(output).size)
            // even if somebody confirms it by mistake
            confirm(codes(output).last())
            cleanUpAfter(day.multipliedBy(31))
            confirm(null)
            cleanUpAfter(day.multipliedBy(50))
            assertEquals(emptyList(), images.filterNot { objectExists(it.id) }.map { it.id })
        } finally {
            cypher("MATCH (a:Hidden) SET a:Attachment REMOVE a:Hidden")
        }
    }

    @Test
    fun `unknown objects that become more every day are noticed`(output: CapturedOutput) {
        val unknown = mutableListOf<String>()
        for (day in 1..12) {
            unknown += List(maxOf(15, objects().size / 10)) { putUnknown() }
            cleanUpAfter(this.day.multipliedBy(day.toLong()))
        }
        assertTrue(codes(output).isNotEmpty())
        assertTrue(objects().containsAll(unknown))
    }

    @Test
    fun `one object of another database is enough to stop`(output: CapturedOutput) {
        val unused = upload(createUser())
        val foreign = listOf(putUnknown("other"), putUnknown(null))
        for (days in listOf(2L, 9, 18)) cleanUpAfter(day.multipliedBy(days))
        assertEquals(STORED, state(unused))
        assertEquals(3, codes(output).size)
        confirm(codes(output).last())
        cleanUpAfter(day.multipliedBy(18))
        assertEquals(REMOVED, state(unused))
        confirm(null)
        cleanUpAfter(day.multipliedBy(40))
        assertTrue(objects().containsAll(foreign), "nobody can tell what they are")
        assertEquals(3, codes(output).size)
    }

    /**
     * An upload whose PUT is completed by the storage after it was given up. The backend restarts before its token is
     * finished, so the database never gets to know it.
     *
     * @return the id of the object that is left
     */
    private fun lateObject(): String {
        // another test may have told the database the current one
        ReflectionTestUtils.setField(attachmentObjects, "uploadToken", null)
        val user = createUser()
        var id: String? = null
        blobs.onPut = { written ->
            if (!written) {
                id = database.query("MATCH (:GropiusUser {id: \$id})<-[:UPLOADED_BY]-(a) RETURN a.id AS id", "id" to user.id)
                    .single()["id"] as String
                throw AttachmentException(AttachmentError.STORAGE_UNAVAILABLE, "timeout")
            }
        }
        assertEquals(503, uploadRaw(user.token, png()).statusCode())
        blobs.onPut = {}
        val token = runBlocking { attachmentObjects.uploadToken() }
        runBlocking { blobs.put(AttachmentService.key(id!!), "image/png", 3, byteArrayOf(1, 2, 3).asFlow(), token) }
        ReflectionTestUtils.setField(attachmentObjects, "uploadToken", null)
        assertEquals(0, cypher("MATCH (t:AttachmentToken {id: \$t}) RETURN t", "t" to token).size)
        assertEquals(0, cypher("MATCH (a:Attachment {id: \$id}) RETURN a", "id" to id).size)
        return id!!
    }

    @Test
    fun `an object that arrives after its upload was given up does not stop the clean-up`(output: CapturedOutput) {
        val late = lateObject()
        val unused = upload(createUser())
        cleanUpAfter(day.multipliedBy(2))
        cleanUpAfter(day.multipliedBy(8))
        assertEquals(REMOVED, state(unused))
        assertTrue(objectExists(late))
        cleanUpAfter(day.multipliedBy(10))
        assertFalse(objectExists(late))
        assertEquals(emptyList(), codes(output))
        // and it is not remembered for ever
        fun remembered() = cypher("MATCH (d:AttachmentDiscarded {id: \$id}) RETURN d", "id" to late).size
        assertEquals(1, remembered())
        cleanUpAfter(day.multipliedBy(32))
        assertEquals(0, remembered())
    }

    @Test
    fun `a copy that sees only one or two objects of the original deletes nothing, either`(output: CapturedOutput) {
        val draft = upload(createUser())
        val images = mutableListOf<Image>()
        try {
            for (count in 1..2) {
                // the copy also has an own one, for which it would not stop
                lateObject()
                images += upload(createUser())
                cypher("MATCH (a:Attachment) WHERE a.id IN \$ids SET a:Hidden REMOVE a:Attachment", "ids" to images.map { it.id })
                for (days in listOf(2L, 9, 18, 40)) cleanUpAfter(day.multipliedBy(days))
                assertEquals(emptyList(), images.filterNot { objectExists(it.id) }.map { it.id })
                assertEquals(STORED, state(draft))
                assertEquals(4 * count, codes(output).size)
            }
        } finally {
            cypher("MATCH (a:Hidden) SET a:Attachment REMOVE a:Hidden")
        }
    }

    @Test
    fun `the token of an upload is unknown to the database until it is not used any more`() {
        fun known(token: String) = cypher("MATCH (t:AttachmentToken {id: \$t}) RETURN t", "t" to token).isNotEmpty()
        val image = upload(createUser())
        val token = runBlocking { blobs.get(AttachmentService.key(image.id)) }!!.token!!
        assertFalse(known(token))
        assertEquals(token, runBlocking { attachmentObjects.uploadToken() })
        val next = runBlocking { attachmentObjects.uploadToken(OffsetDateTime.now().plusDays(2)) }
        assertNotEquals(token, next)
        assertEquals(listOf(true, false), listOf(token, next).map(::known))
    }

    @Test
    fun `a mark that could not be written the first time is written later`(output: CapturedOutput) {
        val unused = upload(createUser())
        forget()
        blobs.onPut = { throw AttachmentException(AttachmentError.STORAGE_UNAVAILABLE, "gone") }
        assertFailsWith<AttachmentException> { cleanUpAfter(Duration.ZERO) }
        blobs.onPut = {}
        // but not if the storage looks like another one
        val unknown = List(maxOf(30, objects().size)) { putUnknown() }
        cleanUpAfter(Duration.ZERO)
        assertEquals(1, codes(output).size)
        for (id in unknown) runBlocking { blobs.delete(AttachmentService.key(id)) }
        cleanUpAfter(Duration.ZERO)
        assertTrue(marker().isNotEmpty())
        cleanUpAfter(day.multipliedBy(8))
        assertEquals(REMOVED, state(unused))
        assertEquals(1, codes(output).size)
        // later it means that the storage was exchanged
        runBlocking { blobs.delete(MARKER) }
        cleanUpAfter(day.multipliedBy(8))
        assertEquals(2, codes(output).size)
    }

    private companion object {
        const val MARKER = "gropius-installation"
    }
}
