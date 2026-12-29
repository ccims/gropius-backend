package gropius.service.attachment

import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ImageFormatTest {

    @TempDir
    lateinit var directory: Path

    private fun format(bytes: ByteArray): ImageFormat? =
        FileChannel.open(Files.write(directory.resolve("file"), bytes)).use(ImageFormat::of)

    private fun hex(text: String) = text.replace(" ", "").hexToByteArray()

    @Test
    fun `all kinds of webp`() {
        // files of one pixel as browsers accept them
        val lossy = Base64.getDecoder().decode("UklGRiIAAABXRUJQVlA4IBYAAAAwAQCdASoBAAEADsD+JaQAA3AAAAAA")
        val lossless = Base64.getDecoder().decode("UklGRhoAAABXRUJQVlA4TA0AAAAvAAAAEAcQERGIiP4HAA==")
        assertEquals(ImageFormat(ImageFormat.WEBP, 1, 1), format(lossy))
        assertEquals(ImageFormat(ImageFormat.WEBP, 1, 1), format(lossless))
        val extended = "RIFF".toByteArray() + hex("16000000") + "WEBPVP8X".toByteArray() + hex("0a000000 10000000 8f0100 2b0101")
        assertEquals(ImageFormat(ImageFormat.WEBP, 400, 65_836), format(extended))
        assertNull(format(extended.copyOf().also { it[15] = 'Y'.code.toByte() }))
    }

    @Test
    fun `the size of a jpeg is found behind large metadata`() {
        val file = ByteArrayOutputStream()
        file.write(hex("ffd8"))
        repeat(3) { file.write(hex("ffe1 ffff")); file.write(ByteArray(65_533) { 0x7f }) }
        file.write(hex("ff ff ffc4 0003 00")) // fill bytes, a Huffman table
        val head = file.toByteArray()
        assertEquals(ImageFormat(ImageFormat.JPEG, 640, 480), format(head + hex("ffc2 000b 08 01e0 0280 01 01 11 00")))
        assertNull(format(head + hex("ffda 0008 00 00 00 00 00 00 00 00")))
        assertNull(format(head))
        assertNull(format(hex("ffd8") + ByteArray(1_000_000) { -1 }))
    }

    @Test
    fun `random and cut off files never fail otherwise`() {
        val heads = listOf("89504e470d0a1a0a0000000d49484452", "474946383961", "524946460000000057454250565038", "ffd8ff").map(::hex)
        repeat(3_000) {
            val bytes = Random(it).nextBytes(Random(it).nextInt(60))
            format(heads[it % heads.size] + bytes)
        }
    }

    @Test
    fun `names are shown safely`() {
        val names = mapOf(
            "a.png" to "a.png", "C:\\x\\a b.png" to "a b.png", "../../etc/passwd" to "passwd", "" to "image", "/" to "image",
            "a\r\nSet-Cookie: x.png" to "aSet-Cookie: x.png", "gnp\u202e.exe" to "gnp.exe", "Übersicht.png" to "Übersicht.png",
            "x".repeat(300) to "x".repeat(200)
        )
        for ((name, expected) in names) assertEquals(expected, AttachmentService.cleanName(name))
    }

    @Test
    fun `a configuration that cannot work is refused at the start`() {
        val s3 = AttachmentStorageProperties.StorageType.S3
        assertFailsWith<IllegalArgumentException> { AttachmentStorageProperties(s3) }
        assertFailsWith<IllegalArgumentException> { AttachmentStorageProperties(AttachmentStorageProperties.StorageType.DIRECTORY, directory = " ") }
        assertFailsWith<IllegalArgumentException> { AttachmentStorageProperties(maxImageBytes = 0) }
        val properties = AttachmentStorageProperties(s3, AttachmentStorageProperties.S3(accessKey = "key", secretKey = "very-secret"))
        assertEquals(false, "very-secret" in "$properties ${properties.s3}")
    }
}
