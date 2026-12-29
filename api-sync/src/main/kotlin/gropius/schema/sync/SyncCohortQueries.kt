package gropius.schema.sync

import com.expediagroup.graphql.generator.annotations.GraphQLDescription
import com.expediagroup.graphql.server.operations.Query
import gropius.apisync.service.SyncAccessService
import gropius.model.sync.SyncAction
import gropius.model.sync.SyncCatalog
import gropius.service.sync.SyncActionService
import gropius.service.sync.SyncCatalogService
import graphql.schema.DataFetchingEnvironment
import org.springframework.stereotype.Component

/**
 * Cohort sync queries of api-sync (design §3.3 / §3.5, WP1b): catalog and pending operator actions.
 * Scope checks as for the other project operations ([SyncAccessService.project]).
 */
@Component
class SyncCohortQueries(
    private val access: SyncAccessService,
    private val catalogs: SyncCatalogService,
    private val actions: SyncActionService
) : Query {

    @GraphQLDescription(
        """The Gropius vocabulary the sync-mapping of the IMSProject may reference: IssueTemplates (non-deprecated ones
        and those used by issues on the primary / scope Trackables) with effective states, types, priorities,
        assignment and relation types and field schemas; the primary and scope Trackables; scope candidates
        (Components of a Project primary that are not in scope). Pure read."""
    )
    suspend fun syncCatalog(projectId: String, dfe: DataFetchingEnvironment): SyncCatalog = access.withPrincipal(dfe) {
        access.project(projectId)
        catalogs.catalog(projectId)
    }

    @GraphQLDescription("PENDING operator actions of the IMSProject, oldest first")
    suspend fun syncPendingActions(projectId: String, dfe: DataFetchingEnvironment): List<SyncAction> =
        access.withPrincipal(dfe) {
            access.project(projectId)
            actions.pending(projectId)
        }
}
