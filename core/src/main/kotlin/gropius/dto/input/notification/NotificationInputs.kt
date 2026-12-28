package gropius.dto.input.notification

import com.expediagroup.graphql.generator.annotations.GraphQLDescription
import com.expediagroup.graphql.generator.execution.OptionalInput
import com.expediagroup.graphql.generator.scalars.ID
import gropius.dto.input.common.Input
import gropius.dto.input.ifPresent
import gropius.model.notification.NotificationKind
import gropius.model.notification.NotificationLevel
import gropius.model.notification.NotificationReason
import gropius.model.notification.NotificationState
import gropius.model.notification.NotificationTopic
import java.time.OffsetDateTime

@GraphQLDescription("Filter for the notifications of the current user, all conditions must match")
class UserNotificationFilterInput(
    @GraphQLDescription("The state is one of these, by default UNREAD or READ")
    val states: OptionalInput<List<NotificationState>?>,
    @GraphQLDescription("The reason is one of these")
    val reasons: OptionalInput<List<NotificationReason>?>,
    @GraphQLDescription("The kind is one of these")
    val kinds: OptionalInput<List<NotificationKind>?>,
    @GraphQLDescription("The title of the Issue or the name of an IMSProject contains this text, ignoring case")
    val search: OptionalInput<String?>
)

@GraphQLDescription("Input for the updateNotifications mutation")
class UpdateNotificationsInput(
    @GraphQLDescription("Ids of the notifications to change, at most 1000. Others than the own ones are ignored.")
    val ids: List<String>,
    @GraphQLDescription("The new state")
    val state: NotificationState
) : Input() {

    override fun validate() {
        super.validate()
        require(ids.size <= 1000) { "At most 1000 notifications can be changed at once" }
    }
}

@GraphQLDescription("Input for the markAllNotificationsRead mutation")
class MarkAllNotificationsReadInput(
    @GraphQLDescription("Only notifications which were last updated until then, so that newer ones are not missed")
    val until: OffsetDateTime
) : Input()

@GraphQLDescription("Input for the markIssueNotificationsRead mutation")
class MarkIssueNotificationsReadInput(
    @GraphQLDescription("The id of the Issue")
    val issue: ID
) : Input()

@GraphQLDescription("Input for the updateNotificationSetting mutation")
class UpdateNotificationSettingInput(
    @GraphQLDescription("The id of a Component, Project, IMS, IMSProject or Issue")
    val target: ID,
    @GraphQLDescription(
        """The new level, null removes the own setting. For Issues only IGNORE and ALL are possible."""
    )
    val level: NotificationLevel?,
    @GraphQLDescription("The topics, required for CUSTOM and only allowed there")
    val topics: OptionalInput<List<NotificationTopic>?>
) : Input() {

    override fun validate() {
        super.validate()
        var chosen = emptyList<NotificationTopic>()
        topics.ifPresent { chosen = it.orEmpty() }
        require((level == NotificationLevel.CUSTOM) == chosen.isNotEmpty()) {
            "Topics are required for the level CUSTOM and not allowed for others"
        }
    }
}
