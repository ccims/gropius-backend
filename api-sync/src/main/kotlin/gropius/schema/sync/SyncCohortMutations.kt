package gropius.schema.sync

import com.expediagroup.graphql.generator.annotations.GraphQLDescription
import com.expediagroup.graphql.generator.annotations.GraphQLType
import com.expediagroup.graphql.server.operations.Mutation
import gropius.apisync.service.SyncAccessService
import gropius.model.sync.SyncActionState
import gropius.service.sync.SyncActionService
import graphql.schema.DataFetchingEnvironment
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

/**
 * Cohort sync mutations of api-sync (design §3.5, WP1b), each in its own transaction.
 * Scope checks as for the other project operations ([SyncAccessService.project]).
 */
@Component
@Transactional(propagation = Propagation.REQUIRES_NEW)
class SyncCohortMutations(
    private val access: SyncAccessService,
    private val actions: SyncActionService
) : Mutation {

    @GraphQLDescription(
        """Completes a PENDING operator action with state DONE or FAILED and an engine result (JSON object, at most
        65536 bytes serialized). Returns false if the action is not PENDING any more (completed before, or cancelled by
        a user): then the engine must not repeat its effect. Error if the action does not exist or its IMSProject is
        out of scope of the token."""
    )
    suspend fun syncCompleteAction(
        id: String,
        state: SyncActionState,
        @GraphQLType("JSON")
        result: Any?,
        dfe: DataFetchingEnvironment
    ): Boolean = access.withPrincipal(dfe) {
        val action = actions.find(id) ?: throw IllegalArgumentException("SyncAction $id not found")
        access.project(action.projectId)
        actions.complete(id, state, result)
    }
}
