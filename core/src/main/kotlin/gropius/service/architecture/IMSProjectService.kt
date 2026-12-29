package gropius.service.architecture

import gropius.authorization.GropiusAuthorizationContext
import gropius.dto.input.architecture.CreateIMSProjectInput
import gropius.dto.input.architecture.UpdateIMSProjectInput
import gropius.dto.input.common.DeleteNodeInput
import gropius.model.architecture.IMS
import gropius.model.architecture.IMSIssue
import gropius.model.architecture.IMSProject
import gropius.model.architecture.Trackable
import gropius.model.user.permission.IMSPermission
import gropius.model.user.permission.NodePermission
import gropius.model.user.permission.TrackablePermission
import gropius.repository.architecture.IMSIssueRepository
import gropius.repository.architecture.IMSProjectRepository
import gropius.repository.architecture.IMSRepository
import gropius.repository.architecture.TrackableRepository
import gropius.repository.common.NodeRepository
import gropius.repository.findById
import gropius.service.common.NamedNodeService
import gropius.service.sync.SyncFieldGuardService
import gropius.service.sync.SyncFieldGuardService.Companion.PROJECT_FIELD
import gropius.service.sync.SyncFieldGuardService.Companion.SYNC_POLICY_FIELD
import gropius.dto.input.orElse
import gropius.service.template.TemplatedNodeService
import io.github.graphglue.authorization.Permission
import io.github.graphglue.model.Node
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.springframework.stereotype.Service

/**
 * Service for [IMSProject]s. Provides functions to create, update and delete
 *
 * @param repository the associated repository used for CRUD functionality
 * @param imsRepository used to get [IMS]s by id
 * @param trackableRepository used to get [Trackable]s by id
 * @param imsIssueRepository used to delete [IMSIssue]s when project is deleted
 * @param templatedNodeService service used to update templatedFields
 * @param nodeRepository used to delete [Node]s
 * @param syncFieldGuardService checks IMSUser references, sync policy widening and the project allowlist
 */
@Service
class IMSProjectService(
    repository: IMSProjectRepository,
    private val imsRepository: IMSRepository,
    private val trackableRepository: TrackableRepository,
    private val imsIssueRepository: IMSIssueRepository,
    private val templatedNodeService: TemplatedNodeService,
    private val nodeRepository: NodeRepository,
    private val syncFieldGuardService: SyncFieldGuardService
) : NamedNodeService<IMSProject, IMSProjectRepository>(repository) {

    /**
     * Creates a new [IMSProject] based on the provided [input]
     * Checks the authorization status
     *
     * @param authorizationContext used to check for the required permission
     * @param input defines the [IMSProject]
     * @return the saved created [IMSProject]
     */
    suspend fun createIMSProject(
        authorizationContext: GropiusAuthorizationContext, input: CreateIMSProjectInput
    ): IMSProject {
        input.validate()
        val ims = imsRepository.findById(input.ims)
        checkPermission(
            ims,
            Permission(IMSPermission.SYNC_TRACKABLES, authorizationContext),
            "create create projects on the specified IMS"
        )
        val trackable = trackableRepository.findById(input.trackable)
        checkPermission(
            trackable, Permission(TrackablePermission.MANAGE_IMS, authorizationContext), "sync the Trackable to an IMS"
        )
        val template = ims.template().value.imsProjectTemplate().value
        val templatedFields = templatedNodeService.validateInitialTemplatedFields(template, input)
        syncFieldGuardService.validateImsUserReferences(template, templatedFields, templatedFields.keys, ims)
        checkSyncPolicyWidening(ims, null, templatedFields[SYNC_POLICY_FIELD], authorizationContext)
        checkProjectAllowed(ims, templatedFields[PROJECT_FIELD], authorizationContext)
        val imsProject = IMSProject(input.name, input.description, templatedFields)
        imsProject.template().value = template
        imsProject.ims().value = ims
        imsProject.trackable().value = trackable
        return repository.save(imsProject).awaitSingle()
    }

    /**
     * Updates a [IMSProject] based on the provided [input]
     * Checks the authorization status
     *
     * @param authorizationContext used to check for the required permission
     * @param input defines which [IMSProject] to update and how
     * @return the updated [IMSProject]
     */
    suspend fun updateIMSProject(
        authorizationContext: GropiusAuthorizationContext, input: UpdateIMSProjectInput
    ): IMSProject {
        input.validate()
        val imsProject = repository.findById(input.id)
        checkPermission(
            imsProject.ims().value,
            Permission(IMSPermission.SYNC_TRACKABLES, authorizationContext),
            "update the IMSProject due to missing Permission on the IMS"
        )
        checkPermission(
            imsProject.trackable().value,
            Permission(TrackablePermission.MANAGE_IMS, authorizationContext),
            "update the IMSProject due to missing Permission on the Trackable"
        )
        val oldPolicy = imsProject.templatedFields[SYNC_POLICY_FIELD]
        updateNamedNode(imsProject, input)
        templatedNodeService.updateTemplatedFields(imsProject, input)
        val changed = input.templatedFields.orElse(emptyList()).map { it.name }
        val ims = imsProject.ims().value
        syncFieldGuardService.validateImsUserReferences(
            imsProject.template().value, imsProject.templatedFields, changed, ims
        )
        if (SYNC_POLICY_FIELD in changed) {
            checkSyncPolicyWidening(ims, oldPolicy, imsProject.templatedFields[SYNC_POLICY_FIELD], authorizationContext)
        }
        if (PROJECT_FIELD in changed) {
            checkProjectAllowed(ims, imsProject.templatedFields[PROJECT_FIELD], authorizationContext)
        }
        return repository.save(imsProject).awaitSingle()
    }

    /**
     * Widening the sync policy of an IMSProject (see [SyncFieldGuardService.policyWidening]) requires ADMIN on the
     * IMS; keeping or tightening it only needs the permissions of the create / update mutation.
     *
     * @param ims the IMS of the IMSProject
     * @param old the old value of the `sync-policy` field, null for a new IMSProject (= defaults)
     * @param new the new value
     * @param authorizationContext used to check for the required permission
     */
    private suspend fun checkSyncPolicyWidening(
        ims: IMS, old: String?, new: String?, authorizationContext: GropiusAuthorizationContext
    ) {
        val widened = syncFieldGuardService.policyWidening(old, new)
        if (widened.isNotEmpty()) {
            checkPermission(
                ims, Permission(NodePermission.ADMIN, authorizationContext),
                "widen the sync policy of the IMSProject: ${widened.joinToString(", ")} (requires ADMIN on the IMS)"
            )
        }
    }

    /**
     * An IMSProject whose `project` is not in the `allowed-projects` allowlist of the IMS (see
     * [SyncFieldGuardService.isProjectAllowed]) requires ADMIN on the IMS: otherwise any user with SYNC_TRACKABLES
     * could point the sync account of the IMS at any project it can access (confused deputy).
     *
     * @param ims the IMS of the IMSProject
     * @param project the (new) value of the `project` field
     * @param authorizationContext used to check for the required permission
     */
    private suspend fun checkProjectAllowed(
        ims: IMS, project: String?, authorizationContext: GropiusAuthorizationContext
    ) {
        if (!syncFieldGuardService.isProjectAllowed(ims, project)) {
            checkPermission(
                ims, Permission(NodePermission.ADMIN, authorizationContext),
                "sync a project outside the allowed-projects of the IMS (requires ADMIN on the IMS)"
            )
        }
    }

    /**
     * Deletes a [IMSProject] by id
     * Checks the authorization status
     *
     * @param authorizationContext used to check for the required permission
     * @param input defines which [IMSProject] to delete
     */
    suspend fun deleteIMSProject(
        authorizationContext: GropiusAuthorizationContext, input: DeleteNodeInput
    ) {
        input.validate()
        val imsProject = repository.findById(input.id)
        if (!evaluatePermission(
                imsProject.ims().value, Permission(NodePermission.ADMIN, authorizationContext)
            ) && !evaluatePermission(
                imsProject.trackable().value, Permission(TrackablePermission.MANAGE_IMS, authorizationContext)
            )
        ) {
            throw IllegalArgumentException("User does not have Permission to delete the IMSProject")
        }
        deleteIMSProject(imsProject)
    }

    /**
     * Deletes a [IMSProject]
     * Does not check the authorization status
     *
     * @param imsProject the [IMSProject] to delete
     */
    suspend fun deleteIMSProject(imsProject: IMSProject) {
        nodeRepository.deleteAll(getNodesToDelete(imsProject)).awaitSingleOrNull()
    }

    /**
     * Gets all nodes to delete when this [IMSProject] is deleted, including the [IMSProject] itself.
     *
     * @param node the [IMSProject] to delete
     * @return all nodes to delete when this [IMSProject] is deleted, including the [IMSProject] itself
     */
    suspend fun getNodesToDelete(node: IMSProject): Collection<Node> {
        return node.imsIssues() + node
    }

}