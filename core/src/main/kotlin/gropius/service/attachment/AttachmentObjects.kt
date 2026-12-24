package gropius.service.attachment

import gropius.model.attachment.AttachmentGraph.CLEANUP
import gropius.model.attachment.AttachmentGraph.UNKNOWN_OBJECT
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Keeps the clean-up from deleting images with the wrong database: an empty one, one of another installation, or one that
 * was restored from a backup (or a storage for which that is true).
 *
 * Database and storage both have a mark, `<installation id>:<token>`. The token changes about hourly, so that an older
 * copy of either side is recognised as well. If the marks do not fit, or if a large part of the storage is unknown to the
 * database, nothing is deleted until an admin confirms that this is right, with the code in the log.
 *
 * `(:AttachmentCleanup {key: 'objects', installationId, token, nextToken, changedAt, lastRun})`,
 * `(:AttachmentUnknownObject {id, since})`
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
        val isAll get() = total > 0 && ids.size == total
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
        val reason = when {
            own == null && mark == null -> {
                val unknown = findUnknown(blobs)
                if (!unknown.isAll && !isLarge(unknown.ids.size, unknown.total)) {
                    return adopt(blobs, null, null, now)
                }
                content = unknown.ids.sorted().joinToString()
                "the storage has ${unknown.total} images, ${unknown.ids.size} of them unknown to the database, and neither has an installation id"
            }

            own == null -> "the database has no installation id, but the storage has one: the database is empty or the wrong one"
            mark == null -> "the storage has no installation id, but the database has one: the storage is empty or the wrong one"
            own.installation != mark.installation -> "the storage and the database belong to different installations"
            else -> "the storage and the database are not equally old, one of them was probably restored from a backup"
        }
        if (!isConfirmed(reason, "${own?.installation} ${own?.token} ${own?.next} $mark $content")) return false
        return adopt(blobs, own, mark, now)
    }

    /**
     * Once a day, by one instance: objects without a node, left behind by a crash. They are only noted at first, and
     * deleted if they are still unknown after [KEEP]. Ids are never used again, and a node is created before its object.
     */
    suspend fun removeUnknown(blobs: BlobStore, now: OffsetDateTime) {
        if (!claimSearch(now)) return
        val unknown = findUnknown(blobs)
        val noted = database.query("MATCH (u:$UNKNOWN_OBJECT) RETURN u.id AS id, u.since < ${'$'}before AS due", "before" to now - KEEP)
            .associate { it["id"] as String to it["due"] as Boolean }
        val new = unknown.ids - noted.keys
        if (isLarge(new.size, unknown.total)) {
            val reason = "the database does not know ${new.size} of the ${unknown.total} images in the storage"
            if (!isConfirmed(reason, new.sorted().joinToString())) {
                database.query("MATCH (c:$CLEANUP {key: 'objects'}) REMOVE c.lastRun")
                return
            }
        }
        database.transaction {
            database.query("MATCH (u:$UNKNOWN_OBJECT) WHERE NOT u.id IN ${'$'}ids DELETE u", "ids" to unknown.ids.toList())
            database.query(
                "UNWIND ${'$'}ids AS id MERGE (u:$UNKNOWN_OBJECT {id: id}) ON CREATE SET u.since = ${'$'}now",
                "ids" to new.toList(), "now" to now
            )
        }
        for (id in unknown.ids.filter { noted[it] == true }) {
            logger.info("Deleting an object that was unknown for {} days: {}", KEEP.toDays(), id)
            blobs.delete(AttachmentService.key(id))
            database.query("MATCH (u:$UNKNOWN_OBJECT {id: ${'$'}id}) DELETE u", "id" to id)
        }
    }

    /** The search reads the names of all objects */
    private suspend fun claimSearch(now: OffsetDateTime): Boolean = database.transaction {
        database.query(
            """
            MATCH (c:$CLEANUP {key: 'objects'}) SET c.lock = true REMOVE c.lock
            WITH c WHERE c.lastRun IS NULL OR c.lastRun < ${'$'}before
            SET c.lastRun = ${'$'}now RETURN c.key
            """, "now" to now, "before" to now - SEARCH_INTERVAL
        ).isNotEmpty()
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

    private fun isLarge(unknown: Int, total: Int) = unknown > 20 && unknown * 5L > total

    /** @param state what the code stands for: a confirmation is not valid for anything that happens later */
    private fun isConfirmed(reason: String, state: String): Boolean {
        val code = MessageDigest.getInstance("SHA-256").digest(state.toByteArray()).toHexString().take(12)
        if (properties.confirm?.trim() == code) {
            logger.warn("The clean-up of images goes on, as confirmed, although {}", reason)
            return true
        }
        logger.error(
            "The clean-up of images removes nothing, because {}. If the database and the storage are the right ones, set " +
                    "GROPIUS_STORAGE_CONFIRM={} until the next clean-up, see \"Images\" in the README", reason, code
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

    private companion object {
        /** Not below [AttachmentService.KEY_PREFIX] */
        const val MARK_KEY = "gropius-installation"

        /** Time to notice that something is wrong, and to restore the right database */
        val KEEP: Duration = Duration.ofDays(7)
        val SEARCH_INTERVAL: Duration = Duration.ofHours(24)

        /** Longer than any clean-up of another instance needs between reading the two marks */
        val TOKEN_INTERVAL: Duration = Duration.ofMinutes(30)
    }
}
