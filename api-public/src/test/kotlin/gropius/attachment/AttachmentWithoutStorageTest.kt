package gropius.attachment

import gropius.service.attachment.AttachmentCleanup
import gropius.service.attachment.AttachmentService
import gropius.service.attachment.BlobStore
import kotlinx.coroutines.runBlocking
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Autowired
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Without a configured storage everything but uploads works as before */
class AttachmentWithoutStorageTest : ApiPublicTestBase() {

    @Autowired
    lateinit var blobStore: ObjectProvider<BlobStore>

    @Autowired
    lateinit var attachmentService: AttachmentService

    @Autowired
    lateinit var cleanup: AttachmentCleanup

    @Test
    fun `issues work and uploads are refused`() {
        assertNull(blobStore.ifAvailable)
        assertNull(attachmentService.limits)
        val user = createUser()
        assertTrue(graphql(user, "{ attachmentLimits { maxBytes contentTypes } }").path("attachmentLimits").isNull)

        val text = "![x](gropius-attachment:${UUID.randomUUID()}) ![y](data:image/png;base64,AAAA) ![z](https://example.org/z.png)"
        val issue = createIssue(user, text, createProject(user))
        editBody(user, issue, "$text!")
        val comment = comment(user, issue, text)
        editComment(user, comment, "$text!")
        mutate(user, "deleteIssueComment", "issueComment { id }", mapOf("id" to comment))
        val query = "query(\$id: ID!) { node(id: \$id) { ... on Issue { body { body } attachments { nodes { id } } } } }"
        val node = graphql(user, query, mapOf("id" to issue.id)).path("node")
        assertEquals("$text!", node.path("body").path("body").asString())
        assertEquals(0, node.path("attachments").path("nodes").size())

        val upload = send("POST", "/attachments", user.token, byteArrayOf(1), "Content-Type" to "multipart/form-data; boundary=x")
        val download = send("GET", "/attachments/${UUID.randomUUID()}", user.token)
        for (response in listOf(upload, download)) {
            assertEquals(503 to "STORAGE_UNAVAILABLE", response.statusCode() to response.json().path("code").asString())
        }
        assertEquals(401, send("GET", "/attachments/${UUID.randomUUID()}", null).statusCode())
        runBlocking { cleanup.run(OffsetDateTime.now().plusYears(1)) }
    }
}
