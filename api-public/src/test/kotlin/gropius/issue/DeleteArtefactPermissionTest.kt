package gropius.issue

import gropius.attachment.ApiPublicTestBase
import gropius.model.template.ArtefactTemplate
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.runBlocking
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DeleteArtefactPermissionTest : ApiPublicTestBase() {

    private val owner by lazy { createUser() }

    private val template by lazy {
        runBlocking {
            nodeRepository.save(ArtefactTemplate("Template ${UUID.randomUUID()}", "", mutableMapOf(), false, false))
                .awaitSingle().rawId!!
        }
    }

    private fun createArtefact(project: String): String = mutate(
        owner, "createArtefact", "artefact { id }", mapOf(
            "trackable" to project, "template" to template, "file" to "https://example.org/file",
            "templatedFields" to emptyList<Any>()
        )
    ).path("artefact").path("id").asString()

    private fun delete(user: User, artefact: String) = mutate(user, "deleteArtefact", "id", mapOf("id" to artefact))

    private fun artefactsOf(project: String): Int = graphql(
        owner, "query(${'$'}id: ID!) { node(id: ${'$'}id) { ... on Project { artefacts { totalCount } } } }",
        mapOf("id" to project)
    ).path("node").path("artefacts").path("totalCount").asInt()

    @Test
    fun `an artefact is only deleted with the permission on its trackable`() {
        val project = createProject().also { grant(it, owner, "READ", "ADMIN") }
        val artefact = createArtefact(project)
        val reader = createUser().also { grant(project, it, "READ", "MANAGE_ISSUES") }
        val stranger = createUser().also { grant(createProject(), it, "ADMIN") }
        listOf(reader, stranger).forEach {
            assertContains(assertFailsWith<AssertionError> { delete(it, artefact) }.message!!, "manage Artefacts")
        }
        assertEquals(1, artefactsOf(project))

        delete(createUser().also { grant(project, it, "READ", "MANAGE_ARTEFACTS") }, artefact)
        assertEquals(0, artefactsOf(project))
    }

}
