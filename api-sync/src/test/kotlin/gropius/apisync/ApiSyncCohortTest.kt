package gropius.apisync

import gropius.apisync.service.SyncTemplateService
import gropius.dto.input.sync.AddTrackableToSyncScopeInput
import gropius.dto.input.sync.RemoveTrackableFromSyncScopeInput
import gropius.dto.input.sync.RequestSyncActionInput
import gropius.model.issue.Issue
import gropius.model.issue.Label
import gropius.model.template.AssignmentType
import gropius.model.template.IssuePriority
import gropius.model.template.IssueRelationType
import gropius.model.template.IssueState
import gropius.model.template.IssueTemplate
import gropius.model.template.IssueType
import gropius.service.sync.SyncActionService
import gropius.service.sync.SyncReadService
import gropius.service.sync.SyncScopeService
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import tools.jackson.databind.JsonNode
import java.util.*
import kotlin.test.*

/**
 * Cohort sync, WP1b: sync scope (change feed, labels, syncProjects), catalog, operator actions, report cap, template
 * widening, feature flag, link meta `retiredFrom`
 */
class ApiSyncCohortTest : ApiSyncTestBase() {

    @Autowired
    lateinit var scopeService: SyncScopeService

    @Autowired
    lateinit var actionService: SyncActionService

    @Autowired
    lateinit var syncReadService: SyncReadService

    @Autowired
    lateinit var templateService: SyncTemplateService

    private fun addToScope(fixture: Fixture, trackableId: String, imsProjectId: String = fixture.imsProjectId) =
        inTransaction {
            scopeService.addTrackableToSyncScope(fixture.admin, AddTrackableToSyncScopeInput(id(imsProjectId), id(trackableId)))
        }

    private fun removeFromScope(fixture: Fixture, trackableId: String) = inTransaction {
        scopeService.removeTrackableFromSyncScope(
            fixture.admin, RemoveTrackableFromSyncScopeInput(id(fixture.imsProjectId), id(trackableId))
        )
    }

    private fun feed(projectId: String, after: Long = 0): JsonNode = graphql(
        """
        query(${'$'}p: String!, ${'$'}after: Long!) {
          syncChanges(projectId: ${'$'}p, afterSequence: ${'$'}after, limit: 1000) { items { issueId sequence } lastSequence }
        }
        """.trimIndent(), mapOf("p" to projectId, "after" to after)
    ).path("syncChanges")

    private fun feedIds(projectId: String, after: Long = 0): Set<String> {
        val items = feed(projectId, after).path("items")
        return (0 until items.size()).map { items[it].path("issueId").asString() }.toSet()
    }

    private fun catalog(projectId: String): JsonNode = graphql(
        """
        query(${'$'}p: String!) {
          syncCatalog(projectId: ${'$'}p) {
            projectId revision
            templates {
              id name deprecated abstract inUse fieldSpecs
              states { id name open } types { id name } priorities { id name value }
              assignmentTypes { id name } relationTypes { id name inverseName }
            }
            trackables { id name kind primary }
            scopeCandidates { id name kind primary }
          }
        }
        """.trimIndent(), mapOf("p" to projectId)
    ).path("syncCatalog")

    private fun JsonNode.ids(): List<String> = (0 until size()).map { get(it).path("id").asString() }

    private fun JsonNode.byId(id: String): JsonNode? = (0 until size()).map { get(it) }.firstOrNull { it.path("id").asString() == id }

    @Test
    fun `change feed contains component issues only while the component is in scope`() {
        val fixture = createFixture()
        val inScope = createComponent(fixture.projectId, "in")
        val outside = createComponent(fixture.projectId, "out")
        val a = importNativeIssue(fixture, "a1")
        val b = importNativeIssue(fixture, "b1")
        val primary = importNativeIssue(fixture, "p1")
        // a on the later scope component only, b on a component that never joins the scope; both unlinked so that
        // only their Trackables decide
        moveIssue(a, inScope)
        moveIssue(b, outside)
        unlinkIssue(a)
        unlinkIssue(b)
        val before = feed(fixture.imsProjectId)
        val ids = (0 until before.path("items").size()).map { before.path("items")[it].path("issueId").asString() }
        assertTrue(primary in ids)
        assertFalse(a in ids)
        assertFalse(b in ids)
        val cursor = before.path("lastSequence").asLong()

        addToScope(fixture, inScope)
        // the issues of the added component enter the feed after the cursor (their sequence is bumped)
        assertEquals(setOf(a), feedIds(fixture.imsProjectId, cursor))
        assertTrue(a in feedIds(fixture.imsProjectId))
        assertFalse(b in feedIds(fixture.imsProjectId))
        val scoped = graphql("{ syncProjects(imsType: \"testims\") { projectId trackableId scopeTrackableIds } }")
            .path("syncProjects").let { list -> (0 until list.size()).map { list[it] } }
            .single { it.path("projectId").asString() == fixture.imsProjectId }
        assertEquals(listOf(inScope), scoped.path("scopeTrackableIds").items().map { it.asString() })

        // issue writes are allowed for issues on scope trackables
        val user = ensureUser(fixture, "w1")
        graphql(
            """
            mutation(${'$'}i: String!, ${'$'}p: String!, ${'$'}c: [SyncIncomingChangeInput!]!) {
              syncApplyChanges(issueId: ${'$'}i, projectId: ${'$'}p, changes: ${'$'}c) { sequence }
            }
            """.trimIndent(),
            mapOf(
                "i" to a, "p" to fixture.imsProjectId,
                "c" to listOf(mapOf("type" to "title", "at" to "2021-01-01T00:00:00Z", "actorImsUserId" to user,
                    "nativeId" to "t1", "title" to "new"))
            )
        )
        assertHasErrors(
            graphqlRaw(
                """
                mutation(${'$'}i: String!, ${'$'}p: String!, ${'$'}c: [SyncIncomingChangeInput!]!) {
                  syncApplyChanges(issueId: ${'$'}i, projectId: ${'$'}p, changes: ${'$'}c) { sequence }
                }
                """.trimIndent(),
                mapOf(
                    "i" to b, "p" to fixture.imsProjectId,
                    "c" to listOf(mapOf("type" to "title", "at" to "2021-01-01T00:00:00Z", "actorImsUserId" to user,
                        "nativeId" to "t2", "title" to "new"))
                )
            )
        )

        removeFromScope(fixture, inScope)
        assertFalse(a in feedIds(fixture.imsProjectId))
        assertTrue(primary in feedIds(fixture.imsProjectId))
    }

    @Test
    fun `labels of issues only on scope trackables live on the primary trackable too`() {
        val fixture = createFixture()
        val component = createComponent(fixture.projectId)
        addToScope(fixture, component)
        val onPrimary = importNativeIssue(fixture, "l1")
        val onComponent = importNativeIssue(fixture, "l2")
        moveIssue(onComponent, component)
        val actor = ensureUser(fixture, "l")
        fun addLabel(issueId: String, name: String, nativeId: String) = graphql(
            """
            mutation(${'$'}i: String!, ${'$'}p: String!, ${'$'}c: [SyncIncomingChangeInput!]!) {
              syncApplyChanges(issueId: ${'$'}i, projectId: ${'$'}p, changes: ${'$'}c) { sequence }
            }
            """.trimIndent(),
            mapOf(
                "i" to issueId, "p" to fixture.imsProjectId,
                "c" to listOf(mapOf("type" to "labelAdded", "at" to "2021-01-01T00:00:00Z", "actorImsUserId" to actor,
                    "nativeId" to nativeId, "name" to name))
            )
        )
        addLabel(onPrimary, "bug", "e1")
        addLabel(onComponent, "bug", "e2")
        addLabel(onComponent, "feature", "e3")
        runBlocking {
            val labels = (nodeRepository.findById(onComponent).awaitSingle() as Issue).labels().toList()
            assertEquals(setOf("bug", "feature"), labels.map { it.name }.toSet())
            for (label in labels) {
                val trackables = (nodeRepository.findById(label.rawId!!).awaitSingle() as Label).trackables().map { it.rawId }
                assertEquals(setOf(fixture.trackableId, component), trackables.toSet(), label.name)
            }
            val bugOfPrimary = (nodeRepository.findById(onPrimary).awaitSingle() as Issue).labels().single()
            assertEquals(bugOfPrimary.rawId, labels.single { it.name == "bug" }.rawId)
        }
    }

    @Test
    fun `catalog lists effective vocabulary, trackables and candidates of a Project`() {
        val fixture = createFixture()
        val scoped = createComponent(fixture.projectId, "scoped")
        val candidate = createComponent(fixture.projectId, "candidate")
        val unrelated = createComponent(null, "unrelated")
        addToScope(fixture, scoped)
        val suffix = UUID.randomUUID().toString().take(8)
        val (baseId, extendedId, deprecatedId, usedDeprecatedId, abstractId) = runBlocking {
            val base = IssueTemplate("Base $suffix", "", mutableMapOf("Effort" to """{"enum":["S","M"]}"""), false, false)
            base.issueStates() += IssueState("Todo", "", true)
            base.issueTypes() += IssueType("Task", "", "M0 0")
            base.issuePriorities() += IssuePriority("High", "", 2.0, "M0 0")
            base.assignmentTypes() += AssignmentType("Reviewer", "")
            base.relationTypes() += IssueRelationType("depends on", "", "is dependency of")
            val savedBase = nodeRepository.save(base).awaitSingle() as IssueTemplate
            val extended = IssueTemplate("Extended $suffix", "", mutableMapOf(), false, false)
            extended.extends() += savedBase
            extended.issueStates() += IssueState("Done", "", false)
            val savedExtended = nodeRepository.save(extended).awaitSingle() as IssueTemplate
            val deprecated = nodeRepository.save(IssueTemplate("Old $suffix", "", mutableMapOf(), true, false))
                .awaitSingle() as IssueTemplate
            val usedDeprecated = nodeRepository.save(IssueTemplate("Used old $suffix", "", mutableMapOf(), true, false))
                .awaitSingle() as IssueTemplate
            val abstract = nodeRepository.save(IssueTemplate("Abstract $suffix", "", mutableMapOf(), false, true))
                .awaitSingle() as IssueTemplate
            listOf(savedBase.rawId!!, savedExtended.rawId!!, deprecated.rawId!!, usedDeprecated.rawId!!, abstract.rawId!!)
        }
        // an issue on the scope component uses the deprecated template
        val issue = importNativeIssue(fixture, "c1")
        moveIssue(issue, scoped)
        runBlocking {
            val loaded = nodeRepository.findById(issue).awaitSingle() as Issue
            loaded.template().value = nodeRepository.findById(usedDeprecatedId).awaitSingle() as IssueTemplate
            nodeRepository.save(loaded).awaitSingle()
        }

        val catalog = catalog(fixture.imsProjectId)
        assertEquals(fixture.imsProjectId, catalog.path("projectId").asString())
        val templates = catalog.path("templates")
        val ids = templates.ids()
        assertTrue(ids.containsAll(listOf(baseId, extendedId, usedDeprecatedId, abstractId, fixture.issueTemplateId)))
        assertFalse(deprecatedId in ids)
        val extended = templates.byId(extendedId)!!
        assertEquals(listOf("Done", "Todo"), extended.path("states").items().map { it.path("name").asString() })
        assertEquals(listOf(false, true), extended.path("states").items().map { it.path("open").asBoolean() })
        assertEquals(listOf("Task"), extended.path("types").items().map { it.path("name").asString() })
        assertEquals(2.0, extended.path("priorities")[0].path("value").asDouble())
        assertEquals(listOf("Reviewer"), extended.path("assignmentTypes").items().map { it.path("name").asString() })
        assertEquals("is dependency of", extended.path("relationTypes")[0].path("inverseName").asString())
        val base = templates.byId(baseId)!!
        assertEquals(listOf("S", "M"), base.path("fieldSpecs").path("Effort").path("enum").items().map { it.asString() })
        assertFalse(base.path("inUse").asBoolean())
        val usedDeprecated = templates.byId(usedDeprecatedId)!!
        assertTrue(usedDeprecated.path("deprecated").asBoolean())
        assertTrue(usedDeprecated.path("inUse").asBoolean())
        assertTrue(templates.byId(abstractId)!!.path("abstract").asBoolean())
        // the other imported issues are on the primary trackable with the fixture's template
        importNativeIssue(fixture, "c2")
        val again = catalog(fixture.imsProjectId)
        assertTrue(again.path("templates").byId(fixture.issueTemplateId)!!.path("inUse").asBoolean())

        val trackables = again.path("trackables")
        assertEquals(listOf(fixture.trackableId, scoped), trackables.ids())
        assertEquals(listOf("PROJECT", "COMPONENT"), trackables.items().map { it.path("kind").asString() })
        assertEquals(listOf(true, false), trackables.items().map { it.path("primary").asBoolean() })
        assertEquals(listOf(candidate), again.path("scopeCandidates").ids())
        assertFalse(unrelated in again.path("scopeCandidates").ids())

        // revision: stable, changes with the content
        assertEquals(again.path("revision").asString(), catalog(fixture.imsProjectId).path("revision").asString())
        addToScope(fixture, candidate)
        val widened = catalog(fixture.imsProjectId)
        assertNotEquals(again.path("revision").asString(), widened.path("revision").asString())
        assertEquals(emptyList<String>(), widened.path("scopeCandidates").ids())
        assertEquals(listOf(fixture.trackableId, candidate, scoped).size, widened.path("trackables").size())

        // a Component primary has no candidates
        val componentProject = createImsProjectFor(fixture, scoped)
        val componentCatalog = catalog(componentProject)
        assertEquals(listOf(scoped), componentCatalog.path("trackables").ids())
        assertEquals("COMPONENT", componentCatalog.path("trackables")[0].path("kind").asString())
        assertEquals(0, componentCatalog.path("scopeCandidates").size())
        assertEquals(emptyList<String>(), runBlocking { scopeService.scopeCandidateIds(componentProject) })
    }

    @Test
    fun `operator actions round trip`() {
        val fixture = createFixture()
        val issue = importNativeIssue(fixture, "x1")
        fun request(kind: String, issueId: String?, args: Any?) = inTransaction {
            actionService.request(
                fixture.admin, RequestSyncActionInput(id(fixture.imsProjectId), kind, issueId?.let { id(it) }, args)
            )
        }
        val first = request("RESOLVE", issue, objectMapper.readTree("""{"field":"state","side":"GROPIUS"}"""))
        val second = request("REFRESH", null, null)
        val pendingQuery = """
            query(${'$'}p: String!) {
              syncPendingActions(projectId: ${'$'}p) {
                id projectId kind issueId args requestedById requestedAt state result completedAt
              }
            }
        """.trimIndent()
        val pending = graphql(pendingQuery, mapOf("p" to fixture.imsProjectId)).path("syncPendingActions")
        assertEquals(listOf(first.id, second.id), pending.ids())
        assertEquals("RESOLVE", pending[0].path("kind").asString())
        assertEquals(issue, pending[0].path("issueId").asString())
        assertEquals("GROPIUS", pending[0].path("args").path("side").asString())
        assertEquals(fixture.adminId, pending[0].path("requestedById").asString())
        assertEquals("PENDING", pending[0].path("state").asString())
        assertTrue(pending[1].path("args").isObject && pending[1].path("args").isEmpty)

        val complete = """
            mutation(${'$'}id: String!, ${'$'}s: SyncActionState!, ${'$'}r: JSON) {
              syncCompleteAction(id: ${'$'}id, state: ${'$'}s, result: ${'$'}r)
            }
        """.trimIndent()
        assertTrue(graphql(complete, mapOf("id" to first.id, "s" to "DONE", "r" to mapOf("message" to "ok")))
            .path("syncCompleteAction").asBoolean())
        // completing twice: false, the result stays
        assertFalse(graphql(complete, mapOf("id" to first.id, "s" to "FAILED", "r" to null))
            .path("syncCompleteAction").asBoolean())
        assertHasErrors(graphqlRaw(complete, mapOf("id" to second.id, "s" to "CANCELLED", "r" to null)))
        assertHasErrors(graphqlRaw(complete, mapOf("id" to second.id, "s" to "PENDING", "r" to null)))
        assertHasErrors(graphqlRaw(complete, mapOf("id" to second.id, "s" to "DONE", "r" to listOf(1))))
        assertHasErrors(graphqlRaw(complete, mapOf("id" to "missing", "s" to "DONE", "r" to null)))
        // a token of another IMS type cannot see or complete them
        assertHasErrors(graphqlRaw(pendingQuery, mapOf("p" to fixture.imsProjectId), OTHER_TOKEN))
        assertHasErrors(graphqlRaw(complete, mapOf("id" to second.id, "s" to "DONE", "r" to null), OTHER_TOKEN))

        val all = inTransaction {
            val project = nodeRepository.findById(fixture.imsProjectId).awaitSingle() as gropius.model.architecture.IMSProject
            actionService.actions(project, true, 50, null)
        }
        assertEquals(listOf(second.id, first.id), all.map { it.id })
        val done = all.single { it.id == first.id }
        assertEquals("DONE", done.state.name)
        assertEquals("ok", done.result!!.path("message").asString())
        assertNotNull(done.completedAt)
        assertEquals(listOf(second.id), graphql(pendingQuery, mapOf("p" to fixture.imsProjectId)).path("syncPendingActions").ids())

        // cancelled actions are never pending and cannot be completed
        inTransaction { actionService.cancel(fixture.admin, gropius.dto.input.sync.CancelSyncActionInput(second.id)) }
        assertEquals(0, graphql(pendingQuery, mapOf("p" to fixture.imsProjectId)).path("syncPendingActions").size())
        assertFalse(graphql(complete, mapOf("id" to second.id, "s" to "DONE", "r" to null))
            .path("syncCompleteAction").asBoolean())
        assertEquals("CANCELLED", runBlocking { actionService.find(second.id)!!.state.name })
    }

    @Test
    fun `report state key is capped`() {
        val fixture = createFixture()
        val set = """
            mutation(${'$'}p: String!, ${'$'}k: String!, ${'$'}v: String!) {
              syncSetState(projectId: ${'$'}p, key: ${'$'}k, value: ${'$'}v, expected: null)
            }
        """.trimIndent()
        val prefix = """{"schema":1,"generatedAt":"2026-12-11T00:00:00Z","summary":{},"pad":""""
        val suffix = "\"}"
        val exact = prefix + "x".repeat(SyncReadService.REPORT_MAX_BYTES - prefix.length - suffix.length) + suffix
        assertEquals(SyncReadService.REPORT_MAX_BYTES, exact.toByteArray().size)
        val tooLarge = prefix + "ä".repeat(SyncReadService.REPORT_MAX_BYTES / 2) + suffix
        val refused = graphqlRaw(set, mapOf("p" to fixture.imsProjectId, "k" to "report", "v" to tooLarge))
        assertHasErrors(refused)
        assertContains(refused.path("errors").toString(), "262144")
        assertTrue(graphql(set, mapOf("p" to fixture.imsProjectId, "k" to "report", "v" to exact)).path("syncSetState").asBoolean())
        // other keys are not capped
        assertTrue(graphql(set, mapOf("p" to fixture.imsProjectId, "k" to "other", "v" to tooLarge)).path("syncSetState").asBoolean())
        val report = inTransaction {
            syncReadService.report(nodeRepository.findById(fixture.imsProjectId).awaitSingle() as gropius.model.architecture.IMSProject)
        }
        assertEquals(1, report!!.path("schema").asInt())
    }

    @Test
    fun `syncInstance advertises cohort-v1 only when switched on`() {
        val features = graphql("{ syncInstance { instanceId features } }").path("syncInstance").path("features")
        assertEquals(ApiSyncFeatures.features(attachments = false), features.items().map { it.asString() })
        assertTrue(ApiSyncFeatures.COHORT_V1_ENABLED, "cohort-v1 is on since WP1a and WP1b are merged")
        assertEquals(listOf(ApiSyncFeatures.COHORT_V1), ApiSyncFeatures.features(attachments = false))
        // no storage is configured here
        val settings = graphqlRaw("{ syncAttachmentSettings { maxBytes } }")
        assertEquals("STORAGE_UNAVAILABLE", settings.path("errors")[0].path("extensions").path("code").asString())
    }

    @Test
    fun `issue links expose retiredFrom from the link meta`() {
        val fixture = createFixture()
        val issue = importNativeIssue(fixture, "r1")
        val link = graphql(
            "{ syncLinksByNode(nodeId: \"$issue\") { projectId kind nodeId nativeId nativeNumber origin hops } }"
        ).path("syncLinksByNode")[0]
        fun upsert(meta: Map<String, Any?>) = graphql(
            "mutation(${'$'}l: SyncLinkInput!) { syncUpsertLink(link: ${'$'}l) { id } }",
            mapOf(
                "l" to mapOf(
                    "projectId" to link.path("projectId").asString(), "kind" to "ISSUE", "nodeId" to issue,
                    "nativeId" to link.path("nativeId").asString(), "nativeNumber" to link.path("nativeNumber").asString(),
                    "origin" to link.path("origin").asString(), "hops" to 0, "owned" to false, "trust" to "TRUSTED",
                    "state" to "TOMBSTONE", "decision" to "NEW_ORIGINAL", "meta" to meta
                )
            )
        )
        fun links() = inTransaction {
            syncReadService.issueLinks(nodeRepository.findById(issue).awaitSingle() as Issue, null)
        }
        assertNull(links().single().retiredFrom)
        upsert(mapOf("retiredFrom" to "owner/old (42)", "nativeGone" to "ACTIVE"))
        assertEquals("owner/old (42)", links().single().retiredFrom)
        upsert(mapOf("retiredFrom" to 7))
        assertNull(links().single().retiredFrom)
    }

    @Test
    fun `ensureTemplates widens existing field schemas in place`() {
        val type = "widen" + UUID.randomUUID().toString().take(6)
        // gropius-sync SyncPolicy.JTD_SCHEMA / JTD_SCHEMA_COHORT (main 8f4b907), whitespace removed as ImsTypeDescriptor does
        val old = """{"nullable":true,"optionalProperties":{"direction":{"enum":["BOTH","IMPORT_ONLY","EXPORT_ONLY"]},"exportPolicy":{"enum":["ALL","ORIGINALS_ONLY","LOCAL_ONLY"]},"forwardImported":{"type":"boolean"},"identityPreserving":{"type":"boolean"},"originMode":{"enum":["PLAIN","HASHED"]},"trustedSyncAccounts":{"elements":{"type":"string"}},"editForeignIssues":{"type":"boolean"},"hopLimit":{"type":"int32"},"maxCopies":{"type":"int32"},"maxCreatesPerCycle":{"type":"int32"},"holdCycles":{"type":"int32"},"echoWindowCycles":{"type":"int32"},"echoMatching":{"type":"boolean"},"resolveRaces":{"type":"boolean"},"untrustedComments":{"enum":["HOLD","IMPORT"]}}}"""
        val cohort = """{"nullable":true,"optionalProperties":{"direction":{"enum":["BOTH","IMPORT_ONLY","EXPORT_ONLY"]},"exportPolicy":{"enum":["ALL","ORIGINALS_ONLY","LOCAL_ONLY"]},"forwardImported":{"type":"boolean"},"identityPreserving":{"type":"boolean"},"originMode":{"enum":["PLAIN","HASHED"]},"trustedSyncAccounts":{"elements":{"type":"string"}},"editForeignIssues":{"metadata":{"values":[false,true,"FIELDS","ALL"]}},"hopLimit":{"type":"int32"},"maxCopies":{"type":"int32"},"maxCreatesPerCycle":{"type":"int32"},"holdCycles":{"type":"int32"},"echoWindowCycles":{"type":"int32"},"echoMatching":{"type":"boolean"},"resolveRaces":{"type":"boolean"},"untrustedComments":{"enum":["HOLD","IMPORT"]},"mode":{"enum":["LIVE","DRY_RUN","PAUSED"]},"maxWritesPerCycle":{"type":"int32"},"foreignCommentEdits":{"enum":["IGNORE","CORRECTION_NOTE"]}}}"""
        val mapping = """{"nullable":true,"metadata":{"gropius-type":"sync-mapping"}}"""
        fun ensure(projectFields: Map<String, String>) = graphql(
            """
            mutation(${'$'}spec: SyncImsTemplateSpecInput!) {
              syncEnsureTemplates(spec: ${'$'}spec) { imsTemplateId created updated message }
            }
            """.trimIndent(),
            mapOf(
                "spec" to mapOf(
                    "imsType" to type, "name" to "Widen $type", "description" to "test",
                    "imsFields" to mapOf("url" to """{"type":"string"}"""),
                    "imsProjectFields" to mapOf("project" to """{"type":"string"}""") + projectFields,
                    "imsIssueFields" to mapOf("id" to """{"type":"string"}"""),
                    "imsUserFields" to mapOf("username" to """{"nullable":true,"type":"string"}""")
                )
            )
        ).path("syncEnsureTemplates")
        val created = ensure(mapOf("sync-policy" to old))
        assertTrue(created.path("created").asBoolean())
        val widened = ensure(mapOf("sync-policy" to cohort, "sync-mapping" to mapping))
        assertEquals(created.path("imsTemplateId").asString(), widened.path("imsTemplateId").asString())
        assertTrue(widened.path("updated").asBoolean())
        assertContains(widened.path("message").asString(), "sync-policy (widened)")
        val stored = runBlocking {
            imsTemplateRepository.findById(created.path("imsTemplateId").asString()).awaitSingle()
                .imsProjectTemplate().value.templateFieldSpecifications
        }
        assertEquals(objectMapper.readTree(cohort), objectMapper.readTree(stored["sync-policy"]))
        assertEquals(objectMapper.readTree(mapping), objectMapper.readTree(stored["sync-mapping"]))
        // idempotent
        val again = ensure(mapOf("sync-policy" to cohort, "sync-mapping" to mapping))
        assertFalse(again.path("created").asBoolean() || again.path("updated").asBoolean())
        // narrowing again is not compatible: a new version
        val narrowed = ensure(mapOf("sync-policy" to old, "sync-mapping" to mapping))
        assertTrue(narrowed.path("created").asBoolean())
    }

    @Test
    fun `schema widening rule`() {
        fun w(old: String, new: String) = templateService.widens(objectMapper.readTree(old), objectMapper.readTree(new))
        assertTrue(w("""{"type":"string"}""", """{"type":"string"}"""))
        assertTrue(w("""{"type":"string"}""", """{"type":"string","nullable":true}"""))
        assertFalse(w("""{"type":"string","nullable":true}""", """{"type":"string"}"""))
        assertTrue(w("""{"type":"string"}""", """{"metadata":{"a":1}}"""))
        assertTrue(w("""{"type":"string","metadata":{"a":1}}""", """{"type":"string","metadata":{"a":2}}"""))
        assertFalse(w("""{"type":"string"}""", """{"type":"int32"}"""))
        assertFalse(w("""{"enum":["A","B"]}""", """{"enum":["A","B","C"]}"""))
        val props = """{"properties":{"a":{"type":"string"}},"optionalProperties":{"b":{"type":"boolean"}}}"""
        assertTrue(w(props, """{"properties":{"a":{"type":"string"}},"optionalProperties":{"b":{},"c":{"type":"int32"}}}"""))
        assertTrue(w(props, """{"optionalProperties":{"a":{"type":"string"},"b":{"type":"boolean"}}}"""))
        assertFalse(w(props, """{"properties":{"a":{"type":"string"},"c":{"type":"int32"}},"optionalProperties":{"b":{"type":"boolean"}}}"""))
        assertFalse(w(props, """{"properties":{"a":{"type":"string"},"b":{"type":"boolean"}}}"""))
        assertFalse(w(props, """{"properties":{"a":{"type":"string"}}}"""))
        assertFalse(w(props, """{"properties":{"a":{"type":"int32"}},"optionalProperties":{"b":{"type":"boolean"}}}"""))
        assertFalse(w("""{"optionalProperties":{},"additionalProperties":true}""", """{"optionalProperties":{}}"""))
        assertTrue(w("""{"optionalProperties":{}}""", """{"optionalProperties":{},"additionalProperties":true}"""))
        assertFalse(w(props, """{"type":"string"}"""))
    }

    @Test
    fun `JTD empty form accepts any value (sync-mapping, cohort editForeignIssues)`() {
        val validator = gropius.util.schema.Validator()
        fun schema(json: String) = objectMapper.readValue(json, gropius.util.schema.Schema::class.java).also { it.verify() }
        val mapping = schema("""{"nullable":true,"metadata":{"gropius-type":"sync-mapping"}}""")
        for (value in listOf("null", "{}", "[1]", "\"x\"", "true", "1.5", """{"version":1,"routing":{}}""")) {
            assertEquals(emptyList(), validator.validate(mapping, objectMapper.readTree(value)), value)
        }
        val policy = schema(
            """{"nullable":true,"optionalProperties":{"editForeignIssues":{"metadata":{"values":[false,true,"FIELDS","ALL"]}},""" +
                    """"mode":{"enum":["LIVE","DRY_RUN","PAUSED"]}}}"""
        )
        for (value in listOf("""{"editForeignIssues":false}""", """{"editForeignIssues":"ALL"}""", """{"mode":"DRY_RUN"}""")) {
            assertEquals(emptyList(), validator.validate(policy, objectMapper.readTree(value)), value)
        }
        assertTrue(validator.validate(policy, objectMapper.readTree("""{"mode":"live"}""")).isNotEmpty())
        assertTrue(validator.validate(policy, objectMapper.readTree("""{"other":1}""")).isNotEmpty())
        assertFailsWith<Exception> { schema("""{"mapping":{}}""") }
    }
}
