package gropius.model.notification

import com.expediagroup.graphql.generator.annotations.GraphQLDescription
import gropius.model.user.User
import java.time.OffsetDateTime

@GraphQLDescription("Something a user can be notified about, only with what is needed to show and open it")
class NotificationPlace(
    @GraphQLDescription("Id of the node")
    val id: String,
    @GraphQLDescription("Kind of the node")
    val kind: NotificationPlaceKind,
    @GraphQLDescription("Name of the node, title of an Issue")
    val name: String,
    @GraphQLDescription(
        """Where the node can be opened: a Component or Project for an Issue; the IMS for an IMSProject, or its Trackable
        if the user cannot read the IMS. Null for other nodes."""
    )
    val parent: NotificationPlace? = null
)

@GraphQLDescription("The Issue of a UserNotification")
class NotificationIssue(
    @GraphQLDescription("Id of the Issue")
    val id: String,
    @GraphQLDescription("Title of the Issue")
    val title: String,
    @GraphQLDescription("True if the Issue is open")
    val isOpen: Boolean,
    @GraphQLDescription("Name of the state")
    val stateName: String,
    @GraphQLDescription("Icon path of the type")
    val iconPath: String,
    @GraphQLDescription("A Component or Project of the Issue the user can read")
    val trackable: NotificationPlace?
)

@GraphQLDescription(
    """An entry in the inbox of a user. There is one per Issue: new events make it unread again. Problems of the sync have
    their own entries."""
)
class UserNotification(
    @GraphQLDescription("Id of the notification")
    val id: String,
    @GraphQLDescription("The last thing that happened")
    val kind: NotificationKind,
    @GraphQLDescription("Why the user got it, the strongest reason since it was last read")
    val reason: NotificationReason,
    @GraphQLDescription("The state")
    val state: NotificationState,
    @GraphQLDescription("Number of events since it was last read, at least 1")
    val count: Int,
    @GraphQLDescription("When the first event happened")
    val createdAt: OffsetDateTime,
    @GraphQLDescription("When the last event happened")
    val updatedAt: OffsetDateTime,
    @GraphQLDescription("Who caused the last event, null for the sync")
    val actor: User?,
    @GraphQLDescription("The Issue, null for problems of an IMSProject")
    val issue: NotificationIssue?,
    @GraphQLDescription("The first Comment since it was last read, if there is one")
    val commentId: String?,
    @GraphQLDescription("Code of the sync problem, for SYNC_PROBLEM")
    val syncCode: String?,
    @GraphQLDescription(
        """The IMSProjects with the sync problem, for SYNC_PROBLEM. Empty if the account of the user does not work any more
        for the sync, but the user cannot read the IMSProjects."""
    )
    val imsProjects: List<NotificationPlace>,
    @GraphQLDescription("Number of open problems with this code in imsProjects, null if they are not counted")
    val openProblems: Int?,
    @GraphQLDescription("When the sync problem was solved, null if it still exists")
    val resolvedAt: OffsetDateTime?
)

@GraphQLDescription("A part of the inbox")
class UserNotificationPage(
    @GraphQLDescription("The notifications, latest first")
    val nodes: List<UserNotification>,
    @GraphQLDescription("Number of notifications which match the filter")
    val totalCount: Int
)

@GraphQLDescription("What a user is notified about for a node")
class NotificationSetting(
    @GraphQLDescription("The node")
    val target: NotificationPlace,
    @GraphQLDescription("The own setting for the node, null if there is none")
    val ownLevel: NotificationLevel?,
    @GraphQLDescription("The level that is used: the own one, or the one passed on by other nodes, or PARTICIPATING")
    val level: NotificationLevel,
    @GraphQLDescription("The topics that are used, for CUSTOM")
    val topics: List<NotificationTopic>,
    @GraphQLDescription("Nodes the level comes from, if it is not the own one. Only nodes the user can read.")
    val inheritedFrom: List<NotificationPlace>
)

@GraphQLDescription("A part of the notification settings of a user")
class NotificationSettingPage(
    @GraphQLDescription("The settings, ordered by the name of the node")
    val nodes: List<NotificationSetting>,
    @GraphQLDescription("Number of settings which match the search")
    val totalCount: Int
)
