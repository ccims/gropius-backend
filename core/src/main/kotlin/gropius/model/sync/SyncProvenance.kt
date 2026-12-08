package gropius.model.sync

import com.expediagroup.graphql.generator.annotations.GraphQLDescription

/**
 * Kind of provenance of an Issue, TimelineItem or Comment body.
 */
@GraphQLDescription("Where an Issue, TimelineItem or Comment body originates from.")
enum class ProvenanceKind {
    @GraphQLDescription("Made by a user (or API client other than a sync) in this Gropius instance.")
    LOCAL,

    @GraphQLDescription("Written by a sync service, imported from an IMSProject.")
    IMPORTED
}

/**
 * Provenance information, derived from the `provenance*` properties of a node.
 *
 * @param kind LOCAL or IMPORTED
 * @param projectId the id of the IMSProject the item was imported from (IMPORTED only)
 * @param nativeId the id of the native item/event on the IMS (IMPORTED only, if known)
 * @param hops number of sync hops of the source item (0 = original)
 */
@GraphQLDescription("Provenance of an Issue, TimelineItem or Comment body, maintained by the sync (api-sync).")
class SyncProvenance(
    @GraphQLDescription("LOCAL or IMPORTED")
    val kind: ProvenanceKind,
    @GraphQLDescription("Id of the IMSProject this was imported from (IMPORTED only)")
    val projectId: String?,
    @GraphQLDescription("Native id of the source item / event on the IMS (IMPORTED only, if known)")
    val nativeId: String?,
    @GraphQLDescription("Hops of the source item, 0 for an original")
    val hops: Int
) {
    companion object {
        /**
         * Creates the provenance from the raw stored properties
         *
         * @param kind stored kind, `null` means LOCAL
         * @param projectId stored project id
         * @param nativeId stored native id
         * @param hops stored hops
         * @return the provenance
         */
        fun fromStored(kind: String?, projectId: String?, nativeId: String?, hops: Int?): SyncProvenance {
            return if (kind == ProvenanceKind.IMPORTED.name) {
                SyncProvenance(ProvenanceKind.IMPORTED, projectId, nativeId, hops ?: 0)
            } else {
                SyncProvenance(ProvenanceKind.LOCAL, null, null, 0)
            }
        }
    }
}

/**
 * Labels / relationship types of plain (non-GraphGlue) sync nodes in Neo4j.
 * These nodes are managed with Cypher by core ([gropius.service.sync.SyncChangeService]) and api-sync.
 */
object SyncGraph {
    /** Singleton node holding the global change counter (`value`) */
    const val COUNTER = "GropiusSyncCounter"

    /** Singleton node holding the instance id */
    const val INSTANCE = "GropiusSyncInstance"

    /** Tombstone of a hard deleted Issue */
    const val TOMBSTONE = "SyncTombstone"

    /** Mapping of a Gropius node (Issue / IssueComment) to a native item in an IMSProject */
    const val LINK = "SyncLink"

    /** SyncLink -> IMSProject */
    const val LINK_PROJECT = "SYNC_LINK_PROJECT"

    /** SyncLink -> linked node */
    const val LINK_NODE = "SYNC_LINK_NODE"

    /** Opaque per-IMSProject key/value state */
    const val STATE = "SyncState"

    /** Notification of a sync service */
    const val NOTIFICATION = "SyncNotification"

    /** SyncNotification -> IMSProject / Issue */
    const val NOTIFICATION_TARGET = "SYNC_NOTIFICATION_TARGET"

    /** IMS type registry entry, e.g. `github` */
    const val IMS_TYPE = "SyncImsType"

    /** SyncImsType -> IMSTemplate */
    const val IMS_TYPE_TEMPLATE = "SYNC_IMS_TYPE_TEMPLATE"
}
