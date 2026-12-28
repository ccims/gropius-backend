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

    // ------------------------------------------------------------------ cohort sync (WP1b), design §3.7

    @Autowired
    lateinit var syncScopeService: gropius.service.sync.SyncScopeService

    @Autowired
    lateinit var syncActionService: gropius.service.sync.SyncActionService

    @Autowired
    lateinit var syncCatalogService: gropius.service.sync.SyncCatalogService

    private fun addToScope(user: GropiusAuthorizationContext, fixture: Fixture, trackableId: String) = inTransaction {
        syncScopeService.addTrackableToSyncScope(
            user, gropius.dto.input.sync.AddTrackableToSyncScopeInput(id(fixture.imsProjectId), id(trackableId))
        )
    }

    private fun removeFromScope(user: GropiusAuthorizationContext, fixture: Fixture, trackableId: String) = inTransaction {
        syncScopeService.removeTrackableFromSyncScope(
            user, gropius.dto.input.sync.RemoveTrackableFromSyncScopeInput(id(fixture.imsProjectId), id(trackableId))
        )
    }

    private fun scope(fixture: Fixture) = runBlocking { syncScopeService.scopeTrackableIds(fixture.imsProjectId) }

    private fun imsProject(fixture: Fixture) = runBlocking {
        nodeRepository.findById(fixture.imsProjectId).awaitSingle() as IMSProject
    }

    @Test
    fun `policy widening equals the sync-core vectors`() {
        val vectors = objectMapper.readTree(
            javaClass.getResourceAsStream("/cohort-sync/policy-widening-vectors.json")!!.readAllBytes()
        ).path("vectors")
        assertTrue(vectors.size() >= 54)
        for (vector in vectors.items()) {
            val old = objectMapper.writeValueAsString(vector.path("old"))
            val new = objectMapper.writeValueAsString(vector.path("new"))
            val expected = vector.path("widened").items().map { it.asString() }
            assertEquals(expected, syncFieldGuardService.policyWidening(old, new), "$old -> $new")
        }
        // fail closed for values only the cohort JTD (empty form for editForeignIssues) lets through
        assertEquals(listOf("editForeignIssues"), syncFieldGuardService.policyWidening(null, """{"editForeignIssues":"NONE"}"""))
        assertEquals(emptyList<String>(), syncFieldGuardService.policyWidening("""{"editForeignIssues":7}""", "{}"))
        assertEquals(listOf("mode"), syncFieldGuardService.policyWidening("""{"mode":"bogus"}""", """{"mode":"LIVE"}"""))
        assertEquals(listOf("mode"), syncFieldGuardService.policyWidening("""{"mode":"PAUSED"}""", """{"mode":"bogus"}"""))
    }

    @Test
    fun `cohort policy keys widen only with ADMIN on the IMS`() {
        val fixture = createFixture(imsType = "cohortpolicy")
        // the IMSProject template of this type gets the cohort sync-policy schema (gropius-sync JTD_SCHEMA_COHORT,
        // shortened): editForeignIssues in the JTD empty form
        inTransaction {
            val project = nodeRepository.findById(fixture.imsProjectId).awaitSingle() as IMSProject
            val template = project.template().value
            template.templateFieldSpecifications[SyncFieldGuardService.SYNC_POLICY_FIELD] =
                """{"nullable":true,"optionalProperties":{"exportPolicy":{"enum":["ALL","ORIGINALS_ONLY","LOCAL_ONLY"]},""" +
                        """"editForeignIssues":{"metadata":{"values":[false,true,"FIELDS","ALL"]}},""" +
                        """"mode":{"enum":["LIVE","DRY_RUN","PAUSED"]},"maxWritesPerCycle":{"type":"int32"},""" +
                        """"foreignCommentEdits":{"enum":["IGNORE","CORRECTION_NOTE"]}}}"""
            nodeRepository.save(template).awaitSingle()
        }
        val user = createUser("cohort")
        grantIms(fixture.imsId, user, IMSPermission.SYNC_TRACKABLES)
        grantProject(fixture.trackableId, user, NodePermission.READ, TrackablePermission.MANAGE_IMS)
        val imsAdmin = createUser("cohortadmin")
        grantIms(fixture.imsId, imsAdmin, NodePermission.ADMIN)
        grantProject(fixture.trackableId, imsAdmin, NodePermission.READ, TrackablePermission.MANAGE_IMS)
        val policy = SyncFieldGuardService.SYNC_POLICY_FIELD
        val p = fixture.imsProjectId
        val dryRun = """{"mode":"DRY_RUN","maxWritesPerCycle":10}"""
        updateImsProject(user, p, policy, dryRun)
        updateImsProject(user, p, policy, """{"mode":"PAUSED","maxWritesPerCycle":5}""")
        assertRefused("mode") { updateImsProject(user, p, policy, """{"mode":"LIVE","maxWritesPerCycle":5}""") }
        assertRefused("maxWritesPerCycle") { updateImsProject(user, p, policy, """{"mode":"PAUSED","maxWritesPerCycle":6}""") }
        assertRefused("editForeignIssues") {
            updateImsProject(user, p, policy, """{"mode":"PAUSED","maxWritesPerCycle":5,"editForeignIssues":"ALL"}""")
        }
        assertRefused("foreignCommentEdits") {
            updateImsProject(user, p, policy, """{"mode":"PAUSED","maxWritesPerCycle":5,"foreignCommentEdits":"CORRECTION_NOTE"}""")
        }
        updateImsProject(
            imsAdmin, p, policy,
            """{"mode":"LIVE","maxWritesPerCycle":5,"editForeignIssues":"ALL","foreignCommentEdits":"CORRECTION_NOTE"}"""
        )
        // narrowing again is fine; the sync-mapping field is an ordinary field (no template field in this fixture)
        updateImsProject(user, p, policy, """{"mode":"DRY_RUN","maxWritesPerCycle":5,"editForeignIssues":true}""")
    }

    @Test
    fun `sync scope changes need MANAGE_IMS on the IMSProject and MANAGE_IMS and EXPORT_ISSUES on the trackable`() {
        val fixture = createFixture()
        val component = createComponent(fixture.projectId)
        val manager = createUser("scopemanager")
        grantProject(fixture.trackableId, manager, NodePermission.READ, TrackablePermission.MANAGE_IMS)
        val noExport = createUser("noexport")
        grantProject(fixture.trackableId, noExport, NodePermission.READ, TrackablePermission.MANAGE_IMS)
        grantComponent(component, noExport, NodePermission.READ, TrackablePermission.MANAGE_IMS)
        val full = createUser("scopefull")
        grantProject(fixture.trackableId, full, NodePermission.READ, TrackablePermission.MANAGE_IMS)
        grantComponent(component, full, NodePermission.READ, TrackablePermission.MANAGE_IMS, TrackablePermission.EXPORT_ISSUES)
        val componentOnly = createUser("componentonly")
        grantComponent(
            component, componentOnly, NodePermission.READ, TrackablePermission.MANAGE_IMS, TrackablePermission.EXPORT_ISSUES
        )
        val reader = createUser("scopereader")
        grantProject(fixture.trackableId, reader, NodePermission.READ)
        grantComponent(component, reader, NodePermission.READ)

        assertRefused("MANAGE_IMS on the added Trackable") { addToScope(manager, fixture, component) }
        assertRefused("EXPORT_ISSUES on the added Trackable") { addToScope(noExport, fixture, component) }
        assertRefused("MANAGE_IMS on the Trackable of the IMSProject") { addToScope(componentOnly, fixture, component) }
        assertRefused("own Trackable") { addToScope(full, fixture, fixture.trackableId) }
        assertEquals(emptyList<String>(), scope(fixture))
        addToScope(full, fixture, component)
        addToScope(full, fixture, component)
        assertEquals(listOf(component), scope(fixture))

        assertRefused("remove the Trackable from the sync scope") { removeFromScope(reader, fixture, component) }
        removeFromScope(componentOnly, fixture, component)
        assertEquals(emptyList<String>(), scope(fixture))
        addToScope(full, fixture, component)
        removeFromScope(manager, fixture, component)
        assertEquals(emptyList<String>(), scope(fixture))
        // removing what is not in scope does nothing
        removeFromScope(manager, fixture, component)
    }

    @Test
    fun `scope candidates and the catalog are filtered by permissions`() {
        val fixture = createFixture()
        val candidateA = createComponent(fixture.projectId, "a")
        val candidateB = createComponent(fixture.projectId, "b")
        // a scope trackable outside the Project: READ on the Project does not grant READ on it
        val foreign = createComponent(null, "foreign")
        addToScope(fixture.admin, fixture, foreign)
        val reader = createUser("catreader")
        grantProject(fixture.trackableId, reader, NodePermission.READ)
        val manager = createUser("catmanager")
        grantProject(fixture.trackableId, manager, NodePermission.READ, TrackablePermission.MANAGE_IMS)
        val outsider = createUser("catoutsider")

        // components of the Project are readable with READ on the Project
        assertEquals(listOf(candidateA, candidateB), inTransaction {
            syncScopeService.scopeCandidates(fixture.imsProjectId, reader).map { it.rawId }
        })
        assertEquals(emptyList<String?>(), inTransaction {
            syncScopeService.scopeCandidates(fixture.imsProjectId, outsider).map { it.rawId }
        })

        assertNull(inTransaction { syncCatalogService.catalogFor(imsProject(fixture), reader) })
        val catalog = inTransaction { syncCatalogService.catalogFor(imsProject(fixture), manager) }!!
        assertEquals(listOf(fixture.trackableId), catalog.trackables.map { it.id })
        assertEquals(listOf(candidateA, candidateB), catalog.scopeCandidates.map { it.id })
        val full = runBlocking { syncCatalogService.catalog(fixture.imsProjectId) }
        assertEquals(full.revision, catalog.revision)
        assertEquals(listOf(fixture.trackableId, foreign), full.trackables.map { it.id })
        grantComponent(foreign, manager, NodePermission.READ)
        val readable = inTransaction { syncCatalogService.catalogFor(imsProject(fixture), manager) }!!
        assertEquals(listOf(fixture.trackableId, foreign), readable.trackables.map { it.id })
    }

    @Test
    fun `sync actions need MANAGE_IMS on the Trackable of the IMSProject`() {
        val fixture = createFixture()
        val issueId = importIssue(fixture, "act1")
        val foreign = createFixture()
        val foreignIssue = importIssue(foreign, "act2")
        val reader = createUser("actreader")
        grantProject(fixture.trackableId, reader, NodePermission.READ)
        val manager = createUser("actmanager")
        grantProject(fixture.trackableId, manager, NodePermission.READ, TrackablePermission.MANAGE_IMS)
        grantProject(foreign.trackableId, manager, NodePermission.READ)
        fun request(user: GropiusAuthorizationContext, kind: String, issue: String?, args: Any? = null) = inTransaction {
            syncActionService.request(
                user, gropius.dto.input.sync.RequestSyncActionInput(id(fixture.imsProjectId), kind, issue?.let { id(it) }, args)
            )
        }
        fun actions(user: GropiusAuthorizationContext) = inTransaction {
            syncActionService.actions(imsProject(fixture), true, 50, user).map { it.id }
        }
        fun cancel(user: GropiusAuthorizationContext, actionId: String) = inTransaction {
            syncActionService.cancel(user, gropius.dto.input.sync.CancelSyncActionInput(actionId))
        }

        assertRefused("manage sync actions") { request(reader, "RESYNC", issueId) }
        val action = request(manager, "RESYNC", issueId, json("""{"x":1}"""))
        assertEquals("PENDING", action.state.name)
        assertEquals(emptyList<String>(), actions(reader))
        assertEquals(listOf(action.id), actions(manager))
        assertRefused("neither on the Trackable") { request(manager, "DETACH", foreignIssue) }
        assertRefused("kind") { request(manager, "", null) }
        assertRefused("kind") { request(manager, "K".repeat(65), null) }
        request(manager, "K".repeat(64), null)
        assertRefused("JSON object") { request(manager, "REFRESH", null, json("[1]")) }
        assertRefused("16384") { request(manager, "REFRESH", null, json("""{"x":"${"y".repeat(16400)}"}""")) }

        assertRefused("manage sync actions") { cancel(reader, action.id) }
        assertEquals("CANCELLED", cancel(manager, action.id).state.name)
        assertRefused("not PENDING") { cancel(manager, action.id) }

        // about the whole project
        assertRefused("manage sync actions") { request(reader, "RESYNC", null) }
        val all = request(manager, "RESYNC", null)
        assertNull(all.issueId)
        assertRefused("manage sync actions") { cancel(reader, all.id) }
        assertEquals("CANCELLED", cancel(manager, all.id).state.name)
    }

    @Test
    fun `the sync report is redacted without MANAGE_IMS`() {
        val fixture = createFixture()
        val report = """{"schema":1,"generatedAt":"2026-12-11T00:00:00Z","cycle":3,""" +
                """"summary":{"mode":"DRY_RUN","mappingPresent":true,"mappingValid":true,""" +
                """"budget":{"maxWritesPerCycle":200,"used":0,"deferred":0},"counts":{}},""" +
                """"held":{"issues":[{"issueId":"secret"}]},"plan":{"exports":[]}}"""
        runBlocking { syncStore.setState(fixture.imsProjectId, "report", report, null) }
        val reader = createUser("repreader")
        grantProject(fixture.trackableId, reader, NodePermission.READ)
        val manager = createUser("repmanager")
        grantProject(fixture.trackableId, manager, NodePermission.READ, TrackablePermission.MANAGE_IMS)
        fun read(user: GropiusAuthorizationContext) = inTransaction { syncReadService.report(imsProject(fixture), user) }

        val redacted = read(reader)!!
        assertEquals(listOf("schema", "generatedAt", "cycle", "summary"), redacted.propertyNames().toList())
        assertEquals("DRY_RUN", redacted.path("summary").path("mode").asString())
        assertEquals(objectMapper.readTree(report), read(manager))
        // no report / not an object: null
        val other = createFixture()
        assertNull(inTransaction {
            syncReadService.report(nodeRepository.findById(other.imsProjectId).awaitSingle() as IMSProject, manager)
        })
        runBlocking { syncStore.setState(other.imsProjectId, "report", "[1]", null) }
        assertNull(inTransaction {
            syncReadService.report(nodeRepository.findById(other.imsProjectId).awaitSingle() as IMSProject, null)
        })
    }

    @Test
    fun `issues on scope trackables are in scope of a scoped token`() {
        val fixture = createFixture(imsType = "scopedims", token = SCOPED_TOKEN)
        val component = createComponent(fixture.projectId)
        val issue = importIssue(fixture, "tok1")
        moveIssue(issue, component)
        unlinkIssue(issue)
        val snapshot = "query(${'$'}id: String!) { syncIssueSnapshot(issueId: ${'$'}id) { id } }"
        assertHasErrors(graphqlRaw(snapshot, mapOf("id" to issue), SCOPED_TOKEN))
        addToScope(fixture.admin, fixture, component)
        assertEquals(issue, graphql(snapshot, mapOf("id" to issue), SCOPED_TOKEN).path("syncIssueSnapshot").path("id").asString())
        // a token of other IMS types still cannot see it
        assertHasErrors(graphqlRaw(snapshot, mapOf("id" to issue), OTHER_TOKEN))
    }
}

