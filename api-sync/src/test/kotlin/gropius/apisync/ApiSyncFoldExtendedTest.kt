package gropius.apisync

import gropius.dto.input.issue.ChangeIssuePriorityInput
import gropius.dto.input.issue.ChangeIssueTypeInput
import gropius.model.architecture.Component
import gropius.model.architecture.ComponentVersion
import gropius.model.architecture.IMS
import gropius.model.architecture.IMSProject
import gropius.model.architecture.Project
import gropius.model.issue.Issue
import gropius.model.issue.timeline.*
import gropius.model.template.*
import gropius.model.template.style.ShapeType
import gropius.repository.issue.IssueRepository
import gropius.service.issue.IssueService
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.neo4j.core.ReactiveNeo4jClient
import tools.jackson.databind.JsonNode
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.*
import kotlin.test.*

/**
 * Cohort sync, fold scope (design §3.1, WP1a): template, type, exact state, priority, templated fields, trackables,
 * typed assignments and relations as IMPORTED timeline items, folded last-writer-wins (LOCAL wins ties), validated,
 * idempotent by key, and reported in the snapshot with per-field provenance.
 */
class ApiSyncFoldExtendedTest : ApiSyncTestBase() {

    @Autowired
    lateinit var issueService: IssueService

    @Autowired
    lateinit var issueRepository: IssueRepository

    @Autowired
    lateinit var neo4jClient: ReactiveNeo4jClient

    private val host = "h" + UUID.randomUUID().toString().take(8) + ".example.org"

    private val t0 = OffsetDateTime.of(2021, 3, 1, 10, 0, 0, 0, ZoneOffset.UTC)

    private fun at(hours: Long) = t0.plusHours(hours).toString()

    private fun change(type: String, at: String, actor: String?, vararg fields: Pair<String, Any?>): Map<String, Any?> =
        mapOf("type" to type, "at" to at, "actorImsUserId" to actor, "nativeId" to "ev-$type-$at") + fields

    /** Vocabulary of the cohort tests: two templates, ids by name */
    class Vocabulary(val ids: Map<String, String>) {
        operator fun get(name: String): String = ids.getValue(name)
    }

    /**
     * Template "A" (types Bug / Feature / Task, states Open / In progress / Closed, priorities High / Low, assignment
     * types Reviewer / Developer, relation types depends on / duplicates, field Effort S|M|L) and template "B" (type
     * Story and Task, states Todo / Done, assignment type Developer, relation type depends on, field Size), plus an
     * abstract template "Abstract"
     */
    private fun vocabulary(): Vocabulary = runBlocking {
        val suffix = UUID.randomUUID().toString().take(6)
        val effort = """{"nullable":true,"enum":["S","M","L"]}"""
        val a = IssueTemplate("A $suffix", "", mutableMapOf("Effort" to effort), false, false)
        val b = IssueTemplate("B $suffix", "", mutableMapOf("Size" to """{"nullable":true,"type":"string"}"""), false, false)
        val abstract = IssueTemplate("Abstract $suffix", "", mutableMapOf(), false, true)
        val task = IssueType("Task", "", "M0 0")
        a.issueTypes() += listOf(IssueType("Bug", "", "M0 0"), IssueType("Feature", "", "M0 0"), task)
        b.issueTypes() += listOf(IssueType("Story", "", "M0 0"), task)
        abstract.issueTypes() += IssueType("Abstract type", "", "M0 0")
        a.issueStates() += listOf(IssueState("Open", "", true), IssueState("In progress", "", true), IssueState("Closed", "", false))
        b.issueStates() += listOf(IssueState("Todo", "", true), IssueState("Done", "", false))
        abstract.issueStates() += listOf(IssueState("x open", "", true), IssueState("x closed", "", false))
        a.issuePriorities() += listOf(IssuePriority("High", "", 2.0, ""), IssuePriority("Low", "", 1.0, ""))
        val developer = AssignmentType("Developer", "")
        a.assignmentTypes() += listOf(AssignmentType("Reviewer", ""), developer)
        b.assignmentTypes() += developer
        val dependsOn = IssueRelationType("depends on", "", "blocks")
        a.relationTypes() += listOf(dependsOn, IssueRelationType("duplicates", "", "duplicated by"))
        b.relationTypes() += dependsOn
        val ids = mutableMapOf<String, String>()
        // shared types are saved once: save all templates in one batch
        for (saved in nodeRepository.saveAll(listOf(a, b, abstract)).collectList().awaitSingle()) {
            if (saved is IssueTemplate) {
                ids[saved.name.substringBefore(" ")] = saved.rawId!!
            }
        }
        for (key in listOf("A", "B", "Abstract")) {
            val template = nodeRepository.findById(ids.getValue(key)).awaitSingle() as IssueTemplate
            template.issueTypes().forEach { ids["$key/type/${it.name}"] = it.rawId!! }
            template.issueStates().forEach { ids["$key/state/${it.name}"] = it.rawId!! }
            template.issuePriorities().forEach { ids["$key/priority/${it.name}"] = it.rawId!! }
            template.assignmentTypes().forEach { ids["$key/assignment/${it.name}"] = it.rawId!! }
            template.relationTypes().forEach { ids["$key/relation/${it.name}"] = it.rawId!! }
        }
        Vocabulary(ids)
    }

    /** Fixture whose IMS creates issues with template [templateId] */
    private fun fixture(templateId: String): Fixture {
        val fixture = createFixture()
        runBlocking {
            neo4jClient.query("MATCH (i:IMS {id: \$id}) SET i.`templatedFields.default-template` = \$tpl")
                .bind(fixture.imsId).to("id").bind("\"$templateId\"").to("tpl").run().awaitSingle()
        }
        return fixture
    }

    /** A Project added to the sync scope of the IMSProject (core relation SYNC_SCOPE, created directly) */
    private fun scopeProject(fixture: Fixture, inScope: Boolean = true): String = runBlocking {
        val project = nodeRepository.save(Project("Scope ${UUID.randomUUID().toString().take(6)}", "", null))
            .awaitSingle() as Project
        if (inScope) {
            neo4jClient.query("MATCH (p:IMSProject {id: \$p}), (t:Trackable {id: \$t}) MERGE (p)-[:SYNC_SCOPE]->(t)")
                .bind(fixture.imsProjectId).to("p").bind(project.rawId!!).to("t").run().awaitSingle()
        }
        project.rawId!!
    }

    /** A second IMSProject on the IMS of [fixture] (another Project) */
    private fun siblingProject(fixture: Fixture): String = runBlocking {
        val ims = nodeRepository.findById(fixture.imsId).awaitSingle() as IMS
        val projectTemplate = ims.template().value.imsProjectTemplate().value
        val fields = projectTemplate.templateFieldSpecifications.keys.associateWith { "null" }.toMutableMap()
        fields["project"] = "\"owner/sibling-${UUID.randomUUID().toString().take(6)}\""
        val project = nodeRepository.save(Project("Sibling", "", null)).awaitSingle() as Project
        val imsProject = IMSProject("Sibling", "", fields)
        imsProject.template().value = projectTemplate
        imsProject.trackable().value = project
        imsProject.ims().value = ims
        (nodeRepository.save(imsProject).awaitSingle() as IMSProject).rawId!!
    }

    private fun importRaw(projectId: String, nativeId: String, author: String, extra: Map<String, Any?> = emptyMap(),
                          changes: List<Map<String, Any?>> = emptyList()): JsonNode = graphqlRaw(
        """
        mutation(${'$'}projectId: String!, ${'$'}input: SyncImportIssueInput!) {
          syncImportIssue(projectId: ${'$'}projectId, input: ${'$'}input) {
            issueId existed createdComments { index id } createdAssignments { index id } createdRelations { index id }
          }
        }
        """.trimIndent(),
        mapOf(
            "projectId" to projectId,
            "input" to mapOf(
                "nativeId" to nativeId, "origin" to "testims:$host:issue:$nativeId", "decision" to "NEW_ORIGINAL",
                "createdAt" to at(0), "authorImsUserId" to author, "title" to "Issue $nativeId", "body" to "",
                "open" to true, "changes" to changes
            ) + extra
        )
    )

    private fun import(projectId: String, nativeId: String, author: String, extra: Map<String, Any?> = emptyMap(),
                       changes: List<Map<String, Any?>> = emptyList()): JsonNode {
        val result = importRaw(projectId, nativeId, author, extra, changes)
        assertTrue(result.path("errors").isMissingNode || result.path("errors").isEmpty, result.toString())
        return result.path("data").path("syncImportIssue")
    }

    private fun applyRaw(issueId: String, projectId: String, changes: List<Map<String, Any?>>): JsonNode = graphqlRaw(
        """
        mutation(${'$'}issueId: String!, ${'$'}projectId: String!, ${'$'}changes: [SyncIncomingChangeInput!]!) {
          syncApplyChanges(issueId: ${'$'}issueId, projectId: ${'$'}projectId, changes: ${'$'}changes) {
            sequence createdComments { index id } createdAssignments { index id } createdRelations { index id }
          }
        }
        """.trimIndent(), mapOf("issueId" to issueId, "projectId" to projectId, "changes" to changes)
    )

    private fun apply(issueId: String, projectId: String, vararg changes: Map<String, Any?>): JsonNode {
        val result = applyRaw(issueId, projectId, changes.toList())
        assertTrue(result.path("errors").isMissingNode || result.path("errors").isEmpty, result.toString())
        return result.path("data").path("syncApplyChanges")
    }

    private fun assertRejected(issueId: String, projectId: String, vararg changes: Map<String, Any?>, message: String) {
        val result = applyRaw(issueId, projectId, changes.toList())
        assertHasErrors(result)
        assertTrue(result.path("errors").toString().contains(message), result.path("errors").toString())
    }

    private fun snapshot(issueId: String): JsonNode = graphql(
        "query(${'$'}id: String!) { syncIssueSnapshot(issueId: ${'$'}id) { $SNAPSHOT } }", mapOf("id" to issueId)
    ).path("syncIssueSnapshot")

    private fun <T> issue(issueId: String, block: suspend (Issue) -> T): T =
        inTransaction { block(issueRepository.findById(issueId).awaitSingle()) }

    private fun JsonNode.instant(): java.time.Instant = OffsetDateTime.parse(asString()).toInstant()

    private fun JsonNode.list(): List<JsonNode> = (0 until size()).map { get(it) }

    private fun assertImported(state: JsonNode, projectId: String, hour: Long? = null) {
        assertEquals("IMPORTED", state.path("provenance").path("kind").asString(), state.toString())
        assertEquals(projectId, state.path("provenance").path("projectId").asString())
        if (hour != null) {
            assertEquals(t0.plusHours(hour).toInstant(), state.path("changedAt").instant())
        }
    }

    /** Moves the LOCAL events of [label] of the issue to [time] */
    private fun moveLocal(issueId: String, label: String, time: String) = runBlocking {
        neo4jClient.query(
            "MATCH (:Issue {id: \$id})-[:TIMELINE]->(e:$label) WHERE e.provenanceKind IS NULL " +
                    "SET e.createdAt = datetime(\$t), e.lastModifiedAt = datetime(\$t)"
        ).bind(issueId).to("id").bind(time).to("t").run().awaitSingle()
    }

    /** True if every timeline item of the issue is IMPORTED from [projectId] */
    private fun allImported(issueId: String, projectId: String): Boolean = runBlocking {
        neo4jClient.query(
            "MATCH (:Issue {id: \$id})-[:TIMELINE]->(x) " +
                    "RETURN count(x) AS all, count(CASE WHEN x.provenanceKind = 'IMPORTED' AND x.provenanceProjectId = \$p " +
                    "AND EXISTS { (x)-[:IMPORTED_FROM]->(:IMSProject {id: \$p}) } THEN 1 END) AS imported"
        ).bind(issueId).to("id").bind(projectId).to("p").fetch().one().awaitSingle()
            .let { it["all"] == it["imported"] && (it["all"] as Long) > 0 }
    }

    @Test
    fun `type, exact state, priority and templated fields fold back-dated inserts and re-chain old values`() {
        val v = vocabulary()
        val fixture = fixture(v["A"])
        val alice = ensureUser(fixture, "1", "alice")
        val p = fixture.imsProjectId
        val issueId = import(p, "100", alice).path("issueId").asString()
        var snap = snapshot(issueId)
        assertEquals(v["A"], snap.path("template").path("value").asString())
        assertEquals(v["A/type/Bug"], snap.path("type").path("value").asString())
        assertEquals(v["A/state/Open"], snap.path("state").path("value").path("id").asString())
        assertTrue(snap.path("priority").path("value").isNull)
        assertEquals("Effort", snap.path("templatedFields")[0].path("value").path("name").asString())
        assertTrue(snap.path("templatedFields")[0].path("value").path("value").isNull)
        assertImported(snap.path("type"), p, 0)

        // type: later first, then back-dated
        apply(issueId, p, change("type", at(3), alice, "typeId" to v["A/type/Task"]))
        apply(issueId, p, change("type", at(1), alice, "typeId" to v["A/type/Feature"]))
        snap = snapshot(issueId)
        assertEquals(v["A/type/Task"], snap.path("type").path("value").asString())
        assertImported(snap.path("type"), p, 3)
        assertEquals("ev-type-${at(3)}", snap.path("type").path("provenance").path("nativeId").asString())
        assertEquals(
            listOf("Bug" to "Feature", "Feature" to "Task"),
            issue(issueId) { i -> i.timelineItems().filterIsInstance<TypeChangedEvent>().sortedBy { it.createdAt }
                .map { it.oldType().value.name to it.newType().value.name } })

        // exact state (and the open flag follows it)
        apply(issueId, p, change("issueState", at(2), alice, "stateId" to v["A/state/In progress"]))
        apply(issueId, p, change("issueState", at(1), alice, "stateId" to v["A/state/Closed"]))
        snap = snapshot(issueId)
        assertEquals(v["A/state/In progress"], snap.path("state").path("value").path("id").asString())
        assertTrue(snap.path("state").path("value").path("open").asBoolean())
        assertTrue(snap.path("open").path("value").asBoolean())
        assertImported(snap.path("state"), p, 2)
        assertEquals(
            listOf("Open" to "Closed", "Closed" to "In progress"),
            issue(issueId) { i -> i.timelineItems().filterIsInstance<StateChangedEvent>().sortedBy { it.createdAt }
                .map { it.oldState().value.name to it.newState().value.name } })
        apply(issueId, p, change("issueState", at(4), alice, "stateId" to v["A/state/Closed"]))
        assertFalse(snapshot(issueId).path("open").path("value").asBoolean())

        // priority: removed at 4, back-dated Low at 3
        apply(issueId, p, change("priority", at(2), alice, "priorityId" to v["A/priority/High"]))
        apply(issueId, p, change("priority", at(4), alice))
        apply(issueId, p, change("priority", at(3), alice, "priorityId" to v["A/priority/Low"]))
        snap = snapshot(issueId)
        assertTrue(snap.path("priority").path("value").isNull)
        assertImported(snap.path("priority"), p, 4)
        assertEquals(
            listOf(null to "High", "High" to "Low", "Low" to null),
            issue(issueId) { i -> i.timelineItems().filterIsInstance<PriorityChangedEvent>().sortedBy { it.createdAt }
                .map { it.oldPriority().value?.name to it.newPriority().value?.name } })

        // templated field: validated, LWW, re-chained
        apply(issueId, p, change("field", at(2), alice, "name" to "Effort", "value" to "M"))
        apply(issueId, p, change("field", at(1), alice, "name" to "Effort", "value" to "L"))
        snap = snapshot(issueId)
        val effort = snap.path("templatedFields")[0]
        assertEquals("M", effort.path("value").path("value").asString())
        assertImported(effort, p, 2)
        assertEquals(
            listOf("null" to "\"L\"", "\"L\"" to "\"M\""),
            issue(issueId) { i -> i.timelineItems().filterIsInstance<TemplatedFieldChangedEvent>().sortedBy { it.createdAt }
                .map { it.oldValue to it.newValue } })
        assertEquals("\"M\"", issue(issueId) { it.templatedFields["Effort"] })
        apply(issueId, p, change("field", at(5), alice, "name" to "Effort", "value" to null))
        assertTrue(snapshot(issueId).path("templatedFields")[0].path("value").path("value").isNull)

        // validation: ids of another template, unknown field, invalid value, wrong node type
        assertRejected(issueId, p, change("type", at(6), alice, "typeId" to v["B/type/Story"]), message = "not part of IssueTemplate")
        assertRejected(issueId, p, change("issueState", at(6), alice, "stateId" to v["B/state/Todo"]), message = "not part of IssueTemplate")
        assertRejected(issueId, p, change("field", at(6), alice, "name" to "Size", "value" to "x"), message = "Templated field Size")
        assertRejected(issueId, p, change("field", at(6), alice, "name" to "Effort", "value" to "XL"), message = "Invalid value")
        assertRejected(issueId, p, change("priority", at(6), alice, "priorityId" to v["A/type/Bug"]), message = "IssuePriority")
        assertTrue(allImported(issueId, p))
    }

    @Test
    fun `LOCAL changes win ties against imported type and priority changes`() {
        val v = vocabulary()
        val fixture = fixture(v["A"])
        val alice = ensureUser(fixture, "1", "alice")
        val p = fixture.imsProjectId
        val issueId = import(p, "150", alice).path("issueId").asString()
        inTransaction {
            issueService.changeIssueType(fixture.admin, ChangeIssueTypeInput(id(issueId), id(v["A/type/Feature"])))
            issueService.changeIssuePriority(fixture.admin, ChangeIssuePriorityInput(id(issueId), id(v["A/priority/High"])))
        }
        val tie = "2022-06-01T12:00:00Z"
        moveLocal(issueId, "TypeChangedEvent", tie)
        moveLocal(issueId, "PriorityChangedEvent", tie)
        apply(
            issueId, p, change("type", tie, alice, "typeId" to v["A/type/Task"]),
            change("priority", tie, alice, "priorityId" to v["A/priority/Low"])
        )
        var snap = snapshot(issueId)
        assertEquals(v["A/type/Feature"], snap.path("type").path("value").asString())
        assertEquals("LOCAL", snap.path("type").path("provenance").path("kind").asString())
        assertEquals(v["A/priority/High"], snap.path("priority").path("value").asString())
        assertEquals(
            listOf("Bug" to "Task", "Task" to "Feature"),
            issue(issueId) { i -> i.timelineItems().filterIsInstance<TypeChangedEvent>()
                .sortedWith(gropius.apisync.service.SyncTimelineOrder).map { it.oldType().value.name to it.newType().value.name } })
        apply(issueId, p, change("type", "2022-06-01T12:00:01Z", alice, "typeId" to v["A/type/Task"]))
        snap = snapshot(issueId)
        assertEquals(v["A/type/Task"], snap.path("type").path("value").asString())
        assertEquals("IMPORTED", snap.path("type").path("provenance").path("kind").asString())
    }

    @Test
    fun `template changes apply atomically, are never back-dated and supersede older changes of the old template`() {
        val v = vocabulary()
        val fixture = fixture(v["A"])
        val alice = ensureUser(fixture, "1", "alice")
        val bob = ensureUser(fixture, "2", "bob")
        val p = fixture.imsProjectId
        val issueId = import(
            p, "200", alice, changes = listOf(
                change("issueState", at(1), alice, "stateId" to v["A/state/In progress"]),
                change("priority", at(1), alice, "priorityId" to v["A/priority/High"]),
                change("field", at(1), alice, "name" to "Effort", "value" to "M"),
                change("assignmentAdded", at(1), alice, "key" to "a-1", "userId" to bob, "typeId" to v["A/assignment/Reviewer"]),
                change("assignmentAdded", at(1), alice, "key" to "a-2", "userId" to alice, "typeId" to v["A/assignment/Developer"])
            )
        ).path("issueId").asString()

        // to B, with an explicit type and field value; same-instant changes after it (input order) refer to the new template
        apply(
            issueId, p,
            change("template", at(10), alice, "templateId" to v["B"], "typeId" to v["B/type/Story"], "fields" to mapOf("Size" to "XL")),
            change("issueState", at(10), alice, "stateId" to v["B/state/Done"])
        )
        var snap = snapshot(issueId)
        assertEquals(v["B"], snap.path("template").path("value").asString())
        assertImported(snap.path("template"), p, 10)
        assertEquals(v["B/type/Story"], snap.path("type").path("value").asString())
        assertEquals(v["B/state/Done"], snap.path("state").path("value").path("id").asString())
        assertTrue(snap.path("priority").path("value").isNull)
        assertEquals(listOf("Size"), snap.path("templatedFields").list().map { it.path("value").path("name").asString() })
        assertEquals("XL", snap.path("templatedFields")[0].path("value").path("value").asString())
        val assignments = snap.path("assignments").list().associateBy { it.path("actor").path("id").asString() }
        assertTrue(assignments.getValue(bob).path("typeId").isNull, "Reviewer is not part of B")
        assertEquals("IMPORTED", assignments.getValue(bob).path("typeProvenance").path("kind").asString())
        assertEquals(v["B/assignment/Developer"], assignments.getValue(alice).path("typeId").asString())
        assertTrue(assignments.getValue(alice).path("typeChangedAt").isNull)
        val event = issue(issueId) { i ->
            i.timelineItems().filterIsInstance<TemplateChangedEvent>().single()
                .let { it.oldTemplate().value.rawId to it.newTemplate().value.rawId }
        }
        assertEquals(v["A"] to v["B"], event)
        val children = issue(issueId) { i ->
            i.timelineItems().filterIsInstance<TemplateChangedEvent>().single().childItems().map { it::class.simpleName!! }.sorted()
        }
        assertEquals(setOf("Size"), issue(issueId) { it.templatedFields.keys.toSet() })
        assertEquals(
            listOf("AssignmentTypeChangedEvent", "PriorityChangedEvent", "RemovedTemplatedFieldEvent", "StateChangedEvent",
                "TemplatedFieldChangedEvent", "TypeChangedEvent"), children
        )
        assertTrue(allImported(issueId, p))

        // an older template change is dropped (never back-dated: any later value change blocks it)
        apply(issueId, p, change("template", at(5), alice, "templateId" to v["A"]))
        apply(issueId, p, change("template", at(9), alice, "templateId" to v["A"]).let { it + ("nativeId" to "other") })
        assertEquals(v["B"], snapshot(issueId).path("template").path("value").asString())
        // LOCAL wins ties: make the template change LOCAL, an imported one at the same instant is dropped
        runBlocking {
            neo4jClient.query("MATCH (:Issue {id: \$id})-[:TIMELINE]->(e:TemplateChangedEvent) SET e.provenanceKind = null")
                .bind(issueId).to("id").run().awaitSingle()
        }
        apply(issueId, p, change("template", at(10), alice, "templateId" to v["A"]))
        assertEquals(v["B"], snapshot(issueId).path("template").path("value").asString())

        // a back-dated change of the old template is superseded (dropped), a newer one is invalid
        apply(issueId, p, change("type", at(5), alice, "typeId" to v["A/type/Feature"]))
        assertEquals(v["B/type/Story"], snapshot(issueId).path("type").path("value").asString())
        assertRejected(issueId, p, change("type", at(11), alice, "typeId" to v["A/type/Feature"]), message = "not part of IssueTemplate")
        // a back-dated change valid in both templates folds normally
        apply(issueId, p, change("type", at(5), alice, "typeId" to v["A/type/Task"]))
        assertEquals(v["B/type/Story"], snapshot(issueId).path("type").path("value").asString())

        // a later value change blocks an older template change
        apply(issueId, p, change("type", at(30), alice, "typeId" to v["B/type/Story"]))
        apply(issueId, p, change("template", at(20), alice, "templateId" to v["A"]))
        assertEquals(v["B"], snapshot(issueId).path("template").path("value").asString())
        // back to A at 40: Story -> default type of A (Bug), Done -> a closed state of A, Size removed, Effort null
        apply(issueId, p, change("template", at(40), alice, "templateId" to v["A"]))
        snap = snapshot(issueId)
        assertEquals(v["A"], snap.path("template").path("value").asString())
        assertEquals(v["A/type/Bug"], snap.path("type").path("value").asString())
        assertEquals(v["A/state/Closed"], snap.path("state").path("value").path("id").asString())
        assertEquals(listOf("Effort"), snap.path("templatedFields").list().map { it.path("value").path("name").asString() })
        assertImported(snap.path("templatedFields")[0], p, null)

        // invalid targets
        assertRejected(issueId, p, change("template", at(50), alice, "templateId" to v["Abstract"]), message = "abstract")
        assertRejected(issueId, p, change("template", at(50), alice, "templateId" to v["B"], "typeId" to v["A/type/Bug"]), message = "not part of IssueTemplate")
        assertRejected(issueId, p, change("template", at(50), alice, "templateId" to v["B"], "fields" to mapOf("Effort" to "M")), message = "Unknown templated field")
    }

    @Test
    fun `trackable membership folds and is limited to the primary and scope trackables`() {
        val v = vocabulary()
        val fixture = fixture(v["A"])
        val alice = ensureUser(fixture, "1", "alice")
        val p = fixture.imsProjectId
        val scope = scopeProject(fixture)
        val outside = scopeProject(fixture, inScope = false)
        val issueId = import(p, "300", alice).path("issueId").asString()

        apply(issueId, p, change("trackableAdded", at(2), alice, "trackableId" to scope))
        var snap = snapshot(issueId)
        assertEquals(setOf(fixture.trackableId, scope), snap.path("trackableIds").list().map { it.asString() }.toSet())
        val joined = snap.path("trackables").list().single { it.path("trackableId").asString() == scope }
        assertEquals(t0.plusHours(2).toInstant(), joined.path("addedAt").instant())
        assertEquals("IMPORTED", joined.path("provenance").path("kind").asString())
        val initial = snap.path("trackables").list().single { it.path("trackableId").asString() == fixture.trackableId }
        assertEquals(t0.toInstant(), initial.path("addedAt").instant())

        // removal at 5, back-dated add at 4: removed; add at 6: present again
        apply(issueId, p, change("trackableRemoved", at(5), alice, "trackableId" to scope))
        apply(issueId, p, change("trackableAdded", at(4), alice, "trackableId" to scope))
        assertEquals(listOf(fixture.trackableId), snapshot(issueId).path("trackableIds").list().map { it.asString() })
        apply(issueId, p, change("trackableAdded", at(6), alice, "trackableId" to scope))
        assertEquals(2, snapshot(issueId).path("trackables").size())

        // leaving the primary trackable is allowed (the issue stays linked), leaving all is not
        apply(issueId, p, change("trackableRemoved", at(7), alice, "trackableId" to fixture.trackableId))
        assertEquals(listOf(scope), snapshot(issueId).path("trackableIds").list().map { it.asString() })
        assertRejected(issueId, p, change("trackableRemoved", at(8), alice, "trackableId" to scope), message = "at least one Trackable")
        assertRejected(issueId, p, change("trackableAdded", at(8), alice, "trackableId" to outside), message = "scope trackable")
        assertTrue(allImported(issueId, p))
    }

    @Test
    fun `typed assignments are validated, idempotent by key and fold their types`() {
        val v = vocabulary()
        val fixture = fixture(v["A"])
        val alice = ensureUser(fixture, "1", "alice")
        val bob = ensureUser(fixture, "2", "bob")
        val p = fixture.imsProjectId
        val issueId = import(p, "400", alice).path("issueId").asString()
        val otherIssue = import(p, "401", alice, changes = listOf(
            change("assignmentAdded", at(1), alice, "key" to "x", "userId" to alice)
        ))
        val foreignAssignment = otherIssue.path("createdAssignments")[0].path("id").asString()

        val first = apply(
            issueId, p,
            change("assignmentAdded", at(1), alice, "key" to "a-1", "userId" to bob, "typeId" to v["A/assignment/Reviewer"]),
            change("assignmentAdded", at(1), alice, "key" to "a-1", "userId" to bob, "typeId" to v["A/assignment/Reviewer"]),
            change("assigneeAdded", at(2), alice, "assigneeImsUserId" to alice)
        ).path("createdAssignments")
        assertEquals(listOf(0, 1), first.list().map { it.path("index").asInt() })
        val assignmentId = first[0].path("id").asString()
        assertEquals(assignmentId, first[1].path("id").asString())
        // replay (crash recovery): same id, nothing new
        val replay = apply(issueId, p, change("assignmentAdded", at(1), alice, "key" to "a-1", "userId" to bob))
        assertEquals(assignmentId, replay.path("createdAssignments")[0].path("id").asString())
        var snap = snapshot(issueId)
        assertEquals(2, snap.path("assignments").size())
        assertEquals(2, snap.path("assignees").size())
        val typed = snap.path("assignments").list().single { it.path("id").asString() == assignmentId }
        assertEquals(v["A/assignment/Reviewer"], typed.path("typeId").asString())
        assertEquals(bob, typed.path("actor").path("id").asString())
        assertEquals("IMPORTED", typed.path("provenance").path("kind").asString())
        assertTrue(typed.path("typeChangedAt").isNull)

        // type changes: later first, then back-dated; re-chained
        apply(issueId, p, change("assignmentTypeChanged", at(5), alice, "assignmentId" to assignmentId))
        apply(issueId, p, change("assignmentTypeChanged", at(3), alice, "assignmentId" to assignmentId, "typeId" to v["A/assignment/Developer"]))
        snap = snapshot(issueId)
        val changed = snap.path("assignments").list().single { it.path("id").asString() == assignmentId }
        assertTrue(changed.path("typeId").isNull)
        assertEquals(t0.plusHours(5).toInstant(), changed.path("typeChangedAt").instant())
        assertEquals("IMPORTED", changed.path("typeProvenance").path("kind").asString())
        assertEquals(
            listOf("Reviewer" to "Developer", "Developer" to null),
            issue(issueId) { i -> i.timelineItems().filterIsInstance<AssignmentTypeChangedEvent>().sortedBy { it.createdAt }
                .map { it.oldType().value?.name to it.newType().value?.name } })

        // users: GropiusUser needs READ on a trackable of the issue; IMSUsers of other IMSs are refused
        val carol = createUser("carol")
        assertRejected(issueId, p, change("assignmentAdded", at(6), alice, "key" to "g", "userId" to carol.userId), message = "no READ permission")
        grantProject(fixture.projectId, carol, "READ")
        apply(issueId, p, change("assignmentAdded", at(6), alice, "key" to "g", "userId" to carol.userId))
        val otherFixture = createFixture()
        val stranger = ensureUser(otherFixture, "9", "stranger")
        assertRejected(issueId, p, change("assignmentAdded", at(6), alice, "key" to "s", "userId" to stranger), message = "is not a user of IMS")
        assertRejected(issueId, p, change("assignmentAdded", at(6), alice, "key" to "t", "userId" to alice, "typeId" to v["A/relation/duplicates"]), message = "AssignmentType")
        assertRejected(issueId, p, change("assignmentRemoved", at(6), alice, "assignmentId" to foreignAssignment), message = "not part of Issue")
        assertRejected(issueId, p, change("assignmentTypeChanged", at(6), alice, "assignmentId" to foreignAssignment), message = "not part of Issue")

        // removal; a replay of the key never resurrects the removed assignment, re-adding needs a new key
        apply(issueId, p, change("assignmentRemoved", at(7), alice, "assignmentId" to assignmentId))
        apply(issueId, p, change("assignmentRemoved", at(8), alice, "assignmentId" to assignmentId))
        assertFalse(snapshot(issueId).path("assignments").list().any { it.path("id").asString() == assignmentId })
        val replayed = apply(issueId, p, change("assignmentAdded", at(9), alice, "key" to "a-1", "userId" to bob))
        assertEquals(assignmentId, replayed.path("createdAssignments")[0].path("id").asString())
        assertFalse(snapshot(issueId).path("assignments").list().any { it.path("id").asString() == assignmentId })
        val again = apply(issueId, p, change("assignmentAdded", at(9), alice, "key" to "a-1b", "userId" to bob))
        assertNotEquals(assignmentId, again.path("createdAssignments")[0].path("id").asString())
        assertTrue(allImported(issueId, p))
    }

    @Test
    fun `relations are validated, idempotent by key and update both ends`() {
        val v = vocabulary()
        val fixture = fixture(v["A"])
        val alice = ensureUser(fixture, "1", "alice")
        val p = fixture.imsProjectId
        val a = import(p, "500", alice).path("issueId").asString()
        val b = import(p, "501", alice).path("issueId").asString()
        val sibling = siblingProject(fixture)
        val c = import(sibling, "502", alice).path("issueId").asString()
        val strangerFixture = fixture(v["A"])
        val d = import(strangerFixture.imsProjectId, "503", ensureUser(strangerFixture, "1")).path("issueId").asString()

        val created = apply(
            a, p,
            change("relationAdded", at(1), alice, "key" to "r-1", "targetIssueId" to b, "typeId" to v["A/relation/depends on"]),
            change("relationAdded", at(1), alice, "key" to "r-2", "targetIssueId" to c)
        ).path("createdRelations")
        val ab = created[0].path("id").asString()
        val ac = created[1].path("id").asString()
        assertEquals(ab, apply(a, p, change("relationAdded", at(1), alice, "key" to "r-1", "targetIssueId" to b))
            .path("createdRelations")[0].path("id").asString())
        var snap = snapshot(a)
        assertEquals(setOf(ab, ac), snap.path("relations").list().map { it.path("id").asString() }.toSet())
        val relAb = snap.path("relations").list().single { it.path("id").asString() == ab }
        assertEquals(b, relAb.path("targetIssueId").asString())
        assertEquals("testims:$host:issue:501", relAb.path("targetOrigin").asString())
        assertEquals(v["A/relation/depends on"], relAb.path("typeId").asString())
        assertEquals("IMPORTED", relAb.path("provenance").path("kind").asString())
        assertEquals(listOf(ab), issue(b) { i -> i.incomingRelations().map { it.rawId } })
        assertEquals(listOf("RelatedByIssueEvent"), issue(b) { i ->
            i.timelineItems().filter { it is RelatedByIssueEvent }.map { it::class.simpleName } })

        // type change (back-dated insert re-chains outgoing and incoming events)
        apply(a, p, change("relationTypeChanged", at(5), alice, "relationId" to ab, "typeId" to v["A/relation/duplicates"]))
        apply(a, p, change("relationTypeChanged", at(3), alice, "relationId" to ab))
        snap = snapshot(a)
        val typed = snap.path("relations").list().single { it.path("id").asString() == ab }
        assertEquals(v["A/relation/duplicates"], typed.path("typeId").asString())
        assertEquals(t0.plusHours(5).toInstant(), typed.path("typeChangedAt").instant())
        assertEquals(
            listOf("depends on" to null, null to "duplicates"),
            issue(a) { i -> i.timelineItems().filterIsInstance<OutgoingRelationTypeChangedEvent>().sortedBy { it.createdAt }
                .map { it.oldType().value?.name to it.newType().value?.name } })
        assertEquals(
            listOf("depends on" to null, null to "duplicates"),
            issue(b) { i -> i.timelineItems().filterIsInstance<IncomingRelationTypeChangedEvent>().sortedBy { it.createdAt }
                .map { it.oldType().value?.name to it.newType().value?.name } })

        // targets: out of scope (neither on a scope trackable nor linked on this IMS), foreign relation ids
        assertRejected(a, p, change("relationAdded", at(6), alice, "key" to "r-3", "targetIssueId" to d), message = "nor linked on its IMS")
        assertRejected(a, p, change("relationAdded", at(6), alice, "key" to "r-3", "targetIssueId" to "nope"), message = "not found")
        assertRejected(a, p, change("relationAdded", at(6), alice, "key" to "r-3", "targetIssueId" to a), message = "itself")
        assertRejected(b, p, change("relationRemoved", at(6), alice, "relationId" to ab), message = "not an outgoing relation")

        // removal updates both ends
        apply(a, p, change("relationRemoved", at(7), alice, "relationId" to ab))
        assertEquals(listOf(ac), snapshot(a).path("relations").list().map { it.path("id").asString() })
        assertEquals(emptyList(), issue(b) { i -> i.incomingRelations().map { it.rawId } })
        assertTrue(issue(b) { i -> i.timelineItems().any { it is RemovedIncomingRelationEvent } })
        assertTrue(allImported(a, p))
        assertTrue(allImported(b, p))
    }

    /** A Component with one version in the sync scope of the IMSProject: (component id, version id) */
    private fun scopeComponent(fixture: Fixture): Pair<String, String> = runBlocking {
        val suffix = UUID.randomUUID().toString().take(6)
        val componentTemplate = ComponentTemplate("CT $suffix", "", mutableMapOf(), false, false, null, ShapeType.RECT)
        val versionTemplate = ComponentVersionTemplate("CVT $suffix", "", mutableMapOf())
        componentTemplate.componentVersionTemplate().value = versionTemplate
        val component = Component("K $suffix", "", null, mutableMapOf())
        component.template().value = componentTemplate
        val version = ComponentVersion("1.0", emptyList(), mutableMapOf())
        version.template().value = versionTemplate
        version.component().value = component
        component.versions() += version
        val saved = nodeRepository.save(component).awaitSingle() as Component
        val versionId = (nodeRepository.findById(saved.rawId!!).awaitSingle() as Component).versions().single().rawId!!
        neo4jClient.query("MATCH (p:IMSProject {id: \$p}), (t:Trackable {id: \$t}) MERGE (p)-[:SYNC_SCOPE]->(t)")
            .bind(fixture.imsProjectId).to("p").bind(saved.rawId!!).to("t").run().awaitSingle()
        saved.rawId!! to versionId
    }

    /** Cypher query returning one row (as map) */
    private fun row(cypher: String, vararg params: Pair<String, Any?>): Map<String, Any?> = runBlocking {
        var spec: ReactiveNeo4jClient.RunnableSpec = neo4jClient.query(cypher)
        for ((name, value) in params) {
            spec = spec.bind(value).to(name)
        }
        spec.fetch().one().awaitSingle()
    }

    @Test
    fun `aggregation follows trackable, state and relation changes`() {
        val v = vocabulary()
        val fixture = fixture(v["A"])
        val alice = ensureUser(fixture, "1", "alice")
        val p = fixture.imsProjectId
        val (k1, cv1) = scopeComponent(fixture)
        val (k2, cv2) = scopeComponent(fixture)
        val a = import(p, "700", alice).path("issueId").asString()
        val b = import(p, "701", alice).path("issueId").asString()
        fun aggregated(issueId: String, versionId: String): List<Any?> = row(
            "MATCH (cv:ComponentVersion {id: \$cv}) RETURN [(cv)-[:AGGREGATED_ISSUE]->(ag)-[:ISSUE]->(:Issue {id: \$i}) | ag.isOpen] AS open",
            "cv" to versionId, "i" to issueId
        )["open"] as List<Any?>
        fun aggregatedRelationTypes(relationId: String): List<Any?> = row(
            "MATCH (r:IssueRelation {id: \$r}) RETURN [(ar:AggregatedIssueRelation)-[:ISSUE_RELATION]->(r) | head([(ar)-[:TYPE]->(t) | t.name])] AS types",
            "r" to relationId
        )["types"] as List<Any?>

        apply(a, p, change("trackableAdded", at(1), alice, "trackableId" to k1))
        apply(b, p, change("trackableAdded", at(1), alice, "trackableId" to k2))
        assertEquals(listOf<Any?>(true), aggregated(a, cv1))
        assertEquals(listOf<Any?>(true), aggregated(b, cv2))

        val relation = apply(
            a, p, change("relationAdded", at(2), alice, "key" to "r", "targetIssueId" to b, "typeId" to v["A/relation/depends on"])
        ).path("createdRelations")[0].path("id").asString()
        assertEquals(listOf<Any?>("depends on"), aggregatedRelationTypes(relation))
        apply(a, p, change("relationTypeChanged", at(3), alice, "relationId" to relation, "typeId" to v["A/relation/duplicates"]))
        assertEquals(listOf<Any?>("duplicates"), aggregatedRelationTypes(relation))

        apply(a, p, change("issueState", at(4), alice, "stateId" to v["A/state/Closed"]))
        assertEquals(listOf<Any?>(false), aggregated(a, cv1))

        apply(a, p, change("relationRemoved", at(5), alice, "relationId" to relation))
        assertEquals(emptyList(), aggregatedRelationTypes(relation))
        apply(a, p, change("trackableRemoved", at(6), alice, "trackableId" to k1))
        assertEquals(emptyList(), aggregated(a, cv1))
    }

    @Test
    fun `import takes template, type, exact state, priority, fields and trackables`() {
        val v = vocabulary()
        val fixture = fixture(v["A"])
        val alice = ensureUser(fixture, "1", "alice")
        val p = fixture.imsProjectId
        val scope = scopeProject(fixture)
        val outside = scopeProject(fixture, inScope = false)
        val result = import(
            p, "600", alice, extra = mapOf(
                "templateId" to v["B"], "typeId" to v["B/type/Task"], "stateId" to v["B/state/Done"], "open" to false,
                "fields" to mapOf("Size" to "M"), "trackableIds" to listOf(scope)
            ), changes = listOf(change("assignmentAdded", at(1), alice, "key" to "k", "userId" to alice))
        )
        assertEquals(0, result.path("createdAssignments")[0].path("index").asInt())
        val snap = snapshot(result.path("issueId").asString())
        assertEquals(v["B"], snap.path("template").path("value").asString())
        assertEquals(v["B/type/Task"], snap.path("type").path("value").asString())
        assertEquals(v["B/state/Done"], snap.path("state").path("value").path("id").asString())
        assertFalse(snap.path("open").path("value").asBoolean())
        assertEquals("M", snap.path("templatedFields")[0].path("value").path("value").asString())
        assertEquals(listOf(scope), snap.path("trackableIds").list().map { it.asString() })
        assertImported(snap.path("template"), p, 0)
        val withPriority = import(p, "601", alice, extra = mapOf("priorityId" to v["A/priority/Low"], "trackableIds" to listOf(fixture.trackableId, scope)))
        val snap2 = snapshot(withPriority.path("issueId").asString())
        assertEquals(v["A/priority/Low"], snap2.path("priority").path("value").asString())
        assertEquals(2, snap2.path("trackables").size())

        fun rejected(nativeId: String, extra: Map<String, Any?>, message: String) {
            val response = importRaw(p, nativeId, alice, extra)
            assertHasErrors(response)
            assertTrue(response.path("errors").toString().contains(message), response.path("errors").toString())
        }
        rejected("602", mapOf("templateId" to v["Abstract"]), "abstract")
        rejected("603", mapOf("templateId" to v["B"], "typeId" to v["A/type/Bug"]), "not part of IssueTemplate")
        rejected("604", mapOf("templateId" to v["B"], "stateId" to v["B/state/Done"], "open" to true), "does not agree")
        rejected("605", mapOf("trackableIds" to listOf(outside)), "scope trackable")
        rejected("606", mapOf("fields" to mapOf("Effort" to "XL")), "Invalid value")
        rejected("607", mapOf("priorityId" to v["A/priority/Low"], "templateId" to v["B"]), "not part of IssueTemplate")
        // a rejected import leaves nothing behind
        assertTrue(graphql("query(${'$'}p: String!) { syncLinkByNative(projectId: ${'$'}p, kind: ISSUE, nativeId: \"603\") { id } }",
            mapOf("p" to p)).path("syncLinkByNative").isNull)
    }

    companion object {
        private const val PROV = "kind projectId nativeId hops"
        private const val FS = "changedAt provenance { $PROV }"
        const val SNAPSHOT = "id trackableIds open { value $FS } assignees { actor { id } } " +
                "template { value $FS } type { value $FS } state { value { id open } $FS } priority { value $FS } " +
                "templatedFields { value { name value } $FS } trackables { trackableId addedAt provenance { $PROV } } " +
                "assignments { id actor { id kind } typeId assignedAt provenance { $PROV } typeChangedAt typeProvenance { $PROV } } " +
                "relations { id targetIssueId targetOrigin typeId createdAt provenance { $PROV } typeChangedAt typeProvenance { $PROV } }"
    }
}
