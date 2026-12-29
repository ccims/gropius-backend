package gropius.util.propagation

import org.junit.jupiter.api.assertTimeoutPreemptively
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PropagationConfigValidatorTest {

    private val mapper = JsonMapper()
    private val validator = PropagationConfigValidator()

    private fun json(text: String): JsonNode = mapper.readTree(text)

    private fun minimum() =
        json("""{"version": 1, "schemas": {}, "interComponentRules": [], "intraComponentRules": []}""") as ObjectNode

    /** Uses every key and every kind of value at least once */
    private fun full() = json(
        """{
            "version": 1,
            "schemas": {
                "copy": {
                    "name": "As the source", "template": true, "type": true, "state": true, "title": true,
                    "templatedFields": true, "characteristics": []
                },
                "bug": {
                    "name": "Bug", "template": "t1", "type": "y1", "state": "s1", "title": "Check it",
                    "templatedFields": {"a": true, "b": {"value": {"any": [1, null]}}, "c": {"value": null}},
                    "relationToSource": {"type": "r1", "direction": "outgoing"}, "characteristics": ["security"]
                },
                "ask": {
                    "name": "Ask", "template": "t1", "type": "y1", "state": "s1", "title": null, "templatedFields": {},
                    "relationToSource": {"type": null, "direction": "incoming"}, "characteristics": []
                }
            },
            "interComponentRules": [
                {
                    "name": "All", "filterIssue": {}, "filterRelation": {}, "filterRelationStart": {},
                    "filterRelationEnd": {}, "direction": "both", "schema": "copy"
                },
                {
                    "name": "Some",
                    "filterIssue": {"and": [
                        {"template": ["t1"], "type": ["y1"], "state": ["s1"], "characteristics": ["security"]},
                        {"not": {"templatedFields": {"a": {"op": "equals", "value": {"x": 1}}, "b": {"op": "exists"}}}}
                    ]},
                    "filterRelation": {"or": [
                        {"template": ["t2"], "templatedFields": {"a": {"op": "in", "value": [1, 2]}}}, {"and": []}
                    ]},
                    "filterRelationStart": {
                        "kind": "component", "name": "Shop*", "template": ["t3"],
                        "templatedFields": {"a": {"op": "less", "value": 1}, "b": {"op": "greater", "value": 1}}
                    },
                    "filterRelationEnd": {"not": {
                        "kind": "interface", "component": {"or": [{"name": "*"}, {"template": []}]},
                        "templatedFields": {"a": {"op": "notEquals", "value": null}}
                    }},
                    "direction": "forward", "schema": "bug"
                },
                {
                    "name": "", "filterIssue": {}, "filterRelation": {}, "filterRelationStart": {},
                    "filterRelationEnd": {}, "direction": "backward", "schema": "ask"
                }
            ],
            "intraComponentRules": [
                {
                    "kind": "component-interface", "name": "Down", "filterIssue": {"type": []},
                    "filterComponent": {"name": "a"}, "filterInterface": {"not": {"name": "b"}},
                    "direction": "component-interface"
                },
                {
                    "kind": "component-interface", "name": "Up", "filterIssue": {}, "filterComponent": {},
                    "filterInterface": {}, "direction": "interface-component"
                },
                {
                    "kind": "interface-interface", "name": "Through", "filterIssue": {}, "filterComponent": {},
                    "filterDependencyName": "uses", "filterIncoming": {"name": "in"}, "filterOutgoing": {"name": "out"},
                    "direction": "forward"
                },
                {
                    "kind": "interface-interface", "name": "Both", "filterIssue": {}, "filterComponent": {},
                    "filterIncoming": {}, "filterOutgoing": {}, "direction": "both"
                }
            ]
        }"""
    ) as ObjectNode

    private fun assertRefused(config: JsonNode, message: String) {
        assertEquals("Invalid propagationConfig$message", assertFailsWith<IllegalArgumentException> {
            validator.validate(config)
        }.message)
    }

    /** Sets the value at a JSON pointer in the full document, or removes it if there is no value */
    private fun assertRefused(pointer: String, value: String?, message: String) {
        val config = full()
        val parent = config.at(pointer.substringBeforeLast('/'))
        val key = pointer.substringAfterLast('/')
        when {
            parent is ArrayNode -> parent.set(key.toInt(), json(value!!))
            value == null -> assertTrue((parent as ObjectNode).remove(key) != null, "nothing at $pointer")
            else -> (parent as ObjectNode).set(key, json(value))
        }
        assertRefused(config, " at $message")
    }

    @Test
    fun `the minimum and the full document are valid`() {
        validator.validate(minimum())
        validator.validate(full())
    }

    @Test
    fun `the document must be an object of version 1`() {
        for (text in listOf("[]", "\"text\"", "1", "true", "null")) {
            assertRefused(json(text), ": must be an object")
        }
        assertRefused(json("{}"), " at version: is missing")
        for (version in listOf("2", "0", "\"1\"", "1.5", "true", "null", "4294967297")) {
            assertRefused("/version", version, "version: must be 1")
        }
        // the version decides which keys there are
        assertRefused(json("""{"version": 2, "rules": []}"""), " at version: must be 1")
    }

    @Test
    fun `unknown keys are refused everywhere`() {
        val inter = "/interComponentRules/1"
        for ((pointer, path) in listOf(
            "/x" to "x",
            "/schemas/bug/x" to "schemas.bug.x",
            "/schemas/bug/relationToSource/x" to "schemas.bug.relationToSource.x",
            "/schemas/bug/templatedFields/b/x" to "schemas.bug.templatedFields.b.x",
            "$inter/x" to "interComponentRules[1].x",
            "$inter/filterIssue/and/0/name" to "interComponentRules[1].filterIssue.and[0].name",
            "$inter/filterIssue/and/1/not/templatedFields/a/x" to
                    "interComponentRules[1].filterIssue.and[1].not.templatedFields.a.x",
            "$inter/filterRelation/or/0/name" to "interComponentRules[1].filterRelation.or[0].name",
            "$inter/filterRelationStart/type" to "interComponentRules[1].filterRelationStart.type",
            "$inter/filterRelationEnd/not/component/or/0/kind" to
                    "interComponentRules[1].filterRelationEnd.not.component.or[0].kind",
            "/intraComponentRules/0/schema" to "intraComponentRules[0].schema",
            "/intraComponentRules/0/filterDependencyName" to "intraComponentRules[0].filterDependencyName",
            "/intraComponentRules/0/filterComponent/kind" to "intraComponentRules[0].filterComponent.kind",
            "/intraComponentRules/2/filterInterface" to "intraComponentRules[2].filterInterface"
        )) {
            assertRefused(pointer, "\"x\"", "$path: unknown key")
        }
    }

    @Test
    fun `missing keys are refused`() {
        for (key in listOf("version", "schemas", "interComponentRules", "intraComponentRules")) {
            assertRefused("/$key", null, "$key: is missing")
        }
        for (key in listOf("name", "template", "type", "state", "title", "templatedFields", "characteristics")) {
            assertRefused("/schemas/bug/$key", null, "schemas.bug.$key: is missing")
        }
        for (key in listOf("type", "direction")) {
            assertRefused(
                "/schemas/bug/relationToSource/$key", null, "schemas.bug.relationToSource.$key: is missing"
            )
        }
        for (rule in listOf("interComponentRules" to 1, "intraComponentRules" to 0, "intraComponentRules" to 3)) {
            val (list, index) = rule
            for (key in full().path(list).path(index).propertyNames()) {
                assertRefused("/$list/$index/$key", null, "$list[$index].$key: is missing")
            }
        }
        assertRefused(
            "/interComponentRules/1/filterRelation/or/0/templatedFields/a/op", null,
            "interComponentRules[1].filterRelation.or[0].templatedFields.a.op: is missing"
        )
    }

    @Test
    fun `values of the wrong type are refused`() {
        val schema = "/schemas/bug"
        val inter = "/interComponentRules/1"
        for ((pointer, value, message) in listOf(
            Triple("/schemas", "[]", "schemas: must be an object"),
            Triple("/interComponentRules", "{}", "interComponentRules: must be an array"),
            Triple("/intraComponentRules", "null", "intraComponentRules: must be an array"),
            Triple(schema, "true", "schemas.bug: must be an object"),
            Triple("$schema/name", "null", "schemas.bug.name: must be a string"),
            Triple("$schema/template", "false", "schemas.bug.template: must be a string or true"),
            Triple("$schema/type", "null", "schemas.bug.type: must be a string or true"),
            Triple("$schema/state", "1", "schemas.bug.state: must be a string or true"),
            Triple("$schema/title", "false", "schemas.bug.title: must be a string, true or null"),
            Triple("$schema/templatedFields", "null", "schemas.bug.templatedFields: must be an object or true"),
            Triple(
                "$schema/templatedFields/b", "\"text\"",
                "schemas.bug.templatedFields.b: must be true or an object with the key value"
            ),
            Triple("$schema/templatedFields/b", "{}", "schemas.bug.templatedFields.b.value: is missing"),
            Triple("$schema/relationToSource", "null", "schemas.bug.relationToSource: must be an object"),
            Triple("$schema/relationToSource/type", "true", "schemas.bug.relationToSource.type: must be a string or null"),
            Triple(
                "$schema/relationToSource/direction", "\"both\"",
                "schemas.bug.relationToSource.direction: must be one of incoming, outgoing"
            ),
            Triple("$schema/characteristics", "\"a\"", "schemas.bug.characteristics: must be an array"),
            Triple("$schema/characteristics", "[\"a\", 1]", "schemas.bug.characteristics[1]: must be a string"),
            Triple("$inter", "[]", "interComponentRules[1]: must be an object"),
            Triple("$inter/name", "1", "interComponentRules[1].name: must be a string"),
            Triple("$inter/direction", "1", "interComponentRules[1].direction: must be one of forward, backward, both"),
            Triple("$inter/filterIssue", "true", "interComponentRules[1].filterIssue: must be an object"),
            Triple("$inter/filterIssue/and", "{}", "interComponentRules[1].filterIssue.and: must be an array"),
            Triple("$inter/filterIssue/and/0", "[]", "interComponentRules[1].filterIssue.and[0]: must be an object"),
            Triple(
                "$inter/filterIssue/and/0/state", "\"s1\"",
                "interComponentRules[1].filterIssue.and[0].state: must be an array"
            ),
            Triple("$inter/filterRelation", """{"not": []}""", "interComponentRules[1].filterRelation.not: must be an object"),
            Triple("$inter/filterRelationStart/name", "[]", "interComponentRules[1].filterRelationStart.name: must be a string"),
            Triple(
                "$inter/filterRelationStart/kind", "\"both\"",
                "interComponentRules[1].filterRelationStart.kind: must be one of component, interface"
            ),
            Triple(
                "$inter/filterRelationStart/templatedFields/a", "1",
                "interComponentRules[1].filterRelationStart.templatedFields.a: must be an object"
            ),
            Triple(
                "$inter/filterRelationStart/templatedFields/a/op", "\"like\"",
                "interComponentRules[1].filterRelationStart.templatedFields.a.op: " +
                        "must be one of equals, notEquals, in, less, greater, exists"
            ),
            Triple(
                "/intraComponentRules/0/kind", "\"component\"",
                "intraComponentRules[0].kind: must be one of component-interface, interface-interface"
            ),
            Triple(
                "/intraComponentRules/0/direction", "\"forward\"",
                "intraComponentRules[0].direction: must be one of component-interface, interface-component, both"
            ),
            Triple(
                "/intraComponentRules/2/direction", "\"component-interface\"",
                "intraComponentRules[2].direction: must be one of forward, backward, both"
            ),
            Triple(
                "/intraComponentRules/2/filterDependencyName", "null",
                "intraComponentRules[2].filterDependencyName: must be a string"
            )
        )) {
            assertRefused(pointer, value, message)
        }
    }

    @Test
    fun `the value of a field condition fits its operator`() {
        val path = "interComponentRules[1].filterRelationStart.templatedFields.a"
        fun condition(op: String, value: String?) =
            if (value == null) """{"op": "$op"}""" else """{"op": "$op", "value": $value}"""

        val values = listOf(null, "null", "true", "1", "1.5", "\"text\"", "[]", "[1, null]", "{}")
        val numberOrText = setOf("1", "1.5", "\"text\"")
        for ((op, allowed, message) in listOf(
            Triple("equals", values.toSet() - null, null),
            Triple("notEquals", values.toSet() - null, null),
            Triple("in", setOf("[]", "[1, null]"), "must be an array"),
            Triple("less", numberOrText, "must be a number or a string"),
            Triple("greater", numberOrText, "must be a number or a string"),
            Triple("exists", setOf(null), "is not allowed for exists")
        )) {
            for (value in values) {
                val pointer = "/interComponentRules/1/filterRelationStart/templatedFields/a"
                if (value in allowed) {
                    val config = full()
                    (config.at(pointer.substringBeforeLast('/')) as ObjectNode).set("a", json(condition(op, value)))
                    validator.validate(config)
                } else {
                    assertRefused(
                        pointer, condition(op, value), "$path.value: ${if (value == null) "is missing" else message}"
                    )
                }
            }
        }
    }

    @Test
    fun `a combination of filters has no other keys`() {
        for (other in listOf(""""or": []""", """"template": []""", """"x": 1""")) {
            assertRefused(
                "/interComponentRules/1/filterRelation", """{$other, "and": []}""",
                "interComponentRules[1].filterRelation: \"and\" must be the only key"
            )
        }
    }

    @Test
    fun `a rule refers to an existing schema`() {
        assertRefused(
            "/interComponentRules/1/schema", "\"gone\"",
            "interComponentRules[1].schema: there is no schema \"gone\""
        )
        assertRefused("/schemas/bug", null, "interComponentRules[1].schema: there is no schema \"bug\"")
    }

    @Test
    fun `paths quote and shorten unusual keys`() {
        assertRefused("/schemas/a.b \"c\"", "1", """schemas["a.b \"c\""]: must be an object""")
        assertRefused("/schemas/${"k".repeat(1000)}", "1", "schemas[\"${"k".repeat(50)}...\"]: must be an object")
    }

    @Test
    fun `the number of rules and schemas is limited`() {
        val config = full()
        val schemas = config.path("schemas") as ObjectNode
        repeat(PropagationConfigValidator.MAX_SCHEMAS - schemas.size()) { schemas.set("s$it", schemas.path("bug")) }
        val inter = config.path("interComponentRules") as ArrayNode
        val intra = config.path("intraComponentRules") as ArrayNode
        repeat(100 - inter.size()) { inter.add(inter.path(0)) }
        repeat(100 - intra.size()) { intra.add(intra.path(1)) }
        validator.validate(config)
        intra.add(intra.path(1))
        assertRefused(config, ": more than 200 rules")
        intra.remove(0)
        schemas.set("one more", schemas.path("bug"))
        assertRefused(config, " at schemas: more than 100 schemas")
    }

    @Test
    fun `the depth of filters is limited`() {
        fun nested(depth: Int, leaf: String = "{}") =
            (1..depth).fold(leaf) { filter, i -> if (i % 2 == 0) """{"not": $filter}""" else """{"or": [{}, $filter]}""" }

        fun withFilters(filter: String) = full().also {
            (it.path("interComponentRules").path(0) as ObjectNode).set("filterRelationStart", json(filter))
        }
        validator.validate(withFilters(nested(10)))
        validator.validate(withFilters(nested(4, """{"component": ${nested(6)}}""")))
        val path = " at interComponentRules[0].filterRelationStart"
        val message = "filters are nested more than 10 deep"
        assertRefused(withFilters(nested(11)), "$path${".or[1].not".repeat(5)}: $message")
        assertRefused(
            withFilters(nested(4, """{"component": ${nested(7)}}""")),
            "$path${".not.or[1]".repeat(2)}.component${".or[1].not".repeat(3)}: $message"
        )
    }

    @Test
    fun `the size is limited in bytes`() {
        val config = full()
        val field = config.at("/schemas/bug/templatedFields/c") as ObjectNode
        field.put("value", "")
        val free = PropagationConfigValidator.MAX_BYTES - mapper.writeValueAsBytes(config).size
        field.put("value", "a".repeat(free))
        validator.validate(config)
        field.put("value", "a".repeat(free + 1))
        assertRefused(config, ": larger than 256 KiB")
        field.put("value", "\u00e4".repeat(free / 2 + 1))
        assertRefused(config, ": larger than 256 KiB")
    }

    @Test
    fun `the number of filter parts is limited`() {
        val limit = PropagationConfigValidator.MAX_FILTER_PARTS
        val message = "more than 2000 filter parts in the document"

        /** Two rules: the first has [first], the second has [second], their six other filters are one part each */
        fun config(first: String, second: String = "{}") = minimum().also {
            it.set("schemas", full().path("schemas"))
            val inter = full().at("/interComponentRules/0") as ObjectNode
            (it.path("interComponentRules") as ArrayNode).add(inter.set("filterRelationStart", json(first)))
            val intra = full().at("/intraComponentRules/3") as ObjectNode
            (it.path("intraComponentRules") as ArrayNode).add(intra.set("filterOutgoing", json(second)))
        }

        fun ids(count: Int) = List(count) { "\"i\"" }.toString()

        // every kind of part, with the number of parts besides the ids in the list
        for ((filter, parts) in listOf<Pair<(String) -> String, Int>>(
            { ids: String -> """{"template": $ids}""" } to 1,
            { ids: String -> """{"templatedFields": {"a": {"op": "in", "value": $ids}}}""" } to 2,
            { ids: String -> """{"and": [{}, {}, {"template": $ids}]}""" } to 4,
            { ids: String -> """{"or": [{}, {"template": $ids}]}""" } to 3,
            { ids: String -> """{"not": {"template": $ids}}""" } to 2,
            { ids: String -> """{"component": {"template": $ids}}""" } to 2,
            { ids: String ->
                """{"template": $ids, "templatedFields": {"a": {"op": "exists"}, "b": {"op": "equals", "value": [1, 2]}}}"""
            } to 3,
            // not counted
            { ids: String -> """{"kind": "component", "name": "*", "template": $ids}""" } to 1
        )) {
            // seven other filters
            validator.validate(config(filter(ids(limit - parts - 7))))
            assertFailsWith<IllegalArgumentException> { validator.validate(config(filter(ids(limit - parts - 6)))) }
        }
        for (key in listOf("template", "type", "state", "characteristics")) {
            fun issues(count: Int) = config("{}").also {
                (it.at("/interComponentRules/0") as ObjectNode).set("filterIssue", json("""{"$key": ${ids(count)}}"""))
            }
            validator.validate(issues(limit - 8))
            assertFailsWith<IllegalArgumentException> { validator.validate(issues(limit - 7)) }
        }

        // spread over two rules, neither is too large alone
        validator.validate(config("""{"template": ${ids(1000)}}""", """{"template": ${ids(limit - 1008)}}"""))
        assertRefused(
            config("""{"template": ${ids(1000)}}""", """{"template": ${ids(limit - 1007)}}"""),
            " at intraComponentRules[0].filterComponent: $message"
        )
        // three filters come first
        assertRefused(
            config("""{"template": ${ids(limit)}}"""),
            " at interComponentRules[0].filterRelationStart.template[1997]: $message"
        )
        // the next document starts at zero
        validator.validate(full())
    }

    @Test
    fun `the length of texts is limited`() {
        fun set(config: ObjectNode, pointer: String, text: String) {
            val parent = config.at(pointer.substringBeforeLast('/'))
            val key = pointer.substringAfterLast('/')
            if (parent is ArrayNode) parent.set(key.toInt(), json("\"$text\"")) else (parent as ObjectNode).put(key, text)
        }

        val atLimit = full()
        for ((pointer, path, limit) in listOf(
            Triple("/schemas/bug/name", "schemas.bug.name", 200),
            Triple("/schemas/bug/title", "schemas.bug.title", 1000),
            Triple("/schemas/bug/characteristics/0", "schemas.bug.characteristics[0]", 200),
            Triple("/interComponentRules/1/name", "interComponentRules[1].name", 200),
            Triple("/intraComponentRules/0/name", "intraComponentRules[0].name", 200),
            Triple("/intraComponentRules/2/name", "intraComponentRules[2].name", 200),
            Triple(
                "/interComponentRules/1/filterIssue/and/0/characteristics/0",
                "interComponentRules[1].filterIssue.and[0].characteristics[0]", 200
            ),
            Triple(
                "/interComponentRules/1/filterRelationStart/name", "interComponentRules[1].filterRelationStart.name", 200
            ),
            Triple(
                "/interComponentRules/1/filterRelationEnd/not/component/or/0/name",
                "interComponentRules[1].filterRelationEnd.not.component.or[0].name", 200
            ),
            Triple("/intraComponentRules/2/filterDependencyName", "intraComponentRules[2].filterDependencyName", 200)
        )) {
            // two bytes in UTF-8, one character
            set(atLimit, pointer, "\u00e4".repeat(limit))
            val config = full().also { set(it, pointer, "a".repeat(limit + 1)) }
            assertRefused(config, " at $path: longer than $limit characters")
        }
        validator.validate(atLimit)
        // two UTF-16 units each
        set(atLimit, "/schemas/bug/name", "\ud83d\ude00".repeat(100))
        validator.validate(atLimit)
        set(atLimit, "/schemas/bug/name", "\ud83d\ude00".repeat(101))
        assertRefused(atLimit, " at schemas.bug.name: longer than 200 characters")
    }

    @Test
    fun `the characteristics and templated fields of a schema are limited`() {
        fun characteristics(count: Int) = List(count) { "\"c$it\"" }.toString()
        fun fields(count: Int) = List(count) { "\"f$it\": ${if (it % 2 == 0) "true" else """{"value": 1}"""}" }
            .joinToString(prefix = "{", postfix = "}")

        val atLimit = full()
        for (schema in listOf("bug", "ask")) {
            (atLimit.path("schemas").path(schema) as ObjectNode)
                .set("characteristics", json(characteristics(100))).set("templatedFields", json(fields(200)))
        }
        validator.validate(atLimit)
        assertRefused(
            "/schemas/bug/characteristics", characteristics(101),
            "schemas.bug.characteristics: more than 100 characteristics"
        )
        assertRefused(
            "/schemas/bug/templatedFields", fields(201), "schemas.bug.templatedFields: more than 200 templated fields"
        )
    }

    @Test
    fun `values of templated fields are free up to the total depth`() {
        fun withValue(depth: Int) = full().also {
            (it.at("/schemas/bug/templatedFields/b") as ObjectNode).set("value", json("[".repeat(depth) + "]".repeat(depth)))
        }
        // document, schemas, schema, templatedFields and the field are around the value
        validator.validate(withValue(PropagationConfigValidator.MAX_NESTING - 5))
        assertRefused(withValue(PropagationConfigValidator.MAX_NESTING - 4), ": nested more than 64 deep")
    }

    @Test
    fun `an attack with size or depth costs little`() {
        assertTimeoutPreemptively(Duration.ofSeconds(5)) {
            val deep = minimum()
            var filter = mapper.createObjectNode()
            repeat(1_000_000) { filter = mapper.createObjectNode().also { outer -> outer.set("not", filter) } }
            deep.set("schemas", filter)
            assertRefused(deep, ": nested more than 64 deep")

            // the same array again and again: far more than could ever be walked
            var wide: JsonNode = mapper.createObjectNode()
            repeat(20) { wide = mapper.createArrayNode().also { outer -> repeat(1000) { _ -> outer.add(wide) } } }
            assertRefused(minimum().also { it.set("interComponentRules", wide) }, ": larger than 256 KiB")

            // a long key above many problems must not be copied for each of them
            val longKey = full()
            val values = List(1900) { 1 }
            (longKey.at("/interComponentRules/1/filterRelationStart/templatedFields") as ObjectNode)
                .set("k".repeat(100_000), json("""{"op": "in", "value": $values}"""))
            repeat(50) { validator.validate(longKey) }
        }
    }

}
