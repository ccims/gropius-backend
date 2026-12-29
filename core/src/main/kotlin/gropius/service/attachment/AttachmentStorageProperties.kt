package gropius.service.attachment

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * Where the content of attachments is stored. Read from `GROPIUS_STORAGE_*`.
 * Deliberately no data class: `toString` must not contain the secret key.
 *
 * @param type the kind of storage, [StorageType.NONE] switches uploads off
 * @param s3 used for [StorageType.S3]
 * @param directory used for [StorageType.DIRECTORY]; several backend instances have to share it
 * @param maxImageBytes largest image in bytes. The nginx of the frontend allows 12 MB per upload: whoever raises this limit has
 *   to raise `client_max_body_size` there, too
 * @param maxImportBytesPerDay how much the tracker of one IMSProject may bring in within 24 hours, 0 = no limit. Without it,
 *   everybody who can write there could fill the disk.
 * @param maxTotalBytes how much may be stored at all, 0 = no limit
 * @param confirm a code from the log, see [AttachmentObjects]
 */
@ConfigurationProperties("gropius.storage")
class AttachmentStorageProperties(
    val type: StorageType = StorageType.NONE,
    val s3: S3 = S3(),
    val directory: String? = null,
    val maxImageBytes: Long = 10L * 1024 * 1024,
    val maxImportBytesPerDay: Long = 1024L * 1024 * 1024,
    val maxTotalBytes: Long = 0,
    val confirm: String? = null
) {

    enum class StorageType { NONE, S3, DIRECTORY }

    /**
     * An S3 bucket. It is created if it does not exist, and has to stay private.
     *
     * @param endpoint address of the server, blank = AWS
     */
    class S3(
        val endpoint: String? = null,
        val region: String = "us-east-1",
        val bucket: String = "gropius",
        val accessKey: String = "",
        val secretKey: String = ""
    )

    init {
        // sizes are Int in GraphQL
        require(maxImageBytes in 1..Int.MAX_VALUE) { "gropius.storage.max-image-bytes must be between 1 and ${Int.MAX_VALUE}" }
        require(maxImportBytesPerDay >= 0 && maxTotalBytes >= 0) {
            "gropius.storage.max-import-bytes-per-day and gropius.storage.max-total-bytes must not be negative"
        }
        when (type) {
            StorageType.S3 -> require(s3.accessKey.isNotBlank() && s3.secretKey.isNotBlank() && s3.bucket.isNotBlank()) {
                "gropius.storage.type=s3 needs s3.bucket, s3.access-key and s3.secret-key"
            }

            StorageType.DIRECTORY -> require(!directory.isNullOrBlank()) {
                "gropius.storage.type=directory needs gropius.storage.directory"
            }

            StorageType.NONE -> {}
        }
    }
}
