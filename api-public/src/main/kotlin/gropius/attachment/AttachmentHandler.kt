package gropius.attachment

import gropius.authentication.AccessTokenService
import gropius.authentication.InvalidAccessTokenException
import gropius.authorization.GropiusAuthorizationContext
import gropius.service.attachment.AttachmentData
import gropius.service.attachment.AttachmentError
import gropius.service.attachment.AttachmentException
import gropius.service.attachment.AttachmentProblem
import gropius.service.attachment.AttachmentReference
import gropius.service.attachment.AttachmentService
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.reactive.asFlow
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import org.springframework.core.ResolvableType
import org.springframework.core.codec.DecodingException
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.core.io.buffer.DataBufferLimitException
import org.springframework.core.io.buffer.DataBufferUtils
import org.springframework.core.io.buffer.DefaultDataBufferFactory
import org.springframework.http.ContentDisposition
import org.springframework.http.ETag
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.codec.multipart.FilePartEvent
import org.springframework.http.codec.multipart.PartEvent
import org.springframework.http.codec.multipart.PartEventHttpMessageReader
import org.springframework.http.server.reactive.ServerHttpRequestDecorator
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.bodyAndAwait
import org.springframework.web.reactive.function.server.bodyValueAndAwait
import org.springframework.web.reactive.function.server.buildAndAwait
import org.springframework.web.server.ServerWebInputException
import reactor.core.publisher.Flux
import java.net.URI
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Consumer

/**
 * Upload and download of images. The same access token as for GraphQL, but only in the `Authorization` header: a token in
 * an address would end up in logs, the history and referrers.
 *
 * @param accessTokenService used to verify the token
 * @param attachmentService does the work
 */
@Component
class AttachmentHandler(
    private val accessTokenService: AccessTokenService, private val attachmentService: AttachmentService
) {

    private val logger = LoggerFactory.getLogger(AttachmentHandler::class.java)
    private val partReader = PartEventHttpMessageReader()

    /**
     * `POST /attachments`, multipart with exactly one part `file`
     */
    suspend fun upload(request: ServerRequest): ServerResponse = answer {
        val user = authenticate(request)
        val limits = attachmentService.limits
            ?: throw AttachmentException(AttachmentError.STORAGE_UNAVAILABLE, "No storage for images is configured")
        if (request.headers().contentType().filter { it.isCompatibleWith(MediaType.MULTIPART_FORM_DATA) }.isEmpty) {
            throw invalidUpload()
        }
        val announced = request.headers().contentLength()
        if (announced.isPresent && announced.asLong > limits.maxBytes + MULTIPART_OVERHEAD) {
            throw AttachmentException(AttachmentError.TOO_LARGE, "The file is larger than ${limits.maxBytes} bytes")
        }
        val data = try {
            receive(request) { name, content -> attachmentService.upload(user, name, content) }
        } catch (e: Exception) {
            throw if (generateSequence<Throwable>(e) { it.cause }.any(::isBrokenRequest)) invalidUpload() else e
        }
        ServerResponse.created(URI("/attachments/${data.id}")).header(HttpHeaders.CACHE_CONTROL, "no-store")
            .bodyValueAndAwait(UploadedAttachment(data))
    }

    /**
     * `GET /attachments/{id}`
     */
    suspend fun download(request: ServerRequest): ServerResponse = answer {
        val user = authenticate(request)
        val data = attachmentService.describe(user, request.pathVariable("id"))
        if (isKnown(request, data)) return@answer notModified(data)
        val content = attachmentService.open(user, data.id).content
        response(data).bodyAndAwait(content.map(DefaultDataBufferFactory.sharedInstance::wrap))
    }

    /**
     * `HEAD /attachments/{id}`: the same without a body
     */
    suspend fun head(request: ServerRequest): ServerResponse = answer {
        val user = authenticate(request)
        val data = attachmentService.describe(user, request.pathVariable("id"))
        if (isKnown(request, data)) notModified(data) else response(data).buildAndAwait()
    }

    private suspend fun authenticate(request: ServerRequest): GropiusAuthorizationContext {
        val header = request.headers().header(HttpHeaders.AUTHORIZATION).singleOrNull()
        if (header == null || !header.startsWith("Bearer ", ignoreCase = true)) {
            throw AttachmentException(AttachmentError.UNAUTHENTICATED, "An access token is required")
        }
        return try {
            accessTokenService.authenticate(header)
        } catch (e: InvalidAccessTokenException) {
            throw AttachmentException(AttachmentError.UNAUTHENTICATED, "The access token is not valid")
        }
    }

    /**
     * Passes the only part on while it is received, without collecting it first.
     *
     * If the request is refused before its end, the parser must not be cancelled: it would release a buffer twice that may
     * be in use by another request already. Instead, the request ends early for it.
     */
    private suspend fun <T> receive(request: ServerRequest, block: suspend (String, Flow<ByteBuffer>) -> T): T =
        coroutineScope {
            val refused = AtomicBoolean()
            val body = object : ServerHttpRequestDecorator(request.exchange().request) {
                override fun getBody(): Flux<DataBuffer> = super.getBody().takeWhile { buffer ->
                    !refused.get().also { if (it) DataBufferUtils.release(buffer) }
                }
            }
            val events = partReader.read(ResolvableType.forClass(PartEvent::class.java), body, emptyMap()).map(::PartChunk)
                .onErrorComplete { refused.get() }
                .contextWrite { it.put(ON_ERROR_DROPPED, Consumer<Throwable> { e -> logger.debug("Dropped: {}", e.toString()) }) }
                .asFlow().buffer(1).produceIn(this)
            try {
                val first = events.receiveCatching().let { it.getOrNull() ?: throw (it.exceptionOrNull() ?: invalidUpload()) }
                if (first.name != "file" || first.filename == null) throw invalidUpload()
                block(first.filename, content(first, events))
            } finally {
                refused.set(true)
                withTimeoutOrNull(STOP_TIMEOUT_MS) { while (events.receiveCatching().isSuccess) Unit }
                events.cancel()
            }
        }

    /** The bytes of the part; fails if another part follows */
    private fun content(first: PartChunk, events: ReceiveChannel<PartChunk>): Flow<ByteBuffer> = flow {
        emit(first.bytes)
        var last = first.isLast
        for (chunk in events) {
            if (last) throw invalidUpload()
            emit(chunk.bytes)
            last = chunk.isLast
        }
        if (!last) throw invalidUpload()
    }

    /** Copy of a [PartEvent], whose buffer is released at once: so none can be lost when the request is given up */
    private class PartChunk(event: PartEvent) {
        val name: String = event.name()
        val filename: String? = (event as? FilePartEvent)?.filename()
        val isLast: Boolean = event.isLast
        val bytes: ByteBuffer = event.content().let { buffer ->
            try {
                ByteBuffer.allocate(buffer.readableByteCount()).also { buffer.toByteBuffer(it) }.rewind()
            } finally {
                DataBufferUtils.release(buffer)
            }
        }
    }

    private fun isBrokenRequest(e: Throwable) =
        e is DecodingException || e is DataBufferLimitException || e is ServerWebInputException

    private fun invalidUpload() = AttachmentException(
        AttachmentError.INVALID_UPLOAD, "Expected a multipart request with exactly one part \"file\""
    )

    private fun etag(data: AttachmentData) = "\"${data.sha256}\""

    private fun isKnown(request: ServerRequest, data: AttachmentData): Boolean =
        request.headers().header(HttpHeaders.IF_NONE_MATCH).flatMap { ETag.parse(it) }
            .any { it.isWildcard || it.tag == data.sha256 }

    private suspend fun notModified(data: AttachmentData): ServerResponse =
        ServerResponse.status(HttpStatus.NOT_MODIFIED).headers { it.protect(data) }.buildAndAwait()

    private fun response(data: AttachmentData): ServerResponse.BodyBuilder =
        ServerResponse.ok().headers { headers ->
            headers.contentType = MediaType.parseMediaType(data.contentType!!)
            headers.contentLength = data.size!!
            headers.contentDisposition = ContentDisposition.inline().filename(data.name, Charsets.UTF_8).build()
            headers.protect(data)
        }

    /** The browser must not guess the type, run anything, or show the image without asking for permission again */
    private fun HttpHeaders.protect(data: AttachmentData) {
        eTag = etag(data)
        cacheControl = "private, no-cache"
        set("X-Content-Type-Options", "nosniff")
        set("Content-Security-Policy", "default-src 'none'; sandbox")
        set("Cross-Origin-Resource-Policy", "same-origin")
    }

    /** Turns [AttachmentException]s into responses */
    private suspend fun answer(block: suspend () -> ServerResponse): ServerResponse = try {
        block()
    } catch (e: AttachmentException) {
        val problem = e.cause as? AttachmentProblem
        if (e.error == AttachmentError.STORAGE_UNAVAILABLE && e.cause != null) {
            logger.warn("The storage for images does not answer: {}", e.cause.toString())
        }
        val response = ServerResponse.status(e.error.status).contentType(MediaType.APPLICATION_JSON)
            .header(HttpHeaders.CACHE_CONTROL, "no-store")
        if (e.error == AttachmentError.UNAUTHENTICATED) response.header(HttpHeaders.WWW_AUTHENTICATE, "Bearer")
        problem?.retryAfter?.let { response.header(HttpHeaders.RETRY_AFTER, it.plusMillis(999).toSeconds().toString()) }
        response.bodyValueAndAwait(errorBody(e, problem?.data))
    }

    private fun errorBody(e: AttachmentException, data: AttachmentData?): Map<String, Any?> {
        val body = mapOf("code" to e.error.name, "message" to e.message)
        if (data == null) return body
        return body + mapOf("state" to data.state.name, "reason" to data.reason?.name, "sourceUrl" to data.sourceUrl)
    }

    companion object {
        /** Boundaries and headers around the file */
        private const val MULTIPART_OVERHEAD = 64 * 1024

        /** Reactor's key for a handler of errors nobody receives. The parser reports a broken request twice. */
        private const val ON_ERROR_DROPPED = "reactor.onErrorDropped.local"

        /** How long to wait for the next part of a request that was refused */
        private const val STOP_TIMEOUT_MS = 1_000L
    }

}

/**
 * Answer to an upload
 */
class UploadedAttachment(
    val id: String,
    val reference: String,
    val name: String,
    val contentType: String?,
    val size: Long?,
    val width: Int?,
    val height: Int?
) {
    constructor(data: AttachmentData) : this(
        data.id, AttachmentReference.of(data.id), data.name, data.contentType, data.size, data.width, data.height
    )
}
