package gropius.service.attachment

import kotlinx.coroutines.flow.Flow
import java.nio.ByteBuffer
import java.time.Instant

/**
 * Storage for the bytes of attachments. Knows neither users nor types.
 *
 * Keys consist of `[a-z0-9/-]`. Every failure to reach the storage is an [AttachmentException] with
 * [AttachmentError.STORAGE_UNAVAILABLE].
 */
interface BlobStore {

    /**
     * Stores [content] under [key], replacing what is there. Readers see the old or the new content, never a part.
     *
     * @param size the exact number of bytes in [content]
     * @param token kept with the content, see [AttachmentObjects.uploadToken]
     */
    suspend fun put(key: String, contentType: String, size: Long, content: Flow<ByteBuffer>, token: String? = null)

    /**
     * The content, or `null` if there is none. It is only requested when the flow is collected, at most once: a [Blob] that
     * nobody reads holds nothing.
     */
    suspend fun get(key: String): Blob?

    /** Removes the content; no error if there is none. */
    suspend fun delete(key: String)

    /** All keys that start with [prefix], for the clean-up. */
    fun list(prefix: String): Flow<BlobEntry>
}

class Blob(val size: Long, val token: String?, val content: Flow<ByteBuffer>)

data class BlobEntry(val key: String, val size: Long, val lastModified: Instant)
