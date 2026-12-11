package gropius.apisync.service

import gropius.apisync.dto.*
import gropius.model.sync.*
import gropius.apisync.store.SyncStore
import gropius.model.architecture.IMSProject
import gropius.model.sync.SyncGraph
import gropius.model.sync.SyncProvenance
import org.springframework.stereotype.Service
import tools.jackson.databind.ObjectMapper
import java.time.OffsetDateTime

/**
 * Outgoing side of api-sync: change feed and issue snapshots, implemented with Cypher.
 *
 * Change feed: the sequence of an issue is `max(issue.syncSequence, max(timelineItem.syncSequence))`; it is bumped by
 * every save of the issue or one of its timeline items in any app (see core `SyncSequenceCallback`). Feed of an
 * IMSProject = issues on its Trackables (the primary one and the sync scope Trackables, cohort sync), issues linked to
 * it, issues whose RemovedFromTrackableEvent removed them from one of these Trackables, and tombstones of deleted
 * issues that were on one of them or linked to the IMSProject.
 *
 * @param store used for Cypher
 * @param access used for scope checks
 */
@Service
class SyncSnapshotService(
    private val store: SyncStore,
    private val access: SyncAccessService,
    private val objectMapper: ObjectMapper
) {

    /**
     * Current change sequence of an issue
     *
     * @param issueId the issue
     * @return the sequence or null if the issue does not exist
     */
    suspend fun issueSequence(issueId: String): Long? {
        return store.query(
            "MATCH (i:Issue {id: ${'$'}id}) RETURN $SEQUENCE AS seq", mapOf("id" to issueId)
        ).firstOrNull()?.get("seq") as Long?
    }

    /**
     * Issues of the project changed after [afterSequence], ascending. A page never splits issues with the same sequence
     * (changed in the same transaction), so it may contain more than [limit] items.
     */
    suspend fun changes(projectId: String, afterSequence: Long, requestedLimit: Int): SyncChangesPage {
        access.project(projectId)
        require(requestedLimit > 0) { "limit must be positive" }
        val limit = requestedLimit.coerceAtMost(MAX_CHANGES_LIMIT)
        val rows = feed(projectId, afterSequence, null, limit + 1)
        var items = rows.take(limit)
        val hasMore = rows.size > limit
        if (hasMore && rows[limit].sequence == rows[limit - 1].sequence) {
            val boundary = rows[limit - 1].sequence
            items = rows.filter { it.sequence < boundary } + feed(projectId, boundary - 1, boundary, Int.MAX_VALUE)
        }
        val more = hasMore && (items.size < rows.size || feed(projectId, items.last().sequence, null, 1).isNotEmpty())
        return SyncChangesPage(items, items.lastOrNull()?.sequence ?: afterSequence, more)
    }

    /**
     * Runs the feed query
     *
     * @param after exclusive lower bound
     * @param upTo inclusive upper bound or null
     * @param limit max rows
     */
    private suspend fun feed(projectId: String, after: Long, upTo: Long?, limit: Int): List<SyncChangedIssue> {
        return store.query(
            """
            CALL {
                MATCH (p:IMSProject {id: ${'$'}projectId})
                WITH p, [(p)-[:SYNCS_TO|${IMSProject.SYNC_SCOPE}]-(t:Trackable) | t] AS ts
                WHERE size(ts) > 0
                CALL {
                    WITH ts, p
                    MATCH (i:Issue) WHERE i.syncSequence > ${'$'}after
                      AND (any(t IN ts WHERE (t)-[:ISSUE]->(i))
                        OR EXISTS { (i)<-[:${SyncGraph.LINK_NODE}]-(:${SyncGraph.LINK} {projectId: p.id}) })
                    RETURN i
                    UNION
                    WITH ts, p
                    MATCH (x:TimelineItem) WHERE x.syncSequence > ${'$'}after
                    MATCH (i:Issue)-[:TIMELINE]->(x)
                    WHERE any(t IN ts WHERE (t)-[:ISSUE]->(i))
                      OR (x:RemovedFromTrackableEvent AND any(t IN ts WHERE (x)-[:REMOVED_FROM]->(t)))
                      OR EXISTS { (i)<-[:${SyncGraph.LINK_NODE}]-(:${SyncGraph.LINK} {projectId: p.id}) }
                    RETURN i
                }
                WITH DISTINCT i
                WITH i, $SEQUENCE AS seq
                RETURN i.id AS id, seq, false AS deleted
                UNION
                MATCH (p:IMSProject {id: ${'$'}projectId})
                WITH p, [(p)-[:SYNCS_TO|${IMSProject.SYNC_SCOPE}]-(t:Trackable) | t.id] AS tids
                WHERE size(tids) > 0
                MATCH (ts:${SyncGraph.TOMBSTONE}) WHERE ts.syncSequence > ${'$'}after
                  AND (any(tid IN tids WHERE tid IN ts.trackableIds) OR p.id IN ts.projectIds)
                RETURN ts.nodeId AS id, ts.syncSequence AS seq, true AS deleted
            }
            WITH id, seq, deleted WHERE seq > ${'$'}after AND (${'$'}upTo IS NULL OR seq <= ${'$'}upTo)
            RETURN id, seq, deleted ORDER BY seq, id LIMIT ${'$'}limit
            """.trimIndent(),
            mapOf("projectId" to projectId, "after" to after, "upTo" to upTo, "limit" to limit.toLong())
        ).map { SyncChangedIssue(it["id"] as String, it["seq"] as Long, it["deleted"] as Boolean) }
    }

    /**
     * Full state of an issue for outgoing diffing, null if it does not exist
     */
    suspend fun snapshot(issueId: String): SyncIssueSnapshot? {
        val instanceId = store.instanceId()
        val core = store.query(
            """
            MATCH (i:Issue {id: ${'$'}id})
            OPTIONAL MATCH (i)-[:CREATED_BY]->(a:User)
            OPTIONAL MATCH (i)-[:STATE]->(s:IssueState)
            OPTIONAL MATCH (i)-[:BODY]->(b:Body)
            OPTIONAL MATCH (b)-[:BODY_LAST_EDITED_BY]->(be:User)
            OPTIONAL MATCH (i)-[:TYPE]->(ty:IssueType)
            OPTIONAL MATCH (i)-[:PRIORITY]->(pr:IssuePriority)
            OPTIONAL MATCH (tpl:IssueTemplate)-[:USED_IN]->(i)
            RETURN i {.*} AS issue, ${actor("a")} AS author, s.isOpen AS isOpen, b {.*} AS body,
                   s.id AS stateId, ty.id AS typeId, pr.id AS priorityId, tpl {.*} AS template,
                   ${actor("be")} AS bodyEditor,
                   [(t:Trackable)-[:ISSUE]->(i) | t.id] AS trackableIds,
                   [(i)-[:${gropius.model.issue.Issue.PUBLISHED_TO}]->(p:IMSProject) | p.id] AS publishedTo,
                   $SEQUENCE AS seq
            """.trimIndent(), mapOf("id" to issueId)
        ).firstOrNull() ?: return null

        val issue = map(core["issue"])
        val issueProvenance = provenance(issue, "provenance")
        val author = toActor(core["author"])
        val createdAt = date(issue["createdAt"])

        val lastTitle = lastEvent(issueId, "TitleChangedEvent")
        val lastState = lastEvent(issueId, "StateChangedEvent")
        val body = map(core["body"])

        val labels = store.query(
            """
            MATCH (i:Issue {id: ${'$'}id})-[:LABEL]->(l:Label)
            OPTIONAL MATCH (i)-[:TIMELINE]->(ae:AddedLabelEvent)-[:ADDED_LABEL]->(l)
            WITH l, ae ORDER BY ${SyncTimelineOrder.cypherOrderDesc("ae")}
            WITH l, collect(ae)[0] AS ae
            RETURN l {.*} AS label, ae {.*} AS event ORDER BY l.name
            """.trimIndent(), mapOf("id" to issueId)
        ).map {
            val label = map(it["label"])
            val event = it["event"]?.let { e -> map(e) }
            SyncLabelState(
                name = label["name"] as String,
                color = (label["color"] as String?)?.removePrefix("#"),
                description = (label["description"] as String?)?.takeIf { d -> d.isNotEmpty() },
                addedAt = event?.let { e -> date(e["createdAt"]) } ?: createdAt,
                provenance = event?.let { e -> provenance(e, "provenance") } ?: issueProvenance
            )
        }

        val assignees = store.query(
            """
            MATCH (i:Issue {id: ${'$'}id})-[:ASSIGNMENT]->(a:Assignment)-[:USER]->(u:User)
            RETURN a {.*} AS a, ${actor("u")} AS actor ORDER BY a.createdAt, a.id
            """.trimIndent(), mapOf("id" to issueId)
        ).map {
            val assignment = map(it["a"])
            SyncAssigneeState(toActor(it["actor"]), date(assignment["createdAt"]), provenance(assignment, "provenance"))
        }

        val comments = store.query(
            """
            MATCH (i:Issue {id: ${'$'}id})-[:TIMELINE]->(c:IssueComment)
            OPTIONAL MATCH (c)-[:CREATED_BY]->(u:User)
            RETURN c {.*} AS c, ${actor("u")} AS author ORDER BY c.createdAt, c.id
            """.trimIndent(), mapOf("id" to issueId)
        ).map {
            val comment = map(it["c"])
            val deleted = comment["isCommentDeleted"] as Boolean? ?: false
            val id = comment["id"] as String
            SyncComment(
                id = id,
                origin = comment["origin"] as String? ?: "gropius:$instanceId:comment:$id",
                body = if (deleted) "" else comment["body"] as String? ?: "",
                author = toActor(it["author"]),
                createdAt = date(comment["createdAt"]),
                bodyEditedAt = date(comment["bodyLastEditedAt"] ?: comment["createdAt"]),
                provenance = provenance(comment, "provenance"),
                bodyProvenance = provenance(comment, "bodyProvenance"),
                deleted = deleted
            )
        }

        val cohort = cohortParts(issueId, core, issue, issueProvenance, author, createdAt, instanceId)

        @Suppress("UNCHECKED_CAST")
        return SyncIssueSnapshot(
            id = issueId,
            origin = issue["origin"] as String? ?: "gropius:$instanceId:issue:$issueId",
            originAliases = issue["originAliases"] as List<String>? ?: emptyList(),
            provenance = issueProvenance,
            author = author,
            createdAt = createdAt,
            title = SyncFieldStateString(
                value = issue["title"] as String,
                changedAt = lastTitle?.let { date(it.first["createdAt"]) } ?: createdAt,
                provenance = lastTitle?.let { provenance(it.first, "provenance") } ?: issueProvenance,
                actor = lastTitle?.second ?: author
            ),
            body = SyncFieldStateString(
                value = issue["bodyBody"] as String? ?: "",
                changedAt = date(body["bodyLastEditedAt"] ?: issue["createdAt"]),
                provenance = provenance(body, "bodyProvenance"),
                actor = core["bodyEditor"]?.let { toActor(it) } ?: author
            ),
            open = SyncFieldStateBoolean(
                value = core["isOpen"] as Boolean? ?: true,
                changedAt = lastState?.let { date(it.first["createdAt"]) } ?: createdAt,
                provenance = lastState?.let { provenance(it.first, "provenance") } ?: issueProvenance,
                actor = lastState?.second ?: author
            ),
            labels = labels,
            assignees = assignees,
            comments = comments,
            publishedTo = core["publishedTo"] as List<String>,
            trackableIds = core["trackableIds"] as List<String>,
            sequence = core["seq"] as Long,
            deleted = false,
            template = cohort.template,
            type = cohort.type,
            state = cohort.state,
            priority = cohort.priority,
            templatedFields = cohort.templatedFields,
            trackables = cohort.trackables,
            assignments = cohort.assignments,
            relations = cohort.relations
        )
    }

    /**
     * The cohort sync parts of a snapshot (always filled)
     */
    private class CohortParts(
        val template: SyncFieldStateString,
        val type: SyncFieldStateString,
        val state: SyncFieldStateIssueState,
        val priority: SyncFieldStateNullableString,
        val templatedFields: List<SyncFieldStateTemplatedField>,
        val trackables: List<SyncTrackableState>,
        val assignments: List<SyncAssignmentState>,
        val relations: List<SyncRelationState>
    )

    /**
     * Template, type, exact state, priority, templated fields, trackables, typed assignments and outgoing relations
     * with the provenance of their last change (issue creation if never changed)
     */
    private suspend fun cohortParts(
        issueId: String, core: Map<String, Any?>, issue: Map<String, Any?>, issueProvenance: SyncProvenance,
        author: SyncGropiusActor, createdAt: OffsetDateTime, instanceId: String
    ): CohortParts {
        /** changedAt, provenance, actor of the latest event or of the issue's creation */
        fun change(event: Pair<Map<String, Any?>, SyncGropiusActor?>?) = Triple(
            event?.let { date(it.first["createdAt"]) } ?: createdAt,
            event?.let { provenance(it.first, "provenance") } ?: issueProvenance,
            if (event != null) event.second else author
        )

        val template = map(core["template"])
        val (templateAt, templateProv, templateActor) = change(lastEvent(issueId, "TemplateChangedEvent"))
        val (typeAt, typeProv, typeActor) = change(lastEvent(issueId, "TypeChangedEvent"))
        val (stateAt, stateProv, stateActor) = change(lastEvent(issueId, "StateChangedEvent"))
        val (priorityAt, priorityProv, priorityActor) = change(lastEvent(issueId, "PriorityChangedEvent"))

        val fieldEvents = store.query(
            """
            MATCH (:Issue {id: ${'$'}id})-[:TIMELINE]->(e:TemplatedFieldChangedEvent)
            OPTIONAL MATCH (e)-[:CREATED_BY]->(u:User)
            WITH e, u ORDER BY ${SyncTimelineOrder.cypherOrderDesc("e")}
            WITH e.fieldName AS name, collect({e: e {.*}, actor: ${actor("u")}})[0] AS latest
            RETURN name, latest.e AS e, latest.actor AS actor
            """.trimIndent(), mapOf("id" to issueId)
        ).associate { it["name"] as String to (map(it["e"]) to it["actor"]?.let { a -> toActor(a) }) }
        val fieldNames = template.keys.filter { it.startsWith(SPEC_PREFIX) }.map { it.removePrefix(SPEC_PREFIX) }.sorted()
        val templatedFields = fieldNames.map { name ->
            val raw = issue["${SyncStore.TEMPLATED_FIELDS_PREFIX}$name"] as String?
            val value = raw?.let { runCatching { objectMapper.readTree(it) }.getOrNull() }?.takeIf { !it.isNull }
            val (at, prov, by) = change(fieldEvents[name])
            SyncFieldStateTemplatedField(SyncTemplatedFieldValue(name, value), at, prov, by)
        }

        val trackables = store.query(
            """
            MATCH (t:Trackable)-[:ISSUE]->(i:Issue {id: ${'$'}id})
            OPTIONAL MATCH (i)-[:TIMELINE]->(e)-[:ADDED_TO|REMOVED_FROM]->(t)
            WHERE e:AddedToTrackableEvent OR e:RemovedFromTrackableEvent
            WITH t, e ORDER BY ${SyncTimelineOrder.cypherOrderDesc("e")}
            WITH t, collect(e {.*, added: e:AddedToTrackableEvent}) AS events
            RETURN t.id AS id, events ORDER BY t.id
            """.trimIndent(), mapOf("id" to issueId)
        ).map {
            // the add which made the issue join: the earliest add after the last removal
            @Suppress("UNCHECKED_CAST")
            val events = (it["events"] as List<Any?>).map { e -> map(e) }
            val event = events.takeWhile { e -> e["added"] == true }.lastOrNull()
            SyncTrackableState(
                it["id"] as String,
                event?.let { e -> date(e["createdAt"]) } ?: createdAt,
                event?.let { e -> provenance(e, "provenance") } ?: issueProvenance
            )
        }

        val assignments = store.query(
            """
            MATCH (i:Issue {id: ${'$'}id})-[:ASSIGNMENT]->(a:Assignment)-[:USER]->(u:User)
            OPTIONAL MATCH (a)-[:TYPE]->(at:AssignmentType)
            OPTIONAL MATCH (i)-[:TIMELINE]->(e:AssignmentTypeChangedEvent)-[:ASSIGNMENT]->(a)
            WITH a, u, at, e ORDER BY ${SyncTimelineOrder.cypherOrderDesc("e")}
            WITH a, u, at, collect(e {.*})[0] AS e
            RETURN a {.*} AS a, ${actor("u")} AS actor, at.id AS typeId, e ORDER BY a.createdAt, a.id
            """.trimIndent(), mapOf("id" to issueId)
        ).map {
            val assignment = map(it["a"])
            val event = it["e"]?.let { e -> map(e) }
            SyncAssignmentState(
                id = assignment["id"] as String,
                actor = toActor(it["actor"]),
                typeId = it["typeId"] as String?,
                assignedAt = date(assignment["createdAt"]),
                provenance = provenance(assignment, "provenance"),
                typeChangedAt = event?.let { e -> date(e["createdAt"]) },
                typeProvenance = event?.let { e -> provenance(e, "provenance") }
            )
        }

        val relations = store.query(
            """
            MATCH (i:Issue {id: ${'$'}id})-[:OUTGOING_RELATION]->(r:IssueRelation)-[:RELATED_ISSUE]->(target:Issue)
            OPTIONAL MATCH (r)-[:TYPE]->(rt:IssueRelationType)
            OPTIONAL MATCH (i)-[:TIMELINE]->(e:OutgoingRelationTypeChangedEvent)-[:ISSUE_RELATION]->(r)
            WITH r, target, rt, e ORDER BY ${SyncTimelineOrder.cypherOrderDesc("e")}
            WITH r, target, rt, collect(e {.*})[0] AS e
            RETURN r {.*} AS r, target.id AS targetId, target.origin AS targetOrigin, rt.id AS typeId, e
            ORDER BY r.createdAt, r.id
            """.trimIndent(), mapOf("id" to issueId)
        ).map {
            val relation = map(it["r"])
            val event = it["e"]?.let { e -> map(e) }
            val targetId = it["targetId"] as String
            SyncRelationState(
                id = relation["id"] as String,
                targetIssueId = targetId,
                targetOrigin = it["targetOrigin"] as String? ?: "gropius:$instanceId:issue:$targetId",
                typeId = it["typeId"] as String?,
                createdAt = date(relation["createdAt"]),
                provenance = provenance(relation, "provenance"),
                typeChangedAt = event?.let { e -> date(e["createdAt"]) },
                typeProvenance = event?.let { e -> provenance(e, "provenance") }
            )
        }

        return CohortParts(
            template = SyncFieldStateString(template["id"] as String, templateAt, templateProv, templateActor),
            type = SyncFieldStateString(core["typeId"] as String, typeAt, typeProv, typeActor),
            state = SyncFieldStateIssueState(
                SyncIssueStateRef(core["stateId"] as String, core["isOpen"] as Boolean? ?: true), stateAt, stateProv,
                stateActor
            ),
            priority = SyncFieldStateNullableString(core["priorityId"] as String?, priorityAt, priorityProv, priorityActor),
            templatedFields = templatedFields,
            trackables = trackables,
            assignments = assignments,
            relations = relations
        )
    }

    /**
     * Latest event (by timeline order) of a type with its actor
     */
    private suspend fun lastEvent(issueId: String, label: String): Pair<Map<String, Any?>, SyncGropiusActor?>? {
        return store.query(
            """
            MATCH (:Issue {id: ${'$'}id})-[:TIMELINE]->(e:$label)
            OPTIONAL MATCH (e)-[:CREATED_BY]->(u:User)
            RETURN e {.*} AS e, ${actor("u")} AS actor
            ORDER BY ${SyncTimelineOrder.cypherOrderDesc("e")} LIMIT 1
            """.trimIndent(), mapOf("id" to issueId)
        ).firstOrNull()?.let { map(it["e"]) to it["actor"]?.let { a -> toActor(a) } }
    }

    /**
     * Provenance from stored properties with the given prefix (`provenance` or `bodyProvenance`)
     */
    private fun provenance(props: Map<String, Any?>, prefix: String): SyncProvenance {
        return SyncProvenance.fromStored(
            props["${prefix}Kind"] as String?,
            props["${prefix}ProjectId"] as String?,
            props["${prefix}NativeId"] as String?,
            (props["${prefix}Hops"] as Long?)?.toInt()
        )
    }

    /**
     * Maps an actor map (see [actor]) to a [SyncGropiusActor]
     */
    private fun toActor(value: Any?): SyncGropiusActor {
        val actor = value?.let { map(it) } ?: return SyncGropiusActor(
            SyncActorKind.UNKNOWN, null, null, null, null, null, false
        )
        val isIms = actor["ims"] as Boolean? ?: false
        val isGropius = actor["gropius"] as Boolean? ?: false
        return SyncGropiusActor(
            kind = when {
                isIms -> SyncActorKind.IMS_USER
                isGropius -> SyncActorKind.GROPIUS_USER
                else -> SyncActorKind.UNKNOWN
            },
            id = actor["id"] as String?,
            username = actor["username"] as String?,
            displayName = actor["displayName"] as String?,
            imsId = actor["imsId"] as String?,
            nativeUserId = (actor["nativeId"] as String?)?.takeIf { it != SyncUserService.GHOST_ID },
            isBot = actor["isBot"] as Boolean? ?: false,
            imsName = actor["imsName"] as String?
        )
    }

    /**
     * Casts to a map
     */
    @Suppress("UNCHECKED_CAST")
    private fun map(value: Any?): Map<String, Any?> = value as Map<String, Any?>? ?: emptyMap()

    /**
     * Converts to [OffsetDateTime]
     */
    private fun date(value: Any?): OffsetDateTime =
        SyncStore.toOffsetDateTime(value) ?: throw IllegalStateException("Missing date")

    companion object {
        /** Maximum page size of [changes]; larger requested limits are capped */
        const val MAX_CHANGES_LIMIT = 1000

        /** Property prefix of the templated field specifications of a template node */
        private const val SPEC_PREFIX = "templateFieldSpecifications."

        /** Cypher expression: change sequence of issue `i` */
        const val SEQUENCE =
            "reduce(m = coalesce(i.syncSequence, 0), s IN [(i)-[:TIMELINE]->(x) | x.syncSequence] | CASE WHEN s > m THEN s ELSE m END)"

        /**
         * Cypher expression projecting user variable [v] to an actor map
         */
        fun actor(v: String) = """CASE WHEN $v IS NULL THEN null ELSE {id: $v.id, username: $v.username,
            displayName: $v.displayName, ims: $v:IMSUser, gropius: $v:GropiusUser,
            imsId: head([(im:IMS)-[:USER]->($v) | im.id]), imsName: head([(im:IMS)-[:USER]->($v) | im.name]),
            nativeId: $v.syncNativeId, isBot: $v.syncIsBot} END"""
    }
}
