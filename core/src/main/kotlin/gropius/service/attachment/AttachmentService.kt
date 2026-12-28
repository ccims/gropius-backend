package gropius.service.attachment

import gropius.authorization.GropiusAuthorizationContext
import gropius.model.attachment.Attachment
import gropius.model.attachment.AttachmentGraph.ACCESS
import gropius.model.attachment.AttachmentGraph.CLEANUP
import gropius.model.attachment.AttachmentGraph.CONTENT_REMOVED
import gropius.model.attachment.AttachmentGraph.DISCARDED
import gropius.model.attachment.AttachmentGraph.EVER_REFERENCED
import gropius.model.attachment.AttachmentGraph.LOCK
import gropius.model.attachment.AttachmentGraph.REFERENCE
import gropius.model.attachment.AttachmentGraph.REMOVED_AT
import gropius.model.attachment.AttachmentGraph.REMOVED_BY
import gropius.model.attachment.AttachmentGraph.RESERVED_SIZE
import gropius.model.attachment.AttachmentGraph.RETRY_AT
import gropius.model.attachment.AttachmentGraph.STORED_AT
import gropius.model.attachment.AttachmentGraph.STORING_UNTIL
import gropius.model.attachment.AttachmentGraph.SYNC_LINK
import gropius.model.attachment.AttachmentGraph.SYNC_LINK_ATTACHMENT
import gropius.model.attachment.AttachmentReason
import gropius.model.attachment.AttachmentRemoval
import gropius.model.attachment.AttachmentState
import gropius.model.issue.Issue
import gropius.model.user.GropiusUser
import gropius.model.user.permission.NodePermission
import gropius.model.user.permission.TrackablePermission
import gropius.repository.attachment.AttachmentRepository
import gropius.repository.issue.IssueRepository
import gropius.repository.user.GropiusUserRepository
import gropius.service.common.NodeService
import io.github.graphglue.authorization.Permission
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.awaitSingleOrNull
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.io.IOException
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
 * @param issueRepository used to check permissions on the issues of an attachment
 * @param database used for all later changes
 * @param objects used to get the token that is stored with the content
 * @param blobStore the storage, if one is configured
 * @param properties the limits
 * @param publicUrl address of the frontend, from `GROPIUS_PUBLIC_URL`
 */
@Service
class AttachmentService(
    repository: AttachmentRepository,
    private val userRepository: GropiusUserRepository,
    private val issueRepository: IssueRepository,
    private val database: AttachmentDatabase,
    private val objects: AttachmentObjects,
    blobStore: ObjectProvider<BlobStore>,
    private val properties: AttachmentStorageProperties,
    @Value("\${gropius.public-url:}") publicUrl: String
) : NodeService<Attachment, AttachmentRepository>(repository), AttachmentOperations {

    private val logger = LoggerFactory.getLogger(AttachmentService::class.java)

    private val blobs: BlobStore? = blobStore.ifAvailable

    private val uploads = ParallelLimit(MAX_PARALLEL_UPLOADS)
    private val attempts = AttemptLimit(MAX_ATTEMPTS, QUOTA_PERIOD)
    private val downloads = ParallelLimit(MAX_PARALLEL_DOWNLOADS)

    override val limits: AttachmentLimits? = blobs?.let {
        AttachmentLimits(
            properties.maxImageBytes, ImageFormat.contentTypes, publicUrl.trim().trimEnd('/').ifEmpty { null }
        )
    }

    /**
     * Runs a request to upload something, from before its body is read: each user has only a few at the same time and
     * [MAX_ATTEMPTS] per hour, because one that fails costs as much as one that succeeds. Counted per instance.
     */
    suspend fun <T : Any> limitUploads(user: GropiusAuthorizationContext, block: suspend () -> T): T {
        attempts.attempt(user.userId)?.let { throw tooManyUploads("Too many uploads were tried within an hour, try again later", it) }
        return uploads.run(user.userId, MAX_WAIT, block)
            ?: throw tooManyUploads("Too many uploads are running at the same time, try again later", MAX_WAIT)
    }

    override suspend fun upload(
        user: GropiusAuthorizationContext, name: String, content: Flow<ByteBuffer>
    ): AttachmentData {
        requireBlobs()
        checkQuota(user.userId, 0)
        database.prepare()
        return ReceivedFile.receive(content, properties.maxImageBytes) { file ->
            val id = database.transaction {
                // uploads of one user are counted one after the other
                database.lock(GropiusUser::class.simpleName!!, user.userId)
                checkQuota(user.userId, file.size)
                if (properties.maxTotalBytes > 0 && !fitsInTotal(null, file.size, OffsetDateTime.now())) {
                    throw AttachmentException(AttachmentError.QUOTA, "The storage for images is full")
                }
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
        return withContent(attachment)
    }

    override suspend fun open(user: GropiusAuthorizationContext, id: String): AttachmentDownload =
        open(describe(user, id)).let { file ->
            AttachmentDownload(file.data, flow {
                downloads.run(user.userId, MAX_STALL) { emitAll(file.content) }
                    // the answer has begun already, so this only ends the connection
                    ?: throw IOException("Too many downloads of one user at the same time")
            })
        }

    override suspend fun open(id: String): AttachmentDownload {
        requireBlobs()
        return open(withContent(find(id) ?: throw notFound()))
    }

    /** The data of an attachment whose content should be there */
    private suspend fun withContent(attachment: Attachment): AttachmentData {
        if (attachment.state == AttachmentState.STORED) return attachment.toData()
        return recover(attachment) ?: throw noContent(attachment.toData())
    }

    /** The object was lost, but is there again, e.g. because the right backup was restored now */
    private suspend fun recover(attachment: Attachment): AttachmentData? {
        val id = attachment.rawId!!
        if (attachment.state != AttachmentState.MISSING || attachment.sha256 == null || !hasObject(attachment)) return null
        return database.transaction {
            lockAndFind(id)
            database.query(
                "MATCH (a:Attachment {id: ${'$'}id, state: 'MISSING'}) SET a.state = 'STORED' REMOVE a.reason, a.$RETRY_AT", "id" to id
            )
            find(id)?.toData()?.takeIf { it.state == AttachmentState.STORED }
        }
    }

    /** An object is only ever written with the content its attachment has, so the size is enough */
    private suspend fun hasObject(attachment: Attachment): Boolean =
        requireBlobs().get(key(attachment.rawId!!))?.size == attachment.size?.toLong()

    /** The object of a `STORED` attachment is not there: if a tracker has the file, it is wanted again */
    private suspend fun markLost(id: String): AttachmentData? {
        logger.warn("The content of attachment {} is missing in the storage", id)
        return database.transaction {
            lockAndFind(id)
            database.query(
                """
                MATCH (a:Attachment {id: ${'$'}id, state: 'STORED'}) WHERE $CAN_BE_FETCHED_AGAIN
                SET a.state = 'MISSING', a.reason = 'UNAVAILABLE', a.$RETRY_AT = ${'$'}now
                """, "id" to id, "now" to OffsetDateTime.now()
            )
            // or somebody has just removed it
            find(id)?.toData()?.takeIf { it.state != AttachmentState.STORED }
        }
    }

    private suspend fun open(data: AttachmentData): AttachmentDownload {
        val blob = requireBlobs().get(key(data.id))
        if (blob == null || blob.size != data.size) {
            // e.g. after a backup of only one of the two was restored
            throw noContent(markLost(data.id) ?: data.copy(state = AttachmentState.MISSING, reason = AttachmentReason.NOT_FOUND))
        }
        return AttachmentDownload(data, blob.content.endIfStalled(MAX_STALL))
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
        if (existing.state == AttachmentState.STORED && (hasObject(existing) || markLost(id) == null)) {
            // an id never changes its picture; the request is still read, or the client sees a broken connection
            var size = 0L
            content.takeWhile { size += it.remaining(); size <= properties.maxImageBytes }.collect {}
            return existing.toData()
        }
        database.prepare()
        // not worth reading if there is no room at all
        database.transaction { if (lockAndFind(id) == null) null else overLimit(id, 1) }?.let { throw it }
        return ReceivedFile.receive(content, properties.maxImageBytes) { file ->
            val claim = database.transaction { claim(id, file) }
            if (claim.refused != null) throw claim.refused
            if (claim.stored != null) return@receive claim.stored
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
     * @param stored the attachment, if it was stored in the meantime
     * @param refused a limit was reached, which is noted at the attachment, so that the transaction must not fail
     */
    private class Claim(val stored: AttachmentData? = null, val refused: AttachmentException? = null)

    /** Reserves the object of [id] for one request, so that content and metadata always come from the same one */
    private suspend fun claim(id: String, file: ReceivedFile): Claim {
        val now = OffsetDateTime.now()
        val attachment = lockAndFind(id)
        if (attachment == null || attachment.state == AttachmentState.REMOVED) throw notFound()
        if (attachment.state == AttachmentState.STORED) return Claim(stored = attachment.toData())
        if (attachment.sha256 != null && attachment.sha256 != file.sha256) {
            throw AttachmentException(AttachmentError.NOT_FOUND, "The attachment had other content before, which never changes")
        }
        overLimit(id, file.size)?.let { return Claim(refused = it) }
        val claimed = database.query(
            """
            MATCH (a:Attachment {id: ${'$'}id}) WHERE a.$STORING_UNTIL IS NULL OR a.$STORING_UNTIL < ${'$'}now
            SET a.$STORING_UNTIL = ${'$'}until, a.$RESERVED_SIZE = ${'$'}size RETURN a.id
            """, "id" to id, "now" to now, "until" to now + CLAIM, "size" to file.size
        )
        if (claimed.isEmpty()) {
            throw AttachmentException(AttachmentError.STORAGE_UNAVAILABLE, "The same attachment is being stored already")
        }
        return Claim()
    }

    private suspend fun release(id: String) = attempt("release attachment $id") {
        database.query("MATCH (a:Attachment {id: ${'$'}id}) REMOVE a.$STORING_UNTIL, a.$RESERVED_SIZE", "id" to id)
    }

    override suspend fun markMissing(
        id: String, reason: AttachmentReason, retryAt: OffsetDateTime?
    ): AttachmentData = database.transaction {
        val attachment = lockAndFind(id) ?: throw notFound()
        if (attachment.state != AttachmentState.PENDING && attachment.state != AttachmentState.MISSING) {
            return@transaction attachment.toData()
        }
        // a transfer that was refused because of a limit looks temporary to the sync, but its next attempt is set already
        if (reason == AttachmentReason.UNAVAILABLE && database.query(
                """
                MATCH (a:Attachment {id: ${'$'}id, state: 'MISSING', reason: 'QUOTA'})
                WHERE a.$RETRY_AT IS NULL OR a.$RETRY_AT > ${'$'}now RETURN a.id
                """, "id" to id, "now" to OffsetDateTime.now()
            ).isNotEmpty()
        ) {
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
            // after the attachment was saved, see uploadToken
            requireBlobs().put(key(id), file.format.contentType, file.size.toLong(), file.content, objects.uploadToken())
        } ?: throw storageUnavailable()
    }

    /** The object is there: the attachment becomes `STORED` */
    private suspend fun finish(id: String, file: ReceivedFile): AttachmentData {
        val stored = database.transaction {
            val attachment = lockAndFind(id)
            val state = attachment?.state
            // found again by a reader in the meantime
            if (state == AttachmentState.STORED && attachment.sha256 == file.sha256) return@transaction attachment.toData()
            if (state == AttachmentState.REMOVED) {
                // removed in the meantime; the new object has to be deleted, too
                database.query(
                    "MATCH (a:Attachment {id: ${'$'}id}) SET a.$CONTENT_REMOVED = false REMOVE a.$STORING_UNTIL, a.$RESERVED_SIZE",
                    "id" to id
                )
            }
            if (state != AttachmentState.PENDING && state != AttachmentState.MISSING) return@transaction null
            database.query(
                """
                MATCH (a:Attachment {id: ${'$'}id})
                SET a.state = 'STORED', a.contentType = ${'$'}contentType, a.size = ${'$'}size, a.sha256 = ${'$'}sha256,
                    a.width = ${'$'}width, a.height = ${'$'}height, a.$STORED_AT = ${'$'}now
                REMOVE a.reason, a.$RETRY_AT, a.$STORING_UNTIL, a.$RESERVED_SIZE
                """,
                "id" to id, "contentType" to file.format.contentType, "size" to file.size, "sha256" to file.sha256,
                "width" to file.format.width, "height" to file.format.height, "now" to OffsetDateTime.now()
            )
            find(id)!!.toData()
        }
        if (stored != null) return stored
        if (find(id) == null) attempt("delete object of $id") { blobs?.delete(key(id)) } else deleteRemovedContent(id)
        throw notFound()
    }

    /**
     * Removes an image for good, for everybody and wherever it is used. The texts are not changed; the image is shown as
     * removed in them. Nobody can read it any more as soon as the transaction ends, even if the storage does not answer.
     *
     * Allowed for the uploader, and for whoever may delete the comments of others in every issue the image belongs to: an
     * image can be put into another issue by everyone who can read it, so one issue proves nothing. That there are issues the
     * user cannot see is not told.
     *
     * Must not be called in a transaction.
     *
     * @throws AttachmentException [AttachmentError.NOT_FOUND] if it does not exist or may not be read
     */
    suspend fun remove(user: GropiusAuthorizationContext, id: String): Attachment {
        database.transaction {
            val attachment = lockAndFind(id)
            if (attachment == null || !mayRead(attachment, user)) throw notFound()
            require(mayRemove(attachment, user)) { "User does not have permission to remove the image" }
            database.query(
                """
                MATCH (a:Attachment {id: ${'$'}id}) WHERE a.$REMOVED_BY IS NULL
                SET a.state = 'REMOVED', a.$REMOVED_BY = ${'$'}user, a.$REMOVED_AT = ${'$'}now, a.$CONTENT_REMOVED = false
                REMOVE a.reason, a.$RETRY_AT, a.sourceUrl
                """, "id" to id, "user" to user.userId, "now" to OffsetDateTime.now()
            )
        }
        logger.info("Attachment {} was removed by user {}", id, user.userId)
        withContext(NonCancellable) { deleteRemovedContent(id) }
        return find(id) ?: throw notFound()
    }

    /** What to know before [remove], `null` if [user] may not do it; [user] `null` = may do everything */
    suspend fun removal(id: String, user: GropiusAuthorizationContext?): AttachmentRemoval? {
        val attachment = find(id)
        if (attachment == null || attachment.state == AttachmentState.REMOVED) return null
        if (user != null && !mayRemove(attachment, user)) return null
        val isOnTracker = attachment.sourceUrl != null || database.query(
            """
            MATCH (l:$SYNC_LINK)-[:$SYNC_LINK_ATTACHMENT]->(:Attachment {id: ${'$'}id}) WHERE NOT l.owned OR l.state <> 'FAILED'
            RETURN l.projectId LIMIT 1
            """, "id" to id
        ).isNotEmpty()
        return AttachmentRemoval(isOnTracker)
    }

    private suspend fun mayRemove(attachment: Attachment, user: GropiusAuthorizationContext): Boolean {
        if (!user.checkPermission) return true
        val use = database.query(
            """
            MATCH (a:Attachment {id: ${'$'}id})
            RETURN EXISTS { (a)-[:${Attachment.UPLOADED_BY}]->(:GropiusUser {id: ${'$'}user}) } AS isUploader,
                COLLECT { MATCH (i:Issue)-[:${Issue.ATTACHMENT}]->(a) RETURN DISTINCT i.id } AS issues
            """, "id" to attachment.rawId!!, "user" to user.userId
        ).single()
        if (use["isUploader"] == true) return true
        val issues = (use["issues"] as List<*>).map { it as String }
        val permission = Permission(TrackablePermission.MODERATOR, user)
        return issues.isNotEmpty() && issueRepository.findAllById(issues).collectList().awaitSingle().all { evaluatePermission(it, permission) }
    }

    /** What cannot be deleted now is deleted by the clean-up */
    private suspend fun deleteRemovedContent(id: String) = attempt("delete the content of the removed attachment $id") {
        withTimeoutOrNull(DISCARD_TIMEOUT.toKotlinDuration()) { objects.deleteRemoved(requireBlobs(), id) } ?: throw storageUnavailable()
    }

    /**
     * Removes an upload that failed. What cannot be removed now is removed by the clean-up, for which the node has to stay.
     * The id is remembered, because the storage may still complete the upload later.
     */
    private suspend fun discard(id: String) {
        val deleted = attempt("delete object of $id") {
            withTimeoutOrNull(DISCARD_TIMEOUT.toKotlinDuration()) { requireBlobs().delete(key(id)) } ?: throw storageUnavailable()
        }
        if (deleted) attempt("delete attachment $id") {
            database.query(
                "MATCH (a:Attachment {id: ${'$'}id, state: 'PENDING'}) DETACH DELETE a CREATE (:$DISCARDED {id: ${'$'}id, at: ${'$'}now})",
                "id" to id, "now" to OffsetDateTime.now()
            )
        }
    }

    private suspend fun attempt(what: String, block: suspend () -> Unit): Boolean = try {
        block()
        true
    } catch (e: Exception) {
        logger.warn("Could not {}: {}", what, e.toString())
        false
    }

    /**
     * Checks the limits for the content of a file from a tracker, in the current transaction. One after the other, so that
     * transfers at the same time cannot exceed them together.
     *
     * @return the error, which is then also noted at the attachment, with the time of the next attempt
     */
    private suspend fun overLimit(id: String, size: Int): AttachmentException? {
        val now = OffsetDateTime.now()
        val (message, retryAt) = when {
            properties.maxImportBytesPerDay > 0 && size > properties.maxImportBytesPerDay ->
                "The file is larger than what an IMSProject may import per day" to null

            properties.maxImportBytesPerDay > 0 -> {
                lockLimits()
                roomForImport(id, size, now)?.let { "The IMSProject has imported too much within 24 hours" to it }
            }

            else -> null
        } ?: if (properties.maxTotalBytes > 0 && !fitsInTotal(id, size, now)) {
            "The storage for images is full" to now + IMPORT_PERIOD
        } else {
            return null
        }
        database.query(
            """
            MATCH (a:Attachment {id: ${'$'}id}) WHERE a.state IN ['PENDING', 'MISSING']
            SET a.state = 'MISSING', a.reason = 'QUOTA', a.$RETRY_AT = ${'$'}retryAt
            """, "id" to id, "retryAt" to retryAt
        )
        return AttachmentException(
            AttachmentError.QUOTA, message, retryAt?.let { AttachmentProblem(retryAfter = Duration.between(now, it)) }
        )
    }

    /** @return when there will be room for [size] more bytes in the project that imports attachment [id], `null` = now */
    private suspend fun roomForImport(id: String, size: Int, now: OffsetDateTime): OffsetDateTime? {
        val imported = database.query(
            """
            MATCH (p:$SYNC_LINK {owned: false})-[:$SYNC_LINK_ATTACHMENT]->(:Attachment {id: ${'$'}id})
            WITH DISTINCT p.projectId AS project
            MATCH (l:$SYNC_LINK {projectId: project, owned: false})-[:$SYNC_LINK_ATTACHMENT]->(a:Attachment) WHERE a.id <> ${'$'}id
            WITH DISTINCT a, a.$STORING_UNTIL > ${'$'}now AS storing
            WHERE storing OR a.$STORED_AT > ${'$'}since
            WITH CASE WHEN storing THEN ${'$'}now ELSE a.$STORED_AT END AS at, CASE WHEN storing THEN a.$RESERVED_SIZE ELSE a.size END AS size
            RETURN toString(at) AS at, size ORDER BY at
            """, "id" to id, "now" to now, "since" to now - IMPORT_PERIOD
        )
        var tooMuch = imported.sumOf { it["size"] as Long } + size - properties.maxImportBytesPerDay
        if (tooMuch <= 0) return null
        val last = imported.first { tooMuch -= it["size"] as Long; tooMuch <= 0 }
        return OffsetDateTime.parse(last["at"] as String) + IMPORT_PERIOD
    }

    /** @param id not counted, because it is about to be stored */
    private suspend fun fitsInTotal(id: String?, size: Int, now: OffsetDateTime): Boolean {
        lockLimits()
        val used = database.query(
            """
            MATCH (a:Attachment) WHERE ${'$'}id IS NULL OR a.id <> ${'$'}id
            RETURN coalesce(sum(CASE
                WHEN a.$STORING_UNTIL > ${'$'}now THEN a.$RESERVED_SIZE
                WHEN a.state = 'STORED' OR a.state = 'REMOVED' AND NOT coalesce(a.$CONTENT_REMOVED, false)
                    OR a.state = 'PENDING' AND EXISTS { (a)-[:${Attachment.UPLOADED_BY}]->() } THEN a.size
                ELSE 0
            END), 0) AS used
            """, "id" to id, "now" to now
        ).single()["used"] as Long
        return used + size <= properties.maxTotalBytes
    }

    /** Until the end of the transaction. Always the last lock that is taken. */
    private suspend fun lockLimits() {
        database.query("MERGE (c:$CLEANUP {key: 'limits'}) SET c.lock = true REMOVE c.lock")
    }

    /**
     * References in the current text of a comment or body whose image was removed, does not exist, or may not be read by
     * [user]; which of these is not told. What was not fetched from a tracker yet is not among them, and neither is what a
     * person removed: the text says so in its place, and its author can do nothing about it.
     *
     * @param user `null` = may read everything
     */
    suspend fun unavailableIn(commentId: String, user: GropiusAuthorizationContext?): List<String> {
        val text = database.query(
            """
            MATCH (i:Issue)-[e:${Issue.BODY}|${Issue.ISSUE_COMMENT}]->(t:Comment {id: ${'$'}id})
            RETURN CASE WHEN type(e) = '${Issue.BODY}' THEN i.bodyBody WHEN t.isCommentDeleted THEN '' ELSE t.body END AS text
            """, "id" to commentId
        ).firstOrNull()?.get("text") as String? ?: return emptyList()
        val ids = AttachmentReference.findIn(text)
        if (ids.isEmpty()) return emptyList()
        val gone = database.query(
            "MATCH (a:Attachment {state: 'REMOVED'}) WHERE a.id IN ${'$'}ids AND a.$REMOVED_BY IS NULL RETURN a.id AS id", "ids" to ids.toList()
        ).map { it["id"] }.toSet()
        val available = repository.findAllById(ids).collectList().awaitSingle()
            .filter { it.rawId !in gone && (user == null || mayRead(it, user)) }.map { it.rawId!! }
        return (ids - available.toSet()).toList()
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
            WITH t, e, CASE WHEN type(e) = '${Issue.BODY}' THEN i.bodyBody WHEN t.isCommentDeleted THEN '' ELSE t.body END AS text
            WHERE text CONTAINS ${'$'}scheme OR EXISTS { (t)-[:$REFERENCE]->() }
            OPTIONAL MATCH (t)-[:$REFERENCE]->(a:Attachment)
            RETURN t.id AS id, type(e) = '${Issue.BODY}' AS isBody, text, t.bodyProvenanceKind IS NOT NULL AS imported, collect(a.id) AS known
            """, "issue" to issueId, "scheme" to AttachmentReference.SCHEME
        )
        for (text in texts) {
            val textId = text["id"] as String
            val ids = AttachmentReference.findIn(text["text"] as String? ?: "")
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
            val mayUse: suspend (String, SyncUse) -> Boolean = when (writer) {
                is AttachmentWriter.User -> { id, _ -> find(id)?.let { mayRead(it, writer.context) } ?: false }
                is AttachmentWriter.Sync -> {
                    val translated = if (text["isBody"] == true) writer.body else writer.comments[textId].orEmpty();
                    { id, use -> use.bound || id in translated && writer.imsProjectId in use.projects }
                }
            }
            bind(issueId, textId, added, mayUse)
        }
    }

    private suspend fun bind(
        issueId: String, textId: String, added: Set<String>, mayUse: suspend (String, SyncUse) -> Boolean
    ) {
        val (allowed, refused) = usable(issueId, added).partition { (id, use) -> mayUse(id, use) }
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
            WITH i, t, a, a.state = 'REMOVED' AND a.$REMOVED_BY IS NULL AND $CAN_BE_FETCHED_AGAIN AS fetchAgain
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

    /**
     * Those of [ids] that exist, without the unused ones that are about to be deleted. What a person removed can still be
     * referred to, and is shown as removed.
     */
    private suspend fun usable(issueId: String, ids: Set<String>): List<Pair<String, SyncUse>> = database.query(
        """
        MATCH (a:Attachment) WHERE a.id IN ${'$'}ids AND (a.state <> 'REMOVED' OR a.$REMOVED_BY IS NOT NULL OR $CAN_BE_FETCHED_AGAIN)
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
            throw tooManyUploads(
                "Too many images were uploaded within an hour, try again later", maxOf(Duration.between(now, free), Duration.ofSeconds(1))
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

        /** Uploads that fail count, too */
        const val MAX_ATTEMPTS = 300
        const val MAX_PARALLEL_UPLOADS = 3
        const val MAX_PARALLEL_DOWNLOADS = 10
        const val MAX_UPLOAD_BYTES = 200L * 1024 * 1024
        private val QUOTA_PERIOD = Duration.ofHours(1)
        private val IMPORT_PERIOD = Duration.ofDays(1)

        /** How long an upload waits for others of the same user */
        private val MAX_WAIT = Duration.ofSeconds(30)

        /** How long a reader may take for one part of the content, and how long a download waits for others of the same user */
        private val MAX_STALL = Duration.ofSeconds(60)

        /** Shorter than [CLAIM], so that nobody writes an object after the claim ended */
        private val PUT_TIMEOUT = Duration.ofMinutes(2)
        private val CLAIM = Duration.ofMinutes(3)
        private val DISCARD_TIMEOUT = Duration.ofSeconds(10)

        private val SOURCE_URL = Regex("https?://\\S+", RegexOption.IGNORE_CASE)

        /** Condition on `a`: a tracker still has the content, so an attachment that is lost or was not used can come back */
        private const val CAN_BE_FETCHED_AGAIN =
            "EXISTS { MATCH (l:$SYNC_LINK)-[:$SYNC_LINK_ATTACHMENT]->(a) WHERE NOT coalesce(l.owned, false) }"

        /** All objects of attachments start with this */
        const val KEY_PREFIX = "attachments/"

        fun key(id: String) = KEY_PREFIX + id

        /** The last part of a path, without control and formatting characters */
        fun cleanName(name: String): String = name.substringAfterLast('/').substringAfterLast('\\')
            .filterNot { it.isISOControl() || it.category == CharCategory.FORMAT || it.isSurrogate() }
            .trim().take(200).ifEmpty { "image" }

        private fun tooManyUploads(message: String, retryAfter: Duration) =
            AttachmentException(AttachmentError.TOO_MANY_UPLOADS, message, AttachmentProblem(retryAfter = retryAfter))

        private fun notFound() = AttachmentException(AttachmentError.NOT_FOUND, "There is no such attachment")

        private fun noContent(data: AttachmentData) =
            AttachmentException(AttachmentError.NO_CONTENT, "The attachment has no content", AttachmentProblem(data))
    }
}

private fun Attachment.toData() = AttachmentData(
    rawId!!, name, state, reason, contentType, size?.toLong(), sha256, width, height, sourceUrl
)
