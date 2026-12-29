package gropius

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * Configuration properties for the internal API
 *
 * @param apiToken all requests to the graphql api must provide the token in the Authorization header
 *   (`GROPIUS_API_INTERNAL_API_TOKEN`). Required: the app refuses to start without it unless [allowNoAuth] is set.
 * @param allowNoAuth if true and no [apiToken] is set, requests are accepted without authentication
 *   (`GROPIUS_API_INTERNAL_ALLOW_NO_AUTH`, only for local development)
 */
@ConfigurationProperties("gropius.api.internal")
data class GropiusInternalApiConfigurationProperties(val apiToken: String? = null, val allowNoAuth: Boolean = false) {
    init {
        require(!apiToken.isNullOrBlank() || allowNoAuth) {
            "api-internal requires an API token: set GROPIUS_API_INTERNAL_API_TOKEN " +
                    "(or GROPIUS_API_INTERNAL_ALLOW_NO_AUTH=true for local development without authentication)"
        }
    }
}
