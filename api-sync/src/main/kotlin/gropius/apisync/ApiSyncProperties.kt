package gropius.apisync

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * Configuration properties of api-sync (env `GROPIUS_API_SYNC_*`)
 *
 * At least one of [apiToken] and [tokens] is required; the app refuses to start without a token.
 *
 * @param apiToken legacy unscoped bearer token (`GROPIUS_API_SYNC_API_TOKEN`): may touch IMSs of all sync IMS types.
 *   Prefer [tokens].
 * @param tokens scoped bearer tokens (`GROPIUS_API_SYNC_TOKENS`), format
 *   `<imsType>[,<imsType>...]=<token>[;<imsType>[,<imsType>...]=<token>...]`, e.g. `github=tok1;gitea,gitlab=tok2`.
 *   A request with a scoped token may only touch IMSs / IMSProjects / issues / links of the listed IMS types.
 *   Tokens must not contain `;` and must differ from [apiToken] and [adminToken], see [SyncTokenRegistry]
 * @param adminToken optional admin bearer token (`GROPIUS_API_SYNC_ADMIN_TOKEN`), required for the migration
 *   mutations (`syncMigrateLegacyIms`, `syncMigrateImsIssues`, `syncImportLegacyLinks`); when unset these are refused.
 *   The admin token is unscoped and may also use all other operations.
 * @param instanceName human readable name of this Gropius instance (`GROPIUS_API_SYNC_INSTANCE_NAME`)
 * @param backfillSequences if true, issues without a change sequence (created before the sync rework) are stamped on
 *   startup so that the change feed returns them for `afterSequence = 0`
 */
@ConfigurationProperties("gropius.api.sync")
data class GropiusSyncApiConfigurationProperties(
    val apiToken: String? = null,
    val tokens: String? = null,
    val adminToken: String? = null,
    val instanceName: String = "Gropius",
    val backfillSequences: Boolean = true
) {
    init {
        require(!apiToken.isNullOrBlank() || !tokens.isNullOrBlank()) {
            "api-sync requires an API token: set GROPIUS_API_SYNC_TOKENS (scoped, recommended) or " +
                    "GROPIUS_API_SYNC_API_TOKEN (gropius.api.sync.tokens / gropius.api.sync.api-token)"
        }
    }
}

/**
 * Optional login-service connection (env `GROPIUS_LOGIN_SYNC_API_URL`, `GROPIUS_LOGIN_SYNC_API_SECRET`), used to ask
 * the login service to link newly created IMSUsers to GropiusUsers (`PUT /auth/api/sync/link-ims-users`).
 *
 * @param apiUrl base url of the login service (e.g. `http://login-service:3000`) or its sync api
 *   (`http://login-service:3000/auth/api/sync`)
 * @param apiSecret shared secret (same value as the login service's `GROPIUS_LOGIN_SYNC_API_SECRET`)
 */
@ConfigurationProperties("gropius.login.sync")
data class LoginSyncProperties(val apiUrl: String? = null, val apiSecret: String? = null)
