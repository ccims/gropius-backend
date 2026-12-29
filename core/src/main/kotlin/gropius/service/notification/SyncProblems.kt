package gropius.service.notification

import gropius.model.notification.NotificationTopic

/** Who is told about a problem of a single Issue, besides those who manage the IMSProject */
enum class IssueAudience {
    /** Nobody */
    NONE,

    /** Who made the last change in Gropius */
    LAST_CHANGE,

    /** Who changed the state in Gropius last */
    LAST_STATE_CHANGE,

    /** Everybody who participates */
    PARTICIPANTS
}

/**
 * The problems of the sync users are told about. Most are codes of SyncNotifications, see the documentation of the sync.
 * Other codes are only shown on the Sync page: brakes that work as configured, information, and what nobody can act on.
 *
 * @param topic the topic for users who watch the IMS or the IMSProject
 * @param perIMS true if one entry is enough for all IMSProjects of an IMS, because they usually fail together
 * @param audience who is told about the Issue
 * @param isFact true if there is a SyncNotification for it
 */
enum class SyncProblem(
    val topic: NotificationTopic, val perIMS: Boolean = false, val audience: IssueAudience = IssueAudience.NONE,
    val isFact: Boolean = true
) {
    AUTH_FAILED(NotificationTopic.SYNC_FAILURES, perIMS = true),
    CONFIG_INVALID(NotificationTopic.SYNC_FAILURES),
    MAPPING_INVALID(NotificationTopic.SYNC_FAILURES),
    PROJECT_MOVED(NotificationTopic.SYNC_FAILURES),
    PROJECT_IDENTITY_CHANGED(NotificationTopic.SYNC_FAILURES),
    INCOMING_CURSOR_REJECTED(NotificationTopic.SYNC_FAILURES),
    TRUSTED_ACCOUNT_CHANGED(NotificationTopic.SYNC_FAILURES),

    PROJECTION_LABEL_CHANGED(NotificationTopic.SYNC_ISSUES),
    PROJECTION_CONFLICT(NotificationTopic.SYNC_ISSUES),
    PROJECTION_INVALID(NotificationTopic.SYNC_ISSUES),
    SECTION_INVALID(NotificationTopic.SYNC_ISSUES),
    TEMPLATE_UNMAPPED(NotificationTopic.SYNC_ISSUES),
    CREATE_UNRESOLVED(NotificationTopic.SYNC_ISSUES),
    STATE_TRANSITION_REFUSED(NotificationTopic.SYNC_ISSUES, audience = IssueAudience.LAST_STATE_CHANGE),
    WRITE_REJECTED(NotificationTopic.SYNC_ISSUES, audience = IssueAudience.LAST_CHANGE),
    EDITS_DIVERGED(NotificationTopic.SYNC_ISSUES, audience = IssueAudience.PARTICIPANTS),
    NATIVE_DELETED(NotificationTopic.SYNC_ISSUES, audience = IssueAudience.PARTICIPANTS),

    /** No cycle of the IMSProject succeeded for some time */
    SYNC_FAILING(NotificationTopic.SYNC_FAILURES, perIMS = true, isFact = false),

    /** No IMSProject of this type of IMS had a cycle for some time: the sync service does not run */
    SYNC_STALE(NotificationTopic.SYNC_FAILURES, perIMS = true, isFact = false);

    companion object {
        /** A sync action failed, only told to who requested it */
        const val ACTION_FAILED = "SYNC_ACTION_FAILED"

        /** The problems with a SyncNotification */
        val facts: List<SyncProblem> = entries.filter { it.isFact }

        /** Condition that the sync uses an account of the GropiusUser [user] for the IMS [ims] */
        fun ownsAccount(ims: String, user: String): String =
            "EXISTS { MATCH ($ims)-[:USER]->(account:IMSUser)-[:GROPIUS_USER]->($user) " +
                    "WHERE $ims.`templatedFields.sync-user` = '\"' + account.id + '\"' }"
    }
}
