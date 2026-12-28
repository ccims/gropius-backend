package gropius.model.notification

/**
 * Labels and relationship types of the notifications. These are plain nodes, not mapped by GraphGlue.
 */
object NotificationGraph {
    /** `(:UserNotification {id, key, userId, kind, reason, rank, state, count, ...})`, see NotificationWriter */
    const val NOTIFICATION = "UserNotification"

    /** UserNotification -> Issue */
    const val ISSUE = "NOTIFICATION_ISSUE"

    /** UserNotification -> IMSProject */
    const val IMS_PROJECT = "NOTIFICATION_IMS_PROJECT"

    /** GropiusUser -> Component, Project, IMS, IMSProject, Issue, with `level` and `topics` */
    const val SETTING = "NOTIFICATION_SETTING"

    /** Remembers when a job last ran: `{key, runAt}` */
    const val JOB = "NotificationJob"

    /** Since when changes from an IMSProject notify: `{projectId, at}` */
    const val SYNC_START = "NotificationSyncStart"
}
