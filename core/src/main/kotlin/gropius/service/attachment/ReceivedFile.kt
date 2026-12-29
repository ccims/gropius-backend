package gropius.service.attachment

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.time.Duration
import kotlin.io.path.deleteIfExists
import kotlin.time.toKotlinDuration

/**
 * An uploaded file that was received completely and is an allowed image. Kept in a temporary file, because the storage has
 * to know the size in advance.
 */
class ReceivedFile private constructor(
    private val path: Path, val size: Int, val sha256: String, val format: ImageFormat
) {

    /** Can be collected several times */
    val content: Flow<ByteBuffer> get() = path.readFlow()

    companion object {
        /** More pixels are refused: a small file could need gigabytes of memory in the browser */
        const val MAX_PIXELS = 100_000_000L

        private val TIMEOUT = Duration.ofMinutes(10)

        /**
         * Receives [content] and runs [block] with the file, which is deleted afterwards
         *
         * @param maxBytes receiving stops as soon as there are more
         */
        suspend fun <T> receive(content: Flow<ByteBuffer>, maxBytes: Long, block: suspend (ReceivedFile) -> T): T {
            val path = withContext(Dispatchers.IO) { Files.createTempFile("gropius-attachment-", null) }
            try {
                return block(receive(path, content, maxBytes))
            } finally {
                withContext(NonCancellable + Dispatchers.IO) { path.deleteIfExists() }
            }
        }

        private suspend fun receive(path: Path, content: Flow<ByteBuffer>, maxBytes: Long): ReceivedFile =
            FileChannel.open(path, READ, WRITE).use { file ->
                val digest = MessageDigest.getInstance("SHA-256")
                var size = 0L
                withTimeoutOrNull(TIMEOUT.toKotlinDuration()) {
                    content.collect { part ->
                        size += part.remaining()
                        if (size > maxBytes) throw tooLarge(maxBytes)
                        digest.update(part.duplicate())
                        withContext(Dispatchers.IO) { while (part.hasRemaining()) file.write(part) }
                    }
                } ?: throw AttachmentException(AttachmentError.INVALID_UPLOAD, "The upload took too long")
                if (size == 0L) throw AttachmentException(AttachmentError.INVALID_UPLOAD, "The file is empty")
                val format = withContext(Dispatchers.IO) { ImageFormat.of(file) } ?: throw AttachmentException(
                    AttachmentError.TYPE_NOT_ALLOWED, "Only PNG, JPEG, GIF and WebP images are allowed"
                )
                if (format.pixels > MAX_PIXELS) {
                    throw AttachmentException(AttachmentError.TOO_LARGE, "The image has more than 100 megapixels")
                }
                ReceivedFile(path, size.toInt(), digest.digest().toHexString(), format)
            }

        fun tooLarge(maxBytes: Long) =
            AttachmentException(AttachmentError.TOO_LARGE, "The file is larger than $maxBytes bytes")
    }
}
