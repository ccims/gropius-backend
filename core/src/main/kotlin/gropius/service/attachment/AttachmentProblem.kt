package gropius.service.attachment

import java.time.Duration

/**
 * What an [AttachmentException] says besides its code; set as its `cause`.
 *
 * @param data for [AttachmentError.NO_CONTENT]: the attachment, whose state and reason are part of the answer
 * @param retryAfter for [AttachmentError.TOO_MANY_UPLOADS] and [AttachmentError.QUOTA]: when to try again
 */
class AttachmentProblem(val data: AttachmentData? = null, val retryAfter: Duration? = null) :
    RuntimeException(null, null, false, false)
