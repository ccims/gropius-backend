package gropius.service.attachment

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * Type and size of an image
 */
data class ImageFormat(val contentType: String, val width: Int, val height: Int) {

    val pixels: Long get() = width.toLong() * height

    companion object {
        const val PNG = "image/png"
        const val JPEG = "image/jpeg"
        const val GIF = "image/gif"
        const val WEBP = "image/webp"

        /** The allowed types. No SVG: opened in its own tab, it could run scripts on the origin of Gropius. */
        val contentTypes = listOf(PNG, JPEG, GIF, WEBP)

        /** JPEG: number of segments before the one with the size. Real files have a few dozen. */
        private const val MAX_SEGMENTS = 10_000

        /**
         * Finds the format from the bytes, whatever the client said
         *
         * @return the format, `null` if it is none of [contentTypes] or the header is broken
         */
        fun of(file: FileChannel): ImageFormat? {
            val head = file.bytes(0, 30)
            val format = when {
                head.startsWith("\u0089PNG\r\n\u001a\n") && head.hasText(12, "IHDR") && head.limit() >= 24 ->
                    ImageFormat(PNG, head.getInt(16), head.getInt(20))

                (head.startsWith("GIF87a") || head.startsWith("GIF89a")) && head.limit() >= 10 -> {
                    head.order(ByteOrder.LITTLE_ENDIAN)
                    ImageFormat(GIF, head.short(6), head.short(8))
                }

                head.startsWith("RIFF") && head.hasText(8, "WEBP") && head.limit() >= 30 -> webp(head)
                head.startsWith("\u00ff\u00d8\u00ff") -> jpeg(file)
                else -> null
            }
            return format?.takeIf { it.width > 0 && it.height > 0 }
        }

        private fun webp(head: ByteBuffer): ImageFormat? {
            head.order(ByteOrder.LITTLE_ENDIAN)
            return when {
                head.hasText(12, "VP8 ") && head.hasText(23, "\u009d\u0001\u002a") ->
                    ImageFormat(WEBP, head.short(26) and 0x3fff, head.short(28) and 0x3fff)

                head.hasText(12, "VP8L") && head.byte(20) == 0x2f -> {
                    val bits = head.getInt(21)
                    ImageFormat(WEBP, (bits and 0x3fff) + 1, (bits ushr 14 and 0x3fff) + 1)
                }

                head.hasText(12, "VP8X") -> ImageFormat(
                    WEBP, (head.short(24) or (head.byte(26) shl 16)) + 1, (head.short(27) or (head.byte(29) shl 16)) + 1
                )

                else -> null
            }
        }

        /** Goes from segment to segment until the start of frame, which has the size */
        private fun jpeg(file: FileChannel): ImageFormat? {
            var position = 2L
            repeat(MAX_SEGMENTS) {
                val segment = file.bytes(position, 9)
                if (segment.limit() < 9 || segment.byte(0) != 0xff) return null
                val marker = segment.byte(1)
                when (marker) {
                    0xff -> position++ // fill byte
                    0x01, in 0xd0..0xd7 -> position += 2 // no content
                    in 0xc0..0xcf -> if (marker != 0xc4 && marker != 0xc8 && marker != 0xcc) {
                        return ImageFormat(JPEG, segment.short(7), segment.short(5))
                    } else {
                        position += 2 + segment.short(2)
                    }

                    0xd8, 0xd9, 0xda -> return null // image data or the end before the size
                    else -> position += 2 + segment.short(2)
                }
            }
            return null
        }

        private fun FileChannel.bytes(position: Long, count: Int): ByteBuffer {
            val buffer = ByteBuffer.allocate(count)
            while (buffer.hasRemaining() && read(buffer, position + buffer.position()) > 0) {
                // read on
            }
            return buffer.flip()
        }

        private fun ByteBuffer.byte(index: Int): Int = get(index).toInt() and 0xff
        private fun ByteBuffer.short(index: Int): Int = getShort(index).toInt() and 0xffff
        private fun ByteBuffer.startsWith(text: String) = hasText(0, text)
        private fun ByteBuffer.hasText(index: Int, text: String) =
            limit() >= index + text.length && text.indices.all { byte(index + it) == text[it].code }
    }
}
