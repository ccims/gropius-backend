package gropius.service.attachment

import gropius.authorization.GropiusAuthorizationContext
import gropius.model.attachment.Attachment
import gropius.model.attachment.AttachmentGraph.ACCESS
import gropius.model.attachment.AttachmentGraph.CONTENT_REMOVED
import gropius.model.attachment.AttachmentGraph.EVER_REFERENCED
import gropius.model.attachment.AttachmentGraph.LOCK
import gropius.model.attachment.AttachmentGraph.REFERENCE
import gropius.model.attachment.AttachmentGraph.RETRY_AT
import gropius.model.attachment.AttachmentGraph.STORING_UNTIL
import gropius.model.attachment.AttachmentGraph.SYNC_LINK
import gropius.model.attachment.AttachmentGraph.SYNC_LINK_ATTACHMENT
import gropius.model.attachment.AttachmentReason
import gropius.model.attachment.AttachmentState
import gropius.model.issue.Issue
import gropius.model.user.GropiusUser
import gropius.model.user.permission.NodePermission
import gropius.repository.attachment.AttachmentRepository
import gropius.repository.user.GropiusUserRepository
import gropius.service.common.NodeService
import io.github.graphglue.authorization.Permission
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.awaitSingleOrNull
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.nio.ByteBuffer
import java.time.Duration
import java.time.OffsetDateTime
import kotlin.time.toKotlinDuration

/**
 * Images in the texts of issues: upload, download, and which issue they belong to.
 *
 * Order of an upload: node `PENDING`, object, node `STORED`. A crash leaves a `PENDING` node or an object without a node,
 * both of which [AttachmentCleanup] removes, but never a `STORED` attachment without content.
 *
 * @param repository used to create and load [Attachment]s
 * @param userRepository used to set the uploader
 * @param database used for all later changes
 * @param blobStore the storage, if one is configured
 * @param properties the limits
 * @param publicUrl address of the frontend, from `GROPIUS_PUBLIC_URL`
 */
@Service
class AttachmentService(
    repository: AttachmentRepository,
    private val userRepository: GropiusUserRepository,
    private val database: AttachmentDatabase,
    blobStore: ObjectProvider<BlobStore>,
    private val properties: AttachmentStorageProperties,
    @Value("\${gropius.public-url:}") publicUrl: String
) : NodeService<Attachment, AttachmentRepository>(repository), AttachmentOperations {

    private val logger = LoggerFactory.getLogger(AttachmentService::class.java)

    private val blobs: BlobStore? = blobStore.ifAvailable

    override val limits: AttachmentLimits? = blobs?.let {
        AttachmentLimits(
            properties.maxImageBytes, ImageFormat.contentTypes, publicUrl.trim().trimEnd('/').ifEmpty { null }
        )
    }

    override suspend fun upload(
        user: GropiusAuthorizationContext, name: String, content: Flow<ByteBuffer>
    ): AttachmentData {
        requireBlobs()
        checkQuota(user.userId, 0)
        return ReceivedFile.receive(content, properties.maxImageBytes) { file ->
            val id = database.transaction {
                // uploads of one user are counted one after the other
                database.lock(GropiusUser::class.simpleName!!, user.userId)
                checkQuota(user.userId, file.size)
                val attachment = newAttachment(name, null).apply {
                    contentType = file.format.contentType
                    size = file.size
                    sha256 = file.sha256
                    width = file.format.width
                    height = file.format.height
                }
                attachment.createdBy().value = userRepository.findById(user.userId).awaitSingle()
                repository.save(attachment).awaitSingle().rawId!!
            }
            try {
                put(id, file)
                finish(id, file)
            } catch (e: Throwable) {
                // nobody knows the id yet
                withContext(NonCancellable) { discard(id) }
                throw e
            }
        }
    }

    /**
     * Metadata of an attachment with content, for requests that do not need the content itself
     *
     * @throws AttachmentException the same as [open]
     */
    suspend fun describe(user: GropiusAuthorizationContext, id: String): AttachmentData {
        requireBlobs()
        val attachment = find(id)
        if (attachment == null || !mayRead(attachment, user)) throw notFound()
        return attachment.toData().also { if (it.state != AttachmentState.STORED) throw noContent(it) }
    }

    override suspend fun open(user: GropiusAuthorizationContext, id: String): AttachmentDownload =
        open(describe(user, id))

    override suspend fun open(id: String): AttachmentDownload {
        requireBlobs()
        return open((find(id) ?: throw notFound()).toData())
    }

    private suspend fun open(data: AttachmentData): AttachmentDownload {
        if (data.state != AttachmentState.STORED) throw noContent(data)
        val blob = requireBlobs().get(key(data.id))
        if (blob == null || blob.size != data.size) {
            // e.g. after a backup of only one of the two was restored
            logger.warn("The content of attachment {} is missing in the storage", data.id)
            throw noContent(data.copy(state = AttachmentState.MISSING, reason = AttachmentReason.NOT_FOUND))
        }
        return AttachmentDownload(data, blob.content)
    }

    /** Runs in the current transaction, so that the caller can add its link in the same one. */
    override suspend fun createPending(name: String, sourceUrl: String?): AttachmentData {
        requireBlobs()
        return repository.save(newAttachment(name, sourceUrl)).awaitSingle().toData()
    }

    /** Must not be called in a transaction that changed the attachment. */
    override suspend fun store(id: String, content: Flow<ByteBuffer>): AttachmentData {
        requireBlobs()
        val existing = find(id) ?: throw notFound()
        if (existing.state == AttachmentState.STORED) {
            // an id never changes its picture; the request is still read, or the client sees a broken connection
            var size = 0L
            content.takeWhile { size += it.remaining(); size <= properties.maxImageBytes }.collect {}
            return existing.toData()
        }
        return ReceivedFile.receive(content, properties.maxImageBytes) { file ->
            val stored = database.transaction { claim(id) }
            if (stored != null) return@receive stored
            try {
                put(id, file)
                finish(id, file)
            } catch (e: Throwable) {
                withContext(NonCancellable) { release(id) }
                throw e
            }
        }
    }

    /**
     * Reserves the object of [id] for one request, so that content and metadata always come from the same one
     *
     * @return the attachment, if it was stored in the meantime
     */
    private suspend fun claim(id: String): AttachmentData? {
        val now = OffsetDateTime.now()
        val attachment = lockAndFind(id)
        if (attachment == null || attachment.state == AttachmentState.REMOVED) throw notFound()
        if (attachment.state == AttachmentState.STORED) return attachment.toData()
        val claimed = database.query(
            """
            MATCH (a:Attachment {id: ${'$'}id}) WHERE a.$STORING_UNTIL IS NULL OR a.$STORING_UNTIL < ${'$'}now
            SET a.$STORING_UNTIL = ${'$'}until RETURN a.id
            """, "id" to id, "now" to now, "until" to now + CLAIM
        )
        if (claimed.isEmpty()) {
            throw AttachmentException(AttachmentError.STORAGE_UNAVAILABLE, "The same attachment is being stored already")
        }
        return null
    }

    private suspend fun release(id: String) = attempt("release attachment $id") {
        database.query("MATCH (a:Attachment {id: ${'$'}id}) REMOVE a.$STORING_UNTIL", "id" to id)
    }

    override suspend fun markMissing(
        id: String, reason: AttachmentReason, retryAt: OffsetDateTime?
    ): AttachmentData = database.transaction {
        val attachment = lockAndFind(id) ?: throw notFound()
        if (attachment.state != AttachmentState.PENDING && attachment.state != AttachmentState.MISSING) {
            return@transaction attachment.toData()
        }
        database.query(
            """
            MATCH (a:Attachment {id: ${'$'}id})
            SET a.state = 'MISSING', a.reason = ${'$'}reason, a.$RETRY_AT = ${'$'}retryAt
            """, "id" to id, "reason" to reason.name, "retryAt" to retryAt
        )
        find(id)!!.toData()
    }

    private suspend fun put(id: String, file: ReceivedFile) {
        withTimeoutOrNull(PUT_TIMEOUT.toKotlinDuration()) {
            requireBlobs().put(key(id), file.format.contentType, file.size.toLong(), file.content)
        } ?: throw storageUnavailable()
    }

    /** The object is there: the attachment becomes `STORED` */
    private suspend fun finish(id: String, file: ReceivedFile): AttachmentData {
        val stored = database.transaction {
            val state = lockAndFind(id)?.state
            if (state == AttachmentState.REMOVED) {
                // the clean-up was faster; it has to delete the new object, too
                database.query("MATCH (a:Attachment {id: ${'$'}id}) SET a.$CONTENT_REMOVED = false", "id" to id)
            }
            if (state != AttachmentState.PENDING && state != AttachmentState.MISSING) return@transaction null
            database.query(
                """
                MATCH (a:Attachment {id: ${'$'}id})
                SET a.state = 'STORED', a.contentType = ${'$'}contentType, a.size = ${'$'}size, a.sha256 = ${'$'}sha256,
                    a.width = ${'$'}width, a.height = ${'$'}height
                REMOVE a.reason, a.$RETRY_AT, a.$STORING_UNTIL
                """,
                "id" to id, "contentType" to file.format.contentType, "size" to file.size, "sha256" to file.sha256,
                "width" to file.format.width, "height" to file.format.height
            )
            find(id)!!.toData()
        }
        if (stored != null) return stored
        if (find(id) == null) attempt("delete object of $id") { blobs?.delete(key(id)) }
        throw notFound()
    }

    /** Removes an upload that failed. What cannot be removed now is removed by the clean-up. */
    private suspend fun discard(id: String) {
        attempt("delete object of $id") {
            withTimeoutOrNull(DISCARD_TIMEOUT.toKotlinDuration()) { blobs?.delete(key(id)) }
        }
        attempt("delete attachment $id") {
            database.query("MATCH (a:Attachment {id: ${'$'}id, state: 'PENDING'}) DETACH DELETE a", "id" to id)
        }
    }

    private suspend fun attempt(what: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            logger.warn("Could not {}: {}", what, e.toString())
        }
    }

    /**
     * Only references which are new in a text since its last write are looked at, because only those come from [writer].
     * All others were decided when they were written, see [REFERENCE].
     */
    override suspend fun bind(issue: Issue, writer: AttachmentWriter) {
        val issueId = issue.rawId!!
        val texts = database.query(
            """
            MATCH (i:Issue {id: ${'$'}issue})-[e:${Issue.BODY}|${Issue.ISSUE_COMMENT}]->(t)
            WITH t, CASE WHEN type(e) = '${Issue.BODY}' THEN i.bodyBody WHEN t.isCommentDeleted THEN '' ELSE t.body END AS text
            WHERE text CONTAINS ${'$'}scheme OR EXISTS { (t)-[:$REFERENCE]->() }
            OPTIONAL MATCH (t)-[:$REFERENCE]->(a:Attachment)
            RETURN t.id AS id, text, t.bodyProvenanceKind IS NOT NULL AS imported, collect(a.id) AS known
            """, "issue" to issueId, "scheme" to AttachmentReference.SCHEME
        )
        for (text in texts) {
            val textId = text["id"] as String
            val ids = AttachmentText.ids(text["text"] as String? ?: "")
            val known = (text["known"] as List<*>).filterIsInstance<String>().toSet()
            val removed = known - ids
            if (removed.isNotEmpty()) {
                database.query(
                    "MATCH (:Comment {id: ${'$'}text})-[r:$REFERENCE]->(a:Attachment) WHERE a.id IN ${'$'}ids DELETE r",
                    "text" to textId, "ids" to removed.toList()
                )
            }
            val added = ids - known
            // the current version of the text comes from a tracker, so its references are not from this user
            if (added.isEmpty() || writer is AttachmentWriter.User && text["imported"] == true) continue
            bind(issueId, textId, added, writer)
        }
    }

    private suspend fun bind(issueId: String, textId: String, added: Set<String>, writer: AttachmentWriter) {
        val (allowed, refused) = usable(issueId, added).partition { (id, usableBySync) ->
            when (writer) {
                is AttachmentWriter.User -> find(id)?.let { mayRead(it, writer.context) } ?: false
                is AttachmentWriter.Sync -> writer.imsProjectId in usableBySync.projects || usableBySync.bound
            }
        }
        if (refused.isNotEmpty()) {
            database.query(
                """
                MATCH (t:Comment {id: ${'$'}text}) MATCH (a:Attachment) WHERE a.id IN ${'$'}ids
                MERGE (t)-[r:$REFERENCE]->(a) SET r.allowed = false
                """, "text" to textId, "ids" to refused.map { it.first }
            )
        }
        if (allowed.isEmpty()) return
        // the same order as in the clean-up: issue, then attachment
        database.lock("Issue", issueId)
        database.query(
            """
            MATCH (i:Issue {id: ${'$'}issue}), (t:Comment {id: ${'$'}text})
            UNWIND ${'$'}ids AS id
            MATCH (a:Attachment {id: id})
            SET a.$LOCK = true REMOVE a.$LOCK
            WITH i, t, a, a.state = 'REMOVED' AND $CAN_BE_FETCHED_AGAIN AS fetchAgain
            SET a.$EVER_REFERENCED = true, a.state = CASE WHEN fetchAgain THEN 'PENDING' ELSE a.state END
            REMOVE a.unreferencedSince
            MERGE (i)-[b:${Issue.ATTACHMENT}]->(a) REMOVE b.unreferencedSince
            MERGE (a)-[access:$ACCESS]->(i) SET access.${NodePermission.READ} = true
            MERGE (t)-[r:$REFERENCE]->(a) SET r.allowed = true
            """, "issue" to issueId, "text" to textId, "ids" to allowed.map { it.first }.sorted()
        )
    }

    /**
     * What the sync may use an attachment for: the projects whose tracker has the file, and whether it belongs to the
     * issue already. A link without the file is not enough: the text on the tracker then has a link to Gropius, whose id
     * can be read there by people who may not see the image.
     */
    private class SyncUse(val projects: List<Any?>, val bound: Boolean)

    /** Those of [ids] that exist, without the removed ones that are about to be deleted */
    private suspend fun usable(issueId: String, ids: Set<String>): List<Pair<String, SyncUse>> = database.query(
        """
        MATCH (a:Attachment) WHERE a.id IN ${'$'}ids AND (a.state <> 'REMOVED' OR $CAN_BE_FETCHED_AGAIN)
        RETURN a.id AS id, EXISTS { (:Issue {id: ${'$'}issue})-[:${Issue.ATTACHMENT}]->(a) } AS bound,
            COLLECT {
                MATCH (l:$SYNC_LINK {state: 'ACTIVE'})-[:$SYNC_LINK_ATTACHMENT]->(a) RETURN l.projectId
            } AS projects
        """, "ids" to ids.toList(), "issue" to issueId
    ).map { it["id"] as String to SyncUse(it["projects"] as List<*>, it["bound"] as Boolean) }

    private suspend fun mayRead(attachment: Attachment, user: GropiusAuthorizationContext): Boolean =
        evaluatePermission(attachment, Permission(NodePermission.READ, user))

    private suspend fun find(id: String): Attachment? =
        if (AttachmentReference.isId(id)) repository.findById(id).awaitSingleOrNull() else null

    private suspend fun lockAndFind(id: String): Attachment? =
        if (database.lock("Attachment", id)) find(id) else null

    /** At most [MAX_UPLOADS] files and [MAX_UPLOAD_BYTES] per user and hour */
    private suspend fun checkQuota(userId: String, size: Int) {
        val now = OffsetDateTime.now()
        val used = database.query(
            """
            MATCH (:GropiusUser {id: ${'$'}user})<-[:${Attachment.UPLOADED_BY}]-(a:Attachment) WHERE a.createdAt > ${'$'}since
            RETURN count(a) AS files, coalesce(sum(a.size), 0) AS bytes, toString(min(a.createdAt)) AS oldest
            """, "user" to userId, "since" to now - QUOTA_PERIOD
        ).single()
        val maxBytes = maxOf(MAX_UPLOAD_BYTES, properties.maxImageBytes)
        if (used["files"] as Long >= MAX_UPLOADS || used["bytes"] as Long + size > maxBytes) {
            val free = OffsetDateTime.parse(used["oldest"] as String) + QUOTA_PERIOD
            throw AttachmentException(
                AttachmentError.TOO_MANY_UPLOADS, "Too many images were uploaded within an hour, try again later",
                AttachmentProblem(retryAfter = maxOf(Duration.between(now, free), Duration.ofSeconds(1)))
            )
        }
    }

    private fun newAttachment(name: String, sourceUrl: String?) = Attachment(
        createdAt = OffsetDateTime.now(),
        name = cleanName(name),
        state = AttachmentState.PENDING,
        reason = null,
        // shown as a link
        sourceUrl = sourceUrl?.takeIf { SOURCE_URL.matches(it) },
        contentType = null, size = null, sha256 = null, width = null, height = null, unreferencedSince = null
    )

    private fun requireBlobs(): BlobStore = blobs ?: throw storageUnavailable()

    companion object {
        const val MAX_UPLOADS = 100L
        const val MAX_UPLOAD_BYTES = 200L * 1024 * 1024
        private val QUOTA_PERIOD = Duration.ofHours(1)

        /** Shorter than [CLAIM], so that nobody writes an object after the claim ended */
        private val PUT_TIMEOUT = Duration.ofMinutes(2)
        private val CLAIM = Duration.ofMinutes(3)
        private val DISCARD_TIMEOUT = Duration.ofSeconds(10)

        private val SOURCE_URL = Regex("https?://\\S+", RegexOption.IGNORE_CASE)

        /** Condition on `a`: a tracker still has the content, so a removed attachment can come back */
        private const val CAN_BE_FETCHED_AGAIN =
            "EXISTS { MATCH (l:$SYNC_LINK)-[:$SYNC_LINK_ATTACHMENT]->(a) WHERE NOT coalesce(l.owned, false) }"

        /** All objects of attachments start with this */
        const val KEY_PREFIX = "attachments/"

        fun key(id: String) = KEY_PREFIX + id

        /** The last part of a path, without control and formatting characters */
        fun cleanName(name: String): String = name.substringAfterLast('/').substringAfterLast('\\')
            .filterNot { it.isISOControl() || it.category == CharCategory.FORMAT || it.isSurrogate() }
            .trim().take(200).ifEmpty { "image" }

        private fun notFound() = AttachmentException(AttachmentError.NOT_FOUND, "There is no such attachment")

        private fun noContent(data: AttachmentData) =
            AttachmentException(AttachmentError.NO_CONTENT, "The attachment has no content", AttachmentProblem(data))
    }
}

private fun Attachment.toData() = AttachmentData(
    rawId!!, name, state, reason, contentType, size?.toLong(), sha256, width, height, sourceUrl
)
