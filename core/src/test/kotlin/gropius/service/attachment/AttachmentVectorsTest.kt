package gropius.service.attachment

import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** `attachment-vectors.json` is a copy of the file in gropius-sync; only the section `addresses` applies here as it is. */
class AttachmentVectorsTest {
    private val vectors = JsonMapper().readTree(javaClass.getResource("/attachment/attachment-vectors.json")!!.readText())

    private fun cases(key: String): List<JsonNode> = vectors.get(key).toList().also { assertTrue(it.isNotEmpty()) }
    private fun JsonNode.str(key: String): String = get(key).asString()

    @Test
    fun addresses() = cases("addresses").forEach {
        val id = it.get("id").takeUnless(JsonNode::isNull)?.asString()
        assertEquals(id, AttachmentReference.idOf(it.str("address")), it.str("address"))
    }

    /** The backend does not read Markdown: whatever the sync or a browser finds in a text has to be among these */
    @Test
    fun `every reference counts, wherever it is`() {
        val id = "3f0c8a52-6f0e-4c39-9a55-0c3f2b1d7e11"
        for (case in cases("scan")) {
            val text = case.str("text")
            val found = case.get("found").toList().mapNotNull { AttachmentReference.idOf(it.str("address")) }.toSet()
            assertTrue(AttachmentReference.findIn(text).containsAll(found), case.str("name"))
            if (AttachmentReference.of(id) in text) assertTrue(id in AttachmentReference.findIn(text), case.str("name"))
        }
        val other = "00000000-0000-4000-8000-000000000000"
        assertEquals(listOf(id, other), AttachmentReference.findIn("gropius-attachment:gropius-attachment:$id,gropius-attachment:$other gropius-attachment:$id").toList())
        for (none in listOf("", id, "gropius-attachment:", "gropius-attachment:${id.uppercase()}", "Gropius-attachment:$id", "gropius-attachment:${id.dropLast(1)}")) {
            assertEquals(emptySet(), AttachmentReference.findIn(none), none)
        }
    }

    @Test
    fun `long texts take no time, and nothing in them is skipped`() {
        val id = "3f0c8a52-6f0e-4c39-9a55-0c3f2b1d7e11"
        for (s in listOf("[", "![a](", "<img ", "`", "<!--", "gropius-attachment:", "gropius-attachment:3f0c8a52-6f0e-4c39-9a55-", "\u001b[31m[x](")) {
            val start = System.nanoTime()
            assertEquals(setOf(id), AttachmentReference.findIn(s.repeat(2_000_000 / s.length) + "![a](gropius-attachment:$id)"), s)
            assertTrue(System.nanoTime() - start < 2_000_000_000, s)
        }
    }
}
