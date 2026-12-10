package gropius.graphql

import com.expediagroup.graphql.server.spring.execution.DefaultSpringGraphQLContextFactory
import graphql.GraphQLContext
import gropius.GropiusInternalApiConfigurationProperties
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.server.ResponseStatusException
import java.security.MessageDigest

/**
 * Generates the GraphQL context map. Requires `Authorization: Bearer <GROPIUS_API_INTERNAL_API_TOKEN>` (constant-time
 * compare); only without a configured token and with `GROPIUS_API_INTERNAL_ALLOW_NO_AUTH=true` requests are accepted
 * without authentication.
 *
 * @param gropiusInternalApiConfigurationProperties used to determine the expected token
 */
@Component
class GropiusGraphQLContextFactory(
    private val gropiusInternalApiConfigurationProperties: GropiusInternalApiConfigurationProperties
) : DefaultSpringGraphQLContextFactory() {

    private val expectedToken = gropiusInternalApiConfigurationProperties.apiToken?.takeIf { it.isNotBlank() }
        ?.toByteArray()

    init {
        if (expectedToken == null) {
            LoggerFactory.getLogger(GropiusGraphQLContextFactory::class.java).warn(
                "api-internal runs WITHOUT authentication (GROPIUS_API_INTERNAL_ALLOW_NO_AUTH=true and no token)"
            )
        }
    }

    override suspend fun generateContext(request: ServerRequest): GraphQLContext {
        if (expectedToken != null) {
            val token = request.headers().firstHeader("Authorization")?.replace("Bearer ", "", true) ?: ""
            if (!MessageDigest.isEqual(token.toByteArray(), expectedToken)) {
                throw ResponseStatusException(HttpStatus.FORBIDDEN, "No or invalid authentication token provided")
            }
        }
        return super.generateContext(request)
    }

}
