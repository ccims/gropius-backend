package gropius.schema.sync

import com.expediagroup.graphql.generator.annotations.GraphQLDescription
import com.expediagroup.graphql.generator.annotations.GraphQLType
import com.expediagroup.graphql.server.operations.Mutation
import gropius.apisync.dto.SyncLegacyLinkInput
import gropius.apisync.dto.SyncMigrationResult
import gropius.apisync.service.SyncAccessService
import gropius.apisync.service.SyncMigrationService
import graphql.schema.DataFetchingEnvironment
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

/**
 * Migration mutations of api-sync (old sync-github / sync-jira, upstream sync-ipraktikum), each in its own
 * transaction. All require the admin token, validate their whole input before writing and are idempotent.
 * See [SyncMigrationService].
 */
@Component
@Transactional(propagation = Propagation.REQUIRES_NEW)
class SyncMigrationMutations(
    private val access: SyncAccessService,
    private val migration: SyncMigrationService
) : Mutation {

    @GraphQLDescription(
        """Admin (requires the admin token): migrates an IMS of an old sync (sync-github / sync-jira / sync-ipraktikum)
        to the new sync. Switches the IMS, its IMSProjects, IMSUsers and IMSIssues to the templates registered for
        imsType (default: the newest registered IMSTemplate), mapping the templated fields, then creates ACTIVE issue
        links from IMSIssues that have an id (owned=false, TRUSTED, empty base). Value of a new field per node: the
        override in values, else the old field renamed to it by fieldMap, else the old field of the same name, else a
        built-in sync-github rule (graphql-url, read-user -> sync-user, repo -> project); int <-> string converted.
        Other old fields are removed. Nodes already on the target template are skipped (re-run = no-op).
        fieldMap: JSON object old field name -> new field name (all node kinds), e.g. {"gitlab-project-id": "project",
        "gitlab-user-id": "gitlab_id", "read-user": "sync-user"}. values: JSON object node id -> {field -> value}
        (e.g. sync-mapping, sync-policy of an IMSProject), validated against the field schema, written without the
        api-public widening guard. Invalid input (fieldMap target unknown, node not of this IMS, unknown field,
        invalid value, foreign node reference) fails the call before anything is written.
        """
    )
    suspend fun syncMigrateLegacyIms(
        imsId: String,
        imsType: String,
        templateId: String?,
        @GraphQLType("JSON")
        fieldMap: Any?,
        @GraphQLType("JSON")
        values: Any?,
        dfe: DataFetchingEnvironment
    ): SyncMigrationResult = access.withPrincipal(dfe) {
        access.requireAdmin("syncMigrateLegacyIms")
        migration.migrateLegacyIms(imsId, imsType, templateId, fieldMap, values)
    }

    @GraphQLDescription(
        "Admin (requires the admin token): creates ACTIVE issue links from the IMSIssues of an IMSProject. Idempotent."
    )
    suspend fun syncMigrateImsIssues(projectId: String, dfe: DataFetchingEnvironment): SyncMigrationResult =
        access.withPrincipal(dfe) {
            access.requireAdmin("syncMigrateImsIssues")
            migration.migrateImsIssues(projectId)
        }

    @GraphQLDescription(
        """Admin (requires the admin token): creates issue (and comment) links from a mapping exported from an old sync
        (e.g. the MongoDB IssueConversionInformation / TimelineItemConversionInformation of sync-github, or the
        IPraktikumRecord registry of sync-ipraktikum). All entries are validated first (issue exists and is on the
        IMSProject's Trackable or a sync scope Trackable or already linked; comments belong to the issue, missing only
        for TOMBSTONE; states; base / meta JSON objects; origin aliases not used by another issue); an invalid entry
        fails the call before anything is written. Creates the IMSIssue of (issue, IMSProject) or updates its id /
        number / url. Existing links (by native id) are kept unchanged and only missing origin aliases are added, so a
        re-run is a no-op.
        """
    )
    suspend fun syncImportLegacyLinks(
        projectId: String, links: List<SyncLegacyLinkInput>, dfe: DataFetchingEnvironment
    ): SyncMigrationResult = access.withPrincipal(dfe) {
        access.requireAdmin("syncImportLegacyLinks")
        migration.importLegacyLinks(projectId, links)
    }

    @GraphQLDescription(
        """Admin (requires the admin token): replaces the sync scope Trackables (SYNC_SCOPE) of an IMSProject, without
        user permission checks (migration path). The IMSProject's own Trackable is ignored; an id that is not a Trackable
        fails the call. Issues of added / removed Trackables get a new sync sequence. Idempotent. Returns the new
        scope (sorted ids)."""
    )
    suspend fun syncMigrateScope(
        projectId: String, trackableIds: List<String>, dfe: DataFetchingEnvironment
    ): List<String> = access.withPrincipal(dfe) {
        access.requireAdmin("syncMigrateScope")
        migration.migrateScope(projectId, trackableIds)
    }
}
