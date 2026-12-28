package gropius.schema.query

import com.expediagroup.graphql.generator.annotations.GraphQLDescription
import com.expediagroup.graphql.generator.scalars.ID
import com.expediagroup.graphql.server.operations.Query
import graphql.schema.DataFetchingEnvironment
import gropius.authorization.gropiusAuthorizationContext
import gropius.dto.input.notification.UserNotificationFilterInput
import gropius.model.notification.NotificationSetting
import gropius.model.notification.NotificationSettingPage
import gropius.model.notification.UserNotificationPage
import gropius.service.notification.NotificationService
import org.springframework.stereotype.Component

/**
 * Contains all notification-related queries. All are about the current user.
 *
 * @param notificationService used to read the inbox and the settings
 */
@Component
class NotificationQueries(private val notificationService: NotificationService) : Query {

    @GraphQLDescription("The notifications of the current user, latest first")
    suspend fun notifications(
        @GraphQLDescription("Filter for the notifications, by default those in the inbox (UNREAD and READ)")
        filter: UserNotificationFilterInput?,
        @GraphQLDescription("Maximum number of notifications, 25 by default, at most 100")
        first: Int?,
        @GraphQLDescription("Number of notifications to skip")
        skip: Int?,
        dfe: DataFetchingEnvironment
    ): UserNotificationPage =
        notificationService.notifications(dfe.gropiusAuthorizationContext, filter, first ?: 25, skip ?: 0)

    @GraphQLDescription("Number of unread notifications of the current user, at most 100: this means 100 or more")
    suspend fun unreadNotificationCount(dfe: DataFetchingEnvironment): Int =
        notificationService.unreadCount(dfe.gropiusAuthorizationContext)

    @GraphQLDescription("What the current user is notified about for a node. Requires READ on it.")
    suspend fun notificationSetting(
        @GraphQLDescription("The id of a Component, Project, IMS, IMSProject or Issue")
        target: ID,
        dfe: DataFetchingEnvironment
    ): NotificationSetting = notificationService.setting(dfe.gropiusAuthorizationContext, target.value)

    @GraphQLDescription("All nodes with an own setting of the current user, ordered by name")
    suspend fun notificationSettings(
        @GraphQLDescription("The name contains this text, ignoring case")
        search: String?,
        @GraphQLDescription("Maximum number of settings, 25 by default, at most 100")
        first: Int?,
        @GraphQLDescription("Number of settings to skip")
        skip: Int?,
        dfe: DataFetchingEnvironment
    ): NotificationSettingPage =
        notificationService.settings(dfe.gropiusAuthorizationContext, search, first ?: 25, skip ?: 0)
}
