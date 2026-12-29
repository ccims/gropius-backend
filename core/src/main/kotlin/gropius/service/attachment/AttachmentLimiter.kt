package gropius.service.attachment

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.nio.ByteBuffer
import java.time.Duration
import java.time.Instant
import kotlin.time.toKotlinDuration

/**
 * Lets only [permits] operations of a user run at the same time, in this instance; the others wait
 */
internal class ParallelLimit(private val permits: Int) {

    private inner class Entry {
        val semaphore = Semaphore(permits)
        var users = 0
    }

    private val entries = HashMap<String, Entry>()

    /** Runs [block], or returns `null` if there is still no room after [wait] */
    suspend fun <T : Any> run(user: String, wait: Duration, block: suspend () -> T): T? {
        val entry = synchronized(entries) { entries.getOrPut(user) { Entry() }.also { it.users++ } }
        // not the result of the block below: the timeout can still end it after the permit was taken
        var acquired = false
        try {
            withTimeoutOrNull(wait.toKotlinDuration()) {
                entry.semaphore.acquire()
                acquired = true
            }
            return if (acquired) block() else null
        } finally {
            if (acquired) entry.semaphore.release()
            synchronized(entries) { if (--entry.users == 0) entries.remove(user) }
        }
    }
}

/**
 * Counts what a user tries, whether or not it succeeds: at most [max] times per [period], in this instance
 */
internal class AttemptLimit(private val max: Int, private val period: Duration) {

    private val attempts = HashMap<String, ArrayDeque<Instant>>()

    /** @return `null`, or how long to wait if there were too many attempts; those are not counted */
    @Synchronized
    fun attempt(user: String, now: Instant = Instant.now()): Duration? {
        val since = now - period
        if (attempts.size > 1000) attempts.values.removeIf { it.last() <= since }
        val times = attempts.getOrPut(user) { ArrayDeque() }
        while (times.isNotEmpty() && times.first() <= since) times.removeFirst()
        if (times.size >= max) return Duration.between(since, times.first())
        times.addLast(now)
        return null
    }
}

/** Ends if the reader does not take a part within [limit], so that nobody can hold a connection to the storage for long */
internal fun Flow<ByteBuffer>.endIfStalled(limit: Duration): Flow<ByteBuffer> = flow {
    collect { part ->
        withTimeoutOrNull(limit.toKotlinDuration()) { emit(part); true } ?: throw IOException("The content was not read for $limit")
    }
}
