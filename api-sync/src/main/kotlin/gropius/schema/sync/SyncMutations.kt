package gropius.schema.sync

import com.expediagroup.graphql.generator.annotations.GraphQLDescription
import com.expediagroup.graphql.generator.annotations.GraphQLType
import com.expediagroup.graphql.server.operations.Mutation
import gropius.apisync.dto.*
import gropius.model.sync.*
import gropius.apisync.service.SyncAccessService
import gropius.apisync.service.SyncIssueService
import gropius.apisync.service.SyncTemplateService
import gropius.apisync.service.SyncUserService
import gropius.apisync.store.SyncStore
import graphql.schema.DataFetchingEnvironment
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

/**
 * Mutations of api-sync (all prefixed with `sync`), each in its own transaction.
 * See `GropiusSyncApi` in sync-core for the semantics.
 * Every operation runs with the request's [gropius.apisync.SyncPrincipal] (scope checks in [SyncAccessService]);
 * the migration mutations (admin token) are in [SyncMigrationMutations].
 */
@Component
@Transactional(propagation = Propagation.REQUIRES_NEW)
class SyncMutations(
    private val store: SyncStore,
    private val access: SyncAccessService,
    private val issues: SyncIssueService,
    private val templates: SyncTemplateService,
    private val users: SyncUserService
) : Mutation {

    @GraphQLDescription(
        """Makes sure IMS / IMSProject / IMSIssue / IMSUser templates for an IMS type exist and registers them for the
        type. Reuses identical templates registered for the type, updates compatible ones in place (only added
        nullable fields), otherwise creates a new version. Never adopts a template not registered for the type.
        """
    )
    suspend fun syncEnsureTemplates(spec: SyncImsTemplateSpecInput, dfe: DataFetchingEnvironment): SyncEnsureTemplatesResult =
        access.withPrincipal(dfe) {
            access.checkImsType(spec.imsType)
            templates.ensureTemplates(spec)
        }

    @GraphQLDescription("Compare-and-set of an opaque per-IMSProject state value; expected null = must not exist")
    suspend fun syncSetState(
        projectId: String, key: String, value: String, expected: String?, dfe: DataFetchingEnvironment
    ): Boolean = access.withPrincipal(dfe) {
        access.project(projectId)
        store.setState(projectId, key, value, expected)
    }

    @GraphQLDescription("Creates or updates (by projectId, kind, nativeId) a link; issue links also maintain the IMSIssue. nativeId may be null only for PENDING links (keyed by projectId, kind, nodeId); an upsert with nativeId for the same node completes the PENDING link (same id).")
    suspend fun syncUpsertLink(link: SyncLinkInput, dfe: DataFetchingEnvironment): SyncLink =
        access.withPrincipal(dfe) { issues.upsertLink(link) }

    @GraphQLDescription(
        """Deletes a link (e.g. an abandoned PENDING create intent, or an expired TOMBSTONE).
        Returns false if it does not exist. Does not change the Gropius node or the IMSIssue."""
    )
    suspend fun syncDeleteLink(linkId: String, dfe: DataFetchingEnvironment): Boolean = access.withPrincipal(dfe) {
        val link = store.findLinkById(linkId)
        if (link == null) {
            false
        } else {
            access.project(link.projectId)
            store.deleteLink(linkId)
        }
    }

    @GraphQLDescription(
        """Creates an issue from a native issue (historical timestamps, IMSUser author) and applies its history.
        Idempotent on (projectId, nativeId). Timestamps later than now are clamped to now.
        """
    )
    suspend fun syncImportIssue(
        projectId: String, input: SyncImportIssueInput, dfe: DataFetchingEnvironment
    ): SyncImportIssueResult = access.withPrincipal(dfe) { issues.importIssue(projectId, input) }

    @GraphQLDescription(
        """Applies changes from an IMSProject to an issue. Changes may be dated before existing timeline items; the
        derived state is recomputed by folding the timeline in timestamp order. Timestamps later than now are clamped
        to now.
        """
    )
    suspend fun syncApplyChanges(
        issueId: String, projectId: String, changes: List<SyncIncomingChangeInput>, dfe: DataFetchingEnvironment
    ): SyncApplyChangesResult = access.withPrincipal(dfe) { issues.applyChanges(issueId, projectId, changes) }

    @GraphQLDescription("Adds an origin alias to an issue (family union). Returns false if already present.")
    suspend fun syncAddOriginAlias(issueId: String, origin: String, dfe: DataFetchingEnvironment): Boolean =
        access.withPrincipal(dfe) {
            access.checkIssueInCallerScope(issueId)
            issues.addOriginAlias(issueId, origin)
        }

    @GraphQLDescription(
        """Finds (by IMS and native user id) or creates the IMSUser of a native account and updates its profile and
        templated fields. Returns the IMSUser id.
        """
    )
    suspend fun syncEnsureImsUser(
        imsId: String,
        user: SyncNativeUserInput,
        @GraphQLType("JSON")
        templatedFields: Any?,
        dfe: DataFetchingEnvironment
    ): String = access.withPrincipal(dfe) { users.ensureImsUser(imsId, user, templatedFields) }

    @GraphQLDescription(
        """Records a sync notification for an IMSProject (and optionally an issue, which must be in scope of the
        token)"""
    )
    suspend fun syncNotify(notification: SyncNotificationInput, dfe: DataFetchingEnvironment): Boolean =
        access.withPrincipal(dfe) {
            access.project(notification.projectId)
            notification.issueId?.let { access.checkIssueInCallerScope(it) }
            store.notify(notification)
            true
        }

    @GraphQLDescription(
        """Resolves sync notifications whose condition is gone: acknowledges the open notifications of an IMSProject
        with the given code, those of issueId (which must be in scope of the token), or those without an issue if
        issueId is null. acknowledgedAt is set, acknowledgedById stays null (resolved by the sync). Returns the number of
        notifications resolved.
        """
    )
    suspend fun syncResolveNotifications(
        projectId: String, issueId: String?, code: String, dfe: DataFetchingEnvironment
    ): Int = access.withPrincipal(dfe) {
        access.project(projectId)
        issueId?.let { access.checkIssueInCallerScope(it) }
        store.resolveNotifications(projectId, issueId, code)
    }
}
