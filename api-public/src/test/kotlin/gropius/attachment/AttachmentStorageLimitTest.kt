package gropius.attachment

import gropius.model.attachment.AttachmentReason
import gropius.model.attachment.AttachmentState.MISSING
import gropius.model.attachment.AttachmentState.STORED
import gropius.service.attachment.AttachmentError
import gropius.service.attachment.AttachmentException
import gropius.service.attachment.AttachmentProblem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.springframework.test.context.TestPropertySource
import java.nio.ByteBuffer
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** How much trackers may bring in per day, and how much may be stored at all */
@TestPropertySource(properties = ["gropius.storage.max-import-bytes-per-day=100000", "gropius.storage.max-total-bytes=3000000000"])
class AttachmentStorageLimitTest : AttachmentTestBase() {

    @AfterTest
    fun removeFiller() {
        cypher("MATCH (a:Attachment {name: 'filler'}) DETACH DELETE a")
    }

    private fun imported(project: String): Image =
        Image(runBlocking { attachmentService.createPending("a.png", null) }.id, png().copyOf(40_000)).also { syncLink(it, project, owned = false) }

    private fun store(image: Image, bytes: ByteArray = image.bytes) = runBlocking { attachmentService.store(image.id, bytes.asFlow()) }

    private fun refused(image: Image, bytes: ByteArray = image.bytes): AttachmentException =
        assertFailsWith<AttachmentException> { store(image, bytes) }.also { assertEquals("QUOTA", it.error.name) }

    private fun retryAfter(e: AttachmentException) = (e.cause as AttachmentProblem?)?.retryAfter

    private fun row(image: Image) = cypher("MATCH (a:Attachment {id: \$id}) RETURN a.reason AS reason, toString(a.retryAt) AS retryAt", "id" to image.id).single()

    private fun age(image: Image, hours: Int) =
        cypher("MATCH (a:Attachment {id: \$id}) SET a.storedAt = datetime() - duration({hours: \$hours})", "id" to image.id, "hours" to hours)

    @Test
    fun `a project imports only so much per day`() {
        val project = UUID.randomUUID().toString()
        val (first, second, third) = List(3) { imported(project) }
        store(first)
        store(second)
        age(first, 20)
        age(second, 10)
        val after = assertNotNull(retryAfter(refused(third)))
        assertTrue(after in Duration.ofMinutes(239)..Duration.ofMinutes(241), "$after")
        assertEquals(MISSING, state(third))
        assertEquals("QUOTA", row(third)["reason"])
        val retryAt = OffsetDateTime.parse(row(third)["retryAt"] as String)
        assertTrue(retryAt > OffsetDateTime.now().plusMinutes(238))
        // what the sync reports after the refused transfer does not bring the next attempt forward
        runBlocking { attachmentService.markMissing(third.id, AttachmentReason.UNAVAILABLE, OffsetDateTime.now().plusMinutes(5)) }
        assertEquals(mapOf("reason" to "QUOTA", "retryAt" to row(third)["retryAt"]), row(third))

        // users and other projects are not concerned
        store(imported(UUID.randomUUID().toString()))
        upload(createUser(), png().copyOf(100_001))

        age(first, 25)
        assertEquals(STORED, store(third).state)
        // larger than a whole day's share: never
        val large = imported(UUID.randomUUID().toString())
        assertNull(retryAfter(refused(large, png().copyOf(100_001))))
        assertEquals(mapOf<String, Any?>("reason" to "QUOTA", "retryAt" to null), row(large))
    }

    @Test
    fun `imports at the same time share the limit, and nothing is read once it is used up`() {
        val project = UUID.randomUUID().toString()
        val images = List(6) { imported(project) }
        val results = runBlocking(Dispatchers.IO) {
            images.map { async { runCatching { attachmentService.store(it.id, it.bytes.asFlow()) } } }.awaitAll()
        }
        assertEquals(2, results.count { it.isSuccess })
        assertEquals(4, results.count { (it.exceptionOrNull() as? AttachmentException)?.error?.name == "QUOTA" })
        cypher("MATCH (a:Attachment {id: \$id}) SET a.size = 60000", "id" to images[results.indexOfFirst { it.isSuccess }].id)
        val late = imported(project)
        val e = assertFailsWith<AttachmentException> {
            runBlocking { attachmentService.store(late.id, flow<ByteBuffer> { error("must not be read") }) }
        }
        assertEquals("QUOTA", e.error.name)
    }

    @Test
    fun `the storage as a whole has a limit`() {
        val user = createUser()
        fun fill(size: Long) = cypher("CREATE (:Attachment {id: randomUUID(), name: 'filler', state: 'STORED', size: \$size, createdAt: datetime()})", "size" to size)
        fill(2_000_000_000)
        val used = cypher(
            """MATCH (a:Attachment) WHERE a.state = 'STORED' OR a.state = 'REMOVED' AND NOT a.contentRemoved
                OR a.state = 'PENDING' AND EXISTS { (a)-[:UPLOADED_BY]->() } RETURN sum(a.size) AS n"""
        ).single()["n"] as Long
        val image = upload(user)
        fill(3_000_000_000 - used - image.bytes.size - 50_000)
        upload(user, png().copyOf(40_000))
        val refused = uploadRaw(user.token, png().copyOf(40_000))
        assertEquals(507 to "QUOTA", refused.statusCode() to refused.json().path("code").asString())
        assertEquals(2L, cypher("MATCH (:GropiusUser {id: \$id})<-[:UPLOADED_BY]-(a) RETURN count(a) AS n", "id" to user.id).single()["n"])
        val import = imported(UUID.randomUUID().toString())
        refused(import)
        assertEquals("QUOTA", row(import)["reason"])
        assertNotNull(row(import)["retryAt"])
        // images are still there to be read, and space that becomes free can be used
        assertEquals(200, status(user, image))
        removeFiller()
        store(import)
        upload(user)
    }
}
