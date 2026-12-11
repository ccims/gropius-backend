package gropius.apisync

import gropius.dto.input.common.DeleteNodeInput
import gropius.dto.input.issue.ChangeIssueTitleInput
import gropius.dto.input.issue.PublishIssueToIMSProjectInput
import gropius.dto.input.issue.UpdateBodyInput
import gropius.model.architecture.IMS
import gropius.model.user.IMSUser
import gropius.repository.issue.IssueRepository
import gropius.service.issue.IssueService
import com.expediagroup.graphql.generator.execution.OptionalInput
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import tools.jackson.databind.JsonNode
import java.time.OffsetDateTime
import java.time.ZoneOffset
import kotlin.test.*

class ApiSyncIntegrationTest : ApiSyncTestBase() {

    @Autowired
    lateinit var issueService: IssueService

    @Autowired
    lateinit var issueRepository: IssueRepository

    @Autowired
    lateinit var syncReadService: gropius.service.sync.SyncReadService

    @Autowired
    lateinit var syncStore: gropius.apisync.store.SyncStore

    @Autowired
    lateinit var neo4jClient: org.springframework.data.neo4j.core.ReactiveNeo4jClient

    /** Origins are global: unique host per test instance, so tests are independent of existing data */
    private val host = "h" + java.util.UUID.randomUUID().toString().take(8) + ".example.org"

    private val t0 = OffsetDateTime.of(2020, 1, 1, 10, 0, 0, 0, ZoneOffset.UTC)

    private fun at(hours: Long) = t0.plusHours(hours).toString()

    private fun change(type: String, at: String, actor: String?, vararg fields: Pair<String, Any?>): Map<String, Any?> =
        mapOf("type" to type, "at" to at, "actorImsUserId" to actor, "nativeId" to "ev-$type-$at") + fields

    private fun commentAdded(at: String, actor: String, nativeId: String, body: String) = change(
        "commentAdded", at, actor, "body" to body, "origin" to "testims:$host:comment:$nativeId",
        "link" to mapOf("nativeId" to nativeId, "nativeIssueId" to "x", "decision" to "NEW_ORIGINAL")
    )

    private fun importIssue(
        fixture: Fixture, nativeId: String, author: String, title: String = "Title $nativeId",
        changes: List<Map<String, Any?>> = emptyList(), createdAt: String = at(0)
    ): JsonNode = graphql(
        """
        mutation(${'$'}projectId: String!, ${'$'}input: SyncImportIssueInput!) {
          syncImportIssue(projectId: ${'$'}projectId, input: ${'$'}input) {
            issueId existed createdComments { index id } link { $LINK_FIELDS }
          }
        }
        """.trimIndent(),
        mapOf(
            "projectId" to fixture.imsProjectId,
            "input" to mapOf(
                "nativeId" to nativeId, "nativeNumber" to "1", "nativeUrl" to "https://testims.example.org/i/$nativeId",
                "origin" to "testims:$host:issue:$nativeId", "decision" to "NEW_ORIGINAL",
                "createdAt" to createdAt, "authorImsUserId" to author, "title" to title, "body" to "Body $nativeId",
                "open" to true, "changes" to changes, "base" to mapOf("title" to title)
            )
        )
    ).path("syncImportIssue")

    private fun applyChanges(issueId: String, fixture: Fixture, changes: List<Map<String, Any?>>): JsonNode = graphql(
        """
        mutation(${'$'}issueId: String!, ${'$'}projectId: String!, ${'$'}changes: [SyncIncomingChangeInput!]!) {
          syncApplyChanges(issueId: ${'$'}issueId, projectId: ${'$'}projectId, changes: ${'$'}changes) {
            sequence createdComments { index id }
          }
        }
        """.trimIndent(), mapOf("issueId" to issueId, "projectId" to fixture.imsProjectId, "changes" to changes)
    ).path("syncApplyChanges")

    private fun snapshot(issueId: String): JsonNode = graphql(
        "query(${'$'}id: String!) { syncIssueSnapshot(issueId: ${'$'}id) { $SNAPSHOT_FIELDS } }", mapOf("id" to issueId)
    ).path("syncIssueSnapshot")

    private fun changes(fixture: Fixture, after: Long, limit: Int = 100): JsonNode = graphql(
        """
        query(${'$'}p: String!, ${'$'}after: Long!, ${'$'}limit: Int!) {
          syncChanges(projectId: ${'$'}p, afterSequence: ${'$'}after, limit: ${'$'}limit) {
            items { issueId sequence deleted } lastSequence hasMore
          }
        }
        """.trimIndent(), mapOf("p" to fixture.imsProjectId, "after" to after, "limit" to limit)
    ).path("syncChanges")

    private fun JsonNode.strings(): List<String> = (0 until size()).map { get(it).asString() }

    @Test
    fun `requests without or with a wrong token are rejected`() {
        assertHasErrors(graphqlRaw("{ syncInstance { instanceId } }", token = null))
        assertHasErrors(graphqlRaw("{ syncInstance { instanceId } }", token = "wrong"))
        val first = graphql("{ syncInstance { instanceId name } }").path("syncInstance")
        val second = graphql("{ syncInstance { instanceId name } }").path("syncInstance")
        assertEquals(first.path("instanceId").asString(), second.path("instanceId").asString())
        assertEquals("test-instance", first.path("name").asString())
    }

    @Test
    fun `api token is required`() {
        assertFailsWith<IllegalArgumentException> { GropiusSyncApiConfigurationProperties(apiToken = null) }
        assertFailsWith<IllegalArgumentException> { GropiusSyncApiConfigurationProperties(apiToken = " ") }
    }

    @Test
    fun `ensureTemplates is idempotent, updates compatibly and versions incompatible changes`() {
        val type = "tplims" + java.util.UUID.randomUUID().toString().take(6)
        val created = ensureTemplates(type)
        assertTrue(created.path("created").asBoolean())
        val again = ensureTemplates(type)
        assertFalse(again.path("created").asBoolean())
        assertFalse(again.path("updated").asBoolean())
        assertEquals(created.path("imsTemplateId").asString(), again.path("imsTemplateId").asString())
        val updated = ensureTemplates(type, mapOf("extra" to """{"nullable":true,"type":"string"}"""))
        assertTrue(updated.path("updated").asBoolean())
        assertEquals(created.path("imsTemplateId").asString(), updated.path("imsTemplateId").asString())
        val versioned = ensureTemplates(type, mapOf("extra" to """{"type":"int32"}"""))
        assertTrue(versioned.path("created").asBoolean())
        assertNotEquals(created.path("imsTemplateId").asString(), versioned.path("imsTemplateId").asString())
    }

    @Test
    fun `listProjects returns projects of the registered type`() {
        val fixture = createFixture()
        val projects = graphql(
            "{ syncProjects(imsType: \"testims\") { projectId imsId imsType trackableId name imsFields projectFields } }"
        ).path("syncProjects")
        val project = (0 until projects.size()).map { projects[it] }
            .single { it.path("projectId").asString() == fixture.imsProjectId }
        assertEquals(fixture.imsId, project.path("imsId").asString())
        assertEquals(fixture.trackableId, project.path("trackableId").asString())
        assertEquals("https://testims.example.org", project.path("imsFields").path("testims-url").asString())
        assertTrue(project.path("projectFields").path("project").asString().startsWith("owner/repo-"))
        assertHasErrors(graphqlRaw("{ syncChanges(projectId: \"nope\", afterSequence: 0, limit: 1) { lastSequence } }"))
    }

    @Test
    fun `import with history uses historical timestamps and IMSUser authors`() {
        val fixture = createFixture()
        val alice = ensureUser(fixture, "1", "alice")
        val bob = ensureUser(fixture, "2", "bob")
        val result = importIssue(
            fixture, "100", alice, title = "Original", changes = listOf(
                change("title", at(2), bob, "title" to "Renamed"),
                change("labelAdded", at(1), alice, "name" to "bug", "color" to "ff0000"),
                commentAdded(at(3), bob, "c1", "First comment"),
                change("state", at(4), alice, "open" to false),
                change("assigneeAdded", at(1), alice, "assigneeImsUserId" to bob)
            )
        )
        assertFalse(result.path("existed").asBoolean())
        val issueId = result.path("issueId").asString()
        assertEquals("ISSUE", result.path("link").path("kind").asString())
        assertEquals("100", result.path("link").path("nativeId").asString())
        assertEquals("Original", result.path("link").path("base").path("title").asString())
        val created = result.path("createdComments")
        assertEquals(1, created.size())
        assertEquals(2, created[0].path("index").asInt())

        val snap = snapshot(issueId)
        assertEquals("testims:$host:issue:100", snap.path("origin").asString())
        assertEquals("IMPORTED", snap.path("provenance").path("kind").asString())
        assertEquals(fixture.imsProjectId, snap.path("provenance").path("projectId").asString())
        assertEquals("IMS_USER", snap.path("author").path("kind").asString())
        assertEquals("1", snap.path("author").path("nativeUserId").asString())
        // decisions-r4 §3: the IMS of an IMS user, named in attribution lines
        assertTrue(snap.path("author").path("imsName").asString().startsWith("IMS "), snap.path("author").toString())
        assertEquals(t0.toInstant(), OffsetDateTime.parse(snap.path("createdAt").asString()).toInstant())
        assertEquals("Renamed", snap.path("title").path("value").asString())
        assertEquals("2", snap.path("title").path("actor").path("nativeUserId").asString())
        assertEquals(t0.plusHours(2).toInstant(), OffsetDateTime.parse(snap.path("title").path("changedAt").asString()).toInstant())
        assertFalse(snap.path("open").path("value").asBoolean())
        assertEquals(listOf("bug"), (0 until snap.path("labels").size()).map { snap.path("labels")[it].path("name").asString() })
        assertEquals("ff0000", snap.path("labels")[0].path("color").asString())
        assertEquals("2", snap.path("assignees")[0].path("actor").path("nativeUserId").asString())
        val comment = snap.path("comments")[0]
        assertEquals("First comment", comment.path("body").asString())
        assertEquals("testims:$host:comment:c1", comment.path("origin").asString())
        assertEquals("IMPORTED", comment.path("provenance").path("kind").asString())
        assertEquals(listOf(fixture.trackableId), snap.path("trackableIds").strings())

        val commentLink = graphql(
            "query(${'$'}p: String!) { syncLinkByNative(projectId: ${'$'}p, kind: COMMENT, nativeId: \"c1\") { $LINK_FIELDS } }",
            mapOf("p" to fixture.imsProjectId)
        ).path("syncLinkByNative")
        assertEquals(comment.path("id").asString(), commentLink.path("nodeId").asString())
        assertEquals(issueId, commentLink.path("issueNodeId").asString())

        // families
        assertEquals(issueId, graphql("{ syncIssueByOrigin(origin: \"testims:$host:issue:100\") }").path("syncIssueByOrigin").asString())
        assertEquals(
            comment.path("id").asString(),
            graphql("{ syncCommentByOrigin(issueId: \"$issueId\", origin: \"testims:$host:comment:c1\") }")
                .path("syncCommentByOrigin").asString()
        )
        graphql("mutation { syncAddOriginAlias(issueId: \"$issueId\", origin: \"other:$host:issue:9\") }")
        assertEquals(issueId, graphql("{ syncIssueByOrigin(origin: \"other:$host:issue:9\") }").path("syncIssueByOrigin").asString())
        assertEquals(listOf("other:$host:issue:9"), snapshot(issueId).path("originAliases").strings())

        // IMSIssue is visible to the public API
        val count = inTransaction {
            issueRepository.findById(issueId).awaitSingle().imsIssues().size
        }
        assertEquals(1, count)
    }

    @Test
    fun `import is idempotent and links are unique per native id`() {
        val fixture = createFixture()
        val alice = ensureUser(fixture, "1", "alice")
        val first = importIssue(fixture, "200", alice)
        val second = importIssue(fixture, "200", alice)
        assertTrue(second.path("existed").asBoolean())
        assertEquals(first.path("issueId").asString(), second.path("issueId").asString())
        val issueId = first.path("issueId").asString()

        // comment replay is idempotent
        val c1 = applyChanges(issueId, fixture, listOf(commentAdded(at(1), alice, "c200", "hi")))
        val c2 = applyChanges(issueId, fixture, listOf(commentAdded(at(1), alice, "c200", "hi")))
        assertEquals(c1.path("createdComments")[0].path("id").asString(), c2.path("createdComments")[0].path("id").asString())
        assertEquals(1, snapshot(issueId).path("comments").size())

        val link = mapOf(
            "projectId" to fixture.imsProjectId, "kind" to "ISSUE", "nodeId" to issueId, "nativeId" to "200",
            "nativeNumber" to "7", "origin" to "testims:$host:issue:200", "owned" to true,
            "decision" to "KNOWN_LINK", "base" to mapOf("x" to 1), "path" to listOf("a", "b"), "hops" to 2
        )
        val upsert = """
            mutation(${'$'}link: SyncLinkInput!) { syncUpsertLink(link: ${'$'}link) { $LINK_FIELDS } }
        """.trimIndent()
        val l1 = graphql(upsert, mapOf("link" to link)).path("syncUpsertLink")
        val l2 = graphql(upsert, mapOf("link" to link + ("state" to "HELD"))).path("syncUpsertLink")
        assertEquals(first.path("link").path("id").asString(), l1.path("id").asString())
        assertEquals(l1.path("id").asString(), l2.path("id").asString())
        assertEquals("HELD", l2.path("state").asString())
        assertEquals("7", l2.path("nativeNumber").asString())
        assertEquals(listOf("a", "b"), l2.path("path").strings())
        assertEquals(1, l2.path("base").path("x").asInt())
        val byNode = graphql("{ syncLinksByNode(nodeId: \"$issueId\") { id } }").path("syncLinksByNode")
        assertEquals(1, byNode.size())
        val byOrigin = graphql(
            "query(${'$'}p: String!) { syncLinksByOrigin(projectId: ${'$'}p, origin: \"testims:$host:issue:200\") { id } }",
            mapOf("p" to fixture.imsProjectId)
        ).path("syncLinksByOrigin")
        assertEquals(1, byOrigin.size())
    }

    @Test
    fun `back-dated insertion recomputes derived state by folding the timeline`() {
        val fixture = createFixture()
        val alice = ensureUser(fixture, "1", "alice")
        val issueId = importIssue(fixture, "300", alice, title = "A").path("issueId").asString()

        applyChanges(issueId, fixture, listOf(change("title", at(3), alice, "title" to "C")))
        applyChanges(issueId, fixture, listOf(change("title", at(1), alice, "title" to "B")))
        var snap = snapshot(issueId)
        assertEquals("C", snap.path("title").path("value").asString())
        assertEquals(t0.plusHours(3).toInstant(), OffsetDateTime.parse(snap.path("title").path("changedAt").asString()).toInstant())
        // old-title chain is consistent: A -> B -> C
        val chain = inTransaction {
            issueRepository.findById(issueId).awaitSingle().timelineItems()
                .filterIsInstance<gropius.model.issue.timeline.TitleChangedEvent>().sortedBy { it.createdAt }
                .map { it.oldTitle to it.newTitle }
        }
        assertEquals(listOf("A" to "B", "B" to "C"), chain)

        // a later change wins, regardless of insertion order
        applyChanges(issueId, fixture, listOf(change("title", at(5), alice, "title" to "E")))
        applyChanges(issueId, fixture, listOf(change("title", at(4), alice, "title" to "D")))
        assertEquals("E", snapshot(issueId).path("title").path("value").asString())

        // state: closed at 6, back-dated reopen at 5 -> closed; reopen at 7 -> open
        applyChanges(issueId, fixture, listOf(change("state", at(6), alice, "open" to false)))
        applyChanges(issueId, fixture, listOf(change("state", at(5), alice, "open" to true)))
        assertFalse(snapshot(issueId).path("open").path("value").asBoolean())
        applyChanges(issueId, fixture, listOf(change("state", at(7), alice, "open" to true)))
        assertTrue(snapshot(issueId).path("open").path("value").asBoolean())

        // labels: removed at 3, back-dated add at 2 -> not present; add at 4 -> present
        applyChanges(issueId, fixture, listOf(change("labelAdded", at(1), alice, "name" to "x")))
        applyChanges(issueId, fixture, listOf(change("labelRemoved", at(3), alice, "name" to "x")))
        applyChanges(issueId, fixture, listOf(change("labelAdded", at(2), alice, "name" to "x")))
        assertEquals(0, snapshot(issueId).path("labels").size())
        applyChanges(issueId, fixture, listOf(change("labelAdded", at(4), alice, "name" to "x")))
        snap = snapshot(issueId)
        assertEquals(1, snap.path("labels").size())
        assertEquals(t0.plusHours(4).toInstant(), OffsetDateTime.parse(snap.path("labels")[0].path("addedAt").asString()).toInstant())

        // assignees: assigned at 1, unassigned at 3 (applied in one batch in reverse order)
        applyChanges(
            issueId, fixture, listOf(
                change("assigneeRemoved", at(3), alice, "assigneeImsUserId" to alice),
                change("assigneeAdded", at(1), alice, "assigneeImsUserId" to alice)
            )
        )
        assertEquals(0, snapshot(issueId).path("assignees").size())

        // body edits: LWW by timestamp
        applyChanges(issueId, fixture, listOf(change("body", at(5), alice, "body" to "new body")))
        applyChanges(issueId, fixture, listOf(change("body", at(4), alice, "body" to "older body")))
        snap = snapshot(issueId)
        assertEquals("new body", snap.path("body").path("value").asString())
        assertEquals("IMPORTED", snap.path("body").path("provenance").path("kind").asString())

        // comment edit (LWW) and soft delete
        val commentId = applyChanges(issueId, fixture, listOf(commentAdded(at(1), alice, "c300", "v1")))
            .path("createdComments")[0].path("id").asString()
        applyChanges(issueId, fixture, listOf(change("commentEdited", at(3), alice, "commentId" to commentId, "body" to "v3")))
        applyChanges(issueId, fixture, listOf(change("commentEdited", at(2), alice, "commentId" to commentId, "body" to "v2")))
        val comment = snapshot(issueId).path("comments")[0]
        assertEquals("v3", comment.path("body").asString())
        assertEquals(t0.plusHours(3).toInstant(), OffsetDateTime.parse(comment.path("bodyEditedAt").asString()).toInstant())
        applyChanges(issueId, fixture, listOf(change("commentDeleted", at(4), alice, "commentId" to commentId)))
        val deleted = snapshot(issueId).path("comments")[0]
        assertTrue(deleted.path("deleted").asBoolean())
        assertEquals("", deleted.path("body").asString())
    }

    @Test
    fun `on equal timestamps the LOCAL change wins the fold and the snapshot`() {
        val fixture = createFixture()
        val alice = ensureUser(fixture, "1", "alice")
        val issueId = importIssue(fixture, "350", alice, title = "A").path("issueId").asString()
        inTransaction { issueService.changeIssueTitle(fixture.admin, ChangeIssueTitleInput(id(issueId), "local")) }
        val tie = "2022-06-01T12:00:00Z"
        // move the LOCAL title change to a fixed time, then insert an IMPORTED change with exactly that time
        runBlocking {
            neo4jClient.query(
                "MATCH (:Issue {id: ${'$'}id})-[:TIMELINE]->(e:TitleChangedEvent) WHERE e.provenanceKind IS NULL " +
                        "SET e.createdAt = datetime(${'$'}tie), e.lastModifiedAt = datetime(${'$'}tie)"
            ).bind(issueId).to("id").bind(tie).to("tie").run().awaitSingle()
        }
        applyChanges(issueId, fixture, listOf(change("title", tie, alice, "title" to "imported")))
        var title = snapshot(issueId).path("title")
        assertEquals("local", title.path("value").asString())
        assertEquals("LOCAL", title.path("provenance").path("kind").asString())
        val chain = inTransaction {
            issueRepository.findById(issueId).awaitSingle().timelineItems()
                .filterIsInstance<gropius.model.issue.timeline.TitleChangedEvent>()
                .sortedWith(gropius.apisync.service.SyncTimelineOrder).map { it.oldTitle to it.newTitle }
        }
        assertEquals(listOf("A" to "imported", "imported" to "local"), chain)
        // a later imported change still wins
        applyChanges(issueId, fixture, listOf(change("title", "2022-06-01T12:00:01Z", alice, "title" to "later")))
        title = snapshot(issueId).path("title")
        assertEquals("later", title.path("value").asString())
        assertEquals("IMPORTED", title.path("provenance").path("kind").asString())
    }

    @Test
    fun `change feed is ordered by sequence and reports back-dated inserts, local changes and deletions`() {
        val fixture = createFixture()
        val alice = ensureUser(fixture, "1", "alice")
        val i1 = importIssue(fixture, "401", alice).path("issueId").asString()
        val i2 = importIssue(fixture, "402", alice).path("issueId").asString()
        val all = changes(fixture, 0)
        assertEquals(listOf(i1, i2), (0 until all.path("items").size()).map { all.path("items")[it].path("issueId").asString() })
        assertFalse(all.path("hasMore").asBoolean())
        val cursor = all.path("lastSequence").asLong()
        assertEquals(0, changes(fixture, cursor).path("items").size())

        // paging
        val page = changes(fixture, 0, 1)
        assertEquals(1, page.path("items").size())
        assertTrue(page.path("hasMore").asBoolean())

        // back-dated insert into i1 (dated 2019, before everything)
        val seq = applyChanges(i1, fixture, listOf(change("labelAdded", "2019-01-01T00:00:00Z", alice, "name" to "old")))
            .path("sequence").asLong()
        assertTrue(seq > cursor)
        var page2 = changes(fixture, cursor)
        assertEquals(listOf(i1), (0 until page2.path("items").size()).map { page2.path("items")[it].path("issueId").asString() })
        assertEquals(seq, page2.path("lastSequence").asLong())
        val cursor2 = page2.path("lastSequence").asLong()

        // LOCAL change through core (as api-public would do it), in a transaction
        inTransaction {
            issueService.changeIssueTitle(fixture.admin, ChangeIssueTitleInput(id(i2), "local title"))
        }
        page2 = changes(fixture, cursor2)
        assertEquals(listOf(i2), (0 until page2.path("items").size()).map { page2.path("items")[it].path("issueId").asString() })
        val cursor3 = page2.path("lastSequence").asLong()
        val title = snapshot(i2).path("title")
        assertEquals("local title", title.path("value").asString())
        assertEquals("LOCAL", title.path("provenance").path("kind").asString())
        assertEquals("GROPIUS_USER", title.path("actor").path("kind").asString())
        assertEquals(cursor3, snapshot(i2).path("sequence").asLong())

        // hard delete -> tombstone in the feed, link tombstoned
        inTransaction { issueService.deleteIssue(fixture.admin, DeleteNodeInput(id(i1))) }
        page2 = changes(fixture, cursor3)
        assertEquals(1, page2.path("items").size())
        assertEquals(i1, page2.path("items")[0].path("issueId").asString())
        assertTrue(page2.path("items")[0].path("deleted").asBoolean())
        assertTrue(snapshot(i1).isNull)
        val link = graphql(
            "query(${'$'}p: String!) { syncLinkByNative(projectId: ${'$'}p, kind: ISSUE, nativeId: \"401\") { state } }",
            mapOf("p" to fixture.imsProjectId)
        ).path("syncLinkByNative")
        assertEquals("TOMBSTONE", link.path("state").asString())
        // re-import after tombstone does not recreate
        assertTrue(importIssue(fixture, "401", alice).path("existed").asBoolean())
    }

    @Test
    fun `state is compare-and-set`() {
        val fixture = createFixture()
        val set = """
            mutation(${'$'}p: String!, ${'$'}v: String!, ${'$'}e: String) {
              syncSetState(projectId: ${'$'}p, key: "cursor", value: ${'$'}v, expected: ${'$'}e)
            }
        """.trimIndent()
        val get = "query(${'$'}p: String!) { syncState(projectId: ${'$'}p, key: \"cursor\") }"
        val p = fixture.imsProjectId
        assertTrue(graphql(get, mapOf("p" to p)).path("syncState").isNull)
        assertTrue(graphql(set, mapOf("p" to p, "v" to "1", "e" to null)).path("syncSetState").asBoolean())
        assertFalse(graphql(set, mapOf("p" to p, "v" to "2", "e" to null)).path("syncSetState").asBoolean())
        assertFalse(graphql(set, mapOf("p" to p, "v" to "2", "e" to "0")).path("syncSetState").asBoolean())
        assertTrue(graphql(set, mapOf("p" to p, "v" to "2", "e" to "1")).path("syncSetState").asBoolean())
        assertEquals("2", graphql(get, mapOf("p" to p)).path("syncState").asString())
    }

    @Test
    fun `sync status keeps the last error after recovery and reads the old status format`() {
        val fixture = createFixture()
        val p = fixture.imsProjectId
        val set = """
            mutation(${'$'}p: String!, ${'$'}v: String!, ${'$'}e: String) {
              syncSetState(projectId: ${'$'}p, key: "status", value: ${'$'}v, expected: ${'$'}e)
            }
        """.trimIndent()
        fun status() = runBlocking { syncReadService.status(p) }
        val empty = status()
        assertNull(empty.lastCycleAt)
        assertNull(empty.lastSuccessAt)
        assertFalse(empty.failing)
        // old format (engine before 2026-12): lastError set = the last cycle failed
        val oldFailed = """{"lastCycleAt":"2026-01-01T10:00:00Z","lastError":"boom","lastErrorAt":"2026-01-01T10:00:00Z"}"""
        assertTrue(graphql(set, mapOf("p" to p, "v" to oldFailed, "e" to null)).path("syncSetState").asBoolean())
        status().let {
            assertTrue(it.failing)
            assertEquals(1, it.consecutiveFailures)
            assertEquals("boom", it.lastError)
            assertNull(it.lastSuccessAt)
        }
        val oldOk = """{"lastCycleAt":"2026-01-01T11:00:00Z","lastError":null,"lastErrorAt":null}"""
        assertTrue(graphql(set, mapOf("p" to p, "v" to oldOk, "e" to oldFailed)).path("syncSetState").asBoolean())
        status().let {
            assertFalse(it.failing)
            assertEquals(OffsetDateTime.parse("2026-01-01T11:00:00Z"), it.lastSuccessAt)
        }
        // new format: recovered, the last error is kept
        val recovered = """{"lastCycleAt":"2026-01-02T10:00:00Z","lastError":"boom","lastErrorAt":"2026-01-02T09:00:00Z",
            "lastSuccessAt":"2026-01-02T10:00:00Z","consecutiveFailures":0}"""
        assertTrue(graphql(set, mapOf("p" to p, "v" to recovered, "e" to oldOk)).path("syncSetState").asBoolean())
        status().let {
            assertFalse(it.failing)
            assertEquals(0, it.consecutiveFailures)
            assertEquals("boom", it.lastError)
            assertEquals(OffsetDateTime.parse("2026-01-02T09:00:00Z"), it.lastErrorAt)
            assertEquals(OffsetDateTime.parse("2026-01-02T10:00:00Z"), it.lastSuccessAt)
        }
        val failing = """{"lastCycleAt":"2026-01-02T12:00:00Z","lastError":"down","lastErrorAt":"2026-01-02T12:00:00Z",
            "lastSuccessAt":"2026-01-02T10:00:00Z","consecutiveFailures":3}"""
        assertTrue(graphql(set, mapOf("p" to p, "v" to failing, "e" to recovered)).path("syncSetState").asBoolean())
        status().let {
            assertTrue(it.failing)
            assertEquals(3, it.consecutiveFailures)
            assertEquals(OffsetDateTime.parse("2026-01-02T10:00:00Z"), it.lastSuccessAt)
        }
        assertEquals(0, syncReadService.parseStatus("not json").consecutiveFailures)
    }

    @Test
    fun `snapshot reports per-field provenance and local body edits reset it`() {
        val fixture = createFixture()
        val alice = ensureUser(fixture, "1", "alice")
        val issueId = importIssue(fixture, "500", alice).path("issueId").asString()
        var snap = snapshot(issueId)
        assertEquals("IMPORTED", snap.path("title").path("provenance").path("kind").asString())
        assertEquals("500", snap.path("title").path("provenance").path("nativeId").asString())
        assertEquals("IMPORTED", snap.path("body").path("provenance").path("kind").asString())
        assertEquals("IMPORTED", snap.path("open").path("provenance").path("kind").asString())

        val bodyId = inTransaction { issueRepository.findById(issueId).awaitSingle().body().value.rawId!! }
        inTransaction {
            val input = UpdateBodyInput()
            input.id = id(bodyId)
            input.body = OptionalInput.Defined("local body")
            issueService.updateBody(fixture.admin, input)
        }
        snap = snapshot(issueId)
        assertEquals("local body", snap.path("body").path("value").asString())
        assertEquals("LOCAL", snap.path("body").path("provenance").path("kind").asString())
        assertEquals("GROPIUS_USER", snap.path("body").path("actor").path("kind").asString())
        assertEquals("IMPORTED", snap.path("title").path("provenance").path("kind").asString())

        // published to project (LOCAL action)
        inTransaction {
            issueService.publishIssueToIMSProject(
                fixture.admin, PublishIssueToIMSProjectInput(id(issueId), id(fixture.imsProjectId))
            )
        }
        assertEquals(listOf(fixture.imsProjectId), snapshot(issueId).path("publishedTo").strings())
    }

    @Test
    fun `ensureImsUser is idempotent and nativeAccountFor resolves accounts`() {
        val fixture = createFixture()
        val a1 = ensureUser(fixture, "77", "carol")
        val a2 = ensureUser(fixture, "77", "carol2", isBot = true)
        assertEquals(a1, a2)
        val account = graphql(
            """
            query(${'$'}ims: String!, ${'$'}actor: SyncGropiusActorInput!) {
              syncNativeAccountFor(imsId: ${'$'}ims, actor: ${'$'}actor) { id username displayName email isBot avatarUrl nodeId }
            }
            """.trimIndent(), mapOf("ims" to fixture.imsId, "actor" to mapOf("kind" to "IMS_USER", "id" to a1))
        ).path("syncNativeAccountFor")
        assertEquals("77", account.path("id").asString())
        assertEquals("carol2", account.path("username").asString())
        assertTrue(account.path("isBot").asBoolean())
        val none = graphql(
            """
            query(${'$'}ims: String!, ${'$'}actor: SyncGropiusActorInput!) {
              syncNativeAccountFor(imsId: ${'$'}ims, actor: ${'$'}actor) { id }
            }
            """.trimIndent(), mapOf("ims" to fixture.imsId, "actor" to mapOf("kind" to "GROPIUS_USER", "id" to fixture.adminId))
        ).path("syncNativeAccountFor")
        assertTrue(none.isNull)
    }

    @Test
    fun `ensureImsUser adopts IMSUsers created by the login service with only the id field`() {
        val fixture = createFixture()
        val existingId = runBlocking {
            val ims = nodeRepository.findById(fixture.imsId).awaitSingle() as IMS
            val template = ims.template().value.imsUserTemplate().value
            val fields = template.templateFieldSpecifications.keys.associateWith { "null" }.toMutableMap()
            fields["testims_id"] = "4711" // stored as a JSON number, like the login service may store github_id
            val user = IMSUser("login user", "login@example.org", null, null, fields)
            user.template().value = template
            user.ims().value = ims
            nodeRepository.save(user).awaitSingle().rawId!!
        }
        // a different id must not match, and username / display name are never used
        val other = ensureUser(fixture, "4712", "login user")
        assertNotEquals(existingId, other)
        val adopted = ensureUser(fixture, "4711", "dave", isBot = true)
        assertEquals(existingId, adopted)
        assertEquals(adopted, ensureUser(fixture, "4711", "dave"))
        val account = graphql(
            """
            query(${'$'}ims: String!, ${'$'}actor: SyncGropiusActorInput!) {
              syncNativeAccountFor(imsId: ${'$'}ims, actor: ${'$'}actor) { id username email }
            }
            """.trimIndent(), mapOf("ims" to fixture.imsId, "actor" to mapOf("kind" to "IMS_USER", "id" to adopted))
        ).path("syncNativeAccountFor")
        assertEquals("4711", account.path("id").asString())
        assertEquals("dave", account.path("username").asString())
        assertEquals("login@example.org", account.path("email").asString())
    }

    @Test
    fun `pending links are stored without native id, listed, completed and deleted`() {
        val fixture = createFixture()
        val alice = ensureUser(fixture, "1", "alice")
        val issueId = importIssue(fixture, "600", alice).path("issueId").asString()
        val upsert = "mutation(${'$'}link: SyncLinkInput!) { syncUpsertLink(link: ${'$'}link) { $LINK_FIELDS } }"
        val byState = """
            query(${'$'}p: String!, ${'$'}s: SyncLinkState!) { syncLinksByState(projectId: ${'$'}p, state: ${'$'}s) { id nativeId state } }
        """.trimIndent()
        val pending = mapOf(
            "projectId" to fixture.imsProjectId, "kind" to "COMMENT", "nodeId" to commentOn(issueId, fixture, alice),
            "origin" to "gropius:x:comment:1", "owned" to true, "state" to "PENDING", "decision" to "CREATED_BY_EXPORT",
            "fingerprint" to "fp", "meta" to mapOf("intentAt" to "2026-01-01T00:00:00Z")
        )
        val p1 = graphql(upsert, mapOf("link" to pending)).path("syncUpsertLink")
        assertTrue(p1.path("nativeId").isNull)
        assertEquals("PENDING", p1.path("state").asString())
        // idempotent while pending
        val p2 = graphql(upsert, mapOf("link" to pending)).path("syncUpsertLink")
        assertEquals(p1.path("id").asString(), p2.path("id").asString())
        val listed = graphql(byState, mapOf("p" to fixture.imsProjectId, "s" to "PENDING")).path("syncLinksByState")
        assertEquals(listOf(p1.path("id").asString()), (0 until listed.size()).map { listed[it].path("id").asString() })
        // null native id only for PENDING
        assertHasErrors(graphqlRaw(upsert, mapOf("link" to pending + ("state" to "ACTIVE"))))
        // completion keeps the link id
        val done = graphql(upsert, mapOf("link" to pending + mapOf("state" to "ACTIVE", "nativeId" to "n-1")))
            .path("syncUpsertLink")
        assertEquals(p1.path("id").asString(), done.path("id").asString())
        assertEquals("n-1", done.path("nativeId").asString())
        assertEquals(0, graphql(byState, mapOf("p" to fixture.imsProjectId, "s" to "PENDING")).path("syncLinksByState").size())
        // a new intent, then delete it
        val p3 = graphql(upsert, mapOf("link" to pending)).path("syncUpsertLink")
        assertNotEquals(p1.path("id").asString(), p3.path("id").asString())
        val delete = "mutation(${'$'}id: String!) { syncDeleteLink(linkId: ${'$'}id) }"
        assertTrue(graphql(delete, mapOf("id" to p3.path("id").asString())).path("syncDeleteLink").asBoolean())
        assertFalse(graphql(delete, mapOf("id" to p3.path("id").asString())).path("syncDeleteLink").asBoolean())
        assertEquals(0, graphql(byState, mapOf("p" to fixture.imsProjectId, "s" to "PENDING")).path("syncLinksByState").size())
    }

    @Test
    fun `claimed origins are found across all IMSProjects of the instance`() {
        val first = createFixture()
        val second = createFixture()
        val alice = ensureUser(first, "1", "alice")
        val bob = ensureUser(second, "2", "bob")
        val claimed = "testims:$host:issue:real-1"
        val byClaim = "query(${'$'}o: String!) { syncLinksByClaimedOrigin(origin: ${'$'}o) { id projectId nativeId meta } }"
        fun claimants() = graphql(byClaim, mapOf("o" to claimed)).path("syncLinksByClaimedOrigin")
        assertEquals(0, claimants().size())
        // the claiming item, imported in the first project (its own origin, the claim in meta)
        val upsert = "mutation(${'$'}link: SyncLinkInput!) { syncUpsertLink(link: ${'$'}link) { $LINK_FIELDS } }"
        val claimant = importIssue(first, "c-1", alice).path("link")
        graphql(upsert, mapOf("link" to linkInput(claimant, mapOf("claimedOrigin" to claimed, "forwardImported" to true))))
        val found = claimants()
        assertEquals(1, found.size())
        assertEquals(first.imsProjectId, found[0].path("projectId").asString())
        assertEquals("c-1", found[0].path("nativeId").asString())
        // a second claim in another project of the same instance
        val other = importIssue(second, "c-2", bob).path("link")
        graphql(upsert, mapOf("link" to linkInput(other, mapOf("claimedOrigin" to claimed))))
        assertEquals(setOf(first.imsProjectId, second.imsProjectId), (0 until claimants().size()).map { claimants()[it].path("projectId").asString() }.toSet())
        // dropping the claim from meta drops it from the lookup
        graphql(upsert, mapOf("link" to linkInput(other, mapOf("forwardImported" to true))))
        assertEquals(1, claimants().size())
        // links written before the property existed are back-filled
        runBlocking {
            neo4jClient.query("MATCH (l:SyncLink {id: ${'$'}id}) REMOVE l.claimedOrigin")
                .bind(claimant.path("id").asString()).to("id").run().awaitSingle()
        }
        assertEquals(0, claimants().size())
        assertTrue(runBlocking { syncStore.backfillClaimedOrigins() } >= 1)
        assertEquals(1, claimants().size())
    }

    /** The input of syncUpsertLink for an existing link (as returned with LINK_FIELDS), with another meta */
    private fun linkInput(link: JsonNode, meta: Map<String, Any?>): Map<String, Any?> = mapOf(
        "projectId" to link.path("projectId").asString(), "kind" to link.path("kind").asString(),
        "nodeId" to link.path("nodeId").asString(), "nativeId" to link.path("nativeId").asString(),
        "nativeNumber" to link.path("nativeNumber").asString(), "origin" to link.path("origin").asString(),
        "hops" to link.path("hops").asInt(), "owned" to false, "trust" to "UNTRUSTED", "state" to "ACTIVE",
        "decision" to "MARKER_UNTRUSTED", "meta" to meta
    )

    private fun commentOn(issueId: String, fixture: Fixture, actor: String): String =
        applyChanges(issueId, fixture, listOf(commentAdded(at(1), actor, "pc-$issueId", "local-ish comment")))
            .path("createdComments")[0].path("id").asString()

    @Test
    fun `notifications are recorded`() {
        val fixture = createFixture()
        val result = graphql(
            """
            mutation(${'$'}n: SyncNotificationInput!) { syncNotify(notification: ${'$'}n) }
            """.trimIndent(),
            mapOf("n" to mapOf("projectId" to fixture.imsProjectId, "severity" to "WARNING", "code" to "HOP_LIMIT", "message" to "too many hops"))
        )
        assertTrue(result.path("syncNotify").asBoolean())
    }

    @Test
    fun `notifications whose condition is gone are resolved by code, project and issue`() {
        val fixture = createFixture()
        val other = createFixture()
        val alice = ensureUser(fixture, "1", "alice")
        val issueId = importIssue(fixture, "400", alice).path("issueId").asString()
        fun notify(projectId: String, issue: String?, code: String) = graphql(
            "mutation(${'$'}n: SyncNotificationInput!) { syncNotify(notification: ${'$'}n) }",
            mapOf("n" to mapOf("projectId" to projectId, "issueId" to issue, "severity" to "ERROR", "code" to code, "message" to "m"))
        )
        fun resolve(projectId: String, issue: String?, code: String) = graphql(
            "mutation(${'$'}p: String!, ${'$'}i: String, ${'$'}c: String!) { syncResolveNotifications(projectId: ${'$'}p, issueId: ${'$'}i, code: ${'$'}c) }",
            mapOf("p" to projectId, "i" to issue, "c" to code)
        ).path("syncResolveNotifications").asInt()
        fun open(projectId: String) = runBlocking {
            syncReadService.notifications(null, projectId, false, 100, null).map { it.code to it.issueId }.sortedBy { it.toString() }
        }
        notify(fixture.imsProjectId, null, "AUTH_FAILED")
        notify(fixture.imsProjectId, null, "AUTH_FAILED")
        notify(fixture.imsProjectId, issueId, "AUTH_FAILED")
        notify(fixture.imsProjectId, issueId, "UNTRUSTED_COMMENTS_HELD")
        notify(fixture.imsProjectId, null, "CONFIG_INVALID")
        notify(other.imsProjectId, null, "AUTH_FAILED")

        assertEquals(2, resolve(fixture.imsProjectId, null, "AUTH_FAILED"))
        assertEquals(0, resolve(fixture.imsProjectId, null, "AUTH_FAILED"), "already resolved")
        assertEquals(1, resolve(fixture.imsProjectId, issueId, "UNTRUSTED_COMMENTS_HELD"))
        assertEquals(
            listOf("AUTH_FAILED" to issueId, "CONFIG_INVALID" to null).sortedBy { it.toString() }, open(fixture.imsProjectId)
        )
        assertEquals(listOf("AUTH_FAILED" to null), open(other.imsProjectId), "other projects untouched")
        val resolved = runBlocking { syncReadService.notifications(null, fixture.imsProjectId, true, 100, null) }
            .filter { it.acknowledgedAt != null }
        assertEquals(3, resolved.size)
        assertTrue(resolved.all { it.acknowledgedById == null }, "resolved by the sync, not by a user")
    }

    /**
     * Turns data of the new sync into data as the old sync left it: legacy templates (old field layout), no links,
     * no origins / provenance, IMSIssue with numeric id / number
     */
    private fun legacize(fixture: Fixture, legacyTemplateId: String, issueId: String, nativeId: Int) = runBlocking {
        suspend fun switch(match: String, templateMatch: String, fields: Map<String, String>) = neo4jClient.query(
            """
            $match
            MATCH (t:IMSTemplate {id: ${'$'}tid})$templateMatch
            OPTIONAL MATCH (:BaseTemplate)-[r:USED_IN]->(n)
            DELETE r
            WITH DISTINCT n, nt
            CREATE (nt)-[:USED_IN]->(n)
            WITH n
            FOREACH (k IN [k IN keys(n) WHERE k STARTS WITH 'templatedFields.'] | SET n[k] = null)
            SET n += ${'$'}fields
            """.trimIndent()
        ).bindAll(
            mapOf("ims" to fixture.imsId, "p" to fixture.imsProjectId, "tid" to legacyTemplateId,
                "fields" to fields.mapKeys { "templatedFields." + it.key })
        ).run().awaitSingle()
        switch("MATCH (n:IMS {id: ${'$'}ims})", " WITH n, t AS nt", mapOf(
            "graphql-url" to "\"https://$host/api/graphql\"", "read-user" to "null",
            "default-type" to "null", "default-template" to "\"${fixture.issueTemplateId}\""
        ))
        switch("MATCH (n:IMSProject {id: ${'$'}p})", "--(nt:IMSProjectTemplate)", mapOf(
            "repo" to """{"owner":"octo","repo":"legacy"}""", "default-type" to "null", "default-template" to "null"
        ))
        switch("MATCH (:IMS {id: ${'$'}ims})-[:USER]->(n:IMSUser)", "--(nt:IMSUserTemplate)", mapOf(
            "github_id" to "1", "github_node_id" to "\"MDQ6VXNlcjE=\""
        ))
        switch("MATCH (n:IMSIssue)-[:PROJECT]->(:IMSProject {id: ${'$'}p})", "--(nt:IMSIssueTemplate)", mapOf(
            "url" to "\"https://$host/octo/legacy/issues/7\"", "id" to "$nativeId", "number" to "7",
            "last-notification" to "null"
        ))
        neo4jClient.query(
            """
            MATCH (l:SyncLink {projectId: ${'$'}p}) DETACH DELETE l
            WITH count(*) AS c
            MATCH (i:Issue {id: ${'$'}issue})
            OPTIONAL MATCH (i)-[r:IMPORTED_FROM]->()
            DELETE r
            WITH DISTINCT i
            SET i.origin = null, i.provenanceKind = null, i.provenanceProjectId = null, i.provenanceNativeId = null,
                i.provenanceHops = null
            WITH i
            MATCH (i)-[:TIMELINE]->(x:TimelineItem)
            SET x.provenanceKind = null, x.provenanceProjectId = null, x.provenanceHops = null, x.origin = null,
                x.bodyProvenanceKind = null, x.bodyProvenanceProjectId = null, x.bodyProvenanceHops = null
            """.trimIndent()
        ).bindAll(mapOf("p" to fixture.imsProjectId, "issue" to issueId)).run().awaitSingle()
    }

    @Test
    fun `legacy IMS is migrated to the new templates and IMSIssues become ACTIVE links, idempotently`() {
        val type = "mig" + java.util.UUID.randomUUID().toString().take(6)
        val fixture = createFixture(type)
        val alice = ensureUser(fixture, "1", "alice")
        val issueId = importIssue(fixture, "12345", alice).path("issueId").asString()
        val commentId = commentOn(issueId, fixture, alice)
        val legacy = graphql(
            """
            mutation(${'$'}spec: SyncImsTemplateSpecInput!) { syncEnsureTemplates(spec: ${'$'}spec) { imsTemplateId } }
            """.trimIndent(),
            mapOf("spec" to mapOf(
                "imsType" to "legacy-$type", "name" to "Github", "description" to "old sync",
                "imsFields" to mapOf(
                    "graphql-url" to """{"type":"string"}""", "read-user" to """{"nullable":true,"type":"string"}""",
                    "default-type" to """{"nullable":true,"type":"string"}""",
                    "default-template" to """{"nullable":true,"type":"string"}"""
                ),
                "imsProjectFields" to mapOf(
                    "repo" to """{"properties":{"owner":{"type":"string"},"repo":{"type":"string"}}}""",
                    "default-type" to """{"nullable":true,"type":"string"}""",
                    "default-template" to """{"nullable":true,"type":"string"}"""
                ),
                "imsIssueFields" to mapOf(
                    "url" to """{"type":"string"}""", "id" to """{"type":"int32"}""", "number" to """{"type":"int32"}""",
                    "last-notification" to """{"nullable":true,"properties":{"title":{"type":"string"},"content":{"type":"string"}}}"""
                ),
                "imsUserFields" to mapOf(
                    "github_id" to """{"nullable":true,"type":"int32"}""", "github_node_id" to """{"nullable":true,"type":"string"}"""
                )
            ))
        ).path("syncEnsureTemplates").path("imsTemplateId").asString()
        legacize(fixture, legacy, issueId, 12345)
        assertEquals(0, graphql(
            "query(${'$'}p: String!) { syncLinksByState(projectId: ${'$'}p, state: ACTIVE) { id } }",
            mapOf("p" to fixture.imsProjectId)
        ).path("syncLinksByState").size())

        val migrate = """
            mutation(${'$'}ims: String!, ${'$'}type: String!) {
              syncMigrateLegacyIms(imsId: ${'$'}ims, imsType: ${'$'}type, templateId: null) {
                switchedNodes createdLinks existingLinks messages
              }
            }
        """.trimIndent()
        assertHasErrors(graphqlRaw(migrate, mapOf("ims" to fixture.imsId, "type" to type)))
        val first = graphql(migrate, mapOf("ims" to fixture.imsId, "type" to type), ADMIN_TOKEN).path("syncMigrateLegacyIms")
        assertEquals(4, first.path("switchedNodes").asInt(), first.toString())
        assertEquals(1, first.path("createdLinks").asInt(), first.toString())

        val projects = graphql(
            "{ syncProjects(imsType: \"$type\") { projectId imsFields projectFields } }"
        ).path("syncProjects")
        val project = (0 until projects.size()).map { projects[it] }.single { it.path("projectId").asString() == fixture.imsProjectId }
        assertEquals("octo/legacy", project.path("projectFields").path("project").asString())
        assertEquals("https://$host", project.path("imsFields").path("$type-url").asString())

        val links = graphql(
            "query(${'$'}p: String!) { syncLinksByState(projectId: ${'$'}p, state: ACTIVE) { $LINK_FIELDS } }",
            mapOf("p" to fixture.imsProjectId)
        ).path("syncLinksByState")
        assertEquals(1, links.size())
        val link = links[0]
        val origin = "$type:$host:issue:12345"
        assertEquals(issueId, link.path("nodeId").asString())
        assertEquals("12345", link.path("nativeId").asString())
        assertEquals("7", link.path("nativeNumber").asString())
        assertEquals(origin, link.path("origin").asString())
        assertFalse(link.path("owned").asBoolean())
        assertEquals("TRUSTED", link.path("trust").asString())
        assertEquals("KNOWN_LINK", link.path("decision").asString())
        assertEquals(0, link.path("base").size())
        assertEquals("ims-issue", link.path("meta").path("migratedFrom").asString())
        val snap = snapshot(issueId)
        assertEquals(origin, snap.path("origin").asString())
        assertEquals("IMPORTED", snap.path("provenance").path("kind").asString())

        val again = graphql(migrate, mapOf("ims" to fixture.imsId, "type" to type), ADMIN_TOKEN).path("syncMigrateLegacyIms")
        assertEquals(0, again.path("switchedNodes").asInt())
        assertEquals(0, again.path("createdLinks").asInt())
        assertEquals(1, again.path("existingLinks").asInt())

        val importLegacy = """
            mutation(${'$'}p: String!, ${'$'}links: [SyncLegacyLinkInput!]!) {
              syncImportLegacyLinks(projectId: ${'$'}p, links: ${'$'}links) { createdLinks existingLinks messages }
            }
        """.trimIndent()
        val legacyLinks = listOf(mapOf(
            "issueId" to issueId, "nativeId" to "12345", "nativeNumber" to "7",
            "comments" to listOf(mapOf("commentId" to commentId, "nativeId" to "c-900"))
        ))
        assertHasErrors(graphqlRaw(importLegacy, mapOf("p" to fixture.imsProjectId, "links" to legacyLinks)))
        val imported = graphql(importLegacy, mapOf("p" to fixture.imsProjectId, "links" to legacyLinks), ADMIN_TOKEN).path("syncImportLegacyLinks")
        assertEquals(1, imported.path("createdLinks").asInt(), imported.toString())
        assertEquals(1, imported.path("existingLinks").asInt())
        val importedAgain = graphql(importLegacy, mapOf("p" to fixture.imsProjectId, "links" to legacyLinks), ADMIN_TOKEN).path("syncImportLegacyLinks")
        assertEquals(0, importedAgain.path("createdLinks").asInt())
        assertEquals(2, importedAgain.path("existingLinks").asInt())
        val commentLink = graphql(
            "query(${'$'}p: String!) { syncLinksByState(projectId: ${'$'}p, state: ACTIVE) { kind nodeId issueNodeId nativeIssueId origin } }",
            mapOf("p" to fixture.imsProjectId)
        ).path("syncLinksByState").let { l -> (0 until l.size()).map { l[it] } }.single { it.path("kind").asString() == "COMMENT" }
        assertEquals(commentId, commentLink.path("nodeId").asString())
        assertEquals(issueId, commentLink.path("issueNodeId").asString())
        assertEquals("12345", commentLink.path("nativeIssueId").asString())
        assertEquals("$type:$host:comment:c-900", commentLink.path("origin").asString())
    }

    companion object {
        const val LINK_FIELDS = "id projectId kind nodeId issueNodeId nativeId nativeNumber nativeUrl nativeIssueId " +
                "origin path hops owned trust state decision fingerprint base nativeAuthorIsBot nativeCreatedAt " +
                "lastSyncedAt meta"
        private const val ACTOR = "kind id username displayName imsId nativeUserId isBot imsName"
        private const val PROV = "kind projectId nativeId hops"
        const val SNAPSHOT_FIELDS = "id origin originAliases provenance { $PROV } author { $ACTOR } createdAt " +
                "title { value changedAt provenance { $PROV } actor { $ACTOR } } " +
                "body { value changedAt provenance { $PROV } actor { $ACTOR } } " +
                "open { value changedAt provenance { $PROV } actor { $ACTOR } } " +
                "labels { name color description addedAt provenance { $PROV } } " +
                "assignees { actor { $ACTOR } assignedAt provenance { $PROV } } " +
                "comments { id origin body author { $ACTOR } createdAt bodyEditedAt provenance { $PROV } bodyProvenance { $PROV } deleted } " +
                "publishedTo trackableIds sequence deleted"
    }
}
