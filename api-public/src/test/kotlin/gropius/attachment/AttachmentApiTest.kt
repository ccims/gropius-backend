package gropius.attachment

import gropius.service.attachment.AttachmentService
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import java.io.ByteArrayInputStream
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.security.KeyPairGenerator
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Callable
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Upload and download over HTTP: tokens, types, sizes, headers, refusals */
@ExtendWith(OutputCaptureExtension::class)
class AttachmentApiTest : AttachmentTestBase() {

    private fun assertRefused(status: Int, code: String, response: HttpResponse<ByteArray>) {
        assertEquals(status to code, response.statusCode() to response.json().path("code").asString(), String(response.body()))
        assertTrue(response.json().path("message").asString().isNotEmpty())
        assertEquals("application/json", response.headers().firstValue("Content-Type").get())
    }

    /** Neither a node nor an object is left behind */
    private fun <T> leavesNothing(user: User, block: () -> T): T {
        fun count() = cypher("MATCH (:GropiusUser {id: \$id})<-[:UPLOADED_BY]-(a) RETURN count(a) AS n", "id" to user.id).single()["n"]
        val before = count()
        return block().also { assertEquals(before, count()) }
    }

    @Test
    fun `every allowed type comes back as it was`() {
        val user = createUser()
        val webp = webp(40, 30)
        for ((type, bytes) in listOf("png" to picture("png"), "jpeg" to picture("jpg"), "gif" to picture("gif"), "webp" to webp)) {
            // the type the client says does not matter
            val response = uploadRaw(user.token, bytes, "C:\\bilder\\Übersicht \"1\".x", "text/html")
            assertEquals(201, response.statusCode(), String(response.body()))
            val json = response.json()
            val id = json.path("id").asString()
            assertEquals("gropius-attachment:$id", json.path("reference").asString())
            assertEquals("image/$type", json.path("contentType").asString())
            assertEquals(listOf(40, 30, bytes.size), listOf("width", "height", "size").map { json.path(it).asInt() })
            assertEquals(setOf("id", "reference", "name", "contentType", "size", "width", "height"), json.propertyNames().toSet())

            val download = download(user, id)
            assertEquals(200, download.statusCode())
            assertContentEquals(bytes, download.body())
            val headers = download.headers()
            assertEquals("image/$type", headers.firstValue("Content-Type").get())
            assertEquals(bytes.size.toString(), headers.firstValue("Content-Length").get())
            assertEquals("nosniff", headers.firstValue("X-Content-Type-Options").get())
            assertEquals("default-src 'none'; sandbox", headers.firstValue("Content-Security-Policy").get())
            assertEquals("same-origin", headers.firstValue("Cross-Origin-Resource-Policy").get())
            assertEquals("private, no-cache", headers.firstValue("Cache-Control").get())
            assertTrue(headers.firstValue("Content-Disposition").get().startsWith("inline; filename"))

            val head = send("HEAD", "/attachments/$id", user.token)
            assertEquals(200 to 0, head.statusCode() to head.body().size)
            for (name in listOf("Content-Type", "Content-Length", "ETag", "Cache-Control", "X-Content-Type-Options")) {
                assertEquals(headers.firstValue(name), head.headers().firstValue(name), name)
            }
        }
    }

    @Test
    fun `an unchanged image is not sent again, but only to those who may read it`() {
        val user = createUser()
        val image = upload(user)
        val etag = download(user, image.id).headers().firstValue("ETag").get()
        for (value in listOf(etag, "W/$etag", "\"x\", $etag", "*")) {
            for (method in listOf("GET", "HEAD")) {
                val response = send(method, "/attachments/${image.id}", user.token, null, "If-None-Match" to value)
                assertEquals(304, response.statusCode(), value)
                assertEquals(0, response.body().size)
                assertEquals("private, no-cache", response.headers().firstValue("Cache-Control").get())
            }
        }
        assertEquals(200, send("GET", "/attachments/${image.id}", user.token, null, "If-None-Match" to "\"x\"").statusCode())
        val other = send("GET", "/attachments/${image.id}", createUser().token, null, "If-None-Match" to etag)
        assertRefused(404, "NOT_FOUND", other)
    }

    @Test
    fun `only a valid token in the header is accepted`(output: CapturedOutput) {
        val user = createUser()
        val image = upload(user)
        val otherKey = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair().private
        val tokens = listOf(
            null, "", "x", "a.b.c", user.token.dropLast(5), token(user.id, validFor = Duration.ofMinutes(-1)),
            token(user.id, audience = "login"), token(user.id, key = otherKey), token(UUID.randomUUID().toString())
        )
        for (token in tokens) {
            assertRefused(401, "UNAUTHENTICATED", send("GET", "/attachments/${image.id}", token))
            assertRefused(401, "UNAUTHENTICATED", uploadRaw(token, image.bytes))
            assertEquals(401, send("HEAD", "/attachments/${image.id}", token).statusCode())
        }
        for (path in listOf("access_token", "token", "Authorization").map { "/attachments/${image.id}?$it=${user.token}" }) {
            assertRefused(401, "UNAUTHENTICATED", send("GET", path, null))
        }
        val cookie = send("GET", "/attachments/${image.id}", null, null, "Cookie" to "Authorization=Bearer ${user.token}")
        assertRefused(401, "UNAUTHENTICATED", cookie)
        val basic = send("GET", "/attachments/${image.id}", null, null, "Authorization" to "Basic ${user.token}")
        assertRefused(401, "UNAUTHENTICATED", basic)
        for (token in (tokens + user.token).filterNotNull().filter { it.length > 20 }) {
            assertFalse(token.substringAfterLast('.') in output.all, "a token is in the log")
        }
    }

    @Test
    fun `the type is decided from the bytes`() {
        val user = createUser()
        val png = png()
        val hugePng = png.copyOf().also { ByteBuffer.wrap(it).putInt(16, 10_001).putInt(20, 10_000) }
        leavesNothing(user) {
            val svg = """<svg xmlns="http://www.w3.org/2000/svg"><script>alert(1)</script></svg>"""
            val refused = listOf(
                svg.toByteArray(), "<?xml version=\"1.0\"?>$svg".toByteArray(), "<html></html>".toByteArray(), "x".toByteArray(),
                "%PDF-1.7".toByteArray(), picture("bmp"), png.copyOf(20), png.copyOfRange(1, png.size),
                picture("jpg").copyOf(60), byteArrayOf(-1, -40, -1), "GIF89a".toByteArray(), webp(40, 30).copyOf(25),
                png.copyOf().also { ByteBuffer.wrap(it).putInt(16, 0) }
            )
            for (bytes in refused) assertRefused(415, "TYPE_NOT_ALLOWED", uploadRaw(user.token, bytes))
            assertRefused(413, "TOO_LARGE", uploadRaw(user.token, hugePng))
        }
    }

    @Test
    fun `the size limit holds, whether the size is announced or not`() {
        val user = createUser()
        val largest = png().copyOf(1_000_000)
        val image = upload(user, largest)
        assertContentEquals(largest, download(user, image.id).body())
        leavesNothing(user) {
            assertRefused(413, "TOO_LARGE", uploadRaw(user.token, png().copyOf(1_000_001)))
            for (size in listOf(1_000_001, 20_000_000)) {
                val body = part("file", "a.png", "image/png", png().copyOf(size)) + end
                val chunked = HttpRequest.BodyPublishers.ofInputStream { ByteArrayInputStream(body) }
                val headers = "Content-Type" to "multipart/form-data; boundary=img-boundary"
                val response = send("POST", "/attachments", user.token, null, headers, publisher = chunked)
                assertRefused(413, "TOO_LARGE", response)
            }
        }
    }

    @Test
    fun `exactly one file is accepted`(output: CapturedOutput) {
        val user = createUser()
        val file = part("file", "a.png", "image/png", png())
        leavesNothing(user) {
            val bodies = listOf(
                end, file + file + end, file + part("text", null, "text/plain", "x".toByteArray()) + end,
                part("text", null, "text/plain", "x".toByteArray()) + file + end,
                part("other", "a.png", "image/png", png()) + end, part("file", null, "image/png", png()) + end,
                part("file", "a.png", "image/png", ByteArray(0)) + end, file.copyOf(file.size - 10), ByteArray(0),
                "nonsense".toByteArray()
            )
            bodies.forEachIndexed { index, body ->
                val response = sendMultipart(user.token, body)
                assertEquals(400 to "INVALID_UPLOAD", response.statusCode() to response.json().path("code").asString(), "body $index")
            }
            for (type in listOf("image/png", "application/json", "multipart/form-data")) {
                assertRefused(400, "INVALID_UPLOAD", send("POST", "/attachments", user.token, png(), "Content-Type" to type))
            }
            assertRefused(400, "INVALID_UPLOAD", send("POST", "/attachments", user.token, png()))
            // refused while the rest is still being received
            val large = part("other", "a.png", "image/png", ByteArray(900_000)) + file + end
            Executors.newFixedThreadPool(8).use { pool ->
                pool.invokeAll(List(200) { Callable { sendMultipart(user.token, large).statusCode() } }).forEach { assertEquals(400, it.get()) }
            }
        }
        assertFalse("IllegalReferenceCount" in output.all, "a buffer was released twice")
    }

    @Test
    fun `at most 100 files per hour, also at the same time`() {
        val user = createUser()
        repeat(95) {
            cypher(
                """MATCH (u:GropiusUser {id: ${'$'}id})
                CREATE (:Attachment {id: randomUUID(), state: 'STORED', size: 1, createdAt: datetime() - duration('PT59M')})-[:UPLOADED_BY]->(u)""",
                "id" to user.id
            )
        }
        val responses = Executors.newFixedThreadPool(12).use { pool ->
            pool.invokeAll((1..12).map { Callable { uploadRaw(user.token, png()) } }).map { it.get() }
        }
        assertEquals(mapOf(201 to 5, 429 to 7), responses.groupingBy { it.statusCode() }.eachCount())
        val refused = responses.first { it.statusCode() == 429 }
        assertRefused(429, "TOO_MANY_UPLOADS", refused)
        assertTrue(refused.headers().firstValue("Retry-After").get().toInt() in 1..60)
        assertEquals(201, uploadRaw(createUser().token, png()).statusCode())
        cypher("MATCH (:GropiusUser {id: \$id})<-[:UPLOADED_BY]-(a) SET a.createdAt = datetime() - duration('PT61M')", "id" to user.id)
        assertEquals(201, uploadRaw(user.token, png()).statusCode())
    }

    @Test
    fun `at most 200 MB per hour`() {
        val user = createUser()
        val image = upload(user)
        cypher("MATCH (a:Attachment {id: \$id}) SET a.size = \$size", "id" to image.id, "size" to AttachmentService.MAX_UPLOAD_BYTES - 100)
        assertRefused(429, "TOO_MANY_UPLOADS", uploadRaw(user.token, png()))
    }

    @Test
    fun `failed uploads count, too`() {
        val user = createUser()
        val refused = List(AttachmentService.MAX_ATTEMPTS + 1) { sendMultipart(user.token, end) }
        assertEquals(List(AttachmentService.MAX_ATTEMPTS) { 400 } + 429, refused.map { it.statusCode() })
        assertRefused(429, "TOO_MANY_UPLOADS", refused.last())
        assertTrue(refused.last().headers().firstValue("Retry-After").get().toInt() in 3000..3600)
        assertEquals(201, uploadRaw(createUser().token, png()).statusCode())
    }

    @Test
    fun `a user has only a few uploads at the same time, the others wait`() {
        val user = createUser()
        val running = AtomicInteger()
        val most = AtomicInteger()
        blobs.onPut = { written ->
            if (!written) {
                most.accumulateAndGet(running.incrementAndGet(), ::maxOf)
                delay(200)
            } else {
                running.decrementAndGet()
            }
        }
        Executors.newFixedThreadPool(9).use { pool ->
            val statuses = pool.invokeAll(List(9) { Callable { uploadRaw(user.token, png()).statusCode() } }).map { it.get() }
            assertEquals(List(9) { 201 }, statuses)
        }
        assertEquals(AttachmentService.MAX_PARALLEL_UPLOADS, most.get())
    }

    @Test
    fun `a user has only a few downloads at the same time, the others wait`() = runBlocking {
        val user = createUser()
        val image = upload(user)
        val release = CompletableDeferred<Unit>()
        val started = AtomicInteger()
        withContext(Dispatchers.IO) {
            val downloads = List(AttachmentService.MAX_PARALLEL_DOWNLOADS + 2) {
                async { attachmentService.open(user.context, image.id).content.collect { started.incrementAndGet(); release.await() } }
            }
            withTimeoutOrNull(30_000) { while (started.get() < AttachmentService.MAX_PARALLEL_DOWNLOADS) delay(50) }
            // time for the others to start, too, if nothing held them back
            delay(1000)
            assertEquals(AttachmentService.MAX_PARALLEL_DOWNLOADS, started.get())
            assertEquals(200, status(createUser(admin = true), image))
            release.complete(Unit)
            downloads.awaitAll()
        }
        assertEquals(200, status(user, image))
    }

    @Test
    fun `a failing storage leaves nothing that looks complete`() {
        val user = createUser()
        for (afterwards in listOf(false, true)) {
            blobs.onPut = { if (it == afterwards) throw java.io.IOException("storage is gone") }
            leavesNothing(user) { assertEquals(500, uploadRaw(user.token, png()).statusCode()) }
        }
        blobs.onPut = { throw gropius.service.attachment.AttachmentException(gropius.service.attachment.AttachmentError.STORAGE_UNAVAILABLE, "gone") }
        leavesNothing(user) { assertRefused(503, "STORAGE_UNAVAILABLE", uploadRaw(user.token, png())) }
        blobs.onPut = {}
        assertEquals(200, status(user, upload(user)))
    }

    @Test
    fun `strange ids are not found`() {
        val user = createUser(admin = true)
        for (id in listOf("x", "..%2f..%2fetc%2fpasswd", UUID.randomUUID().toString(), UUID.randomUUID().toString().uppercase(), user.id)) {
            assertRefused(404, "NOT_FOUND", send("GET", "/attachments/$id", user.token))
        }
    }

    /** Lossy WebP, only the header is valid */
    private fun webp(width: Int, height: Int): ByteArray {
        val buffer = ByteBuffer.allocate(100).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray()).putInt(92).put("WEBPVP8 ".toByteArray()).putInt(80)
        buffer.put(byteArrayOf(0, 0, 0, 0x9d.toByte(), 1, 0x2a)).putShort(width.toShort()).putShort(height.toShort())
        return buffer.array()
    }
}
