package gropius.apisync.service

import gropius.apisync.store.SyncStore
import gropius.model.architecture.IMS
import gropius.model.architecture.IMSProject
import gropius.model.architecture.Trackable
import gropius.model.issue.Issue
import gropius.repository.architecture.IMSProjectRepository
import gropius.repository.architecture.IMSRepository
import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.springframework.stereotype.Service

/**
 * An IMSProject of a registered sync IMS type with its IMS and Trackable
 */
class ProjectContext(val project: IMSProject, val ims: IMS, val trackable: Trackable, val imsType: String) {
    /** Id of the IMSProject */
    val projectId: String get() = project.rawId!!
}

/**
 * Scoping of api-sync: api-sync bypasses user permissions, but only touches IMSs / IMSProjects whose IMSTemplate is
 * registered for a sync IMS type (via syncEnsureTemplates), their Trackables and the Issues on / linked to them.
 * The existence of the IMSProject is the human authorization (creating it requires SYNC_TRACKABLES on the IMS and
 * MANAGE_IMS on the Trackable).
 *
 * @param imsProjectRepository used to load IMSProjects
 * @param imsRepository used to load IMSs
 * @param store used to look up the IMS type registry and links
 */
@Service
class SyncAccessService(
    private val imsProjectRepository: IMSProjectRepository,
    private val imsRepository: IMSRepository,
    private val store: SyncStore
) {

    /**
     * Loads an IMSProject and checks that it belongs to a registered sync IMS type
     *
     * @param projectId the id of the IMSProject
     * @return the context
     * @throws IllegalArgumentException if not found or not of a registered sync type
     */
    suspend fun project(projectId: String): ProjectContext {
        val project = imsProjectRepository.findById(projectId).awaitSingleOrNull()
            ?: throw IllegalArgumentException("IMSProject $projectId not found")
        val ims = project.ims().value
        val imsType = imsTypeOf(ims)
        return ProjectContext(project, ims, project.trackable().value, imsType)
    }

    /**
     * Loads an IMS and checks that it belongs to a registered sync IMS type
     *
     * @param imsId the id of the IMS
     * @return the IMS
     */
    suspend fun ims(imsId: String): IMS {
        val ims = imsRepository.findById(imsId).awaitSingleOrNull()
            ?: throw IllegalArgumentException("IMS $imsId not found")
        imsTypeOf(ims)
        return ims
    }

    /**
     * Gets the registered IMS type of an IMS
     */
    private suspend fun imsTypeOf(ims: IMS): String {
        val templateId = ims.template().value.rawId!!
        return store.imsTypeOfTemplate(templateId)
            ?: throw IllegalArgumentException("IMS ${ims.rawId} does not use an IMSTemplate registered for a sync IMS type")
    }

    /**
     * Checks that an issue may be modified via [context]: it must be on the Trackable of the IMSProject, or linked
     * to the IMSProject.
     *
     * @param issue the issue
     * @param context the project
     */
    suspend fun checkIssueInScope(issue: Issue, context: ProjectContext) {
        if (context.trackable !in issue.trackables() && !store.hasIssueLink(context.projectId, issue.rawId!!)) {
            throw IllegalArgumentException(
                "Issue ${issue.rawId} is neither on the Trackable of IMSProject ${context.projectId} nor linked to it"
            )
        }
    }
}
