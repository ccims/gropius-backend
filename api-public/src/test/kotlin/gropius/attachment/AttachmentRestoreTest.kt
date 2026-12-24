package gropius.attachment

import gropius.model.attachment.AttachmentState.REMOVED
import gropius.model.attachment.AttachmentState.STORED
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
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** The clean-up with a database and a storage that do not belong together, or not any more */
@ExtendWith(OutputCaptureExtension::class)
class AttachmentRestoreTest : AttachmentTestBase() {

    @Autowired
    lateinit var properties: AttachmentStorageProperties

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
        val unknown = UUID.randomUUID().toString()
        runBlocking { blobs.put(AttachmentService.key(unknown), "image/png", 3, byteArrayOf(1, 2, 3).asFlow()) }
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
        val unknown = List(maxOf(30, objects().size)) { UUID.randomUUID().toString() }
        for (id in unknown) runBlocking { blobs.put(AttachmentService.key(id), "image/png", 3, byteArrayOf(1, 2, 3).asFlow()) }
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
        cypher("MATCH (a:Attachment {id: \$id}) SET a:Hidden REMOVE a:Attachment", "id" to image.id)
        cleanUpAfter(day.multipliedBy(2))
        cypher("MATCH (a:Hidden) SET a:Attachment REMOVE a:Hidden")
        cleanUpAfter(day.multipliedBy(10))
        assertTrue(objectExists(image.id))
        assertEquals(0, cypher("MATCH (u:AttachmentUnknownObject {id: \$id}) RETURN u", "id" to image.id).size)
    }

    private companion object {
        const val MARKER = "gropius-installation"
    }
}
