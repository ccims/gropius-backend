package gropius.apisync.service

import gropius.apisync.dto.SyncLegacyCommentLinkInput
import gropius.apisync.dto.SyncLegacyLinkInput
import gropius.apisync.dto.SyncMigrationResult
import gropius.apisync.store.LinkData
import gropius.apisync.store.SyncStore
import gropius.model.sync.*
import gropius.model.template.BaseTemplate
import gropius.model.user.GropiusUser
import gropius.model.user.IMSUser
import gropius.repository.template.IMSTemplateRepository
import gropius.service.sync.SyncChangeService
import gropius.service.sync.SyncScopeService
import gropius.util.schema.Schema
import gropius.util.schema.Validator
import kotlinx.coroutines.reactor.awaitSingle
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.net.URI
import java.security.MessageDigest

/**
 * Migration of data of the old syncs to the new sync (admin token only, all operations idempotent):
 * - [migrateLegacyIms]: switches an IMS (+ its IMSProjects, IMSUsers, IMSIssues) from the old templates to the
 *   templates registered for an IMS type, mapping templated fields (built-in rules of the old sync-github, an optional
 *   rename map and per-node override values), then runs [migrateImsIssues] for its IMSProjects. Switching the
 *   templates disconnects the IMS from workers that find their IMSs by template (e.g. upstream's sync-ipraktikum).
 * - [migrateImsIssues]: creates ACTIVE issue SyncLinks from the IMSIssues of an IMSProject
 * - [importLegacyLinks]: creates issue (+ comment) SyncLinks from an exported mapping of the old sync (MongoDB of
 *   sync-github, IPraktikumRecord registry of sync-ipraktikum), optionally with engine base / meta, owned, HELD /
 *   TOMBSTONE states and origin aliases
 * - [migrateScope]: replaces the sync scope Trackables of an IMSProject (cohort sync)
 *
 * Migrated links: decision=KNOWN_LINK, defaults owned=false, trust=TRUSTED, state=ACTIVE, empty base (the first cycle
 * does a full compare), `meta.migratedFrom`. Existing links are kept unchanged: a re-run with the same input is a
 * no-op. Inputs are validated completely before anything is written; an invalid input fails the whole call.
 */
@Service
class SyncMigrationService(
    private val store: SyncStore,
    private val access: SyncAccessService,
    private val issues: SyncIssueService,
    private val imsTemplateRepository: IMSTemplateRepository,
    private val syncChangeService: SyncChangeService,
    private val scopeService: SyncScopeService,
    private val validator: Validator,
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

    /**
     * A node of the migrated IMS with the label and target template of its kind
     */
    private class Target(val node: StoredNode, val label: String, val template: BaseTemplate<*, *>)

    /**
     * A validated issue link to create (see [SyncLegacyLinkInput])
     */
    private class LinkPlan(
        val issueId: String,
        val nativeId: String,
        val number: String?,
        val url: String?,
        val owned: Boolean = false,
        val trust: SyncLinkTrust = SyncLinkTrust.TRUSTED,
        val state: SyncLinkState = SyncLinkState.ACTIVE,
        val base: ObjectNode = JsonNodeFactory.instance.objectNode(),
        val meta: ObjectNode,
        val aliases: List<String> = emptyList(),
        val comments: List<CommentPlan> = emptyList()
    )

    /**
     * A validated comment link to create (see [SyncLegacyCommentLinkInput])
     *
     * @param exists false if the IssueComment does not exist any more (TOMBSTONE only)
     * @param origin the current origin of the IssueComment
     */
    private class CommentPlan(
        val commentId: String,
        val nativeId: String,
        val url: String?,
        val owned: Boolean,
        val state: SyncLinkState,
        val meta: ObjectNode,
        val exists: Boolean,
        val origin: String?
    )

    // ------------------------------------------------------------------ template switch

    /**
     * Switches an IMS of an old sync to the IMSTemplate registered for [imsType] and migrates its IMSIssues.
     *
     * Value of a templated field of the new template, per node: the override in [values] if it names the field (JSON
     * null clears), else the old field named by a [fieldMap] entry (`old -> new`), else the old field of the same
     * name, else a built-in rule of the old sync-github (`graphql-url` -> `<type>-url`, `read-user` -> `sync-user`,
     * `repo` -> `project`, IMSUser `username` property), else null. Mapped values are converted int <-> string where
     * the field type requires it; overrides are validated against the field schema instead. All other old fields are
     * removed. Nodes already on the target template are skipped (their overrides too), so a re-run is a no-op.
     *
     * @param imsId the IMS
     * @param imsType the IMS type (e.g. `github`); its templates must be registered (start the sync service once)
     * @param templateId the target IMSTemplate, defaults to the newest template registered for the type
     * @param fieldMap JSON object old field name -> new field name, for all node kinds; each new name must be a field
     *   of one of the target templates
     * @param values JSON object node id -> {field name -> value}; node ids must be the IMS or its IMSProjects /
     *   IMSUsers / IMSIssues, field names fields of the node's target template, values valid for the field (node
     *   references in fields with `gropius-node` metadata must exist; IMSUsers must belong to the IMS)
     * @throws IllegalArgumentException on invalid input (nothing is written)
     */
    suspend fun migrateLegacyIms(
        imsId: String, imsType: String, templateId: String?, fieldMap: Any? = null, values: Any? = null
    ): SyncMigrationResult {
        syncChangeService.sequence()
        val progress = Progress()
        val renames = parseFieldMap(fieldMap)
        val overrides = parseOverrides(values)
        val target = templateId ?: store.registeredTemplates(imsType).lastOrNull()
        ?: throw IllegalArgumentException(
            "No IMSTemplate is registered for '$imsType': start the sync service (syncEnsureTemplates) first"
        )
        require(store.imsTypeOfTemplate(target) == imsType) { "IMSTemplate $target is not registered for '$imsType'" }
        val template = imsTemplateRepository.findById(target).awaitSingle()
        val ims = nodes("MATCH (n:IMS {id: ${'$'}id})", imsId).singleOrNull()
            ?: throw IllegalArgumentException("IMS $imsId not found")
        val projectTemplate = template.imsProjectTemplate().value
        val userTemplate = template.imsUserTemplate().value
        val issueTemplate = template.imsIssueTemplate().value
        val targets = listOf(Target(ims, "IMS", template)) +
                nodes("MATCH (:IMS {id: ${'$'}id})-[:${IMS_PROJECT}]->(n:IMSProject)", imsId)
                    .map { Target(it, "IMSProject", projectTemplate) } +
                nodes("MATCH (:IMS {id: ${'$'}id})-[:${IMS_USER}]->(n:IMSUser)", imsId)
                    .map { Target(it, "IMSUser", userTemplate) } +
                nodes("MATCH (:IMS {id: ${'$'}id})-[:${IMS_PROJECT}]->(:IMSProject)<-[:${IMS_PROJECT}]-(n:IMSIssue)", imsId)
                    .map { Target(it, "IMSIssue", issueTemplate) }
        val newFields = listOf(template, projectTemplate, userTemplate, issueTemplate)
            .flatMap { it.templateFieldSpecifications.keys }.toSet()
        for ((old, new) in renames) {
            require(new in newFields) { "fieldMap: '$old' -> '$new': no target template has a field '$new'" }
        }
        val byId = targets.associateBy { it.node.id }
        for ((nodeId, fields) in overrides) {
            val node = byId[nodeId] ?: throw IllegalArgumentException(
                "values: $nodeId is not IMS $imsId or one of its IMSProjects / IMSUsers / IMSIssues"
            )
            for ((name, value) in fields.properties()) {
                val spec = node.template.templateFieldSpecifications[name] ?: throw IllegalArgumentException(
                    "values: ${node.label} $nodeId: the target template has no field '$name'"
                )
                val errors = validator.validate(objectMapper.readValue(spec, Schema::class.java), value)
                require(errors.isEmpty()) {
                    "values: ${node.label} $nodeId: invalid value for '$name' (${errors.joinToString { it.message }})"
                }
                checkNodeReference(objectMapper.readTree(spec), value, imsId, "values: ${node.label} $nodeId: '$name'")
            }
        }
        for (node in targets) {
            switch(node.node, node.label, node.template, imsType, renames, overrides[node.node.id], progress)
        }
        checkSyncUserConsent(imsId, progress)
        for (project in targets.filter { it.label == "IMSProject" }) {
            migrateImsIssues(project.node.id, progress)
        }
        return progress.result()
    }

    /**
     * Parses the `fieldMap` argument: JSON object of non-empty strings
     */
    private fun parseFieldMap(value: Any?): Map<String, String> {
        val node = json(value) ?: return emptyMap()
        require(node.isObject) { "fieldMap must be a JSON object (old field name -> new field name)" }
        return node.properties().associate { (old, new) ->
            require(old.isNotBlank() && new.isString && new.asString().isNotBlank()) {
                "fieldMap: '$old' must map to a non-empty field name"
            }
            old to new.asString()
        }
    }

    /**
     * Parses the `values` argument: JSON object node id -> JSON object field name -> value
     */
    private fun parseOverrides(value: Any?): Map<String, ObjectNode> {
        val node = json(value) ?: return emptyMap()
        require(node.isObject) { "values must be a JSON object (node id -> {field name -> value})" }
        return node.properties().associate { (id, fields) ->
            require(fields.isObject) { "values: $id must map to a JSON object (field name -> value)" }
            id to fields as ObjectNode
        }
    }

    /**
     * For fields with `gropius-node` metadata: a string value must be the id of a node of that kind; IMSUsers must
     * belong to the IMS
     */
    private suspend fun checkNodeReference(spec: JsonNode, value: JsonNode, imsId: String, where: String) {
        val kind = spec.path("metadata").path("gropius-node").asString("")
        if (kind.isBlank() || !value.isString) {
            return
        }
        val found = if (kind == "IMSUser") {
            store.query(
                "MATCH (:IMS {id: ${'$'}ims})-[:${IMS_USER}]->(u:IMSUser {id: ${'$'}id}) RETURN u.id AS id",
                mapOf("ims" to imsId, "id" to value.asString())
            )
        } else {
            store.query(
                "MATCH (n:BaseNode {id: ${'$'}id}) WHERE ${'$'}kind IN labels(n) RETURN n.id AS id",
                mapOf("id" to value.asString(), "kind" to kind)
            )
        }
        require(found.isNotEmpty()) {
            "$where: ${value.asString()} is not ${if (kind == "IMSUser") "an IMSUser of IMS $imsId" else "a $kind"}"
        }
    }

    /**
     * Switches one node to [template] (if not using it yet), mapping its templated fields
     */
    private suspend fun switch(
        node: StoredNode, label: String, template: BaseTemplate<*, *>, imsType: String,
        renames: Map<String, String>, override: ObjectNode?, progress: Progress
    ) {
        if (node.templateId == template.rawId) {
            return
        }
        val specs = template.templateFieldSpecifications
        val old = node.fields(objectMapper)
        val fields = specs.mapValues { (name, spec) ->
            val value = if (override != null && override.has(name)) {
                override.get(name).takeUnless { it.isNull }
            } else {
                mapField(name, imsType, old, node.props, renames)?.let { convert(it, spec) }?.also {
                    val schema = objectMapper.readValue(spec, Schema::class.java)
                    if (validator.validate(schema, it).isNotEmpty()) {
                        progress.messages += "$label ${node.id}: the mapped value of '$name' does not match the field schema, set it manually"
                    }
                }
            }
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
     * Value of the new templated field [name] from the old fields: an old field renamed to [name] by [renames], the
     * old field of the same name, or a known mapping of the old sync-github
     */
    private fun mapField(
        name: String, imsType: String, old: Map<String, JsonNode?>, props: Map<String, Any?>, renames: Map<String, String>
    ): JsonNode? {
        renames.entries.filter { it.value == name }.firstNotNullOfOrNull { old[it.key] }?.let { return it }
        old[name]?.let { return it }
        val text = JsonNodeFactory.instance
        return when {
            name == "$imsType-url" && old["graphql-url"]?.isString == true -> text.stringNode(webUrl(old["graphql-url"]!!.asString()))
            name == SYNC_USER -> old["read-user"]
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

    /**
     * Reports (as messages) if the IMS's `sync-user` is not usable by the new sync: not an IMSUser of the IMS, not
     * linked to a GropiusUser, or that user has not allowed syncing others on the IMS (consent given only on an
     * IMSProject, as the old sync-ipraktikum accepted it, does not count)
     */
    private suspend fun checkSyncUserConsent(imsId: String, progress: Progress) {
        val raw = store.query(
            "MATCH (ims:IMS {id: ${'$'}id}) RETURN ims.`${SyncStore.TEMPLATED_FIELDS_PREFIX}$SYNC_USER` AS v",
            mapOf("id" to imsId)
        ).firstOrNull()?.get("v") as String? ?: return
        val userId = runCatching { objectMapper.readTree(raw) }.getOrNull()?.takeIf { it.isString }?.asString() ?: return
        val row = store.query(
            """
            MATCH (ims:IMS {id: ${'$'}ims})-[:${IMS_USER}]->(u:IMSUser {id: ${'$'}user})
            OPTIONAL MATCH (u)-[:${IMSUser.GROPIUS_USER}]->(g:GropiusUser)
            RETURN g.id AS owner,
                   CASE WHEN g IS NULL THEN false ELSE EXISTS { (g)-[:${GropiusUser.CAN_SYNC_OTHERS}]->(ims) } END AS consent
            """.trimIndent(), mapOf("ims" to imsId, "user" to userId)
        ).firstOrNull()
        when {
            row == null -> progress.messages += "IMS $imsId: $SYNC_USER $userId is not an IMSUser of the IMS"
            row["owner"] == null -> progress.messages +=
                "IMS $imsId: $SYNC_USER $userId is not linked to a Gropius user yet (its owner must log in with that account)"
            row["consent"] != true -> progress.messages +=
                "IMS $imsId: the owner ${row["owner"]} of $SYNC_USER $userId has not allowed syncing others on the IMS (consent on an IMSProject does not count)"
        }
    }

    // ------------------------------------------------------------------ scope

    /**
     * Replaces the sync scope Trackables of an IMSProject (admin path, no user permission checks). The IMSProject's own
     * Trackable is ignored. Idempotent.
     *
     * @param projectId the IMSProject (of a registered IMS type)
     * @param trackableIds the new scope
     * @return the ids of the new scope, sorted
     * @throws IllegalArgumentException if an id is not a Trackable (nothing is written)
     */
    suspend fun migrateScope(projectId: String, trackableIds: List<String>): List<String> {
        syncChangeService.sequence()
        val ctx = access.project(projectId)
        val ids = trackableIds.distinct()
        val found = store.query(
            "MATCH (t:Trackable) WHERE t.id IN ${'$'}ids RETURN t.id AS id", mapOf("ids" to ids)
        ).map { it["id"] as String }.toSet()
        val missing = ids.filter { it !in found }
        require(missing.isEmpty()) { "Not a Trackable: ${missing.joinToString()}" }
        return scopeService.replaceScope(projectId, ids.filter { it != ctx.trackable.rawId })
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
            MATCH (ii:IMSIssue)-[:${IMS_PROJECT}]->(:IMSProject {id: ${'$'}id})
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
            val plan = LinkPlan(
                row["issueId"] as String, nativeId, fields["number"]?.let { if (it.isString) it.asString() else it.toString() },
                fields["url"]?.takeIf { it.isString }?.asString(), meta = migratedFrom("ims-issue")
            )
            linkIssue(ctx, plan, false, progress)
        }
    }

    /**
     * Creates issue / comment links from the mapping of an old sync. Validates all entries first (unknown or foreign
     * ids, states, JSON objects); then creates missing links. Existing links (by native id) are kept unchanged, origin
     * aliases are added if missing, so a re-run is a no-op. The IMSIssue of (issue, IMSProject) is created or updated
     * (id, number, url) when the issue link is created.
     */
    suspend fun importLegacyLinks(projectId: String, links: List<SyncLegacyLinkInput>): SyncMigrationResult {
        syncChangeService.sequence()
        val ctx = access.project(projectId)
        val progress = Progress()
        val plans = links.mapIndexed { index, link -> validateLink(ctx, "links[$index]", link) }
        for (plan in plans) {
            linkIssue(ctx, plan, true, progress)
        }
        return progress.result()
    }

    /**
     * Validates one legacy link input
     */
    private suspend fun validateLink(ctx: ProjectContext, where: String, link: SyncLegacyLinkInput): LinkPlan {
        require(link.nativeId.isNotBlank()) { "$where: nativeId must not be empty" }
        val state = link.state ?: SyncLinkState.ACTIVE
        require(state == SyncLinkState.ACTIVE || state == SyncLinkState.HELD) {
            "$where: state must be ACTIVE or HELD, not $state"
        }
        val trackables = store.query(
            """
            MATCH (i:Issue {id: ${'$'}id})
            OPTIONAL MATCH (t:Trackable)-[:ISSUE]->(i)
            RETURN i.id AS id, collect(t.id) AS trackables
            """.trimIndent(), mapOf("id" to link.issueId)
        ).firstOrNull()?.get("trackables") ?: throw IllegalArgumentException("$where: Issue ${link.issueId} not found")
        @Suppress("UNCHECKED_CAST")
        val onScope = (trackables as List<String>).any { it in ctx.trackableIds }
        require(onScope || store.hasIssueLink(ctx.projectId, link.issueId)) {
            "$where: Issue ${link.issueId} is neither on the Trackable nor on a sync scope Trackable of IMSProject " +
                    "${ctx.projectId} (add scope Trackables with syncMigrateScope first)"
        }
        val aliases = (link.originAliases ?: emptyList()).distinct()
        for (alias in aliases) {
            require(alias.isNotBlank()) { "$where: origin aliases must not be empty" }
            val owner = store.query(
                """
                MATCH (i:Issue) WHERE i.id <> ${'$'}id AND (i.origin = ${'$'}alias OR ${'$'}alias IN i.originAliases)
                RETURN i.id AS id LIMIT 1
                """.trimIndent(), mapOf("id" to link.issueId, "alias" to alias)
            ).firstOrNull()?.get("id")
            require(owner == null) { "$where: origin alias $alias belongs to Issue $owner" }
        }
        val meta = migratedFrom("legacy-mapping").also { it.setAll(jsonObject(link.meta, "$where.meta")) }
        val comments = (link.comments ?: emptyList()).mapIndexed { index, comment ->
            validateComment("$where.comments[$index]", link.issueId, comment, meta.path("migratedFrom").asString())
        }
        return LinkPlan(
            issueId = link.issueId, nativeId = link.nativeId, number = link.nativeNumber, url = link.nativeUrl,
            owned = link.owned ?: false, trust = link.trust ?: SyncLinkTrust.TRUSTED, state = state,
            base = jsonObject(link.base, "$where.base"), meta = meta, aliases = aliases, comments = comments
        )
    }

    /**
     * Validates one legacy comment link input
     */
    private suspend fun validateComment(
        where: String, issueId: String, comment: SyncLegacyCommentLinkInput, source: String
    ): CommentPlan {
        require(comment.nativeId.isNotBlank()) { "$where: nativeId must not be empty" }
        val state = comment.state ?: SyncLinkState.ACTIVE
        require(state == SyncLinkState.ACTIVE || state == SyncLinkState.TOMBSTONE) {
            "$where: state must be ACTIVE or TOMBSTONE, not $state"
        }
        val row = store.query(
            """
            MATCH (c:BaseNode {id: ${'$'}id})
            OPTIONAL MATCH (i:Issue)-[:TIMELINE]->(c)
            RETURN 'IssueComment' IN labels(c) AS comment, i.id AS issueId, c.origin AS origin
            """.trimIndent(), mapOf("id" to comment.commentId)
        ).firstOrNull()
        if (row == null) {
            require(state == SyncLinkState.TOMBSTONE) {
                "$where: IssueComment ${comment.commentId} not found (only TOMBSTONE links may name deleted comments)"
            }
        } else {
            require(row["comment"] == true && row["issueId"] == issueId) {
                "$where: ${comment.commentId} is not an IssueComment of Issue $issueId"
            }
        }
        return CommentPlan(
            commentId = comment.commentId, nativeId = comment.nativeId, url = comment.nativeUrl,
            owned = comment.owned ?: false, state = state,
            meta = migratedFrom(source).also { it.setAll(jsonObject(comment.meta, "$where.meta")) },
            exists = row != null, origin = row?.get("origin") as String?
        )
    }

    /**
     * Creates the issue link (and comment links) and adds origin aliases. For links of native issues not created by
     * the sync (not owned) it sets the family origin of the issue if it has none and marks the issue as IMPORTED;
     * timeline items authored by IMSUsers of the IMS are marked as IMPORTED from the project in both cases (the old
     * sync wrote them with the IMSUser as author).
     */
    private suspend fun linkIssue(ctx: ProjectContext, plan: LinkPlan, createImsIssue: Boolean, progress: Progress) {
        val projectId = ctx.projectId
        val mode = originMode(ctx)
        val existing = store.findLinkByNative(projectId, SyncLinkKind.ISSUE, plan.nativeId)
        if (existing != null) {
            progress.existing++
            if (existing.nodeId != plan.issueId) {
                progress.messages += "Native issue ${plan.nativeId} in $projectId is already linked to ${existing.nodeId}, not to ${plan.issueId}"
                return
            }
        } else {
            val other = store.findLinksByNode(plan.issueId).firstOrNull {
                it.projectId == projectId && it.kind == SyncLinkKind.ISSUE && it.state != SyncLinkState.TOMBSTONE
            }
            if (other != null) {
                progress.messages += "Issue ${plan.issueId} is already linked to native issue ${other.nativeId} in $projectId, ${plan.nativeId} skipped"
                return
            }
            val issueOrigin = store.query("MATCH (i:Issue {id: ${'$'}id}) RETURN i.origin AS o", mapOf("id" to plan.issueId))
                .firstOrNull()?.get("o") as String?
            val origin = issueOrigin ?: if (plan.owned) {
                "gropius:${store.instanceId()}:issue:${plan.issueId}"
            } else {
                origin(ctx, mode, "issue", plan.nativeId)
            }
            store.upsertLink(
                linkData(
                    projectId, SyncLinkKind.ISSUE, plan.issueId, null, plan.nativeId, plan.number, plan.url, null,
                    origin, plan.owned, plan.trust, plan.state, plan.base, plan.meta
                )
            )
            progress.created++
            markIssue(ctx, plan.issueId, plan.nativeId, origin, !plan.owned)
            if (createImsIssue) {
                issues.ensureImsIssue(plan.issueId, ctx, plan.nativeId, plan.url, plan.number)
            }
        }
        if (plan.aliases.isNotEmpty()) {
            store.query(
                """
                MATCH (i:Issue {id: ${'$'}id})
                WITH i, [a IN ${'$'}aliases WHERE a <> coalesce(i.origin, '') AND NOT a IN coalesce(i.originAliases, [])] AS added
                WHERE size(added) > 0
                SET i.originAliases = coalesce(i.originAliases, []) + added
                """.trimIndent(), mapOf("id" to plan.issueId, "aliases" to plan.aliases)
            )
        }
        for (comment in plan.comments) {
            val existingComment = store.findLinkByNative(projectId, SyncLinkKind.COMMENT, comment.nativeId)
            if (existingComment != null) {
                progress.existing++
                if (existingComment.nodeId != comment.commentId) {
                    progress.messages += "Native comment ${comment.nativeId} in $projectId is already linked to ${existingComment.nodeId}, not to ${comment.commentId}"
                }
                continue
            }
            val origin = comment.origin ?: if (comment.owned) {
                "gropius:${store.instanceId()}:comment:${comment.commentId}"
            } else {
                origin(ctx, mode, "comment", comment.nativeId)
            }
            store.upsertLink(
                linkData(
                    projectId, SyncLinkKind.COMMENT, comment.commentId, plan.issueId, comment.nativeId, null,
                    comment.url, plan.nativeId, origin, comment.owned, SyncLinkTrust.TRUSTED, comment.state,
                    JsonNodeFactory.instance.objectNode(), comment.meta
                )
            )
            if (comment.exists && !comment.owned) {
                store.query(
                    "MATCH (c:IssueComment {id: ${'$'}id}) SET c.origin = coalesce(c.origin, ${'$'}origin)",
                    mapOf("id" to comment.commentId, "origin" to origin)
                )
            }
            progress.created++
        }
    }

    private fun linkData(
        projectId: String, kind: SyncLinkKind, nodeId: String, issueNodeId: String?, nativeId: String,
        number: String?, url: String?, nativeIssueId: String?, origin: String, owned: Boolean, trust: SyncLinkTrust,
        state: SyncLinkState, base: JsonNode, meta: JsonNode
    ) = LinkData(
        projectId = projectId, kind = kind, nodeId = nodeId, issueNodeId = issueNodeId, nativeId = nativeId,
        nativeNumber = number, nativeUrl = url, nativeIssueId = nativeIssueId, origin = origin, path = emptyList(),
        hops = 0, owned = owned, trust = trust, state = state, decision = SyncIdentityDecision.KNOWN_LINK,
        fingerprint = null, base = base, nativeAuthorIsBot = false, nativeCreatedAt = null, lastSyncedAt = null,
        meta = meta
    )

    private fun migratedFrom(source: String): ObjectNode = JsonNodeFactory.instance.objectNode().put("migratedFrom", source)

    /**
     * Sets the family origin of the issue (if none) and marks the issue (if [imported]) and its timeline items authored
     * by IMSUsers of the IMS as IMPORTED from the IMSProject (heuristic: the old sync created them with the IMSUser as
     * author)
     */
    private suspend fun markIssue(ctx: ProjectContext, issueId: String, nativeId: String, origin: String, imported: Boolean) {
        store.query(
            """
            MATCH (i:Issue {id: ${'$'}id})
            FOREACH (_ IN CASE WHEN ${'$'}imported THEN [1] ELSE [] END | SET i.origin = coalesce(i.origin, ${'$'}origin))
            WITH i
            OPTIONAL MATCH (i)-[:CREATED_BY]->(u:IMSUser)<-[:USER]-(:IMS {id: ${'$'}imsId})
            WITH i, count(u) AS byIms
            MATCH (p:IMSProject {id: ${'$'}projectId})
            FOREACH (_ IN CASE WHEN ${'$'}imported AND byIms > 0 AND i.provenanceKind IS NULL THEN [1] ELSE [] END |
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
            mapOf(
                "id" to issueId, "origin" to origin, "imsId" to ctx.ims.rawId, "projectId" to ctx.projectId,
                "nativeId" to nativeId, "imported" to imported
            )
        )
    }

    // ------------------------------------------------------------------ JSON arguments

    private fun json(value: Any?): JsonNode? = when (value) {
        null -> null
        is JsonNode -> value.takeUnless { it.isNull }
        else -> objectMapper.valueToTree<JsonNode>(value).takeUnless { it.isNull }
    }

    /**
     * A JSON object argument (copy), empty if null
     */
    private fun jsonObject(value: Any?, where: String): ObjectNode {
        val node = json(value) ?: return JsonNodeFactory.instance.objectNode()
        require(node.isObject) { "$where must be a JSON object" }
        return (node as ObjectNode).deepCopy()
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

    companion object {
        /** Relationship IMS -> IMSProject and IMSIssue -> IMSProject */
        private const val IMS_PROJECT = "PROJECT"

        /** Relationship IMS -> IMSUser */
        private const val IMS_USER = "USER"

        /** IMS field of the sync account (old sync-github / sync-ipraktikum: `read-user`) */
        private const val SYNC_USER = "sync-user"
    }
}
