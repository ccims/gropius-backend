package gropius.service.notification

/**
 * Finds `@username` in Markdown
 */
object Mentions {

    /** More are ignored, so that one text cannot notify everybody */
    const val MAX = 50

    private val fence = Regex("""^ {0,3}(`{3,}|~{3,})""")
    private val codeSpan = Regex("""(?<!`)(`+)(?!`).*?(?<!`)\1(?!`)""", RegexOption.DOT_MATCHES_ALL)

    // not after a letter, a slash or another @: mail addresses, links and packages are no mentions
    private val mention = Regex("""(?<![\w@/.\-])@([A-Za-z0-9_][A-Za-z0-9_.\-]*)(?!/)""")

    /**
     * The names mentioned in [text], without those in code. A name at the end of a sentence is also returned without the
     * punctuation: `@bob.` can be `bob.` in a tracker, or `bob`.
     */
    fun find(text: String): Set<String> {
        val names = mention.findAll(codeSpan.replace(withoutFences(text), " ")).map { it.groupValues[1] }.distinct().take(MAX)
        return names.flatMap { listOf(it, it.trimEnd('.', '-')) }.toSet()
    }

    private fun withoutFences(text: String): String {
        var open: String? = null
        return text.lineSequence().filter { line ->
            val marker = fence.find(line)?.groupValues?.get(1)
            val current = open
            when {
                current == null -> marker?.let { open = it }
                marker != null && marker.startsWith(current) -> open = null
            }
            current == null && marker == null
        }.joinToString("\n")
    }
}
