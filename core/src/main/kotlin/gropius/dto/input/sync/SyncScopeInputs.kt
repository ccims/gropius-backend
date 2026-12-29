package gropius.dto.input.sync

import com.expediagroup.graphql.generator.annotations.GraphQLDescription
import com.expediagroup.graphql.generator.scalars.ID
import gropius.dto.input.common.Input

@GraphQLDescription("Input for the addTrackableToSyncScope mutation")
class AddTrackableToSyncScopeInput(
    @GraphQLDescription("The id of the IMSProject")
    val imsProject: ID,
    @GraphQLDescription("The id of the Trackable to add; must not be the Trackable of the IMSProject")
    val trackable: ID
) : Input()

@GraphQLDescription("Input for the removeTrackableFromSyncScope mutation")
class RemoveTrackableFromSyncScopeInput(
    @GraphQLDescription("The id of the IMSProject")
    val imsProject: ID,
    @GraphQLDescription("The id of the Trackable to remove")
    val trackable: ID
) : Input()
