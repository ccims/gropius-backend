package gropius.architecture

import gropius.attachment.ApiPublicTestBase
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PropagationConfigTest : ApiPublicTestBase() {

    private val config: ObjectNode by lazy {
        objectMapper.readTree(
            """{
                "version": 1,
                "schemas": {"copy": {
                    "name": "Copy", "template": true, "type": true, "state": true, "title": null,
                    "templatedFields": {"a": {"value": [1, 2.5, null, {"b": "ä"}]}}, "characteristics": []
                }},
                "interComponentRules": [{
                    "name": "Rule", "filterIssue": {}, "filterRelation": {"and": [{}, {"not": {"template": ["t"]}}]},
                    "filterRelationStart": {}, "filterRelationEnd": {}, "direction": "forward", "schema": "copy"
                }],
                "intraComponentRules": []
            }"""
        ) as ObjectNode
    }

    private val reader by lazy { createUser() }

    /** Creates a project on which [reader] has READ and the returned user has ADMIN */
    private fun projectWithAdmin(): Pair<String, User> {
        val admin = createUser()
        val project = createProject(reader)
        grant(project, admin, "READ", "ADMIN")
        return project to admin
    }

    private fun read(project: String, user: User = reader): JsonNode =
        graphql(
            user, "query(${'$'}id: ID!) { node(id: ${'$'}id) { ... on Project { propagationConfig } } }",
            mapOf("id" to project)
        ).path("node").path("propagationConfig")

    /** Updates the project, returns the config in the payload */
    private fun update(project: String, user: User, vararg changes: Pair<String, Any?>): JsonNode =
        mutate(user, "updateProject", "project { propagationConfig }", mapOf("id" to project, *changes))
            .path("project").path("propagationConfig")

    /** Updates the project, returns the message of the only error */
    private fun updateRefused(project: String, user: User, value: Any?): String {
        val query = "mutation(${'$'}input: UpdateProjectInput!) { updateProject(input: ${'$'}input) { project { id } } }"
        val variables = mapOf("input" to mapOf("id" to project, "name" to "Changed", "propagationConfig" to value))
        val body = objectMapper.writeValueAsBytes(mapOf("query" to query, "variables" to variables))
        val errors = send("POST", "/graphql", user.token, body, "Content-Type" to "application/json").json().path("errors")
        return errors.single().path("message").asString()
    }

    @Test
    fun `set, keep, replace and remove`() {
        val (project, admin) = projectWithAdmin()
        assertTrue(read(project).isNull)

        assertEquals(config, update(project, admin, "propagationConfig" to config))
        assertEquals(config, read(project))

        assertEquals(config, update(project, admin, "description" to "New"))
        assertEquals(config, read(project))

        val other = config.deepCopy().also { it.set("interComponentRules", objectMapper.createArrayNode()) }
        assertEquals(other, update(project, admin, "propagationConfig" to other))
        assertEquals(other, read(project))

        assertTrue(update(project, admin, "propagationConfig" to null).isNull)
        assertTrue(read(project).isNull)
    }

    @Test
    fun `set and remove with literals in the query`() {
        val (project, admin) = projectWithAdmin()
        fun update(value: String) = graphql(
            admin, """mutation { updateProject(input: {id: "$project", propagationConfig: $value}) { project { id } } }"""
        )
        update("{version: 1, schemas: {}, interComponentRules: [], intraComponentRules: []}")
        assertEquals(1, read(project).path("version").asInt())
        update("null")
        assertTrue(read(project).isNull)
    }

    @Test
    fun `an invalid document changes nothing`() {
        val (project, admin) = projectWithAdmin()
        update(project, admin, "name" to "Before", "propagationConfig" to config)
        val invalid = config.deepCopy().also {
            (it.at("/interComponentRules/0/filterRelation/and/0") as ObjectNode).put("name", "x")
        }
        assertContains(
            updateRefused(project, admin, invalid), "interComponentRules[0].filterRelation.and[0].name: unknown key"
        )
        assertContains(updateRefused(project, admin, listOf(config)), "Invalid propagationConfig: must be an object")
        assertContains(updateRefused(project, admin, "text"), "Invalid propagationConfig: must be an object")
        assertEquals(config, read(project))
        val name = graphql(admin, """{ node(id: "$project") { ... on Project { name } } }""").path("node").path("name")
        assertEquals("Before", name.asString())
    }

    @Test
    fun `only an admin of the project may change it`() {
        val (project, admin) = projectWithAdmin()
        update(project, admin, "propagationConfig" to config)
        val viewManager = createUser().also { grant(project, it, "READ", "MANAGE_VIEWS") }
        for (user in listOf(reader, viewManager, projectWithAdmin().second)) {
            for (value in listOf(config, null)) {
                assertContains(updateRefused(project, user, value), "permission", ignoreCase = true)
            }
        }
        assertEquals(config, read(project))
    }

    @Test
    fun `it is not readable without READ on the project`() {
        val (project, admin) = projectWithAdmin()
        update(project, admin, "propagationConfig" to config)
        val query = """{ node(id: "$project") { ... on Project { propagationConfig } } }"""
        val body = objectMapper.writeValueAsBytes(mapOf("query" to query))
        val response = send("POST", "/graphql", createUser().token, body, "Content-Type" to "application/json").json()
        assertTrue(response.path("data").path("node").path("propagationConfig").let { it.isNull || it.isMissingNode })
    }

    @Test
    fun `a document of the maximum size fits into a request`() {
        val (project, admin) = projectWithAdmin()
        val large = config.deepCopy()
        val value = large.at("/schemas/copy/templatedFields/a/value/3") as ObjectNode
        value.put("b", "")
        value.put("b", "a".repeat(256 * 1024 - objectMapper.writeValueAsBytes(large).size))
        assertEquals(large, update(project, admin, "propagationConfig" to large))
        assertEquals(large, read(project))
        value.put("b", value.path("b").asString() + "a")
        assertContains(updateRefused(project, admin, large), "larger than 256 KiB")
    }

}
