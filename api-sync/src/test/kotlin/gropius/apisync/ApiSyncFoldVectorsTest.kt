package gropius.apisync

import gropius.model.sync.SyncGraph
import gropius.model.template.AssignmentType
import gropius.model.template.IssuePriority
import gropius.model.template.IssueRelationType
import gropius.model.template.IssueState
import gropius.model.template.IssueTemplate
import gropius.model.template.IssueType
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.neo4j.core.ReactiveNeo4jClient
import tools.jackson.databind.JsonNode
import java.time.OffsetDateTime
import java.util.*
import kotlin.test.*

/**
 * Runs the shared cohort fold vectors (`cohort-sync/fold-vectors.json`, copied from gropius-sync
 * `sync-core/src/test/resources/cohort-sync/`, format in its `conventions`) against the real api-sync fold
 * (InMemoryGropius runs the same file in gropius-sync `FoldVectorsTest`).
 *
 * LOCAL steps (`create`, `local`) run through a scratch IMSProject on the first IMS (scope: every fixture trackable)
 * and are then turned into LOCAL items (provenance and sync links of the scratch project removed), so they need no
 * per-change core service.
 */
class ApiSyncFoldVectorsTest : ApiSyncTestBase() {

    @Autowired
    lateinit var neo4jClient: ReactiveNeo4jClient

    private val doc: JsonNode by lazy {
        objectMapper.readTree(javaClass.getResourceAsStream("/cohort-sync/fold-vectors.json")!!)
    }

    @Test
    fun `fold vectors`() {
        val vectors = doc.path("vectors").elements()
        assertTrue(vectors.size >= 10)
        val failures = mutableListOf<String>()
        for (vector in vectors) {
            val name = vector.path("name").asString()
            try {
                Runner(vector).run()
            } catch (e: Throwable) {
                failures += "$name: ${e.message}"
            }
        }
        assertTrue(failures.isEmpty(), "${failures.size} of ${vectors.size} vectors failed:\n" + failures.joinToString("\n"))
    }

    private fun JsonNode.elements(): List<JsonNode> = (0 until size()).map { get(it) }

    private fun cypher(query: String, params: Map<String, Any?> = emptyMap()): List<Map<String, Any?>> = runBlocking {
        var spec: ReactiveNeo4jClient.RunnableSpec = neo4jClient.query(query)
        for ((k, v) in params) {
            spec = spec.bind(v).to(k)
        }
        spec.fetch().all().collectList().awaitSingle()
    }

    private inner class Runner(private val vector: JsonNode) {
        private val refs = mutableMapOf<String, String>()
        private lateinit var scratch: String
        private lateinit var creator: String
        private lateinit var defaultAuthor: String

        private fun ref(s: String): String = refs[s.removePrefix("$")] ?: error("unknown ref $s")

        private fun sub(s: String): String = if (s.startsWith("$")) ref(s) else s

        /** JSON → plain values with `$ref` substitution in keys and string values */
        private fun plain(n: JsonNode): Any? = when {
            n.isObject -> n.properties().associateTo(LinkedHashMap()) { (k, v) -> sub(k) to plain(v) }
            n.isArray -> n.elements().map { plain(it) }
            n.isString -> sub(n.asString())
            n.isBoolean -> n.asBoolean()
            n.isIntegralNumber -> n.asLong()
            n.isNumber -> n.asDouble()
            else -> null
        }

        private fun JsonNode.str(key: String): String? = path(key).takeIf { it.isString }?.asString()

        fun run() {
            fixture(doc.path("fixture"))
            for (step in vector.path("steps").elements()) {
                step(step)
            }
            vector.get("expect")?.let { check(it, "end") }
        }

        // ------------------------------------------------------------ fixture

        private fun fixture(f: JsonNode) {
            val f1 = createFixture()
            val f2 = createFixture()
            val ims = mapOf(f.path("ims")[0].str("ref")!! to f1, f.path("ims")[1].str("ref")!! to f2)
            ims.forEach { (r, fx) -> refs[r] = fx.imsId }
            val trackables = f.path("trackables").elements()
            val projectRef = trackables.single { it.str("kind") == "PROJECT" }.str("ref")!!
            refs[projectRef] = f1.projectId
            val members = f.path("components").properties().associate { (p, cs) -> p to cs.elements().map { it.asString() } }
            for (t in trackables.filter { it.str("kind") == "COMPONENT" }) {
                val r = t.str("ref")!!
                val inProject = members.entries.firstOrNull { r in it.value }?.key
                refs[r] = createComponent(inProject?.let { ref(it) }, t.str("name") ?: r)
            }
            templates(f.path("templates").elements())
            for (p in f.path("projects").elements()) {
                val fx = ims.getValue(p.str("ims")!!)
                val trackable = ref(p.str("trackable")!!)
                val id = if (trackable == fx.projectId) fx.imsProjectId else createImsProjectFor(fx, trackable)
                refs[p.str("ref")!!] = id
                p.get("scope")?.elements()?.forEach { addScope(id, ref(it.asString())) }
                setFields(id, p.get("fields"))
            }
            scratch = createImsProjectFor(f1, f1.projectId)
            setFields(scratch, objectMapper.readTree("""{"default-template": "${'$'}${f.path("templates")[0].str("ref")}"}"""))
            trackables.forEach { addScope(scratch, ref(it.str("ref")!!)) }
            for (u in f.path("imsUsers").elements()) {
                val r = u.str("ref")!!
                refs[r] = ensureUser(ims.getValue(u.str("ims")!!), r, r)
            }
            creator = ensureUser(f1, "vector-creator", "creator")
            defaultAuthor = creator
            for (u in f.path("gropiusUsers").elements()) {
                val user = createUser(u.str("ref")!!)
                refs[u.str("ref")!!] = user.userId
                for (t in u.get("read")?.elements() ?: emptyList()) {
                    val id = ref(t.asString())
                    if (id == f1.projectId || id == f2.projectId) grantProject(id, user, "READ") else grantComponent(id, user, "READ")
                }
            }
        }

        /** Templates with their own and inherited vocabulary (inherited nodes are shared, as core copies them) */
        private fun templates(specs: List<JsonNode>) = runBlocking {
            val suffix = UUID.randomUUID().toString().take(6)
            val built = LinkedHashMap<String, IssueTemplate>()
            val own = mutableMapOf<String, List<Pair<String, Any>>>()
            for (t in specs) {
                val r = t.str("ref")!!
                val parents = t.get("extends")?.elements()?.map { built.getValue(it.asString()) } ?: emptyList()
                val fields = mutableMapOf<String, String>()
                parents.forEach { fields += it.templateFieldSpecifications }
                t.get("fieldSpecs")?.properties()?.forEach { (k, v) -> fields[k] = objectMapper.writeValueAsString(v) }
                val template = IssueTemplate("${t.str("name")} $suffix", "", fields,
                    t.path("deprecated").asBoolean(false), t.path("abstract").asBoolean(false))
                val items = mutableListOf<Pair<String, Any>>()
                fun each(k: String) = t.get(k)?.elements() ?: emptyList()
                for (s in each("states")) items += s.str("ref")!! to IssueState(s.str("name")!!, "", s.path("open").asBoolean())
                for (s in each("types")) items += s.str("ref")!! to IssueType(s.str("name")!!, "", "M0 0")
                for (s in each("priorities")) items += s.str("ref")!! to IssuePriority(s.str("name")!!, "", s.path("value").asDouble(), "")
                for (s in each("assignmentTypes")) items += s.str("ref")!! to AssignmentType(s.str("name")!!, "")
                for (s in each("relationTypes")) items += s.str("ref")!! to IssueRelationType(s.str("name")!!, "", s.str("inverseName")!!)
                for (parent in parents) {
                    template.extends() += parent
                    template.issueStates() += parent.issueStates()
                    template.issueTypes() += parent.issueTypes()
                    template.issuePriorities() += parent.issuePriorities()
                    template.assignmentTypes() += parent.assignmentTypes()
                    template.relationTypes() += parent.relationTypes()
                }
                for ((_, item) in items) {
                    when (item) {
                        is IssueState -> template.issueStates() += item
                        is IssueType -> template.issueTypes() += item
                        is IssuePriority -> template.issuePriorities() += item
                        is AssignmentType -> template.assignmentTypes() += item
                        is IssueRelationType -> template.relationTypes() += item
                    }
                }
                built[r] = template
                own[r] = items
            }
            val names = built.entries.associate { (r, t) -> t.name to r }
            for (saved in nodeRepository.saveAll(built.values.toList()).collectList().awaitSingle()) {
                if (saved is IssueTemplate && saved.name in names) {
                    refs[names.getValue(saved.name)] = saved.rawId!!
                }
            }
            for ((r, items) in own) {
                val t = nodeRepository.findById(ref(r)).awaitSingle() as IssueTemplate
                for ((itemRef, item) in items) {
                    refs[itemRef] = when (item) {
                        is IssueState -> t.issueStates().single { it.name == item.name }.rawId!!
                        is IssueType -> t.issueTypes().single { it.name == item.name }.rawId!!
                        is IssuePriority -> t.issuePriorities().single { it.name == item.name }.rawId!!
                        is AssignmentType -> t.assignmentTypes().single { it.name == item.name }.rawId!!
                        is IssueRelationType -> t.relationTypes().single { it.name == item.name }.rawId!!
                        else -> error("unexpected $item")
                    }
                }
            }
        }

        private fun addScope(projectId: String, trackableId: String) {
            cypher(
                "MATCH (p:IMSProject {id: \$p}), (t:Trackable {id: \$t}) MERGE (p)-[:SYNC_SCOPE]->(t)",
                mapOf("p" to projectId, "t" to trackableId)
            )
        }

        private fun setFields(projectId: String, fields: JsonNode?) {
            for ((k, v) in fields?.properties() ?: emptySet()) {
                cypher(
                    "MATCH (p:IMSProject {id: \$p}) SET p.`templatedFields.$k` = \$v",
                    mapOf("p" to projectId, "v" to objectMapper.writeValueAsString(plain(v)))
                )
            }
        }

        // ------------------------------------------------------------ steps

        private fun step(s: JsonNode) {
            s.get("before")?.elements()?.forEach { step(it) }
            val error = s.str("error")
            val bumps = s.get("bumps")?.elements()?.map { ref(it.asString()) } ?: emptyList()
            val seqBefore = bumps.associateWith { snapshot(it).path("sequence").asLong() }
            when {
                s.has("create") -> create(s.path("create"), s)
                s.has("import") -> import(s.path("import"), s, error)
                s.has("apply") -> apply(s.path("apply"), s, error)
                s.has("local") -> local(s.path("local"), s)
                s.has("link") -> link(s.path("link"))
                else -> error("unknown step $s")
            }
            for (b in bumps) {
                assertTrue(snapshot(b).path("sequence").asLong() > seqBefore.getValue(b), "sequence of $b not bumped")
            }
            s.get("expect")?.let { check(it, "after step $s") }
        }

        private fun create(c: JsonNode, s: JsonNode) {
            val nativeId = "local-" + UUID.randomUUID()
            val input = mutableMapOf<String, Any?>(
                "nativeId" to nativeId, "origin" to "vector:local:issue:$nativeId", "decision" to "NEW_ORIGINAL",
                "createdAt" to c.str("at"), "authorImsUserId" to creator, "title" to "t", "body" to "b", "open" to true,
                "changes" to emptyList<Any>(), "trackableIds" to plain(c.path("trackables"))
            )
            for (k in listOf("templateId", "typeId", "stateId", "priorityId", "fields")) {
                c.get(k)?.let { input[k] = plain(it) }
            }
            val result = graphqlRaw(IMPORT, mapOf("projectId" to scratch, "input" to input))
            assertNoErrors(result, "create")
            refs[s.path("capture").str("issue")!!] = result.path("data").path("syncImportIssue").path("issueId").asString()
            makeLocal()
        }

        private fun import(c: JsonNode, s: JsonNode, error: String?) {
            val project = ref(c.str("project")!!)
            @Suppress("UNCHECKED_CAST")
            val input = plain(c.path("input")) as MutableMap<String, Any?>
            val nativeId = input["nativeId"] as String
            input.putIfAbsent("origin", "vector:${UUID.randomUUID()}:issue:$nativeId")
            input.putIfAbsent("decision", "NEW_ORIGINAL")
            input.putIfAbsent("createdAt", "2026-12-01T09:00:00Z")
            input.putIfAbsent("authorImsUserId", defaultAuthor)
            input.putIfAbsent("title", "t")
            input.putIfAbsent("body", "")
            input.putIfAbsent("open", true)
            input.putIfAbsent("changes", emptyList<Any>())
            if (error != null) {
                val origin = input["origin"]
                val before = issueCount(origin)
                val result = graphqlRaw(IMPORT, mapOf("projectId" to project, "input" to input))
                assertTrue(hasErrors(result), "import must fail: $error")
                assertEquals(before, issueCount(origin), "failed import created an issue ($error)")
                assertTrue(linkByNative(project, nativeId).isNull, "failed import created a link ($error)")
                return
            }
            val result = graphqlRaw(IMPORT, mapOf("projectId" to project, "input" to input))
            assertNoErrors(result, "import")
            val r = result.path("data").path("syncImportIssue")
            s.get("expectExisted")?.let { assertEquals(it.asBoolean(), r.path("existed").asBoolean(), "existed") }
            val cap = s.get("capture")
            cap?.str("issue")?.let { refs[it] = r.path("issueId").asString() }
            capture(cap, r)
        }

        private fun capture(cap: JsonNode?, r: JsonNode) {
            fun ids(k: String) = r.path(k).elements().associate { it.path("index").asInt() to it.path("id").asString() }
            cap?.get("assignments")?.properties()?.forEach { (i, n) ->
                refs[n.asString()] = ids("createdAssignments")[i.toInt()] ?: error("no assignment created at $i")
            }
            cap?.get("relations")?.properties()?.forEach { (i, n) ->
                refs[n.asString()] = ids("createdRelations")[i.toInt()] ?: error("no relation created at $i")
            }
        }

        private fun apply(c: JsonNode, s: JsonNode, error: String?) {
            val issue = ref(c.str("issue")!!)
            val project = ref(c.str("project")!!)
            val changes = plain(c.path("changes"))
            if (error != null) {
                val before = snapshot(issue).toString()
                val result = graphqlRaw(APPLY, mapOf("issueId" to issue, "projectId" to project, "changes" to changes))
                assertTrue(hasErrors(result), "apply must fail: $error")
                assertEquals(before, snapshot(issue).toString(), "failed batch changed the issue ($error)")
                return
            }
            val result = graphqlRaw(APPLY, mapOf("issueId" to issue, "projectId" to project, "changes" to changes))
            assertNoErrors(result, "apply")
            val r = result.path("data").path("syncApplyChanges")
            capture(s.get("capture"), r)
            s.get("expectCreated")?.let { e ->
                fun ids(k: String) = r.path(k).elements().associate { it.path("index").asInt() to it.path("id").asString() }
                e.get("assignments")?.properties()?.forEach { (i, id) -> assertEquals(ref(id.asString()), ids("createdAssignments")[i.toInt()], "createdAssignments[$i]") }
                e.get("relations")?.properties()?.forEach { (i, id) -> assertEquals(ref(id.asString()), ids("createdRelations")[i.toInt()], "createdRelations[$i]") }
            }
        }

        /** A LOCAL change: applied through the scratch project, then made LOCAL */
        private fun local(c: JsonNode, s: JsonNode) {
            val issue = ref(c.str("issue")!!)
            @Suppress("UNCHECKED_CAST")
            val change = plain(c.path("change")) as MutableMap<String, Any?>
            if (change["type"] == "assignmentAdded" || change["type"] == "relationAdded") {
                change.putIfAbsent("key", "local-" + UUID.randomUUID())
            }
            val result = graphqlRaw(APPLY, mapOf("issueId" to issue, "projectId" to scratch, "changes" to listOf(change)))
            assertNoErrors(result, "local ${change["type"]}")
            val r = result.path("data").path("syncApplyChanges")
            s.str("capture")?.let { name ->
                val created = r.path("createdAssignments").elements() + r.path("createdRelations").elements()
                refs[name] = created.singleOrNull()?.path("id")?.asString() ?: error("nothing created to capture")
            }
            makeLocal()
        }

        /** Turns everything the scratch project created into LOCAL data */
        private fun makeLocal() {
            val props = listOf("provenance", "bodyProvenance").flatMap { p -> listOf("Kind", "ProjectId", "NativeId", "Hops").map { p + it } }
            cypher(
                """
                MATCH (n) WHERE n.provenanceProjectId = ${'$'}p OR n.bodyProvenanceProjectId = ${'$'}p
                SET ${props.joinToString(", ") { "n.$it = null" }}, n.syncOrder = null
                WITH n OPTIONAL MATCH (n)-[r:IMPORTED_FROM]->() DELETE r
                """.trimIndent(), mapOf("p" to scratch)
            )
            cypher("MATCH (l:${SyncGraph.LINK} {projectId: ${'$'}p}) DETACH DELETE l", mapOf("p" to scratch))
        }

        private fun link(l: JsonNode) {
            val project = ref(l.str("project")!!)
            val nativeId = l.str("nativeId")!!
            val result = graphqlRaw(
                "mutation(${'$'}l: SyncLinkInput!) { syncUpsertLink(link: ${'$'}l) { id } }",
                mapOf(
                    "l" to mapOf(
                        "projectId" to project, "kind" to "ISSUE", "nodeId" to ref(l.str("issue")!!),
                        "nativeId" to nativeId, "origin" to "vec-link:$nativeId", "hops" to 0, "owned" to false,
                        "trust" to "TRUSTED", "state" to "ACTIVE", "decision" to "KNOWN_LINK"
                    )
                )
            )
            assertNoErrors(result, "link")
        }

        // ------------------------------------------------------------ expectations

        private fun check(expect: JsonNode, where: String) {
            for ((k, v) in expect.properties()) {
                if (k == "feed") {
                    for ((p, e) in v.properties()) {
                        val ids = feed(ref(p))
                        e.get("includes")?.elements()?.forEach { assertTrue(ref(it.asString()) in ids, "$where: feed $p lacks $it") }
                        e.get("excludes")?.elements()?.forEach { assertFalse(ref(it.asString()) in ids, "$where: feed $p has $it") }
                    }
                    continue
                }
                match(plain(v), view(snapshot(ref(k))), "$where $k", top = true)
            }
        }

        @Suppress("UNCHECKED_CAST")
        private fun view(snap: JsonNode): Map<String, Any?> {
            val raw = plain(snap) as Map<String, Any?>
            fun list(k: String) = (raw[k] as List<Map<String, Any?>>?) ?: emptyList()
            fun actorId(o: Map<String, Any?>) = (o["actor"] as Map<String, Any?>)["id"]
            val view = LinkedHashMap<String, Any?>()
            for (k in listOf("title", "open", "template", "type", "state", "priority")) {
                view[k] = raw[k]
            }
            view["templatedFields"] = list("templatedFields").associate { f ->
                val v = f["value"] as Map<String, Any?>
                v["name"] as String to mapOf("value" to v["value"], "changedAt" to f["changedAt"], "provenance" to f["provenance"])
            }
            view["trackables"] = list("trackables").associate { it["trackableId"] as String to it }
            view["assignments"] = list("assignments").associate { it["id"] as String to it + ("user" to actorId(it)) }
            view["relations"] = list("relations").associate { it["id"] as String to it + ("target" to it["targetIssueId"]) }
            view["assignees"] = list("assignees").map { actorId(it) }
            return view
        }

        private val exactSections = setOf("templatedFields", "trackables", "assignments", "relations")

        @Suppress("UNCHECKED_CAST")
        private fun match(exp: Any?, act: Any?, path: String, top: Boolean = false) {
            when (exp) {
                is Map<*, *> -> {
                    val a = act as? Map<String, Any?> ?: fail("$path: expected object, got $act")
                    for ((k, v) in exp as Map<String, Any?>) {
                        if (top && k in exactSections) {
                            val actual = a[k] as? Map<String, Any?> ?: fail("$path.$k missing")
                            assertEquals((v as Map<String, Any?>).keys, actual.keys, "$path.$k: keys")
                        }
                        match(v, a[k], "$path.$k")
                    }
                }

                is List<*> -> {
                    val a = act as? List<Any?> ?: fail("$path: expected array, got $act")
                    assertEquals(exp.size, a.size, "$path: size of $a")
                    exp.zip(a).forEachIndexed { i, (e, x) -> match(e, x, "$path[$i]") }
                }

                null -> assertNull(act, "$path: expected null")
                is Number -> assertEquals(exp.toDouble(), (act as? Number)?.toDouble(), path)
                is String -> {
                    val e = instant(exp)
                    if (e != null && act is String && instant(act) != null) {
                        assertEquals(e, instant(act), path)
                    } else {
                        assertEquals(exp, act?.toString(), path)
                    }
                }

                else -> assertEquals(exp, act, path)
            }
        }

        private fun instant(s: String) =
            if (s.length >= 20 && s[4] == '-' && s[10] == 'T') runCatching { OffsetDateTime.parse(s).toInstant() }.getOrNull() else null

        // ------------------------------------------------------------ queries

        private fun snapshot(issueId: String): JsonNode = graphql(
            "query(${'$'}id: String!) { syncIssueSnapshot(issueId: ${'$'}id) { $SNAPSHOT } }", mapOf("id" to issueId)
        ).path("syncIssueSnapshot")

        private fun feed(projectId: String): Set<String> = graphql(
            "query(${'$'}p: String!) { syncChanges(projectId: ${'$'}p, afterSequence: 0, limit: 1000) { items { issueId } } }",
            mapOf("p" to projectId)
        ).path("syncChanges").path("items").elements().map { it.path("issueId").asString() }.toSet()

        private fun linkByNative(projectId: String, nativeId: String): JsonNode = graphql(
            "query(${'$'}p: String!, ${'$'}n: String!) { syncLinkByNative(projectId: ${'$'}p, kind: ISSUE, nativeId: ${'$'}n) { id } }",
            mapOf("p" to projectId, "n" to nativeId)
        ).path("syncLinkByNative")

        /** Not all issues: other tests may use the same database at the same time */
        private fun issueCount(origin: Any?): Long =
            cypher("MATCH (i:Issue {origin: \$origin}) RETURN count(i) AS c", mapOf("origin" to origin)).single()["c"] as Long

        private fun hasErrors(result: JsonNode) = !result.path("errors").isMissingNode && !result.path("errors").isEmpty

        private fun assertNoErrors(result: JsonNode, what: String) {
            assertFalse(hasErrors(result), "$what failed: ${result.path("errors")}")
        }
    }

    companion object {
        private const val PROV = "kind projectId nativeId hops"
        private const val FS = "changedAt provenance { $PROV }"
        private const val SNAPSHOT = "id sequence title { value $FS } open { value $FS } assignees { actor { id } } " +
                "template { value $FS } type { value $FS } state { value { id open } $FS } priority { value $FS } " +
                "templatedFields { value { name value } $FS } trackables { trackableId addedAt provenance { $PROV } } " +
                "assignments { id actor { id } typeId assignedAt provenance { $PROV } typeChangedAt typeProvenance { $PROV } } " +
                "relations { id targetIssueId typeId createdAt provenance { $PROV } typeChangedAt typeProvenance { $PROV } }"

        private val IMPORT = """
            mutation(${'$'}projectId: String!, ${'$'}input: SyncImportIssueInput!) {
              syncImportIssue(projectId: ${'$'}projectId, input: ${'$'}input) {
                issueId existed createdAssignments { index id } createdRelations { index id }
              }
            }
        """.trimIndent()

        private val APPLY = """
            mutation(${'$'}issueId: String!, ${'$'}projectId: String!, ${'$'}changes: [SyncIncomingChangeInput!]!) {
              syncApplyChanges(issueId: ${'$'}issueId, projectId: ${'$'}projectId, changes: ${'$'}changes) {
                sequence createdAssignments { index id } createdRelations { index id }
              }
            }
        """.trimIndent()
    }
}
