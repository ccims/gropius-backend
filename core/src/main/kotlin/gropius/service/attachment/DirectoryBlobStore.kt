package gropius.service.attachment

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.io.path.createParentDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.relativeTo
import kotlin.io.path.writeText
import kotlin.streams.asSequence

/**
 * [BlobStore] in a directory, for tests, the lab and small installations. The key is the relative path of the file.
 * Files are written to `.tmp` first and then moved, so readers never see a part. The token of a file is in a file with the
 * same path below `.token`, written before it.
 *
 * @param root the directory, created if necessary
 */
class DirectoryBlobStore(private val root: Path) : BlobStore {

    private val temporary = root.resolve(".tmp")
    private val tokens = root.resolve(".token")

    override suspend fun put(
        key: String, contentType: String, size: Long, content: Flow<ByteBuffer>, token: String?
    ) = io(key) { target ->
        Files.createDirectories(temporary)
        Files.createDirectories(target.parent)
        val file = temporary.resolve(UUID.randomUUID().toString())
        try {
            FileChannel.open(file, CREATE_NEW, WRITE).use { channel ->
                content.exactly(size).collect { while (it.hasRemaining()) channel.write(it) }
                channel.force(true)
            }
            val tokenFile = tokens.resolve(key)
            if (token == null) tokenFile.deleteIfExists() else tokenFile.createParentDirectories().writeText(token)
            Files.move(file, target, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            file.deleteIfExists()
        }
        Unit
    }

    override suspend fun get(key: String): Blob? = io(key) { path ->
        val size = try {
            Files.size(path)
        } catch (_: NoSuchFileException) {
            return@io null
        }
        val token = try {
            tokens.resolve(key).readText()
        } catch (_: NoSuchFileException) {
            null
        }
        Blob(size, token, path.readFlow().catch { throw storageUnavailable(it) })
    }

    override suspend fun delete(key: String): Unit = io(key) {
        it.deleteIfExists()
        tokens.resolve(key).deleteIfExists()
    }

    override fun list(prefix: String): Flow<BlobEntry> = flow {
        if (!Files.isDirectory(root)) return@flow
        removeStaleTemporaryFiles()
        Files.walk(root).use { paths ->
            for (path in paths.asSequence()) {
                if (path.startsWith(temporary) || path.startsWith(tokens) || !Files.isRegularFile(path)) continue
                val key = path.relativeTo(root).joinToString("/") { it.name }
                if (!key.startsWith(prefix)) continue
                try {
                    emit(BlobEntry(key, Files.size(path), Files.getLastModifiedTime(path).toInstant()))
                } catch (_: NoSuchFileException) {
                    // deleted in the meantime
                }
            }
        }
    }.flowOn(Dispatchers.IO).catch { throw storageUnavailable(it) }

    /** Files left behind by a crash */
    private fun removeStaleTemporaryFiles() {
        if (!Files.isDirectory(temporary)) return
        val limit = Instant.now() - Duration.ofDays(1)
        Files.list(temporary).use { files ->
            files.filter { Files.getLastModifiedTime(it).toInstant() < limit }.forEach { it.deleteIfExists() }
        }
    }

    /** Runs [block] with the path of the file */
    private suspend fun <T> io(key: String, block: suspend (Path) -> T): T {
        requireBlobKey(key)
        return withContext(Dispatchers.IO) { storage { block(root.resolve(key)) } }
    }
}

/** The bytes of a file in parts of 64 KiB, each in its own buffer. The file is opened when the flow is collected. */
internal fun Path.readFlow(): Flow<ByteBuffer> = flow {
    FileChannel.open(this@readFlow, READ).use { channel ->
        while (true) {
            val buffer = ByteBuffer.allocate(64 * 1024)
            if (channel.read(buffer) < 0) break
            emit(buffer.flip())
        }
    }
}.flowOn(Dispatchers.IO)
