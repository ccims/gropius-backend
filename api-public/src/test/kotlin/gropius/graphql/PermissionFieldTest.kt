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
                    ... on Component { manageComponent: hasPermission(permission: ADMIN) }
                    ... on Project { manageProject: hasPermission(permission: ADMIN) }
                }
            }
            """, mapOf("id" to project)
        ).path("node")
        assertEquals(project, node.path("id").asText())
        assertTrue(node.path("manageProject").asBoolean())
        assertTrue(node.path("manageComponent").isMissingNode)
    }

}
