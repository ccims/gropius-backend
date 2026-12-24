package gropius.service.attachment

/**
 * Errors of the attachment endpoints (api-public and api-sync), sent as `{"code": "<name>", "message": "..."}`.
 * Clients decide by [name], never by the message.
 *
 * @param status the HTTP status
 */
enum class AttachmentError(val status: Int) {
    /** No, invalid or expired token */
    UNAUTHENTICATED(401),

    /** Does not exist, or may not be read: the same answer for both */
    NOT_FOUND(404),

    /** Exists, but there is no content (yet) */
    NO_CONTENT(409),

    /** No multipart request with exactly one part `file`, or an empty file */
    INVALID_UPLOAD(400),
    TOO_LARGE(413),

    /** The bytes are of no allowed type, whatever the client said */
    TYPE_NOT_ALLOWED(415),
    TOO_MANY_UPLOADS(429),

    /** The storage has reached a limit that the admin has set */
    QUOTA(507),

    /** No storage is configured, or it does not answer */
    STORAGE_UNAVAILABLE(503)
}

/** The operation failed with [error]; [message] may be shown to users. */
class AttachmentException(val error: AttachmentError, message: String, cause: Throwable? = null) :
    RuntimeException(message, cause)
