package gropius.service.attachment

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.nio.ByteBuffer

private val BLOB_KEY = Regex("[a-z0-9-]+(/[a-z0-9-]+)*")

/** Refuses keys that are not allowed by [BlobStore], among them everything that could leave a directory */
internal fun requireBlobKey(key: String) = require(BLOB_KEY.matches(key)) { "invalid key" }

/** Fails if the flow has not exactly [size] bytes, before the last part is passed on if it has more */
internal fun Flow<ByteBuffer>.exactly(size: Long): Flow<ByteBuffer> = flow {
    var seen = 0L
    collect {
        seen += it.remaining()
        check(seen <= size) { "more than the announced $size bytes" }
        emit(it)
    }
    check(seen == size) { "$seen instead of the announced $size bytes" }
}

/** Runs [block], turns every failure of the storage into [AttachmentError.STORAGE_UNAVAILABLE] */
internal inline fun <T> storage(block: () -> T): T = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: AttachmentException) {
    throw e
} catch (e: Exception) {
    throw storageUnavailable(e)
}

internal fun storageUnavailable(cause: Throwable? = null) =
    AttachmentException(AttachmentError.STORAGE_UNAVAILABLE, "The storage for images is not available", cause)
