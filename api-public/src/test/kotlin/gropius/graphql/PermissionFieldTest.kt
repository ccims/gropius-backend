package gropius.graphql

import gropius.attachment.ApiPublicTestBase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PermissionFieldTest : ApiPublicTestBase() {

    @Test
    fun `asking for permissions of another type of node does not make the query fail`() {
        val user = createUser()
        val project = createProject(user)
        val node = graphql(
            user, """
            query(${'$'}id: ID!) {
                node(id: ${'$'}id) {
                    id
                    ... on Component { onComponent: hasPermission(permission: MANAGE_ISSUES) }
                    ... on Project { onProject: hasPermission(permission: MANAGE_ISSUES) }
                }
            }
            """, mapOf("id" to project)
        ).path("node")
        assertEquals(project, node.path("id").asText())
        assertTrue(node.path("onProject").asBoolean())
        assertTrue(node.path("onComponent").isMissingNode)
    }

}
