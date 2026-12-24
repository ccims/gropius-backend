package gropius.apisync

import gropius.authorization.GropiusAuthorizationContext
import gropius.model.issue.Issue
import gropius.service.attachment.AttachmentCleanup
import gropius.service.attachment.AttachmentDatabase
import gropius.service.attachment.AttachmentException
import gropius.service.attachment.AttachmentReference
import gropius.service.attachment.AttachmentService
import gropius.service.issue.IssueService
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import tools.jackson.databind.JsonNode
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.imageio.ImageIO
import kotlin.random.Random
import kotlin.test.assertEquals

/** What the sync does with attachments, as `GraphQLAttachmentSyncApi` in sync-core sends it */
abstract class AttachmentSyncTestBase : ApiSyncTestBase() {

    @Autowired
    lateinit var attachmentService: AttachmentService

    @Autowired
    lateinit var issueService: IssueService

    @Autowired
    lateinit var database: AttachmentDatabase

    @Autowired
    lateinit var cleanup: AttachmentCleanup

    private val http = HttpClient.newHttpClient()

    /** The database may be the one of an earlier run, whose storage was another directory */
    @BeforeEach
    fun newStorage() {
        if (isNew.getAndSet(false)) cypher("MATCH (n:AttachmentCleanup|AttachmentUnknownObject|AttachmentToken|AttachmentDiscarded) DELETE n")
    }

    val port: Int get() = environment.getProperty("local.server.port")!!.toInt()

    /** One IMSProject, with the token of the sync service that owns it */
    inner class Tracker(val fixture: Fixture, val project: String, val token: String) {

        private val author by lazy { ensureUser(fixture, UUID.randomUUID().toString(), "author", token = token) }

        fun graphqlRaw(query: String, variables: Map<String, Any?>) = graphqlRaw(query, variables, token)

        private fun links(query: String, field: String, vararg variables: Pair<String, Any?>): List<JsonNode> =
            graphql(query, mapOf(*variables), token).path(field).items()

        fun registerRaw(files: List<Map<String, Any?>>, projectId: String = project) = graphqlRaw(
            "mutation(\$projectId: String!, \$files: [SyncRegisterAttachmentInput!]!) { syncRegisterAttachments(projectId: \$projectId, files: \$files) { $LINK } }",
            mapOf("projectId" to projectId, "files" to files)
        )

        fun register(vararg files: Map<String, Any?>): List<JsonNode> =
            registerRaw(files.toList()).also { assertEquals(0, it.path("errors").size(), "$it") }
                .path("data").path("syncRegisterAttachments").items()

        /** Registers one new file, returns the id of its attachment */
        fun registerNew(): String = register(file(UUID.randomUUID().toString())).single().path("attachment").path("id").asString()

        /** @param issue the issue whose text is written, required with [ids] */
        fun linksRaw(keys: List<String> = emptyList(), ids: List<String> = emptyList(), issue: String? = null): JsonNode = graphqlRaw(
            """query(${'$'}projectId: String!, ${'$'}keys: [String!]!, ${'$'}attachmentIds: [String!]!, ${'$'}issueId: String) {
                syncAttachmentLinks(projectId: ${'$'}projectId, keys: ${'$'}keys, attachmentIds: ${'$'}attachmentIds, issueId: ${'$'}issueId) { $LINK } }""",
            mapOf("projectId" to project, "keys" to keys, "attachmentIds" to ids, "issueId" to issue)
        )

        fun links(keys: List<String> = emptyList(), ids: List<String> = emptyList(), issue: String? = null): List<JsonNode> =
            linksRaw(keys, ids, issue).also { assertEquals(0, it.path("errors").size(), "$it") }
                .path("data").path("syncAttachmentLinks").items()

        /** What the server knows about a file, whatever text refers to it */
        fun attachment(id: String): JsonNode = cypher(
            "MATCH (l:SyncAttachmentLink {projectId: \$p})-[:SYNC_ATTACHMENT]->(:Attachment {id: \$id}) RETURN l.refKey AS key", "p" to project, "id" to id
        ).single().let { links(keys = listOf(it["key"] as String)).single().path("attachment") }

        fun wanted(limit: Int = 100): List<String> = links(
            "query(\$projectId: String!, \$limit: Int!) { syncWantedAttachments(projectId: \$projectId, limit: \$limit) { $LINK } }",
            "syncWantedAttachments", "projectId" to project, "limit" to limit
        ).map { it.path("attachment").path("id").asString() }

        fun upsertRaw(id: String, issue: String, state: String, vararg more: Pair<String, Any?>) = graphqlRaw(
            "mutation(\$link: SyncAttachmentLinkInput!) { syncUpsertAttachmentLink(link: \$link) { $LINK } }",
            mapOf("link" to mapOf("projectId" to project, "attachmentId" to id, "issueId" to issue, "state" to state, *more))
        )

        fun upsert(id: String, issue: String, state: String, vararg more: Pair<String, Any?>): JsonNode =
            upsertRaw(id, issue, state, *more).also { assertEquals(0, it.path("errors").size(), "$it") }
                .path("data").path("syncUpsertAttachmentLink")

        fun missingRaw(id: String, reason: String, retryAt: OffsetDateTime? = null) = graphqlRaw(
            """
            mutation(${'$'}projectId: String!, ${'$'}attachmentId: String!, ${'$'}reason: SyncAttachmentReason!, ${'$'}retryAt: DateTime) {
              syncReportAttachmentMissing(projectId: ${'$'}projectId, attachmentId: ${'$'}attachmentId, reason: ${'$'}reason, retryAt: ${'$'}retryAt) { $INFO }
            }
            """.trimIndent(),
            mapOf("projectId" to project, "attachmentId" to id, "reason" to reason, "retryAt" to retryAt?.toString())
        )

        fun missing(id: String, reason: String, retryAt: OffsetDateTime? = null): JsonNode =
            missingRaw(id, reason, retryAt).path("data").path("syncReportAttachmentMissing")

        fun put(id: String, bytes: ByteArray, projectId: String = project): HttpResponse<ByteArray> =
            send(id, projectId, token) { PUT(HttpRequest.BodyPublishers.ofByteArray(bytes)) }

        fun get(id: String, projectId: String = project): HttpResponse<ByteArray> = send(id, projectId, token) { GET() }

        /**
         * Imports a native issue, returns its id
         *
         * @param translated what the sync says it has translated in [body], null = it does not say anything
         */
        fun import(
            body: String, changes: List<Map<String, Any?>> = emptyList(), trackables: List<String>? = null,
            translated: Collection<String>? = AttachmentReference.findIn(body)
        ): String {
            val nativeId = UUID.randomUUID().toString()
            val input = mapOf(
                "nativeId" to nativeId, "nativeNumber" to "1", "origin" to "x:issue:$nativeId", "decision" to "NEW_ORIGINAL",
                "createdAt" to "2020-01-01T10:00:00Z", "authorImsUserId" to author, "title" to "t", "body" to body,
                "open" to true, "changes" to changes, "trackableIds" to trackables
            ) + translated(translated)
            return graphql(
                "mutation(\$p: String!, \$i: SyncImportIssueInput!) { syncImportIssue(projectId: \$p, input: \$i) { issueId } }",
                mapOf("p" to project, "i" to input), token
            ).path("syncImportIssue").path("issueId").asString()
        }

        private fun translated(ids: Collection<String>?) = if (ids == null) emptyMap() else mapOf("attachmentIds" to ids.toList())

        /** A change of a text says that the sync has translated all references in it */
        fun change(type: String, at: String, vararg more: Pair<String, Any?>): Map<String, Any?> =
            mapOf("type" to type, "at" to at, "actorImsUserId" to author) +
                    translated((more.toMap()["body"] as String?)?.let(AttachmentReference::findIn)) + more

        fun comment(body: String, at: String = "2020-01-02T10:00:00Z"): Map<String, Any?> {
            val nativeId = UUID.randomUUID().toString()
            return change(
                "commentAdded", at, "body" to body, "origin" to "x:comment:$nativeId",
                "link" to mapOf("nativeId" to nativeId, "nativeIssueId" to "1", "decision" to "NEW_ORIGINAL")
            )
        }

        fun applyRaw(issue: String, vararg changes: Map<String, Any?>) = graphqlRaw(
            "mutation(\$i: String!, \$p: String!, \$c: [SyncIncomingChangeInput!]!) { syncApplyChanges(issueId: \$i, projectId: \$p, changes: \$c) { createdComments { id } } }",
            mapOf("i" to issue, "p" to project, "c" to changes.toList())
        )

        /** Applies changes, returns the ids of new comments */
        fun apply(issue: String, vararg changes: Map<String, Any?>): List<String> =
            applyRaw(issue, *changes).also { assertEquals(0, it.path("errors").size(), "$it") }
                .path("data").path("syncApplyChanges").path("createdComments").items().map { it.path("id").asString() }

        /** The project copies the issue to its tracker, as the engine does before it writes there */
        fun export(issue: String) {
            graphql(
                "mutation(\$l: SyncLinkInput!) { syncUpsertLink(link: \$l) { id } }",
                mapOf(
                    "l" to mapOf(
                        "projectId" to project, "kind" to "ISSUE", "nodeId" to issue, "nativeId" to UUID.randomUUID().toString(),
                        "origin" to "x:issue:$issue", "owned" to true, "decision" to "NEW_ORIGINAL"
                    )
                ), token
            )
        }
    }

    fun tracker(imsType: String = "testims", token: String = TOKEN) =
        createFixture(imsType, token).let { Tracker(it, it.imsProjectId, token) }

    /** Another tracker for the same Gropius project */
    fun trackerFor(other: Tracker, imsType: String, token: String): Tracker {
        val fixture = createFixture(imsType, token)
        return Tracker(fixture, createImsProjectFor(fixture, other.fixture.projectId), token)
    }

    fun send(id: String, projectId: String?, token: String?, method: HttpRequest.Builder.() -> HttpRequest.Builder): HttpResponse<ByteArray> {
        val query = projectId?.let { "?projectId=$it" } ?: ""
        val request = HttpRequest.newBuilder(URI("http://localhost:$port/attachments/$id/content$query")).method()
        token?.let { request.header("Authorization", "Bearer $it") }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray())
    }

    fun json(response: HttpResponse<ByteArray>): JsonNode = objectMapper.readTree(response.body())

    fun file(key: String, address: String = "https://tracker.example.org/$key", name: String = "a.png") = mapOf(
        "ref" to mapOf("key" to key, "address" to address), "name" to name, "sourceUrl" to "https://tracker.example.org/$key",
        "issue" to mapOf("id" to "77", "number" to "7")
    )

    fun ref(key: String) = "ref" to mapOf("key" to key, "address" to "https://tracker.example.org/$key")

    fun image(id: String) = "![image](${AttachmentReference.of(id)})"

    fun code(result: JsonNode): String? = result.path("errors").items().single().path("extensions").path("code").let {
        if (it.isString) it.asString() else null
    }

    fun upload(user: GropiusAuthorizationContext, bytes: ByteArray = png()): String =
        runBlocking { attachmentService.upload(user, "u.png", flowOf(ByteBuffer.wrap(bytes))).id }

    /** Whether the user gets the content in Gropius: the HTTP status of api-public */
    fun status(user: GropiusAuthorizationContext, id: String): Int = runBlocking {
        try {
            attachmentService.open(user, id)
            200
        } catch (e: AttachmentException) {
            e.error.status
        }
    }

    fun <T> withIssue(id: String, block: suspend (Issue) -> T): T =
        inTransaction { block(nodeRepository.findById(id).awaitSingle() as Issue) }

    fun cypher(query: String, vararg parameters: Pair<String, Any?>): List<Map<String, Any?>> =
        runBlocking { database.query(query, *parameters) }

    /** Issues an attachment belongs to; both relations of the binding have to agree */
    fun issuesOf(id: String): Set<Any?> {
        val issues = cypher("MATCH (i:Issue)-[:ATTACHMENT]->(:Attachment {id: \$id}) RETURN i.id AS id", "id" to id)
        val access = cypher("MATCH (i:Issue)<-[:_ATTACHMENT {READ: true}]-(:Attachment {id: \$id}) RETURN i.id AS id", "id" to id)
        assertEquals(issues.toSet(), access.toSet())
        return issues.map { it["id"] }.toSet()
    }

    companion object {
        private val isNew = AtomicBoolean(true)
        const val INFO = "id name state reason contentType size sha256 sourceUrl"
        const val LINK = "projectId attachment { $INFO } ref { key address } state owned reason retryAt issue { id number }"

        fun png(width: Int = 40): ByteArray {
            val image = BufferedImage(width, 30, BufferedImage.TYPE_INT_RGB)
            for (x in 0 until width) for (y in 0 until 30) image.setRGB(x, y, Random.nextInt())
            return ByteArrayOutputStream().also { check(ImageIO.write(image, "png", it)) }.toByteArray()
        }
    }
}
