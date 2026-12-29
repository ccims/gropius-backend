package gropius.service.attachment

/**
 * The address of an attachment in the text of issues and comments: `gropius-attachment:<id>`. The same functions exist in
 * gropius-sync and in the frontend; all run the vectors in `attachment-vectors.json`.
 */
object AttachmentReference {
    const val SCHEME = "gropius-attachment:"

    /** Ids are random UUIDs in lower case; every other spelling is not a reference. */
    const val ID_PATTERN = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
    private val ID = Regex(ID_PATTERN)
    private val REFERENCE = Regex(SCHEME + ID_PATTERN)

    fun isId(id: String): Boolean = ID.matches(id)

    fun of(id: String): String {
        require(isId(id)) { "not an attachment id" }
        return SCHEME + id
    }

    /** The id in [address], null if it is anything but exactly a reference. */
    fun idOf(address: String): String? = address.takeIf { it.startsWith(SCHEME) }?.removePrefix(SCHEME)?.takeIf(::isId)

    /**
     * The ids of all references in [text], wherever they are: in code, comments and broken Markdown, too. What a program that
     * reads Markdown finds is always among them. For permissions and retention an id too many does no harm, because each one
     * is checked, but an image that is missed cannot be read by others and is deleted some day.
     */
    fun findIn(text: String): Set<String> = REFERENCE.findAll(text).mapTo(LinkedHashSet()) { it.value.removePrefix(SCHEME) }
}
