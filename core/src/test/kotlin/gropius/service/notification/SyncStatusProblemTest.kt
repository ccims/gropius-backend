package gropius.service.notification

import gropius.service.notification.SyncProblemNotifier.ProjectStatus
import gropius.service.sync.SyncReadService.ReportedStatus
import java.time.OffsetDateTime
import kotlin.test.Test
import kotlin.test.assertEquals

class SyncStatusProblemTest {

    private val now = OffsetDateTime.now()

    /** All times in minutes before now */
    private fun status(
        project: String, cycle: Long?, success: Long?, failures: Int = 0, error: String? = null, service: String = "github"
    ) = ProjectStatus(
        project, service,
        ReportedStatus(cycle?.let { now.minusMinutes(it) }, error, null, success?.let { now.minusMinutes(it) }, failures)
    )

    private fun problems(vararg statuses: ProjectStatus) = SyncProblemNotifier.statusProblems(statuses.toList(), now).toMap()

    private fun problem(success: Long? = 0, failures: Int = 0, error: String? = null) =
        problems(status("a", 0, success, failures, error))["a"]

    @Test
    fun `a sync that works or was never started is no problem`() {
        assertEquals(null, problem())
        assertEquals(null, problem(error = "an old one"))
        assertEquals(null, problems(status("a", null, null))["a"])
    }

    @Test
    fun `failures count after an hour`() {
        assertEquals(null, problem(success = 50, failures = 50, error = "HTTP 502"))
        assertEquals(SyncProblem.SYNC_FAILING, problem(success = 70, failures = 70, error = "HTTP 502"))
        assertEquals(null, problem(success = null, failures = 59, error = "HTTP 502"))
        assertEquals(SyncProblem.SYNC_FAILING, problem(success = null, failures = 60, error = "HTTP 502"))
    }

    @Test
    fun `rate limits count after a day`() {
        assertEquals(null, problem(success = 600, failures = 100, error = "rate limited: until later"))
        assertEquals(SyncProblem.SYNC_FAILING, problem(success = 1500, failures = 900, error = "rate limited: until later"))
    }

    @Test
    fun `failures with a notification of the sync are not told twice`() {
        for (error in listOf(
            "auth: no token", "CONFIG_INVALID: no url", "MAPPING_INVALID: no json", "PROJECT_MOVED: to a/b",
            "PROJECT_IDENTITY_CHANGED: other id", "INCOMING_CURSOR_REJECTED: 422"
        )) {
            assertEquals(null, problem(success = 1500, failures = 900, error = error))
        }
    }

    @Test
    fun `the service does not run if none of its projects had a cycle for two hours`() {
        assertEquals(emptyMap(), problems(status("a", 110, 110), status("b", 600, 600)))
        assertEquals(
            mapOf("a" to SyncProblem.SYNC_STALE, "b" to SyncProblem.SYNC_STALE),
            problems(status("a", 130, 130), status("b", 600, 600), status("c", 1, 1, service = "jira"))
        )
    }

    @Test
    fun `a single project without a cycle for a day is failing`() {
        assertEquals(mapOf("b" to SyncProblem.SYNC_FAILING), problems(status("a", 1, 1), status("b", 1500, 1500)))
    }
}
