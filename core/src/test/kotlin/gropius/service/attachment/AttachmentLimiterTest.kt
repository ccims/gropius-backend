package gropius.service.attachment

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.nio.ByteBuffer
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AttachmentLimiterTest {

    private val long = Duration.ofSeconds(20)
    private val short = Duration.ofMillis(50)

    @Test
    fun `only some run at the same time, per user`() = runBlocking {
        val limit = ParallelLimit(2)
        val end = CompletableDeferred<Unit>()
        val running = List(2) { async { limit.run("a", long) { end.await(); it } } }
        delay(20)
        assertNull(limit.run("a", short) { 1 })
        assertEquals(1, limit.run("b", short) { 1 })
        val waiting = async { limit.run("a", long) { 3 } }
        end.complete(Unit)
        assertEquals(listOf<Int?>(0, 1, 3), (running + waiting).awaitAll())
        // a failure gives the place back, too
        repeat(3) { assertFailsWith<IllegalStateException> { limit.run<Int>("a", short) { error("x") } } }
        assertEquals(1, limit.run("a", short) { 1 })
    }

    @Test
    fun `attempts are counted for a period`() {
        val limit = AttemptLimit(2, Duration.ofHours(1))
        val start = Instant.now()
        fun attempt(user: String, minutes: Long) = limit.attempt(user, start + Duration.ofMinutes(minutes))
        assertEquals(listOf(null, null, Duration.ofMinutes(40)), listOf(attempt("a", 0), attempt("a", 10), attempt("a", 20)))
        assertNull(attempt("b", 20))
        assertNull(attempt("a", 60))
        assertEquals(Duration.ofMinutes(9), attempt("a", 61))
    }

    @Test
    fun `content nobody takes ends, a slow reader does not matter`() = runBlocking {
        var ended = false
        val content = flow {
            try {
                repeat(5) { emit(ByteBuffer.allocate(1)) }
            } finally {
                ended = true
            }
        }.endIfStalled(Duration.ofMillis(300))
        var read = 0
        content.collect { delay(100); read++ }
        assertEquals(5, read)
        ended = false
        assertFailsWith<IOException> { content.collect { delay(20_000) } }
        assertTrue(ended)
    }
}
