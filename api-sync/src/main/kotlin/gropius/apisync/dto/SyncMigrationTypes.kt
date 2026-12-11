package gropius.apisync.dto

import com.expediagroup.graphql.generator.annotations.GraphQLDescription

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
    @GraphQLDescription("The IssueComment")
    val commentId: String,
    @GraphQLDescription("Native id of the comment, in the form the new adapter uses (GitHub: REST / database id)")
    val nativeId: String,
    @GraphQLDescription("Web url of the native comment")
    val nativeUrl: String?
)

@GraphQLDescription(
    """An issue mapping of the old sync (e.g. exported from its MongoDB `issueConversionInformation` collection, with
    the GitHub GraphQL node id resolved to the database id / number / url)"""
)
class SyncLegacyLinkInput(
    @GraphQLDescription("The Gropius Issue")
    val issueId: String,
    @GraphQLDescription("Native id of the issue, in the form the new adapter uses (GitHub: REST / database id)")
    val nativeId: String,
    @GraphQLDescription("Native issue number (GitHub number, GitLab iid)")
    val nativeNumber: String?,
    @GraphQLDescription("Web url of the native issue")
    val nativeUrl: String?,
    @GraphQLDescription("Comment mappings of the issue")
    val comments: List<SyncLegacyCommentLinkInput>?
)
