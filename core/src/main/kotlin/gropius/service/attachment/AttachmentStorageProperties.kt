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
 */
@ConfigurationProperties("gropius.storage")
class AttachmentStorageProperties(
    val type: StorageType = StorageType.NONE,
    val s3: S3 = S3(),
    val directory: String? = null,
    val maxImageBytes: Long = 10L * 1024 * 1024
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
