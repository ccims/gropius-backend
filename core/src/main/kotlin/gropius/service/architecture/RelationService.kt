package gropius.service.architecture

import com.expediagroup.graphql.generator.scalars.ID
import gropius.authorization.GropiusAuthorizationContext
import gropius.dto.input.architecture.BulkCreateRelationInput
import gropius.dto.input.architecture.CreateRelationInput
import gropius.dto.input.architecture.UpdateRelationInput
import gropius.dto.input.common.DeleteNodeInput
import gropius.dto.input.ifPresent
import gropius.dto.input.isPresent
import gropius.model.architecture.*
import gropius.model.template.RelationTemplate
import gropius.model.user.permission.ComponentPermission
import gropius.model.user.permission.NodePermission
import gropius.repository.architecture.InterfacePartRepository
import gropius.repository.architecture.RelationPartnerRepository
import gropius.repository.architecture.RelationRepository
import gropius.repository.common.NodeRepository
import gropius.repository.findById
import gropius.repository.template.RelationTemplateRepository
import gropius.service.NodeBatchUpdateContext
import gropius.service.common.NodeService
import gropius.service.template.TemplateService
import gropius.service.template.TemplatedNodeService
import io.github.graphglue.authorization.Permission
import io.github.graphglue.model.property.NodeCache
import org.springframework.stereotype.Service

/**
 * Service for [Relation]s. Provides functions to create, update and delete
 *
 * @param repository the associated repository used for CRUD functionality
 * @param relationPartnerRepository used to get start and end of a Relation by id
 * @param relationTemplateRepository used to get the [RelationTemplate] by id
 * @param templatedNodeService service used to update templatedFields
 * @param interfacePartRepository used to get [InterfacePart]s by id
 * @param nodeRepository used to save/delete any node
 */
@Service
class RelationService(
    repository: RelationRepository,
    private val relationPartnerRepository: RelationPartnerRepository,
    private val relationTemplateRepository: RelationTemplateRepository,
    private val templatedNodeService: TemplatedNodeService,
    private val interfacePartRepository: InterfacePartRepository,
    private val nodeRepository: NodeRepository,
    private val templateService: TemplateService
) : NodeService<Relation, RelationRepository>(repository) {

    /**
     * Creates a new [Relation] based on the provided [input]
     * Checks the authorization status
     *
     * @param authorizationContext used to check for the required permission
     * @param input defines the [Relation]
     * @return the saved created [Relation]
     */
    suspend fun createRelation(
        authorizationContext: GropiusAuthorizationContext, input: CreateRelationInput
    ): Relation {
        input.validate()
        return createRelations(authorizationContext, listOf(input)).single()
    }

    /**
     * Creates multiple [Relation]s based on the provided [input]
     * Checks the authorization status
     *
     * @param authorizationContext used to check for the required permission
     * @param input defines the [Relation]s
     * @return the saved created [Relation]s
     */
    suspend fun bulkCreateRelation(
        authorizationContext: GropiusAuthorizationContext, input: BulkCreateRelationInput
    ): List<Relation> {
        input.validate()
        return createRelations(authorizationContext, input.relations)
    }

    /**
     * Creates multiple [Relation]s based on the provided [inputs]
     * Has the same result as creating the [Relation]s one after another, but if possible, the affected part of the
     * graph is only loaded and saved once
     * Checks the authorization status, does not validate the [inputs]
     *
     * @param authorizationContext used to check for the required permission
     * @param inputs define the [Relation]s
     * @return the saved created [Relation]s, in the same order as [inputs]
     */
    private suspend fun createRelations(
        authorizationContext: GropiusAuthorizationContext, inputs: List<CreateRelationInput>
    ): List<Relation> {
        val createdRelations = mutableListOf<Relation>()
        val authorizedStarts = mutableSetOf<ID>()
        val authorizedEnds = mutableSetOf<ID>()
        val remainingInputs = ArrayDeque(inputs)
        while (remainingInputs.isNotEmpty()) {
            val graphUpdater = ComponentGraphUpdater()
            val cache = graphUpdater.cache
            val relationPartners = mutableMapOf<ID, RelationPartner>()
            val templates = mutableMapOf<ID, RelationTemplate>()
            val relations = mutableListOf<Relation>()
            do {
                val input = remainingInputs.removeFirst()
                val start = relationPartners.getOrPut(input.start) {
                    cache.getOrAdd(relationPartnerRepository.findById(input.start))!!
                }
                val end = relationPartners.getOrPut(input.end) {
                    cache.getOrAdd(relationPartnerRepository.findById(input.end))!!
                }
                if (authorizedStarts.add(input.start)) {
                    checkRelationStartAuthorization(start, authorizationContext)
                }
                if (authorizedEnds.add(input.end)) {
                    checkRelationEndAuthorization(end, authorizationContext)
                }
                val template = templates.getOrPut(input.template) {
                    cache.getOrAdd(relationTemplateRepository.findById(input.template))!!
                }
                val relation = createRelation(input, start, end, template, cache)
                graphUpdater.createRelation(relation)
                relations += relation
            } while (remainingInputs.isNotEmpty() && !graphUpdater.hasUpdatedAggregatedIssues)
            createdRelations += graphUpdater.saveAll(relations, nodeRepository)
        }
        return createdRelations
    }

    /**
     * Creates a new [Relation] based on the provided [input]
     * Validates [start], [end] and [template], but does not check the authorization status
     * Does neither save the created [Relation], nor update the graph
     *
     * @param input defines the [Relation]
     * @param start the start of the [Relation]
     * @param end the end of the [Relation]
     * @param template the template of the [Relation]
     * @param cache used to load related nodes
     * @return the created [Relation]
     */
    private suspend fun createRelation(
        input: CreateRelationInput,
        start: RelationPartner,
        end: RelationPartner,
        template: RelationTemplate,
        cache: NodeCache
    ): Relation {
        validateRelationStartAndEnd(start, end, template, cache)
        val templatedFields = templatedNodeService.validateInitialTemplatedFields(template, input)
        val relation = Relation(templatedFields)
        relation.start(cache).value = start
        relation.end(cache).value = end
        input.startParts.ifPresent { parts ->
            relation.startParts(cache) += getInterfaceParts(start, parts).map { cache.getOrAdd(it)!! }
        }
        input.endParts.ifPresent { parts ->
            relation.endParts(cache) += getInterfaceParts(end, parts).map { cache.getOrAdd(it)!! }
        }
        templateService.validateTemplateUsage(template)
        relation.template(cache).value = template
        return relation
    }

    /**
     * Checks that the user has the permission to relate from [start]
     *
     * @param start the start of the [Relation]
     * @param authorizationContext used to check for the required permission
     * @throws IllegalArgumentException if the user is missing the required permission
     */
    private suspend fun checkRelationStartAuthorization(
        start: RelationPartner, authorizationContext: GropiusAuthorizationContext
    ) {
        checkPermission(
            start,
            Permission(ComponentPermission.RELATE_FROM_COMPONENT, authorizationContext),
            "use the specified start in Relations"
        )
    }

    /**
     * Checks that the user has the permission to relate to [end]
     *
     * @param end the end of the [Relation]
     * @param authorizationContext used to check for the required permission
     * @throws IllegalArgumentException if the user is missing the required permission
     */
    private suspend fun checkRelationEndAuthorization(
        end: RelationPartner, authorizationContext: GropiusAuthorizationContext
    ) {
        checkPermission(
            end,
            Permission(NodePermission.READ, authorizationContext),
            "use the specified end in Relations"
        )
    }

    /**
     * Helper used to get [InterfacePart]s based on a list of ids for a [RelationPartner]
     * The [relationPartner] must be a [Interface], if a non-empty list of ids is provided
     * Each [InterfacePart] must be active on the [InterfaceSpecificationVersion] related to the [Interface]
     *
     * @param relationPartner the start/end of the relation
     * @param partIds the ids of the [InterfacePart]s
     * @return the list of queried [InterfacePart]s from the [partIds], empty list if no ids are provided
     * @throws IllegalArgumentException if any validation fails
     */
    private suspend fun getInterfaceParts(
        relationPartner: RelationPartner, partIds: List<ID>
    ): Set<InterfacePart> {
        if (partIds.isNotEmpty()) {
            if (relationPartner !is Interface) {
                throw IllegalArgumentException("InterfaceParts can only be provided if the side of the Relation uses an Interface")
            }
            return partIds.map { interfacePartRepository.findById(it) }.toSet()
        }
        return emptySet()
    }

    /**
     * Validates that a start, end and relationPartner combination is valid
     * This includes checking that a relation is not created in the context of the same [ComponentVersion]
     *
     * @param start the start of the Relation
     * @param end the end of the Relation
     * @param template the template of the Relation
     * @param cache used to load related nodes, if provided
     * @throws IllegalArgumentException if the combination is invalid
     */
    private suspend fun validateRelationStartAndEnd(
        start: RelationPartner, end: RelationPartner, template: RelationTemplate, cache: NodeCache? = null
    ) {
        val startTemplate = start.relationPartnerTemplate(cache)
        val endTemplate = end.relationPartnerTemplate(cache)
        if (template.relationConditions(cache).none { startTemplate in it.from(cache) && endTemplate in it.to(cache) }) {
            throw IllegalArgumentException("No RelationCondition allows the chosen relationTemplate & start & end combination")
        }
        val startComponentVersion = if (start is Interface) {
            start.interfaceDefinition(cache).value.componentVersion(cache).value
        } else {
            start as ComponentVersion
        }
        val endComponentVersion = if (end is Interface) {
            end.interfaceDefinition(cache).value.componentVersion(cache).value
        } else {
            end as ComponentVersion
        }
        if (startComponentVersion == endComponentVersion) {
            throw IllegalArgumentException("A Relation cannot be created in the context of the same ComponentVersion")
        }
    }

    /**
     * Updates a [Relation] based on the provided [input]
     * Checks the authorization status
     *
     * @param authorizationContext used to check for the required permission
     * @param input defines which [Relation] to update and how
     * @return the updated [Relation]
     */
    suspend fun updateRelation(
        authorizationContext: GropiusAuthorizationContext, input: UpdateRelationInput
    ): Relation {
        input.validate()
        val relation = repository.findById(input.id)
        checkPermission(
            relation.start().value,
            Permission(ComponentPermission.RELATE_FROM_COMPONENT, authorizationContext),
            "update the Relation"
        )
        val updateContext = NodeBatchUpdateContext()
        updateRelationTemplate(input, relation, updateContext)
        input.addedStartParts.ifPresent { relation.startParts() += getInterfaceParts(relation.start().value, it) }
        input.addedEndParts.ifPresent { relation.endParts() += getInterfaceParts(relation.end().value, it) }
        input.removedStartParts.ifPresent { relation.startParts() -= getInterfaceParts(relation.start().value, it) }
        input.removedEndParts.ifPresent { relation.endParts() -= getInterfaceParts(relation.end().value, it) }
        templatedNodeService.updateTemplatedFields(relation, input, input.template.isPresent)
        return updateContext.save(relation, nodeRepository)
    }

    /**
     * Updates the template of an [relation], if provided via the [input]
     * Does not check the authorization status
     *
     * @param input defines how to update the template
     * @param relation the [Relation] to update
     * @param updateContext the context used to save the updated nodes
     * @return the updated nodes to save
     */
    private suspend fun updateRelationTemplate(
        input: UpdateRelationInput,
        relation: Relation,
        updateContext: NodeBatchUpdateContext
    ) {
        input.template.ifPresent { templateId ->
            val template = relationTemplateRepository.findById(templateId)
            validateRelationStartAndEnd(relation.start().value, relation.end().value, template)
            templateService.validateTemplateUsage(template)
            relation.template().value = template
            val graphUpdater = ComponentGraphUpdater(updateContext)
            graphUpdater.updateRelationTemplate(relation)
        }
    }

    /**
     * Deletes a [Relation] by id
     * Checks the authorization status
     *
     * @param authorizationContext used to check for the required permission
     * @param input defines which [Relation] to delete
     */
    suspend fun deleteRelation(
        authorizationContext: GropiusAuthorizationContext, input: DeleteNodeInput
    ) {
        input.validate()
        val relation = repository.findById(input.id)
        checkPermission(
            relation.start().value,
            Permission(ComponentPermission.RELATE_FROM_COMPONENT, authorizationContext),
            "delete the Relation"
        )
        val graphUpdater = ComponentGraphUpdater()
        graphUpdater.deleteRelation(relation)
        graphUpdater.save(nodeRepository)
    }

}