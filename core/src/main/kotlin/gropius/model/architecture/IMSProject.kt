package gropius.model.architecture

import com.expediagroup.graphql.generator.annotations.GraphQLDescription
import com.expediagroup.graphql.generator.annotations.GraphQLIgnore
import gropius.authorization.RELATED_TO_ADMIN_NODE_PERMISSION_RULE
import gropius.model.sync.IMSProjectSyncStatus
import gropius.model.sync.SyncNotification
import gropius.model.template.BaseTemplate
import gropius.service.sync.SyncReadScope
import gropius.service.sync.SyncReadService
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
}