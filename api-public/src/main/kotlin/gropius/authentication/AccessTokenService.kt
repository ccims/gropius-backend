package gropius.authentication

import gropius.GropiusPublicApiConfigurationProperties
import gropius.authorization.GropiusAuthorizationContext
import gropius.model.user.GropiusUser
import gropius.repository.user.GropiusUserRepository
import io.jsonwebtoken.JwtException
import io.jsonwebtoken.Jwts
import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.springframework.stereotype.Service
import java.security.KeyFactory
import java.security.PublicKey
import java.security.spec.X509EncodedKeySpec
import kotlin.io.encoding.Base64

/**
 * String that the audience claim of a JWT must contain for it to be accepted
 */
private const val JWT_AUDIENCE_BACKEND = "backend"

/**
 * Checks access tokens, for GraphQL and for the REST endpoints
 *
 * @param gropiusUserRepository used to get the user
 * @param gropiusPublicApiConfigurationProperties defines the public key
 */
@Service
class AccessTokenService(
    private val gropiusUserRepository: GropiusUserRepository,
    private val gropiusPublicApiConfigurationProperties: GropiusPublicApiConfigurationProperties
) {

    /**
     * Jwt parser based on the public key defined by [gropiusPublicApiConfigurationProperties]
     */
    private val jwtParser = Jwts.parser()
        .verifyWith(publicKey())
        .build()

    /**
     * Public key used to verify JWTs
     */
    private fun publicKey(): PublicKey {
        val publicKeyPem = String(Base64.decode(gropiusPublicApiConfigurationProperties.jwtPublicKey))
            .replace("-----BEGIN PUBLIC KEY-----", "")
            .replace("\n", "")
            .replace("-----END PUBLIC KEY-----", "")
        val encoded = Base64.decode(publicKeyPem)
        return KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(encoded))
    }

    /**
     * Verifies a jwt and gets the [GropiusUser] defined by the id in subject
     *
     * @param token the jwt, possibly starting with `"Bearer "`
     * @return the context of the user, without permission checks for admins
     * @throws InvalidAccessTokenException if the user does not exist or if the jwt is invalid
     */
    suspend fun authenticate(token: String): GropiusAuthorizationContext {
        val tokenWithoutBearer = token.replace("Bearer ", "", true)
        val jwt = try {
            jwtParser.parseSignedClaims(tokenWithoutBearer)
        } catch (e: JwtException) {
            throw InvalidAccessTokenException("Invalid jwt")
        } catch (e: IllegalArgumentException) {
            throw InvalidAccessTokenException("Invalid jwt")
        }
        if (jwt.payload.audience?.contains(JWT_AUDIENCE_BACKEND) != true) {
            throw InvalidAccessTokenException("Not a backend token")
        }
        val user = jwt.payload.subject?.let { gropiusUserRepository.findById(it).awaitSingleOrNull() }
            ?: throw InvalidAccessTokenException("The user does not exist")
        val isAdmin = user.isAdmin || gropiusPublicApiConfigurationProperties.debugNoAuthentication
        return GropiusAuthorizationContext(user.rawId!!, !isAdmin)
    }

}

/**
 * An access token was refused. Never contains the token.
 */
class InvalidAccessTokenException(override val message: String) : RuntimeException(message)
