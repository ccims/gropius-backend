package gropius.model.notification

import com.expediagroup.graphql.generator.annotations.GraphQLDescription

@GraphQLDescription("The last thing that happened in a UserNotification")
enum class NotificationKind {
    @GraphQLDescription("An Issue was created, or added to another Trackable")
    NEW_ISSUE,

    @GraphQLDescription("Somebody commented")
    COMMENT,

    @GraphQLDescription("The state of the Issue changed")
    STATE_CHANGE,

    @GraphQLDescription("The user was assigned")
    ASSIGNMENT,

    @GraphQLDescription("The user was mentioned in an edited text")
    MENTION,

    @GraphQLDescription("The sync has a problem, see syncCode")
    SYNC_PROBLEM
}

/**
 * Why a user is notified. The first ones are stronger: of several reasons the first is shown.
 */
@GraphQLDescription("Why the user got a UserNotification")
enum class NotificationReason {
    @GraphQLDescription("The user was mentioned with @username")
    MENTIONED,

    @GraphQLDescription("The user is assigned to the Issue")
    ASSIGNED,

    @GraphQLDescription("The user created the Issue")
    AUTHOR,

    @GraphQLDescription("The user participated in the Issue")
    PARTICIPATING,

    @GraphQLDescription("The user requested the sync action")
    REQUESTED,

    @GraphQLDescription("The user manages the IMSProject, or the sync uses an account of the user")
    RESPONSIBLE,

    @GraphQLDescription("The user watches the Issue, the Trackable, the IMS or the IMSProject")
    WATCHING
}

@GraphQLDescription("State of a UserNotification")
enum class NotificationState {
    @GraphQLDescription("New")
    UNREAD,

    @GraphQLDescription("Read, still in the inbox")
    READ,

    @GraphQLDescription("No longer in the inbox. A new event brings it back.")
    DONE
}

@GraphQLDescription("What a user wants to be notified about")
enum class NotificationLevel {
    @GraphQLDescription("Nothing")
    IGNORE,

    @GraphQLDescription("Only what concerns the user: mentions, assignments, Issues they participate in, sync problems they are responsible for")
    PARTICIPATING,

    @GraphQLDescription("As PARTICIPATING, and everything about the chosen topics")
    CUSTOM,

    @GraphQLDescription("Everything")
    ALL
}

@GraphQLDescription("Topics a user can choose with the level CUSTOM")
enum class NotificationTopic {
    @GraphQLDescription("New Issues, for Components and Projects")
    NEW_ISSUES,

    @GraphQLDescription("Comments, for Components and Projects")
    COMMENTS,

    @GraphQLDescription("Changes of the state, for Components and Projects")
    STATE_CHANGES,

    @GraphQLDescription("The sync does not work or was not set up correctly, for IMSs and IMSProjects")
    SYNC_FAILURES,

    @GraphQLDescription("Single Issues cannot be synced completely, for IMSs and IMSProjects")
    SYNC_ISSUES
}

@GraphQLDescription("Kind of a NotificationPlace")
enum class NotificationPlaceKind(internal val label: String) {
    COMPONENT("Component"),
    PROJECT("Project"),
    IMS("IMS"),
    IMS_PROJECT("IMSProject"),
    ISSUE("Issue")
}
