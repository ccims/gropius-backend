package gropius.graphql

import com.expediagroup.graphql.server.spring.execution.DefaultSpringGraphQLContextFactory
import graphql.GraphQLContext
import gropius.apisync.GropiusSyncApiConfigurationProperties
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.server.ResponseStatusException
import java.security.MessageDigest

/**
 * Generates the GraphQL context map. Every request must carry `Authorization: Bearer <GROPIUS_API_SYNC_API_TOKEN>`.
 * No authorization context is set: api-sync bypasses user permissions, scoping to IMSProjects of registered sync
 * IMS types is done by the api-sync services.
 *
 * @param properties provides the required api token
 */
@Component
class GropiusGraphQLContextFactory(
    private val properties: GropiusSyncApiConfigurationProperties
) : DefaultSpringGraphQLContextFactory() {

    private val expectedToken = properties.apiToken!!.toByteArray()

    override suspend fun generateContext(request: ServerRequest): GraphQLContext {
        val header = request.headers().firstHeader("Authorization") ?: ""
        val token = header.replace("Bearer ", "", true).trim().toByteArray()
        if (!MessageDigest.isEqual(token, expectedToken)) {
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "No or invalid authentication token provided")
        }
        return super.generateContext(request)
    }
}
