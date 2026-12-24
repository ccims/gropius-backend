package gropius.attachment

import com.github.dockerjava.api.model.HostConfig
import com.github.dockerjava.api.model.PortBinding
import gropius.authorization.GropiusAuthorizationContext
import gropius.model.architecture.Project
import gropius.model.template.IssueState
import gropius.model.template.IssueTemplate
import gropius.model.template.IssueType
import gropius.model.user.GropiusUser
import gropius.model.user.permission.ProjectPermission
import gropius.repository.common.NodeRepository
import gropius.service.attachment.AttachmentDatabase
import gropius.service.attachment.AttachmentStorageConfiguration
import gropius.service.attachment.AttachmentStorageProperties
import gropius.service.attachment.BlobStore
import io.jsonwebtoken.Jwts
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.condition.EnabledIf
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.core.env.Environment
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.Date
import java.util.UUID
import kotlin.test.fail

/**
 * Starts the app on a random port with a real Neo4j, and with a directory or a real S3 server for the images
 */
@EnabledIf(
    value = "gropius.attachment.ApiPublicTestBase#neo4jAvailable",
    disabledReason = "needs Docker (Testcontainers) or -Dgropius.apipublic.test.neo4jUri"
)
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["graphglue.core.use-neo4j-plugin=true", "gropius.storage.max-image-bytes=1000000"]
)
@Import(ApiPublicTestBase.Storage::class)
abstract class ApiPublicTestBase {

    /** Puts a [TestBlobStore] in front of the configured storage */
    @TestConfiguration
    class Storage {
        @Bean
        @Primary
        fun testBlobStore(properties: AttachmentStorageProperties): TestBlobStore? =
            AttachmentStorageConfiguration().blobStore(properties)?.let(::TestBlobStore)
    }

    /** The real storage, with failures on request */
    class TestBlobStore(private val real: BlobStore) : BlobStore by real {
        /** Called before (`false`) and after (`true`) an object is written */
        @Volatile
        var onPut: suspend (Boolean) -> Unit = {}

        override suspend fun put(key: String, contentType: String, size: Long, content: Flow<ByteBuffer>) {
            onPut(false)
            real.put(key, contentType, size, content)
            onPut(true)
        }
    }

    @Autowired
    lateinit var environment: Environment

    @Autowired
    lateinit var objectMapper: ObjectMapper

    @Autowired
    lateinit var nodeRepository: NodeRepository

    @Autowired
    lateinit var database: AttachmentDatabase

    private val httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()

    class User(val id: String, val token: String, admin: Boolean) {
        val context = GropiusAuthorizationContext(id, !admin)
    }

    fun createUser(admin: Boolean = false): User = runBlocking {
        val name = "user-${UUID.randomUUID()}"
        val user = nodeRepository.save(GropiusUser(name, null, null, name, admin)).awaitSingle()
        User(user.rawId!!, token(user.rawId!!), admin)
    }

    /** Creates a project on which [users] may do everything with issues */
    fun createProject(vararg users: User): String {
        val project = runBlocking { nodeRepository.save(Project("Project ${UUID.randomUUID()}", "", null)).awaitSingle() }
        users.forEach { grant(project.rawId!!, it, *PERMISSIONS) }
        return project.rawId!!
    }

    fun grant(project: String, user: User, vararg entries: String): Unit = runBlocking {
        val permission = ProjectPermission("perm", "", entries.toMutableList(), false)
        permission.nodesWithPermission() += nodeRepository.findById(project).awaitSingle() as Project
        permission.users() += nodeRepository.findById(user.id).awaitSingle() as GropiusUser
        nodeRepository.save(permission).awaitSingle()
    }

    private val template: IssueTemplate by lazy {
        runBlocking {
            val template = IssueTemplate("Template ${UUID.randomUUID()}", "", mutableMapOf(), false, false)
            template.issueTypes() += IssueType("Bug", "", "M0 0")
            template.issueStates() += IssueState("Open", "", true)
            val id = nodeRepository.save(template).awaitSingle().rawId!!
            nodeRepository.findById(id).awaitSingle() as IssueTemplate
        }
    }

    class Issue(val id: String, val bodyId: String)

    fun createIssue(user: User, body: String, vararg projects: String): Issue {
        val input = runBlocking {
            mapOf(
                "title" to "Issue", "body" to body, "template" to template.rawId, "trackables" to projects.toList(),
                "type" to template.issueTypes().single().rawId, "state" to template.issueStates().single().rawId,
                "templatedFields" to emptyList<Any>()
            )
        }
        val issue = mutate(user, "createIssue", "issue { id body { id } }", input).path("issue")
        return Issue(issue.path("id").asString(), issue.path("body").path("id").asString())
    }

    fun comment(user: User, issue: Issue, body: String): String =
        mutate(user, "createIssueComment", "issueComment { id }", mapOf("issue" to issue.id, "body" to body))
            .path("issueComment").path("id").asString()

    fun editComment(user: User, id: String, body: String) =
        mutate(user, "updateIssueComment", "issueComment { id }", mapOf("id" to id, "body" to body))

    fun editBody(user: User, issue: Issue, body: String) =
        mutate(user, "updateBody", "body { id }", mapOf("id" to issue.bodyId, "body" to body))

    fun mutate(user: User, name: String, result: String, input: Map<String, Any?>): JsonNode {
        val type = name.replaceFirstChar { it.uppercase() } + "Input"
        val inputType = if (name.startsWith("delete")) "DeleteNodeInput" else type
        return graphql(user, "mutation(${'$'}input: $inputType!) { $name(input: ${'$'}input) { $result } }", mapOf("input" to input))
            .path(name)
    }

    /** Runs a GraphQL request, fails on errors */
    fun graphql(user: User, query: String, variables: Map<String, Any?> = emptyMap()): JsonNode {
        val body = objectMapper.writeValueAsString(mapOf("query" to query, "variables" to variables))
        val response = send("POST", "/graphql", user.token, body.toByteArray(), "Content-Type" to "application/json")
        val json = objectMapper.readTree(response.body())
        if (json.path("errors").size() > 0) fail("GraphQL errors: $json")
        return json.path("data")
    }

    fun send(
        method: String, path: String, token: String?, body: ByteArray? = null, vararg headers: Pair<String, String>,
        publisher: HttpRequest.BodyPublisher? = null
    ): HttpResponse<ByteArray> {
        val port = environment.getProperty("local.server.port")
        val content = publisher ?: body?.let(HttpRequest.BodyPublishers::ofByteArray) ?: HttpRequest.BodyPublishers.noBody()
        val request = HttpRequest.newBuilder(URI("http://localhost:$port$path")).method(method, content)
            .timeout(Duration.ofSeconds(60))
        headers.forEach { (name, value) -> request.header(name, value) }
        if (token != null) request.header("Authorization", "Bearer $token")
        return httpClient.send(request.build(), HttpResponse.BodyHandlers.ofByteArray())
    }

    fun HttpResponse<ByteArray>.json(): JsonNode = objectMapper.readTree(body())

    companion object {
        private val PERMISSIONS = arrayOf("READ", "CREATE_ISSUES", "COMMENT", "MODERATOR", "MANAGE_ISSUES")

        private val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

        fun token(
            userId: String, audience: String = "backend", validFor: Duration = Duration.ofMinutes(10),
            key: java.security.PrivateKey = keys.private
        ): String = Jwts.builder().subject(userId).audience().add(audience).and()
            .expiration(Date.from(Instant.now() + validFor)).signWith(key).compact()

        private val neo4jUri: String by lazy {
            System.getProperty("gropius.apipublic.test.neo4jUri") ?: run {
                val container = GenericContainer(DockerImageName.parse("ghcr.io/graphglue/neo4j:main"))
                    .withEnv("NEO4J_AUTH", "none")
                    .withExposedPorts(7687)
                    .withCreateContainerCmdModifier {
                        it.withHostConfig((it.hostConfig ?: HostConfig()).withPortBindings(PortBinding.parse("127.0.0.1::7687")))
                    }
                    .waitingFor(Wait.forLogMessage(".*Started\\.\\s*", 1).withStartupTimeout(Duration.ofMinutes(6)))
                container.start()
                "bolt://127.0.0.1:${container.getMappedPort(7687)}"
            }
        }

        private val directory by lazy {
            Files.createTempDirectory("gropius-attachments").also { it.toFile().deleteOnExit() }.resolve("blobs")
        }

        /** True if a Neo4j is configured or Docker is available for Testcontainers */
        @JvmStatic
        fun neo4jAvailable(): Boolean = System.getProperty("gropius.apipublic.test.neo4jUri") != null ||
                runCatching { org.testcontainers.DockerClientFactory.instance().isDockerAvailable }.getOrDefault(false)

        @JvmStatic
        @DynamicPropertySource
        fun properties(registry: DynamicPropertyRegistry) {
            registry.add("spring.neo4j.uri") { neo4jUri }
            registry.add("gropius.api.public.jwt-public-key") {
                val encoder = Base64.getEncoder()
                val key = encoder.encodeToString(keys.public.encoded)
                encoder.encodeToString("-----BEGIN PUBLIC KEY-----\n$key\n-----END PUBLIC KEY-----\n".toByteArray())
            }
            val s3 = System.getProperty("gropius.test.s3Endpoint")
            if (s3 == null) {
                registry.add("gropius.storage.type") { "directory" }
                registry.add("gropius.storage.directory") { directory.toString() }
            } else {
                registry.add("gropius.storage.type") { "s3" }
                registry.add("gropius.storage.s3.endpoint") { s3 }
                registry.add("gropius.storage.s3.bucket") { bucket }
                registry.add("gropius.storage.s3.access-key") { "gropius-test-access" }
                registry.add("gropius.storage.s3.secret-key") { "gropius-test-secret" }
            }
        }

        private val bucket = "public-${UUID.randomUUID()}"
    }
}
