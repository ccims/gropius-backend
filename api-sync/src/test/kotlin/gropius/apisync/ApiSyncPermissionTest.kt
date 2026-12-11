package gropius.apisync

import com.expediagroup.graphql.generator.execution.OptionalInput
import gropius.authorization.GropiusAuthorizationContext
import gropius.dto.input.architecture.CreateIMSProjectInput
import gropius.dto.input.architecture.UpdateIMSInput
import gropius.dto.input.architecture.UpdateIMSProjectInput
import gropius.dto.input.common.JSONFieldInput
import gropius.dto.input.issue.PublishIssueToIMSProjectInput
import gropius.model.architecture.IMS
import gropius.model.architecture.IMSProject
import gropius.model.architecture.Project
import gropius.model.issue.Issue
import gropius.model.user.permission.IMSPermission
import gropius.model.user.permission.NodePermission
import gropius.model.user.permission.TrackablePermission
import gropius.service.architecture.IMSProjectService
import gropius.service.architecture.IMSService
import gropius.service.issue.IssueService
import gropius.service.sync.SyncFieldGuardService
import gropius.service.sync.SyncReadService
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory
import java.util.*
import kotlin.test.*

/**
 * Denial paths of the permission checks of security review 1 (B4 - B6) with non-admin users, the IMS project
 * allowlist (`allowed-projects`) and the `untrustedComments` sync policy widening
 */
class ApiSyncPermissionTest : ApiSyncTestBase() {

    @Autowired
    lateinit var issueService: IssueService

    @Autowired
    lateinit var imsProjectService: IMSProjectService

    @Autowired
    lateinit var imsService: IMSService

    @Autowired
    lateinit var syncFieldGuardService: SyncFieldGuardService

    @Autowired
    lateinit var syncReadService: SyncReadService

    @Autowired
    lateinit var syncStore: gropius.apisync.store.SyncStore

    private val host = "p" + UUID.randomUUID().toString().take(8) + ".example.org"

    private fun importIssue(fixture: Fixture, nativeId: String): String {
        val author = ensureUser(fixture, "a$nativeId")
        return graphql(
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
                    "createdAt" to "2020-01-01T10:00:00Z", "authorImsUserId" to author, "title" to "T $nativeId",
                    "body" to "B $nativeId", "open" to true, "changes" to emptyList<Any>()
                )
            )
        ).path("syncImportIssue").path("issueId").asString()
    }

    /** Asserts that [block] is refused with a message containing [text] (i.e. by the intended check) */
    private fun assertRefused(text: String, block: () -> Unit) {
        val e = assertFailsWith<IllegalArgumentException> { block() }
        assertContains(e.message ?: "", text)
    }

    private fun json(value: String?): JsonNode =
        if (value == null) JsonNodeFactory.instance.nullNode() else objectMapper.readTree(value)

    private fun createProject(): String = runBlocking {
        (nodeRepository.save(Project("Other " + UUID.randomUUID(), "", null)).awaitSingle() as Project).rawId!!
    }

    private fun publish(user: GropiusAuthorizationContext, issueId: String, imsProjectId: String) = inTransaction {
        issueService.publishIssueToIMSProject(user, PublishIssueToIMSProjectInput(id(issueId), id(imsProjectId)))
    }

    private fun unpublish(user: GropiusAuthorizationContext, issueId: String, imsProjectId: String) = inTransaction {
        issueService.unpublishIssueFromIMSProject(user, PublishIssueToIMSProjectInput(id(issueId), id(imsProjectId)))
    }

    private fun updateImsProject(user: GropiusAuthorizationContext, imsProjectId: String, field: String, value: String?) =
        inTransaction {
            val input = UpdateIMSProjectInput(OptionalInput.Defined(listOf(JSONFieldInput(field, json(value)))))
            input.id = id(imsProjectId)
            input.name = OptionalInput.Undefined
            input.description = OptionalInput.Undefined
            imsProjectService.updateIMSProject(user, input)
        }

    private fun createImsProject(user: GropiusAuthorizationContext, fixture: Fixture, project: String) =
        inTransaction {
            val input = CreateIMSProjectInput(
                listOf(JSONFieldInput("project", json("\"$project\""))), id(fixture.imsId), id(fixture.trackableId)
            )
            input.name = "created"
            input.description = ""
            imsProjectService.createIMSProject(user, input)
        }

    private fun setAllowedProjects(fixture: Fixture, value: String?) = inTransaction {
        val input = UpdateIMSInput(
            OptionalInput.Defined(listOf(JSONFieldInput("allowed-projects", json(value)))),
            OptionalInput.Undefined, OptionalInput.Undefined
        )
        input.id = id(fixture.imsId)
        input.name = OptionalInput.Undefined
        input.description = OptionalInput.Undefined
        imsService.updateIMS(fixture.admin, input)
    }

    @Test
    fun `publish and unpublish need MANAGE_ISSUES or MANAGE_IMS on the Trackable of the IMSProject`() {
        val fixture = createFixture()
        val issueId = importIssue(fixture, "1")
        // the issue is also on a second project where all users may manage issues, so that the check on the Issue
        // itself passes and only the check on the IMSProject's Trackable decides
        val other = createProject()
        inTransaction {
            val issue = nodeRepository.findById(issueId).awaitSingle() as Issue
            issue.trackables() += nodeRepository.findById(other).awaitSingle() as Project
            nodeRepository.save(issue).awaitSingle()
        }
        val reader = createUser("reader")
        grantProject(other, reader, TrackablePermission.MANAGE_ISSUES)
        grantProject(fixture.trackableId, reader, NodePermission.READ)
        val issueManager = createUser("issues")
        grantProject(fixture.trackableId, issueManager, NodePermission.READ, TrackablePermission.MANAGE_ISSUES)
        val imsManager = createUser("ims")
        grantProject(other, imsManager, TrackablePermission.MANAGE_ISSUES)
        grantProject(fixture.trackableId, imsManager, NodePermission.READ, TrackablePermission.MANAGE_IMS)

        assertRefused("publish issues to the IMSProject") { publish(reader, issueId, fixture.imsProjectId) }
        publish(issueManager, issueId, fixture.imsProjectId)
        assertRefused("publish issues to the IMSProject") { unpublish(reader, issueId, fixture.imsProjectId) }
        unpublish(imsManager, issueId, fixture.imsProjectId)
        publish(imsManager, issueId, fixture.imsProjectId)
        unpublish(issueManager, issueId, fixture.imsProjectId)
    }

    @Test
    fun `widening the sync policy needs ADMIN on the IMS`() {
        val fixture = createFixture()
        val user = createUser("syncer")
        grantIms(fixture.imsId, user, IMSPermission.SYNC_TRACKABLES)
        grantProject(fixture.trackableId, user, NodePermission.READ, TrackablePermission.MANAGE_IMS)
        val imsAdmin = createUser("imsadmin")
        grantIms(fixture.imsId, imsAdmin, NodePermission.ADMIN)
        grantProject(fixture.trackableId, imsAdmin, NodePermission.READ, TrackablePermission.MANAGE_IMS)
        val policy = SyncFieldGuardService.SYNC_POLICY_FIELD
        val p = fixture.imsProjectId

        // tightening is allowed (default ORIGINALS_ONLY -> LOCAL_ONLY), keeping as well
        updateImsProject(user, p, policy, """{"exportPolicy":"LOCAL_ONLY"}""")
        updateImsProject(user, p, policy, """{"exportPolicy":"LOCAL_ONLY","untrustedComments":"HOLD"}""")
        // widening is refused
        assertRefused("widen the sync policy") { updateImsProject(user, p, policy, """{"exportPolicy":"ALL"}""") }
        assertRefused("widen the sync policy") { updateImsProject(user, p, policy, null) }
        assertRefused("widen the sync policy") {
            updateImsProject(user, p, policy, """{"exportPolicy":"LOCAL_ONLY","untrustedComments":"IMPORT"}""")
        }
        // the refused updates did not change anything
        val stored = runBlocking { (nodeRepository.findById(p).awaitSingle() as IMSProject).templatedFields[policy] }
        assertEquals("HOLD", objectMapper.readTree(stored).path("untrustedComments").asString())
        // ADMIN on the IMS may widen, the user may tighten again
        updateImsProject(imsAdmin, p, policy, """{"exportPolicy":"ALL","untrustedComments":"IMPORT"}""")
        updateImsProject(user, p, policy, """{"exportPolicy":"ALL","untrustedComments":"HOLD"}""")
    }

    @Test
    fun `loosening a brake of the sync policy needs ADMIN on the IMS`() {
        val fixture = createFixture()
        val user = createUser("brakes")
        grantIms(fixture.imsId, user, IMSPermission.SYNC_TRACKABLES)
        grantProject(fixture.trackableId, user, NodePermission.READ, TrackablePermission.MANAGE_IMS)
        val imsAdmin = createUser("brakesadmin")
        grantIms(fixture.imsId, imsAdmin, NodePermission.ADMIN)
        grantProject(fixture.trackableId, imsAdmin, NodePermission.READ, TrackablePermission.MANAGE_IMS)
        val policy = SyncFieldGuardService.SYNC_POLICY_FIELD
        val p = fixture.imsProjectId

        // tighter brakes are allowed
        updateImsProject(user, p, policy, """{"hopLimit":3,"maxCopies":1,"maxCreatesPerCycle":10}""")
        // looser ones are refused, naming the key
        assertRefused("hopLimit") { updateImsProject(user, p, policy, """{"hopLimit":4,"maxCopies":1,"maxCreatesPerCycle":10}""") }
        assertRefused("maxCopies") { updateImsProject(user, p, policy, """{"hopLimit":3,"maxCopies":5,"maxCreatesPerCycle":10}""") }
        assertRefused("maxCreatesPerCycle") { updateImsProject(user, p, policy, """{"hopLimit":3,"maxCopies":1}""") }
        assertRefused("echoMatching") {
            updateImsProject(user, p, policy, """{"hopLimit":3,"maxCopies":1,"maxCreatesPerCycle":10,"echoMatching":false}""")
        }
        updateImsProject(imsAdmin, p, policy, """{"hopLimit":20,"maxCopies":5}""")
    }

    @Test
    fun `untrustedComments HOLD to IMPORT is a widening`() {
        val g = syncFieldGuardService
        assertTrue(g.isPolicyWidening(null, """{"untrustedComments":"IMPORT"}"""))
        assertTrue(g.isPolicyWidening("""{"untrustedComments":"HOLD"}""", """{"untrustedComments":"import"}"""))
        assertTrue(g.isPolicyWidening("""{"untrustedComments":"bogus"}""", """{"untrustedComments":"IMPORT"}"""))
        assertFalse(g.isPolicyWidening(null, """{"untrustedComments":"HOLD"}"""))
        assertFalse(g.isPolicyWidening("""{"untrustedComments":"IMPORT"}""", """{"untrustedComments":"HOLD"}"""))
        assertFalse(g.isPolicyWidening("""{"untrustedComments":"IMPORT"}""", null))
        assertFalse(g.isPolicyWidening(null, """{"untrustedComments":"bogus"}"""))
        assertFalse(g.isPolicyWidening(null, """{"untrustedComments":1}"""))
    }

    @Test
    fun `lastError and notification messages need MANAGE_IMS`() {
        val fixture = createFixture()
        runBlocking {
            syncStore.setState(
                fixture.imsProjectId, "status", """{"lastCycleAt":"2026-01-01T00:00:00Z","lastError":"secret",""" +
                        """"lastErrorAt":"2026-01-01T00:00:00Z","consecutiveFailures":1}""", null
            )
        }
        graphql(
            "mutation(${'$'}n: SyncNotificationInput!) { syncNotify(notification: ${'$'}n) }",
            mapOf("n" to mapOf("projectId" to fixture.imsProjectId, "severity" to "ERROR", "code" to "X",
                "message" to "raw response"))
        )
        val nobody = createUser("nobody")
        val reader = createUser("reader")
        grantProject(fixture.trackableId, reader, NodePermission.READ)
        val manager = createUser("manager")
        grantProject(fixture.trackableId, manager, NodePermission.READ, TrackablePermission.MANAGE_IMS)
        fun notifications(user: GropiusAuthorizationContext) = inTransaction {
            syncReadService.notifications(null, fixture.imsProjectId, true, 10, user)
        }
        fun status(user: GropiusAuthorizationContext) = inTransaction {
            syncReadService.status(fixture.imsProjectId, user)
        }

        assertEquals(emptyList(), notifications(nobody))
        val readerStatus = status(reader)
        assertNull(readerStatus.lastError)
        assertTrue(readerStatus.failing)
        val readerNotifications = notifications(reader)
        assertEquals(1, readerNotifications.size)
        assertEquals("", readerNotifications.single().message)
        assertEquals("X", readerNotifications.single().code)

        assertEquals("secret", status(manager).lastError)
        assertEquals("raw response", notifications(manager).single().message)
    }

    @Test
    fun `project patterns match like the sync engine`() {
        val g = syncFieldGuardService
        assertTrue(g.matchesProjectPattern("owner/repo", "owner/repo"))
        assertTrue(g.matchesProjectPattern("Owner/Repo", "oWNER/rEPO"))
        assertFalse(g.matchesProjectPattern("owner/repo", "owner/repo2"))
        assertTrue(g.matchesProjectPattern("owner/*", "owner/anything"))
        assertTrue(g.matchesProjectPattern("owner/*", "owner/"))
        assertFalse(g.matchesProjectPattern("owner/*", "owner/a/b"))
        assertFalse(g.matchesProjectPattern("owner/*", "owner"))
        assertTrue(g.matchesProjectPattern("owner/re*o", "owner/repo"))
        assertTrue(g.matchesProjectPattern("owner/*-svc", "owner/a-svc"))
        assertFalse(g.matchesProjectPattern("owner/*-svc", "owner/a-svc/x"))
        assertTrue(g.matchesProjectPattern("group/**", "group"))
        assertTrue(g.matchesProjectPattern("group/**", "group/a/b/c"))
        assertFalse(g.matchesProjectPattern("group/**", "groupx/a"))
        assertTrue(g.matchesProjectPattern("group/**/repo", "group/repo"))
        assertTrue(g.matchesProjectPattern("group/**/repo", "group/a/b/repo"))
        assertFalse(g.matchesProjectPattern("group/**/repo", "group/a/b/repo2"))
        assertTrue(g.matchesProjectPattern("**", "a/b"))
        assertTrue(g.matchesProjectPattern("**/x", "x"))
        assertTrue(g.matchesProjectPattern("a**b", "axxb"))
        assertFalse(g.matchesProjectPattern("a**b", "ax/xb"))
        assertTrue(g.matchesProjectPattern("own.r/(x)", "OWN.R/(X)"))
        assertFalse(g.matchesProjectPattern("own.r/x", "ownxr/x"))
    }

    @Test
    fun `IMSProjects outside allowed-projects need ADMIN on the IMS`() {
        val fixture = createFixture()
        val user = createUser("syncer")
        grantIms(fixture.imsId, user, IMSPermission.SYNC_TRACKABLES)
        grantProject(fixture.trackableId, user, NodePermission.READ, TrackablePermission.MANAGE_IMS)
        val imsAdmin = createUser("imsadmin")
        grantIms(fixture.imsId, imsAdmin, NodePermission.ADMIN)
        grantProject(fixture.trackableId, imsAdmin, NodePermission.READ, TrackablePermission.MANAGE_IMS)

        // null: no restriction
        createImsProject(user, fixture, "anyone/anything")

        setAllowedProjects(fixture, """["Allowed/*","group/**"]""")
        val created = createImsProject(user, fixture, "allowed/repo")
        createImsProject(user, fixture, "group/sub/repo")
        assertRefused("allowed-projects") { createImsProject(user, fixture, "other/repo") }
        assertRefused("allowed-projects") { createImsProject(user, fixture, "allowed/repo/x") }
        createImsProject(imsAdmin, fixture, "other/repo")

        // update: the new value must match
        updateImsProject(user, created.rawId!!, "project", "\"ALLOWED/other\"")
        assertRefused("allowed-projects") {
            updateImsProject(user, created.rawId!!, "project", "\"other/repo\"")
        }
        updateImsProject(imsAdmin, created.rawId!!, "project", "\"other/repo\"")
        // the fixture's IMSProject is outside the allowlist now: other fields can still be changed
        updateImsProject(user, fixture.imsProjectId, SyncFieldGuardService.SYNC_POLICY_FIELD, """{"exportPolicy":"LOCAL_ONLY"}""")

        // empty list: nothing allowed
        setAllowedProjects(fixture, "[]")
        assertRefused("allowed-projects") { createImsProject(user, fixture, "allowed/repo") }
        createImsProject(imsAdmin, fixture, "allowed/repo")
    }

    @Test
    fun `allowed-projects is ignored if the IMS template does not declare it`() {
        val fixture = createFixture(imsType = "noallowims", allowedProjects = false)
        // a stale value (e.g. of an older template version) has no effect
        inTransaction {
            val ims = nodeRepository.findById(fixture.imsId).awaitSingle() as IMS
            ims.templatedFields["allowed-projects"] = "[]"
            nodeRepository.save(ims).awaitSingle()
        }
        val user = createUser("syncer")
        grantIms(fixture.imsId, user, IMSPermission.SYNC_TRACKABLES)
        grantProject(fixture.trackableId, user, NodePermission.READ, TrackablePermission.MANAGE_IMS)
        createImsProject(user, fixture, "anyone/anything")
    }
}
