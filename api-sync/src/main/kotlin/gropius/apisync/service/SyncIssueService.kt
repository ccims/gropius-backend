package gropius.apisync.service

import gropius.apisync.dto.*
import gropius.model.sync.*
import gropius.apisync.store.LinkData
import gropius.apisync.store.SyncStore
import gropius.model.common.AuditedNode
import gropius.model.issue.Issue
import gropius.model.issue.Label
import gropius.model.issue.timeline.*
import gropius.model.sync.ProvenanceKind
import gropius.model.template.IssueState
import gropius.model.template.IssueTemplate
import gropius.model.template.IssueType
import gropius.model.user.User
import gropius.model.architecture.IMSIssue
import gropius.repository.architecture.IMSIssueRepository
import gropius.repository.common.NodeRepository
import gropius.repository.issue.IssueRepository
import gropius.repository.issue.timeline.IssueCommentRepository
import gropius.repository.template.IssueTemplateRepository
import gropius.repository.template.IssueTypeRepository
import gropius.service.NodeBatchUpdateContext
import gropius.service.issue.IssueAggregationUpdater
import gropius.service.issue.IssueService
import gropius.service.sync.SyncChangeService
import gropius.service.template.TemplatedNodeService
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.time.OffsetDateTime

/**
 * Provenance of an incoming change
 */
private data class Prov(val projectId: String, val nativeId: String?, val hops: Int)

/**
 * Incoming writes of api-sync: issue import with history and history insertion ("limited history rewrite").
 *
 * Allowed rewrites: inserting timeline items at arbitrary (also past) timestamps, editing comment / body text
 * (last-writer-wins by edit timestamp), soft-deleting comments. Nothing else is deleted or reordered; the `old*`
 * values of title / state events are re-chained when an event is inserted before them.
 * After every batch the derived issue state (title, state, labels, assignments) is recomputed by folding the timeline
 * in timestamp order ([SyncTimelineOrder]: ties IMPORTED before LOCAL, so LOCAL wins, then by id). Timestamps are
 * stored unchanged; a batch is applied in timestamp order (input order on ties).
 *
 * All writes allocate the change sequence first (see [SyncChangeService]), which serializes writing transactions.
 */
@Service
class SyncIssueService(
    private val issueRepository: IssueRepository,
    private val issueCommentRepository: IssueCommentRepository,
    private val issueTemplateRepository: IssueTemplateRepository,
    private val issueTypeRepository: IssueTypeRepository,
    private val imsIssueRepository: IMSIssueRepository,
    private val nodeRepository: NodeRepository,
    private val issueService: IssueService,
    private val templatedNodeService: TemplatedNodeService,
    private val access: SyncAccessService,
    private val users: SyncUserService,
    private val store: SyncStore,
    private val syncChangeService: SyncChangeService,
    private val snapshots: SyncSnapshotService,
    private val objectMapper: ObjectMapper
) {

    /**
     * Order of timeline items used by the fold
     */
    private val itemOrder = SyncTimelineOrder

    // ------------------------------------------------------------------ import

    /**
     * Imports a native issue (with historical timestamps and the IMSUser as author), creates the IMSIssue and the issue
     * link, then applies the changes. Idempotent on `(projectId, nativeId)`.
     */
    suspend fun importIssue(projectId: String, input: SyncImportIssueInput): SyncImportIssueResult {
        syncChangeService.sequence()
        val ctx = access.project(projectId)
        store.findLinkByNative(projectId, SyncLinkKind.ISSUE, input.nativeId)?.let { link ->
            return SyncImportIssueResult(link.nodeId, link, emptyList(), existed = true)
        }
        val author = users.imsUserOf(input.authorImsUserId, ctx.ims)
        val (template, type) = issueDefaults(ctx)
        val state = stateFor(template, input.open ?: true, null)
        val at = clampFuture(input.createdAt)
        val prov = Prov(projectId, input.nativeId, input.hops ?: 0)
        val updateContext = NodeBatchUpdateContext()
        val fields = try {
            templatedNodeService.validateInitialTemplatedFields(template, emptyList())
        } catch (_: IllegalArgumentException) {
            template.templateFieldSpecifications.keys.associateWith { "null" }.toMutableMap()
        }
        val issue = Issue(at, at, fields, input.title, input.body, at)
        issue.template().value = template
        issue.type().value = type
        issue.state().value = state
        issue.createdBy().value = author
        issue.lastModifiedBy().value = author
        issue.origin = input.origin
        issue.provenanceKind = ProvenanceKind.IMPORTED.name
        issue.provenanceProjectId = prov.projectId
        issue.provenanceNativeId = prov.nativeId
        issue.provenanceHops = prov.hops
        issue.importedFrom().value = ctx.project
        val body = Body(at, at, at)
        body.bodyLastEditedBy().value = author
        attach(issue, body, at, author, ctx, prov)
        setBodyProvenance(body, prov)
        issue.body().value = body
        val addedEvent = issueService.addIssueToTrackable(issue, ctx.trackable, at, author, updateContext)
        markImported(addedEvent, ctx, prov)
        val saved = updateContext.save(issue, nodeRepository)
        val issueId = saved.rawId!!
        // GraphGlue does not allow saving a node instance twice: every further save step uses freshly loaded nodes
        ensureImsIssue(issueId, access.project(projectId), input.nativeId, input.nativeUrl, input.nativeNumber)
        val link = store.upsertLink(
            LinkData(
                projectId = projectId,
                kind = SyncLinkKind.ISSUE,
                nodeId = issueId,
                issueNodeId = null,
                nativeId = input.nativeId,
                nativeNumber = input.nativeNumber,
                nativeUrl = input.nativeUrl,
                nativeIssueId = null,
                origin = input.origin,
                path = input.path ?: emptyList(),
                hops = input.hops ?: 0,
                owned = false,
                trust = input.trust ?: SyncLinkTrust.TRUSTED,
                state = SyncLinkState.ACTIVE,
                decision = input.decision,
                fingerprint = input.fingerprint,
                base = json(input.base),
                nativeAuthorIsBot = input.nativeAuthorIsBot ?: false,
                nativeCreatedAt = at,
                lastSyncedAt = OffsetDateTime.now(),
                meta = json(input.meta)
            )
        )
        val changes = input.changes ?: emptyList()
        val created = if (changes.isNotEmpty()) {
            applyInternal(issueRepository.findById(issueId).awaitSingle(), access.project(projectId), changes)
        } else {
            emptyList()
        }
        return SyncImportIssueResult(issueId, link, created, existed = false)
    }

    /**
     * Applies changes from an IMSProject to an existing issue (history insertion + recompute)
     */
    suspend fun applyChanges(
        issueId: String, projectId: String, changes: List<SyncIncomingChangeInput>
    ): SyncApplyChangesResult {
        syncChangeService.sequence()
        val ctx = access.project(projectId)
        val issue = issueRepository.findById(issueId).awaitSingleOrNull()
            ?: throw IllegalArgumentException("Issue $issueId not found")
        access.checkIssueInScope(issue, ctx)
        val created = applyInternal(issue, ctx, changes)
        return SyncApplyChangesResult(created, snapshots.issueSequence(issueId) ?: 0)
    }

    /**
     * Applies the changes, recomputes the derived state and saves everything
     *
     * @return created (or already linked) comment ids by change index
     */
    private suspend fun applyInternal(
        issue: Issue, ctx: ProjectContext, changes: List<SyncIncomingChangeInput>
    ): List<SyncIndexedId> {
        if (changes.isEmpty()) {
            return emptyList()
        }
        val template = issue.template().value
        val oldState = issue.state().value
        val oldType = issue.type().value
        val existingItems = issue.timelineItems().toList()
        val initialTitle =
            existingItems.filterIsInstance<TitleChangedEvent>().sortedWith(itemOrder).firstOrNull()?.oldTitle
                ?: issue.title
        val initialState =
            existingItems.filterIsInstance<StateChangedEvent>().sortedWith(itemOrder).firstOrNull()?.oldState()?.value
                ?: oldState

        val updateContext = NodeBatchUpdateContext()
        val newItems = mutableListOf<TimelineItem>()
        val result = mutableListOf<SyncIndexedId>()
        val newComments = mutableListOf<Triple<Int, IssueComment, SyncIncomingChangeInput>>()
        val labelCache = mutableMapOf<String, Label>()
        var ghost: User? = null

        // applied in timestamp order (input order on ties); timestamps are stored unchanged, so ties between items
        // are resolved by the fold order (IMPORTED before LOCAL, then id)
        val ordered = changes.withIndex().sortedWith(compareBy({ clampFuture(it.value.at).toInstant() }, { it.index }))
        for ((index, change) in ordered) {
            val at = clampFuture(change.at)
            val actor: User = change.actorImsUserId?.let { users.imsUserOf(it, ctx.ims) }
                ?: ghost ?: users.ghostUser(ctx.ims).also { ghost = it }
            val prov = Prov(ctx.projectId, change.nativeId, change.hops ?: 0)
            val allItems = existingItems + newItems

            suspend fun add(item: TimelineItem) {
                attach(issue, item, at, actor, ctx, prov)
                newItems += item
            }

            when (change.type) {
                SyncIncomingChangeType.title -> add(TitleChangedEvent(at, at, "", require(change.title, "title")))
                SyncIncomingChangeType.body -> {
                    val newBody = require(change.body, "body")
                    val body = issue.body().value
                    if (newBody != issue.bodyBody && editWins(at, body)) {
                        issue.bodyBody = newBody
                        body.bodyLastEditedAt = at
                        body.bodyLastEditedBy().value = actor
                        setBodyProvenance(body, prov)
                    }
                    touch(body, actor, at)
                    touchIssue(issue, actor, at)
                    updateContext.internalUpdatedNodes += body
                }

                SyncIncomingChangeType.state -> {
                    val event = StateChangedEvent(at, at)
                    val newState = stateFor(template, require(change.open, "open"), issue.state().value)
                    event.newState().value = newState
                    event.oldState().value = newState
                    add(event)
                }

                SyncIncomingChangeType.labelAdded -> {
                    val label = ensureLabel(issue, ctx, require(change.name, "name"), change.color, change.description,
                        actor, labelCache)
                    val event = AddedLabelEvent(at, at)
                    event.addedLabel().value = label
                    add(event)
                }

                SyncIncomingChangeType.labelRemoved -> {
                    val label = findLabel(issue, require(change.name, "name"), labelCache) ?: continue
                    val event = RemovedLabelEvent(at, at)
                    event.removedLabel().value = label
                    add(event)
                }

                SyncIncomingChangeType.assigneeAdded -> {
                    val user = users.imsUserOf(require(change.assigneeImsUserId, "assigneeImsUserId"), ctx.ims)
                    if (activeAssignmentAt(user, at, allItems) != null) {
                        continue
                    }
                    val assignment = Assignment(at, at)
                    assignment.user().value = user
                    add(assignment)
                    issue.participants() += user
                }

                SyncIncomingChangeType.assigneeRemoved -> {
                    val user = users.imsUserOf(require(change.assigneeImsUserId, "assigneeImsUserId"), ctx.ims)
                    val assignment = activeAssignmentAt(user, at, allItems) ?: continue
                    val event = RemovedAssignmentEvent(at, at)
                    event.removedAssignment().value = assignment
                    add(event)
                }

                SyncIncomingChangeType.commentAdded -> {
                    val link = require(change.link, "link")
                    val existing = store.findLinkByNative(ctx.projectId, SyncLinkKind.COMMENT, link.nativeId)
                    if (existing != null) {
                        result += SyncIndexedId(index, existing.nodeId)
                        continue
                    }
                    val comment = IssueComment(at, at, require(change.body, "body"), at, false)
                    comment.bodyLastEditedBy().value = actor
                    comment.origin = require(change.origin, "origin")
                    setBodyProvenance(comment, prov)
                    issue.issueComments() += comment
                    add(comment)
                    newComments += Triple(index, comment, change)
                }

                SyncIncomingChangeType.commentEdited -> {
                    val comment = commentOf(issue, require(change.commentId, "commentId"))
                    val newBody = require(change.body, "body")
                    if (newBody != comment.body && editWins(at, comment)) {
                        comment.body = newBody
                        comment.bodyLastEditedAt = at
                        comment.bodyLastEditedBy().value = actor
                        setBodyProvenance(comment, prov)
                    }
                    touch(comment, actor, at)
                    touchIssue(issue, actor, at)
                    updateContext.internalUpdatedNodes += comment
                }

                SyncIncomingChangeType.commentDeleted -> {
                    val comment = commentOf(issue, require(change.commentId, "commentId"))
                    if (!comment.isCommentDeleted) {
                        comment.isCommentDeleted = true
                        setBodyProvenance(comment, prov)
                        comment.referencedArtefacts().clear()
                        touch(comment, actor, at)
                        touchIssue(issue, actor, at)
                        updateContext.internalUpdatedNodes += comment
                    }
                }
            }
        }

        updateContext.internalUpdatedNodes += fold(issue, existingItems + newItems, initialTitle, initialState)
        if (issue.state().value != oldState || issue.type().value != oldType) {
            IssueAggregationUpdater(updateContext).changedIssueStateOrType(issue, oldState, oldType)
        }
        updateContext.internalUpdatedNodes += newItems
        val saved = updateContext.save(issue, nodeRepository)

        for ((index, comment, change) in newComments) {
            val commentId = comment.rawId ?: store.query(
                """
                MATCH (:Issue {id: ${'$'}issueId})-[:TIMELINE]->(c:IssueComment {origin: ${'$'}origin})
                RETURN c.id AS id ORDER BY c.createdAt DESC LIMIT 1
                """.trimIndent(), mapOf("issueId" to saved.rawId, "origin" to comment.origin)
            ).first()["id"] as String
            val link = change.link!!
            store.upsertLink(
                LinkData(
                    projectId = ctx.projectId,
                    kind = SyncLinkKind.COMMENT,
                    nodeId = commentId,
                    issueNodeId = saved.rawId,
                    nativeId = link.nativeId,
                    nativeNumber = null,
                    nativeUrl = link.nativeUrl,
                    nativeIssueId = link.nativeIssueId,
                    origin = comment.origin!!,
                    path = link.path ?: emptyList(),
                    hops = change.hops ?: 0,
                    owned = link.owned ?: false,
                    trust = link.trust ?: SyncLinkTrust.TRUSTED,
                    state = SyncLinkState.ACTIVE,
                    decision = link.decision,
                    fingerprint = link.fingerprint,
                    base = json(link.base),
                    nativeAuthorIsBot = link.nativeAuthorIsBot ?: false,
                    nativeCreatedAt = clampFuture(link.nativeCreatedAt ?: change.at),
                    lastSyncedAt = OffsetDateTime.now(),
                    meta = null
                )
            )
            result += SyncIndexedId(index, commentId)
        }
        return result.sortedBy { it.index }
    }

    /**
     * Recomputes the derived state of [issue] by folding [items] in timeline order:
     * title and state (also re-chaining `oldTitle` / `oldState` of the events), labels (only labels which have
     * events) and assignments (active = not referenced by a RemovedAssignmentEvent).
     *
     * @return modified existing timeline items which must be saved
     */
    private suspend fun fold(
        issue: Issue, items: List<TimelineItem>, initialTitle: String, initialState: IssueState
    ): List<TimelineItem> {
        val modified = mutableListOf<TimelineItem>()
        val sorted = items.sortedWith(itemOrder)
        var title = initialTitle
        for (event in sorted.filterIsInstance<TitleChangedEvent>()) {
            if (event.oldTitle != title) {
                event.oldTitle = title
                modified += event
            }
            title = event.newTitle
        }
        issue.title = title

        var state = initialState
        for (event in sorted.filterIsInstance<StateChangedEvent>()) {
            if (event.oldState().value != state) {
                event.oldState().value = state
                modified += event
            }
            state = event.newState().value
        }
        if (issue.state().value != state) {
            issue.state().value = state
        }

        val labelState = mutableMapOf<String, Pair<Label, Boolean>>()
        for (item in sorted) {
            when (item) {
                is AddedLabelEvent -> item.addedLabel().value?.let { labelState[it.rawId ?: it.name] = it to true }
                is RemovedLabelEvent -> item.removedLabel().value?.let { labelState[it.rawId ?: it.name] = it to false }
                else -> {}
            }
        }
        val currentLabels = issue.labels().toSet()
        for ((label, active) in labelState.values) {
            if (active && label !in currentLabels) {
                issue.labels() += label
            } else if (!active && label in currentLabels) {
                issue.labels() -= label
            }
        }

        val removedAssignments = sorted.filterIsInstance<RemovedAssignmentEvent>()
            .mapNotNull { it.removedAssignment().value }.toSet()
        val activeAssignments = sorted.filterIsInstance<Assignment>().filter { it !in removedAssignments }.toSet()
        val currentAssignments = issue.assignments().toSet()
        for (assignment in activeAssignments - currentAssignments) {
            issue.assignments() += assignment
        }
        for (assignment in currentAssignments - activeAssignments) {
            issue.assignments() -= assignment
        }
        return modified
    }

    /**
     * Assignment of [user] active at [at] (created at or before, not removed at or before), latest first
     */
    private suspend fun activeAssignmentAt(user: User, at: OffsetDateTime, items: List<TimelineItem>): Assignment? {
        val removed = items.filterIsInstance<RemovedAssignmentEvent>().filter { it.createdAt <= at }
            .mapNotNull { it.removedAssignment().value }.toSet()
        return items.filterIsInstance<Assignment>().filter { it.createdAt <= at && it !in removed }
            .filter { it.user().value == user }.sortedWith(itemOrder).lastOrNull()
    }

    /**
     * Adds a new timeline item to the issue (like core's createdTimelineItem) and marks it IMPORTED
     */
    private suspend fun attach(
        issue: Issue, item: TimelineItem, at: OffsetDateTime, actor: User, ctx: ProjectContext, prov: Prov
    ) {
        item.createdBy().value = actor
        item.lastModifiedBy().value = actor
        item.issue().value = issue
        issue.timelineItems() += item
        issue.participants() += actor
        issue.lastUpdatedAt = maxOf(issue.lastUpdatedAt, at)
        touchIssue(issue, actor, at)
        markImported(item, ctx, prov)
    }

    /**
     * Marks a timeline item as IMPORTED
     */
    private suspend fun markImported(item: TimelineItem, ctx: ProjectContext, prov: Prov) {
        item.provenanceKind = ProvenanceKind.IMPORTED.name
        item.provenanceProjectId = prov.projectId
        item.provenanceNativeId = prov.nativeId
        item.provenanceHops = prov.hops
        item.importedFrom().value = ctx.project
    }

    /**
     * Marks the current body of a comment as IMPORTED
     */
    /**
     * Last-writer-wins for body edits: an imported edit wins if it is later than the last edit, or equally old and the
     * last edit was imported too (on equal timestamps the LOCAL edit wins, like the fold order).
     */
    private fun editWins(at: OffsetDateTime, comment: Comment): Boolean {
        val last = comment.bodyLastEditedAt.toInstant()
        val instant = at.toInstant()
        return instant > last || (instant == last && comment.bodyProvenanceKind == ProvenanceKind.IMPORTED.name)
    }

    private fun setBodyProvenance(comment: Comment, prov: Prov) {
        comment.bodyProvenanceKind = ProvenanceKind.IMPORTED.name
        comment.bodyProvenanceProjectId = prov.projectId
        comment.bodyProvenanceNativeId = prov.nativeId
        comment.bodyProvenanceHops = prov.hops
    }

    /**
     * Updates lastModifiedAt/By if [at] is newer (core semantics)
     */
    private suspend fun touch(node: AuditedNode, actor: User, at: OffsetDateTime) {
        if (node.lastModifiedAt <= at) {
            node.lastModifiedAt = at
            node.lastModifiedBy().value = actor
        }
    }

    /**
     * Updates lastModifiedAt/By and lastUpdatedAt of an issue
     */
    private suspend fun touchIssue(issue: Issue, actor: User, at: OffsetDateTime) {
        touch(issue, actor, at)
        issue.lastUpdatedAt = maxOf(issue.lastUpdatedAt, at)
    }

    /**
     * Loads a comment and checks it belongs to [issue]
     */
    private suspend fun commentOf(issue: Issue, commentId: String): IssueComment {
        val comment = issueCommentRepository.findById(commentId).awaitSingleOrNull()
            ?: throw IllegalArgumentException("IssueComment $commentId not found")
        if (comment.issue().value != issue) {
            throw IllegalArgumentException("IssueComment $commentId is not part of Issue ${issue.rawId}")
        }
        return comment
    }

    /**
     * Ensures a label with [name] exists on the Trackable used for the issue (the IMSProject's Trackable if the issue
     * is on it, else the first Trackable of the issue). Cohort sync scope: an issue only on scope Trackables gets the
     * label of the IMSProject's Trackable (created there if missing), additionally attached to its first scope
     * Trackable (design §2.3).
     */
    private suspend fun ensureLabel(
        issue: Issue, ctx: ProjectContext, name: String, color: String?, description: String?, actor: User,
        cache: MutableMap<String, Label>
    ): Label {
        findLabel(issue, name, cache)?.let { return it }
        val trackables = issue.trackables()
        val scopeTrackable = trackables.firstOrNull { it.rawId in ctx.scopeTrackableIds }
            ?.takeIf { ctx.trackable !in trackables }
        if (scopeTrackable != null) {
            val primaryLabel = ctx.trackable.labels().let { labels ->
                labels.firstOrNull { it.name == name } ?: labels.firstOrNull { it.name.equals(name, true) }
            }
            if (primaryLabel != null) {
                primaryLabel.trackables() += scopeTrackable
                cache[name] = primaryLabel
                return primaryLabel
            }
        }
        val trackable = if (ctx.trackable in trackables || scopeTrackable != null) ctx.trackable else trackables.first()
        val now = OffsetDateTime.now()
        val label = Label(now, now, name, description ?: "", normalizeColor(color))
        label.createdBy().value = actor
        label.lastModifiedBy().value = actor
        label.trackables() += trackable
        scopeTrackable?.let { label.trackables() += it }
        cache[name] = label
        return label
    }

    /**
     * Finds a label by name on the issue or its trackables (exact, then case-insensitive)
     */
    private suspend fun findLabel(issue: Issue, name: String, cache: MutableMap<String, Label>): Label? {
        cache[name]?.let { return it }
        val candidates = issue.labels().toList() + issue.trackables().flatMap { it.labels() }
        val label = candidates.firstOrNull { it.name == name } ?: candidates.firstOrNull { it.name.equals(name, true) }
        if (label != null) {
            cache[name] = label
        }
        return label
    }

    /**
     * Normalizes a colour to `#rrggbb`
     */
    private fun normalizeColor(color: String?): String {
        val hex = color?.trim()?.removePrefix("#")?.lowercase()
        return if (hex != null && hex.matches(Regex("[0-9a-f]{6}"))) "#$hex" else "#cccccc"
    }

    /**
     * Resolves the IssueTemplate and IssueType for new issues: templated fields `default-template` / `default-type`
     * of the IMSProject, then of the IMS, else the first (by name) non-deprecated, non-abstract IssueTemplate which has
     * open and closed states and a type. Never creates template elements.
     */
    private suspend fun issueDefaults(ctx: ProjectContext): Pair<IssueTemplate, IssueType> {
        val templateId = nodeIdField(ctx.project.templatedFields, "default-template")
            ?: nodeIdField(ctx.ims.templatedFields, "default-template")
        val template = templateId?.let { issueTemplateRepository.findById(it).awaitSingleOrNull() }
            ?.takeIf { !it.isDeprecated && !it.isAbstract } ?: fallbackTemplate()
        val typeId = nodeIdField(ctx.project.templatedFields, "default-type")
            ?: nodeIdField(ctx.ims.templatedFields, "default-type")
        val type = typeId?.let { issueTypeRepository.findById(it).awaitSingleOrNull() }
            ?.takeIf { template in it.partOf() }
            ?: template.issueTypes().minByOrNull { it.name }
            ?: throw IllegalStateException("IssueTemplate ${template.name} has no IssueType")
        return template to type
    }

    /**
     * Fallback IssueTemplate, see [issueDefaults]
     */
    private suspend fun fallbackTemplate(): IssueTemplate {
        val id = store.query(
            """
            MATCH (t:IssueTemplate)
            WHERE NOT coalesce(t.isDeprecated, false) AND NOT coalesce(t.isAbstract, false)
              AND EXISTS { (:IssueState {isOpen: true})-[:PART_OF]->(t) }
              AND EXISTS { (:IssueState {isOpen: false})-[:PART_OF]->(t) }
              AND EXISTS { (:IssueType)-[:PART_OF]->(t) }
            RETURN t.id AS id ORDER BY t.name, t.id LIMIT 1
            """.trimIndent()
        ).firstOrNull()?.get("id") as String?
            ?: throw IllegalStateException(
                "No usable IssueTemplate found: set default-template on the IMSProject or IMS"
            )
        return issueTemplateRepository.findById(id).awaitSingle()
    }

    /**
     * Chooses the IssueState for open / closed: [preferred] if it matches, else the template's state named
     * open / closed, else the first matching state by name
     */
    private suspend fun stateFor(template: IssueTemplate, open: Boolean, preferred: IssueState?): IssueState {
        if (preferred != null && preferred.isOpen == open && template in preferred.partOf()) {
            return preferred
        }
        val candidates = template.issueStates().filter { it.isOpen == open }
        return candidates.firstOrNull { it.name.equals(if (open) "open" else "closed", true) }
            ?: candidates.minByOrNull { it.name }
            ?: throw IllegalStateException("IssueTemplate ${template.name} has no ${if (open) "open" else "closed"} state")
    }

    /**
     * Reads a templated field containing a node id (JSON string)
     */
    private fun nodeIdField(fields: Map<String, String>, name: String): String? {
        val raw = fields[name] ?: return null
        val node = runCatching { objectMapper.readTree(raw) }.getOrNull() ?: return null
        return if (node.isString) node.asString().takeIf { it.isNotBlank() } else null
    }

    // ------------------------------------------------------------------ links, IMSIssue

    /**
     * Creates or updates a link (by projectId, kind, nativeId). For issue links also creates / updates the IMSIssue,
     * so the public API shows the sync link.
     */
    suspend fun upsertLink(input: SyncLinkInput): SyncLink {
        syncChangeService.sequence()
        val ctx = access.project(input.projectId)
        var issueNodeId = input.issueNodeId
        if (input.state != SyncLinkState.TOMBSTONE) {
            when (input.kind) {
                SyncLinkKind.ISSUE -> {
                    val issue = issueRepository.findById(input.nodeId).awaitSingleOrNull()
                        ?: throw IllegalArgumentException("Issue ${input.nodeId} not found")
                    access.checkIssueInScope(issue, ctx)
                    if (input.nativeId != null) {
                        ensureImsIssue(input.nodeId, ctx, input.nativeId, input.nativeUrl, input.nativeNumber)
                    }
                }

                SyncLinkKind.COMMENT -> {
                    val issueId = store.query(
                        "MATCH (i:Issue)-[:TIMELINE]->(:IssueComment {id: ${'$'}id}) RETURN i.id AS id",
                        mapOf("id" to input.nodeId)
                    ).firstOrNull()?.get("id") as String?
                        ?: throw IllegalArgumentException("IssueComment ${input.nodeId} not found")
                    require(issueNodeId == null || issueNodeId == issueId) {
                        "IssueComment ${input.nodeId} is not part of Issue $issueNodeId"
                    }
                    issueNodeId = issueId
                    access.checkIssueInScope(issueRepository.findById(issueId).awaitSingle(), ctx)
                }
            }
        } else {
            checkTombstoneTarget(input, ctx)
        }
        return store.upsertLink(
            LinkData(
                projectId = input.projectId,
                kind = input.kind,
                nodeId = input.nodeId,
                issueNodeId = issueNodeId,
                nativeId = input.nativeId,
                nativeNumber = input.nativeNumber,
                nativeUrl = input.nativeUrl,
                nativeIssueId = input.nativeIssueId,
                origin = input.origin,
                path = input.path ?: emptyList(),
                hops = input.hops ?: 0,
                owned = input.owned,
                trust = input.trust ?: SyncLinkTrust.TRUSTED,
                state = input.state ?: SyncLinkState.ACTIVE,
                decision = input.decision,
                fingerprint = input.fingerprint,
                base = json(input.base),
                nativeAuthorIsBot = input.nativeAuthorIsBot ?: false,
                nativeCreatedAt = input.nativeCreatedAt?.let { clampFuture(it) },
                lastSyncedAt = input.lastSyncedAt?.let { clampFuture(it) },
                meta = json(input.meta)
            )
        )
    }

    /**
     * Scope check of a TOMBSTONE upsert: the node may be deleted already, so it is only checked if the IMSProject does
     * not link it yet and it (or the issue of the comment, or [SyncLinkInput.issueNodeId]) still exists: then it must be
     * on the Trackable of the IMSProject or linked to it (like any other upsert). Prevents adding foreign issues to the
     * change feed of the IMSProject via a tombstone link.
     */
    private suspend fun checkTombstoneTarget(input: SyncLinkInput, ctx: ProjectContext) {
        val linked = store.query(
            """
            MATCH (l:${SyncGraph.LINK} {nodeId: ${'$'}nodeId}) WHERE l.projectId = ${'$'}projectId
            RETURN count(l) AS c
            """.trimIndent(), mapOf("nodeId" to input.nodeId, "projectId" to input.projectId)
        ).single()["c"] as Long > 0
        if (linked) {
            return
        }
        val issueIds = mutableSetOf<String>()
        input.issueNodeId?.let { issueIds += it }
        when (input.kind) {
            SyncLinkKind.ISSUE -> issueIds += input.nodeId
            SyncLinkKind.COMMENT -> store.query(
                "MATCH (i:Issue)-[:TIMELINE]->(:IssueComment {id: ${'$'}id}) RETURN i.id AS id",
                mapOf("id" to input.nodeId)
            ).firstOrNull()?.let { issueIds += it["id"] as String }
        }
        for (issueId in issueIds) {
            issueRepository.findById(issueId).awaitSingleOrNull()?.let { access.checkIssueInScope(it, ctx) }
        }
    }

    /**
     * Creates (or updates the templated fields of) the IMSIssue of (issue, IMSProject), filling the IMSIssue template
     * fields `id`, `url` and `number` if the template has them
     */
    suspend fun ensureImsIssue(
        issueId: String, ctx: ProjectContext, nativeId: String, url: String?, number: String?
    ) {
        val template = ctx.ims.template().value.imsIssueTemplate().value
        val values = mapOf("id" to nativeId, "url" to url, "number" to number)
            .filterKeys { it in template.templateFieldSpecifications }
            .mapValues { objectMapper.writeValueAsString(it.value) }
        val existing = store.query(
            """
            MATCH (ii:IMSIssue)-[:ISSUE]->(:Issue {id: ${'$'}issueId})
            WHERE (ii)-[:PROJECT]->(:IMSProject {id: ${'$'}projectId})
            RETURN ii.id AS id LIMIT 1
            """.trimIndent(), mapOf("issueId" to issueId, "projectId" to ctx.projectId)
        ).firstOrNull()?.get("id") as String?
        if (existing != null) {
            store.query(
                "MATCH (ii:IMSIssue {id: ${'$'}id}) SET ii += ${'$'}props",
                mapOf("id" to existing, "props" to values.mapKeys { SyncStore.TEMPLATED_FIELDS_PREFIX + it.key })
            )
            return
        }
        val fields = template.templateFieldSpecifications.keys.associateWith { "null" }.toMutableMap()
        fields.putAll(values)
        val imsIssue = IMSIssue(fields)
        imsIssue.template().value = template
        imsIssue.imsProject().value = ctx.project
        imsIssue.issue().value = issueRepository.findById(issueId).awaitSingle()
        imsIssueRepository.save(imsIssue).awaitSingle()
    }

    // ------------------------------------------------------------------ families

    /**
     * Adds an origin alias to an issue
     */
    suspend fun addOriginAlias(issueId: String, origin: String): Boolean {
        syncChangeService.sequence()
        val issue = issueRepository.findById(issueId).awaitSingleOrNull()
            ?: throw IllegalArgumentException("Issue $issueId not found")
        val aliases = issue.originAliases ?: emptyList()
        if (origin == issue.origin || origin in aliases) {
            return false
        }
        issue.originAliases = aliases + origin
        issueRepository.save(issue).awaitSingle()
        return true
    }

    /**
     * Issue whose origin or one of its aliases equals [origin], also resolves derived origins of local issues
     */
    suspend fun findIssueByOrigin(origin: String): String? {
        val prefix = "gropius:${store.instanceId()}:issue:"
        if (origin.startsWith(prefix)) {
            val id = origin.removePrefix(prefix)
            return store.query("MATCH (i:Issue {id: ${'$'}id}) RETURN i.id AS id", mapOf("id" to id))
                .firstOrNull()?.get("id") as String?
        }
        return store.query(
            "MATCH (i:Issue) WHERE i.origin = ${'$'}origin RETURN i.id AS id ORDER BY i.createdAt, i.id LIMIT 1",
            mapOf("origin" to origin)
        ).firstOrNull()?.get("id") as String? ?: store.query(
            """
            MATCH (i:Issue) WHERE ${'$'}origin IN i.originAliases
            RETURN i.id AS id ORDER BY i.createdAt, i.id LIMIT 1
            """.trimIndent(), mapOf("origin" to origin)
        ).firstOrNull()?.get("id") as String?
    }

    /**
     * Comment of an issue whose origin equals [origin], also resolves derived origins of local comments
     */
    suspend fun findCommentByOrigin(issueId: String, origin: String): String? {
        val prefix = "gropius:${store.instanceId()}:comment:"
        val derivedId = if (origin.startsWith(prefix)) origin.removePrefix(prefix) else null
        return store.query(
            """
            MATCH (:Issue {id: ${'$'}issueId})-[:TIMELINE]->(c:IssueComment)
            WHERE c.origin = ${'$'}origin OR c.id = ${'$'}derivedId
            RETURN c.id AS id ORDER BY c.createdAt, c.id LIMIT 1
            """.trimIndent(), mapOf("issueId" to issueId, "origin" to origin, "derivedId" to derivedId)
        ).firstOrNull()?.get("id") as String?
    }

    /**
     * Clamps a timestamp from a sync service to now if it is more than [MAX_FUTURE] in the future: a future-dated
     * event would otherwise win every later fold / last-writer-wins comparison.
     */
    private fun clampFuture(at: OffsetDateTime): OffsetDateTime {
        val now = OffsetDateTime.now(at.offset)
        return if (at.isAfter(now.plus(MAX_FUTURE))) now else at
    }

    /**
     * Requires a change field
     */
    private fun <T> require(value: T?, name: String): T {
        return value ?: throw IllegalArgumentException("Missing field '$name' for incoming change")
    }

    /**
     * Converts a JSON input value to a [JsonNode]
     */
    private fun json(value: Any?): JsonNode? = when (value) {
        null -> null
        is JsonNode -> value
        else -> objectMapper.valueToTree(value)
    }

    companion object {
        /** Allowed clock skew of timestamps written by sync services, see [clampFuture] */
        val MAX_FUTURE: java.time.Duration = java.time.Duration.ofMinutes(5)
    }
}
