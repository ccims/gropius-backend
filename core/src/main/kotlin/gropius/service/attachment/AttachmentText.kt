package gropius.service.attachment

/**
 * Finds the addresses of images and links in Markdown, so that they can be replaced without touching anything else.
 *
 * Found are inline links and images (`[a](x)`, `![a](x "t")`, `![a](<x>)`) and raw `<img src=...>`, also inside of each
 * other (a linked image). Not found: anything in code or HTML comments, reference style (`![a][b]`), and constructs longer
 * than [MAX_CONSTRUCT]. An indented code block is not recognised as code. The work is linear in the length of the text: in a
 * text made to be expensive, what comes after the limit is not found.
 * The same scanner is in gropius-sync (sync-core), checked by the shared `attachment-vectors.json`.
 */
object AttachmentText {
    const val MAX_CONSTRUCT = 4_000

    enum class Kind { IMAGE, HTML_IMAGE, LINK }

    /**
     * @param construct the whole link, image or tag
     * @param address the part of the text that [value] is
     * @param label text between the brackets, or the `alt` attribute as typed
     */
    data class Found(val kind: Kind, val construct: IntRange, val address: IntRange, val value: String, val label: String) {
        val isImage: Boolean get() = kind != Kind.LINK
    }

    /** In the order of their start; an outer construct comes before the ones in it. */
    fun scan(text: String): List<Found> = scan(text, MAX_CONSTRUCT)

    private fun scan(text: String, max: Int): List<Found> =
        if ("](" !in text && !text.contains("<img", ignoreCase = true)) emptyList() else Scanner(text, codeMask(text), max).run()

    /** [i] is the position of the parser; each construct is tried from its start. */
    private class Scanner(private val s: String, private val code: BooleanArray, private val max: Int) {
        private var i = 0
        private var end = 0

        fun run(): List<Found> {
            val out = ArrayList<Found>()
            var budget = 100_000L + 8L * s.length
            var at = 0
            while (at < s.length && budget > 0) {
                val c = s[at]
                if (code[at]) { at++; continue }
                if (c == '\\') { at += 2; continue }
                val image = c == '!' && at + 1 < s.length && s[at + 1] == '['
                i = at
                end = minOf(s.length, at + max)
                val found = when {
                    image -> inline(at, at + 1, Kind.IMAGE)
                    c == '[' -> inline(at, at, Kind.LINK)
                    c == '<' && s.startsWith("<img", at, ignoreCase = true) -> tag(at)?.takeIf { !code[it.address.first] }
                    else -> null
                }
                if (found != null) out += found
                budget -= i - at
                at += if (image) 2 else 1
            }
            return out
        }

        private fun inline(start: Int, bracket: Int, kind: Kind): Found? {
            i = bracket + 1
            var depth = 1
            while (i < end) {
                if (code[i]) { i++; continue }
                when (s[i]) {
                    '\\' -> i++
                    '[' -> depth++
                    ']' -> if (--depth == 0) break
                    '\n' -> if (i + 1 < end && s[i + 1] == '\n') return null
                }
                i++
            }
            if (depth != 0 || i + 1 >= end || s[i + 1] != '(') return null
            val label = bracket + 1 until i
            i += 2
            blanks()
            val from: Int
            val to: Int
            if (i < end && s[i] == '<') {
                from = ++i
                while (i < end && s[i] != '>' && s[i] != '<' && s[i] != '\n') i++
                if (i >= end || s[i] != '>') return null
                to = i++
            } else {
                from = i
                var open = 0
                while (i < end && !s[i].isWhitespace() && s[i] != '<') {
                    if (s[i] == '(') open++
                    if (s[i] == ')' && open-- == 0) break
                    i++
                }
                to = i
            }
            if (to == from || code[from]) return null
            val gap = i
            blanks()
            if (i > gap && i < end && s[i] in "\"'") {
                val quote = s[i++]
                while (i < end && s[i] != quote) i += if (s[i] == '\\') 2 else 1
                i++
                blanks()
            }
            if (i >= end || s[i] != ')') return null
            return Found(kind, start..i, from until to, s.substring(from, to), s.substring(label))
        }

        private fun tag(start: Int): Found? {
            i = start + 4
            var src: IntRange? = null
            var alt = ""
            while (true) {
                val before = i
                while (i < end && (s[i].isWhitespace() || s[i] == '/')) i++
                if (i >= end) return null
                if (s[i] == '>') break
                if (i == before) return null // `<imgx`, or no space between attributes
                val name = i
                while (i < end && !s[i].isWhitespace() && s[i] !in "=<>/\"'") i++
                if (i == name) return null
                val attribute = name until i
                val afterName = i
                spaces()
                if (i >= end || s[i] != '=') { i = afterName; continue }
                i++
                spaces()
                if (i >= end) return null
                val value: IntRange
                if (s[i] == '"' || s[i] == '\'') {
                    val quote = s[i++]
                    val from = i
                    while (i < end && s[i] != quote) i++
                    if (i >= end) return null
                    value = from until i++
                } else {
                    val from = i
                    while (i < end && !s[i].isWhitespace() && s[i] !in "<>\"'") i++
                    value = from until i
                }
                if (src == null && s.substring(attribute).equals("src", ignoreCase = true)) src = value
                if (alt.isEmpty() && s.substring(attribute).equals("alt", ignoreCase = true)) alt = s.substring(value)
            }
            val address = src?.takeIf { !it.isEmpty() } ?: return null
            return Found(Kind.HTML_IMAGE, start..i, address, s.substring(address), alt)
        }

        private fun blanks() {
            while (i < end && (s[i] == ' ' || s[i] == '\t')) i++
        }

        private fun spaces() {
            while (i < end && s[i].isWhitespace()) i++
        }
    }

    /** Ids of all attachments the text refers to, as an image or as a link */
    fun ids(text: String): Set<String> = scan(text).mapNotNullTo(LinkedHashSet()) { AttachmentReference.idOf(it.value) }

    private val FENCE = Regex("""^ {0,3}(`{3,}|~{3,})""")
    private val ENTITY = Regex("""&#?[A-Za-z0-9]+;""")

    /** Characters in fenced code, code spans, backtick runs, HTML comments and entities (`MarkdownCode.scan` of gropius-sync) */
    private fun codeMask(text: String): BooleanArray {
        val mask = BooleanArray(text.length)
        var fence: String? = null
        var fenceStart = 0
        var pos = 0
        while (pos <= text.length) {
            val nl = text.indexOf('\n', pos).let { if (it < 0) text.length else it }
            val line = text.substring(pos, nl)
            val open = fence
            if (open == null) {
                FENCE.find(line)?.let { fence = it.groupValues[1]; fenceStart = pos }
            } else {
                val trimmed = line.trimStart(' ')
                if (line.length - trimmed.length <= 3 && trimmed.startsWith(open) && trimmed.trimEnd().all { it == open[0] }) {
                    mask.fill(true, fenceStart, nl)
                    fence = null
                }
            }
            pos = nl + 1
        }
        if (fence != null) mask.fill(true, fenceStart, text.length)
        var i = 0
        while (i < text.length) {
            if (text[i] != '`' || mask[i]) { i++; continue }
            val run = run(text, i)
            val end = closing(text, mask, i + run, run) ?: (i + run)
            mask.fill(true, i, end)
            i = end
        }
        var comment = text.indexOf("<!--")
        while (comment >= 0) {
            val end = text.indexOf("-->", comment + 4)
            if (end < 0) break
            mask.fill(true, comment, end + 3)
            comment = text.indexOf("<!--", end + 3)
        }
        ENTITY.findAll(text).forEach { mask.fill(true, it.range.first, it.range.last + 1) }
        return mask
    }

    /** End of the next backtick run of exactly [length] */
    private fun closing(text: String, mask: BooleanArray, from: Int, length: Int): Int? {
        var i = from
        while (i < text.length) {
            if (text[i] != '`' || mask[i]) { i++; continue }
            val run = run(text, i)
            i += run
            if (run == length) return i
        }
        return null
    }

    private fun run(text: String, from: Int): Int {
        var i = from
        while (i < text.length && text[i] == '`') i++
        return i - from
    }
}
