package gropius.service.attachment

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.nio.file.Path

/**
 * Creates the [BlobStore] defined by [AttachmentStorageProperties]
 */
@Configuration
class AttachmentStorageConfiguration {

    /**
     * @return the storage, `null` (no bean) if none is configured
     */
    @Bean
    fun blobStore(properties: AttachmentStorageProperties): BlobStore? = when (properties.type) {
        AttachmentStorageProperties.StorageType.NONE -> null
        AttachmentStorageProperties.StorageType.S3 -> S3BlobStore(properties.s3)
        AttachmentStorageProperties.StorageType.DIRECTORY -> DirectoryBlobStore(Path.of(properties.directory!!))
    }
}
