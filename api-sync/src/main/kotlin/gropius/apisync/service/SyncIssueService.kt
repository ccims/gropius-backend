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
import gropius.authorization.GropiusAuthorizationContext
import gropius.model.architecture.Trackable
import gropius.model.template.AssignmentType
import gropius.model.template.IssuePriority
import gropius.model.template.IssueRelationType
import gropius.model.template.IssueState
import gropius.model.template.IssueTemplate
import gropius.model.template.IssueType
import gropius.model.user.GropiusUser
import gropius.model.user.IMSUser
import gropius.model.user.User
import gropius.model.user.permission.NodePermission
import gropius.util.schema.Schema
import io.github.graphglue.authorization.AuthorizationChecker
import io.github.graphglue.authorization.Permission
import io.github.graphglue.model.Node
import gropius.model.architecture.IMSIssue
import gropius.repository.architecture.IMSIssueRepository
import gropius.repository.common.NodeRepository
import gropius.repository.issue.IssueRepository
import gropius.repository.issue.timeline.IssueCommentRepository
import gropius.repository.template.IssueTemplateRepository
import gropius.repository.template.IssueTypeRepository
import gropius.service.NodeBatchUpdateContext
import gropius.service.attachment.AttachmentOperations
import gropius.service.attachment.AttachmentWriter
import gropius.service.issue.IssueAggregationUpdater
import gropius.service.issue.IssueService
import gropius.service.sync.SyncChangeService
import gropius.model.notification.NotificationKind
import gropius.service.notification.IssueEvent
import gropius.service.notification.IssueNotifier
import gropius.service.template.TemplatedNodeService
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.JsonNodeFactory
import java.time.OffsetDateTime

/**
 * Provenance of an incoming change
 */
private data class Prov(val projectId: String, val nativeId: String?, val hops: Int)

/**
 * Name of the templated field a field change / removal event is about, null for other items
 */
private fun fieldNameOf(item: TimelineItem): String? = when (item) {
    is TemplatedFieldChangedEvent -> item.fieldName
    is RemovedTemplatedFieldEvent -> item.fieldName
    else -> null
}

/**
 * Incoming writes of api-sync: issue import with history and history insertion ("limited history rewrite").
 *
 * Allowed rewrites: inserting timeline items at arbitrary (also past) timestamps, editing comment / body text
 * (last-writer-wins by edit timestamp), soft-deleting comments. Nothing else is deleted or reordered; the `old*`
 * values of title / state events are re-chained when an event is inserted before them.
 * After every batch the derived issue state (title, state, labels, assignments; type, priority, templated fields,
 * trackables, assignment types and relations if the batch changed them) is recomputed by folding the timeline in
 * timestamp order ([SyncTimelineOrder]: ties IMPORTED before LOCAL, so LOCAL wins, then by id). Timestamps are
 * stored unchanged; a batch is applied in timestamp order (input order on ties, template changes first).
 * Template changes are never back-dated (see [changeTemplate]). Every item created is IMPORTED (assumption P).
 *
 * Images in the written texts are bound to the issue in the same transaction, as far as the IMSProject may use them: each
 * change of a text says which of the ids in it the sync has translated from an address (`attachmentIds`).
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
    private val objectMapper: ObjectMapper,
    private val authorizationChecker: AuthorizationChecker,
    private val attachments: AttachmentOperations,
    private val issueNotifier: IssueNotifier
) {

    /**
     * Order of timeline items used by the fold
     */

    // ------------------------------------------------------------------ import

    /**
     * Imports a native issue (with historical timestamps and the IMSUser as author), creates the IMSIssue and the issue
     * link, then applies the changes. Idempotent on `(projectId, nativeId)`.
     *
     * Cohort sync: [SyncImportIssueInput.trackableIds] (primary and / or scope trackables, default the primary one),
     * template, type, exact state, priority and templated fields of the new issue (defaults as before).
     */
    suspend fun importIssue(projectId: String, input: SyncImportIssueInput): SyncImportIssueResult {
        syncChangeService.sequence()
        val ctx = access.project(projectId)
        store.findLinkByNative(projectId, SyncLinkKind.ISSUE, input.nativeId)?.let { link ->
            return SyncImportIssueResult(link.nodeId, link, emptyList(), existed = true)
        }
        val author = users.imsUserOf(input.authorImsUserId, ctx.ims)
        val (template, type) = importTemplateAndType(ctx, input)
        val state = if (input.stateId != null) {
            val exact = node<IssueState>(input.stateId, "IssueState")
            require(template.issueStates().any { same(it, exact) }) {
                "IssueState ${input.stateId} is not part of IssueTemplate ${template.rawId}"
            }
            require(input.open == null || input.open == exact.isOpen) {
                "IssueState ${input.stateId} does not agree with open = ${input.open}"
            }
            exact
        } else {
            stateFor(template, input.open ?: true, null)
        }
        val priority = input.priorityId?.let { id ->
            node<IssuePriority>(id, "IssuePriority").also { priority ->
                require(template.issuePriorities().any { same(it, priority) }) {
                    "IssuePriority $id is not part of IssueTemplate ${template.rawId}"
                }
            }
        }
        val trackables = importTrackables(ctx, input.trackableIds)
        val at = clampFuture(input.createdAt)
        val prov = Prov(projectId, input.nativeId, input.hops ?: 0)
        val updateContext = NodeBatchUpdateContext()
        val fields = try {
            templatedNodeService.validateInitialTemplatedFields(template, emptyList())
        } catch (_: IllegalArgumentException) {
            template.templateFieldSpecifications.keys.associateWith { "null" }.toMutableMap()
        }
        for ((name, value) in jsonObject(input.fields, "fields")) {
            fields[name] = fieldValue(template, name, value)
        }
        val issue = Issue(at, at, fields, input.title, input.body, at)
        issue.template().value = template
        issue.type().value = type
        issue.state().value = state
        issue.priority().value = priority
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
        for (trackable in trackables) {
            val addedEvent = issueService.addIssueToTrackable(issue, trackable, at, author, updateContext)
            markImported(addedEvent, ctx, prov)
        }
        val saved = updateContext.save(issue, nodeRepository)
        val issueId = saved.rawId!!
        markInsertionOrder(issueId, emptyList())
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
        issueNotifier.notify(
            listOf(
                IssueEvent(
                    issueId, NotificationKind.NEW_ISSUE, author.rawId, at, text = input.body, imsProjectId = projectId
                )
            )
        )
        val changes = input.changes ?: emptyList()
        val created = if (changes.isNotEmpty()) {
            applyInternal(issueRepository.findById(issueId).awaitSingle(), access.project(projectId), changes)
        } else {
            BatchResult()
        }
        attachments.bind(
            saved, AttachmentWriter.Sync(projectId, created.bodyAttachments ?: input.attachmentIds.orEmpty(), created.commentAttachments)
        )
        return SyncImportIssueResult(
            issueId, link, created.comments, existed = false, created.assignments, created.relations
        )
    }

    /**
     * Template and type of an imported issue: the given ones (validated) or the defaults ([issueDefaults])
     */
    private suspend fun importTemplateAndType(
        ctx: ProjectContext, input: SyncImportIssueInput
    ): Pair<IssueTemplate, IssueType> {
        if (input.templateId == null) {
            val (template, type) = issueDefaults(ctx)
            if (input.typeId == null) {
                return template to type
            }
            return template to typeOf(template, input.typeId)
        }
        val template = usableTemplate(input.templateId)
        val type = input.typeId?.let { typeOf(template, it) } ?: defaultType(ctx, template)
        return template to type
    }

    /**
     * An IssueType of [template] by id
     */
    private suspend fun typeOf(template: IssueTemplate, typeId: String): IssueType {
        val type = node<IssueType>(typeId, "IssueType")
        require(template.issueTypes().any { same(it, type) }) {
            "IssueType $typeId is not part of IssueTemplate ${template.rawId}"
        }
        return type
    }

    /**
     * An IssueTemplate which may be used by issues (not abstract, not deprecated)
     */
    private suspend fun usableTemplate(templateId: String): IssueTemplate {
        val template = node<IssueTemplate>(templateId, "IssueTemplate")
        require(!template.isAbstract && !template.isDeprecated) {
            "IssueTemplate $templateId is abstract or deprecated and cannot be used by issues"
        }
        return template
    }

    /**
     * Trackables of an imported issue: [ids] (each the primary or a scope trackable of the IMSProject), default the
     * primary trackable
     */
    private suspend fun importTrackables(ctx: ProjectContext, ids: List<String>?): List<Trackable> {
        if (ids == null) {
            return listOf(ctx.trackable)
        }
        require(ids.isNotEmpty()) { "trackableIds must not be empty (null = the trackable of the IMSProject)" }
        val scope = ctx.trackableIds
        return ids.distinct().map { id ->
            require(id in scope) { "Trackable $id is neither the trackable nor a scope trackable of IMSProject ${ctx.projectId}" }
            if (id == ctx.trackable.rawId) ctx.trackable else node<Trackable>(id, "Trackable")
        }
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
        attachments.bind(
            issue, AttachmentWriter.Sync(projectId, created.bodyAttachments.orEmpty(), created.commentAttachments)
        )
        return SyncApplyChangesResult(
            created.comments, snapshots.issueSequence(issueId) ?: 0, created.assignments, created.relations
        )
    }

    /**
     * Ids created (or found by key / native id) by a batch, by change index
     *
     * @param bodyAttachments `attachmentIds` of the change that wrote the current body, null if none did
     * @param commentAttachments the same for comments, by their id
     */
    private class BatchResult(
        val comments: List<SyncIndexedId> = emptyList(),
        val assignments: List<SyncIndexedId> = emptyList(),
        val relations: List<SyncIndexedId> = emptyList(),
        val bodyAttachments: List<String>? = null,
        val commentAttachments: Map<String, List<String>> = emptyMap()
    )

    /**
     * Working state of one batch of changes on one issue
     *
     * @param issue the issue
     * @param ctx the IMSProject the changes come from
     * @param existingItems the timeline items of the issue before the batch
     */
    private inner class Batch(
        val issue: Issue, val ctx: ProjectContext, val existingItems: List<TimelineItem>, val order: Comparator<TimelineItem>
    ) {
        /** Items created on [issue] */
        val newItems = mutableListOf<TimelineItem>()

        /** Issues on the other end of relations (by id), with their timeline items created by this batch */
        val relatedIssues = mutableMapOf<String, Issue>()
        val relatedNewItems = mutableListOf<TimelineItem>()

        /** Fields / memberships changed by this batch: only these are re-derived by the fold (besides title, state, labels, assignments) */
        val touchedFields = mutableSetOf<String>()
        val touchedTrackables = mutableMapOf<String, Trackable>()
        val touchedAssignments = mutableListOf<Assignment>()
        val touchedRelations = mutableListOf<IssueRelation>()
        var typeTouched = false
        var priorityTouched = false

        /** Assignments / relations created by assignmentAdded / relationAdded: (change index, node, key) */
        val newAssignments = mutableListOf<Triple<Int, Assignment, String>>()
        val newRelations = mutableListOf<Triple<Int, IssueRelation, String>>()
        val assignmentResults = mutableListOf<SyncIndexedId>()
        val relationResults = mutableListOf<SyncIndexedId>()

        /** All items of [issue]: existing and new */
        val allItems: List<TimelineItem> get() = existingItems + newItems


        /** Ids of the primary and scope trackables of [ctx] */
        fun scopeIds(): Set<String> = ctx.trackableIds

        /** The issue on the other end of a relation (loaded once per batch) */
        suspend fun related(target: Issue): Issue {
            val id = target.rawId!!
            if (id == issue.rawId) {
                return issue
            }
            return relatedIssues.getOrPut(id) { target }
        }

        private val comments = mutableMapOf<String, IssueComment>()

        /** An existing comment of [issue], loaded once per batch: of two instances only the changes of one would be saved */
        suspend fun comment(id: String): IssueComment = comments.getOrPut(id) { commentOf(issue, id) }

        /** The related issue of an existing relation, null if it was deleted */
        suspend fun relatedOf(relation: IssueRelation): Issue? = relation.relatedIssue().value?.let { related(it) }

        /**
         * The last new item of this batch of type [T] at [at] matching [predicate]: same-instant changes of one value in
         * a batch are merged into it (the last one wins), so ties within a batch never depend on item ids
         */
        inline fun <reified T : TimelineItem> sameInstant(at: OffsetDateTime, predicate: (T) -> Boolean = { true }): T? =
            newItems.filterIsInstance<T>().lastOrNull { it.createdAt.isEqual(at) && predicate(it) }

        /** True if a template change of this batch was dropped (never back-dated): later values of its template are dropped too */
        var templateDropped = false

        /** True if a template change exists after [at] (LOCAL ones at [at] count as later) */
        fun templateChangedAfter(at: OffsetDateTime): Boolean = allItems.any {
            it is TemplateChangedEvent && (it.createdAt > at ||
                    (it.createdAt.isEqual(at) && it.provenanceKind != ProvenanceKind.IMPORTED.name))
        }
    }

    /**
     * Applies the changes, recomputes the derived state and saves everything
     *
     * @return created (or already linked) comment, assignment and relation ids by change index
     */
    private suspend fun applyInternal(
        issue: Issue, ctx: ProjectContext, changes: List<SyncIncomingChangeInput>
    ): BatchResult {
        if (changes.isEmpty()) {
            return BatchResult()
        }
        val oldState = issue.state().value
        val oldType = issue.type().value
        val existingItems = issue.timelineItems().toList()
        val batch = Batch(issue, ctx, existingItems, SyncTimelineOrder.withOrders(insertionOrders(issue)))
        val initial = initialValues(issue, existingItems, batch.order)

        val updateContext = NodeBatchUpdateContext()
        val result = mutableListOf<SyncIndexedId>()
        val newComments = mutableListOf<Triple<Int, IssueComment, SyncIncomingChangeInput>>()
        val editedTexts = mutableListOf<EditedText>()
        var bodyAttachments: List<String>? = null
        val commentAttachments = mutableMapOf<String, List<String>>()
        val labelCache = mutableMapOf<String, Label>()
        var ghost: User? = null

        // applied in timestamp order, input order on ties (changes after a template change at the same instant refer to
        // the new template); timestamps are stored unchanged, ties between items are resolved by the fold order
        // (IMPORTED before LOCAL, then insertion order, see SyncTimelineOrder)
        val ordered = changes.withIndex().sortedWith(compareBy({ clampFuture(it.value.at).toInstant() }, { it.index }))
        for ((index, change) in ordered) {
            val at = clampFuture(change.at)
            val actor: User = change.actorImsUserId?.let { users.imsUserOf(it, ctx.ims) }
                ?: ghost ?: users.ghostUser(ctx.ims).also { ghost = it }
            val prov = Prov(ctx.projectId, change.nativeId, change.hops ?: 0)
            val allItems = batch.allItems

            suspend fun add(item: TimelineItem) {
                attach(issue, item, at, actor, ctx, prov)
                batch.newItems += item
            }

            when (change.type) {
                SyncIncomingChangeType.title -> add(TitleChangedEvent(at, at, "", require(change.title, "title")))
                SyncIncomingChangeType.body -> {
                    val newBody = require(change.body, "body")
                    val body = issue.body().value
                    if (newBody != issue.bodyBody && editWins(at, body)) {
                        editedTexts += EditedText(null, issue.bodyBody, newBody, actor, at)
                        issue.bodyBody = newBody
                        body.bodyLastEditedAt = at
                        body.bodyLastEditedBy().value = actor
                        setBodyProvenance(body, prov)
                        bodyAttachments = change.attachmentIds.orEmpty()
                    }
                    touch(body, actor, at)
                    touchIssue(issue, actor, at)
                    updateContext.internalUpdatedNodes += body
                }

                SyncIncomingChangeType.state -> {
                    val event = StateChangedEvent(at, at)
                    val newState = stateFor(issue.template().value, require(change.open, "open"), issue.state().value)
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
                    if (activeAssignmentAt(user, at, allItems, batch.order) != null) {
                        continue
                    }
                    val assignment = Assignment(at, at)
                    assignment.user().value = user
                    add(assignment)
                    issue.participants() += user
                }

                SyncIncomingChangeType.assigneeRemoved -> {
                    val user = users.imsUserOf(require(change.assigneeImsUserId, "assigneeImsUserId"), ctx.ims)
                    val assignment = activeAssignmentAt(user, at, allItems, batch.order) ?: continue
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
                    val comment = batch.comment(require(change.commentId, "commentId"))
                    val newBody = require(change.body, "body")
                    if (newBody != comment.body && editWins(at, comment)) {
                        editedTexts += EditedText(comment.rawId, comment.body, newBody, actor, at)
                        comment.body = newBody
                        comment.bodyLastEditedAt = at
                        comment.bodyLastEditedBy().value = actor
                        setBodyProvenance(comment, prov)
                        commentAttachments[comment.rawId!!] = change.attachmentIds.orEmpty()
                    }
                    touch(comment, actor, at)
                    touchIssue(issue, actor, at)
                    updateContext.internalUpdatedNodes += comment
                }

                SyncIncomingChangeType.commentDeleted -> {
                    val comment = batch.comment(require(change.commentId, "commentId"))
                    if (!comment.isCommentDeleted) {
                        comment.isCommentDeleted = true
                        setBodyProvenance(comment, prov)
                        comment.referencedArtefacts().clear()
                        touch(comment, actor, at)
                        touchIssue(issue, actor, at)
                        updateContext.internalUpdatedNodes += comment
                    }
                }

                SyncIncomingChangeType.template ->
                    changeTemplate(batch, initial, change, at, actor, prov)

                SyncIncomingChangeType.type, SyncIncomingChangeType.issueState, SyncIncomingChangeType.priority,
                SyncIncomingChangeType.field, SyncIncomingChangeType.trackableAdded,
                SyncIncomingChangeType.trackableRemoved, SyncIncomingChangeType.assignmentAdded,
                SyncIncomingChangeType.assignmentTypeChanged, SyncIncomingChangeType.assignmentRemoved,
                SyncIncomingChangeType.relationAdded, SyncIncomingChangeType.relationTypeChanged,
                SyncIncomingChangeType.relationRemoved -> applyCohortChange(batch, index, change, at, actor, prov)
            }
        }

        val aggregation = IssueAggregationUpdater(updateContext)
        updateContext.internalUpdatedNodes += fold(batch, initial, aggregation)
        if (issue.state().value != oldState || issue.type().value != oldType) {
            aggregation.changedIssueStateOrType(issue, oldState, oldType)
        }
        updateContext.internalUpdatedNodes += batch.newItems
        updateContext.internalUpdatedNodes += batch.relatedNewItems
        updateContext.internalUpdatedNodes += batch.relatedIssues.values
        // insertion ordinal of the new items, carried in lastModifiedAt to markInsertionOrder (which restores it)
        batch.newItems.forEachIndexed { i, item -> item.lastModifiedAt = item.createdAt.plusNanos(i + 1L) }
        val saved = updateContext.save(issue, nodeRepository)
        markInsertionOrder(saved.rawId!!, existingItems.mapNotNull { it.rawId })
        // SDN keeps composite map entries removed from the map: remove the properties of removed templated fields
        val removedFields = batch.touchedFields.filter { it !in issue.templatedFields }
        if (removedFields.isNotEmpty()) {
            store.query(
                "MATCH (i:Issue {id: ${'$'}id}) SET i += ${'$'}props",
                mapOf("id" to saved.rawId, "props" to removedFields.associate { SyncStore.TEMPLATED_FIELDS_PREFIX + it to null })
            )
        }

        for ((index, comment, change) in newComments) {
            val commentId = comment.rawId ?: store.query(
                """
                MATCH (:Issue {id: ${'$'}issueId})-[:TIMELINE]->(c:IssueComment {origin: ${'$'}origin})
                RETURN c.id AS id ORDER BY c.createdAt DESC LIMIT 1
                """.trimIndent(), mapOf("issueId" to saved.rawId, "origin" to comment.origin)
            ).first()["id"] as String
            commentAttachments[commentId] = change.attachmentIds.orEmpty()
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
        val commentIds = newComments.map { (index, comment, _) -> comment to result.first { it.index == index }.id }
        notifyUsers(batch, saved.rawId!!, commentIds, editedTexts, oldState)
        val assignments = batch.assignmentResults + storeKeys(
            saved.rawId!!, ctx, batch.newAssignments, Issue.TIMELINE, "Assignment"
        )
        val relations = batch.relationResults + storeKeys(
            saved.rawId!!, ctx, batch.newRelations, Issue.TIMELINE, "IssueRelation"
        )
        return BatchResult(
            result.sortedBy { it.index }, assignments.sortedBy { it.index }, relations.sortedBy { it.index },
            bodyAttachments, commentAttachments
        )
    }

    /** An edit of the body of the issue ([commentId] null) or of a comment */
    private class EditedText(
        val commentId: String?, val old: String, val new: String, val actor: User, val at: OffsetDateTime
    )

    /**
     * Tells users about the changes of a batch. Old changes are left out by the [IssueNotifier].
     *
     * @param commentIds the new comments with their ids
     * @param oldState the state before the batch: items that did not change it, because there is a newer one, are no news
     */
    private suspend fun notifyUsers(
        batch: Batch, issueId: String, commentIds: List<Pair<IssueComment, String>>, editedTexts: List<EditedText>,
        oldState: IssueState
    ) {
        val stateChanged = !same(batch.issue.state().value, oldState)
        val lastState = batch.newItems.filterIsInstance<StateChangedEvent>().maxByOrNull { it.createdAt }
        suspend fun event(
            item: TimelineItem, kind: NotificationKind, commentId: String? = null, assignee: User? = null,
            text: String? = null, trackable: Trackable? = null
        ) = IssueEvent(
            issueId, kind, item.createdBy().value.rawId, item.createdAt, commentId, assignee?.rawId, text,
            trackableId = trackable?.rawId, imsProjectId = batch.ctx.projectId
        )
        val events = batch.newItems.mapNotNull { item ->
            when (item) {
                is IssueComment -> event(
                    item, NotificationKind.COMMENT, commentIds.first { it.first === item }.second, text = item.body
                )
                is StateChangedEvent -> if (stateChanged && item === lastState) event(item, NotificationKind.STATE_CHANGE) else null
                is Assignment -> event(item, NotificationKind.ASSIGNMENT, assignee = item.user().value)
                is AddedToTrackableEvent -> event(item, NotificationKind.NEW_ISSUE, trackable = item.addedToTrackable().value)
                else -> null
            }
        }
        issueNotifier.notify(events + editedTexts.map {
            IssueEvent(
                issueId, NotificationKind.MENTION, it.actor.rawId, it.at, it.commentId, text = it.new, oldText = it.old,
                imsProjectId = batch.ctx.projectId
            )
        })
    }

    /**
     * Applies one cohort change (type, exact state, priority, templated field, trackable, typed assignment, relation)
     * of a batch: validates it and adds its timeline items; the fold derives the state afterwards
     */
    private suspend fun applyCohortChange(
        batch: Batch, index: Int, change: SyncIncomingChangeInput, at: OffsetDateTime, actor: User, prov: Prov
    ) {
        val issue = batch.issue
        val ctx = batch.ctx
        val allItems = batch.allItems

        suspend fun add(item: TimelineItem) {
            attach(issue, item, at, actor, ctx, prov)
            batch.newItems += item
        }

        when (change.type) {
            SyncIncomingChangeType.type -> {
                val type = node<IssueType>(require(change.typeId, "typeId"), "IssueType")
                if (!inTemplate(batch, at, issue.template().value.issueTypes().any { same(it, type) }, "IssueType ${type.rawId}")) {
                    return
                }
                batch.typeTouched = true
                batch.sameInstant<TypeChangedEvent>(at)?.let {
                    it.newType().value = type
                    markImported(it, ctx, prov)
                    return
                }
                val event = TypeChangedEvent(at, at)
                event.oldType().value = type
                event.newType().value = type
                add(event)
            }

            SyncIncomingChangeType.issueState -> {
                val state = node<IssueState>(require(change.stateId, "stateId"), "IssueState")
                if (!inTemplate(batch, at, issue.template().value.issueStates().any { same(it, state) }, "IssueState ${state.rawId}")) {
                    return
                }
                batch.sameInstant<StateChangedEvent>(at)?.let {
                    it.newState().value = state
                    markImported(it, ctx, prov)
                    return
                }
                val event = StateChangedEvent(at, at)
                event.oldState().value = state
                event.newState().value = state
                add(event)
            }

            SyncIncomingChangeType.priority -> {
                val priority = change.priorityId?.let { node<IssuePriority>(it, "IssuePriority") }
                if (priority != null && !inTemplate(
                        batch, at, issue.template().value.issuePriorities().any { same(it, priority) },
                        "IssuePriority ${priority.rawId}"
                    )
                ) {
                    return
                }
                batch.priorityTouched = true
                batch.sameInstant<PriorityChangedEvent>(at)?.let {
                    it.newPriority().value = priority
                    markImported(it, ctx, prov)
                    return
                }
                val event = PriorityChangedEvent(at, at)
                event.newPriority().value = priority
                add(event)
            }

            SyncIncomingChangeType.field -> {
                val name = require(change.name, "name")
                val template = issue.template().value
                if (!inTemplate(batch, at, name in template.templateFieldSpecifications, "Templated field $name")) {
                    return
                }
                add(TemplatedFieldChangedEvent(at, at, name, null, fieldValue(template, name, change.value)))
                batch.touchedFields += name
            }

            SyncIncomingChangeType.trackableAdded, SyncIncomingChangeType.trackableRemoved -> {
                val trackableId = require(change.trackableId, "trackableId")
                require(trackableId in batch.scopeIds()) {
                    "Trackable $trackableId is neither the trackable nor a scope trackable of IMSProject ${ctx.projectId}"
                }
                val trackable = batch.touchedTrackables[trackableId]
                    ?: issue.trackables().firstOrNull { it.rawId == trackableId }
                    ?: (if (trackableId == ctx.trackable.rawId) ctx.trackable else null)
                    ?: node<Trackable>(trackableId, "Trackable")
                batch.touchedTrackables[trackableId] = trackable
                if (change.type == SyncIncomingChangeType.trackableAdded) {
                    val event = AddedToTrackableEvent(at, at)
                    event.addedToTrackable().value = trackable
                    add(event)
                } else {
                    val event = RemovedFromTrackableEvent(at, at)
                    event.removedFromTrackable().value = trackable
                    add(event)
                }
            }

            SyncIncomingChangeType.assignmentAdded -> {
                val key = require(change.key, "key")
                val known = batch.newAssignments.firstOrNull { it.third == key }
                if (known != null) {
                    batch.newAssignments += Triple(index, known.second, key)
                    return
                }
                val existingId = keyedNode(issue, ctx, "Assignment", key)
                if (existingId != null) {
                    batch.assignmentResults += SyncIndexedId(index, existingId)
                    return
                }
                val user = assignableUser(issue, ctx, require(change.userId, "userId"))
                val type = change.typeId?.let { node<AssignmentType>(it, "AssignmentType") }
                if (type != null && !inTemplate(
                        batch, at, issue.template().value.assignmentTypes().any { same(it, type) },
                        "AssignmentType ${type.rawId}"
                    )
                ) {
                    return
                }
                val assignment = Assignment(at, at)
                assignment.user().value = user
                assignment.type().value = type
                assignment.initialType().value = type
                add(assignment)
                issue.participants() += user
                batch.touchedAssignments += assignment
                batch.newAssignments += Triple(index, assignment, key)
            }

            SyncIncomingChangeType.assignmentTypeChanged -> {
                val assignment = assignmentOf(batch, require(change.assignmentId, "assignmentId"))
                val type = change.typeId?.let { node<AssignmentType>(it, "AssignmentType") }
                if (type != null && !inTemplate(
                        batch, at, issue.template().value.assignmentTypes().any { same(it, type) },
                        "AssignmentType ${type.rawId}"
                    )
                ) {
                    return
                }
                batch.touchedAssignments += assignment
                batch.sameInstant<AssignmentTypeChangedEvent>(at) { sameNode(it.assignment().value, assignment) }?.let {
                    it.newType().value = type
                    markImported(it, ctx, prov)
                    return
                }
                val event = AssignmentTypeChangedEvent(at, at)
                event.assignment().value = assignment
                event.newType().value = type
                add(event)
            }

            SyncIncomingChangeType.assignmentRemoved -> {
                val assignment = assignmentOf(batch, require(change.assignmentId, "assignmentId"))
                if (allItems.any { it is RemovedAssignmentEvent && sameNode(it.removedAssignment().value, assignment) }) {
                    return
                }
                val event = RemovedAssignmentEvent(at, at)
                event.removedAssignment().value = assignment
                add(event)
            }

            SyncIncomingChangeType.relationAdded -> {
                val key = require(change.key, "key")
                val known = batch.newRelations.firstOrNull { it.third == key }
                if (known != null) {
                    batch.newRelations += Triple(index, known.second, key)
                    return
                }
                val existingId = keyedNode(issue, ctx, "IssueRelation", key)
                if (existingId != null) {
                    batch.relationResults += SyncIndexedId(index, existingId)
                    return
                }
                val target = batch.related(relationTarget(batch, require(change.targetIssueId, "targetIssueId")))
                val type = change.typeId?.let { node<IssueRelationType>(it, "IssueRelationType") }
                if (type != null && !inTemplate(
                        batch, at, issue.template().value.relationTypes().any { same(it, type) },
                        "IssueRelationType ${type.rawId}"
                    )
                ) {
                    return
                }
                val relation = IssueRelation(at, at)
                relation.relatedIssue().value = target
                relation.type().value = type
                relation.initialType().value = type
                add(relation)
                val relatedEvent = RelatedByIssueEvent(at, at)
                relatedEvent.relation().value = relation
                attachRelated(batch, target, relatedEvent, at, actor, prov)
                batch.touchedRelations += relation
                batch.newRelations += Triple(index, relation, key)
            }

            SyncIncomingChangeType.relationTypeChanged -> {
                val relation = relationOf(batch, require(change.relationId, "relationId"))
                val type = change.typeId?.let { node<IssueRelationType>(it, "IssueRelationType") }
                if (type != null && !inTemplate(
                        batch, at, issue.template().value.relationTypes().any { same(it, type) },
                        "IssueRelationType ${type.rawId}"
                    )
                ) {
                    return
                }
                batch.touchedRelations += relation
                batch.sameInstant<OutgoingRelationTypeChangedEvent>(at) { sameNode(it.issueRelation().value, relation) }?.let {
                    it.newType().value = type
                    markImported(it, ctx, prov)
                    batch.relatedNewItems.filterIsInstance<IncomingRelationTypeChangedEvent>().lastOrNull { incoming ->
                        incoming.createdAt.isEqual(at) && sameNode(incoming.issueRelation().value, relation)
                    }?.let { incoming -> incoming.newType().value = type; markImported(incoming, ctx, prov) }
                    return
                }
                val event = OutgoingRelationTypeChangedEvent(at, at)
                event.issueRelation().value = relation
                event.newType().value = type
                add(event)
                batch.relatedOf(relation)?.let { target ->
                    val relatedEvent = IncomingRelationTypeChangedEvent(at, at)
                    relatedEvent.issueRelation().value = relation
                    relatedEvent.newType().value = type
                    attachRelated(batch, target, relatedEvent, at, actor, prov)
                }
                batch.touchedRelations += relation
            }

            SyncIncomingChangeType.relationRemoved -> {
                val relation = relationOf(batch, require(change.relationId, "relationId"))
                if (allItems.any { it is RemovedOutgoingRelationEvent && sameNode(it.removedRelation().value, relation) }) {
                    return
                }
                val event = RemovedOutgoingRelationEvent(at, at)
                event.removedRelation().value = relation
                add(event)
                batch.relatedOf(relation)?.let { target ->
                    val relatedEvent = RemovedIncomingRelationEvent(at, at)
                    relatedEvent.removedRelation().value = relation
                    attachRelated(batch, target, relatedEvent, at, actor, prov)
                }
                batch.touchedRelations += relation
            }

            else -> throw IllegalStateException("Not a cohort change: ${change.type}")
        }
    }

    /**
     * Values of the issue before the first change event of each kind (start of the re-chained `old*` values)
     */
    private class InitialValues(
        val title: String,
        val state: IssueState,
        val type: IssueType,
        val priority: IssuePriority?,
        private val fieldEvents: List<TimelineItem>,
        private val currentFields: Map<String, String>
    ) {
        /** Value of templated field [name] before its first change event (null = not set) */
        fun field(name: String): String? = when (val first = fieldEvents.firstOrNull { fieldNameOf(it) == name }) {
            is TemplatedFieldChangedEvent -> first.oldValue
            is RemovedTemplatedFieldEvent -> first.oldValue
            else -> currentFields[name]
        }
    }

    /**
     * Computes the [InitialValues] from the existing timeline
     */
    private suspend fun initialValues(
        issue: Issue, existingItems: List<TimelineItem>, order: Comparator<TimelineItem>
    ): InitialValues {
        val sorted = existingItems.sortedWith(order)
        return InitialValues(
            title = sorted.filterIsInstance<TitleChangedEvent>().firstOrNull()?.oldTitle ?: issue.title,
            state = sorted.filterIsInstance<StateChangedEvent>().firstOrNull()?.oldState()?.value ?: issue.state().value,
            type = sorted.filterIsInstance<TypeChangedEvent>().firstOrNull()?.oldType()?.value ?: issue.type().value,
            priority = sorted.filterIsInstance<PriorityChangedEvent>().firstOrNull()?.let { it.oldPriority().value }
                ?: (if (sorted.any { it is PriorityChangedEvent }) null else issue.priority().value),
            fieldEvents = sorted.filter { fieldNameOf(it) != null },
            currentFields = issue.templatedFields.toMap()
        )
    }

    /**
     * Template change ([SyncIncomingChangeType.template]): applied with type / state / priority / templated fields /
     * assignment and relation types of the target template, as child items of the [TemplateChangedEvent] at the same
     * instant. Never back-dated ([valueChangedAfter]): dropped silently if any value change is later, or LOCAL at the
     * same instant. A change to the current template only applies the given type / state / fields (as plain changes).
     */
    private suspend fun changeTemplate(
        batch: Batch, initial: InitialValues, change: SyncIncomingChangeInput, at: OffsetDateTime, actor: User,
        prov: Prov
    ) {
        val issue = batch.issue
        val ctx = batch.ctx
        val target = node<IssueTemplate>(require(change.templateId, "templateId"), "IssueTemplate")
        val givenType = change.typeId?.let { typeOf(target, it) }
        val givenState = change.stateId?.let { id ->
            node<IssueState>(id, "IssueState").also { state ->
                require(target.issueStates().any { same(it, state) }) {
                    "IssueState $id is not part of IssueTemplate ${target.rawId}"
                }
            }
        }
        val givenFields = jsonObject(change.fields, "fields").mapValues { (name, value) ->
            fieldValue(target, name, value)
        }
        // children share the instant of the template change (ties: insertion order, see SyncTimelineOrder)
        fun next(): OffsetDateTime = at
        suspend fun child(parent: ParentTimelineItem?, item: TimelineItem) {
            attach(issue, item, item.createdAt, actor, ctx, prov)
            batch.newItems += item
            parent?.childItems()?.plusAssign(item)
        }

        val event = TemplateChangedEvent(at, at)
        markImported(event, ctx, prov)
        // existing items before the change and all items of this batch so far (equal-instant ones: insertion order)
        val before = batch.allItems.filter { item -> batch.order.compare(item, event) < 0 || batch.newItems.any { it === item } }
        val type = before.filterIsInstance<TypeChangedEvent>().sortedWith(batch.order).lastOrNull()?.newType()?.value ?: initial.type
        val state = before.filterIsInstance<StateChangedEvent>().sortedWith(batch.order).lastOrNull()?.newState()?.value
            ?: initial.state
        if (same(target, issue.template().value)) {
            if (givenType != null && !same(givenType, type)) {
                child(null, TypeChangedEvent(at, at).also { it.oldType().value = type; it.newType().value = givenType })
                batch.typeTouched = true
            }
            if (givenState != null && !same(givenState, state)) {
                child(null, StateChangedEvent(at, at).also { it.oldState().value = state; it.newState().value = givenState })
            }
            for ((name, value) in givenFields) {
                if (fieldAt(batch, initial, name, before) != value) {
                    child(null, TemplatedFieldChangedEvent(at, at, name, null, value))
                    batch.touchedFields += name
                }
            }
            return
        }
        require(!target.isAbstract && !target.isDeprecated) {
            "IssueTemplate ${target.rawId} is abstract or deprecated and cannot be used by issues"
        }
        if (valueChangedAfter(batch, at)) {
            batch.templateDropped = true
            return
        }
        event.oldTemplate().value = issue.template().value
        event.newTemplate().value = target
        attach(issue, event, at, actor, ctx, prov)
        batch.newItems += event
        issue.template().value = target

        // templated fields: given values, else the current one if valid, else null; fields of the old template removed
        val currentFields = issue.templatedFields.keys.associateWith { fieldAt(batch, initial, it, before) }
        for ((name, schema) in target.templateFieldSpecifications) {
            val current = currentFields[name]
            val value = givenFields[name] ?: current?.takeIf { isValidField(schema, it) } ?: "null"
            if (value != current) {
                next().let { t -> child(event, TemplatedFieldChangedEvent(t, t, name, current, value)) }
                batch.touchedFields += name
            }
        }
        for ((name, current) in currentFields) {
            if (name !in target.templateFieldSpecifications) {
                next().let { t -> child(event, RemovedTemplatedFieldEvent(t, t, name, current ?: "null")) }
                batch.touchedFields += name
            }
        }
        val newType = givenType ?: type.takeIf { t -> target.issueTypes().any { same(it, t) } } ?: defaultType(ctx, target)
        if (!same(newType, type)) {
            next().let { t -> child(event, TypeChangedEvent(t, t).also { it.oldType().value = type; it.newType().value = newType }) }
            batch.typeTouched = true
        }
        val newState = givenState ?: state.takeIf { s -> target.issueStates().any { same(it, s) } }
            ?: stateFor(target, state.isOpen, null)
        if (!same(newState, state)) {
            next().let { t -> child(event, StateChangedEvent(t, t).also { it.oldState().value = state; it.newState().value = newState }) }
        }
        val priority = before.filterIsInstance<PriorityChangedEvent>().sortedWith(batch.order).lastOrNull()?.let { it.newPriority().value }
            ?: (if (before.any { it is PriorityChangedEvent }) null else initial.priority)
        val newPriority = priority?.takeIf { p -> target.issuePriorities().any { same(it, p) } }
        if (!sameNode(newPriority, priority)) {
            next().let { t ->
                child(event, PriorityChangedEvent(t, t).also {
                    it.oldPriority().value = priority
                    it.newPriority().value = newPriority
                })
            }
            batch.priorityTouched = true
        }
        for (assignment in batch.allItems.filterIsInstance<Assignment>()) {
            if (batch.allItems.any { it is RemovedAssignmentEvent && sameNode(it.removedAssignment().value, assignment) }) {
                continue
            }
            val assignmentType = batch.allItems.filter { it is AssignmentTypeChangedEvent && sameNode(it.assignment().value, assignment) }
                .filter { item -> before.any { it === item } }.sortedWith(batch.order).lastOrNull()
                ?.let { (it as AssignmentTypeChangedEvent).newType().value } ?: assignment.initialType().value
            if (assignmentType != null && target.assignmentTypes().none { same(it, assignmentType) }) {
                val t = next()
                child(event, AssignmentTypeChangedEvent(t, t).also {
                    it.assignment().value = assignment
                    it.oldType().value = assignmentType
                })
                batch.touchedAssignments += assignment
            }
        }
        for (relation in batch.allItems.filterIsInstance<IssueRelation>()) {
            if (batch.allItems.any { it is RemovedOutgoingRelationEvent && sameNode(it.removedRelation().value, relation) }) {
                continue
            }
            val relationType = batch.allItems.filter { it is OutgoingRelationTypeChangedEvent && sameNode(it.issueRelation().value, relation) }
                .filter { item -> before.any { it === item } }.sortedWith(batch.order).lastOrNull()
                ?.let { (it as OutgoingRelationTypeChangedEvent).newType().value } ?: relation.initialType().value
            if (relationType != null && target.relationTypes().none { same(it, relationType) }) {
                val t = next()
                val outgoing = OutgoingRelationTypeChangedEvent(t, t)
                outgoing.issueRelation().value = relation
                outgoing.oldType().value = relationType
                child(event, outgoing)
                batch.relatedOf(relation)?.let { related ->
                    val incoming = IncomingRelationTypeChangedEvent(t, t)
                    incoming.issueRelation().value = relation
                    incoming.oldType().value = relationType
                    attachRelated(batch, related, incoming, t, actor, prov)
                }
                batch.touchedRelations += relation
            }
        }
    }

    /**
     * Template changes are never back-dated (W1): true if any value change of the issue (template, type, state,
     * priority, templated field, assignment / relation creation or type change) is later than [at], or LOCAL at [at]
     * (equal-instant imports apply in insertion order)
     */
    private fun valueChangedAfter(batch: Batch, at: OffsetDateTime): Boolean = batch.allItems.any { item ->
        val valueChange = when (item) {
            is TemplateChangedEvent, is TypeChangedEvent, is StateChangedEvent, is PriorityChangedEvent,
            is TemplatedFieldChangedEvent, is RemovedTemplatedFieldEvent, is Assignment, is AssignmentTypeChangedEvent,
            is IssueRelation, is OutgoingRelationTypeChangedEvent -> true

            else -> false
        }
        valueChange && (item.createdAt > at ||
                (item.createdAt.isEqual(at) && item.provenanceKind != ProvenanceKind.IMPORTED.name))
    }

    /**
     * Value of templated field [name] after the items [before] (null = not set)
     */
    private fun fieldAt(batch: Batch, initial: InitialValues, name: String, before: List<TimelineItem>): String? {
        return when (val last = before.filter { fieldNameOf(it) == name }.sortedWith(batch.order).lastOrNull()) {
            is TemplatedFieldChangedEvent -> last.newValue
            is RemovedTemplatedFieldEvent -> null
            else -> initial.field(name) ?: batch.issue.templatedFields[name]
        }
    }

    /**
     * Checks that a template-bound value is allowed by the issue's current template. If not, the change is dropped
     * (false) when a later template change superseded it or an earlier template change of the batch was dropped, else
     * it is invalid.
     *
     * @param valid true if the current template allows the value
     * @param what description for the error message
     * @return true if the change is to be applied
     */
    private suspend fun inTemplate(batch: Batch, at: OffsetDateTime, valid: Boolean, what: String): Boolean {
        if (valid) {
            return true
        }
        if (batch.templateChangedAfter(at) || batch.templateDropped) {
            return false
        }
        throw IllegalArgumentException(
            "$what is not part of IssueTemplate ${batch.issue.template().value.rawId} of Issue ${batch.issue.rawId}"
        )
    }

    /**
     * Recomputes the derived state of the issue of [batch] by folding its timeline in timeline order:
     * title and state (also re-chaining `oldTitle` / `oldState` of the events), labels (only labels which have
     * events) and assignments (active = not referenced by a RemovedAssignmentEvent); type, priority, templated fields,
     * trackables, assignment types and relations (membership and type) only if this batch changed them.
     * Updates the aggregation for trackable and relation changes (state / type: by the caller).
     *
     * @return modified existing timeline items / nodes which must be saved
     */
    private suspend fun fold(batch: Batch, initial: InitialValues, aggregation: IssueAggregationUpdater): List<Node> {
        val issue = batch.issue
        val modified = mutableListOf<Node>()
        var sorted = batch.allItems.sortedWith(batch.order)
        var title = initial.title
        for (event in sorted.filterIsInstance<TitleChangedEvent>()) {
            if (event.oldTitle != title) {
                event.oldTitle = title
                modified += event
            }
            title = event.newTitle
        }
        issue.title = title

        var state = initial.state
        for (event in sorted.filterIsInstance<StateChangedEvent>()) {
            if (!same(event.oldState().value, state)) {
                event.oldState().value = state
                modified += event
            }
            state = event.newState().value
        }
        if (!same(issue.state().value, state)) {
            issue.state().value = state
        }

        if (batch.typeTouched) {
            var type = initial.type
            for (event in sorted.filterIsInstance<TypeChangedEvent>()) {
                if (!same(event.oldType().value, type)) {
                    event.oldType().value = type
                    modified += event
                }
                type = event.newType().value
            }
            if (!same(issue.type().value, type)) {
                issue.type().value = type
            }
        }

        if (batch.priorityTouched) {
            var priority = initial.priority
            for (event in sorted.filterIsInstance<PriorityChangedEvent>()) {
                if (!sameNode(event.oldPriority().value, priority)) {
                    event.oldPriority().value = priority
                    modified += event
                }
                priority = event.newPriority().value
            }
            if (!sameNode(issue.priority().value, priority)) {
                issue.priority().value = priority
            }
        }

        for (name in batch.touchedFields) {
            var value = initial.field(name)
            for (event in sorted.filter { fieldNameOf(it) == name }) {
                when (event) {
                    is TemplatedFieldChangedEvent -> {
                        if (event.oldValue != value) {
                            event.oldValue = value
                            modified += event
                        }
                        value = event.newValue
                    }

                    is RemovedTemplatedFieldEvent -> value = null
                }
            }
            if (value == null) {
                issue.templatedFields.remove(name)
            } else {
                issue.templatedFields[name] = value
            }
        }

        foldTrackables(batch, sorted, aggregation)
        sorted = batch.allItems.sortedWith(batch.order)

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
        for (assignment in batch.touchedAssignments.distinct()) {
            var type = assignment.initialType().value
            for (event in sorted.filter { it is AssignmentTypeChangedEvent && sameNode(it.assignment().value, assignment) }) {
                event as AssignmentTypeChangedEvent
                if (!sameNode(event.oldType().value, type)) {
                    event.oldType().value = type
                    modified += event
                }
                type = event.newType().value
            }
            if (!sameNode(assignment.type().value, type)) {
                assignment.type().value = type
                modified += assignment
            }
        }

        foldRelations(batch, sorted, aggregation, modified)
        return modified
    }

    /**
     * Trackable membership for trackables this batch changed: the latest AddedToTrackableEvent /
     * RemovedFromTrackableEvent of a trackable decides. A removal taking effect unpins the issue on the trackable and
     * removes labels / artefacts no longer reachable (core semantics, as IMPORTED child items of the removal event).
     */
    private suspend fun foldTrackables(batch: Batch, sorted: List<TimelineItem>, aggregation: IssueAggregationUpdater) {
        val issue = batch.issue
        for ((trackableId, trackable) in batch.touchedTrackables) {
            val last = sorted.lastOrNull {
                (it is AddedToTrackableEvent && it.addedToTrackable().value?.rawId == trackableId) ||
                        (it is RemovedFromTrackableEvent && it.removedFromTrackable().value?.rawId == trackableId)
            } ?: continue
            val present = issue.trackables().any { it.rawId == trackableId }
            if (last is AddedToTrackableEvent && !present) {
                issue.trackables() += trackable
                aggregation.addedIssueToTrackable(issue, trackable)
            } else if (last is RemovedFromTrackableEvent && present) {
                issue.trackables() -= issue.trackables().first { it.rawId == trackableId }
                require(issue.trackables().isNotEmpty()) { "Issue ${issue.rawId} must remain on at least one Trackable" }
                val byUser = last.createdBy().value
                val prov = Prov(last.provenanceProjectId ?: batch.ctx.projectId, last.provenanceNativeId, last.provenanceHops ?: 0)
                val children = mutableListOf<TimelineItem>()
                if (issue.pinnedOn().any { it.rawId == trackableId }) {
                    children += issueService.removeIssueFromPinnedIssues(issue, trackable, last.createdAt, byUser)
                }
                for (artefact in issue.artefacts().filter { it.trackable().value?.rawId == trackableId }) {
                    children += issueService.removeArtefactFromIssue(issue, artefact, last.createdAt, byUser)
                }
                val remaining = issue.trackables().mapNotNull { it.rawId }.toSet()
                for (label in issue.labels().filter { l -> l.trackables().none { it.rawId in remaining } }) {
                    children += issueService.removeLabelFromIssue(issue, label, last.createdAt, byUser)
                }
                for (child in children) {
                    markImported(child, batch.ctx, prov)
                    last.childItems() += child
                    batch.newItems += child
                }
                aggregation.removedIssueFromTrackable(issue, trackable)
            }
        }
    }

    /**
     * Relations this batch changed: active = not referenced by a RemovedOutgoingRelationEvent (both ends updated,
     * aggregation created / deleted); type = latest type change event (re-chaining `oldType` of the outgoing and the
     * incoming events, re-aggregated on change).
     */
    private suspend fun foldRelations(
        batch: Batch, sorted: List<TimelineItem>, aggregation: IssueAggregationUpdater, modified: MutableList<Node>
    ) {
        val issue = batch.issue
        for (relation in batch.touchedRelations.distinctBy { it.rawId ?: System.identityHashCode(it).toString() }) {
            val related = batch.relatedOf(relation)
            var type = relation.initialType().value
            for (event in sorted.filter { it is OutgoingRelationTypeChangedEvent && sameNode(it.issueRelation().value, relation) }) {
                event as OutgoingRelationTypeChangedEvent
                if (!sameNode(event.oldType().value, type)) {
                    event.oldType().value = type
                    modified += event
                }
                type = event.newType().value
            }
            if (related != null) {
                var incomingType = relation.initialType().value
                val relatedItems = (related.timelineItems().toList() + batch.relatedNewItems).distinct()
                    .filter { it is IncomingRelationTypeChangedEvent && sameNode(it.issueRelation().value, relation) }
                    .sortedWith(batch.order)
                for (event in relatedItems) {
                    event as IncomingRelationTypeChangedEvent
                    if (!sameNode(event.oldType().value, incomingType)) {
                        event.oldType().value = incomingType
                        modified += event
                    }
                    incomingType = event.newType().value
                }
            }
            val active = related != null && sorted.none {
                it is RemovedOutgoingRelationEvent && sameNode(it.removedRelation().value, relation)
            }
            val present = issue.outgoingRelations().any { sameNode(it, relation) }
            val typeChanged = !sameNode(relation.type().value, type)
            if (typeChanged) {
                relation.type().value = type
                modified += relation
            }
            if (active && !present) {
                issue.outgoingRelations() += relation
                related!!.incomingRelations() += relation
                aggregation.createdIssueRelation(relation)
            } else if (!active && present) {
                issue.outgoingRelations() -= relation
                related?.incomingRelations()?.minusAssign(relation)
                aggregation.deletedIssueRelation(relation)
            } else if (active && typeChanged) {
                aggregation.deletedIssueRelation(relation)
                aggregation.createdIssueRelation(relation)
            }
        }
    }

    /**
     * Assignment of [user] active at [at] (created at or before, not removed at or before), latest first
     */
    private suspend fun activeAssignmentAt(
        user: User, at: OffsetDateTime, items: List<TimelineItem>, order: Comparator<TimelineItem>
    ): Assignment? {
        val removed = items.filterIsInstance<RemovedAssignmentEvent>().filter { it.createdAt <= at }
            .mapNotNull { it.removedAssignment().value }.toSet()
        return items.filterIsInstance<Assignment>().filter { it.createdAt <= at && it !in removed }
            .filter { it.user().value == user }.sortedWith(order).lastOrNull()
    }

    // ------------------------------------------------------------------ cohort validation helpers

    /**
     * Insertion order ([SyncTimelineOrder.ORDER]) of the timeline items of [issue] by id (only items created by
     * api-sync since the order was introduced have one)
     */
    private suspend fun insertionOrders(issue: Issue): Map<String, Long> = store.query(
        """
        MATCH (:Issue {id: ${'$'}id})-[:${Issue.TIMELINE}]->(n) WHERE n.${SyncTimelineOrder.ORDER} IS NOT NULL
        RETURN n.id AS id, n.${SyncTimelineOrder.ORDER} AS ord
        """.trimIndent(), mapOf("id" to issue.rawId)
    ).associate { it["id"] as String to (it["ord"] as Number).toLong() }

    /**
     * Stores the insertion order on the timeline items of issue [issueId] created by this batch (all items but
     * [existingIds]): the sync sequence of this transaction * [ORDINALS] + the ordinal of the item in the batch (passed
     * as `lastModifiedAt - createdAt` in nanoseconds, then restored), so equal-instant items of later batches, and later
     * items of one batch, win the fold
     */
    private suspend fun markInsertionOrder(issueId: String, existingIds: List<String>) {
        store.query(
            """
            MATCH (:Issue {id: ${'$'}id})-[:${Issue.TIMELINE}]->(n)
            WHERE n.${SyncTimelineOrder.ORDER} IS NULL AND NOT n.id IN ${'$'}existing
            WITH n, duration.inSeconds(n.createdAt, n.lastModifiedAt) AS d
            WITH n, CASE WHEN d.seconds = 0 AND d.nanosecondsOfSecond > 0 AND d.nanosecondsOfSecond < $ORDINALS
                THEN d.nanosecondsOfSecond ELSE 0 END AS ordinal
            SET n.${SyncTimelineOrder.ORDER} = ${'$'}order * $ORDINALS + ordinal,
                n.lastModifiedAt = CASE WHEN ordinal > 0 THEN n.createdAt ELSE n.lastModifiedAt END
            """.trimIndent(),
            mapOf("id" to issueId, "existing" to existingIds, "order" to syncChangeService.sequence())
        )
    }

    /**
     * The user of an assignmentAdded change: an IMSUser of the IMS of [ctx], or a GropiusUser with READ on one of the
     * trackables of [issue] (no assignment of arbitrary users)
     */
    private suspend fun assignableUser(issue: Issue, ctx: ProjectContext, userId: String): User {
        return when (val user = nodeRepository.findById(userId).awaitSingleOrNull()) {
            is IMSUser -> users.imsUserOf(userId, ctx.ims)
            is GropiusUser -> {
                val allowed = user.isAdmin || issue.trackables().any { trackable ->
                    authorizationChecker.hasAuthorization(
                        trackable, Permission(NodePermission.READ, GropiusAuthorizationContext(userId))
                    ).awaitSingle()
                }
                require(allowed) { "GropiusUser $userId has no READ permission on a Trackable of Issue ${issue.rawId}" }
                user
            }

            else -> throw IllegalArgumentException("User $userId not found")
        }
    }

    /**
     * The target of a relationAdded change: an issue in scope of the caller which is on a trackable of the IMSProject
     * (primary or scope) or linked to an IMSProject of the same IMS
     */
    private suspend fun relationTarget(batch: Batch, targetIssueId: String): Issue {
        require(targetIssueId != batch.issue.rawId) { "An Issue cannot relate to itself" }
        val target = issueRepository.findById(targetIssueId).awaitSingleOrNull()
            ?: throw IllegalArgumentException("Issue $targetIssueId not found")
        access.checkIssueInCallerScope(targetIssueId)
        val ok = store.query(
            """
            MATCH (i:Issue {id: ${'$'}id})
            RETURN EXISTS { MATCH (t:Trackable)-[:ISSUE]->(i) WHERE t.id IN ${'$'}scope }
                OR EXISTS {
                    MATCH (:IMS {id: ${'$'}imsId})-[:PROJECT]->(p:IMSProject)
                    MATCH (l:${SyncGraph.LINK} {nodeId: ${'$'}id})
                    WHERE l.projectId = p.id AND l.kind = 'ISSUE' AND l.state <> 'TOMBSTONE'
                } AS ok
            """.trimIndent(),
            mapOf("id" to targetIssueId, "scope" to batch.scopeIds().toList(), "imsId" to batch.ctx.ims.rawId)
        ).firstOrNull()?.get("ok") as Boolean? ?: false
        require(ok) {
            "Issue $targetIssueId is neither on a trackable of IMSProject ${batch.ctx.projectId} nor linked on its IMS"
        }
        return target
    }

    /**
     * An existing assignment of the batch's issue by id (no assignment of another issue)
     */
    private suspend fun assignmentOf(batch: Batch, assignmentId: String): Assignment {
        return batch.existingItems.filterIsInstance<Assignment>().firstOrNull { it.rawId == assignmentId }
            ?: throw IllegalArgumentException("Assignment $assignmentId is not part of Issue ${batch.issue.rawId}")
    }

    /**
     * An existing outgoing relation of the batch's issue by id (no relation of another issue)
     */
    private suspend fun relationOf(batch: Batch, relationId: String): IssueRelation {
        return batch.existingItems.filterIsInstance<IssueRelation>().firstOrNull { it.rawId == relationId }
            ?: throw IllegalArgumentException("IssueRelation $relationId is not an outgoing relation of Issue ${batch.issue.rawId}")
    }

    /**
     * Id of the assignment / outgoing relation (timeline item of the issue) created from the IMSProject with
     * idempotency [key], if any, including removed ones: a replay never resurrects a removed item (re-adding needs a
     * new key)
     */
    private suspend fun keyedNode(issue: Issue, ctx: ProjectContext, label: String, key: String): String? {
        return store.query(
            """
            MATCH (:Issue {id: ${'$'}issueId})-[:${Issue.TIMELINE}]->(n:$label {$CHANGE_KEY: ${'$'}key})
            WHERE n.provenanceProjectId = ${'$'}projectId
            RETURN n.id AS id ORDER BY n.createdAt, n.id LIMIT 1
            """.trimIndent(), mapOf("issueId" to issue.rawId, "key" to key, "projectId" to ctx.projectId)
        ).firstOrNull()?.get("id") as String?
    }

    /**
     * Stores the idempotency keys of the assignments / relations created by a batch (after saving) and returns their
     * ids by change index. Saved new nodes are found by their properties (GraphGlue saves copies of related nodes):
     * timestamp, provenance, user / target issue and type; equal candidates are interchangeable.
     */
    private suspend fun <T : TimelineItem> storeKeys(
        issueId: String, ctx: ProjectContext, created: List<Triple<Int, T, String>>, relationship: String, label: String
    ): List<SyncIndexedId> {
        val ids = mutableMapOf<String, String>()
        for ((_, item, key) in created) {
            if (key in ids) {
                continue
            }
            val (endRelationship, endId, typeId) = when (item) {
                is Assignment -> Triple(Assignment.USER, item.user().value.rawId, item.initialType().value?.rawId)
                is IssueRelation -> Triple(IssueRelation.RELATED_ISSUE, item.relatedIssue().value?.rawId, item.initialType().value?.rawId)
                else -> throw IllegalStateException("Unexpected keyed item ${item::class.simpleName}")
            }
            val id = item.rawId ?: store.query(
                """
                MATCH (:Issue {id: ${'$'}issueId})-[:$relationship]->(n:$label)-[:$endRelationship]->({id: ${'$'}endId})
                WHERE n.provenanceProjectId = ${'$'}projectId AND n.$CHANGE_KEY IS NULL AND NOT n.id IN ${'$'}taken
                  AND n.createdAt = ${'$'}at AND coalesce(n.provenanceNativeId, '') = coalesce(${'$'}nativeId, '')
                  AND coalesce(head([(n)-[:INITIAL_TYPE]->(t) | t.id]), '') = coalesce(${'$'}typeId, '')
                RETURN n.id AS id ORDER BY n.id LIMIT 1
                """.trimIndent(),
                mapOf(
                    "issueId" to issueId, "projectId" to ctx.projectId, "at" to item.createdAt,
                    "taken" to ids.values.toList(), "endId" to endId, "nativeId" to item.provenanceNativeId,
                    "typeId" to typeId
                )
            ).firstOrNull()?.get("id") as String? ?: throw IllegalStateException("Created $label not found")
            store.query(
                "MATCH (n:$label {id: ${'$'}id}) SET n.$CHANGE_KEY = ${'$'}key", mapOf("id" to id, "key" to key)
            )
            ids[key] = id
        }
        return created.map { (index, _, key) -> SyncIndexedId(index, ids.getValue(key)) }
    }

    /**
     * Loads a node by id and checks its type
     */
    private suspend inline fun <reified T : Node> node(id: String, typeName: String): T {
        return nodeRepository.findById(id).awaitSingleOrNull() as? T
            ?: throw IllegalArgumentException("$typeName $id not found")
    }

    /**
     * Validates a templated field value against the field's schema in [template], returns its stored form
     */
    private fun fieldValue(template: IssueTemplate, name: String, value: Any?): String {
        val schema = template.templateFieldSpecifications[name]
            ?: throw IllegalArgumentException("Unknown templated field $name of IssueTemplate ${template.rawId}")
        val node = json(value) ?: JsonNodeFactory.instance.nullNode()
        val errors = templatedNodeService.validator.validate(
            templatedNodeService.objectMapper.readValue(schema, Schema::class.java), node
        )
        require(errors.isEmpty()) { "Invalid value for templated field $name: ${errors.map { it.message }}" }
        return templatedNodeService.jsonNodeMapper.jsonNodeToDeterministicString(node)
    }

    /**
     * True if a stored templated field value is valid for [schema]
     */
    private fun isValidField(schema: String, value: String): Boolean = runCatching {
        templatedNodeService.validator.validate(
            templatedNodeService.objectMapper.readValue(schema, Schema::class.java),
            templatedNodeService.objectMapper.readTree(value)
        ).isEmpty()
    }.getOrDefault(false)

    /**
     * A JSON object input (field name -> value), empty if null
     */
    private fun jsonObject(value: Any?, name: String): Map<String, JsonNode> {
        val node = json(value) ?: return emptyMap()
        if (node.isNull) {
            return emptyMap()
        }
        require(node.isObject) { "'$name' must be a JSON object" }
        return node.properties().associate { it.key to it.value }
    }

    /**
     * Same node: identical instance or same id
     */
    private fun same(a: Node, b: Node): Boolean = a === b || (a.rawId != null && a.rawId == b.rawId)

    /**
     * [same] for nullable nodes (both null = same)
     */
    private fun sameNode(a: Node?, b: Node?): Boolean = if (a == null || b == null) a == null && b == null else same(a, b)

    /**
     * Adds a new timeline item to a related issue (the other end of a relation, like core's
     * createdTimelineItemOnRelatedIssue: no participants) and marks it IMPORTED
     */
    private suspend fun attachRelated(
        batch: Batch, target: Issue, item: TimelineItem, at: OffsetDateTime, actor: User, prov: Prov
    ) {
        item.createdBy().value = actor
        item.lastModifiedBy().value = actor
        item.issue().value = target
        target.timelineItems() += item
        target.lastUpdatedAt = maxOf(target.lastUpdatedAt, at)
        target.lastModifiedAt = maxOf(target.lastModifiedAt, at)
        markImported(item, batch.ctx, prov)
        if (target === batch.issue) {
            batch.newItems += item
        } else {
            batch.relatedNewItems += item
        }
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
        return template to defaultType(ctx, template)
    }

    /**
     * IssueType for new issues of [template]: templated field `default-type` of the IMSProject, then of the IMS, if it
     * belongs to [template], else the first type of [template] by name
     */
    private suspend fun defaultType(ctx: ProjectContext, template: IssueTemplate): IssueType {
        val typeId = nodeIdField(ctx.project.templatedFields, "default-type")
            ?: nodeIdField(ctx.ims.templatedFields, "default-type")
        return typeId?.let { issueTypeRepository.findById(it).awaitSingleOrNull() }
            ?.takeIf { type -> template.issueTypes().any { same(it, type) } }
            ?: template.issueTypes().minByOrNull { it.name }
            ?: throw IllegalStateException("IssueTemplate ${template.name} has no IssueType")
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
        /** Insertion ordinals per batch (see markInsertionOrder) */
        private const val ORDINALS = 100000L

        /** Cypher-only property of Assignments / IssueRelations: idempotency key of assignmentAdded / relationAdded */
        const val CHANGE_KEY = "syncChangeKey"

        /** Allowed clock skew of timestamps written by sync services, see [clampFuture] */
        val MAX_FUTURE: java.time.Duration = java.time.Duration.ofMinutes(5)
    }
}
