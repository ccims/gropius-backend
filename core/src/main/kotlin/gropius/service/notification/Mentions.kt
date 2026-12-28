package gropius.service.notification

/**
 * Finds `@username` in Markdown
 */
object Mentions {

    /** More are ignored, so that one text cannot notify everybody */
    const val MAX = 50

    /** Start of a block of code. After backticks there is no other backtick, else it is code in a line. */
    private val openingFence = Regex("""^ {0,3}(`{3,}(?=[^`]*$)|~{3,})""")
    private val closingFence = Regex("""^ {0,3}(`{3,}|~{3,})\s*$""")

    private val backticks = Regex("`+")

    // not after a letter, a slash or another @, not before a slash: mail addresses, links and packages are no mentions
    private val mention = Regex("""(?<![\w@/.\-])@([A-Za-z0-9_][A-Za-z0-9_.\-]*+)(?!/)""")

    /** What the sync makes of a mention in Jira */
    private val jiraMention = Regex("""\[~([^\[\]\n]{1,200})]""")

    /**
     * The names mentioned in [text], without those in code. A name at the end of a sentence is also returned without the
     * punctuation: `@bob.` can be `bob.` in a tracker, or `bob`.
     *
     * @param fromTracker true if the text comes from a tracker, `[~bob]` is a mention there
     */
    fun find(text: String, fromTracker: Boolean = false): Set<String> {
        val plain = withoutCodeSpans(withoutFences(text))
        val jira = if (fromTracker) jiraMention.findAll(plain).map { it.groupValues[1] }.distinct().take(MAX) else emptySequence()
        val names = mention.findAll(plain).map { it.groupValues[1] }.distinct().take(MAX)
        return (jira + names.flatMap { listOf(it, it.trimEnd('.', '-')) }).toSet()
    }

    private fun withoutFences(text: String): String {
        var open: String? = null
        return text.lineSequence().filter { line ->
            val current = open
            if (current == null) {
                open = openingFence.find(line)?.groupValues?.get(1)
                open == null
            } else {
                if (closingFence.find(line)?.groupValues?.get(1)?.startsWith(current) == true) open = null
                false
            }
        }.joinToString("\n")
    }

    /** Code starts and ends with the same number of backticks. A regex for it is slow for many different numbers. */
    private fun withoutCodeSpans(text: String): String {
        val runs = backticks.findAll(text).map { it.range }.toList()
        val next = IntArray(runs.size)
        val last = mutableMapOf<Int, Int>()
        for (i in runs.indices.reversed()) {
            next[i] = last.put(runs[i].last - runs[i].first, i) ?: -1
        }
        val result = StringBuilder()
        var from = 0
        var i = 0
        while (i < runs.size) {
            if (next[i] >= 0) {
                result.append(text, from, runs[i].first).append(' ')
                i = next[i]
                from = runs[i].last + 1
            }
            i++
        }
        return result.append(text, from, text.length).toString()
    }
}
