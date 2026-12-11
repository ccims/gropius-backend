package gropius.apisync

import com.expediagroup.graphql.generator.scalars.ID
import gropius.authorization.GropiusAuthorizationContext
import gropius.model.architecture.IMS
import gropius.model.architecture.IMSProject
import gropius.model.architecture.Project
import gropius.model.template.IMSTemplate
import gropius.model.template.IssueState
import gropius.model.template.IssueTemplate
import gropius.model.template.IssueType
import gropius.model.user.GropiusUser
import gropius.model.user.permission.IMSPermission
import gropius.model.user.permission.ProjectPermission
import gropius.repository.common.NodeRepository
import gropius.repository.template.IMSTemplateRepository
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.condition.EnabledIf
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.core.env.Environment
import org.springframework.data.neo4j.core.transaction.ReactiveNeo4jTransactionManager
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.reactive.TransactionalOperator
import org.springframework.transaction.reactive.executeAndAwait
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.*
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Base class of the api-sync integration tests: starts the app (random port) against a Neo4j with the GraphGlue
 * plugin (Testcontainers `ghcr.io/graphglue/neo4j:main`, or `-Dgropius.apisync.test.neo4jUri=bolt://...`), and
 * provides a plain GraphQL client and fixtures. Skipped if neither is available (e.g. inside `docker build`).
 */
@EnabledIf(
    value = "gropius.apisync.ApiSyncTestBase#neo4jAvailable",
    disabledReason = "needs Docker (Testcontainers) or -Dgropius.apisync.test.neo4jUri"
)
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "gropius.api.sync.api-token=test-token",
        "gropius.api.sync.admin-token=test-admin-token",
        "gropius.api.sync.tokens=scopedims=test-scoped-token;otherims, thirdims = test-other-token",
        "gropius.api.sync.instance-name=test-instance",
        "gropius.core.create-indices-on-startup=true",
        "graphglue.core.use-neo4j-plugin=true"
    ]
)
abstract class ApiSyncTestBase {

    @Autowired
    lateinit var environment: Environment

    @Autowired
    lateinit var objectMapper: ObjectMapper

    @Autowired
    lateinit var nodeRepository: NodeRepository

    @Autowired
    lateinit var imsTemplateRepository: IMSTemplateRepository

    @Autowired
    lateinit var transactionManager: ReactiveNeo4jTransactionManager

    private val httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()

    /**
     * Executes a GraphQL request, returns the response JSON (with `data` and maybe `errors`)
     */
    fun graphqlRaw(query: String, variables: Map<String, Any?> = emptyMap(), token: String? = TOKEN): JsonNode {
        val port = environment.getProperty("local.server.port")
        val body = objectMapper.writeValueAsString(mapOf("query" to query, "variables" to variables))
        val builder = HttpRequest.newBuilder(URI("http://localhost:$port/graphql"))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
        if (token != null) {
            builder.header("Authorization", "Bearer $token")
        }
        val response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        return objectMapper.readTree(response.body())
    }

    /**
     * Executes a GraphQL request and fails on errors, returns `data`
     */
    fun graphql(query: String, variables: Map<String, Any?> = emptyMap(), token: String = TOKEN): JsonNode {
        val result = graphqlRaw(query, variables, token)
        val errors = result.path("errors")
        if (!errors.isMissingNode && errors.size() > 0) {
            fail("GraphQL errors: $errors")
        }
        return result.path("data")
    }

    /**
     * Runs [block] in a transaction (like an api-public mutation)
     */
    fun <T> inTransaction(block: suspend () -> T): T = runBlocking {
        TransactionalOperator.create(transactionManager).executeAndAwait { block() }
    }

    /**
     * Fixture: a Gropius project synced to an IMS of type [imsType] via an IMSProject
     */
    class Fixture(
        val projectId: String,
        val imsId: String,
        val imsProjectId: String,
        val trackableId: String,
        val adminId: String,
        val issueTemplateId: String,
        val openStateId: String,
        val closedStateId: String,
        val imsType: String = "testims"
    ) {
        val admin get() = GropiusAuthorizationContext(adminId, false)
    }

    /**
     * Registers templates for [imsType] (via api-sync) and creates an IMS + IMSProject + project + issue template
     */
    fun createFixture(imsType: String = "testims", token: String = TOKEN, allowedProjects: Boolean = true): Fixture = runBlocking {
        val templateId = ensureTemplates(imsType, token = token, allowedProjects = allowedProjects)
            .path("imsTemplateId").asString()
        val suffix = UUID.randomUUID().toString().take(8)
        val admin = nodeRepository.save(GropiusUser("Admin $suffix", null, null, "admin-$suffix", true))
            .awaitSingle() as GropiusUser

        // build template + types + states and save once (new related nodes are saved by cascade)
        val issueTemplate = IssueTemplate("Template $suffix", "", mutableMapOf(), false, false)
        val bug = IssueType("Bug", "", "M0 0")
        val open = IssueState("Open", "", true)
        val closed = IssueState("Closed", "", false)
        val other = IssueState("Duplicate", "", false)
        issueTemplate.issueTypes() += bug
        issueTemplate.issueStates() += listOf(open, closed, other)
        val savedTemplate = nodeRepository.save(issueTemplate).awaitSingle() as IssueTemplate
        val issueTemplateId = savedTemplate.rawId!!
        val states = (nodeRepository.findById(issueTemplateId).awaitSingle() as IssueTemplate).issueStates()
        val savedOpen = states.single { it.name == "Open" }
        val savedClosed = states.single { it.name == "Closed" }

        val project = nodeRepository.save(Project("Project $suffix", "", null)).awaitSingle() as Project
        val imsTemplate = imsTemplateRepository.findById(templateId).awaitSingle()
        val imsFields = imsTemplate.templateFieldSpecifications.keys.associateWith { "null" }.toMutableMap()
        imsFields["$imsType-url"] = "\"https://$imsType.example.org\""
        imsFields["default-template"] = "\"$issueTemplateId\""
        val ims = IMS("IMS $suffix", "", imsFields)
        ims.template().value = imsTemplate
        val savedIms = nodeRepository.save(ims).awaitSingle() as IMS
        val projectTemplate = imsTemplate.imsProjectTemplate().value
        val projectFields = projectTemplate.templateFieldSpecifications.keys.associateWith { "null" }.toMutableMap()
        projectFields["project"] = "\"owner/repo-$suffix\""
        val imsProject = IMSProject("IMSProject $suffix", "", projectFields)
        imsProject.template().value = projectTemplate
        imsProject.trackable().value = project
        imsProject.ims().value = savedIms
        val savedImsProject = nodeRepository.save(imsProject).awaitSingle() as IMSProject
        Fixture(
            project.rawId!!, savedIms.rawId!!, savedImsProject.rawId!!, project.rawId!!, admin.rawId!!,
            issueTemplateId, savedOpen.rawId!!, savedClosed.rawId!!, imsType
        )
    }

    /**
     * Calls syncEnsureTemplates with the standard field layout of sync-core's StandardImsTypeDescriptor
     */
    fun ensureTemplates(
        imsType: String, extraUserFields: Map<String, String> = emptyMap(), token: String = TOKEN,
        name: String = "Template $imsType", allowedProjects: Boolean = true,
        extraProjectFields: Map<String, String> = emptyMap()
    ): JsonNode {
        val common = mapOf(
            "default-type" to """{"nullable":true,"type":"string","metadata":{"gropius-node":"IssueType"}}""",
            "default-template" to """{"nullable":true,"type":"string","metadata":{"gropius-node":"IssueTemplate"}}""",
            "last-notification" to """{"nullable":true,"properties":{"title":{"type":"string"},"content":{"type":"string"}}}"""
        )
        val spec = mapOf(
            "imsType" to imsType,
            "name" to name,
            "description" to "test",
            "imsFields" to mapOf(
                "$imsType-url" to """{"type":"string"}""",
                "$imsType-api-url" to """{"nullable":true,"type":"string"}""",
                "sync-user" to """{"nullable":true,"type":"string","metadata":{"gropius-node":"IMSUser"}}"""
            ) + (if (allowedProjects) mapOf(
                "allowed-projects" to """{"nullable":true,"elements":{"type":"string"}}"""
            ) else emptyMap()) + common,
            "imsProjectFields" to mapOf(
                "project" to """{"type":"string"}""",
                "sync-policy" to """{"nullable":true,"optionalProperties":{"exportPolicy":{"enum":["ALL","ORIGINALS_ONLY","LOCAL_ONLY"]},""" +
                        """"untrustedComments":{"enum":["HOLD","IMPORT"]},"hopLimit":{"type":"int32"},""" +
                        """"maxCopies":{"type":"int32"},"maxCreatesPerCycle":{"type":"int32"},""" +
                        """"echoMatching":{"type":"boolean"}},"additionalProperties":true}"""
            ) + common + extraProjectFields,
            "imsIssueFields" to mapOf(
                "url" to """{"nullable":true,"type":"string"}""",
                "id" to """{"type":"string"}""",
                "number" to """{"nullable":true,"type":"string"}"""
            ),
            "imsUserFields" to mapOf(
                "username" to """{"nullable":true,"type":"string"}""",
                "is_bot" to """{"nullable":true,"type":"boolean"}""",
                "${imsType}_id" to """{"nullable":true,"type":"string"}"""
            ) + extraUserFields
        )
        return graphql(
            """
            mutation(${'$'}spec: SyncImsTemplateSpecInput!) {
              syncEnsureTemplates(spec: ${'$'}spec) { imsTemplateId created updated message }
            }
            """.trimIndent(), mapOf("spec" to spec), token
        ).path("syncEnsureTemplates")
    }

    /**
     * Ensures an IMSUser for a native user id
     */
    fun ensureUser(
        fixture: Fixture, nativeId: String, username: String = "user$nativeId", isBot: Boolean = false,
        token: String = TOKEN
    ): String {
        return graphql(
            """
            mutation(${'$'}imsId: String!, ${'$'}user: SyncNativeUserInput!, ${'$'}fields: JSON) {
              syncEnsureImsUser(imsId: ${'$'}imsId, user: ${'$'}user, templatedFields: ${'$'}fields)
            }
            """.trimIndent(),
            mapOf(
                "imsId" to fixture.imsId,
                "user" to mapOf("id" to nativeId, "username" to username, "displayName" to username.uppercase(), "isBot" to isBot),
                "fields" to mapOf("username" to username, "is_bot" to isBot, "${fixture.imsType}_id" to nativeId)
            ), token
        ).path("syncEnsureImsUser").asString()
    }

    /**
     * Creates a non-admin GropiusUser, returns its authorization context (with permission checks)
     */
    fun createUser(name: String = "user"): GropiusAuthorizationContext = runBlocking {
        val suffix = UUID.randomUUID().toString().take(8)
        val user = nodeRepository.save(GropiusUser("$name $suffix", null, null, "$name-$suffix", false))
            .awaitSingle() as GropiusUser
        GropiusAuthorizationContext(user.rawId!!, true)
    }

    /**
     * Grants [user] a ProjectPermission with [entries] (e.g. READ, MANAGE_IMS) on the Project [projectId]
     */
    fun grantProject(projectId: String, user: GropiusAuthorizationContext, vararg entries: String): Unit = runBlocking {
        val permission = ProjectPermission("perm", "", entries.toMutableList(), false)
        permission.nodesWithPermission() += nodeRepository.findById(projectId).awaitSingle() as Project
        permission.users() += nodeRepository.findById(user.userId).awaitSingle() as GropiusUser
        nodeRepository.save(permission).awaitSingle()
    }

    /**
     * Grants [user] an IMSPermission with [entries] (e.g. SYNC_TRACKABLES, ADMIN) on the IMS [imsId]
     */
    fun grantIms(imsId: String, user: GropiusAuthorizationContext, vararg entries: String): Unit = runBlocking {
        val permission = IMSPermission("perm", "", entries.toMutableList(), false)
        permission.nodesWithPermission() += nodeRepository.findById(imsId).awaitSingle() as IMS
        permission.users() += nodeRepository.findById(user.userId).awaitSingle() as GropiusUser
        nodeRepository.save(permission).awaitSingle()
    }

    companion object {
        const val TOKEN = "test-token"

        /** Admin token (migration mutations) */
        const val ADMIN_TOKEN = "test-admin-token"

        /** Token scoped to the IMS type `scopedims` */
        const val SCOPED_TOKEN = "test-scoped-token"

        /** Token scoped to the IMS types `otherims` and `thirdims` */
        const val OTHER_TOKEN = "test-other-token"

        private val neo4jUri: String by lazy {
            System.getProperty("gropius.apisync.test.neo4jUri") ?: run {
                val container = GenericContainer(DockerImageName.parse("ghcr.io/graphglue/neo4j:main"))
                    .withEnv("NEO4J_AUTH", "none")
                    .withExposedPorts(7687)
                    .waitingFor(Wait.forLogMessage(".*Started\\.\\s*", 1).withStartupTimeout(Duration.ofMinutes(6)))
                container.start()
                "bolt://${container.host}:${container.getMappedPort(7687)}"
            }
        }

        /** True if a Neo4j is configured or Docker is available for Testcontainers */
        @JvmStatic
        fun neo4jAvailable(): Boolean = System.getProperty("gropius.apisync.test.neo4jUri") != null ||
                runCatching { org.testcontainers.DockerClientFactory.instance().isDockerAvailable }.getOrDefault(false)

        @JvmStatic
        @DynamicPropertySource
        fun neo4jProperties(registry: DynamicPropertyRegistry) {
            registry.add("spring.neo4j.uri") { neo4jUri }
        }

        /** Converts a string id to an [ID] */
        fun id(value: String) = ID(value)

        /** Asserts that a GraphQL response has errors */
        fun assertHasErrors(response: JsonNode) {
            assertTrue(response.path("errors").size() > 0, "expected GraphQL errors in $response")
        }
    }
}
