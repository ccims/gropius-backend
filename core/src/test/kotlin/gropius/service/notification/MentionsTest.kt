package gropius.service.notification

import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals

class MentionsTest {

    @Test
    fun `finds names in text`() {
        assertEquals(setOf("bob", "eve_2-x"), Mentions.find("@bob, please ask (@eve_2-x) or @bob"))
        assertEquals(setOf("bob", "eve"), Mentions.find("> @bob\n\n- @eve"))
    }

    @Test
    fun `a name at the end of a sentence is found with and without the punctuation`() {
        assertEquals(setOf("bob.", "bob", "a.b"), Mentions.find("Ask @a.b and @bob."))
    }

    @Test
    fun `mail addresses, links and packages are no mentions`() {
        assertEquals(emptySet(), Mentions.find("bob@example.org https://example.org/@bob npm i @types/node @ bob"))
    }

    @Test
    fun `names in code are no mentions`() {
        assertEquals(setOf("eve"), Mentions.find("`@bob` and ``a ` @bob`` but @eve"))
        assertEquals(setOf("eve"), Mentions.find("```\n@bob\n```\n@eve"))
        assertEquals(emptySet(), Mentions.find("~~~kotlin\n@Test\n```\n@Bean"))
        assertEquals(setOf("eve"), Mentions.find("a ` single tick @eve"))
    }

    @Test
    fun `no part of a package or team is a mention`() {
        assertEquals(emptySet(), Mentions.find("@types/node @org/team."))
    }

    @Test
    fun `code in one line is not the start of a block`() {
        assertEquals(setOf("bob"), Mentions.find("```code```\n@bob"))
        assertEquals(emptySet(), Mentions.find("```\n``` kotlin\n@bob\n"))
        assertEquals(setOf("eve"), Mentions.find("````\n```\n@bob\n`````  \n@eve"))
    }

    @Test
    fun `mentions of Jira only count in texts from a tracker`() {
        val text = "Ask [~Bob], [~accountid:12:ab-c] and @eve, not `[~al]`"
        assertEquals(setOf("Bob", "accountid:12:ab-c", "eve"), Mentions.find(text, fromTracker = true))
        assertEquals(setOf("eve"), Mentions.find(text))
    }

    @Test
    fun `long texts with many backticks are fast`() {
        val text = (1..1400).joinToString(" ") { "`".repeat(it) } + " @bob"
        assertTimeoutPreemptively(Duration.ofSeconds(2)) { assertEquals(setOf("bob"), Mentions.find(text)) }
    }

    @Test
    fun `the number of names is limited`() {
        assertEquals(Mentions.MAX, Mentions.find((1..200).joinToString(" ") { "@user$it" }).size)
    }
}
