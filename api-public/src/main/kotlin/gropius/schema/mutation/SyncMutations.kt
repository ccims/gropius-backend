package gropius.schema.mutation

import com.expediagroup.graphql.generator.annotations.GraphQLDescription
import com.expediagroup.graphql.server.operations.Mutation
import graphql.schema.DataFetchingEnvironment
import gropius.authorization.gropiusAuthorizationContext
import gropius.dto.input.sync.AcknowledgeSyncNotificationInput
import gropius.dto.input.sync.AddTrackableToSyncScopeInput
import gropius.dto.input.sync.CancelSyncActionInput
import gropius.dto.input.sync.RemoveTrackableFromSyncScopeInput
import gropius.dto.input.sync.RequestSyncActionInput
import gropius.graphql.AutoPayloadType
import gropius.model.architecture.IMSProject
import gropius.model.sync.SyncAction
import gropius.model.sync.SyncNotification
import gropius.service.sync.SyncActionService
import gropius.service.sync.SyncReadService
import gropius.service.sync.SyncScopeService
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

/**
 * Contains all sync-related mutations of the public API (the sync data itself is written by api-sync)
 *
 * @param syncReadService used to acknowledge sync notifications
 * @param syncScopeService used to change the sync scope of IMSProjects
 * @param syncActionService used to request / cancel sync actions
 */
@Component
@Transactional(propagation = Propagation.REQUIRES_NEW)
class SyncMutations(
    private val syncReadService: SyncReadService,
    private val syncScopeService: SyncScopeService,
    private val syncActionService: SyncActionService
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

    @GraphQLDescription(
        """Adds a Trackable to the sync scope of an IMSProject: the sync then also syncs the issues of that Trackable.
        Requires MANAGE_IMS on the Trackable of the IMSProject and MANAGE_IMS and EXPORT_ISSUES on the added Trackable.
        Adding a Trackable which is already in scope does nothing."""
    )
    @AutoPayloadType("The updated IMSProject")
    suspend fun addTrackableToSyncScope(
        @GraphQLDescription("Defines the IMSProject and the Trackable")
        input: AddTrackableToSyncScopeInput, dfe: DataFetchingEnvironment
    ): IMSProject {
        return syncScopeService.addTrackableToSyncScope(dfe.gropiusAuthorizationContext, input)
    }

    @GraphQLDescription(
        """Removes a Trackable from the sync scope of an IMSProject. Requires MANAGE_IMS on the Trackable of the
        IMSProject or on the removed Trackable. Issues of the Trackable keep their sync links but are no longer synced
        (unless they are on another Trackable of the scope). Removing a Trackable which is not in scope does nothing."""
    )
    @AutoPayloadType("The updated IMSProject")
    suspend fun removeTrackableFromSyncScope(
        @GraphQLDescription("Defines the IMSProject and the Trackable")
        input: RemoveTrackableFromSyncScopeInput, dfe: DataFetchingEnvironment
    ): IMSProject {
        return syncScopeService.removeTrackableFromSyncScope(dfe.gropiusAuthorizationContext, input)
    }

    @GraphQLDescription(
        """Requests an operator action of an IMSProject (state PENDING), executed by the sync engine at the start of its
        next cycle. Requires MANAGE_IMS on the Trackable of the IMSProject."""
    )
    @AutoPayloadType("The requested SyncAction")
    suspend fun requestSyncAction(
        @GraphQLDescription("Defines the action")
        input: RequestSyncActionInput, dfe: DataFetchingEnvironment
    ): SyncAction {
        return syncActionService.request(dfe.gropiusAuthorizationContext, input)
    }

    @GraphQLDescription(
        """Cancels a PENDING sync action (error if it is not PENDING any more). Requires MANAGE_IMS on the Trackable of
        the IMSProject of the action."""
    )
    @AutoPayloadType("The cancelled SyncAction")
    suspend fun cancelSyncAction(
        @GraphQLDescription("Defines the action to cancel")
        input: CancelSyncActionInput, dfe: DataFetchingEnvironment
    ): SyncAction {
        return syncActionService.cancel(dfe.gropiusAuthorizationContext, input)
    }
}
