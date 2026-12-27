package gropius.dto.input.architecture

import com.expediagroup.graphql.generator.annotations.GraphQLDescription
import com.expediagroup.graphql.generator.annotations.GraphQLType
import com.expediagroup.graphql.generator.execution.OptionalInput
import com.expediagroup.graphql.generator.scalars.ID
import gropius.dto.input.architecture.layout.UpdateLayoutInput
import gropius.dto.input.architecture.layout.UpdateRelationLayoutInput
import gropius.dto.input.architecture.layout.UpdateRelationPartnerLayoutInput

@GraphQLDescription("Input for the updateProject mutation")
class UpdateProjectInput(
    @GraphQLDescription("The default view for the project")
    val defaultView: OptionalInput<ID?>,
    @GraphQLDescription(
        """The new issue propagation rules of the project, replaces all existing rules, null removes them.
        Must be a JSON document of version 1, unknown keys are not allowed.
        At most 256 KiB, 200 rules, 100 schemas, and 2000 filter parts in all rules together.
        Names, titles, characteristics and the fields of a schema are limited, too.
        """
    )
    @GraphQLType("JSON")
    val propagationConfig: OptionalInput<Any?>,
    @GraphQLDescription("Defines the new layout of a set of Relations")
    override val relationLayouts: OptionalInput<List<UpdateRelationLayoutInput>>,
    @GraphQLDescription("Defines the new layout of a set of RelationPartners")
    override val relationPartnerLayouts: OptionalInput<List<UpdateRelationPartnerLayoutInput>>,
) : UpdateTrackableInput(), UpdateLayoutInput {

    override fun validate() {
        super.validate()
        validateLayout()
    }

}