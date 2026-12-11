package gropius.model.architecture

import com.expediagroup.graphql.generator.annotations.GraphQLDescription
import com.expediagroup.graphql.generator.annotations.GraphQLIgnore
import gropius.authorization.RELATED_TO_ADMIN_NODE_PERMISSION_RULE
import com.expediagroup.graphql.generator.annotations.GraphQLType
import gropius.model.sync.IMSProjectSyncStatus
import gropius.model.sync.SyncAction
import gropius.model.sync.SyncCatalog
import gropius.model.sync.SyncNotification
import gropius.model.template.BaseTemplate
import gropius.service.sync.SyncReadScope
import gropius.service.sync.SyncActionService
import gropius.service.sync.SyncCatalogService
import gropius.service.sync.SyncReadService
import gropius.service.sync.SyncScopeService
import tools.jackson.databind.JsonNode
import gropius.authorization.checkPermission
import gropius.authorization.gropiusAuthorizationContext
import graphql.schema.DataFetchingEnvironment
import org.springframework.beans.factory.annotation.Autowired
import gropius.model.template.IMSProjectTemplate
import gropius.model.template.MutableTemplatedNode
import gropius.model.user.permission.NodePermission
import gropius.model.user.permission.TrackablePermission
import io.github.graphglue.model.*
import org.springframework.data.neo4j.core.schema.CompositeProperty

@DomainNode(searchQueryName = "searchIMSProjects")
@GraphQLDescription(
    """Project on an IMS, represents a Trackable synced to an IMS.
    The representation on the IMS depends on the type of IMS, e.g. for GitHub, a project is a repository.
    READ is granted if READ is granted on `trackable` or `ims`.
    """
)
@Authorization(
    NodePermission.READ,
    allow = [Rule(RELATED_TO_ADMIN_NODE_PERMISSION_RULE, "2")],
    allowFromRelated = ["trackable"]
)
@Authorization(TrackablePermission.MANAGE_IMS, allowFromRelated = ["trackable"])
@Authorization(NodePermission.RELATED_TO_NODE_PERMISSION, allowFromRelated = ["ims"])
class IMSProject(
    name: String,
    description: String,
    @property:GraphQLIgnore
    @CompositeProperty
    override val templatedFields: MutableMap<String, String>
) : SyncPermissionTarget(name, description), MutableTemplatedNode {

    @NodeRelationship(BaseTemplate.USED_IN, Direction.INCOMING)
    @GraphQLDescription("The Template of this Component.")
    @FilterProperty
    @OrderProperty
    override val template by NodeProperty<IMSProjectTemplate>()

    @NodeRelationship(Trackable.SYNCS_TO, Direction.INCOMING)
    @GraphQLDescription("The trackable which is synced.")
    @FilterProperty
    val trackable by NodeProperty<Trackable>()

    @NodeRelationship(IMS.PROJECT, Direction.INCOMING)
    @GraphQLDescription("The IMS this project is a part of.")
    @GraphQLNullable
    @FilterProperty
    @OrderProperty
    val ims by NodeProperty<IMS>()

    @NodeRelationship(IMSIssue.PROJECT, Direction.INCOMING)
    @GraphQLDescription("The IMSIssues synced to by this project.")
    @FilterProperty
    val imsIssues by NodeSetProperty<IMSIssue>()

    @NodeRelationship(SYNC_SCOPE, Direction.OUTGOING)
    @GraphQLDescription(
        """Additional Trackables (besides `trackable`) whose issues this IMSProject syncs (cohort sync scope).
        Changed with addTrackableToSyncScope / removeTrackableFromSyncScope."""
    )
    @FilterProperty
    val syncScope by NodeSetProperty<Trackable>()

    companion object {
        /** Relationship IMSProject -> Trackable: additional Trackables of the sync scope */
        const val SYNC_SCOPE = "SYNC_SCOPE"
    }

    @GraphQLDescription(
        """Sync status of this IMSProject (reported by the sync service, link and notification counts).
        lastError is null unless the user has MANAGE_IMS on the Trackable."""
    )
    suspend fun syncStatus(
        dfe: DataFetchingEnvironment,
        @GraphQLIgnore
        @Autowired
        syncReadService: SyncReadService
    ): IMSProjectSyncStatus {
        return syncReadService.status(
            rawId!!, if (dfe.checkPermission) dfe.gropiusAuthorizationContext else null, SyncReadScope.of(dfe)
        )
    }

    @GraphQLDescription(
        """Sync notifications about this IMSProject (including those about its Issues), latest first.
        The message is empty unless the user has MANAGE_IMS on the Trackable."""
    )
    suspend fun syncNotifications(
        @GraphQLDescription("If true, also acknowledged notifications are returned, defaults to false")
        includeAcknowledged: Boolean?,
        @GraphQLDescription("Maximum number of notifications, defaults to 50")
        first: Int?,
        dfe: DataFetchingEnvironment,
        @GraphQLIgnore
        @Autowired
        syncReadService: SyncReadService
    ): List<SyncNotification> {
        // the IMSProject itself is readable (GraphGlue checked READ); messages need MANAGE_IMS (checked by the service)
        return syncReadService.notifications(
            null, rawId, includeAcknowledged ?: false, first ?: 50,
            if (dfe.checkPermission) dfe.gropiusAuthorizationContext else null, SyncReadScope.of(dfe)
        )
    }

    @GraphQLDescription(
        """Proposed sync scope additions: if `trackable` is a Project, the Components of its ComponentVersions that are
        not in `syncScope`, ordered by name; only Components the user can READ. Never added automatically."""
    )
    suspend fun syncScopeCandidates(
        dfe: DataFetchingEnvironment,
        @GraphQLIgnore
        @Autowired
        syncScopeService: SyncScopeService
    ): List<Component> {
        return syncScopeService.scopeCandidates(
            rawId!!, if (dfe.checkPermission) dfe.gropiusAuthorizationContext else null
        )
    }

    @GraphQLDescription(
        """The Gropius vocabulary the sync-mapping of this IMSProject may reference (same as api-sync syncCatalog).
        Null unless the user has MANAGE_IMS on the Trackable; trackables / scopeCandidates only list Trackables the
        user can READ."""
    )
    suspend fun syncCatalog(
        dfe: DataFetchingEnvironment,
        @GraphQLIgnore
        @Autowired
        syncCatalogService: SyncCatalogService
    ): SyncCatalog? {
        return syncCatalogService.catalogFor(
            this, if (dfe.checkPermission) dfe.gropiusAuthorizationContext else null, SyncReadScope.of(dfe)
        )
    }

    @GraphQLDescription(
        """Report of the sync engine (state key `report`), null if none. The full JSON object with MANAGE_IMS on the
        Trackable, else only its keys schema, generatedAt, cycle and summary."""
    )
    @GraphQLType("JSON")
    suspend fun syncReport(
        dfe: DataFetchingEnvironment,
        @GraphQLIgnore
        @Autowired
        syncReadService: SyncReadService
    ): JsonNode? {
        return syncReadService.report(
            this, if (dfe.checkPermission) dfe.gropiusAuthorizationContext else null, SyncReadScope.of(dfe)
        )
    }

    @GraphQLDescription(
        """Operator actions of this IMSProject, newest first. Empty unless the user has MANAGE_IMS on the Trackable."""
    )
    suspend fun syncActions(
        @GraphQLDescription("If true, actions in every state are returned, else only PENDING ones (default)")
        includeDone: Boolean?,
        @GraphQLDescription("Maximum number of actions, defaults to 50 (at most 500)")
        first: Int?,
        dfe: DataFetchingEnvironment,
        @GraphQLIgnore
        @Autowired
        syncActionService: SyncActionService
    ): List<SyncAction> {
        return syncActionService.actions(
            this, includeDone ?: false, first ?: 50,
            if (dfe.checkPermission) dfe.gropiusAuthorizationContext else null, SyncReadScope.of(dfe)
        )
    }
}
