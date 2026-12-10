package gropius.graphql

import com.expediagroup.graphql.server.spring.execution.DefaultSpringGraphQLContextFactory
import graphql.GraphQLContext
import gropius.apisync.SyncPrincipal
import gropius.apisync.SyncTokenRegistry
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.server.ResponseStatusException

/**
 * Generates the GraphQL context map. Every request must carry `Authorization: Bearer <token>` with one of the tokens
 * of [SyncTokenRegistry]; the resulting [SyncPrincipal] is stored in the context (key [SyncPrincipal]).
 * No GraphGlue authorization context is set: api-sync bypasses user permissions, scoping to IMSProjects of registered
 * sync IMS types (and to the IMS types of a scoped token) is done by the api-sync services. GraphGlue's generic
 * queries are removed from the schema (see `ApiSyncSchemaConfiguration`).
 *
 * @param tokens the configured tokens
 */
@Component
class GropiusGraphQLContextFactory(private val tokens: SyncTokenRegistry) : DefaultSpringGraphQLContextFactory() {

    override suspend fun generateContext(request: ServerRequest): GraphQLContext {
        val header = request.headers().firstHeader("Authorization") ?: ""
        val token = header.replace("Bearer ", "", true).trim()
        val principal = tokens.authenticate(token)
            ?: throw ResponseStatusException(HttpStatus.FORBIDDEN, "No or invalid authentication token provided")
        val context = super.generateContext(request)
        context.put(SyncPrincipal::class, principal)
        return context
    }
}
