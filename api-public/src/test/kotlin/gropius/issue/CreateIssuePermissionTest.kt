package gropius.issue

import gropius.attachment.ApiPublicTestBase
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class CreateIssuePermissionTest : ApiPublicTestBase() {

    private val owner by lazy { createUser() }

    private fun userWith(project: String, vararg permissions: String): User =
        createUser().also { grant(project, it, "READ", *permissions) }

    private fun issuesOf(project: String): Int = graphql(
        owner, "query(${'$'}id: ID!) { node(id: ${'$'}id) { ... on Project { issues { totalCount } } } }",
        mapOf("id" to project)
    ).path("node").path("issues").path("totalCount").asInt()

    private fun assertRefused(permission: String, action: () -> Unit) {
        assertContains(assertFailsWith<AssertionError> { action() }.message!!, permission)
    }

    @Test
    fun `each permission that includes creating issues is enough`() {
        val project = createProject(owner)
        val permissions = listOf("CREATE_ISSUES", "MANAGE_ISSUES", "MODERATOR", "ADMIN")
        permissions.forEach { createIssue(userWith(project, it), "Text", project) }
        assertEquals(permissions.size, issuesOf(project))
    }

    @Test
    fun `without the permission on every trackable nothing is created`() {
        val project = createProject(owner)
        val other = createProject(owner)
        val creator = userWith(project, "CREATE_ISSUES").also { grant(other, it, "READ", "COMMENT") }
        val refused = "create Issues on the Trackable"
        assertRefused(refused) { createIssue(userWith(project), "Text", project) }
        assertRefused(refused) { createIssue(userWith(project, "COMMENT"), "Text", project) }
        assertRefused(refused) { createIssue(creator, "Text", project, other) }
        assertEquals(0, issuesOf(project))
        assertEquals(0, issuesOf(other))
    }

    @Test
    fun `CREATE_ISSUES does not allow to change the created issue`() {
        val project = createProject(owner)
        val creator = userWith(project, "CREATE_ISSUES")
        val issue = createIssue(creator, "Text", project)
        assertRefused("manage the Issue") {
            mutate(creator, "changeIssueTitle", "titleChangedEvent { id }", mapOf("issue" to issue.id, "title" to "New"))
        }
    }

}
