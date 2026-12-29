package gropius.attachment

import gropius.model.attachment.AttachmentState
import gropius.repository.attachment.AttachmentRepository
import gropius.service.attachment.AttachmentCleanup
import gropius.service.attachment.AttachmentReference
import gropius.service.attachment.AttachmentService
import gropius.service.attachment.ReceivedFile
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.reactor.awaitSingleOrNull
import kotlinx.coroutines.runBlocking
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.nio.file.Files
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.imageio.ImageIO
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.assertEquals

/**
 * Helpers for tests with images
 */
abstract class AttachmentTestBase : ApiPublicTestBase() {

    @Autowired
    lateinit var attachmentService: AttachmentService

    @Autowired
    lateinit var attachmentRepository: AttachmentRepository

    @Autowired
    lateinit var cleanup: AttachmentCleanup

    @Autowired
    lateinit var blobs: TestBlobStore

    /** The database may be the one of an earlier run, whose storage was another directory */
    @BeforeTest
    fun newStorage() {
        if (isNew.getAndSet(false)) cypher("MATCH (n:AttachmentCleanup|AttachmentUnknownObject|AttachmentToken|AttachmentDiscarded) DELETE n")
    }

    @AfterTest
    fun resetStorage() {
        blobs.onPut = {}
        blobs.onDelete = {}
    }

    /** An uploaded image */
    inner class Image(val id: String, val bytes: ByteArray) {
        val markdown get() = "![image](${AttachmentReference.of(id)})"
    }

    fun uploadRaw(
        token: String?, bytes: ByteArray, name: String = "image.png", type: String = "image/png", field: String = "file"
    ): HttpResponse<ByteArray> = sendMultipart(token, part(field, name, type, bytes) + end)

    fun sendMultipart(token: String?, body: ByteArray): HttpResponse<ByteArray> =
        send("POST", "/attachments", token, body, "Content-Type" to "multipart/form-data; boundary=$BOUNDARY")

    fun part(field: String, name: String?, type: String, bytes: ByteArray): ByteArray {
        val file = if (name == null) "" else "; filename=\"$name\""
        val head = "--$BOUNDARY\r\nContent-Disposition: form-data; name=\"$field\"$file\r\nContent-Type: $type\r\n\r\n"
        return head.toByteArray() + bytes + "\r\n".toByteArray()
    }

    val end = "--$BOUNDARY--\r\n".toByteArray()

    fun upload(user: User, bytes: ByteArray = png()): Image {
        val response = uploadRaw(user.token, bytes)
        assertEquals(201, response.statusCode(), String(response.body()))
        return Image(response.json().path("id").asString(), bytes)
    }

    fun download(user: User, id: String) = send("GET", "/attachments/$id", user.token)

    fun status(user: User, image: Image): Int = download(user, image.id).statusCode()

    fun state(image: Image): AttachmentState? = runBlocking {
        attachmentRepository.findById(image.id).awaitSingleOrNull()?.state
    }

    fun objectExists(id: String): Boolean = runBlocking { blobs.get(AttachmentService.key(id))?.also { it.content.toList() } != null }

    fun cypher(query: String, vararg parameters: Pair<String, Any?>): List<Map<String, Any?>> =
        runBlocking { database.query(query, *parameters) }

    fun cleanUpAfter(duration: Duration) = runBlocking { cleanup.run(OffsetDateTime.now() + duration) }

    fun ByteArray.asFlow(): Flow<ByteBuffer> = flowOf(ByteBuffer.wrap(this))

    /** A link of a sync, as api-sync writes it, and its project */
    fun syncLink(image: Image, projectId: String, owned: Boolean) = cypher(
        "MATCH (a:Attachment {id: \$id}) MERGE (:IMSProject {id: \$project}) " +
                "CREATE (:SyncAttachmentLink {projectId: \$project, owned: \$owned, state: 'ACTIVE'})-[:SYNC_ATTACHMENT]->(a)",
        "id" to image.id, "project" to projectId, "owned" to owned
    )

    companion object {
        private const val BOUNDARY = "img-boundary"
        private val isNew = AtomicBoolean(true)

        fun picture(format: String, width: Int = 40, height: Int = 30): ByteArray {
            val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
            for (x in 0 until width) for (y in 0 until height) image.setRGB(x, y, Random.nextInt())
            return ByteArrayOutputStream().also { check(ImageIO.write(image, format, it)) }.toByteArray()
        }

        fun png() = picture("png")

        private val directory by lazy {
            Files.createTempDirectory("gropius-attachments").also { it.toFile().deleteOnExit() }.resolve("blobs")
        }

        private val bucket = "public-${UUID.randomUUID()}"

        /** A directory, or a real S3 server */
        @JvmStatic
        @DynamicPropertySource
        fun storage(registry: DynamicPropertyRegistry) {
            val s3 = System.getProperty("gropius.test.s3Endpoint")
            if (s3 == null) {
                registry.add("gropius.storage.type") { "directory" }
                registry.add("gropius.storage.directory") { directory.toString() }
            } else {
                registry.add("gropius.storage.type") { "s3" }
                registry.add("gropius.storage.s3.endpoint") { s3 }
                registry.add("gropius.storage.s3.bucket") { bucket }
                registry.add("gropius.storage.s3.access-key") { "gropius-test-access" }
                registry.add("gropius.storage.s3.secret-key") { "gropius-test-secret" }
            }
        }
    }
}
