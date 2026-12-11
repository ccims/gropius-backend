package gropius.apisync.dto

import com.expediagroup.graphql.generator.annotations.GraphQLDescription
import com.expediagroup.graphql.generator.annotations.GraphQLType
import gropius.model.sync.SyncLinkState
import gropius.model.sync.SyncLinkTrust

@GraphQLDescription("Result of a migration of data of the old sync")
class SyncMigrationResult(
    @GraphQLDescription("Number of IMS / IMSProject / IMSUser / IMSIssue nodes switched to the new templates")
    val switchedNodes: Int,
    @GraphQLDescription("Number of created SyncLinks (issue and comment links)")
    val createdLinks: Int,
    @GraphQLDescription("Number of links which already existed (idempotent re-run)")
    val existingLinks: Int,
    @GraphQLDescription("Skipped entries and warnings, human readable")
    val messages: List<String>
)

@GraphQLDescription("A comment mapping of the old sync")
class SyncLegacyCommentLinkInput(
    @GraphQLDescription(
        """The IssueComment. Must be a comment of the issue; may only be missing (hard deleted) for a TOMBSTONE link"""
    )
    val commentId: String,
    @GraphQLDescription("Native id of the comment, in the form the new adapter uses (GitHub: REST / database id)")
    val nativeId: String,
    @GraphQLDescription("Web url of the native comment")
    val nativeUrl: String?,
    @GraphQLDescription("The native comment was written by the sync (bot-authored). Default false")
    val owned: Boolean?,
    @GraphQLDescription("ACTIVE (default) or TOMBSTONE (deleted on one side, never re-imported / re-created)")
    val state: SyncLinkState?,
    @GraphQLDescription(
        """Engine link meta (JSON object, e.g. {correctionNativeId}), merged over {migratedFrom: <the issue link's
        migratedFrom>}"""
    )
    @GraphQLType("JSON")
    val meta: Any?
)

@GraphQLDescription(
    """An issue mapping of the old sync (e.g. exported from the MongoDB `issueConversionInformation` collection of
    sync-github, or from the IPraktikumRecord registry), with native ids in the form the new adapter uses"""
)
class SyncLegacyLinkInput(
    @GraphQLDescription(
        """The Gropius Issue. Must be on the IMSProject's Trackable or one of its sync scope Trackables, or already be
        linked to the IMSProject"""
    )
    val issueId: String,
    @GraphQLDescription("Native id of the issue, in the form the new adapter uses (GitHub: REST / database id)")
    val nativeId: String,
    @GraphQLDescription("Native issue number (GitHub number, GitLab iid)")
    val nativeNumber: String?,
    @GraphQLDescription("Web url of the native issue")
    val nativeUrl: String?,
    @GraphQLDescription("Comment mappings of the issue")
    val comments: List<SyncLegacyCommentLinkInput>?,
    @GraphQLDescription(
        """The native issue was created by the sync (exported from Gropius). Default false. Owned links keep the
        Gropius family origin of the issue; otherwise the native origin becomes the issue's origin if it has none"""
    )
    val owned: Boolean?,
    @GraphQLDescription("Default TRUSTED")
    val trust: SyncLinkTrust?,
    @GraphQLDescription("ACTIVE (default) or HELD (recognised, not synced until released, e.g. detached)")
    val state: SyncLinkState?,
    @GraphQLDescription("Engine merge base (JSON object, opaque to the backend). Default {} = first full compare")
    @GraphQLType("JSON")
    val base: Any?,
    @GraphQLDescription(
        """Engine link meta (JSON object), merged over {migratedFrom: "legacy-mapping"}, e.g. {migratedFrom:
        "ipraktikum", legacy: {...}, baseExact: true}"""
    )
    @GraphQLType("JSON")
    val meta: Any?,
    @GraphQLDescription(
        """Added to the issue's originAliases (e.g. ipraktikum:<bindingId>:<syncId>); must not be the origin or alias
        of another issue"""
    )
    val originAliases: List<String>?
)
