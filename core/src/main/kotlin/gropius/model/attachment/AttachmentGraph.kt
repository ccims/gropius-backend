package gropius.model.attachment

import gropius.model.issue.Issue

/**
 * Names in the graph around [Attachment] that are used in Cypher only. [Attachment] is never saved again after its
 * creation: all later changes are made in Cypher, under a lock on the node.
 *
 * ```
 * (i:Issue)-[:ATTACHMENT {unreferencedSince}]->(a:Attachment)-[:UPLOADED_BY]->(:GropiusUser)
 * (a)-[:_ATTACHMENT {READ: true}]->(i)
 * (:Body|IssueComment)-[:ATTACHMENT_REFERENCE {allowed}]->(a)
 * (:SyncAttachmentLink {projectId, owned, state})-[:SYNC_ATTACHMENT]->(a)
 * ```
 */
object AttachmentGraph {

    /**
     * Attachment -> Issue, with a property for each permission the Attachment gets from the Issue. GraphGlue creates it
     * together with [Issue.ATTACHMENT] when it saves the relationship itself, and only follows this one when it checks
     * permissions. So both have to be created and deleted together.
     */
    const val ACCESS = "_${Issue.ATTACHMENT}"

    /**
     * Text -> every Attachment it refers to, as of its last write. `allowed` = the writer who added the reference was
     * allowed to use the Attachment; only then the Attachment is bound to the Issue. References which were refused are
     * kept, too: otherwise the next writer of the text (e.g. an admin who corrects a typo) would bind them.
     */
    const val REFERENCE = "ATTACHMENT_REFERENCE"

    /** Link of an Attachment in an IMSProject, written by api-sync. Properties: `projectId`, `owned`, `state`, ... */
    const val SYNC_LINK = "SyncAttachmentLink"

    /** SyncAttachmentLink -> Attachment */
    const val SYNC_LINK_ATTACHMENT = "SYNC_ATTACHMENT"

    /** Attachment: true once a text referred to it */
    const val EVER_REFERENCED = "everReferenced"

    /** Attachment: when a missing content may be fetched again */
    const val RETRY_AT = "retryAt"

    /** Attachment: since when it is REMOVED */
    const val REMOVED_AT = "removedAt"

    /**
     * Attachment: id of the user who removed it. It is REMOVED for good then: nothing may bring its content back, although
     * a tracker may still have it. Without this property it is REMOVED because nothing used it.
     */
    const val REMOVED_BY = "removedBy"

    /** Attachment: the object of a REMOVED Attachment was deleted */
    const val CONTENT_REMOVED = "contentRemoved"

    /** Attachment: until when only the request that set it may write the object */
    const val STORING_UNTIL = "storingUntil"

    /** Attachment: size of the content the request that set [STORING_UNTIL] is going to write */
    const val RESERVED_SIZE = "reservedSize"

    /** Attachment: when its content was stored */
    const val STORED_AT = "storedAt"

    /** Single nodes with the property `key`: `objects` (state of the clean-up) and `limits` (only a lock) */
    const val CLEANUP = "AttachmentCleanup"

    /** Property `id`: a token this database gave to uploads, and does not use any more */
    const val TOKEN = "AttachmentToken"

    /**
     * Properties `id`, `at`: an upload that was given up and whose Attachment was deleted. The storage may still complete
     * it. Nobody ever got the id, so an object with it is of no use, whichever database looks at it.
     */
    const val DISCARDED = "AttachmentDiscarded"

    /** An object in the storage without an Attachment, and since when it is known to be one */
    const val UNKNOWN_OBJECT = "AttachmentUnknownObject"

    /** Written and removed again, to take the write lock on a node */
    const val LOCK = "_lock"
}
