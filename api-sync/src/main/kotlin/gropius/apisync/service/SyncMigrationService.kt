package gropius.apisync.service

import gropius.apisync.dto.SyncLegacyCommentLinkInput
import gropius.apisync.dto.SyncLegacyLinkInput
import gropius.apisync.dto.SyncMigrationResult
import gropius.apisync.store.LinkData
import gropius.apisync.store.SyncStore
import gropius.model.sync.*
import gropius.model.template.BaseTemplate
import gropius.repository.template.IMSTemplateRepository
import gropius.service.sync.SyncChangeService
import kotlinx.coroutines.reactor.awaitSingle
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.JsonNodeFactory
import java.net.URI
import java.security.MessageDigest

/**
 * Migration of data of the old sync (sync-github / sync-jira before the rework) to the new sync:
 * - [migrateLegacyIms]: switches an IMS (+ its IMSProjects, IMSUsers, IMSIssues) from the old templates to the
 *   templates registered for an IMS type, mapping templated fields, then runs [migrateImsIssues] for its IMSProjects
 * - [migrateImsIssues]: creates ACTIVE issue SyncLinks from the IMSIssues of an IMSProject
 * - [importLegacyLinks]: creates issue (+ comment) SyncLinks from the mapping of the old sync (MongoDB)
 *
 * Migrated links: owned=false, trust=TRUSTED, decision=KNOWN_LINK, empty base (the first cycle does a full compare),
 * `meta.migratedFrom`. All operations are idempotent: existing links are kept.
 */
@Service
class SyncMigrationService(
    private val store: SyncStore,
    private val access: SyncAccessService,
    private val issues: SyncIssueService,
    private val imsTemplateRepository: IMSTemplateRepository,
    private val syncChangeService: SyncChangeService,
    private val objectMapper: ObjectMapper
) {

    /**
     * Counters / messages of one migration call
     */
    private class Progress {
        var switched = 0
        var created = 0
        var existing = 0
        val messages = mutableListOf<String>()

        fun result() = SyncMigrationResult(switched, created, existing, messages)
    }

    /**
     * A templated node as stored
     */
    private class StoredNode(val id: String, val templateId: String?, val props: Map<String, Any?>) {
        fun fields(objectMapper: ObjectMapper): Map<String, JsonNode?> =
            props.filterKeys { it.startsWith(SyncStore.TEMPLATED_FIELDS_PREFIX) }.map { (k, v) ->
                k.removePrefix(SyncStore.TEMPLATED_FIELDS_PREFIX) to (v as String?)?.let {
                    runCatching { objectMapper.readTree(it) }.getOrNull()
                }?.takeUnless { it.isNull }
            }.toMap()
    }

    // ------------------------------------------------------------------ template switch

    /**
     * Switches an IMS of the old sync to the IMSTemplate registered for [imsType] and migrates its IMSIssues.
     *
     * @param imsId the IMS
     * @param imsType the IMS type (e.g. `github`); its templates must be registered (start the sync service once)
     * @param templateId the target IMSTemplate, defaults to the newest template registered for the type
     */
    suspend fun migrateLegacyIms(imsId: String, imsType: String, templateId: String?): SyncMigrationResult {
        syncChangeService.sequence()
        val progress = Progress()
        val target = templateId ?: store.registeredTemplates(imsType).lastOrNull()
        ?: throw IllegalArgumentException(
            "No IMSTemplate is registered for '$imsType': start the sync service (syncEnsureTemplates) first"
        )
        require(store.imsTypeOfTemplate(target) == imsType) { "IMSTemplate $target is not registered for '$imsType'" }
        val template = imsTemplateRepository.findById(target).awaitSingle()
        val ims = nodes("MATCH (n:IMS {id: ${'$'}id})", imsId).singleOrNull()
            ?: throw IllegalArgumentException("IMS $imsId not found")
        switch(ims, "IMS", template, imsType, progress)
        for (project in nodes("MATCH (:IMS {id: ${'$'}id})-[:PROJECT]->(n:IMSProject)", imsId)) {
            switch(project, "IMSProject", template.imsProjectTemplate().value, imsType, progress)
        }
        for (user in nodes("MATCH (:IMS {id: ${'$'}id})-[:USER]->(n:IMSUser)", imsId)) {
            switch(user, "IMSUser", template.imsUserTemplate().value, imsType, progress)
        }
        val imsIssues = nodes("MATCH (:IMS {id: ${'$'}id})-[:PROJECT]->(:IMSProject)<-[:PROJECT]-(n:IMSIssue)", imsId)
        for (imsIssue in imsIssues) {
            switch(imsIssue, "IMSIssue", template.imsIssueTemplate().value, imsType, progress)
        }
        for (project in nodes("MATCH (:IMS {id: ${'$'}id})-[:PROJECT]->(n:IMSProject)", imsId)) {
            migrateImsIssues(project.id, progress)
        }
        return progress.result()
    }

    /**
     * Switches one node to [template] (if not using it yet), mapping its templated fields
     */
    private suspend fun switch(
        node: StoredNode, label: String, template: BaseTemplate<*, *>, imsType: String, progress: Progress
    ) {
        if (node.templateId == template.rawId) {
            return
        }
        val specs = template.templateFieldSpecifications
        val old = node.fields(objectMapper)
        val fields = specs.mapValues { (name, spec) ->
            val value = mapField(name, imsType, old, node.props)?.let { convert(it, spec) }
            if (value == null && !objectMapper.readTree(spec).path("nullable").asBoolean(false)) {
                progress.messages += "$label ${node.id}: required templated field '$name' could not be derived, set it manually"
            }
            value
        }
        store.query(
            """
            MATCH (n:$label {id: ${'$'}id})
            OPTIONAL MATCH (:BaseTemplate)-[r:${BaseTemplate.USED_IN}]->(n)
            DELETE r
            WITH DISTINCT n
            MATCH (t:BaseTemplate {id: ${'$'}templateId})
            CREATE (t)-[:${BaseTemplate.USED_IN}]->(n)
            WITH n
            FOREACH (k IN [k IN keys(n) WHERE k STARTS WITH '${SyncStore.TEMPLATED_FIELDS_PREFIX}'] | SET n[k] = null)
            SET n += ${'$'}props
            """.trimIndent(),
            mapOf(
                "id" to node.id, "templateId" to template.rawId,
                "props" to fields.map { (k, v) ->
                    SyncStore.TEMPLATED_FIELDS_PREFIX + k to objectMapper.writeValueAsString(v ?: JsonNodeFactory.instance.nullNode())
                }.toMap()
            )
        )
        progress.switched++
    }

    /**
     * Value of the new templated field [name] from the old fields: same name, or a known mapping of the old sync
     */
    private fun mapField(name: String, imsType: String, old: Map<String, JsonNode?>, props: Map<String, Any?>): JsonNode? {
        old[name]?.let { return it }
        val text = JsonNodeFactory.instance
        return when {
            name == "$imsType-url" && old["graphql-url"]?.isString == true -> text.stringNode(webUrl(old["graphql-url"]!!.asString()))
            name == "sync-user" -> old["read-user"]
            name == "project" && old["repo"]?.isObject == true -> {
                val repo = old["repo"]!!
                text.stringNode("${repo.path("owner").asString()}/${repo.path("repo").asString()}")
            }
            name == "username" -> (props["username"] as String?)?.let { text.stringNode(it) }
            else -> null
        }
    }

    /**
     * Converts a value to the JTD type of [spec] where possible (int <-> string)
     */
    private fun convert(value: JsonNode, spec: String): JsonNode? {
        val type = objectMapper.readTree(spec).path("type").asString("")
        return when {
            type == "string" && value.isNumber -> JsonNodeFactory.instance.stringNode(value.asString())
            type in setOf("int32", "int16", "int8", "uint32", "uint16", "uint8") && value.isString ->
                value.asString().toLongOrNull()?.let { JsonNodeFactory.instance.numberNode(it) }
            else -> value
        }
    }

    // ------------------------------------------------------------------ links

    /**
     * Creates issue links for all IMSIssues of an IMSProject (whose IMS uses a registered template)
     */
    suspend fun migrateImsIssues(projectId: String): SyncMigrationResult {
        syncChangeService.sequence()
        return Progress().also { migrateImsIssues(projectId, it) }.result()
    }

    private suspend fun migrateImsIssues(projectId: String, progress: Progress) {
        val ctx = access.project(projectId)
        val rows = store.query(
            """
            MATCH (ii:IMSIssue)-[:PROJECT]->(:IMSProject {id: ${'$'}id})
            MATCH (ii)-[:ISSUE]->(i:Issue)
            RETURN ii {.*} AS ii, i.id AS issueId
            """.trimIndent(), mapOf("id" to projectId)
        )
        for (row in rows) {
            @Suppress("UNCHECKED_CAST")
            val fields = StoredNode("", null, row["ii"] as Map<String, Any?>).fields(objectMapper)
            val nativeId = fields["id"]?.let { if (it.isString) it.asString() else it.toString() }
            if (nativeId.isNullOrBlank()) {
                progress.messages += "IMSIssue of Issue ${row["issueId"]} in $projectId has no id, skipped"
                continue
            }
            linkIssue(
                ctx, row["issueId"] as String, nativeId, fields["number"]?.let { if (it.isString) it.asString() else it.toString() },
                fields["url"]?.takeIf { it.isString }?.asString(), "ims-issue", emptyList(), false, progress
            )
        }
    }

    /**
     * Creates issue / comment links from the mapping of the old sync
     */
    suspend fun importLegacyLinks(projectId: String, links: List<SyncLegacyLinkInput>): SyncMigrationResult {
        syncChangeService.sequence()
        val ctx = access.project(projectId)
        val progress = Progress()
        for (link in links) {
            val onTrackable = store.query(
                "MATCH (:Trackable {id: ${'$'}t})-[:ISSUE]->(i:Issue {id: ${'$'}id}) RETURN i.id AS id",
                mapOf("t" to ctx.trackable.rawId, "id" to link.issueId)
            ).isNotEmpty()
            if (!onTrackable) {
                progress.messages += "Issue ${link.issueId} is not on the trackable of $projectId, skipped"
                continue
            }
            linkIssue(
                ctx, link.issueId, link.nativeId, link.nativeNumber, link.nativeUrl, "legacy-mapping",
                link.comments ?: emptyList(), true, progress
            )
        }
        return progress.result()
    }

    /**
     * Creates the issue link (and comment links), sets the family origin of the issue if it has none and marks items
     * authored by IMSUsers of the IMS as IMPORTED from the project (they were imported by the old sync)
     */
    private suspend fun linkIssue(
        ctx: ProjectContext,
        issueId: String,
        nativeId: String,
        number: String?,
        url: String?,
        source: String,
        comments: List<SyncLegacyCommentLinkInput>,
        createImsIssue: Boolean,
        progress: Progress
    ) {
        val projectId = ctx.projectId
        val mode = originMode(ctx)
        val existing = store.findLinkByNative(projectId, SyncLinkKind.ISSUE, nativeId)
        if (existing != null) {
            progress.existing++
            if (existing.nodeId != issueId) {
                progress.messages += "Native issue $nativeId in $projectId is already linked to ${existing.nodeId}, not to $issueId"
                return
            }
        } else {
            val other = store.findLinksByNode(issueId).firstOrNull {
                it.projectId == projectId && it.kind == SyncLinkKind.ISSUE && it.state != SyncLinkState.TOMBSTONE
            }
            if (other != null) {
                progress.messages += "Issue $issueId is already linked to native issue ${other.nativeId} in $projectId, $nativeId skipped"
                return
            }
            val issueOrigin = store.query("MATCH (i:Issue {id: ${'$'}id}) RETURN i.origin AS o", mapOf("id" to issueId))
                .firstOrNull()?.get("o") as String?
            val origin = issueOrigin ?: origin(ctx, mode, "issue", nativeId)
            store.upsertLink(linkData(projectId, SyncLinkKind.ISSUE, issueId, null, nativeId, number, url, null, origin, source))
            progress.created++
            markIssue(ctx, issueId, nativeId, origin)
            if (createImsIssue) {
                issues.ensureImsIssue(issueId, access.project(projectId), nativeId, url, number)
            }
        }
        for (comment in comments) {
            val commentOrigin = store.query(
                "MATCH (:Issue {id: ${'$'}issue})-[:TIMELINE]->(c:IssueComment {id: ${'$'}id}) RETURN c.origin AS o, true AS found",
                mapOf("issue" to issueId, "id" to comment.commentId)
            ).firstOrNull()
            if (commentOrigin == null) {
                progress.messages += "IssueComment ${comment.commentId} is not part of Issue $issueId, skipped"
                continue
            }
            if (store.findLinkByNative(projectId, SyncLinkKind.COMMENT, comment.nativeId) != null) {
                progress.existing++
                continue
            }
            val origin = commentOrigin["o"] as String? ?: origin(ctx, mode, "comment", comment.nativeId)
            store.upsertLink(
                linkData(
                    projectId, SyncLinkKind.COMMENT, comment.commentId, issueId, comment.nativeId, null,
                    comment.nativeUrl, nativeId, origin, source
                )
            )
            store.query(
                "MATCH (c:IssueComment {id: ${'$'}id}) SET c.origin = coalesce(c.origin, ${'$'}origin)",
                mapOf("id" to comment.commentId, "origin" to origin)
            )
            progress.created++
        }
    }

    private fun linkData(
        projectId: String, kind: SyncLinkKind, nodeId: String, issueNodeId: String?, nativeId: String,
        number: String?, url: String?, nativeIssueId: String?, origin: String, source: String
    ) = LinkData(
        projectId = projectId, kind = kind, nodeId = nodeId, issueNodeId = issueNodeId, nativeId = nativeId,
        nativeNumber = number, nativeUrl = url, nativeIssueId = nativeIssueId, origin = origin, path = emptyList(),
        hops = 0, owned = false, trust = SyncLinkTrust.TRUSTED, state = SyncLinkState.ACTIVE,
        decision = SyncIdentityDecision.KNOWN_LINK, fingerprint = null, base = JsonNodeFactory.instance.objectNode(),
        nativeAuthorIsBot = false, nativeCreatedAt = null, lastSyncedAt = null,
        meta = JsonNodeFactory.instance.objectNode().put("migratedFrom", source)
    )

    /**
     * Sets the family origin of the issue (if none) and marks the issue and its timeline items authored by IMSUsers of
     * the IMS as IMPORTED from the IMSProject (heuristic: the old sync created them with the IMSUser as author)
     */
    private suspend fun markIssue(ctx: ProjectContext, issueId: String, nativeId: String, origin: String) {
        store.query(
            """
            MATCH (i:Issue {id: ${'$'}id})
            SET i.origin = coalesce(i.origin, ${'$'}origin)
            WITH i
            OPTIONAL MATCH (i)-[:CREATED_BY]->(u:IMSUser)<-[:USER]-(:IMS {id: ${'$'}imsId})
            WITH i, count(u) AS byIms
            MATCH (p:IMSProject {id: ${'$'}projectId})
            FOREACH (_ IN CASE WHEN byIms > 0 AND i.provenanceKind IS NULL THEN [1] ELSE [] END |
                SET i.provenanceKind = 'IMPORTED', i.provenanceProjectId = ${'$'}projectId,
                    i.provenanceNativeId = ${'$'}nativeId, i.provenanceHops = 0
                MERGE (i)-[:${gropius.model.issue.Issue.IMPORTED_FROM}]->(p))
            WITH i, p
            OPTIONAL MATCH (i)-[:TIMELINE]->(x:TimelineItem)-[:CREATED_BY]->(:IMSUser)<-[:USER]-(:IMS {id: ${'$'}imsId})
            WHERE x.provenanceKind IS NULL
            SET x.provenanceKind = 'IMPORTED', x.provenanceProjectId = ${'$'}projectId, x.provenanceHops = 0
            WITH x WHERE x:Comment AND x.bodyProvenanceKind IS NULL
            SET x.bodyProvenanceKind = 'IMPORTED', x.bodyProvenanceProjectId = ${'$'}projectId, x.bodyProvenanceHops = 0
            """.trimIndent(),
            mapOf("id" to issueId, "origin" to origin, "imsId" to ctx.ims.rawId, "projectId" to ctx.projectId, "nativeId" to nativeId)
        )
    }

    // ------------------------------------------------------------------ origins (same rules as sync-core OriginIds)

    private fun originMode(ctx: ProjectContext): String {
        fun mode(fields: Map<String, String>) = fields["sync-policy"]?.let {
            runCatching { objectMapper.readTree(it).path("originMode").asString("") }.getOrNull()
        }?.uppercase()?.takeIf { it.isNotBlank() }
        return mode(ctx.project.templatedFields) ?: mode(ctx.ims.templatedFields) ?: "PLAIN"
    }

    /**
     * Canonical origin of a native item, like sync-core's `OriginIds.native` with the adapters' origin host
     * (host of the IMS field `<type>-url`)
     */
    private fun origin(ctx: ProjectContext, mode: String, kind: String, nativeId: String): String {
        val url = ctx.ims.templatedFields["${ctx.imsType}-url"]?.let { runCatching { objectMapper.readTree(it) }.getOrNull() }
            ?.takeIf { it.isString }?.asString()
            ?: throw IllegalArgumentException("IMS ${ctx.ims.rawId} has no ${ctx.imsType}-url")
        val host = url.substringAfter("://", url).substringBefore('/').lowercase()
        val plain = "${ctx.imsType.lowercase()}:$host:$kind:$nativeId"
        return if (mode == "HASHED") "h:" + base32(MessageDigest.getInstance("SHA-256").digest(plain.toByteArray())).take(26).lowercase() else plain
    }

    private fun base32(bytes: ByteArray): String {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        val sb = StringBuilder()
        var buffer = 0
        var bits = 0
        for (b in bytes) {
            buffer = (buffer shl 8) or (b.toInt() and 0xff)
            bits += 8
            while (bits >= 5) {
                sb.append(alphabet[(buffer shr (bits - 5)) and 31])
                bits -= 5
            }
        }
        if (bits > 0) sb.append(alphabet[(buffer shl (5 - bits)) and 31])
        return sb.toString()
    }

    /**
     * Web url from the old `graphql-url` (`https://api.github.com/graphql` -> `https://github.com`,
     * `https://ghe.example.org/api/graphql` -> `https://ghe.example.org`)
     */
    private fun webUrl(graphqlUrl: String): String {
        val uri = URI(graphqlUrl)
        return if (uri.host.equals("api.github.com", ignoreCase = true)) "https://github.com" else "${uri.scheme}://${uri.authority}"
    }

    // ------------------------------------------------------------------ helpers

    private suspend fun nodes(match: String, id: String): List<StoredNode> {
        return store.query(
            """
            $match
            OPTIONAL MATCH (t:BaseTemplate)-[:${BaseTemplate.USED_IN}]->(n)
            RETURN n {.*} AS n, t.id AS templateId
            """.trimIndent(), mapOf("id" to id)
        ).map {
            @Suppress("UNCHECKED_CAST")
            val props = it["n"] as Map<String, Any?>
            StoredNode(props["id"] as String, it["templateId"] as String?, props)
        }
    }
}
