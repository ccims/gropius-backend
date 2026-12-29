package gropius.service.attachment

import com.github.dockerjava.api.model.HostConfig
import com.github.dockerjava.api.model.PortBinding
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.condition.EnabledIf
import org.junit.jupiter.api.io.TempDir
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What every [BlobStore] has to do */
abstract class BlobStoreTest {

    abstract val store: BlobStore

    protected fun key() = "attachments/${UUID.randomUUID()}"

    protected fun ByteArray.parts(size: Int = 10_000): Flow<ByteBuffer> = flow {
        for (from in indices step size) emit(ByteBuffer.wrap(this@parts, from, minOf(size, this@parts.size - from)))
    }

    protected suspend fun read(key: String): ByteArray? = store.get(key)?.let { blob ->
        val bytes = blob.content.toList().map { part -> ByteArray(part.remaining()).also { part.get(it) } }
        bytes.fold(ByteArray(0), ByteArray::plus).also { assertEquals(it.size.toLong(), blob.size) }
    }

    @Test
    fun `stores, replaces, lists and deletes`() = runBlocking {
        val key = key()
        val first = Random(1).nextBytes(3_000_000)
        store.put(key, "image/png", first.size.toLong(), first.parts())
        assertContentEquals(first, read(key))
        val entry = store.list("attachments/").toList().single { it.key == key }
        assertEquals(first.size.toLong(), entry.size)
        assertTrue(Duration.between(entry.lastModified, Instant.now()).abs() < Duration.ofMinutes(5))
        assertTrue(store.list("other/").toList().isEmpty())
        val second = Random(2).nextBytes(1)
        store.put(key, "image/gif", 1, second.parts())
        assertContentEquals(second, read(key))
        store.delete(key)
        assertNull(read(key))
        store.delete(key)
        assertTrue(store.list("attachments/").toList().none { it.key == key })
    }

    @Test
    fun `an object keeps the token of its last writer`() = runBlocking {
        val key = key()
        for (token in listOf("a-1", null, "b-2")) {
            store.put(key, "image/png", 3, byteArrayOf(1, 2, 3).parts(), token)
            assertEquals(token, assertNotNull(store.get(key)).token)
        }
        assertEquals(listOf(key), store.list("").toList().map { it.key }.filter { key.substringAfter('/') in it })
        store.delete(key)
        store.put(key, "image/png", 3, byteArrayOf(1, 2, 3).parts())
        assertNull(assertNotNull(store.get(key)).token)
        store.delete(key)
    }

    @Test
    fun `what does not exist is null`() = runBlocking { assertNull(store.get(key())) }

    @Test
    fun `a failed put leaves the old content`() = runBlocking {
        val key = key()
        val old = Random(3).nextBytes(1000)
        store.put(key, "image/png", 1000, old.parts())
        val bytes = Random(4).nextBytes(200_000)
        val failing = flow { emit(ByteBuffer.wrap(bytes)); throw IllegalStateException("connection lost") }
        for ((size, content) in listOf(400_000L to failing, 200_001L to bytes.parts(), 199_999L to bytes.parts())) {
            val e = assertFailsWith<AttachmentException> { store.put(key, "image/png", size, content) }
            assertEquals(AttachmentError.STORAGE_UNAVAILABLE, e.error)
            assertContentEquals(old, read(key))
        }
    }

    @Test
    fun `refuses keys outside`() = runBlocking {
        for (key in listOf("../x", "a/../../x", "/etc/passwd", "", "a//b", "A", ".tmp/x")) {
            assertThrows<IllegalArgumentException> { runBlocking { store.get(key) } }
            assertThrows<IllegalArgumentException> { runBlocking { store.put(key, "image/png", 0, flowOf()) } }
            assertThrows<IllegalArgumentException> { runBlocking { store.delete(key) } }
        }
    }

    @Test
    fun `many at the same time`() = runBlocking {
        val contents = (1..20).associate { key() to Random(it).nextBytes(100_000 + it) }
        contents.map { (key, bytes) -> async { store.put(key, "image/png", bytes.size.toLong(), bytes.parts()) } }.awaitAll()
        contents.map { (key, bytes) -> async { assertContentEquals(bytes, read(key)) } }.awaitAll()
        assertEquals(contents.keys, store.list("attachments/").toList().map { it.key }.toSet().intersect(contents.keys))
        contents.keys.forEach { store.delete(it) }
    }
}

class DirectoryBlobStoreTest : BlobStoreTest() {

    @TempDir
    lateinit var directory: Path

    override val store by lazy { DirectoryBlobStore(directory.resolve("blobs")) }

    @Test
    fun `leaves no temporary files and removes old ones`() = runBlocking {
        store.put(key(), "image/png", 3, byteArrayOf(1, 2, 3).parts())
        val temporary = directory.resolve("blobs/.tmp")
        assertEquals(0, Files.list(temporary).use { it.count() })
        val old = Files.write(temporary.resolve("old"), byteArrayOf(1))
        Files.setLastModifiedTime(old, FileTime.from(Instant.now() - Duration.ofDays(2)))
        val new = Files.write(temporary.resolve("new"), byteArrayOf(1))
        assertEquals(1, store.list("").toList().size)
        assertTrue(!Files.exists(old) && Files.exists(new))
    }
}

/** [S3BlobStore] against a real RustFS */
@EnabledIf(value = "available", disabledReason = "needs -Dgropius.test.s3Endpoint")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class S3BlobStoreTest : BlobStoreTest() {

    private val bucket = "test-${UUID.randomUUID()}"
    override val store = S3BlobStore(properties())

    private fun properties(accessKey: String = ACCESS_KEY, secretKey: String = SECRET_KEY, endpoint: String = Companion.endpoint) =
        AttachmentStorageProperties.S3(endpoint, "us-east-1", bucket, accessKey, secretKey)

    @AfterAll
    fun close() = store.close()

    @Test
    fun `a missing bucket is empty, and created by the first put`() = runBlocking {
        val fresh = S3BlobStore(AttachmentStorageProperties.S3(endpoint, "us-east-1", "fresh-${UUID.randomUUID()}", ACCESS_KEY, SECRET_KEY))
        assertNull(fresh.get(key()))
        fresh.delete(key())
        assertTrue(fresh.list("").toList().isEmpty())
        (1..5).map { async { fresh.put(key(), "image/png", 3, byteArrayOf(1, 2, 3).parts()) } }.awaitAll()
        assertEquals(5, fresh.list("attachments/").toList().size)
        fresh.close()
    }

    @Test
    fun `lists more than one page`() = runBlocking {
        val prefix = "page-${UUID.randomUUID()}"
        (1..1005).chunked(50).forEach { chunk ->
            chunk.map { async { store.put("$prefix/$it", "image/png", 1, byteArrayOf(1).parts()) } }.awaitAll()
        }
        assertEquals(1005, store.list("$prefix/").toList().map { it.key }.toSet().size)
    }

    @Test
    fun `nobody reads without the keys`() = runBlocking {
        val key = key()
        store.put(key, "image/png", 3, byteArrayOf(1, 2, 3).parts())
        val request = HttpRequest.newBuilder(URI("$endpoint/$bucket/$key")).build()
        val response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString())
        assertEquals(403, response.statusCode())
        S3BlobStore(properties(secretKey = "wrong-secret-key")).use { other ->
            val e = assertFailsWith<AttachmentException> { other.get(key) }
            assertEquals(AttachmentError.STORAGE_UNAVAILABLE, e.error)
        }
    }

    @Test
    fun `an unreachable storage is reported as such`() = runBlocking {
        S3BlobStore(properties(endpoint = "http://127.0.0.1:1")).use { other ->
            val calls = listOf<suspend () -> Any?>(
                { other.get(key()) }, { other.delete(key()) }, { other.list("").toList() },
                { other.put(key(), "image/png", 1, byteArrayOf(1).parts()) }
            )
            for (call in calls) {
                assertEquals(AttachmentError.STORAGE_UNAVAILABLE, assertFailsWith<AttachmentException> { call() }.error)
            }
        }
    }

    @Test
    fun `content that is not read to the end does not block`() = runBlocking {
        val key = key()
        val bytes = Random(5).nextBytes(5_000_000)
        store.put(key, "image/png", bytes.size.toLong(), bytes.parts())
        repeat(60) {
            assertFailsWith<IllegalStateException> { assertNotNull(store.get(key)).content.collect { error("client is gone") } }
        }
        assertContentEquals(bytes, read(key))
    }

    companion object {
        /** The version of `docker-compose.yaml` */
        private const val IMAGE = "rustfs/rustfs:1.1.0"
        val ACCESS_KEY: String = System.getProperty("gropius.test.s3AccessKey") ?: "gropius-test-access"
        val SECRET_KEY: String = System.getProperty("gropius.test.s3SecretKey") ?: "gropius-test-secret"

        val endpoint: String by lazy {
            System.getProperty("gropius.test.s3Endpoint").takeUnless { it == "docker" } ?: run {
                val container = GenericContainer(DockerImageName.parse(IMAGE))
                    .withEnv(mapOf("RUSTFS_ACCESS_KEY" to ACCESS_KEY, "RUSTFS_SECRET_KEY" to SECRET_KEY, "RUSTFS_CONSOLE_ENABLE" to "false"))
                    .withExposedPorts(9000)
                    .withCreateContainerCmdModifier { it.withHostConfig((it.hostConfig ?: HostConfig()).withPortBindings(PortBinding.parse("127.0.0.1::9000"))) }
                    .waitingFor(Wait.forHttp("/health/ready").forPort(9000).withStartupTimeout(Duration.ofMinutes(2)))
                container.start()
                "http://127.0.0.1:${container.getMappedPort(9000)}"
            }
        }

        @JvmStatic
        fun available(): Boolean = System.getProperty("gropius.test.s3Endpoint") != null
    }
}
