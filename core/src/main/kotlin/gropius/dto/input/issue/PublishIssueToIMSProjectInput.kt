package gropius.dto.input.issue

import com.expediagroup.graphql.generator.annotations.GraphQLDescription
import com.expediagroup.graphql.generator.scalars.ID
import gropius.dto.input.common.Input

@GraphQLDescription("Input for the publishIssueToIMSProject and unpublishIssueFromIMSProject mutations")
class PublishIssueToIMSProjectInput(
    @GraphQLDescription("The id of the Issue to (un)publish")
    val issue: ID,
    @GraphQLDescription("The id of the IMSProject the Issue is (un)published to")
    val imsProject: ID
) : Input()
