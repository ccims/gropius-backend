package gropius.attachment

import gropius.service.attachment.AttachmentData
import gropius.service.attachment.AttachmentError
import gropius.service.attachment.AttachmentException
import gropius.service.attachment.AttachmentProblem
import org.slf4j.LoggerFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.bodyValueAndAwait

private val logger = LoggerFactory.getLogger("gropius.attachment.AttachmentErrors")

/**
 * Runs an attachment endpoint and turns [AttachmentException]s into responses
 *
 * @param block handles the request
 * @return the response of [block], or `{"code": "<AttachmentError>", "message": "..."}`
 */
suspend fun answerAttachment(block: suspend () -> ServerResponse): ServerResponse = try {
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
