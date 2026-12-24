package gropius.apisync

import gropius.attachment.answerAttachment
import gropius.apisync.dto.SyncAttachmentInfo
import gropius.apisync.service.SyncAccessService
import gropius.apisync.service.SyncAttachmentService
import gropius.service.attachment.AttachmentError
import gropius.service.attachment.AttachmentException
import gropius.service.attachment.AttachmentOperations
import gropius.service.attachment.ReceivedFile
import graphql.GraphqlErrorBuilder
import graphql.execution.DataFetcherExceptionHandler
import graphql.execution.DataFetcherExceptionHandlerParameters
import graphql.execution.DataFetcherExceptionHandlerResult
import graphql.execution.SimpleDataFetcherExceptionHandler
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.reactive.asFlow
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.core.io.buffer.DataBufferUtils
import org.springframework.core.io.buffer.DefaultDataBufferFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.bodyAndAwait
import org.springframework.web.reactive.function.server.bodyToFlux
import org.springframework.web.reactive.function.server.bodyValueAndAwait
import org.springframework.web.reactive.function.server.coRouter
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture

/**
 * Endpoints for the content of attachments, and the codes of GraphQL errors
 */
@Configuration
class SyncAttachmentConfiguration {

    /** Provides the endpoints */
    @Bean
    fun syncAttachmentRoutes(handler: SyncAttachmentHandler) = coRouter {
        PUT("/attachments/{id}/content", handler::store)
        GET("/attachments/{id}/content", handler::read)
    }

    /**
     * Gives errors that concern one attachment the code of the endpoints as `extensions.code`. The sync goes on after
     * these, while any other error ends its cycle.
     */
    @Bean
    fun dataFetcherExceptionHandler(): DataFetcherExceptionHandler = object : SimpleDataFetcherExceptionHandler() {
        override fun handleException(
            parameters: DataFetcherExceptionHandlerParameters
        ): CompletableFuture<DataFetcherExceptionHandlerResult> {
            val exception = unwrap(parameters.exception) as? AttachmentException ?: return super.handleException(parameters)
            val error = GraphqlErrorBuilder.newError().message("%s", exception.message).path(parameters.path)
                .location(parameters.sourceLocation).extensions(mapOf("code" to exception.error.name)).build()
            return CompletableFuture.completedFuture(DataFetcherExceptionHandlerResult.newResult(error).build())
        }
    }
}

/**
 * Transfers the content of attachments. Needs the token of the sync service, in the `Authorization` header only.
 *
 * @param tokens the configured tokens
 * @param access used to run the operations as the owner of the token
 * @param attachments does the work
 * @param operations used to get the size limit
 */
@Component
class SyncAttachmentHandler(
    private val tokens: SyncTokenRegistry,
    private val access: SyncAccessService,
    private val attachments: SyncAttachmentService,
    private val operations: AttachmentOperations
) {

    /** `PUT /attachments/{id}/content?projectId=...`, the body is the file */
    suspend fun store(request: ServerRequest): ServerResponse = answer(request) { projectId, id ->
        val maxBytes = operations.limits?.maxBytes ?: Long.MAX_VALUE
        if (request.headers().contentLength().orElse(0) > maxBytes) throw ReceivedFile.tooLarge(maxBytes)
        // copied at once, so that no buffer is lost if the request is given up
        val info: SyncAttachmentInfo = attachments.store(projectId, id, request.bodyToFlux<DataBuffer>().map(::copy).asFlow())
        ServerResponse.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").bodyValueAndAwait(info)
    }

    /** `GET /attachments/{id}/content?projectId=...` */
    suspend fun read(request: ServerRequest): ServerResponse = answer(request) { projectId, id ->
        val file = attachments.open(projectId, id)
        ServerResponse.ok().contentType(MediaType.parseMediaType(file.data.contentType!!)).contentLength(file.data.size!!)
            .header(HttpHeaders.CACHE_CONTROL, "no-store").header("X-Content-Type-Options", "nosniff")
            .bodyAndAwait(file.content.map(DefaultDataBufferFactory.sharedInstance::wrap))
    }

    private suspend fun answer(
        request: ServerRequest, block: suspend (projectId: String, id: String) -> ServerResponse
    ): ServerResponse = answerAttachment {
        val header = request.headers().header(HttpHeaders.AUTHORIZATION).singleOrNull() ?: ""
        val principal = if (header.startsWith(BEARER, ignoreCase = true)) {
            tokens.authenticate(header.substring(BEARER.length).trim())
        } else {
            null
        }
        if (principal == null) throw AttachmentException(AttachmentError.UNAUTHENTICATED, "A valid token is required")
        access.withPrincipal(principal) {
            block(request.queryParam("projectId").orElse(""), request.pathVariable("id"))
        }
    }

    private fun copy(buffer: DataBuffer): ByteBuffer = try {
        ByteBuffer.allocate(buffer.readableByteCount()).also { buffer.toByteBuffer(it) }.rewind()
    } finally {
        DataBufferUtils.release(buffer)
    }

    private companion object {
        const val BEARER = "Bearer "
    }
}
