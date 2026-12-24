package gropius.service.attachment

import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** `attachment-vectors.json` is a copy of the file in gropius-sync; the sections `addresses` and `scan` apply here. */
class AttachmentVectorsTest {
    private val vectors = JsonMapper().readTree(javaClass.getResource("/attachment/attachment-vectors.json")!!.readText())

    private fun cases(key: String): List<JsonNode> = vectors.get(key).toList().also { assertTrue(it.isNotEmpty()) }
    private fun JsonNode.str(key: String): String = get(key).asString()

    @Test
    fun addresses() = cases("addresses").forEach {
        val id = it.get("id").takeUnless(JsonNode::isNull)?.asString()
        assertEquals(id, AttachmentReference.idOf(it.str("address")), it.str("address"))
    }

    @Test
    fun scan() = cases("scan").forEach { case ->
        val found = AttachmentText.scan(case.str("text"))
        val expected = case.get("found").toList().map { Triple(it.str("kind"), it.str("address"), it.str("label")) }
        assertEquals(expected, found.map { Triple(it.kind.name, it.value, it.label) }, case.str("name"))
        val ids = expected.mapNotNull { AttachmentReference.idOf(it.second) }.toSet()
        assertEquals(ids, AttachmentText.ids(case.str("text")), case.str("name"))
    }

    @Test
    fun `hostile texts take no time`() {
        for (s in listOf("[", "![a](", "<img ", "`", "<!--", "[](", "![a](<", "<img a=\"")) {
            val start = System.nanoTime()
            AttachmentText.ids(s.repeat(100_000 / s.length) + "![a](b)")
            assertTrue(System.nanoTime() - start < 5_000_000_000, s)
        }
    }
}
