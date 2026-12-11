package gropius.apisync

import gropius.model.sync.SyncGraph
import gropius.model.user.permission.NodePermission
import gropius.model.user.permission.TrackablePermission
import gropius.service.sync.SyncReadScope
import gropius.service.sync.SyncReadService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.neo4j.core.ReactiveNeo4jClient
import org.junit.jupiter.api.Test
import java.util.*
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * api-public resolves `Issue.syncNotifications` / `Issue.syncLinks` once per issue, concurrently. A list of a few
 * hundred issues used to fail with "Connection pool pending acquisition queue is full" (e2e-gitlab-2 F4): every issue
 * started its own query plus four permission queries at once. [SyncReadScope] bounds the concurrent database calls of
 * a request and memoizes the permission checks per IMSProject.
 */
class SyncReadConcurrencyTest : ApiSyncTestBase() {

    @Autowired
    lateinit var syncReadService: SyncReadService

    @Autowired
    lateinit var neo4jClient: ReactiveNeo4jClient

    @Test
    fun `notifications of a few hundred issues resolved concurrently in one request do not exhaust the pool`() {
        val fixture = createFixture()
        val prefix = "issue-" + UUID.randomUUID().toString().take(8) + "-"
        val count = 300
        neo4jClient.query(
            """
            UNWIND range(1, ${'$'}count) AS i
            CREATE (:${SyncGraph.NOTIFICATION} {
                id: randomUUID(), projectId: ${'$'}projectId, issueId: ${'$'}prefix + toString(i),
                severity: 'WARNING', code: 'X', message: 'detail ' + toString(i), createdAt: datetime()
            })
            """.trimIndent()
        ).bind(count.toLong()).to("count").bind(fixture.imsProjectId).to("projectId").bind(prefix).to("prefix")
            .run().block()
        val manager = createUser("manager")
        grantProject(fixture.trackableId, manager, NodePermission.READ, TrackablePermission.MANAGE_IMS)
        val reader = createUser("reader")
        grantProject(fixture.trackableId, reader, NodePermission.READ)
        val nobody = createUser("nobody")

        // like api-public: no transaction, all issues of the list at once, one scope per request
        fun resolveAll(user: gropius.authorization.GropiusAuthorizationContext) = runBlocking(Dispatchers.IO) {
            val scope = SyncReadScope()
            (1..count).map { i ->
                async { syncReadService.notifications(prefix + i, null, false, 50, user, scope) }
            }.awaitAll()
        }

        val managed = resolveAll(manager)
        assertEquals(count, managed.size)
        managed.forEachIndexed { index, notifications ->
            assertEquals(listOf("detail ${index + 1}"), notifications.map { it.message })
        }
        val read = resolveAll(reader)
        assertTrue(read.all { it.size == 1 && it.single().message == "" }, "READ only: messages are redacted")
        assertTrue(resolveAll(nobody).all { it.isEmpty() }, "no READ: nothing")
    }
}
