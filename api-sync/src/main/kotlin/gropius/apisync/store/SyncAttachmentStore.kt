package gropius.apisync.store

import gropius.apisync.dto.*
import gropius.model.architecture.IMSProject
import gropius.model.attachment.AttachmentGraph.STORING_UNTIL
import gropius.model.attachment.AttachmentGraph.RETRY_AT
import gropius.model.attachment.AttachmentGraph.SYNC_LINK
import gropius.model.attachment.AttachmentGraph.SYNC_LINK_ATTACHMENT
import gropius.model.attachment.AttachmentLinkState
import gropius.model.attachment.AttachmentState
import gropius.model.issue.Issue
import gropius.model.sync.SyncGraph
import gropius.service.attachment.AttachmentDatabase
import gropius.service.attachment.AttachmentService
import org.springframework.stereotype.Component
import java.security.MessageDigest
import java.time.OffsetDateTime

/**
 * Links of attachments in IMSProjects. All operations join the current transaction.
 *
 * `(:SyncAttachmentLink {projectId, key, attachmentKey, refKey, refAddress, state, owned, reason, retryAt, issueId,
 * issueNumber})-[:SYNC_ATTACHMENT]->(:Attachment)`; unique are `key` (project and hash of `refKey`, which can be longer
 * than an index allows; null without a file on the tracker) and `attachmentKey` (project and attachment).
 *
 * @param database used to execute Cypher
 */
@Component
class SyncAttachmentStore(private val database: AttachmentDatabase) {

    /**
     * Finds or creates the link of a file found on the tracker. It is locked until the end of the transaction, so that
     * two requests cannot both create an attachment for it.
     *
     * @return the id of its attachment, null if the link is new: then [connect] has to follow
     */
    suspend fun claim(projectId: String, file: SyncRegisterAttachmentInput): String? = database.query(
        """
        MERGE (l:$SYNC_LINK {key: ${'$'}key})
        ON CREATE SET l.projectId = ${'$'}project, l.owned = false, l.state = 'ACTIVE', l.createdAt = datetime()
        SET l.refKey = ${'$'}refKey, l.refAddress = ${'$'}address, l.updatedAt = datetime()
        FOREACH (_ IN CASE WHEN l.owned THEN [] ELSE [1] END | SET l.issueId = ${'$'}issueId, l.issueNumber = ${'$'}issueNumber)
        WITH l OPTIONAL MATCH (l)-[:$SYNC_LINK_ATTACHMENT]->(a:Attachment)
        FOREACH (_ IN CASE WHEN a IS NULL OR l.owned THEN [] ELSE [1] END | SET a.name = ${'$'}name)
        RETURN a.id AS id
        """,
        "key" to key(projectId, file.ref.key), "project" to projectId, "refKey" to file.ref.key,
        "address" to file.ref.address, "issueId" to file.issue.id, "issueNumber" to file.issue.number,
        "name" to AttachmentService.cleanName(file.name)
    ).single()["id"] as String?

    /** Completes a new link of [claim] */
    suspend fun connect(projectId: String, refKey: String, attachmentId: String) {
        database.query(
            """
            MATCH (l:$SYNC_LINK {key: ${'$'}key}), (a:Attachment {id: ${'$'}id})
            SET l.attachmentKey = ${'$'}attachmentKey CREATE (l)-[:$SYNC_LINK_ATTACHMENT]->(a)
            """,
            "key" to key(projectId, refKey), "id" to attachmentId, "attachmentKey" to attachmentKey(projectId, attachmentId)
        )
    }

    /** The links for any of [refKeys] or [attachmentIds] that exist */
    suspend fun find(
        projectId: String, refKeys: Collection<String>, attachmentIds: Collection<String>
    ): List<SyncAttachmentLink> = database.query(
        """
        CALL () {
            MATCH (l:$SYNC_LINK) WHERE l.key IN ${'$'}keys RETURN l
            UNION MATCH (l:$SYNC_LINK) WHERE l.attachmentKey IN ${'$'}attachmentKeys RETURN l
        }
        MATCH (l)-[:$SYNC_LINK_ATTACHMENT]->(a:Attachment) RETURN l {.*} AS link, a {.*} AS attachment ORDER BY l.createdAt, a.id
        """,
        "keys" to refKeys.distinct().map { key(projectId, it) },
        "attachmentKeys" to attachmentIds.distinct().map { attachmentKey(projectId, it) }
    ).map(::toLink)

    /**
     * Files on the tracker that a text of an issue refers to and whose content is missing, unless it is being stored or
     * its next attempt is due later
     */
    suspend fun wanted(projectId: String, limit: Int, now: OffsetDateTime): List<SyncAttachmentLink> = database.query(
        """
        MATCH (l:$SYNC_LINK {projectId: ${'$'}project, owned: false})-[:$SYNC_LINK_ATTACHMENT]->(a:Attachment)
        WHERE (a.state = 'PENDING' OR a.state = 'MISSING' AND a.$RETRY_AT <= ${'$'}now)
            AND (a.$STORING_UNTIL IS NULL OR a.$STORING_UNTIL < ${'$'}now)
            AND EXISTS { (:Issue)-[:${Issue.ATTACHMENT}]->(a) }
        RETURN l {.*} AS link, a {.*} AS attachment ORDER BY l.createdAt, a.id LIMIT ${'$'}limit
        """, "project" to projectId, "limit" to limit, "now" to now
    ).map(::toLink)

    /** True if the project found the file of the attachment on its tracker */
    suspend fun isRegistered(projectId: String, attachmentId: String): Boolean = database.query(
        "MATCH (l:$SYNC_LINK {attachmentKey: ${'$'}key, owned: false}) RETURN l.key",
        "key" to attachmentKey(projectId, attachmentId)
    ).isNotEmpty()

    /**
     * True if the attachment belongs to an issue in the scope of the project (the one of
     * `SyncAccessService.checkIssueInScope`)
     *
     * @param issueId only this issue counts, null = any
     */
    suspend fun isInScope(projectId: String, attachmentId: String, issueId: String?): Boolean =
        inIssue(projectId, listOf(attachmentId), issueId).isNotEmpty()

    /** Those of [attachmentIds] for which [isInScope] is true */
    suspend fun inIssue(projectId: String, attachmentIds: List<String>, issueId: String?): List<String> = database.query(
        """
        MATCH (a:Attachment)<-[:${Issue.ATTACHMENT}]-(i:Issue)
        WHERE a.id IN ${'$'}ids AND (${'$'}issue IS NULL OR i.id = ${'$'}issue) AND (
            EXISTS {
                MATCH (:IMSProject {id: ${'$'}project})-[:SYNCS_TO|${IMSProject.SYNC_SCOPE}]-(:Trackable)-[:ISSUE]->(i)
            } OR EXISTS {
                MATCH (l:${SyncGraph.LINK} {nodeId: i.id})
                WHERE l.projectId = ${'$'}project AND l.kind = 'ISSUE' AND l.state <> 'TOMBSTONE'
            }
        ) RETURN DISTINCT a.id AS id
        """, "ids" to attachmentIds, "project" to projectId, "issue" to issueId
    ).map { it["id"] as String }

    /**
     * True if the project knows the attachment as a file of the tracker, or [refKey] as another attachment: then it
     * cannot be linked as an upload with this key
     */
    suspend fun isTaken(projectId: String, attachmentId: String, refKey: String?): Boolean = database.query(
        """
        MATCH (l:$SYNC_LINK) WHERE l.attachmentKey = ${'$'}attachmentKey AND NOT l.owned
            OR l.key = ${'$'}key AND l.attachmentKey <> ${'$'}attachmentKey
        RETURN l.key
        """,
        "attachmentKey" to attachmentKey(projectId, attachmentId), "key" to refKey?.let { key(projectId, it) }
    ).isNotEmpty()

    /** Creates or replaces the link of an upload */
    suspend fun upsert(input: SyncAttachmentLinkInput): SyncAttachmentLink = database.query(
        """
        MATCH (a:Attachment {id: ${'$'}id})
        MERGE (l:$SYNC_LINK {attachmentKey: ${'$'}attachmentKey})
        ON CREATE SET l.projectId = ${'$'}project, l.owned = true, l.createdAt = datetime()
        SET l += ${'$'}values, l.updatedAt = datetime()
        MERGE (l)-[:$SYNC_LINK_ATTACHMENT]->(a)
        RETURN l {.*} AS link, a {.*} AS attachment
        """,
        "id" to input.attachmentId, "project" to input.projectId,
        "attachmentKey" to attachmentKey(input.projectId, input.attachmentId),
        "values" to mapOf(
            "key" to input.ref?.let { key(input.projectId, it.key) },
            "refKey" to input.ref?.key, "refAddress" to input.ref?.address, "state" to input.state.name,
            "reason" to input.reason?.name, "retryAt" to input.retryAt,
            "issueId" to input.issue?.id, "issueNumber" to input.issue?.number
        )
    ).single().let(::toLink)

    private fun toLink(record: Map<String, Any?>): SyncAttachmentLink {
        @Suppress("UNCHECKED_CAST")
        val l = record["link"] as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val a = record["attachment"] as Map<String, Any?>
        return SyncAttachmentLink(
            projectId = l["projectId"] as String,
            attachment = SyncAttachmentInfo(
                id = a["id"] as String,
                name = a["name"] as String,
                state = AttachmentState.valueOf(a["state"] as String),
                reason = reason(a["reason"]),
                contentType = a["contentType"] as String?,
                size = a["size"]?.toString(),
                sha256 = a["sha256"] as String?,
                sourceUrl = a["sourceUrl"] as String?
            ),
            ref = (l["refKey"] as String?)?.let { SyncNativeAttachmentRef(it, l["refAddress"] as String) },
            state = AttachmentLinkState.valueOf(l["state"] as String),
            owned = l["owned"] as Boolean,
            reason = reason(l["reason"]),
            retryAt = SyncStore.toOffsetDateTime(l["retryAt"]),
            issue = (l["issueId"] as String?)?.let { SyncNativeIssueKey(it, l["issueNumber"] as String) }
        )
    }

    private fun reason(value: Any?): SyncAttachmentReason? = (value as String?)?.let(SyncAttachmentReason::valueOf)

    private fun key(projectId: String, refKey: String): String =
        "$projectId|${MessageDigest.getInstance("SHA-256").digest(refKey.toByteArray()).toHexString()}"

    private fun attachmentKey(projectId: String, attachmentId: String) = "$projectId|$attachmentId"
}
