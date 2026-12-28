package gropius.schema.mutation

import com.expediagroup.graphql.generator.annotations.GraphQLDescription
import com.expediagroup.graphql.server.operations.Mutation
import graphql.schema.DataFetchingEnvironment
import gropius.authorization.gropiusAuthorizationContext
import gropius.dto.input.notification.MarkAllNotificationsReadInput
import gropius.dto.input.notification.MarkIssueNotificationsReadInput
import gropius.dto.input.notification.UpdateNotificationSettingInput
import gropius.dto.input.notification.UpdateNotificationsInput
import gropius.graphql.AutoPayloadType
import gropius.model.notification.NotificationSetting
import gropius.service.notification.NotificationService
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

/**
 * Contains all notification-related mutations. All are about the current user.
 *
 * @param notificationService used to change the inbox and the settings
 */
@Component
@Transactional(propagation = Propagation.REQUIRES_NEW)
class NotificationMutations(private val notificationService: NotificationService) : Mutation {

    @GraphQLDescription("Changes the state of notifications of the current user")
    @AutoPayloadType("Number of unread notifications afterwards, at most 100: this means 100 or more", "unreadCount")
    suspend fun updateNotifications(
        @GraphQLDescription("Defines the notifications and the new state")
        input: UpdateNotificationsInput, dfe: DataFetchingEnvironment
    ): Int = notificationService.update(dfe.gropiusAuthorizationContext, input)

    @GraphQLDescription("Marks all notifications of the current user as read")
    @AutoPayloadType("Number of unread notifications afterwards, at most 100: this means 100 or more", "unreadCount")
    suspend fun markAllNotificationsRead(
        @GraphQLDescription("Defines until when")
        input: MarkAllNotificationsReadInput, dfe: DataFetchingEnvironment
    ): Int = notificationService.markAllRead(dfe.gropiusAuthorizationContext, input)

    @GraphQLDescription("Marks all notifications of the current user about an Issue as read")
    @AutoPayloadType("Number of unread notifications afterwards, at most 100: this means 100 or more", "unreadCount")
    suspend fun markIssueNotificationsRead(
        @GraphQLDescription("Defines the Issue")
        input: MarkIssueNotificationsReadInput, dfe: DataFetchingEnvironment
    ): Int = notificationService.markIssueRead(dfe.gropiusAuthorizationContext, input)

    @GraphQLDescription("Changes what the current user is notified about for a node. Requires READ on it.")
    @AutoPayloadType("The setting that is used now")
    suspend fun updateNotificationSetting(
        @GraphQLDescription("Defines the node and the setting")
        input: UpdateNotificationSettingInput, dfe: DataFetchingEnvironment
    ): NotificationSetting = notificationService.updateSetting(dfe.gropiusAuthorizationContext, input)
}
