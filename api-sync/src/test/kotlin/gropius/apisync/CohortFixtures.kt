package gropius.apisync

import gropius.authorization.GropiusAuthorizationContext
import gropius.model.architecture.Component
import gropius.model.architecture.ComponentVersion
import gropius.model.architecture.IMS
import gropius.model.architecture.IMSProject
import gropius.model.architecture.Project
import gropius.model.architecture.Trackable
import gropius.model.issue.Issue
import gropius.model.template.ComponentTemplate
import gropius.model.template.ComponentVersionTemplate
import gropius.model.template.style.ShapeType
import gropius.model.user.GropiusUser
import gropius.model.user.permission.ComponentPermission
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.runBlocking
import java.util.*

/*
 * Fixtures of the cohort sync tests (WP1b): Components in Projects, permissions on Components, moving issues between
 * Trackables, imports.
 */

/**
 * Creates a Component (with its own ComponentTemplate) and one ComponentVersion; adds the version to [projectId] if
 * given. Returns the Component id.
 */
fun ApiSyncTestBase.createComponent(projectId: String?, name: String = "Component"): String = runBlocking {
    val suffix = UUID.randomUUID().toString().take(8)
    val template = ComponentTemplate("CT $suffix", "", mutableMapOf(), false, false, null, ShapeType.RECT)
    template.componentVersionTemplate().value = ComponentVersionTemplate("CVT $suffix", "", mutableMapOf())
    val component = Component("$name $suffix", "", null, mutableMapOf())
    component.template().value = template
    val version = ComponentVersion("1.0", emptyList(), mutableMapOf())
    version.template().value = template.componentVersionTemplate().value
    component.versions() += version
    val saved = nodeRepository.save(component).awaitSingle() as Component
    if (projectId != null) {
        val project = nodeRepository.findById(projectId).awaitSingle() as Project
        project.components() += saved.versions().single()
        nodeRepository.save(project).awaitSingle()
    }
    saved.rawId!!
}

/**
 * Grants [user] a ComponentPermission with [entries] (e.g. READ, MANAGE_IMS, EXPORT_ISSUES) on the Component
 */
fun ApiSyncTestBase.grantComponent(componentId: String, user: GropiusAuthorizationContext, vararg entries: String): Unit =
    runBlocking {
        val permission = ComponentPermission("perm", "", entries.toMutableList(), false)
        permission.nodesWithPermission() += nodeRepository.findById(componentId).awaitSingle() as Component
        permission.users() += nodeRepository.findById(user.userId).awaitSingle() as GropiusUser
        nodeRepository.save(permission).awaitSingle()
    }

/**
 * Moves an issue to exactly the given Trackables (plain relationship change, no timeline events)
 */
fun ApiSyncTestBase.moveIssue(issueId: String, vararg trackableIds: String): Unit = inTransaction {
    val issue = nodeRepository.findById(issueId).awaitSingle() as Issue
    val targets = trackableIds.map { nodeRepository.findById(it).awaitSingle() as Trackable }
    issue.trackables().removeAll(issue.trackables().filter { it.rawId !in trackableIds })
    issue.trackables() += targets.filter { it !in issue.trackables() }
    nodeRepository.save(issue).awaitSingle()
}

/**
 * Creates a second IMSProject on the IMS of [fixture] for [trackableId] (e.g. a Component), returns its id
 */
fun ApiSyncTestBase.createImsProjectFor(fixture: ApiSyncTestBase.Fixture, trackableId: String): String = runBlocking {
    val ims = nodeRepository.findById(fixture.imsId).awaitSingle() as IMS
    val template = ims.template().value.imsProjectTemplate().value
    val fields = template.templateFieldSpecifications.keys.associateWith { "null" }.toMutableMap()
    fields["project"] = "\"owner/c-${UUID.randomUUID().toString().take(8)}\""
    val project = IMSProject("IMSProject for $trackableId", "", fields)
    project.template().value = template
    project.trackable().value = nodeRepository.findById(trackableId).awaitSingle() as Trackable
    project.ims().value = ims
    (nodeRepository.save(project).awaitSingle() as IMSProject).rawId!!
}

/**
 * Imports a native issue into the IMSProject of [fixture] (on its Trackable), returns the issue id
 */
fun ApiSyncTestBase.importNativeIssue(
    fixture: ApiSyncTestBase.Fixture, nativeId: String, token: String = ApiSyncTestBase.TOKEN
): String {
    val author = ensureUser(fixture, "a$nativeId", token = token)
    return graphql(
        """
        mutation(${'$'}projectId: String!, ${'$'}input: SyncImportIssueInput!) {
          syncImportIssue(projectId: ${'$'}projectId, input: ${'$'}input) { issueId }
        }
        """.trimIndent(),
        mapOf(
            "projectId" to fixture.imsProjectId,
            "input" to mapOf(
                "nativeId" to nativeId, "nativeNumber" to "1", "nativeUrl" to "https://x.example.org/$nativeId",
                "origin" to "${fixture.imsType}:cohort.example.org:issue:$nativeId:${UUID.randomUUID()}",
                "decision" to "NEW_ORIGINAL", "createdAt" to "2020-01-01T10:00:00Z", "authorImsUserId" to author,
                "title" to "T $nativeId", "body" to "B $nativeId", "open" to true, "changes" to emptyList<Any>()
            )
        ), token
    ).path("syncImportIssue").path("issueId").asString()
}

/**
 * Deletes all sync links of an issue (so that it is only "in scope" by its Trackables)
 */
fun ApiSyncTestBase.unlinkIssue(issueId: String): Unit = runBlocking {
    val links = graphql("{ syncLinksByNode(nodeId: \"$issueId\") { id } }").path("syncLinksByNode")
    for (i in 0 until links.size()) {
        graphql("mutation { syncDeleteLink(linkId: \"${links[i].path("id").asString()}\") }")
    }
}

/**
 * The elements of a JSON array (empty for other nodes)
 */
fun tools.jackson.databind.JsonNode.items(): List<tools.jackson.databind.JsonNode> = (0 until size()).map { get(it) }
