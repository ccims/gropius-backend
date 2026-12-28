package gropius.apisync

import gropius.authorization.GropiusAuthorizationContext
import gropius.dto.input.issue.UpdateBodyInput
import gropius.model.architecture.IMSProject
import gropius.service.attachment.AttachmentService
import com.expediagroup.graphql.generator.scalars.ID
import com.expediagroup.graphql.generator.execution.OptionalInput
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import tools.jackson.databind.JsonNode
import java.net.Socket
import java.nio.file.Files
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Attachment operations of api-sync against a real database, with the content in a directory */
class AttachmentSyncTest : AttachmentSyncTestBase() {

    private val JsonNode.id get() = path("attachment").path("id").asString()
    private fun JsonNode.text(name: String) = path(name).let { if (it.isNull || it.isMissingNode) null else it.asString() }

    @Test
    fun `feature and settings`() {
        val features = graphql("{ syncInstance { features } }").path("syncInstance").path("features").items().map { it.asString() }
        assertEquals(listOf("cohort-v1", "attachments-v1"), features)
        val settings = graphql("query { syncAttachmentSettings { publicUrl maxBytes contentTypes } }").path("syncAttachmentSettings")
        assertEquals("https://gropius.example.org", settings.text("publicUrl"))
        assertEquals("$MAX_BYTES", settings.text("maxBytes"))
        assertTrue("image/png" in settings.path("contentTypes").items().map { it.asString() })
    }

    @Test
    fun `an image of the tracker gets its id, is bound by the import, then gets its content`() {
        val tracker = tracker()
        val reader = createUser().also { grantProject(tracker.fixture.projectId, it, "READ") }
        val stranger = createUser()
        val link = tracker.register(file("k1", name = "../x/shot.png")).single()
        assertEquals(listOf("PENDING", "shot.png", "https://tracker.example.org/k1"), listOf("state", "name", "sourceUrl").map { link.path("attachment").text(it) })
        assertEquals(listOf("ACTIVE", "false", null, null), listOf("state", "owned", "reason", "retryAt").map { link.text(it) })
        assertEquals(listOf("77", "7"), listOf("id", "number").map { link.path("issue").text(it) })
        val id = link.id
        assertEquals(emptyList<Any>(), tracker.wanted(), "no text refers to it")

        val issue = tracker.import("see ${image(id)}")
        assertEquals(setOf<Any?>(issue), issuesOf(id))
        assertEquals(listOf(id), tracker.wanted())
        assertEquals(409, tracker.get(id).statusCode())
        assertEquals(listOf(409, 404), listOf(reader, stranger).map { status(it, id) })

        val bytes = png()
        val stored = tracker.put(id, bytes)
        assertEquals(200, stored.statusCode())
        assertEquals(listOf("STORED", "image/png", "${bytes.size}"), listOf("state", "contentType", "size").map { json(stored).text(it) })
        assertEquals(emptyList<Any>(), tracker.wanted())
        // the same again, and something else: nothing changes
        assertEquals(json(stored), json(tracker.put(id, bytes)))
        assertEquals(json(stored), json(tracker.put(id, png())))
        assertEquals("STORED", tracker.missing(id, "NOT_FOUND").text("state"))
        val read = tracker.get(id)
        assertContentEquals(bytes, read.body())
        assertEquals("${bytes.size}", read.headers().firstValue("Content-Length").get())
        assertEquals(listOf(200, 404), listOf(reader, stranger).map { status(it, id) })
    }

    @Test
    fun `registering is idempotent`() {
        val tracker = tracker()
        val long = "ü".repeat(20_000)
        val (a, b, c) = tracker.register(file("b"), file(long), file("a"))
        assertEquals(listOf("b", long, "a"), listOf(a, b, c).map { it.path("ref").text("key") })
        assertEquals(3, setOf(a.id, b.id, c.id).size)
        val again = tracker.register(file("a", "new address", "new.png"), file("new"), file("a", "new address", "new.png"))
        assertEquals(listOf(c.id, c.id), listOf(again[0].id, again[2].id))
        assertEquals(listOf("new address", "new.png"), listOf(again[0].path("ref").text("address"), again[0].path("attachment").text("name")))
        assertEquals(emptyList<Any>(), tracker.register(*emptyArray()))
        // the same file in another project is another attachment
        assertNotEquals(a.id, tracker().register(file("b")).single().id)
        val issue = tracker.import(image(a.id) + image(c.id))
        assertEquals(setOf(a.id, c.id), tracker.links(listOf("a", "unknown"), listOf(a.id, UUID.randomUUID().toString(), "x"), issue).map { it.id }.toSet())

        val ids = runBlocking(Dispatchers.IO) {
            List(8) { n -> async { tracker.register(*(1..10).map { file("same$it") }.let { if (n % 2 == 0) it else it.reversed() }.toTypedArray()) } }.awaitAll()
        }.flatten().groupBy({ it.path("ref").text("key") }, { it.id })
        assertEquals(10, ids.size)
        assertTrue(ids.values.all { it.toSet().size == 1 })
        assertEquals(10, ids.values.map { it.first() }.toSet().size)
    }

    @Test
    fun `an upload is recorded, last one wins`() {
        val tracker = tracker()
        val user = tracker.fixture.admin
        val issue = tracker.import("x")
        val id = upload(user).also { write(user, issue, image(it)) }
        assertEquals(setOf<Any?>(issue), issuesOf(id))
        assertEquals(200, tracker.get(id).statusCode())
        val uploading = tracker.upsert(id, issue, "UPLOADING", "issue" to mapOf("id" to "5", "number" to "50"))
        assertEquals(listOf("UPLOADING", "true"), listOf("state", "owned").map { uploading.text(it) })
        assertEquals("50", uploading.path("issue").text("number"))
        assertTrue(uploading.path("ref").isNull)
        val failed = tracker.upsert(id, issue, "FAILED", "reason" to "UNAVAILABLE", "retryAt" to "2026-12-24T10:00:00Z")
        assertEquals(listOf("FAILED", "UNAVAILABLE"), listOf("state", "reason").map { failed.text(it) })
        assertEquals(OffsetDateTime.parse("2026-12-24T10:00:00Z").toInstant(), OffsetDateTime.parse(failed.text("retryAt")).toInstant())
        assertTrue(failed.path("issue").isNull)
        val active = tracker.upsert(id, issue, "ACTIVE", ref("up"))
        assertEquals(listOf("ACTIVE", null, null), listOf("state", "reason", "retryAt").map { active.text(it) })
        assertEquals(active, tracker.links(keys = listOf("up")).single())
        assertEquals(active, tracker.links(ids = listOf(id), issue = issue).single())
        // its address in another text is this attachment, not a new one
        assertEquals(id, tracker.register(file("up")).single().id)

        // the project may read it, but the issue that names it has to be one it belongs to
        val typed = tracker.import("x")
        cypher("MATCH (i:Issue {id: \$id}) SET i.bodyBody = \$text", "id" to typed, "text" to image(id))
        assertEquals("NOT_FOUND", code(tracker.upsertRaw(id, typed, "ACTIVE", ref("up"))))

        // an error of the caller has no code, one about the file has
        assertNull(code(tracker.upsertRaw(id, issue, "ACTIVE")))
        assertNull(code(tracker.upsertRaw(id, issue, "FAILED", ref("up"))))
        val second = upload(user).also { write(user, issue, image(id) + image(it)) }
        assertEquals("NOT_FOUND", code(tracker.upsertRaw(second, issue, "ACTIVE", ref("up"))))
        val found = tracker.registerNew().also { tracker.apply(issue, tracker.comment(image(it))) }
        assertEquals("NOT_FOUND", code(tracker.upsertRaw(found, issue, "UPLOADING")))
        assertEquals("false", tracker.links(ids = listOf(found), issue = issue).single().text("owned"))
        // uploads are never fetched, and nobody can replace what they show
        assertFalse(id in tracker.wanted())
        assertEquals(404, tracker.put(id, png()).statusCode())
        assertEquals("NOT_FOUND", code(tracker.missingRaw(id, "NOT_FOUND")))
    }

    @Test
    fun `content that cannot be had is asked for again when it is due`() {
        val tracker = tracker()
        val (a, b, c) = List(3) { tracker.registerNew() }
        tracker.import(image(a) + image(b) + image(c))
        assertEquals(listOf(a, b), tracker.wanted(2))
        val now = OffsetDateTime.now()
        assertEquals("MISSING", tracker.missing(a, "UNAVAILABLE", now.minusSeconds(5)).text("state"))
        assertEquals("UNAVAILABLE", tracker.missing(b, "UNAVAILABLE", now.plusHours(1)).text("reason"))
        assertEquals("TOO_LARGE", tracker.missing(c, "TOO_LARGE").text("reason"))
        assertEquals(listOf(a), tracker.wanted())
        assertEquals(200, tracker.put(c, png()).statusCode())
        assertNull(tracker.attachment(c).text("reason"))
    }

    /**
     * Somebody who can only write on tracker A types the id of an image he may not see. It must not become readable in
     * Gropius, and must not be uploaded to tracker B, which gets a copy of the issue.
     */
    @Test
    fun `an id typed on one tracker gives nobody the image`() {
        val a = tracker("scopedims", SCOPED_TOKEN)
        val b = trackerFor(a, "otherims", OTHER_TOKEN)
        val reader = createUser().also { grantProject(a.fixture.projectId, it, "READ") }
        val admin = a.fixture.admin
        // one only users know, one from another tracker, and one that tracker B has in another issue of this very project
        val foreign = tracker()
        val secretIssue = foreign.import("x")
        val uploaded = upload(foreign.fixture.admin).also { write(foreign.fixture.admin, secretIssue, image(it)) }
        val imported = foreign.registerNew().also { foreign.apply(secretIssue, foreign.comment(image(it))); foreign.put(it, png()) }
        val onlyB = b.registerNew().also { b.put(it, png()) }

        for (id in listOf(uploaded, imported, onlyB)) {
            val before = issuesOf(id)
            val issues = listOf(
                a.import(image(id)),
                a.import("x", listOf(a.comment(image(id)))),
                a.import("x").also { a.apply(it, a.change("body", "2021-01-01T00:00:00Z", "body" to image(id))) },
                a.import("x").also { issue ->
                    val comment = a.apply(issue, a.comment("x")).single()
                    a.apply(issue, a.change("commentEdited", "2021-01-01T00:00:00Z", "commentId" to comment, "body" to image(id)))
                }
            )
            for (issue in issues) b.export(issue)
            assertEquals(before, issuesOf(id))
            assertEquals(404, status(reader, id))
            for (tracker in listOf(a, b)) {
                for (issue in issues + secretIssue) {
                    for (state in listOf("UPLOADING", "FAILED")) assertEquals("NOT_FOUND", code(tracker.upsertRaw(id, issue, state)))
                    assertEquals("NOT_FOUND", code(tracker.upsertRaw(id, issue, "ACTIVE", ref("stolen"))))
                }
                assertEquals(404, tracker.get(id).statusCode())
                for (issue in issues) assertEquals(emptyList<Any>(), tracker.links(listOf("stolen"), listOf(id), issue))
            }
            assertEquals(404, a.put(id, png()).statusCode())
            assertEquals("NOT_FOUND", code(a.missingRaw(id, "NOT_FOUND")))
            // somebody who may see it corrects the text; tracker B writes the text it got back
            write(admin, issues[0], "typo corrected ${image(id)}")
            b.apply(issues[0], b.change("body", "2030-01-01T00:00:00Z", "body" to "edited ${image(id)}"))
            assertEquals(before, issuesOf(id))
            assertEquals("NOT_FOUND", code(b.upsertRaw(id, issues[0], "UPLOADING")))
        }
        // where they belong, they are still there
        assertEquals(listOf(200, 200), listOf(uploaded, imported).map { foreign.get(it).statusCode() })
        assertEquals("UPLOADING", foreign.upsert(uploaded, secretIssue, "UPLOADING").text("state"))
    }

    /**
     * The upload to the tracker failed, so its text has a link to Gropius with the id. Somebody there puts it into another
     * issue, whose readers in Gropius may not see the image.
     */
    @Test
    fun `an upload that did not arrive gives no other issue the image`() {
        val tracker = tracker()
        val component = createComponent(tracker.fixture.projectId)
        cypher("MATCH (p:IMSProject {id: \$p}), (t:Trackable {id: \$t}) CREATE (p)-[:SYNC_SCOPE]->(t)", "p" to tracker.project, "t" to component)
        val reader = createUser().also { grantComponent(component, it, "READ") }
        val issue = tracker.import("x")
        val id = upload(tracker.fixture.admin).also { write(tracker.fixture.admin, issue, image(it)) }
        fun other(text: String) = tracker.import(text, trackables = listOf(component))

        assertEquals(setOf<Any?>(issue), issuesOf(id))
        for (state in listOf("UPLOADING", "FAILED")) {
            tracker.upsert(id, issue, state)
            val other = other(image(id))
            tracker.apply(other, tracker.comment(image(id)))
            assertEquals(setOf<Any?>(issue), issuesOf(id), state)
            assertEquals(404, status(reader, id), state)
            assertEquals("NOT_FOUND", code(tracker.upsertRaw(id, other, state)))
        }

        // the retry works, and from then on everybody on the tracker can see the image, and may use it
        tracker.upsert(id, issue, "UPLOADING")
        tracker.upsert(id, issue, "ACTIVE", ref("retried"))
        assertEquals(200, tracker.get(id).statusCode())
        val other = other(image(id))
        assertEquals(setOf<Any?>(issue, other), issuesOf(id))
        assertEquals(200, status(reader, id))
    }

    /**
     * The address of the file on the tracker is only for texts of issues the image belongs to. A refused reference that was
     * exported with it would be read back as the tracker's own image, which everybody there may use.
     */
    @Test
    fun `a refused reference never gets the address on the tracker`() {
        val a = tracker("scopedims", SCOPED_TOKEN)
        val b = trackerFor(a, "otherims", OTHER_TOKEN)
        val key = UUID.randomUUID().toString()
        val id = b.register(file(key)).single().id
        val home = b.import(image(id))
        // somebody on tracker A, which does not have the image, types its id; tracker B gets a copy of the issue
        val typed = a.import(image(id))
        assertEquals(setOf<Any?>(home), issuesOf(id))
        b.export(typed)
        assertEquals(listOf(id), b.links(ids = listOf(id), issue = home).map { it.id })
        assertEquals(emptyList<Any>(), b.links(ids = listOf(id), issue = typed))
        assertEquals(emptyList<Any>(), b.links(ids = listOf(id), issue = UUID.randomUUID().toString()))
        val withoutIssue = b.linksRaw(ids = listOf(id))
        assertEquals(1, withoutIssue.path("errors").size(), "$withoutIssue")
        assertNull(code(withoutIssue))
        // reading a text of the tracker needs no issue
        assertEquals(id, b.links(keys = listOf(key)).single().id)
        // still bound, but the issue has left the project
        moveIssue(home, createFixture().projectId)
        unlinkIssue(home)
        assertEquals(setOf<Any?>(home), issuesOf(id))
        assertEquals(emptyList<Any>(), b.links(ids = listOf(id), issue = home))
    }

    @Test
    fun `a project over its limit for a day gets the rest later`() {
        val tracker = tracker()
        val (first, second) = List(2) { tracker.registerNew() }
        tracker.import(image(first) + image(second))
        assertEquals(200, tracker.put(first, png()).statusCode())
        cypher("MATCH (a:Attachment {id: \$id}) SET a.size = \$size", "id" to first, "size" to MAX_IMPORT)
        val refused = tracker.put(second, png())
        assertEquals(507 to "QUOTA", refused.statusCode() to json(refused).text("code"))
        assertTrue(refused.headers().firstValue("Retry-After").get().toInt() in 86_000..86_400)
        assertEquals("QUOTA", tracker.missing(second, "UNAVAILABLE", OffsetDateTime.now()).text("reason"))
        assertEquals(emptyList<Any>(), tracker.wanted())
        cypher("MATCH (a:Attachment {id: \$id}) SET a.retryAt = datetime(), a.storedAt = null", "id" to second)
        cypher("MATCH (a:Attachment {id: \$id}) SET a.storedAt = datetime() - duration('P1DT1M')", "id" to first)
        assertEquals(listOf(second), tracker.wanted())
        assertEquals(200, tracker.put(second, png()).statusCode())
    }

    @Test
    fun `content the storage lost is wanted again`() {
        val tracker = tracker()
        val id = tracker.registerNew()
        val issue = tracker.import(image(id))
        val bytes = png()
        assertEquals(200, tracker.put(id, bytes).statusCode())
        runBlocking { blobStore.delete(AttachmentService.key(id)) }
        assertEquals(emptyList<Any>(), tracker.wanted())
        assertEquals(409, tracker.get(id).statusCode())
        assertEquals(listOf(id), tracker.wanted())
        assertEquals(404, tracker.put(id, png()).statusCode())
        assertEquals(200, tracker.put(id, bytes).statusCode())
        assertContentEquals(bytes, tracker.get(id).body())
        assertEquals(setOf<Any?>(issue), issuesOf(id))
    }

    /**
     * The sync looks for typed ids in the raw text of the tracker, and removes markers and invisible characters afterwards.
     * So an id can be in a text although the sync knows nothing about it. The project has the image, so only the list counts.
     */
    @Test
    fun `an id the sync did not translate binds nothing`() {
        val tracker = tracker()
        val component = createComponent(tracker.fixture.projectId)
        cypher("MATCH (p:IMSProject {id: \$p}), (t:Trackable {id: \$t}) CREATE (p)-[:SYNC_SCOPE]->(t)", "p" to tracker.project, "t" to component)
        val reader = createUser().also { grantComponent(component, it, "READ") }
        val home = tracker.import("x")
        val (id, other) = List(2) { tracker.registerNew() }
        tracker.apply(home, tracker.comment(image(id) + image(other)))
        fun Map<String, Any?>.saying(ids: List<String>?) = if (ids == null) this - "attachmentIds" else this + ("attachmentIds" to ids)
        fun issue(text: String, ids: List<String>?) = tracker.import(text, trackables = listOf(component), translated = ids)
        fun change(type: String, at: String, vararg more: Pair<String, Any?>) = tracker.change(type, "${at}T00:00:00Z", *more)

        for (said in listOf(null, emptyList(), listOf(other), listOf("x"))) {
            issue(image(id), said)
            tracker.import("x", listOf(tracker.comment(image(id)).saying(said)), listOf(component))
            val issue = issue("x", null)
            val comment = tracker.apply(
                issue, change("body", "2021-01-01", "body" to image(id)).saying(said), tracker.comment(image(id)).saying(said), tracker.comment("x")
            ).last()
            tracker.apply(issue, change("commentEdited", "2021-01-01", "commentId" to comment, "body" to image(id)).saying(said))
            assertEquals(setOf<Any?>(home), issuesOf(id), "$said")
            assertEquals(404, status(reader, id))
        }

        // each list is only for its own text, and only for the version that is kept
        val issue = issue("x", listOf(id))
        val comment = tracker.apply(issue, tracker.comment(image(other)).saying(listOf(id)), tracker.comment(image(id)).saying(listOf(other)), tracker.comment("x")).last()
        tracker.apply(
            issue, change("commentEdited", "2022-01-02", "commentId" to comment, "body" to "${image(id)} new").saying(null),
            change("commentEdited", "2022-01-01", "commentId" to comment, "body" to image(id))
        )
        tracker.apply(issue, change("commentEdited", "2021-06-01", "commentId" to comment, "body" to image(id)))
        assertEquals(listOf(setOf<Any?>(home), setOf<Any?>(home)), listOf(id, other).map(::issuesOf))

        // every write can say it
        val said = listOf(
            issue(image(id), listOf(id)), tracker.import("x", listOf(tracker.comment(image(id))), listOf(component)),
            issue("x", null).also { tracker.apply(it, change("body", "2021-01-01", "body" to image(id))) },
            issue("x", null).also { tracker.apply(it, tracker.comment(image(id))) },
            issue("x", null).also {
                val edited = tracker.apply(it, tracker.comment("x")).single()
                tracker.apply(it, change("commentEdited", "2021-01-01", "commentId" to edited, "body" to image(id)))
            },
            tracker.import("x", listOf(change("body", "2021-01-01", "body" to image(id))), listOf(component))
        )
        assertEquals(said.toSet<Any?>() + home, issuesOf(id))
        assertEquals(409, status(reader, id))
        // where it belongs already, it needs no list
        tracker.apply(said[0], tracker.comment("again ${image(id)}").saying(null))
        assertEquals(2, cypher("MATCH (:Issue {id: \$i})-[:BODY|ISSUE_COMMENT]->()-[r:ATTACHMENT_REFERENCE {allowed: true}]->() RETURN r", "i" to said[0]).size)
    }

    @Test
    fun `an image moves within its issue, whether or not it was uploaded`() {
        val tracker = tracker()
        for (state in listOf(null, "UPLOADING", "FAILED", "ACTIVE")) {
            val issue = tracker.import("x")
            val id = upload(tracker.fixture.admin).also { write(tracker.fixture.admin, issue, image(it)) }
            if (state != null) tracker.upsert(id, issue, state, *(if (state == "ACTIVE") arrayOf(ref(id)) else emptyArray()))
            fun texts() = cypher("MATCH (t)-[:ATTACHMENT_REFERENCE {allowed: true}]->(:Attachment {id: \$id}) RETURN labels(t) AS l", "id" to id)
                .map { if ("IssueComment" in it["l"] as List<*>) "comment" else "body" }
            assertEquals(listOf("body"), texts())
            // removed first and added later, or both at once
            tracker.apply(issue, tracker.change("body", OffsetDateTime.now().toString(), "body" to "without"))
            assertEquals(emptyList<Any>(), texts())
            tracker.apply(issue, tracker.comment(image(id)))
            assertEquals(listOf("comment"), texts(), "$state")
            tracker.apply(issue, tracker.change("body", OffsetDateTime.now().toString(), "body" to image(id)), tracker.comment("x ${image(id)}"))
            assertEquals(3, texts().size, "$state")
            assertEquals(setOf<Any?>(issue), issuesOf(id))
        }
    }

    @Test
    fun `a user uses an image in two issues`() {
        val tracker = tracker()
        val admin = tracker.fixture.admin
        val issues = List(2) { tracker.import("x") }
        val id = upload(admin)
        for (issue in issues) write(admin, issue, image(id))
        assertEquals(issues.toSet<Any?>(), issuesOf(id))
        tracker.upsert(id, issues[0], "FAILED", "reason" to "UNAVAILABLE")
        // each issue may upload it, and each text of the tracker keeps it
        tracker.upsert(id, issues[1], "UPLOADING")
        for (issue in issues) tracker.apply(issue, tracker.change("body", OffsetDateTime.now().toString(), "body" to "edited ${image(id)}"), tracker.comment(image(id)))
        assertEquals(issues.toSet<Any?>(), issuesOf(id))
    }

    @Test
    fun `an image is relayed to a second and a third tracker`() {
        val a = tracker("scopedims", SCOPED_TOKEN)
        val b = trackerFor(a, "otherims", OTHER_TOKEN)
        val c = trackerFor(a, "thirdims", OTHER_TOKEN)
        // the first import of an image found on the tracker, before there is any content
        val id = a.registerNew()
        val issue = a.import(image(id))
        assertEquals(setOf<Any?>(issue), issuesOf(id))
        val bytes = png().also { a.put(id, it) }
        for (tracker in listOf(b, c)) {
            tracker.export(issue)
            tracker.upsert(id, issue, "UPLOADING")
            assertContentEquals(bytes, tracker.get(id).body())
            // somebody answers there with the image, before the upload is recorded
            tracker.apply(issue, tracker.comment("early ${image(id)}"))
            tracker.upsert(id, issue, "ACTIVE", ref("copy"))
            tracker.apply(issue, tracker.comment("late ${image(id)}"))
        }
        val references = cypher("MATCH (t)-[r:ATTACHMENT_REFERENCE]->(:Attachment {id: \$id}) RETURN r.allowed AS allowed", "id" to id)
        assertEquals(List(5) { true }, references.map { it["allowed"] })
        assertEquals(setOf<Any?>(issue), issuesOf(id))
        // a new issue on the third tracker
        val other = c.import(image(id))
        assertEquals(setOf<Any?>(issue, other), issuesOf(id))
    }

    @Test
    fun `an image goes from one tracker to another`() {
        val a = tracker("scopedims", SCOPED_TOKEN)
        val b = trackerFor(a, "otherims", OTHER_TOKEN)
        val id = a.registerNew()
        val issue = a.import(image(id))
        val bytes = png().also { a.put(id, it) }
        // B gets it with the issue, and has no right to the record of A
        assertContentEquals(bytes, b.get(id).body())
        assertEquals(emptyList<Any>(), b.links(ids = listOf(id), issue = issue))
        assertEquals(404, b.put(id, png()).statusCode())
        b.upsert(id, issue, "ACTIVE", ref("copy"))
        // used in another issue by somebody on B
        val other = b.import(image(b.links(keys = listOf("copy")).single().id))
        assertEquals(setOf<Any?>(issue, other), issuesOf(id))
        // the issues leave the project: so does the image
        moveIssue(issue, createFixture().projectId)
        moveIssue(other, createFixture().projectId)
        listOf(issue, other).forEach(::unlinkIssue)
        assertEquals(listOf(404, 404), listOf(a, b).map { it.get(id).statusCode() })
        assertEquals("NOT_FOUND", code(b.upsertRaw(id, issue, "UPLOADING")))
    }

    @Test
    fun `tokens and projects`() {
        val own = tracker("scopedims", SCOPED_TOKEN)
        val id = own.registerNew().also { own.import(image(it)); own.put(it, png()) }
        fun codeOf(token: String?, project: String?) = send(id, project, token) { GET() }.let { it.statusCode() to json(it).text("code") }
        assertEquals(401 to "UNAUTHENTICATED", codeOf(null, own.project))
        assertEquals(401 to "UNAUTHENTICATED", codeOf("wrong", own.project))
        assertEquals(401 to "UNAUTHENTICATED", codeOf("", own.project))
        assertEquals(401, send("$id", "${own.project}&access_token=$SCOPED_TOKEN&token=$SCOPED_TOKEN", null) { GET() }.statusCode())
        assertEquals(404 to "NOT_FOUND", codeOf(OTHER_TOKEN, own.project))
        assertEquals(404 to "NOT_FOUND", codeOf(SCOPED_TOKEN, UUID.randomUUID().toString()))
        assertEquals(404 to "NOT_FOUND", codeOf(SCOPED_TOKEN, null))
        assertEquals(404, own.get("not-an-id").statusCode())

        // a token of another type may do nothing in the project, and that is no matter of one attachment
        val thief = Tracker(own.fixture, own.project, OTHER_TOKEN)
        assertEquals(404, thief.put(id, png()).statusCode())
        assertNull(code(thief.registerRaw(listOf(file("x")))))
        assertNull(code(thief.missingRaw(id, "NOT_FOUND")))
        assertNull(code(thief.upsertRaw(id, "x", "UPLOADING")))
        for (query in listOf("syncWantedAttachments(projectId: \"${own.project}\", limit: 1)", "syncAttachmentLinks(projectId: \"${own.project}\", keys: [], attachmentIds: [\"$id\"], issueId: \"x\")")) {
            assertNull(code(graphqlRaw("{ $query { state } }", token = OTHER_TOKEN)))
        }
    }

    @Test
    fun `refused content`() {
        val tracker = tracker()
        val id = tracker.registerNew().also { tracker.import(image(it)) }
        fun put(bytes: ByteArray) = tracker.put(id, bytes).let { it.statusCode() to json(it).text("code") }
        assertEquals(415 to "TYPE_NOT_ALLOWED", put("<svg xmlns='http://www.w3.org/2000/svg'/>".toByteArray()))
        assertEquals(400 to "INVALID_UPLOAD", put(ByteArray(0)))
        assertEquals(413 to "TOO_LARGE", put(png() + ByteArray(MAX_BYTES)))
        // without a length in advance
        val chunked = send(id, tracker.project, TOKEN) {
            val bytes = png() + ByteArray(MAX_BYTES)
            PUT(java.net.http.HttpRequest.BodyPublishers.ofInputStream { bytes.inputStream() })
        }
        assertEquals(413, chunked.statusCode())
        assertEquals("PENDING", tracker.attachment(id).text("state"))
        assertEquals(200, tracker.put(id, png()).statusCode())
    }

    /** The connection ends in the middle of a picture whose first part alone would be a valid one */
    @Test
    fun `an incomplete PUT is never stored`() {
        val tracker = tracker()
        val picture = png()
        for (chunked in listOf(false, true)) {
            val id = tracker.registerNew().also { tracker.import(image(it)) }
            repeat(5) {
                Socket("localhost", port).use { socket ->
                    val out = socket.getOutputStream()
                    val length = if (chunked) "Transfer-Encoding: chunked" else "Content-Length: ${picture.size + 1000}"
                    out.write("PUT /attachments/$id/content?projectId=${tracker.project} HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer $TOKEN\r\n$length\r\n\r\n".toByteArray())
                    if (chunked) out.write("${picture.size.toString(16)}\r\n".toByteArray())
                    out.write(picture)
                    if (chunked) out.write("\r\n".toByteArray())
                    out.flush()
                    Thread.sleep(100)
                }
            }
            Thread.sleep(500)
            assertEquals("PENDING", tracker.attachment(id).text("state"))
            assertNull(runBlocking { attachmentService.repository.findById(id).block()!!.sha256 })
            val whole = png()
            assertEquals(200, tracker.put(id, whole).statusCode())
            assertContentEquals(whole, tracker.get(id).body())
        }
    }

    @Test
    fun `every text the sync writes binds, and only what it became`() {
        val tracker = tracker()
        val ids = List(7) { tracker.registerNew() }
        val issue = tracker.import("x", listOf(tracker.comment(image(ids[0]))))
        val comment = tracker.apply(issue, tracker.comment("x"), tracker.change("body", "2021-01-01T00:00:00Z", "body" to image(ids[1]))).single()
        tracker.apply(issue, tracker.change("commentEdited", "2021-01-01T00:00:00Z", "commentId" to comment, "body" to image(ids[2])))
        assertEquals(listOf(1, 1, 1), ids.take(3).map { issuesOf(it).size })

        // conflicts: an older edit loses, and of several in one batch the last one counts
        tracker.apply(
            issue, tracker.change("body", "2020-06-01T00:00:00Z", "body" to image(ids[3])),
            tracker.change("commentEdited", "2022-01-02T00:00:00Z", "commentId" to comment, "body" to image(ids[5])),
            tracker.change("commentEdited", "2022-01-01T00:00:00Z", "commentId" to comment, "body" to image(ids[4]))
        )
        assertEquals(listOf(0, 0, 1), listOf(3, 4, 5).map { issuesOf(ids[it]).size })
        // a batch that fails leaves nothing
        val result = tracker.applyRaw(issue, tracker.comment(image(ids[6])), tracker.change("commentEdited", "2022-01-01T00:00:00Z", "commentId" to "none", "body" to "x"))
        assertHasErrors(result)
        assertEquals(0, issuesOf(ids[6]).size)

        fun references(id: String) = cypher("MATCH (t)-[r:ATTACHMENT_REFERENCE {allowed: true}]->(:Attachment {id: \$id}) RETURN t.id", "id" to id).size
        assertEquals(listOf(1, 1, 0, 1), listOf(0, 1, 2, 5).map { references(ids[it]) })
        tracker.apply(issue, tracker.change("commentDeleted", "2023-01-01T00:00:00Z", "commentId" to comment))
        assertEquals(0, references(ids[5]))
    }

    @Test
    fun `the clean-up and the links of the sync`() {
        val a = tracker("scopedims", SCOPED_TOKEN)
        val b = trackerFor(a, "otherims", OTHER_TOKEN)
        val month = Duration.ofDays(30)
        val minute = Duration.ofMinutes(1)
        fun state(id: String) = cypher("MATCH (a:Attachment {id: \$id}) RETURN a.state AS s", "id" to id).singleOrNull()?.get("s")
        fun cleanUpAfter(duration: Duration) = runBlocking { cleanup.run(OffsetDateTime.now() + duration) }

        val key = UUID.randomUUID().toString()
        val id = a.register(file(key)).single().id
        val issue = a.import(image(id))
        val bytes = png().also { a.put(id, it) }
        b.upsert(id, issue, "ACTIVE", ref(key))
        // registered, but the import never happened: no upload that was given up, but nothing to keep for ever either
        val unused = a.registerNew()
        cleanUpAfter(Duration.ofHours(2))
        assertEquals("PENDING", state(unused))
        cleanUpAfter(Duration.ofDays(7) + minute)
        assertEquals("REMOVED", state(unused))
        cleanUpAfter(Duration.ofDays(400))
        assertEquals(listOf("STORED", "REMOVED"), listOf(state(id), state(unused)))

        a.apply(issue, a.change("body", "2021-01-01T00:00:00Z", "body" to "without"))
        cleanUpAfter(Duration.ZERO)
        cleanUpAfter(month - minute)
        assertEquals(200, b.get(id).statusCode())
        cleanUpAfter(month + minute)
        assertEquals("REMOVED", state(id))
        assertNull(runBlocking { gropiusBlob(id) })
        cleanUpAfter(month + Duration.ofDays(400))
        // both trackers still have the address, so it keeps its id
        assertEquals("REMOVED", state(id))
        assertEquals(listOf(id, id), listOf(a, b).map { it.links(keys = listOf(key)).single().id })
        assertEquals(id, a.register(file(key)).single().id)
        assertEquals(emptyList<Any>(), a.wanted())
        assertEquals(404, a.put(id, bytes).statusCode())
        assertEquals(404, a.get(id).statusCode())

        // the image is used again: the content is fetched once more, by the project that can
        a.apply(issue, a.change("body", "2022-01-01T00:00:00Z", "body" to image(id)))
        assertEquals("PENDING", state(id))
        assertEquals(listOf(listOf(id), emptyList()), listOf(a, b).map { it.wanted() })
        assertEquals(200, a.put(id, bytes).statusCode())
        cleanUpAfter(Duration.ofDays(400))
        assertContentEquals(bytes, b.get(id).body())
    }

    @Test
    fun `an image that a person removed stays removed for the sync`() {
        val a = tracker("scopedims", SCOPED_TOKEN)
        val b = trackerFor(a, "otherims", OTHER_TOKEN)
        val user = a.fixture.admin
        fun remove(id: String) = runBlocking { attachmentService.remove(user, id) }
        val key = UUID.randomUUID().toString()
        val id = a.register(file(key)).single().id
        val issue = a.import(image(id))
        val bytes = png().also { a.put(id, it) }
        b.upsert(id, issue, "ACTIVE", ref(key))
        val waiting = a.registerNew().also { a.apply(issue, a.comment(image(it))) }
        assertEquals(listOf(waiting), a.wanted())
        listOf(id, waiting).forEach(::remove)
        assertNull(runBlocking { gropiusBlob(id) })

        fun assertStaysRemoved() {
            assertEquals(emptyList<Any>(), a.wanted() + b.wanted())
            for (image in listOf(id, waiting)) {
                assertEquals(listOf(404, 409), listOf(a.put(image, bytes), a.get(image)).map { it.statusCode() })
                assertEquals("REMOVED", a.missing(image, "UNAVAILABLE", OffsetDateTime.now()).text("state"))
                assertEquals(409, status(user, image))
            }
        }
        assertStaysRemoved()
        // the links stay, so the address on both trackers is still this image, without the address of the original
        assertEquals(id, a.register(file(key)).single().id)
        for (link in listOf(a, b).map { it.links(keys = listOf(key)).single() } + b.links(ids = listOf(id), issue = issue)) {
            assertEquals(listOf("REMOVED", null), listOf("state", "sourceUrl").map { link.path("attachment").text(it) })
            assertEquals("ACTIVE", link.text("state"))
        }
        // the texts are written again, in the same and in another issue, also long after the clean-up
        a.apply(issue, a.change("body", "2021-01-01T00:00:00Z", "body" to "again ${image(id)}"))
        val second = a.import(image(id))
        assertStaysRemoved()
        a.apply(issue, a.change("body", "2022-01-01T00:00:00Z", "body" to "without"))
        a.apply(second, a.change("body", "2022-01-01T00:00:00Z", "body" to "without"))
        for (days in listOf(0L, 31, 400)) runBlocking { cleanup.run(OffsetDateTime.now().plusDays(days)) }
        assertEquals(emptySet(), issuesOf(id))
        a.apply(issue, a.change("body", "2023-01-01T00:00:00Z", "body" to image(id)))
        assertEquals(setOf<Any?>(issue), issuesOf(id))
        assertStaysRemoved()

        // an upload that was not sent to the tracker yet: its state says that there is nothing to send
        val own = upload(user).also { write(user, issue, image(it)) }
        remove(own)
        assertEquals("REMOVED", b.upsert(own, issue, "UPLOADING").path("attachment").text("state"))
    }

    @Test
    fun `the links of a deleted IMSProject go`() {
        val a = tracker("scopedims", SCOPED_TOKEN)
        val b = trackerFor(a, "otherims", OTHER_TOKEN)
        val (stored, waiting) = List(2) { a.registerNew() }
        val issue = a.import(image(stored) + image(waiting))
        val bytes = png().also { a.put(stored, it) }
        b.upsert(stored, issue, "ACTIVE", ref("copy"))
        fun links(id: String) = cypher("MATCH (l:SyncAttachmentLink)-[:SYNC_ATTACHMENT]->(:Attachment {id: \$id}) RETURN l.projectId AS p", "id" to id).map { it["p"] }.toSet()
        runBlocking { cleanup.run() }
        assertEquals(listOf<Set<Any?>>(setOf(a.project, b.project), setOf(a.project)), listOf(stored, waiting).map(::links))

        inTransaction { imsProjectService.deleteIMSProject(nodeRepository.findById(a.project).awaitSingle() as IMSProject) }
        runBlocking { cleanup.run() }
        assertEquals(listOf<Set<Any?>>(setOf(b.project), emptySet()), listOf(stored, waiting).map(::links))
        // the content stays; what was never fetched is not waited for any more
        assertContentEquals(bytes, b.get(stored).body())
        assertEquals(
            listOf("MISSING", "NO_ACCESS"),
            cypher("MATCH (a:Attachment {id: \$id}) RETURN a.state AS s, a.reason AS r", "id" to waiting).single().let { listOf(it["s"], it["r"]) }
        )
        // no tracker needs the id any more, so the node goes, too
        b.apply(issue, b.change("body", "2021-01-01T00:00:00Z", "body" to "without"))
        for (days in listOf(0L, 31, 62)) runBlocking { cleanup.run(OffsetDateTime.now().plusDays(days)) }
        val left = cypher("MATCH (a:Attachment) WHERE a.id IN \$ids RETURN a.id AS id", "ids" to listOf(stored, waiting)).map { it["id"] }
        assertEquals(listOf<Any?>(stored), left, "the other tracker still knows the first one")
    }

    @org.springframework.beans.factory.annotation.Autowired
    private lateinit var imsProjectService: gropius.service.architecture.IMSProjectService

    private suspend fun gropiusBlob(id: String) = blobStore.get(AttachmentService.key(id))

    @org.springframework.beans.factory.annotation.Autowired
    private lateinit var blobStore: gropius.service.attachment.BlobStore

    /** A user edits the body in Gropius */
    private fun write(user: GropiusAuthorizationContext, issue: String, text: String) {
        val body = withIssue(issue) { it.body().value.rawId!! }
        inTransaction {
            issueService.updateBody(user, UpdateBodyInput().apply { id = ID(body); this.body = OptionalInput.Defined(text) })
            Unit
        }
    }

    companion object {
        private const val MAX_BYTES = 200_000
        private const val MAX_IMPORT = 2_000_000L

        private val directory by lazy { Files.createTempDirectory("gropius-attachments") }

        @JvmStatic
        @DynamicPropertySource
        fun storage(registry: DynamicPropertyRegistry) {
            registry.add("gropius.storage.type") { "directory" }
            registry.add("gropius.storage.directory") { directory.resolve("blobs").toString() }
            registry.add("gropius.storage.max-image-bytes") { MAX_BYTES }
            registry.add("gropius.storage.max-import-bytes-per-day") { MAX_IMPORT }
            registry.add("gropius.public-url") { "https://gropius.example.org/" }
        }
    }
}
