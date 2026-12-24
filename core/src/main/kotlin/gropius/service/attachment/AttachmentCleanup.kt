package gropius.service.attachment

import gropius.model.attachment.AttachmentGraph.ACCESS
import gropius.model.attachment.AttachmentGraph.CLEANUP
import gropius.model.attachment.AttachmentGraph.CONTENT_REMOVED
import gropius.model.attachment.AttachmentGraph.EVER_REFERENCED
import gropius.model.attachment.AttachmentGraph.REFERENCE
import gropius.model.attachment.AttachmentGraph.REMOVED_AT
import gropius.model.attachment.AttachmentGraph.RETRY_AT
import gropius.model.attachment.AttachmentGraph.STORING_UNTIL
import gropius.model.attachment.AttachmentGraph.SYNC_LINK
import gropius.model.attachment.AttachmentGraph.SYNC_LINK_ATTACHMENT
import gropius.model.issue.Issue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.withTimeout
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.OffsetDateTime
import kotlin.time.toKotlinDuration

/**
 * Removes attachments that no text refers to.
 *
 * Safe while texts are saved and while other instances do the same: candidates are found without a lock, but every change
 * is a transaction of its own that locks one attachment (and before it the issue, as [AttachmentService.bind] does) and
 * then checks the condition again. Whoever saves a text either gets the lock first, and the attachment stays, or finds it
 * removed. The object is deleted under the lock, too, so that it cannot be a new one that was stored in the meantime.
 *
 * @param database used for all changes
 * @param blobStore the storage; without one nothing is removed
 */
@Component
class AttachmentCleanup(private val database: AttachmentDatabase, blobStore: ObjectProvider<BlobStore>) {

    private val logger = LoggerFactory.getLogger(AttachmentCleanup::class.java)
    private val blobs: BlobStore? = blobStore.ifAvailable

    /**
     * Runs all steps once
     *
     * @param now the current time, for tests
     */
    suspend fun run(now: OffsetDateTime = OffsetDateTime.now()) {
        val blobs = blobs ?: return
        deleteLinksOfDeletedProjects()
        markBindings(now)
        markAttachments(now)
        removeBindings(now)
        removeAttachments(now)
        deleteObjects(blobs)
        deleteNodes(now)
        if (claimSearch(now)) deleteUnknownObjects(blobs, now)
    }

    /**
     * Nobody syncs a deleted IMSProject any more, so its trackers neither need the id of an attachment nor deliver its
     * content. Ids are never used again, and a link is only created for a project that exists.
     */
    private suspend fun deleteLinksOfDeletedProjects() {
        val links = database.query(
            """
            MATCH (p:IMSProject) WITH collect(p.id) AS projects
            MATCH (l:$SYNC_LINK) WHERE NOT l.projectId IN projects
            OPTIONAL MATCH (l)-[:$SYNC_LINK_ATTACHMENT]->(a:Attachment)
            RETURN elementId(l) AS link, a.id AS id
            """
        )
        each(links) {
            database.transaction {
                (it["id"] as String?)?.let { id -> database.lock("Attachment", id) }
                database.query(
                    """
                    MATCH (l:$SYNC_LINK) WHERE elementId(l) = ${'$'}link AND NOT EXISTS { (:IMSProject {id: l.projectId}) }
                    OPTIONAL MATCH (l)-[:$SYNC_LINK_ATTACHMENT]->(a:Attachment {state: 'PENDING'}) WHERE NOT l.owned
                    SET a.state = 'MISSING', a.reason = 'NO_ACCESS'
                    DETACH DELETE l
                    """, "link" to it["link"]
                )
            }
        }
    }

    /** An issue does not use an attachment any more, or uses it again */
    private suspend fun markBindings(now: OffsetDateTime) {
        val binding = "MATCH (i:Issue)-[b:${Issue.ATTACHMENT}]->(a:Attachment)"
        for ((condition, change) in listOf(
            "b.unreferencedSince IS NULL AND NOT $USED_BY_ISSUE" to "SET b.unreferencedSince = ${'$'}now",
            "b.unreferencedSince IS NOT NULL AND $USED_BY_ISSUE" to "REMOVE b.unreferencedSince"
        )) {
            each(database.query("$binding WHERE $condition RETURN i.id AS issue, a.id AS id")) {
                database.query(
                    "$binding WHERE i.id = ${'$'}issue AND a.id = ${'$'}id AND $condition $change",
                    "issue" to it["issue"], "id" to it["id"], "now" to now
                )
            }
        }
    }

    /** No issue at all uses an attachment any more, or one uses it again */
    private suspend fun markAttachments(now: OffsetDateTime) {
        for ((condition, change) in listOf(
            "a.unreferencedSince IS NULL AND NOT $USED" to "SET a.unreferencedSince = ${'$'}now",
            "a.unreferencedSince IS NOT NULL AND $USED" to "REMOVE a.unreferencedSince"
        )) {
            each(database.query("MATCH (a:Attachment) WHERE a.state <> 'REMOVED' AND $condition RETURN a.id AS id")) {
                val id = it["id"] as String
                database.transaction {
                    database.lock("Attachment", id)
                    database.query("MATCH (a:Attachment {id: ${'$'}id}) WHERE $condition $change", "id" to id, "now" to now)
                }
            }
        }
    }

    /**
     * After [KEEP_UNREFERENCED], an issue that does not use an attachment gives no access to it any more. Until then it
     * does, so that removing an image from a text can be undone by everyone who may edit the text.
     */
    private suspend fun removeBindings(now: OffsetDateTime) {
        val condition = "b.unreferencedSince < ${'$'}before AND NOT $USED_BY_ISSUE"
        val before = "before" to now - KEEP_UNREFERENCED
        val candidates = database.query(
            "MATCH (i:Issue)-[b:${Issue.ATTACHMENT}]->(a:Attachment) WHERE $condition RETURN i.id AS issue, a.id AS id", before
        )
        each(candidates) {
            val issue = it["issue"] as String
            val id = it["id"] as String
            database.transaction {
                if (!database.lock("Issue", issue) || !database.lock("Attachment", id)) return@transaction
                val binding = "MATCH (i:Issue {id: ${'$'}issue})-[b:${Issue.ATTACHMENT}]->(a:Attachment {id: ${'$'}id})"
                val parameters = arrayOf("issue" to issue, "id" to id)
                val forgotten = textsWithForgottenReference(issue, id)
                if (forgotten.isEmpty()) {
                    database.query(
                        "$binding WHERE $condition OPTIONAL MATCH (a)-[access:$ACCESS]->(i) DELETE b, access",
                        *parameters, before
                    )
                } else {
                    database.query(
                        """
                        $binding MATCH (t:Comment) WHERE t.id IN ${'$'}texts
                        MERGE (t)-[r:$REFERENCE]->(a) SET r.allowed = true
                        REMOVE b.unreferencedSince, a.unreferencedSince
                        """, *parameters, "texts" to forgotten
                    )
                }
            }
        }
    }

    /**
     * The texts themselves are looked at before access is taken away for good: if one was written without
     * [AttachmentOperations.bind], the image is still kept.
     */
    private suspend fun textsWithForgottenReference(issue: String, id: String): List<String> = database.query(
        """
        MATCH (i:Issue {id: ${'$'}issue})-[e:${Issue.BODY}|${Issue.ISSUE_COMMENT}]->(t)
        WHERE NOT coalesce(t.isCommentDeleted, false) AND NOT EXISTS { (t)-[:$REFERENCE]->(:Attachment {id: ${'$'}id}) }
        WITH t, CASE type(e) WHEN '${Issue.BODY}' THEN i.bodyBody ELSE t.body END AS text
        WHERE text CONTAINS ${'$'}reference
        RETURN t.id AS id, text
        """, "issue" to issue, "id" to id, "reference" to AttachmentReference.of(id)
    ).filter { id in AttachmentText.ids(it["text"] as String) }.map { it["id"] as String }

    /** Attachments that belong to no issue become `REMOVED` */
    private suspend fun removeAttachments(now: OffsetDateTime) {
        val condition = """
            a.state <> 'REMOVED' AND NOT EXISTS { (:Issue)-[:${Issue.ATTACHMENT}]->(a) }
            AND (a.$STORING_UNTIL IS NULL OR a.$STORING_UNTIL < ${'$'}now)
            AND CASE
                WHEN coalesce(a.$EVER_REFERENCED, false) THEN a.unreferencedSince < ${'$'}unreferenced
                WHEN a.state = 'PENDING' AND NOT $HAS_SYNC_LINK THEN a.createdAt < ${'$'}pending
                ELSE a.createdAt < ${'$'}neverReferenced
            END
        """
        val parameters = arrayOf(
            "now" to now, "unreferenced" to now - KEEP_UNREFERENCED, "pending" to now - KEEP_PENDING,
            "neverReferenced" to now - KEEP_NEVER_REFERENCED
        )
        each(database.query("MATCH (a:Attachment) WHERE $condition RETURN a.id AS id", *parameters)) {
            val id = it["id"] as String
            database.transaction {
                database.lock("Attachment", id)
                database.query(
                    """
                    MATCH (a:Attachment {id: ${'$'}id}) WHERE $condition
                    SET a.state = 'REMOVED', a.$REMOVED_AT = ${'$'}now, a.$CONTENT_REMOVED = false
                    REMOVE a.reason, a.$RETRY_AT, a.$STORING_UNTIL
                    """, "id" to id, *parameters
                )
            }
        }
    }

    /** The objects of `REMOVED` attachments. Repeated in the next run if it fails. */
    private suspend fun deleteObjects(blobs: BlobStore) {
        val removed = "a.state = 'REMOVED' AND NOT coalesce(a.$CONTENT_REMOVED, false)"
        each(database.query("MATCH (a:Attachment) WHERE $removed RETURN a.id AS id")) {
            val id = it["id"] as String
            database.transaction {
                database.lock("Attachment", id)
                val query = "MATCH (a:Attachment {id: ${'$'}id}) WHERE $removed SET a.$CONTENT_REMOVED = true RETURN a.id"
                if (database.query(query, "id" to id).isNotEmpty()) {
                    withTimeout(DELETE_TIMEOUT.toKotlinDuration()) { blobs.delete(AttachmentService.key(id)) }
                }
            }
        }
    }

    /**
     * `REMOVED` attachments themselves, unless a tracker knows them: its address has to keep its id. Only after a while,
     * so that no text that is being saved can still find the node.
     */
    private suspend fun deleteNodes(now: OffsetDateTime) {
        val condition = """
            a.state = 'REMOVED' AND a.$CONTENT_REMOVED AND a.$REMOVED_AT < ${'$'}before AND NOT $HAS_SYNC_LINK
            AND NOT EXISTS { (:Issue)-[:${Issue.ATTACHMENT}]->(a) }
        """
        val before = "before" to now - KEEP_REMOVED
        each(database.query("MATCH (a:Attachment) WHERE $condition RETURN a.id AS id", before)) {
            database.transaction {
                database.lock("Attachment", it["id"] as String)
                database.query("MATCH (a:Attachment {id: ${'$'}id}) WHERE $condition DETACH DELETE a", "id" to it["id"], before)
            }
        }
    }

    /** The search for unknown objects reads the whole bucket: once a day, by one instance */
    private suspend fun claimSearch(now: OffsetDateTime): Boolean = database.transaction {
        database.query(
            """
            MERGE (c:$CLEANUP {key: 'objects'}) SET c.lock = true REMOVE c.lock
            WITH c WHERE c.lastRun IS NULL OR c.lastRun < ${'$'}before
            SET c.lastRun = ${'$'}now RETURN c.key
            """, "now" to now, "before" to now - SEARCH_INTERVAL
        ).isNotEmpty()
    }

    /** Objects without a node, left behind by a crash. A node is created before its object and ids are never used again. */
    private suspend fun deleteUnknownObjects(blobs: BlobStore, now: OffsetDateTime) {
        val chunk = mutableListOf<String>()
        suspend fun check() {
            val known = database.query("MATCH (a:Attachment) WHERE a.id IN ${'$'}ids RETURN a.id AS id", "ids" to chunk)
                .map { it["id"] }.toSet()
            for (id in chunk - known) {
                logger.info("Deleting object without an attachment: {}", id)
                blobs.delete(AttachmentService.key(id as String))
            }
            chunk.clear()
        }
        blobs.list(AttachmentService.KEY_PREFIX)
            .filter { it.lastModified < (now - KEEP_UNKNOWN_OBJECT).toInstant() }
            .collect {
                val id = it.key.removePrefix(AttachmentService.KEY_PREFIX)
                if (AttachmentReference.isId(id)) chunk += id
                if (chunk.size == 500) check()
            }
        check()
    }

    /** A failure concerns one item, unless the storage does not answer at all */
    private suspend fun each(items: List<Map<String, Any?>>, block: suspend (Map<String, Any?>) -> Unit) {
        for (item in items) {
            try {
                block(item)
            } catch (e: AttachmentException) {
                throw e
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                logger.warn("Clean-up of attachment {} failed, trying again in the next run: {}", item["id"], e.toString())
            }
        }
    }

    companion object {
        /** An upload that did not finish */
        val KEEP_PENDING: Duration = Duration.ofHours(1)

        /** An upload that was never used in a text */
        val KEEP_NEVER_REFERENCED: Duration = Duration.ofHours(24)

        /** Covers undo, merges and held changes of the sync */
        val KEEP_UNREFERENCED: Duration = Duration.ofDays(30)
        val KEEP_REMOVED: Duration = Duration.ofHours(1)
        val KEEP_UNKNOWN_OBJECT: Duration = Duration.ofHours(24)
        private val SEARCH_INTERVAL = Duration.ofHours(24)
        private val DELETE_TIMEOUT = Duration.ofSeconds(30)

        private fun used(issue: String) = "EXISTS { MATCH ($issue)-[:${Issue.BODY}|${Issue.ISSUE_COMMENT}]->(t)" +
                "-[:$REFERENCE {allowed: true}]->(a) WHERE NOT coalesce(t.isCommentDeleted, false) }"

        /** Conditions on `i` and `a` */
        private val USED_BY_ISSUE = used("i")
        private val USED = used(":Issue")
        private const val HAS_SYNC_LINK = "EXISTS { (:$SYNC_LINK)-[:$SYNC_LINK_ATTACHMENT]->(a) }"
    }
}
