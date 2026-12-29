package gropius.service.attachment

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.future.await
import kotlinx.coroutines.reactive.asFlow
import kotlinx.coroutines.reactive.asPublisher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.reactivestreams.Publisher
import org.reactivestreams.Subscriber
import org.reactivestreams.Subscription
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.core.async.AsyncRequestBody
import software.amazon.awssdk.core.async.AsyncResponseTransformer
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation
import software.amazon.awssdk.http.nio.netty.NettyNioAsyncHttpClient
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3AsyncClient
import software.amazon.awssdk.services.s3.model.BucketAlreadyExistsException
import software.amazon.awssdk.services.s3.model.BucketAlreadyOwnedByYouException
import software.amazon.awssdk.services.s3.model.GetObjectRequest
import software.amazon.awssdk.services.s3.model.GetObjectResponse
import software.amazon.awssdk.services.s3.model.S3Exception
import java.io.IOException
import java.net.URI
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.CompletionException

/**
 * [BlobStore] in one private S3 bucket. Uses only `PutObject`, `HeadObject`, `GetObject`, `DeleteObject`, `ListObjectsV2`
 * and `CreateBucket`, and checksums only where S3 requires them, so that every S3 product can be used.
 *
 * @param properties the server, the bucket and the keys
 */
class S3BlobStore(private val properties: AttachmentStorageProperties.S3) : BlobStore, AutoCloseable {

    private val bucket = properties.bucket

    private val client: S3AsyncClient = S3AsyncClient.builder()
        .region(Region.of(properties.region))
        .credentialsProvider(
            StaticCredentialsProvider.create(AwsBasicCredentials.create(properties.accessKey, properties.secretKey))
        )
        .forcePathStyle(true)
        // newer SDK versions add checksum trailers by default, which not every S3 product accepts
        .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
        .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
        .httpClientBuilder(
            NettyNioAsyncHttpClient.builder()
                // each transfer that is running holds one; whoever gets none within the timeout sees an error
                .maxConcurrency(MAX_CONNECTIONS)
                .connectionAcquisitionTimeout(Duration.ofSeconds(10))
                .connectionTimeout(Duration.ofSeconds(5))
                .readTimeout(Duration.ofSeconds(30))
                .writeTimeout(Duration.ofSeconds(30))
        )
        .apply { properties.endpoint?.takeIf { it.isNotBlank() }?.let { endpointOverride(URI.create(it)) } }
        .build()

    /** The bucket was seen by this instance */
    @Volatile
    private var bucketExists = false
    private val creation = Mutex()

    override suspend fun put(key: String, contentType: String, size: Long, content: Flow<ByteBuffer>, token: String?) {
        requireBlobKey(key)
        storage {
            ensureBucket()
            try {
                client.putObject(
                    {
                        it.bucket(bucket).key(key).contentType(contentType).contentLength(size)
                        if (token != null) it.metadata(mapOf(TOKEN to token))
                    },
                    AsyncRequestBody.fromPublisher(content.exactly(size).asPublisher())
                ).await()
            } catch (e: S3Exception) {
                if (e.isMissing("NoSuchBucket")) bucketExists = false
                throw e
            }
        }
    }

    override suspend fun get(key: String): Blob? {
        requireBlobKey(key)
        val head = storage {
            try {
                client.headObject { it.bucket(bucket).key(key) }.await()
            } catch (e: S3Exception) {
                // without a body there is no error code
                if (e.statusCode() == 404) return null
                throw e
            }
        }
        val size = head.contentLength()
        // names of metadata are case-insensitive, and some products change them
        val token = head.metadata().entries.firstOrNull { it.key.equals(TOKEN, ignoreCase = true) }?.value
        return Blob(size, token, content(key, size).catch { throw if (it is AttachmentException) it else storageUnavailable(it) })
    }

    /** Requested when it is collected: content that nobody reads must not hold a connection */
    private fun content(key: String, size: Long): Flow<ByteBuffer> = flow {
        val request = GetObjectRequest.builder().bucket(bucket).key(key).build()
        val future = client.getObject(request, AsyncResponseTransformer.toPublisher<GetObjectResponse>())
        val response = try {
            future.await()
        } catch (e: CancellationException) {
            future.whenComplete { late, _ -> late?.let(::discard) }
            throw e
        }
        if (response.response().contentLength() != size) {
            discard(response)
            throw IOException("The size of the object has changed")
        }
        emitAll(response.asFlow())
    }

    /** A body that is not read has to be cancelled, or its connection stays in use */
    private fun discard(body: Publisher<ByteBuffer>) = body.subscribe(object : Subscriber<ByteBuffer> {
        override fun onSubscribe(subscription: Subscription) = subscription.cancel()
        override fun onNext(part: ByteBuffer) = Unit
        override fun onError(e: Throwable) = Unit
        override fun onComplete() = Unit
    })

    override suspend fun delete(key: String) {
        requireBlobKey(key)
        storage {
            try {
                client.deleteObject { it.bucket(bucket).key(key) }.await()
            } catch (e: S3Exception) {
                if (!e.isMissing("NoSuchKey", "NoSuchBucket")) throw e
            }
        }
    }

    override fun list(prefix: String): Flow<BlobEntry> = flow {
        val objects = client.listObjectsV2Paginator { it.bucket(bucket).prefix(prefix) }.contents().asFlow()
        emitAll(objects.map { BlobEntry(it.key(), it.size(), it.lastModified()) })
    }.catch { e ->
        // the paginator wraps errors
        val cause = (e as? CompletionException)?.cause ?: e
        if (cause !is S3Exception || !cause.isMissing("NoSuchBucket")) throw storageUnavailable(cause)
    }

    /**
     * Creates the bucket on the first use, so that the backend can start before the storage. One at a time: while a bucket
     * is being created, RustFS answers other requests for it with "access denied".
     */
    private suspend fun ensureBucket() = if (bucketExists) Unit else creation.withLock {
        if (bucketExists) return
        try {
            client.listObjectsV2 { it.bucket(bucket).maxKeys(1) }.await()
        } catch (e: S3Exception) {
            if (!e.isMissing("NoSuchBucket")) throw e
            try {
                client.createBucket { it.bucket(bucket) }.await()
            } catch (_: BucketAlreadyOwnedByYouException) {
                // created by another instance
            } catch (_: BucketAlreadyExistsException) {
                // the same, as some products say it
            }
        }
        bucketExists = true
    }

    private fun S3Exception.isMissing(vararg codes: String): Boolean =
        statusCode() == 404 && awsErrorDetails()?.errorCode() in codes

    override fun close() = client.close()

    private companion object {
        const val MAX_CONNECTIONS = 128

        /** Name of the metadata, sent as `x-amz-meta-gropius-token` */
        const val TOKEN = "gropius-token"
    }
}
