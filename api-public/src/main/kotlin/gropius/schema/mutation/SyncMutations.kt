package gropius.schema.mutation

import com.expediagroup.graphql.generator.annotations.GraphQLDescription
import com.expediagroup.graphql.server.operations.Mutation
import graphql.schema.DataFetchingEnvironment
import gropius.authorization.gropiusAuthorizationContext
import gropius.dto.input.sync.AcknowledgeSyncNotificationInput
import gropius.graphql.AutoPayloadType
import gropius.model.sync.SyncNotification
import gropius.service.sync.SyncReadService
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

/**
 * Contains all sync-related mutations of the public API (the sync data itself is written by api-sync)
 *
 * @param syncReadService used to acknowledge sync notifications
 */
@Component
@Transactional(propagation = Propagation.REQUIRES_NEW)
class SyncMutations(
    private val syncReadService: SyncReadService
) : Mutation {

    @GraphQLDescription(
        """Acknowledges (dismisses) a sync notification for all users. Requires MANAGE_IMS on the IMSProject of the
        notification. Acknowledging an acknowledged notification does nothing."""
    )
    @AutoPayloadType("The acknowledged SyncNotification")
    suspend fun acknowledgeSyncNotification(
        @GraphQLDescription("Defines the notification to acknowledge")
        input: AcknowledgeSyncNotificationInput, dfe: DataFetchingEnvironment
    ): SyncNotification {
        return syncReadService.acknowledgeNotification(dfe.gropiusAuthorizationContext, input.id)
    }
}
