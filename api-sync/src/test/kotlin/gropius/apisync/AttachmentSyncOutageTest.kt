package gropius.apisync

import org.junit.jupiter.api.Test
import org.springframework.test.context.TestPropertySource
import kotlin.test.assertEquals

/** A storage is configured, but does not answer */
@TestPropertySource(
    properties = [
        "gropius.storage.type=s3", "gropius.storage.s3.endpoint=http://127.0.0.1:1", "gropius.storage.s3.access-key=x",
        "gropius.storage.s3.secret-key=y"
    ]
)
class AttachmentSyncOutageTest : AttachmentSyncTestBase() {

    /** The engine would stop every project with images if the feature disappeared for a moment */
    @Test
    fun `an outage delays the content, nothing else`() {
        val tracker = tracker()
        fun features() = graphql("{ syncInstance { features } }").path("syncInstance").path("features").items().map { it.asString() }
        assertEquals(listOf("cohort-v1", "attachments-v1"), features())
        val id = tracker.registerNew()
        tracker.import(image(id))
        val response = tracker.put(id, png())
        assertEquals(503 to "STORAGE_UNAVAILABLE", response.statusCode() to json(response).path("code").asString())
        assertEquals(listOf(id), tracker.wanted())
        assertEquals(listOf("cohort-v1", "attachments-v1"), features())
    }
}
