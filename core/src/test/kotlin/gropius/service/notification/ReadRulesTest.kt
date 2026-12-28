package gropius.service.notification

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A rule that does not check the user in each branch is refused */
class ReadRulesTest {

    private fun branch(user: String) = "EXISTS { MATCH (a)<-[:`NODE`]-(g:`NodePermission`) WHERE (g.allUsers = true OR (g)<--$user) }"

    private fun accepted(vararg users: String) = ReadRules.isBoundToUser(users.joinToString(" OR ") { branch(it) })

    @Test
    fun `each branch needs the user`() {
        assertTrue(accepted("(ruleUser)"))
        assertTrue(accepted("(ruleUser)", "(ruleUser)"))
        for (other in listOf("()", "(:`GropiusUser`)", "(other)", "(other:`GropiusUser`)", "(:`GropiusUser` {id: 'x'})")) {
            assertFalse(accepted(other), other)
            assertFalse(accepted("(ruleUser)", other), other)
            assertFalse(accepted(other, "(ruleUser)"), other)
        }
        assertFalse(ReadRules.isBoundToUser("true"))
    }
}
