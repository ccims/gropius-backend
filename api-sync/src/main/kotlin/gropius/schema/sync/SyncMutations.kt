package gropius.schema.sync

import com.expediagroup.graphql.generator.annotations.GraphQLDescription
import com.expediagroup.graphql.generator.annotations.GraphQLType
import com.expediagroup.graphql.server.operations.Mutation
import gropius.apisync.dto.*
import gropius.model.sync.*
import gropius.apisync.service.SyncAccessService
import gropius.apisync.service.SyncIssueService
import gropius.apisync.service.SyncMigrationService
import gropius.apisync.service.SyncTemplateService
import gropius.apisync.service.SyncUserService
import gropius.apisync.store.SyncStore
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

/**
 * Mutations of api-sync (all prefixed with `sync`), each in its own transaction.
 * See `GropiusSyncApi` in sync-core for the semantics.
 */
@Component
@Transactional(propagation = Propagation.REQUIRES_NEW)
class SyncMutations(
    private val store: SyncStore,
    private val access: SyncAccessService,
    private val issues: SyncIssueService,
    private val templates: SyncTemplateService,
    private val users: SyncUserService,
    private val migration: SyncMigrationService
) : Mutation {

    @GraphQLDescription(
        """Makes sure IMS / IMSProject / IMSIssue / IMSUser templates for an IMS type exist and registers them for the
        type. Reuses identical templates, updates compatible ones in place (only added nullable fields), otherwise
        creates a new version.
        """
    )
    suspend fun syncEnsureTemplates(spec: SyncImsTemplateSpecInput): SyncEnsureTemplatesResult =
        templates.ensureTemplates(spec)

    @GraphQLDescription("Compare-and-set of an opaque per-IMSProject state value; expected null = must not exist")
    suspend fun syncSetState(projectId: String, key: String, value: String, expected: String?): Boolean {
        access.project(projectId)
        return store.setState(projectId, key, value, expected)
    }

    @GraphQLDescription("Creates or updates (by projectId, kind, nativeId) a link; issue links also maintain the IMSIssue. nativeId may be null only for PENDING links (keyed by projectId, kind, nodeId); an upsert with nativeId for the same node completes the PENDING link (same id).")
    suspend fun syncUpsertLink(link: SyncLinkInput): SyncLink = issues.upsertLink(link)

    @GraphQLDescription(
        """Deletes a link (e.g. an abandoned PENDING create intent, or an expired TOMBSTONE).
        Returns false if it does not exist. Does not change the Gropius node or the IMSIssue."""
    )
    suspend fun syncDeleteLink(linkId: String): Boolean {
        val link = store.findLinkById(linkId) ?: return false
        access.project(link.projectId)
        return store.deleteLink(linkId)
    }

    @GraphQLDescription(
        """Creates an issue from a native issue (historical timestamps, IMSUser author) and applies its history.
        Idempotent on (projectId, nativeId).
        """
    )
    suspend fun syncImportIssue(projectId: String, input: SyncImportIssueInput): SyncImportIssueResult =
        issues.importIssue(projectId, input)

    @GraphQLDescription(
        """Applies changes from an IMSProject to an issue. Changes may be dated before existing timeline items; the
        derived state is recomputed by folding the timeline in timestamp order.
        """
    )
    suspend fun syncApplyChanges(
        issueId: String, projectId: String, changes: List<SyncIncomingChangeInput>
    ): SyncApplyChangesResult = issues.applyChanges(issueId, projectId, changes)

    @GraphQLDescription("Adds an origin alias to an issue (family union). Returns false if already present.")
    suspend fun syncAddOriginAlias(issueId: String, origin: String): Boolean = issues.addOriginAlias(issueId, origin)

    @GraphQLDescription(
        """Finds (by IMS and native user id) or creates the IMSUser of a native account and updates its profile and
        templated fields. Returns the IMSUser id.
        """
    )
    suspend fun syncEnsureImsUser(
        imsId: String,
        user: SyncNativeUserInput,
        @GraphQLType("JSON")
        templatedFields: Any?
    ): String = users.ensureImsUser(imsId, user, templatedFields)

    @GraphQLDescription("Records a sync notification for an IMSProject (and optionally an issue)")
    suspend fun syncNotify(notification: SyncNotificationInput): Boolean {
        access.project(notification.projectId)
        store.notify(notification)
        return true
    }

    @GraphQLDescription(
        """Admin: migrates an IMS of the old sync (sync-github / sync-jira) to the new sync. Switches the IMS, its
        IMSProjects, IMSUsers and IMSIssues to the templates registered for imsType (default: the newest registered
        IMSTemplate), mapping the templated fields, then creates ACTIVE issue links from the IMSIssues
        (owned=false, TRUSTED, empty base). Idempotent.
        """
    )
    suspend fun syncMigrateLegacyIms(imsId: String, imsType: String, templateId: String?): SyncMigrationResult =
        migration.migrateLegacyIms(imsId, imsType, templateId)

    @GraphQLDescription("Admin: creates ACTIVE issue links from the IMSIssues of an IMSProject. Idempotent.")
    suspend fun syncMigrateImsIssues(projectId: String): SyncMigrationResult = migration.migrateImsIssues(projectId)

    @GraphQLDescription(
        """Admin: creates ACTIVE issue (and comment) links from a mapping exported from the old sync (e.g. the
        MongoDB IssueConversionInformation / TimelineItemConversionInformation of sync-github). Idempotent.
        """
    )
    suspend fun syncImportLegacyLinks(projectId: String, links: List<SyncLegacyLinkInput>): SyncMigrationResult =
        migration.importLegacyLinks(projectId, links)
}
