package gropius.service.attachment

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** What [S3BlobStore] does with its connections, against a server that pretends to be S3 */
class S3BlobStoreConnectionsTest {

    private val content = ByteArray(3_000_000) { it.toByte() }
    private val bodies = AtomicInteger()

    /** The size the server says without sending the content */
    private var announced = content.size

    /** The token of the last PUT */
    @Volatile
    private var written: String? = null

    private val threads = Executors.newCachedThreadPool()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 200).apply {
        executor = threads
        createContext("/") { exchange ->
            exchange.use {
                when {
                    it.requestURI.path.trimEnd('/') == "/gropius" -> {
                        val list = "<ListBucketResult><IsTruncated>false</IsTruncated></ListBucketResult>".toByteArray()
                        it.sendResponseHeaders(200, list.size.toLong())
                        it.responseBody.write(list)
                    }

                    it.requestMethod == "PUT" -> {
                        it.requestBody.readAllBytes()
                        written = it.requestHeaders.getFirst("x-amz-meta-gropius-token")
                        it.sendResponseHeaders(200, -1)
                    }

                    !it.requestURI.path.endsWith("/there") -> it.sendResponseHeaders(404, -1)
                    it.requestMethod == "HEAD" -> {
                        it.responseHeaders["Content-Length"] = "$announced"
                        written?.let { token -> it.responseHeaders["X-Amz-Meta-Gropius-Token"] = token }
                        it.sendResponseHeaders(200, -1)
                    }

                    else -> {
                        bodies.incrementAndGet()
                        it.sendResponseHeaders(200, content.size.toLong())
                        it.responseBody.write(content)
                    }
                }
            }
        }
        start()
    }
    private val store = S3BlobStore(AttachmentStorageProperties.S3("http://127.0.0.1:${server.address.port}", accessKey = "a", secretKey = "b"))

    @AfterEach
    fun stop() {
        store.close()
        server.stop(0)
        threads.shutdownNow()
    }

    private suspend fun read() = withTimeout(20_000) { assertNotNull(store.get("there")).content.toList().sumOf { it.remaining() } }

    @Test
    fun `the token is sent and read as metadata`() = runBlocking {
        assertNull(assertNotNull(store.get("there")).token)
        store.put("there", "image/png", 1, flowOf(ByteBuffer.allocate(1)), "a-token")
        assertEquals("a-token", written)
        assertEquals("a-token", assertNotNull(store.get("there")).token)
        store.put("there", "image/png", 1, flowOf(ByteBuffer.allocate(1)))
        assertNull(written)
    }

    @Test
    fun `content that nobody reads blocks nothing`() = runBlocking {
        val unread = List(300) { withTimeout(20_000) { assertNotNull(store.get("there")) } }
        assertEquals(List(300) { content.size.toLong() }, unread.map { it.size })
        assertEquals(0, bodies.get())
        assertEquals(content.size, read())
        assertNull(store.get("missing"))
    }

    @Test
    fun `content of another size than announced is refused, and its connection is free again`() = runBlocking {
        announced = 10
        repeat(200) {
            val blob = assertNotNull(store.get("there"))
            assertEquals(AttachmentError.STORAGE_UNAVAILABLE, assertFailsWith<AttachmentException> { withTimeout(20_000) { blob.content.toList() } }.error)
        }
        announced = content.size
        assertEquals(content.size, read())
    }
}
