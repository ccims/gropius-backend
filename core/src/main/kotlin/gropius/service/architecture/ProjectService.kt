package gropius.service.architecture

import gropius.authorization.GropiusAuthorizationContext
import gropius.dto.input.architecture.AddComponentVersionToProjectInput
import gropius.dto.input.architecture.CreateProjectInput
import gropius.dto.input.architecture.RemoveComponentVersionFromProjectInput
import gropius.dto.input.architecture.UpdateProjectInput
import gropius.dto.input.common.DeleteNodeInput
import gropius.dto.input.ifPresent
import gropius.dto.input.isPresent
import gropius.model.architecture.ComponentVersion
import gropius.model.architecture.Project
import gropius.model.architecture.RelationPartner
import gropius.model.architecture.layout.Layout
import gropius.model.user.permission.ComponentPermission
import gropius.model.user.permission.GlobalPermission
import gropius.model.user.permission.NodePermission
import gropius.model.user.permission.ProjectPermission
import gropius.repository.architecture.ComponentVersionRepository
import gropius.repository.architecture.ProjectRepository
import gropius.repository.architecture.ViewRepository
import gropius.repository.findById
import gropius.service.NodeBatchUpdateContext
import gropius.service.user.permission.ProjectPermissionService
import gropius.util.JsonNodeMapper
import gropius.util.propagation.PropagationConfigValidator
import io.github.graphglue.authorization.Permission
import io.github.graphglue.model.Node
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode

/**
 * Service for [Project]s. Provides functions to create, update and delete
 *
 * @param repository the associated repository used for CRUD functionality
 * @param projectPermissionService used to create the initial permission for a created [Project]
 * @param componentVersionRepository used to get [ComponentVersion]s by id
 * @param layoutService used to update the layout of a [Project]
 * @param viewRepository used to save the [Project]
 * @param propagationConfigValidator used to validate the issue propagation rules of a [Project]
 * @param jsonNodeMapper used to map the issue propagation rules to [String]
 */
@Service
class ProjectService(
    repository: ProjectRepository,
    private val projectPermissionService: ProjectPermissionService,
    private val componentVersionRepository: ComponentVersionRepository,
    private val layoutService: LayoutService,
    private val viewRepository: ViewRepository,
    private val propagationConfigValidator: PropagationConfigValidator,
    private val jsonNodeMapper: JsonNodeMapper
) : TrackableService<Project, ProjectRepository>(repository) {

    /**
     * Creates a new [Project] based on the provided [input]
     * Checks the authorization status
     *
     * @param authorizationContext used to check for the required permission
     * @param input defines the [Project]
     * @return the saved created [Project]
     */
    suspend fun createProject(
        authorizationContext: GropiusAuthorizationContext, input: CreateProjectInput
    ): Project {
        input.validate()
        val user = getUser(authorizationContext)
        checkPermission(
            user, Permission(GlobalPermission.CAN_CREATE_PROJECTS, authorizationContext), "create Projects"
        )
        val project = Project(input.name, input.description, input.repositoryURL)
        projectPermissionService.createDefaultPermission(user, project)
        return repository.save(project).awaitSingle()
    }

    /**
     * Updates a [Project] based on the provided [input]
     * Checks the authorization status
     *
     * @param authorizationContext used to check for the required permission
     * @param input defines which [Project] to update and how
     * @return the updated [Project]
     */
    suspend fun updateProject(
        authorizationContext: GropiusAuthorizationContext, input: UpdateProjectInput
    ): Project {
        input.validate()
        val project = repository.findById(input.id)
        val batchUpdater = NodeBatchUpdateContext()
        if (input.defaultView.isPresent || input.relationLayouts.isPresent || input.relationPartnerLayouts.isPresent) {
            checkPermission(
                project, Permission(ProjectPermission.MANAGE_VIEWS, authorizationContext), "update the Project"
            )
            input.defaultView.ifPresent {
                project.defaultView().value = if (it == null) null else viewRepository.findById(it)
            }
            layoutService.updateLayout(project, input, batchUpdater)
        }
        if (input.addedPermissions.isPresent || input.removedPermissions.isPresent || input.name.isPresent || input.description.isPresent || input.repositoryURL.isPresent || input.propagationConfig.isPresent) {
            checkPermission(
                project, Permission(NodePermission.ADMIN, authorizationContext), "update the Project"
            )
            input.propagationConfig.ifPresent {
                updatePropagationConfig(project, it as JsonNode?)
            }
            projectPermissionService.updatePermissionsOfNode(
                project, input.addedPermissions, input.removedPermissions, authorizationContext
            )
            updateTrackable(project, input)
        }
        return batchUpdater.save(project, nodeRepository)
    }

    /**
     * Updates the issue propagation rules of a [Project]
     * Does not check the authorization status, and does not save the [project]
     *
     * @param project the [Project] to update
     * @param config the new rules, null to remove them
     * @throws IllegalArgumentException if [config] is not valid
     */
    private fun updatePropagationConfig(project: Project, config: JsonNode?) {
        project.propagationConfig = if (config == null || config.isNull) {
            null
        } else {
            propagationConfigValidator.validate(config)
            jsonNodeMapper.jsonNodeToDeterministicString(config)
        }
    }

    /**
     * Deletes a [Project] by id
     * Checks the authorization status
     *
     * @param authorizationContext used to check for the required permission
     * @param input defines which [Project] to delete
     */
    suspend fun deleteProject(
        authorizationContext: GropiusAuthorizationContext, input: DeleteNodeInput
    ) {
        input.validate()
        val project = repository.findById(input.id)
        checkPermission(
            project, Permission(NodePermission.ADMIN, authorizationContext), "delete the Project"
        )
        beforeDeleteTrackable(project)
        nodeRepository.deleteAll(project.relationLayouts() + project.relationLayouts()).awaitSingleOrNull()
        repository.delete(project).awaitSingleOrNull()
    }

    /**
     * Adds a [ComponentVersion] to a [Project]
     * Checks the authorization status
     *
     * @param authorizationContext used to check for the required permission
     * @param input defines which [ComponentVersion] to add to which [Project]
     * @return the updated [Project] and the added [ComponentVersion]
     */
    suspend fun addComponentVersionToProject(
        authorizationContext: GropiusAuthorizationContext, input: AddComponentVersionToProjectInput
    ): Pair<Project, ComponentVersion> {
        input.validate()
        val project = repository.findById(input.project)
        checkPermission(
            project,
            Permission(ProjectPermission.MANAGE_COMPONENTS, authorizationContext),
            "add ComponentVersions to the Project"
        )
        val componentVersion = componentVersionRepository.findById(input.componentVersion)
        checkPermission(
            componentVersion,
            Permission(ComponentPermission.ADD_TO_PROJECTS, authorizationContext),
            "add the ComponentVersion to Projects"
        )
        project.components() += componentVersion
        val savedNodes = nodeRepository.saveAll(listOf(project, componentVersion)).collectList().awaitSingle()
        return Pair(
            savedNodes.first { it is Project } as Project,
            savedNodes.first { it is ComponentVersion } as ComponentVersion
        )
    }

    /**
     * Removes a [ComponentVersion] from a [Project]
     * Checks the authorization status
     *
     * @param authorizationContext used to check for the required permission
     * @param input defines which [ComponentVersion] to remove from which [Project]
     * @return the updated [Project]
     */
    suspend fun removeComponentVersionFromProject(
        authorizationContext: GropiusAuthorizationContext, input: RemoveComponentVersionFromProjectInput
    ): Project {
        input.validate()
        val project = repository.findById(input.project)
        checkPermission(
            project,
            Permission(ProjectPermission.MANAGE_COMPONENTS, authorizationContext),
            "remove ComponentVersions from the Project"
        )
        val componentVersion = componentVersionRepository.findById(input.componentVersion)
        project.components() -= componentVersion
        val effectivelyRemovedNodes = mutableSetOf<RelationPartner>(componentVersion)
        effectivelyRemovedNodes += componentVersion.interfaceDefinitions().mapNotNull { it.visibleInterface().value }
        val layoutedNodes = mutableSetOf<Layout>(project)
        layoutedNodes += project.views()
        val toDelete = mutableSetOf<Node>()
        for (layoutedNode in layoutedNodes) {
            for (relationPartnerLayout in layoutedNode.relationPartnerLayouts()) {
                if (relationPartnerLayout.relationPartner().value in effectivelyRemovedNodes) {
                    toDelete += relationPartnerLayout
                }
            }
            for (relationLayout in layoutedNode.relationLayouts()) {
                val relation = relationLayout.relation().value
                if (relation.start().value in effectivelyRemovedNodes || relation.end().value in effectivelyRemovedNodes) {
                    toDelete += relationLayout
                }
            }
        }
        nodeRepository.deleteAll(toDelete).awaitSingleOrNull()
        return repository.save(project).awaitSingle()
    }

}