package gropius.apisync

import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.neo4j.core.ReactiveNeo4jClient
import tools.jackson.databind.JsonNode
import java.util.*
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Migration mutations for the cohort sync (WP1c): an IMS of upstream's sync-ipraktikum (legacy templates and fields,
 * no links) is moved to the new sync with `syncMigrateLegacyIms` (field map + overrides), `syncMigrateScope` and
 * `syncImportLegacyLinks` (owned, HELD, base, meta, aliases, TOMBSTONE comment links); validation and idempotency.
 * The old sync-github path is covered unchanged by `ApiSyncIntegrationTest`.
 */
class ApiSyncMigrationTest : ApiSyncTestBase() {

    @Autowired
    lateinit var neo4jClient: ReactiveNeo4jClient

    private val host = "gl-" + UUID.randomUUID().toString().take(8) + ".example.org"

    private fun cypher(query: String, params: Map<String, Any?> = emptyMap()): List<Map<String, Any?>> = runBlocking {
        var spec: ReactiveNeo4jClient.RunnableSpec = neo4jClient.query(query)
        for ((k, v) in params) spec = spec.bind(v).to(k)
        spec.fetch().all().collectList().awaitSingle()
    }

    private fun import(fixture: Fixture, nativeId: String, author: String): String = graphql(
        """
        mutation(${'$'}projectId: String!, ${'$'}input: SyncImportIssueInput!) {
          syncImportIssue(projectId: ${'$'}projectId, input: ${'$'}input) { issueId }
        }
        """.trimIndent(),
        mapOf(
            "projectId" to fixture.imsProjectId,
            "input" to mapOf(
                "nativeId" to nativeId, "nativeNumber" to nativeId.takeLast(1), "nativeUrl" to "https://$host/i/$nativeId",
                "origin" to "${fixture.imsType}:$host:issue:$nativeId", "decision" to "NEW_ORIGINAL",
                "createdAt" to "2020-01-01T10:00:00Z", "authorImsUserId" to author, "title" to "T $nativeId",
                "body" to "B $nativeId", "open" to true, "changes" to emptyList<Any>()
            )
        )
    ).path("syncImportIssue").path("issueId").asString()

    private fun comment(fixture: Fixture, issueId: String, author: String, nativeId: String): String = graphql(
        """
        mutation(${'$'}i: String!, ${'$'}p: String!, ${'$'}changes: [SyncIncomingChangeInput!]!) {
          syncApplyChanges(issueId: ${'$'}i, projectId: ${'$'}p, changes: ${'$'}changes) { createdComments { id } }
        }
        """.trimIndent(),
        mapOf(
            "i" to issueId, "p" to fixture.imsProjectId, "changes" to listOf(
                mapOf(
                    "type" to "commentAdded", "at" to "2020-01-01T11:00:00Z", "actorImsUserId" to author,
                    "nativeId" to "ev-$nativeId", "body" to "comment $nativeId",
                    "origin" to "${fixture.imsType}:$host:comment:$nativeId",
                    "link" to mapOf("nativeId" to nativeId, "nativeIssueId" to "x", "decision" to "NEW_ORIGINAL")
                )
            )
        )
    ).path("syncApplyChanges").path("createdComments")[0].path("id").asString()

    /** Legacy iPraktikum templates (upstream `Configuration.bootstrap`), registered under a throw-away type */
    private fun legacyTemplate(type: String): String = graphql(
        """
        mutation(${'$'}spec: SyncImsTemplateSpecInput!) { syncEnsureTemplates(spec: ${'$'}spec) { imsTemplateId } }
        """.trimIndent(),
        mapOf(
            "spec" to mapOf(
                "imsType" to "legacy-$type", "name" to "iPraktikum-Issue-Sync", "description" to "legacy",
                "imsFields" to mapOf(
                    "gitlab-url" to """{"type":"string"}""",
                    "read-user" to """{"type":"string","nullable":true,"metadata":{"gropius-node":"IMSUser"}}"""
                ),
                "imsProjectFields" to mapOf(
                    "gitlab-project-id" to """{"type":"int32"}""",
                    "sync-profile" to """{"type":"string","nullable":true}""",
                    "sync-catalog" to """{"type":"string","nullable":true}""",
                    "sync-status" to """{"type":"string","nullable":true}"""
                ),
                "imsIssueFields" to mapOf(
                    "sync-id" to """{"type":"string"}""", "url" to """{"type":"string","nullable":true}"""
                ),
                "imsUserFields" to mapOf("gitlab-user-id" to """{"type":"int32"}""")
            )
        )
    ).path("syncEnsureTemplates").path("imsTemplateId").asString()

    /**
     * Turns the fixture into what sync-ipraktikum leaves behind: legacy templates and fields, no links, no origins,
     * no provenance
     */
    private fun legacize(
        fixture: Fixture, legacy: String, users: Map<String, Int>, syncIds: Map<String, String>, readUser: String
    ) {
        fun switch(match: String, templateMatch: String, fields: Map<String, String>, params: Map<String, Any?>) = cypher(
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
            """.trimIndent(),
            params + mapOf("tid" to legacy, "fields" to fields.mapKeys { "templatedFields." + it.key })
        )
        switch(
            "MATCH (n:IMS {id: ${'$'}ims})", " WITH n, t AS nt",
            mapOf("gitlab-url" to "\"https://$host\"", "read-user" to "\"$readUser\""), mapOf("ims" to fixture.imsId)
        )
        switch(
            "MATCH (n:IMSProject {id: ${'$'}p})", "--(nt:IMSProjectTemplate)",
            mapOf(
                "gitlab-project-id" to "42", "sync-profile" to "\"{\\\"enabled\\\":false}\"",
                "sync-catalog" to "\"{}\"", "sync-status" to "\"ok\""
            ), mapOf("p" to fixture.imsProjectId)
        )
        for ((user, gitlabId) in users) {
            switch(
                "MATCH (n:IMSUser {id: ${'$'}u})", "--(nt:IMSUserTemplate)", mapOf("gitlab-user-id" to "$gitlabId"),
                mapOf("u" to user)
            )
        }
        for ((issue, syncId) in syncIds) {
            switch(
                "MATCH (n:IMSIssue)-[:PROJECT]->(:IMSProject {id: ${'$'}p}) WHERE (n)-[:ISSUE]->(:Issue {id: ${'$'}i})",
                "--(nt:IMSIssueTemplate)", mapOf("sync-id" to "\"$syncId\"", "url" to "null"),
                mapOf("p" to fixture.imsProjectId, "i" to issue)
            )
        }
        cypher(
            """
            MATCH (l:SyncLink {projectId: ${'$'}p}) DETACH DELETE l
            WITH count(*) AS c
            MATCH (i:Issue) WHERE i.id IN ${'$'}issues
            OPTIONAL MATCH (i)-[r:IMPORTED_FROM]->()
            DELETE r
            WITH DISTINCT i
            SET i.origin = null, i.originAliases = null, i.provenanceKind = null, i.provenanceProjectId = null,
                i.provenanceNativeId = null, i.provenanceHops = null
            WITH i
            MATCH (i)-[:TIMELINE]->(x:TimelineItem)
            SET x.provenanceKind = null, x.provenanceProjectId = null, x.provenanceHops = null, x.origin = null,
                x.bodyProvenanceKind = null, x.bodyProvenanceProjectId = null, x.bodyProvenanceHops = null
            """.trimIndent(), mapOf("p" to fixture.imsProjectId, "issues" to syncIds.keys.toList())
        )
    }

    private val migrate = """
        mutation(${'$'}ims: String!, ${'$'}type: String!, ${'$'}fieldMap: JSON, ${'$'}values: JSON) {
          syncMigrateLegacyIms(imsId: ${'$'}ims, imsType: ${'$'}type, templateId: null, fieldMap: ${'$'}fieldMap, values: ${'$'}values) {
            switchedNodes createdLinks existingLinks messages
          }
        }
    """.trimIndent()

    private val importLinks = """
        mutation(${'$'}p: String!, ${'$'}links: [SyncLegacyLinkInput!]!) {
          syncImportLegacyLinks(projectId: ${'$'}p, links: ${'$'}links) { switchedNodes createdLinks existingLinks messages }
        }
    """.trimIndent()

    private val migrateScope = """
        mutation(${'$'}p: String!, ${'$'}t: [String!]!) { syncMigrateScope(projectId: ${'$'}p, trackableIds: ${'$'}t) }
    """.trimIndent()

    private fun links(projectId: String): List<JsonNode> = listOf("ACTIVE", "HELD", "TOMBSTONE").flatMap { state ->
        graphql(
            "query(${'$'}p: String!) { syncLinksByState(projectId: ${'$'}p, state: $state) { ${ApiSyncIntegrationTest.LINK_FIELDS} } }",
            mapOf("p" to projectId)
        ).path("syncLinksByState").items()
    }.sortedBy { it.path("nativeId").asString() }

    private fun snapshot(issueId: String): JsonNode = graphql(
        "query(${'$'}id: String!) { syncIssueSnapshot(issueId: ${'$'}id) { origin originAliases provenance { kind } } }",
        mapOf("id" to issueId)
    ).path("syncIssueSnapshot")

    private fun assertError(response: JsonNode, expected: String) {
        val messages = response.path("errors").items().map { it.path("message").asString() }
        assertTrue(messages.any { expected in it }, "expected an error containing '$expected', got $messages")
    }

    private fun templateOf(nodeId: String): String? =
        cypher("MATCH (t:BaseTemplate)-[:USED_IN]->(n {id: ${'$'}id}) RETURN t.id AS t", mapOf("id" to nodeId))
            .singleOrNull()?.get("t") as String?

    private fun field(nodeId: String, name: String): String? = cypher(
        "MATCH (n {id: ${'$'}id}) RETURN n[${'$'}k] AS v", mapOf("id" to nodeId, "k" to "templatedFields.$name")
    ).single()["v"] as String?

    private fun imsIssues(fixture: Fixture, issueId: String): List<Map<String, Any?>> = cypher(
        """
        MATCH (ii:IMSIssue)-[:PROJECT]->(:IMSProject {id: ${'$'}p}) WHERE (ii)-[:ISSUE]->(:Issue {id: ${'$'}i})
        RETURN ii.id AS id, ii.`templatedFields.id` AS nativeId, ii.`templatedFields.number` AS number,
               ii.`templatedFields.url` AS url
        """.trimIndent(), mapOf("p" to fixture.imsProjectId, "i" to issueId)
    )

    @Test
    fun `iPraktikum IMS is migrated with field map, overrides, scope and legacy links, idempotently`() {
        val type = "ipr" + UUID.randomUUID().toString().take(6)
        val fixture = createFixture(type)
        val other = createFixture(type)
        // the engine's templates with sync-mapping (widened in place)
        val widened = ensureTemplates(
            type, extraProjectFields = mapOf("sync-mapping" to """{"nullable":true,"metadata":{"gropius-type":"sync-mapping"}}""")
        )
        assertFalse(widened.path("created").asBoolean(), widened.toString())
        val newTemplate = widened.path("imsTemplateId").asString()
        val component = createComponent(fixture.projectId, "app")
        val student = ensureUser(fixture, "7", "student")
        val bot = ensureUser(fixture, "99", "bot")
        val issueA = import(fixture, "1001", student)
        val issueB = import(fixture, "1002", bot)
        val commentA1 = comment(fixture, issueA, student, "n-1")
        val commentA2 = comment(fixture, issueA, bot, "n-2")
        val commentB1 = comment(fixture, issueB, bot, "n-9")
        val foreignIssue = import(other, "2001", ensureUser(other, "8"))
        moveIssue(issueB, component)
        val imsIssueA = imsIssues(fixture, issueA).single()["id"]
        val legacy = legacyTemplate(type)
        legacize(fixture, legacy, mapOf(student to 7, bot to 99), mapOf(issueA to "s-1", issueB to "s-2"), bot)
        assertEquals(legacy, templateOf(fixture.imsId))
        val instanceId = graphql("{ syncInstance { instanceId } }").path("syncInstance").path("instanceId").asString()

        // ---------------------------------------------------------------- syncMigrateLegacyIms
        val fieldMap = mapOf(
            "gitlab-url" to "$type-url", "gitlab-project-id" to "project", "gitlab-user-id" to "${type}_id",
            "read-user" to "sync-user"
        )
        val mapping = mapOf("version" to 1)
        // the fixture's sync-policy schema is the pre-cohort one: `mode` etc. need the engine's JTD_SCHEMA_COHORT
        val policy = mapOf("exportPolicy" to "ORIGINALS_ONLY", "maxCreatesPerCycle" to 5)
        val values = mapOf(fixture.imsProjectId to mapOf("sync-mapping" to mapping, "sync-policy" to policy))
        fun migrateWith(fieldMap: Any?, values: Any?, token: String = ADMIN_TOKEN) = graphqlRaw(
            migrate, mapOf("ims" to fixture.imsId, "type" to type, "fieldMap" to fieldMap, "values" to values), token
        )
        fun migrateOk(fieldMap: Any?, values: Any?) = graphql(
            migrate, mapOf("ims" to fixture.imsId, "type" to type, "fieldMap" to fieldMap, "values" to values), ADMIN_TOKEN
        ).path("syncMigrateLegacyIms")
        assertError(migrateWith(fieldMap, values, TOKEN), "requires the api-sync admin token")
        // validation: nothing is written
        val invalid = listOf(
            Triple(fieldMap, mapOf(other.imsProjectId to mapOf("sync-policy" to policy)), "is not IMS"),
            Triple(fieldMap, mapOf(fixture.imsProjectId to mapOf("sync-profile" to "x")), "has no field 'sync-profile'"),
            Triple(fieldMap, mapOf(fixture.imsProjectId to mapOf("sync-policy" to "x")), "invalid value for 'sync-policy'"),
            Triple(fieldMap, mapOf(fixture.imsProjectId to mapOf("sync-policy" to mapOf("mode" to "DRY_RUN"))), "invalid value"),
            Triple(fieldMap, mapOf(fixture.imsProjectId to "x"), "must map to a JSON object"),
            Triple(fieldMap, mapOf(fixture.imsId to mapOf("sync-user" to other.imsId)), "is not an IMSUser of IMS"),
            Triple(fieldMap, mapOf(fixture.imsId to mapOf("sync-user" to ensureUser(other, "88"))), "is not an IMSUser of IMS"),
            Triple(mapOf("gitlab-url" to "no-such-field"), values, "no target template has a field"),
            Triple(mapOf("gitlab-url" to 1), values, "must map to a non-empty field name"),
            Triple(listOf("x"), values, "fieldMap must be a JSON object")
        )
        for ((map, vals, error) in invalid) {
            assertError(migrateWith(map, vals), error)
            assertEquals(legacy, templateOf(fixture.imsId), "$map / $vals")
        }

        val first = migrateOk(fieldMap, values)
        assertEquals(6, first.path("switchedNodes").asInt(), first.toString())
        assertEquals(0, first.path("createdLinks").asInt(), first.toString())
        val messages = first.path("messages").items().map { it.asString() }
        assertEquals(2, messages.count { "required templated field 'id'" in it }, messages.toString())
        assertEquals(2, messages.count { "has no id" in it }, messages.toString())
        assertTrue(messages.any { "is not linked to a Gropius user" in it }, messages.toString())
        assertEquals(newTemplate, templateOf(fixture.imsId))
        assertEquals(0, cypher("MATCH (:IMSTemplate {id: ${'$'}t})-[:USED_IN]->(n) RETURN n", mapOf("t" to legacy)).size)

        val project = graphql("{ syncProjects(imsType: \"$type\") { projectId imsFields projectFields } }")
            .path("syncProjects").items().single { it.path("projectId").asString() == fixture.imsProjectId }
        assertEquals("https://$host", project.path("imsFields").path("$type-url").asString())
        assertEquals(bot, project.path("imsFields").path("sync-user").asString())
        assertEquals("42", project.path("projectFields").path("project").asString())
        assertEquals(1, project.path("projectFields").path("sync-mapping").path("version").asInt())
        assertEquals("ORIGINALS_ONLY", project.path("projectFields").path("sync-policy").path("exportPolicy").asString())
        assertEquals(5, project.path("projectFields").path("sync-policy").path("maxCreatesPerCycle").asInt())
        assertFalse(project.path("projectFields").has("sync-profile"))
        assertEquals("\"7\"", field(student, "${type}_id"))
        assertEquals("\"99\"", field(bot, "${type}_id"))
        assertEquals(null, field(student, "gitlab-user-id"))

        val again = migrateOk(fieldMap, values)
        assertEquals(0, again.path("switchedNodes").asInt(), again.toString())
        assertEquals(0, again.path("createdLinks").asInt())

        // ---------------------------------------------------------------- links before scope: B is foreign
        val aliasA = "ipraktikum:${fixture.imsProjectId}:s-1"
        val linkA = mapOf(
            "issueId" to issueA, "nativeId" to "1001", "nativeNumber" to "1", "nativeUrl" to "https://$host/g/p/-/issues/1",
            "owned" to false, "base" to mapOf("title" to "T 1001", "values" to mapOf("state" to "st-open")),
            "meta" to mapOf(
                "migratedFrom" to "ipraktikum", "baseExact" to true,
                "legacy" to mapOf("binding" to fixture.imsProjectId, "syncId" to "s-1", "assignmentIds" to listOf("a-1"), "relationIds" to emptyList<String>())
            ),
            "originAliases" to listOf(aliasA),
            "comments" to listOf(
                mapOf("commentId" to commentA1, "nativeId" to "n-1"),
                mapOf(
                    "commentId" to commentA2, "nativeId" to "n-2", "owned" to true, "state" to "TOMBSTONE",
                    "meta" to mapOf("correctionNativeId" to "n-3")
                ),
                mapOf("commentId" to "gone-${UUID.randomUUID()}", "nativeId" to "n-4", "state" to "TOMBSTONE")
            )
        )
        val linkB = mapOf(
            "issueId" to issueB, "nativeId" to "1002", "nativeNumber" to "2", "owned" to true, "state" to "HELD",
            "meta" to mapOf("migratedFrom" to "ipraktikum", "detached" to true),
            "originAliases" to listOf("ipraktikum:${fixture.imsProjectId}:s-2")
        )
        fun importWith(links: List<Map<String, Any?>>, token: String = ADMIN_TOKEN) =
            graphqlRaw(importLinks, mapOf("p" to fixture.imsProjectId, "links" to links), token)
        fun importOk(links: List<Map<String, Any?>>) =
            graphql(importLinks, mapOf("p" to fixture.imsProjectId, "links" to links), ADMIN_TOKEN).path("syncImportLegacyLinks")
        assertError(importWith(listOf(linkA, linkB)), "links[1]: Issue $issueB is neither on")
        assertEquals(0, links(fixture.imsProjectId).size)

        // ---------------------------------------------------------------- syncMigrateScope
        fun scope(ids: List<String>, token: String = ADMIN_TOKEN) =
            graphqlRaw(migrateScope, mapOf("p" to fixture.imsProjectId, "t" to ids), token)
        fun scopeOk(ids: List<String>) = graphql(migrateScope, mapOf("p" to fixture.imsProjectId, "t" to ids), ADMIN_TOKEN)
            .path("syncMigrateScope").items().map { it.asString() }
        assertError(scope(listOf(component), TOKEN), "requires the api-sync admin token")
        assertError(scope(listOf(component, "no-such-trackable")), "Not a Trackable: no-such-trackable")
        assertError(scope(listOf(component, issueA)), "Not a Trackable: $issueA")
        assertEquals(listOf(component), scopeOk(listOf(component, fixture.trackableId)))
        assertEquals(listOf(component), scopeOk(listOf(component)))

        // ---------------------------------------------------------------- syncImportLegacyLinks: validation
        fun with(base: Map<String, Any?>, vararg changes: Pair<String, Any?>) = base + changes
        val foreignOrigin = snapshot(foreignIssue).path("origin").asString()
        val invalidLinks = listOf(
            listOf(linkA, mapOf("issueId" to foreignIssue, "nativeId" to "2001")) to "links[1]: Issue $foreignIssue is neither on",
            listOf(linkA, mapOf("issueId" to "no-such-issue", "nativeId" to "3001")) to "links[1]: Issue no-such-issue not found",
            listOf(with(linkA, "state" to "TOMBSTONE")) to "state must be ACTIVE or HELD",
            listOf(with(linkA, "state" to "PENDING")) to "state must be ACTIVE or HELD",
            listOf(with(linkA, "base" to "x")) to "links[0].base must be a JSON object",
            listOf(with(linkA, "meta" to listOf(1))) to "links[0].meta must be a JSON object",
            listOf(with(linkA, "nativeId" to " ")) to "nativeId must not be empty",
            listOf(with(linkA, "originAliases" to listOf(foreignOrigin))) to "belongs to Issue $foreignIssue",
            listOf(with(linkA, "comments" to listOf(mapOf("commentId" to commentB1, "nativeId" to "n-9")))) to
                    "comments[0]: $commentB1 is not an IssueComment of Issue $issueA",
            listOf(with(linkA, "comments" to listOf(mapOf("commentId" to issueB, "nativeId" to "n-9", "state" to "TOMBSTONE")))) to
                    "is not an IssueComment",
            listOf(with(linkA, "comments" to listOf(mapOf("commentId" to "gone", "nativeId" to "n-5")))) to
                    "only TOMBSTONE links may name deleted comments",
            listOf(with(linkA, "comments" to listOf(mapOf("commentId" to commentA1, "nativeId" to "n-1", "state" to "HELD")))) to
                    "state must be ACTIVE or TOMBSTONE"
        )
        for ((batch, error) in invalidLinks) {
            assertError(importWith(batch), error)
            assertEquals(0, links(fixture.imsProjectId).size, batch.toString())
        }
        assertError(importWith(listOf(linkA, linkB), TOKEN), "requires the api-sync admin token")

        // ---------------------------------------------------------------- syncImportLegacyLinks
        val imported = importOk(listOf(linkA, linkB))
        assertEquals(5, imported.path("createdLinks").asInt(), imported.toString())
        assertEquals(0, imported.path("existingLinks").asInt(), imported.toString())
        assertEquals(0, imported.path("messages").size(), imported.toString())
        val stored = links(fixture.imsProjectId)
        assertEquals(listOf("1001", "1002", "n-1", "n-2", "n-4"), stored.map { it.path("nativeId").asString() })
        val (a, b, c1, c2, c4) = stored

        assertEquals(issueA, a.path("nodeId").asString())
        assertEquals("ACTIVE", a.path("state").asString())
        assertFalse(a.path("owned").asBoolean())
        assertEquals("TRUSTED", a.path("trust").asString())
        assertEquals("KNOWN_LINK", a.path("decision").asString())
        assertEquals("1", a.path("nativeNumber").asString())
        assertEquals("$type:$host:issue:1001", a.path("origin").asString())
        assertEquals("st-open", a.path("base").path("values").path("state").asString())
        assertEquals("ipraktikum", a.path("meta").path("migratedFrom").asString())
        assertTrue(a.path("meta").path("baseExact").asBoolean())
        assertEquals("a-1", a.path("meta").path("legacy").path("assignmentIds")[0].asString())

        assertEquals(issueB, b.path("nodeId").asString())
        assertEquals("HELD", b.path("state").asString())
        assertTrue(b.path("owned").asBoolean())
        assertTrue(b.path("meta").path("detached").asBoolean())
        assertEquals("gropius:$instanceId:issue:$issueB", b.path("origin").asString())
        assertEquals(0, b.path("base").size())

        assertEquals(commentA1, c1.path("nodeId").asString())
        assertEquals(issueA, c1.path("issueNodeId").asString())
        assertEquals("1001", c1.path("nativeIssueId").asString())
        assertEquals("ACTIVE", c1.path("state").asString())
        assertEquals("$type:$host:comment:n-1", c1.path("origin").asString())
        assertEquals("ipraktikum", c1.path("meta").path("migratedFrom").asString())
        assertEquals(commentA2, c2.path("nodeId").asString())
        assertEquals("TOMBSTONE", c2.path("state").asString())
        assertTrue(c2.path("owned").asBoolean())
        assertEquals("n-3", c2.path("meta").path("correctionNativeId").asString())
        assertEquals("gropius:$instanceId:comment:$commentA2", c2.path("origin").asString())
        assertEquals("TOMBSTONE", c4.path("state").asString())
        assertEquals(issueA, c4.path("issueNodeId").asString())

        val snapA = snapshot(issueA)
        assertEquals("$type:$host:issue:1001", snapA.path("origin").asString())
        assertEquals(listOf(aliasA), snapA.path("originAliases").items().map { it.asString() })
        assertEquals("IMPORTED", snapA.path("provenance").path("kind").asString())
        val snapB = snapshot(issueB)
        assertEquals("gropius:$instanceId:issue:$issueB", snapB.path("origin").asString())
        assertNotEquals("IMPORTED", snapB.path("provenance").path("kind").asString())
        assertEquals(1, snapB.path("originAliases").size())

        // the existing IMSIssue is updated, not duplicated
        val imsIssue = imsIssues(fixture, issueA).single()
        assertEquals(imsIssueA, imsIssue["id"])
        assertEquals("\"1001\"", imsIssue["nativeId"])
        assertEquals("\"1\"", imsIssue["number"])
        assertEquals("\"https://$host/g/p/-/issues/1\"", imsIssue["url"])
        assertEquals("\"1002\"", imsIssues(fixture, issueB).single()["nativeId"])

        // re-run: no-op
        val rerun = importOk(listOf(linkA, linkB))
        assertEquals(0, rerun.path("createdLinks").asInt(), rerun.toString())
        assertEquals(5, rerun.path("existingLinks").asInt(), rerun.toString())
        assertEquals(0, rerun.path("messages").size(), rerun.toString())
        assertEquals(stored, links(fixture.imsProjectId))
        assertEquals(snapA, snapshot(issueA))
        assertEquals(1, imsIssues(fixture, issueA).size)

        // legacy keys / label ids: syncSetState with expected null writes once, a re-run changes nothing
        fun setState(key: String, value: String) = graphql(
            """
            mutation(${'$'}p: String!, ${'$'}k: String!, ${'$'}v: String!) {
              syncSetState(projectId: ${'$'}p, key: ${'$'}k, value: ${'$'}v, expected: null)
            }
            """.trimIndent(), mapOf("p" to fixture.imsProjectId, "k" to key, "v" to value), ADMIN_TOKEN
        ).path("syncSetState").asBoolean()
        val keys = """{"component:$component":"app","state:st-open":"to-do-9a8b7c6d5e4f"}"""
        assertTrue(setState("mapping.keys", keys))
        assertTrue(setState("mapping.labelIds", """{"workflow/doing":17}"""))
        assertFalse(setState("mapping.keys", """{"changed":true}"""))
        assertEquals(
            keys, graphql(
                "query(${'$'}p: String!) { syncState(projectId: ${'$'}p, key: \"mapping.keys\") }",
                mapOf("p" to fixture.imsProjectId)
            ).path("syncState").asString()
        )
    }

    @Test
    fun `sync-user consent on the IMS is reported, migration without new arguments keeps working`() {
        val type = "ipr" + UUID.randomUUID().toString().take(6)
        val fixture = createFixture(type)
        val bot = ensureUser(fixture, "99", "bot")
        val legacy = legacyTemplate(type)
        legacize(fixture, legacy, mapOf(bot to 99), emptyMap(), bot)
        // the bot account belongs to the fixture's admin, who allowed syncing others only on the IMSProject
        cypher(
            """
            MATCH (u:IMSUser {id: ${'$'}u}), (g:GropiusUser {id: ${'$'}g}), (p:IMSProject {id: ${'$'}p})
            MERGE (u)-[:GROPIUS_USER]->(g) MERGE (g)-[:CAN_SYNC_OTHERS]->(p)
            """.trimIndent(), mapOf("u" to bot, "g" to fixture.adminId, "p" to fixture.imsProjectId)
        )
        val result = graphql(
            """
            mutation(${'$'}ims: String!, ${'$'}type: String!) {
              syncMigrateLegacyIms(imsId: ${'$'}ims, imsType: ${'$'}type, templateId: null) { switchedNodes messages }
            }
            """.trimIndent(), mapOf("ims" to fixture.imsId, "type" to type), ADMIN_TOKEN
        ).path("syncMigrateLegacyIms")
        assertEquals(3, result.path("switchedNodes").asInt(), result.toString())
        val messages = result.path("messages").items().map { it.asString() }
        assertTrue(messages.any { "has not allowed syncing others on the IMS" in it }, messages.toString())
        // read-user -> sync-user is a built-in rule; gitlab-url / gitlab-project-id are unmapped without a fieldMap
        assertEquals("\"$bot\"", field(fixture.imsId, "sync-user"))
        assertEquals("null", field(fixture.imsProjectId, "project"))
        assertTrue(messages.any { "IMSProject ${fixture.imsProjectId}: required templated field 'project'" in it }, messages.toString())

        cypher(
            "MATCH (g:GropiusUser {id: ${'$'}g}), (i:IMS {id: ${'$'}i}) MERGE (g)-[:CAN_SYNC_OTHERS]->(i)",
            mapOf("g" to fixture.adminId, "i" to fixture.imsId)
        )
        val again = graphql(
            """
            mutation(${'$'}ims: String!, ${'$'}type: String!) {
              syncMigrateLegacyIms(imsId: ${'$'}ims, imsType: ${'$'}type, templateId: null) { switchedNodes messages }
            }
            """.trimIndent(), mapOf("ims" to fixture.imsId, "type" to type), ADMIN_TOKEN
        ).path("syncMigrateLegacyIms")
        assertEquals(0, again.path("switchedNodes").asInt())
        assertFalse(again.path("messages").items().any { "sync-user" in it.asString() }, again.toString())
    }
}
