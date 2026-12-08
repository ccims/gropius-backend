package gropius.dto.input.sync

import com.expediagroup.graphql.generator.annotations.GraphQLDescription
import gropius.dto.input.common.Input

@GraphQLDescription("Input for the acknowledgeSyncNotification mutation")
class AcknowledgeSyncNotificationInput(
    @GraphQLDescription("The id of the SyncNotification to acknowledge")
    val id: String
) : Input()
