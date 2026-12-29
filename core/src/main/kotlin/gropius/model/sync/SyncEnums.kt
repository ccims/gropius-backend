package gropius.model.sync

import com.expediagroup.graphql.generator.annotations.GraphQLDescription

/*
 * Enums of the sync data (SyncLink / SyncNotification nodes), shared by api-sync (written by sync services) and
 * api-public (read by users). Names and values equal the enums of sync-core's GropiusSyncApi.
 */

@GraphQLDescription("Kind of a SyncLink")
enum class SyncLinkKind { ISSUE, COMMENT }

@GraphQLDescription("Trust of a SyncLink")
enum class SyncLinkTrust {
    @GraphQLDescription("Normal")
    TRUSTED,

    @GraphQLDescription("Joined a family via a marker on a human-authored item: imported, but never pushed outward")
    UNTRUSTED
}

@GraphQLDescription("State of a SyncLink")
enum class SyncLinkState {
    @GraphQLDescription("Synced")
    ACTIVE,

    @GraphQLDescription("Non-canonical copy of a family in this IMSProject (race resolution), not synced")
    DUPLICATE,

    @GraphQLDescription("The native item or the Gropius node was deleted; kept so it is never re-imported / re-created")
    TOMBSTONE,

    @GraphQLDescription("Circuit breaker / hold-down: recognised but not exported until released")
    HELD,

    @GraphQLDescription("Outbound create intent: the native item is being created")
    PENDING
}

@GraphQLDescription("How the identity of an incoming item was determined")
enum class SyncIdentityDecision {
    KNOWN_LINK, MARKER_OWN_PATH, MARKER_TRUSTED, MARKER_UNTRUSTED, OWN_WRITE_ECHO, ECHO_MATCH, NEW_ORIGINAL,
    NEW_SUSPECTED_COPY, CREATED_BY_EXPORT
}

@GraphQLDescription("Severity of a sync notification")
enum class SyncNotificationSeverity { INFO, WARNING, ERROR }
