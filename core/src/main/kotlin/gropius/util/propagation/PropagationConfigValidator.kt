package gropius.util.propagation

import org.springframework.stereotype.Component
import tools.jackson.core.JacksonException
import tools.jackson.core.StreamWriteConstraints
import tools.jackson.core.json.JsonFactory
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.StringNode
import java.io.IOException
import java.io.OutputStream

/**
 * Validates the structure of the issue propagation rules of a project (version 1 of the document).
 * [gropius.util.schema.Validator] cannot do this: JSON type definitions have no unions like `string | true` or a filter
 * that is either a condition or a combination of filters, and its errors do not say what is wrong.
 *
 * Ids of templates, types, states and relation types are not looked up, as these can be deleted at any time.
 */
@Component
class PropagationConfigValidator {

    companion object {
        /** The maximum size of the document as compact JSON in UTF-8, in bytes */
        const val MAX_BYTES = 256 * 1024

        /** The maximum number of rules, inter and intra component rules together */
        const val MAX_RULES = 200

        /** The maximum number of issue schemas */
        const val MAX_SCHEMAS = 100

        /**
         * How many `and`, `or` and `not` may be nested in each other. The filter for the component of a relation
         * partner counts as part of the filter that contains it.
         */
        const val MAX_FILTER_DEPTH = 10

        /**
         * The maximum number of filter parts in all rules together, as each part is work for the browser of everyone who
         * uses the rules. Parts are: each filter object (conditions, `and`, `or`, `not` and `component`), each field
         * condition, and each entry of a `template`, `type`, `state`, `characteristics` or `in` list of a filter.
         */
        const val MAX_FILTER_PARTS = 2000

        /**
         * The maximum length of each `name` (of rules, of schemas and in filters), `filterDependencyName` and
         * characteristic, in UTF-16 units like in JavaScript
         */
        const val MAX_NAME_LENGTH = 200

        /** The maximum length of the title of a schema, in UTF-16 units */
        const val MAX_TITLE_LENGTH = 1000

        /** The maximum number of characteristics of a schema */
        const val MAX_SCHEMA_CHARACTERISTICS = 100

        /** The maximum number of templated fields of a schema */
        const val MAX_SCHEMA_FIELDS = 200

        /**
         * How deep objects and arrays may be nested at all. The deepest filter needs less than half of it, so this only
         * limits the free JSON values of templated fields.
         */
        const val MAX_NESTING = 64

        private val COMBINATIONS = listOf("and", "or", "not")
        private val RELATION_FILTER = setOf("template", "templatedFields")
        private val NODE_FILTER = RELATION_FILTER + "name"
        private val PARTNER_FILTER = NODE_FILTER + setOf("kind", "component")
        private val ISSUE_FILTER = setOf("template", "type", "state", "characteristics", "templatedFields")
        private val DIRECTIONS = setOf("forward", "backward", "both")
    }

    /**
     * Writes with a limited depth, so that a document can be refused before anything else walks it
     */
    private val limitedMapper = JsonMapper.builder(
        JsonFactory.builder()
            .streamWriteConstraints(StreamWriteConstraints.builder().maxNestingDepth(MAX_NESTING).build()).build()
    ).build()

    /**
     * Validates the propagation rules of a project
     *
     * @param config the document to validate
     * @throws IllegalArgumentException if the document is invalid, the message names the path of the first problem
     */
    fun validate(config: JsonNode) {
        val root = Element(config, null, null)
        checkSize(root)
        root.requireObject()
        // first, as a document of another version may have other keys
        val version = root["version"].value
        if (!version.isIntegralNumber || !version.canConvertToInt() || version.intValue() != 1) {
            root["version"].fail("must be 1")
        }
        root.requireKeys(setOf("version", "schemas", "interComponentRules", "intraComponentRules"))

        val schemas = root["schemas"].entries()
        val interComponentRules = root["interComponentRules"].items()
        val intraComponentRules = root["intraComponentRules"].items()
        if (schemas.size > MAX_SCHEMAS) {
            root["schemas"].fail("more than $MAX_SCHEMAS schemas")
        }
        if (interComponentRules.size + intraComponentRules.size > MAX_RULES) {
            root.fail("more than $MAX_RULES rules")
        }
        schemas.forEach(::validateSchema)
        interComponentRules.forEach { validateInterComponentRule(it, root["schemas"].value) }
        intraComponentRules.forEach(::validateIntraComponentRule)
    }

    /**
     * Refuses documents that are too large or nested too deeply. Stops at the limit, however large the document is.
     *
     * @param root the document
     */
    private fun checkSize(root: Element) {
        val output = LimitedOutput()
        try {
            limitedMapper.writeValue(output, root.value)
        } catch (_: JacksonException) {
            root.fail(if (output.exceeded) "larger than ${MAX_BYTES / 1024} KiB" else "nested more than $MAX_NESTING deep")
        }
    }

    private fun validateSchema(schema: Element) {
        schema.requireKeys(
            setOf("name", "template", "type", "state", "title", "templatedFields", "characteristics"),
            setOf("relationToSource")
        )
        schema["name"].requireText()
        for (key in listOf("template", "type", "state")) {
            if (!schema[key].isTrue) schema[key].requireString("must be a string or true")
        }
        val title = schema["title"]
        if (!title.isTrue && !title.value.isNull) title.requireText(MAX_TITLE_LENGTH, "must be a string, true or null")
        if (!schema["templatedFields"].isTrue) {
            val fields = schema["templatedFields"].entries("must be an object or true")
            if (fields.size > MAX_SCHEMA_FIELDS) {
                schema["templatedFields"].fail("more than $MAX_SCHEMA_FIELDS templated fields")
            }
            for (field in fields) {
                if (!field.isTrue) {
                    field.requireObject("must be true or an object with the key value")
                    field.requireKeys(setOf("value"))
                }
            }
        }
        schema.optional("relationToSource")?.let {
            it.requireKeys(setOf("type", "direction"))
            if (!it["type"].value.isNull) it["type"].requireString("must be a string or null")
            it["direction"].requireOneOf(setOf("incoming", "outgoing"))
        }
        val characteristics = schema["characteristics"].items()
        if (characteristics.size > MAX_SCHEMA_CHARACTERISTICS) {
            schema["characteristics"].fail("more than $MAX_SCHEMA_CHARACTERISTICS characteristics")
        }
        characteristics.forEach { it.requireText() }
    }

    private fun validateInterComponentRule(rule: Element, schemas: JsonNode) {
        rule.requireKeys(
            setOf(
                "name", "filterIssue", "filterRelation", "filterRelationStart", "filterRelationEnd", "direction", "schema"
            )
        )
        rule["name"].requireText()
        validateFilter(rule["filterIssue"], ISSUE_FILTER)
        validateFilter(rule["filterRelation"], RELATION_FILTER)
        validateFilter(rule["filterRelationStart"], PARTNER_FILTER)
        validateFilter(rule["filterRelationEnd"], PARTNER_FILTER)
        rule["direction"].requireOneOf(DIRECTIONS)
        val schema = rule["schema"].requireString()
        if (!schemas.has(schema)) {
            rule["schema"].fail("there is no schema ${quote(schema)}")
        }
    }

    private fun validateIntraComponentRule(rule: Element) {
        rule.requireObject()
        val required = setOf("kind", "name", "filterIssue", "filterComponent", "direction")
        val directions: Set<String>
        if (rule["kind"].requireOneOf(setOf("component-interface", "interface-interface")) == "component-interface") {
            rule.requireKeys(required + "filterInterface")
            validateFilter(rule["filterInterface"], NODE_FILTER)
            directions = setOf("component-interface", "interface-component", "both")
        } else {
            rule.requireKeys(required + setOf("filterIncoming", "filterOutgoing"), setOf("filterDependencyName"))
            rule.optional("filterDependencyName")?.requireText()
            validateFilter(rule["filterIncoming"], NODE_FILTER)
            validateFilter(rule["filterOutgoing"], NODE_FILTER)
            directions = DIRECTIONS
        }
        rule["name"].requireText()
        validateFilter(rule["filterIssue"], ISSUE_FILTER)
        validateFilter(rule["filterComponent"], NODE_FILTER)
        rule["direction"].requireOneOf(directions)
    }

    /**
     * Validates a condition or a combination of filters
     *
     * @param filter the filter
     * @param keys the keys a condition may have
     * @param depth how many combinations contain [filter]
     */
    private fun validateFilter(filter: Element, keys: Set<String>, depth: Int = 0) {
        filter.requireObject()
        filter.countFilterPart()
        val combination = COMBINATIONS.firstOrNull(filter.value::has)
        if (combination == null) {
            validateCondition(filter, keys, depth)
            return
        }
        if (depth == MAX_FILTER_DEPTH) {
            filter.fail("filters are nested more than $MAX_FILTER_DEPTH deep")
        }
        if (filter.value.size() > 1) {
            filter.fail("\"$combination\" must be the only key")
        }
        val operands = if (combination == "not") listOf(filter[combination]) else filter[combination].items()
        operands.forEach { validateFilter(it, keys, depth + 1) }
    }

    private fun validateCondition(filter: Element, keys: Set<String>, depth: Int) {
        filter.requireKeys(emptySet(), keys)
        for (key in listOf("template", "type", "state", "characteristics")) {
            filter.optional(key)?.items()?.forEach {
                if (key == "characteristics") it.requireText() else it.requireString()
                it.countFilterPart()
            }
        }
        filter.optional("name")?.requireText()
        filter.optional("kind")?.requireOneOf(setOf("component", "interface"))
        filter.optional("component")?.let { validateFilter(it, NODE_FILTER, depth) }
        filter.optional("templatedFields")?.entries()?.forEach(::validateFieldCondition)
    }

    private fun validateFieldCondition(condition: Element) {
        condition.requireKeys(setOf("op"), setOf("value"))
        condition.countFilterPart()
        val value = condition["value"]
        when (condition["op"].requireOneOf(setOf("equals", "notEquals", "in", "less", "greater", "exists"))) {
            "equals", "notEquals" -> condition.requireKeys(setOf("op", "value"))
            "in" -> value.items().forEach(Element::countFilterPart)
            "less", "greater" -> if (!value.value.isNumber) value.requireString("must be a number or a string")
            "exists" -> if (condition.value.has("value")) value.fail("is not allowed for exists")
        }
    }

    /**
     * A part of the document that knows where it is. The path is only built for a message.
     *
     * @param value the JSON value, a missing node if there is none
     * @param parent the containing object or array, null for the document
     * @param key the key or the index in [parent]
     */
    private class Element(val value: JsonNode, private val parent: Element?, private val key: Any?) {

        /** The number of filter parts so far, in the only element of an array shared by the whole document */
        private val filterParts: IntArray = parent?.filterParts ?: intArrayOf(0)

        val isTrue get() = value.isBoolean && value.booleanValue()

        operator fun get(key: String): Element = Element(value.path(key), this, key)

        fun optional(key: String): Element? = if (value.has(key)) get(key) else null

        fun items(): List<Element> {
            if (!value.isArray) fail("must be an array")
            return value.mapIndexed { index, item -> Element(item, this, index) }
        }

        fun entries(message: String = "must be an object"): List<Element> {
            requireObject(message)
            return value.properties().map { Element(it.value, this, it.key) }
        }

        fun requireObject(message: String = "must be an object") {
            if (!value.isObject) fail(message)
        }

        fun requireKeys(required: Set<String>, optional: Set<String> = emptySet()) {
            requireObject()
            value.propertyNames().firstOrNull { it !in required && it !in optional }?.let { get(it).fail("unknown key") }
            required.firstOrNull { !value.has(it) }?.let { get(it).fail("is missing") }
        }

        fun requireString(message: String = "must be a string"): String =
            if (value.isString) value.stringValue() else fail(message)

        fun requireText(maxLength: Int = MAX_NAME_LENGTH, message: String = "must be a string") {
            if (requireString(message).length > maxLength) fail("longer than $maxLength characters")
        }

        fun countFilterPart() {
            if (++filterParts[0] > MAX_FILTER_PARTS) fail("more than $MAX_FILTER_PARTS filter parts in the document")
        }

        fun requireOneOf(allowed: Set<String>): String {
            val message = "must be one of ${allowed.joinToString()}"
            return requireString(message).also { if (it !in allowed) fail(message) }
        }

        fun fail(message: String): Nothing {
            val path = generateSequence(this, Element::parent).toList().asReversed().joinToString("") {
                when (it.key) {
                    null -> ""
                    is Int -> "[${it.key}]"
                    else -> it.key.toString().let { key -> if (SIMPLE_KEY.matches(key)) ".$key" else "[${quote(key)}]" }
                }
            }.removePrefix(".")
            val reason = if (value.isMissingNode) "is missing" else message
            throw IllegalArgumentException("Invalid propagationConfig${if (path.isEmpty()) "" else " at $path"}: $reason")
        }
    }

    /**
     * Counts what is written and fails above [MAX_BYTES]
     */
    private class LimitedOutput : OutputStream() {
        private var size = 0L
        val exceeded get() = size > MAX_BYTES

        override fun write(b: Int) = count(1)

        override fun write(b: ByteArray, off: Int, len: Int) = count(len)

        private fun count(bytes: Int) {
            size += bytes
            if (exceeded) throw IOException("Limit exceeded")
        }
    }

}

/** Keys that need no quotes in a path */
private val SIMPLE_KEY = Regex("[A-Za-z0-9_-]{1,50}")

/** Quotes a text of the document for a message, shortened */
private fun quote(text: String): String =
    StringNode.valueOf(if (text.length > 50) text.take(50) + "..." else text).toString()
