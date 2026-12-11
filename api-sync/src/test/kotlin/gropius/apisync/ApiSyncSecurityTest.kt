package gropius.apisync

import com.expediagroup.graphql.generator.execution.OptionalInput
import gropius.dto.input.architecture.UpdateIMSInput
import gropius.dto.input.common.JSONFieldInput
import gropius.model.architecture.IMS
import gropius.model.template.IMSIssueTemplate
import gropius.model.template.IMSProjectTemplate
import gropius.model.template.IMSTemplate
import gropius.model.template.IMSUserTemplate
import gropius.repository.architecture.IMSRepository
import gropius.service.architecture.IMSService
import gropius.service.sync.SyncFieldGuardService
import gropius.service.sync.SyncReadService
import gropius.authorization.GropiusAuthorizationContext
import gropius.model.user.GropiusUser
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory
import java.time.OffsetDateTime
import java.util.*
import kotlin.test.*

/**
 * Security fixes of security review 1 (B1 - B7): scoped / admin tokens, schema restriction, template adoption,
 * timestamp clamping, limit cap, IMSUser references, policy widening, lastError redaction
 */
class ApiSyncSecurityTest : ApiSyncTestBase() {

    @Autowired
    lateinit var imsService: IMSService

    @Autowired
    lateinit var imsRepository: IMSRepository

    @Autowired
    lateinit var syncFieldGuardService: SyncFieldGuardService

    @Autowired
    lateinit var syncReadService: SyncReadService

    @Autowired
    lateinit var syncStore: gropius.apisync.store.SyncStore

    private val host = "s" + UUID.randomUUID().toString().take(8) + ".example.org"

    private fun importIssue(
        fixture: Fixture, nativeId: String, author: String, token: String, createdAt: String = "2020-01-01T10:00:00Z"
    ): String = graphql(
        """
        mutation(${'$'}projectId: String!, ${'$'}input: SyncImportIssueInput!) {
          syncImportIssue(projectId: ${'$'}projectId, input: ${'$'}input) { issueId }
        }
        """.trimIndent(),
        mapOf(
            "projectId" to fixture.imsProjectId,
            "input" to mapOf(
                "nativeId" to nativeId, "nativeNumber" to "1", "nativeUrl" to "https://x.example.org/$nativeId",
                "origin" to "${fixture.imsType}:$host:issue:$nativeId", "decision" to "NEW_ORIGINAL",
                "createdAt" to createdAt, "authorImsUserId" to author, "title" to "T $nativeId",
                "body" to "B $nativeId", "open" to true, "changes" to emptyList<Any>()
            )
        ), token
    ).path("syncImportIssue").path("issueId").asString()

    private fun snapshotRaw(issueId: String, token: String): JsonNode = graphqlRaw(
        "query(${'$'}id: String!) { syncIssueSnapshot(issueId: ${'$'}id) { id createdAt } }", mapOf("id" to issueId), token
    )

    @Test
    fun `token configuration is parsed and validated`() {
        assertEquals(
            mapOf("t1" to setOf("github"), "t2" to setOf("gitea", "gitlab")),
            SyncTokenRegistry.parseScopedTokens(" github=t1 ; gitea, gitlab=t2;")
        )
        assertEquals(mapOf("a=b" to setOf("x")), SyncTokenRegistry.parseScopedTokens("x=a=b"))
        assertFailsWith<IllegalArgumentException> { SyncTokenRegistry.parseScopedTokens("tok") }
        assertFailsWith<IllegalArgumentException> { SyncTokenRegistry.parseScopedTokens("GitHub=t") }
        assertFailsWith<IllegalArgumentException> { SyncTokenRegistry.parseScopedTokens("github=") }
        GropiusSyncApiConfigurationProperties(tokens = "github=t1")
        assertFailsWith<IllegalArgumentException> { GropiusSyncApiConfigurationProperties(adminToken = "a") }
        assertFailsWith<IllegalArgumentException> {
            SyncTokenRegistry(GropiusSyncApiConfigurationProperties(apiToken = "same", adminToken = "same"))
        }
        val registry = SyncTokenRegistry(
            GropiusSyncApiConfigurationProperties(apiToken = "legacy", adminToken = "admin", tokens = "github=gh")
        )
        assertTrue(registry.authenticate("legacy")!!.unscoped)
        assertTrue(registry.authenticate("admin")!!.admin)
        assertEquals(setOf("github"), registry.authenticate("gh")!!.imsTypes)
        assertNull(registry.authenticate(""))
        assertNull(registry.authenticate("gh2"))
    }

    @Test
    fun `migration mutations require the admin token`() {
        val fixture = createFixture()
        val query = "mutation(${'$'}p: String!) { syncMigrateImsIssues(projectId: ${'$'}p) { createdLinks } }"
        assertHasErrors(graphqlRaw(query, mapOf("p" to fixture.imsProjectId), TOKEN))
        assertHasErrors(graphqlRaw(query, mapOf("p" to fixture.imsProjectId), SCOPED_TOKEN))
        graphql(query, mapOf("p" to fixture.imsProjectId), ADMIN_TOKEN)
    }

    @Test
    fun `scoped tokens only reach IMS types they are bound to`() {
        val own = createFixture("scopedims", SCOPED_TOKEN)
        val other = createFixture("otherims", OTHER_TOKEN)
        assertHasErrors(graphqlRaw("{ syncProjects(imsType: \"otherims\") { projectId } }", token = SCOPED_TOKEN))
        assertHasErrors(graphqlRaw("{ syncProjects(imsType: \"testims\") { projectId } }", token = SCOPED_TOKEN))
        assertTrue(graphql("{ syncProjects(imsType: \"scopedims\") { projectId } }", token = SCOPED_TOKEN)
            .path("syncProjects").size() > 0)
        // legacy token stays unscoped
        graphql("{ syncProjects(imsType: \"otherims\") { projectId } }")
        // ensureTemplates for a foreign type
        assertHasErrors(graphqlRaw(
            "mutation(${'$'}s: SyncImsTemplateSpecInput!) { syncEnsureTemplates(spec: ${'$'}s) { imsTemplateId } }",
            mapOf("s" to mapOf("imsType" to "otherims", "name" to "x", "description" to "")), SCOPED_TOKEN
        ))

        val ownUser = ensureUser(own, "1", token = SCOPED_TOKEN)
        val otherUser = ensureUser(other, "1", token = OTHER_TOKEN)
        // IMS of another type
        assertHasErrors(graphqlRaw(
            "mutation(${'$'}ims: String!, ${'$'}u: SyncNativeUserInput!) { syncEnsureImsUser(imsId: ${'$'}ims, user: ${'$'}u, templatedFields: null) }",
            mapOf("ims" to other.imsId, "u" to mapOf("id" to "2", "username" to "x")), SCOPED_TOKEN
        ))
        val ownIssue = importIssue(own, "10", ownUser, SCOPED_TOKEN)
        val otherIssue = importIssue(other, "20", otherUser, OTHER_TOKEN)

        // project based operations
        assertHasErrors(graphqlRaw(
            "query(${'$'}p: String!) { syncState(projectId: ${'$'}p, key: \"k\") }", mapOf("p" to other.imsProjectId),
            SCOPED_TOKEN
        ))
        assertHasErrors(graphqlRaw(
            "query(${'$'}p: String!) { syncLinkByNative(projectId: ${'$'}p, kind: ISSUE, nativeId: \"20\") { id } }",
            mapOf("p" to other.imsProjectId), SCOPED_TOKEN
        ))
        assertHasErrors(graphqlRaw(
            "query(${'$'}p: String!) { syncLinksByOrigin(projectId: ${'$'}p, origin: \"x\") { id } }",
            mapOf("p" to other.imsProjectId), SCOPED_TOKEN
        ))
        assertHasErrors(graphqlRaw(
            "query(${'$'}p: String!) { syncChanges(projectId: ${'$'}p, afterSequence: 0, limit: 10) { lastSequence } }",
            mapOf("p" to other.imsProjectId), SCOPED_TOKEN
        ))
        assertHasErrors(graphqlRaw(
            "mutation(${'$'}n: SyncNotificationInput!) { syncNotify(notification: ${'$'}n) }",
            mapOf("n" to mapOf("projectId" to own.imsProjectId, "issueId" to otherIssue, "severity" to "INFO",
                "code" to "X", "message" to "m")), SCOPED_TOKEN
        ))
        val resolve = "mutation(${'$'}p: String!, ${'$'}i: String) { syncResolveNotifications(projectId: ${'$'}p, issueId: ${'$'}i, code: \"X\") }"
        assertHasErrors(graphqlRaw(resolve, mapOf("p" to other.imsProjectId, "i" to null), SCOPED_TOKEN))
        assertHasErrors(graphqlRaw(resolve, mapOf("p" to own.imsProjectId, "i" to otherIssue), SCOPED_TOKEN))
        assertEquals(0, graphql(resolve, mapOf("p" to own.imsProjectId, "i" to ownIssue), SCOPED_TOKEN)
            .path("syncResolveNotifications").asInt())

        // node based operations
        assertHasErrors(snapshotRaw(otherIssue, SCOPED_TOKEN))
        assertEquals(ownIssue, snapshotRaw(ownIssue, SCOPED_TOKEN).path("data").path("syncIssueSnapshot").path("id").asString())
        assertEquals(otherIssue, snapshotRaw(otherIssue, OTHER_TOKEN).path("data").path("syncIssueSnapshot").path("id").asString())
        assertEquals(otherIssue, snapshotRaw(otherIssue, TOKEN).path("data").path("syncIssueSnapshot").path("id").asString())
        assertEquals(0, graphql(
            "query(${'$'}n: String!) { syncLinksByNode(nodeId: ${'$'}n) { id } }", mapOf("n" to otherIssue), SCOPED_TOKEN
        ).path("syncLinksByNode").size())
        assertEquals(1, graphql(
            "query(${'$'}n: String!) { syncLinksByNode(nodeId: ${'$'}n) { id } }", mapOf("n" to otherIssue), OTHER_TOKEN
        ).path("syncLinksByNode").size())
        val byOrigin = "query(${'$'}o: String!) { syncIssueByOrigin(origin: ${'$'}o) }"
        assertTrue(graphql(byOrigin, mapOf("o" to "otherims:$host:issue:20"), SCOPED_TOKEN).path("syncIssueByOrigin").isNull)
        assertEquals(otherIssue, graphql(byOrigin, mapOf("o" to "otherims:$host:issue:20"), OTHER_TOKEN)
            .path("syncIssueByOrigin").asString())
        assertHasErrors(graphqlRaw(
            "mutation(${'$'}i: String!) { syncAddOriginAlias(issueId: ${'$'}i, origin: \"evil:x\") }",
            mapOf("i" to otherIssue), SCOPED_TOKEN
        ))
        assertHasErrors(graphqlRaw(
            "query(${'$'}i: String!) { syncCommentByOrigin(issueId: ${'$'}i, origin: \"x\") }",
            mapOf("i" to otherIssue), SCOPED_TOKEN
        ))

        // TOMBSTONE links to foreign issues are rejected (would add them to the change feed)
        val tombstone = mapOf(
            "projectId" to own.imsProjectId, "kind" to "ISSUE", "nodeId" to otherIssue, "nativeId" to "999",
            "origin" to "o", "owned" to false, "state" to "TOMBSTONE", "decision" to "NEW_ORIGINAL"
        )
        val upsert = "mutation(${'$'}l: SyncLinkInput!) { syncUpsertLink(link: ${'$'}l) { id } }"
        assertHasErrors(graphqlRaw(upsert, mapOf("l" to tombstone), SCOPED_TOKEN))
        assertHasErrors(graphqlRaw(upsert, mapOf("l" to tombstone), TOKEN))
        // tombstone of an own (or already deleted) issue still works
        graphql(upsert, mapOf("l" to tombstone + mapOf("nodeId" to ownIssue)), SCOPED_TOKEN)
        graphql(upsert, mapOf("l" to tombstone + mapOf("nodeId" to "deleted-node", "nativeId" to "998")), SCOPED_TOKEN)
    }

    @Test
    fun `generic GraphGlue queries are not served`() {
        assertHasErrors(graphqlRaw("{ node(id: \"x\") { id } }"))
        assertHasErrors(graphqlRaw("{ projects { nodes { id } } }"))
        for (type in listOf("queryType", "mutationType")) {
            val names = graphql("{ __schema { $type { fields { name } } } }").path("__schema").path(type).path("fields")
                .let { f -> (0 until f.size()).map { f[it].path("name").asString() } }
            assertTrue(names.isNotEmpty())
            assertTrue(names.all { it.startsWith("sync") }, names.toString())
        }
    }

    @Test
    fun `ensureTemplates never adopts a template not registered for the type`() {
        val type = "adopt" + UUID.randomUUID().toString().take(6)
        val name = "Foreign $type"
        // a template with the same name, e.g. used by other IMSs; its fields are a subset of the spec
        val foreign = runBlocking {
            val template = IMSTemplate(name, "", mutableMapOf(), false, false)
            template.imsProjectTemplate().value = IMSProjectTemplate("$name Project", "", mutableMapOf())
            template.imsIssueTemplate().value = IMSIssueTemplate("$name Issue", "", mutableMapOf())
            template.imsUserTemplate().value = IMSUserTemplate("$name User", "", mutableMapOf())
            (nodeRepository.save(template).awaitSingle() as IMSTemplate).rawId!!
        }
        val result = ensureTemplates(type, name = name)
        assertTrue(result.path("created").asBoolean())
        assertNotEquals(foreign, result.path("imsTemplateId").asString())
        val untouched = runBlocking { imsTemplateRepository.findById(foreign).awaitSingle() }
        assertTrue(untouched.templateFieldSpecifications.isEmpty())
    }

    @Test
    fun `future timestamps are clamped and the changes limit is capped`() {
        val fixture = createFixture()
        val user = ensureUser(fixture, "1")
        val future = OffsetDateTime.now().plusYears(1).toString()
        val issueId = importIssue(fixture, "30", user, TOKEN, future)
        val createdAt = OffsetDateTime.parse(
            snapshotRaw(issueId, TOKEN).path("data").path("syncIssueSnapshot").path("createdAt").asString()
        )
        assertTrue(createdAt.isBefore(OffsetDateTime.now().plusMinutes(1)), createdAt.toString())
        graphql(
            "query(${'$'}p: String!) { syncChanges(projectId: ${'$'}p, afterSequence: 0, limit: 2147483647) { lastSequence } }",
            mapOf("p" to fixture.imsProjectId)
        )
    }

    @Test
    fun `IMSUser templated fields must reference an IMSUser of the same IMS`() {
        val fixture = createFixture()
        val second = createFixture()
        val own = ensureUser(fixture, "1")
        val foreign = ensureUser(second, "1")
        fun update(value: String?) = inTransaction {
            val input = UpdateIMSInput(
                OptionalInput.Defined(listOf(JSONFieldInput("sync-user", JsonNodeFactory.instance.let {
                    if (value == null) it.nullNode() else it.stringNode(value)
                }))),
                OptionalInput.Undefined, OptionalInput.Undefined
            )
            input.id = id(fixture.imsId)
            input.name = OptionalInput.Undefined
            input.description = OptionalInput.Undefined
            imsService.updateIMS(fixture.admin, input)
        }
        assertFailsWith<IllegalArgumentException> { update(foreign) }
        assertFailsWith<IllegalArgumentException> { update("no-such-user") }
        update(own)
        update(null)
    }

    @Test
    fun `sync policy widening is detected`() {
        val g = syncFieldGuardService
        assertFalse(g.isPolicyWidening(null, null))
        assertFalse(g.isPolicyWidening(null, "null"))
        assertTrue(g.isPolicyWidening(null, """{"exportPolicy":"ALL"}"""))
        assertTrue(g.isPolicyWidening("""{"exportPolicy":"LOCAL_ONLY"}""", """{"exportPolicy":"originals_only"}"""))
        assertTrue(g.isPolicyWidening("""{"exportPolicy":"LOCAL_ONLY"}""", null))
        assertFalse(g.isPolicyWidening(null, """{"exportPolicy":"LOCAL_ONLY"}"""))
        assertTrue(g.isPolicyWidening("""{"direction":"IMPORT_ONLY"}""", """{"direction":"EXPORT_ONLY"}"""))
        assertFalse(g.isPolicyWidening("""{"direction":"BOTH"}""", """{"direction":"IMPORT_ONLY"}"""))
        assertTrue(g.isPolicyWidening("""{"trustedSyncAccounts":["a"]}""", """{"trustedSyncAccounts":["a","b"]}"""))
        assertFalse(g.isPolicyWidening("""{"trustedSyncAccounts":["a","b"]}""", """{"trustedSyncAccounts":["b"]}"""))
        assertTrue(g.isPolicyWidening("""{"forwardImported":false}""", "{}"))
        assertFalse(g.isPolicyWidening("{}", """{"forwardImported":false,"hopLimit":2}"""))
        assertTrue(g.isPolicyWidening("{}", """{"editForeignIssues":true}"""))
    }

    /**
     * Same cases as gropius-sync `PolicyTest.wideningKeys` (`SyncPolicy.wideningKeys`): the engine's export catch-up
     * treats a higher hopLimit / maxCopies as widening, so api-public must too; loosening any brake needs ADMIN on the IMS
     */
    @Test
    fun `policy widening matches the engine`() {
        fun w(old: String, new: String) = syncFieldGuardService.policyWidening(old, new)
        assertEquals(emptyList(), w("{}", "{}"))
        assertEquals(listOf("exportPolicy"), w("{}", """{"exportPolicy":"ALL"}"""))
        assertEquals(emptyList(), w("{}", """{"exportPolicy":"LOCAL_ONLY"}"""))
        assertEquals(listOf("direction"), w("""{"direction":"IMPORT_ONLY"}""", """{"direction":"EXPORT_ONLY"}"""))
        assertEquals(emptyList(), w("""{"direction":"EXPORT_ONLY"}""", """{"direction":"BOTH"}"""))
        assertEquals(listOf("forwardImported"), w("""{"forwardImported":false}""", "{}"))
        assertEquals(listOf("editForeignIssues"), w("{}", """{"editForeignIssues":true}"""))
        assertEquals(listOf("untrustedComments"), w("{}", """{"untrustedComments":"IMPORT"}"""))
        assertEquals(listOf("trustedSyncAccounts"), w("""{"trustedSyncAccounts":["a"]}""", """{"trustedSyncAccounts":["a","b"]}"""))
        assertEquals(emptyList(), w("""{"trustedSyncAccounts":["a","b"]}""", """{"trustedSyncAccounts":["b"]}"""))
        assertEquals(listOf("originMode"), w("""{"originMode":"HASHED"}""", "{}"))
        assertEquals(emptyList(), w("{}", """{"originMode":"HASHED"}"""))
        assertEquals(listOf("hopLimit"), w("{}", """{"hopLimit":7}"""))
        assertEquals(listOf("maxCopies"), w("{}", """{"maxCopies":3}"""))
        assertEquals(listOf("maxCreatesPerCycle"), w("{}", """{"maxCreatesPerCycle":51}"""))
        assertEquals(listOf("holdCycles"), w("{}", """{"holdCycles":1}"""))
        assertEquals(listOf("echoWindowCycles"), w("{}", """{"echoWindowCycles":4}"""))
        assertEquals(listOf("echoMatching"), w("{}", """{"echoMatching":false}"""))
        assertEquals(listOf("resolveRaces"), w("{}", """{"resolveRaces":false}"""))
        assertEquals(listOf("identityPreserving"), w("""{"identityPreserving":false}""", "{}"))
        assertEquals(
            emptyList(),
            w(
                "{}",
                """{"hopLimit":2,"maxCopies":1,"maxCreatesPerCycle":5,"holdCycles":4,"echoWindowCycles":9,"identityPreserving":false,"forwardImported":false}"""
            )
        )
        assertEquals(listOf("hopLimit", "maxCopies"), w("""{"hopLimit":2,"maxCopies":1}""", "{}"))
        // a new IMSProject is compared with the defaults
        assertEquals(listOf("hopLimit"), w("null", """{"hopLimit":100}"""))
    }

    @Test
    fun `lastError is only shown with MANAGE_IMS`() {
        val fixture = createFixture()
        runBlocking {
            syncStore.setState(
                fixture.imsProjectId, "status", """{"lastCycleAt":"2026-01-01T00:00:00Z","lastError":"secret",""" +
                        """"lastErrorAt":"2026-01-01T00:00:00Z","consecutiveFailures":1}""", null
            )
        }
        val reader = runBlocking {
            nodeRepository.save(GropiusUser("Reader", null, null, "reader-" + UUID.randomUUID(), false))
                .awaitSingle() as GropiusUser
        }
        val readerStatus = inTransaction {
            syncReadService.status(fixture.imsProjectId, GropiusAuthorizationContext(reader.rawId!!, true))
        }
        assertNull(readerStatus.lastError)
        assertTrue(readerStatus.failing)
        val adminStatus = inTransaction { syncReadService.status(fixture.imsProjectId, fixture.admin) }
        assertEquals("secret", adminStatus.lastError)
    }
}
