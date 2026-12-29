package gropius.service.attachment

import gropius.model.attachment.AttachmentGraph.CLEANUP
import gropius.model.attachment.AttachmentGraph.CONTENT_REMOVED
import gropius.model.attachment.AttachmentGraph.DISCARDED
import gropius.model.attachment.AttachmentGraph.STORING_UNTIL
import gropius.model.attachment.AttachmentGraph.TOKEN
import gropius.model.attachment.AttachmentGraph.UNKNOWN_OBJECT
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.time.toKotlinDuration

/**
 * Keeps the clean-up from deleting images with the wrong database: an empty one, one of another installation, one that was
 * restored from a backup (or a storage for which that is true), or a copy that runs beside the original.
 *
 * - Database and storage both have a mark, `<installation id>:<token>`. The token changes about hourly, so that an older
 *   copy of either side is recognised as well.
 * - Every object has a token that says which database wrote it, see [uploadToken]. Without a node, only its own are ever
 *   deleted, and those of uploads it gave up itself: the storage may complete these after the backend has forgotten the token.
 *
 * If the marks do not fit, if another database wrote something, or if a large part of the storage is unknown to the
 * database, nothing at all is deleted until an admin confirms that this is right, with the code in the log.
 *
 * `(:AttachmentCleanup {key: 'objects', installationId, token, nextToken, changedAt, lastRun})`, `(:AttachmentToken {id})`,
 * `(:AttachmentUnknownObject {id, since, token, confirmed})`, `(:AttachmentDiscarded {id, at})`
 *
 * @param database used for all queries
 * @param properties used to get the confirmation of the admin
 */
@Component
class AttachmentObjects(
    private val database: AttachmentDatabase, private val properties: AttachmentStorageProperties
) {

    private val logger = LoggerFactory.getLogger(AttachmentObjects::class.java)

    private data class Mark(val installation: String, val token: String)

    /** The mark in the database. The storage may have [next] or, after a crash before it was written there, [token]. */
    private class Own(val installation: String, val token: String, val next: String) {
        fun fits(mark: Mark?) = mark != null && mark.installation == installation && (mark.token == token || mark.token == next)
    }

    private class Unknown(val ids: Set<String>, val total: Int) {
        val isFew get() = !isLarge(ids.size, total) && (total == 0 || ids.size < total)
    }

    private class UploadToken(val id: String, val since: OffsetDateTime)

    private val tokenLock = Mutex()
    private var uploadToken: UploadToken? = null

    /**
     * A random token to be stored with an object, whose attachment has to be saved before this is called.
     *
     * This instance uses it for a day. Only when it has stopped to, the database gets to know the token. So whatever is
     * uploaded after the database was copied has a token that the copy does not know, however old the copy is, and
     * everything uploaded before with a token it knows also has its attachment there.
     */
    suspend fun uploadToken(now: OffsetDateTime = OffsetDateTime.now()): String = tokenLock.withLock {
        val current = uploadToken
        if (current != null) {
            if (current.since > now - UPLOAD_TOKEN_USE) return current.id
            database.transaction { database.query("MERGE (:$TOKEN {id: ${'$'}id})", "id" to current.id) }
        }
        UploadToken(UUID.randomUUID().toString(), now).also { uploadToken = it }.id
    }

    /**
     * Whether the clean-up may remove anything. If not, the reason is in the log.
     */
    suspend fun belongToDatabase(blobs: BlobStore, now: OffsetDateTime): Boolean {
        database.prepare()
        var mark = readMark(blobs)
        var own = readOwn()
        if (own?.fits(mark) != true) {
            // another instance may have changed it between the two
            mark = readMark(blobs)
            own = readOwn()
        }
        if (own != null && mark != null && own.fits(mark)) {
            changeToken(blobs, own, mark, now)
            return true
        }
        var content = ""
        // the first time, or the first time failed before the storage got its mark: both tokens are different later
        if (mark == null && (own == null || own.token == own.next)) {
            val unknown = findUnknown(blobs)
            if (unknown.isFew) {
                if (own == null) return adopt(blobs, null, null, now)
                writeMark(blobs, Mark(own.installation, own.next))
                return true
            }
            content = unknown.ids.sorted().joinToString()
        }
        val reason = when {
            own == null && mark == null ->
                "the storage and the database have no installation id, and most images in the storage are unknown to the database"

            own == null -> "the database has no installation id, but the storage has one: the database is empty or the wrong one"
            mark == null -> "the storage has no installation id, but the database has one: the storage is empty or the wrong one"
            own.installation != mark.installation -> "the storage and the database belong to different installations"
            else -> "the storage and the database are not equally old, one of them was probably restored from a backup"
        }
        if (!isConfirmed(reason, "${own?.installation} ${own?.token} ${own?.next} $mark $content")) return false
        return adopt(blobs, own, mark, now)
    }

    /**
     * Looks once a day for objects without a node, which reads the names of all objects. Left behind by a crash, they are
     * only noted at first, and deleted if they are still unknown after [KEEP] and this database wrote them.
     *
     * Several instances may do this at the same time.
     *
     * @return whether the clean-up may remove anything. If not, the reason is in the log, and the next run looks again.
     */
    suspend fun checkUnknown(blobs: BlobStore, now: OffsetDateTime): Boolean {
        val isDone = database.query(
            "MATCH (c:$CLEANUP {key: 'objects'}) WHERE c.lastRun >= ${'$'}after RETURN c.key", "after" to now - SEARCH_INTERVAL
        ).isNotEmpty()
        if (isDone) return true
        val unknown = findUnknown(blobs)
        val noted = database.query("MATCH (u:$UNKNOWN_OBJECT) RETURN u {.*, due: u.since < ${'$'}before} AS u", "before" to now - KEEP)
            .map { it["u"] as Map<*, *> }.associateBy { it["id"] as String }
        // also those of the last days: a few more every day are many in the end
        val open = unknown.ids.filter { noted[it]?.get("confirmed") != true }
        val tokens = HashMap<String, String>()
        var confirmed = false
        if (isLarge(open.size, unknown.total)) {
            val reason = "the database does not know ${open.size} of the ${unknown.total} images in the storage"
            if (!isConfirmed(reason, open.sorted().joinToString())) return false
            confirmed = true
        }
        for (id in unknown.ids) {
            val token = noted[id]?.get("token") as String?
            // gone if somebody else has just deleted both the attachment and the object
            tokens[id] = token ?: (blobs.get(AttachmentService.key(id)) ?: continue).token ?: ""
        }
        val ownTokens = database.query("MATCH (t:$TOKEN) WHERE t.id IN ${'$'}ids RETURN t.id AS id", "ids" to tokens.values.distinct())
            .map { it["id"] }.toSet()
        val discarded = database.query("MATCH (d:$DISCARDED) WHERE d.id IN ${'$'}ids RETURN d.id AS id", "ids" to tokens.keys.toList())
            .map { it["id"] }.toSet()
        val own = tokens.filter { (id, token) -> token in ownTokens || id in discarded }.keys
        val foreign = open.count { it in tokens && it !in own }
        if (foreign > 0 && !confirmed) {
            val reason = "the storage has $foreign images that another database wrote, probably a copy of this one or a newer one " +
                    "than the backup that was restored"
            if (!isConfirmed(reason, open.sorted().joinToString())) return false
            confirmed = true
        }
        database.transaction {
            // the lock keeps two instances from noting the same object twice
            database.query("MATCH (c:$CLEANUP {key: 'objects'}) SET c.lastRun = ${'$'}now", "now" to now)
            database.query("MATCH (u:$UNKNOWN_OBJECT) WHERE NOT u.id IN ${'$'}ids DELETE u", "ids" to tokens.keys.toList())
            database.query(
                """
                UNWIND ${'$'}objects AS o MERGE (u:$UNKNOWN_OBJECT {id: o.id}) ON CREATE SET u.since = ${'$'}now
                SET u.token = o.token, u.confirmed = ${'$'}confirmed OR coalesce(u.confirmed, false)
                """,
                "objects" to tokens.map { (id, token) -> mapOf("id" to id, "token" to token) }, "now" to now, "confirmed" to confirmed
            )
            database.query(
                "MATCH (d:$DISCARDED) WHERE d.at < ${'$'}before AND NOT d.id IN ${'$'}ids DELETE d",
                "before" to now - KEEP_DISCARDED, "ids" to tokens.keys.toList()
            )
        }
        for (id in own) {
            if (noted[id]?.get("due") != true) continue
            logger.info("Deleting an object that was unknown for {} days: {}", KEEP.toDays(), id)
            blobs.delete(AttachmentService.key(id))
            database.query("MATCH (u:$UNKNOWN_OBJECT {id: ${'$'}id}) DELETE u", "id" to id)
        }
        return true
    }

    /**
     * Deletes the object of an attachment if that is `REMOVED`. Under the lock, so that it cannot be a new one that was stored
     * in the meantime. If a request may still write the object, it is deleted now and once more by a later clean-up.
     */
    suspend fun deleteRemoved(blobs: BlobStore, id: String, now: OffsetDateTime = OffsetDateTime.now()) = database.transaction {
        database.lock("Attachment", id)
        val removed = database.query(
            """
            MATCH (a:Attachment {id: ${'$'}id}) WHERE $HAS_REMOVED_CONTENT
            SET a.$CONTENT_REMOVED = coalesce(a.$STORING_UNTIL < ${'$'}now, true) RETURN a.id
            """, "id" to id, "now" to now
        ).isNotEmpty()
        if (removed) withTimeout(DELETE_TIMEOUT.toKotlinDuration()) { blobs.delete(AttachmentService.key(id)) }
    }

    private suspend fun findUnknown(blobs: BlobStore): Unknown {
        val ids = blobs.list(AttachmentService.KEY_PREFIX).toList().map { it.key.removePrefix(AttachmentService.KEY_PREFIX) }
            .filter(AttachmentReference::isId)
        val unknown = ids.chunked(1000).flatMapTo(HashSet()) { chunk ->
            chunk - database.query("MATCH (a:Attachment) WHERE a.id IN ${'$'}ids RETURN a.id AS id", "ids" to chunk)
                .map { it["id"] as String }.toSet()
        }
        return Unknown(unknown, ids.size)
    }

    /** @param state what the code stands for: a confirmation is not valid for anything that happens later */
    private fun isConfirmed(reason: String, state: String): Boolean {
        val code = MessageDigest.getInstance("SHA-256").digest(state.toByteArray()).toHexString().take(12)
        if (properties.confirm?.trim() == code) {
            logger.warn("The clean-up of images goes on, as confirmed, although {}", reason)
            return true
        }
        logger.error(
            "The clean-up of images removes nothing, because {}. Never run two databases with the same bucket. If the database " +
                    "and the storage are the right ones, set GROPIUS_STORAGE_CONFIRM={} until the next clean-up, see \"Images\" in the README", reason, code
        )
        return false
    }

    /**
     * From now on, storage and database belong together
     *
     * @return `false` if another instance was faster
     */
    private suspend fun adopt(blobs: BlobStore, own: Own?, mark: Mark?, now: OffsetDateTime): Boolean {
        val installation = own?.installation ?: mark?.installation ?: UUID.randomUUID().toString()
        val next = UUID.randomUUID().toString()
        val changed = database.transaction {
            val changed = database.query(
                """
                MERGE (c:$CLEANUP {key: 'objects'}) SET c.lock = true REMOVE c.lock
                WITH c WHERE coalesce(c.nextToken, '') = ${'$'}old
                SET c.installationId = ${'$'}installation, c.token = ${'$'}token, c.nextToken = ${'$'}next, c.changedAt = ${'$'}now
                REMOVE c.lastRun RETURN c.key
                """, "old" to (own?.next ?: ""), "installation" to installation, "token" to (mark?.token ?: next), "next" to next, "now" to now
            ).isNotEmpty()
            if (changed) database.query("MATCH (u:$UNKNOWN_OBJECT) DELETE u")
            changed
        }
        if (changed) writeMark(blobs, Mark(installation, next))
        return changed
    }

    private suspend fun changeToken(blobs: BlobStore, own: Own, mark: Mark, now: OffsetDateTime) {
        val next = UUID.randomUUID().toString()
        val changed = database.transaction {
            database.query(
                """
                MATCH (c:$CLEANUP {key: 'objects'}) SET c.lock = true REMOVE c.lock
                WITH c WHERE c.nextToken = ${'$'}old AND c.changedAt < ${'$'}before
                SET c.token = ${'$'}token, c.nextToken = ${'$'}next, c.changedAt = ${'$'}now RETURN c.key
                """, "old" to own.next, "before" to now - TOKEN_INTERVAL, "token" to mark.token, "next" to next, "now" to now
            ).isNotEmpty()
        }
        if (changed) writeMark(blobs, Mark(mark.installation, next))
    }

    private suspend fun readOwn(): Own? =
        database.query("MATCH (c:$CLEANUP {key: 'objects'}) WHERE c.installationId IS NOT NULL RETURN c {.*} AS c").singleOrNull()?.let {
            val c = it["c"] as Map<*, *>
            Own(c["installationId"] as String, c["token"] as String, c["nextToken"] as String)
        }

    private suspend fun readMark(blobs: BlobStore): Mark? {
        val text = blobs.get(MARK_KEY)?.content?.toList()?.joinToString("") { Charsets.UTF_8.decode(it).toString() } ?: return null
        return Mark(text.substringBefore(':'), text.substringAfter(':'))
    }

    private suspend fun writeMark(blobs: BlobStore, mark: Mark) {
        val bytes = "${mark.installation}:${mark.token}".toByteArray()
        blobs.put(MARK_KEY, "text/plain", bytes.size.toLong(), flowOf(ByteBuffer.wrap(bytes)))
    }

    companion object {
        /** Condition on `a`: `REMOVED`, but the object may still be there */
        const val HAS_REMOVED_CONTENT = "a.state = 'REMOVED' AND NOT coalesce(a.$CONTENT_REMOVED, false)"
        private val DELETE_TIMEOUT = Duration.ofSeconds(30)

        /** Not below [AttachmentService.KEY_PREFIX] */
        private const val MARK_KEY = "gropius-installation"

        /** Time to notice that something is wrong, and to restore the right database */
        private val KEEP: Duration = Duration.ofDays(7)

        /** Much longer than any storage needs to complete an upload */
        private val KEEP_DISCARDED: Duration = Duration.ofDays(30)
        private val SEARCH_INTERVAL: Duration = Duration.ofHours(24)

        /** Longer than any clean-up of another instance needs between reading the two marks */
        private val TOKEN_INTERVAL: Duration = Duration.ofMinutes(30)
        private val UPLOAD_TOKEN_USE: Duration = Duration.ofDays(1)

        private fun isLarge(unknown: Int, total: Int) = unknown > 20 && unknown * 5L > total
    }
}
