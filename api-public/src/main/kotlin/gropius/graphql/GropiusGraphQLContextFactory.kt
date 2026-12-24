package gropius.graphql

import com.expediagroup.graphql.generator.extensions.plus
import com.expediagroup.graphql.server.spring.execution.DefaultSpringGraphQLContextFactory
import graphql.GraphQLContext
import gropius.GropiusPublicApiConfigurationProperties
import gropius.authentication.AccessTokenService
import gropius.authentication.InvalidAccessTokenException
import gropius.model.user.permission.NodePermission
import io.github.graphglue.authorization.AuthorizationContext
import io.github.graphglue.authorization.Permission
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.server.ResponseStatusException

/**
 * Generates the GraphQL context map
 *
 * @param accessTokenService used to verify the token and get the user
 * @param gropiusPublicApiConfigurationProperties used to determine if authentication is optional
 */
@Component
class GropiusGraphQLContextFactory(
    private val accessTokenService: AccessTokenService,
    private val gropiusPublicApiConfigurationProperties: GropiusPublicApiConfigurationProperties
) : DefaultSpringGraphQLContextFactory() {

    override suspend fun generateContext(request: ServerRequest): GraphQLContext {
        val token = request.headers().firstHeader("Authorization")
        val additionalContextEntries = if (token == null) {
            if (gropiusPublicApiConfigurationProperties.debugNoAuthentication) {
                emptyMap()
            } else {
                throw ResponseStatusException(HttpStatus.FORBIDDEN, "No authentication token provided")
            }
        } else {
            val context = try {
                accessTokenService.authenticate(token)
            } catch (e: InvalidAccessTokenException) {
                throw ResponseStatusException(HttpStatus.FORBIDDEN, e.message)
            }
            if (!context.checkPermission) {
                mapOf(AuthorizationContext::class to context)
            } else {
                mapOf(Permission::class to Permission(NodePermission.READ, context))
            }

        }
        return super.generateContext(request) + additionalContextEntries
    }

}
