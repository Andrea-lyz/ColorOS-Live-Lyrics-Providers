package io.github.andrealtb.coloroslyrics.provider.universal.api

import org.json.JSONObject
import org.junit.Test
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HedgedSearchTest {
    private val executor = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }

    private fun attempt(label: String, delayMs: Long = 0L, calls: AtomicInteger? = null, answer: () -> List<String>?) =
        HedgedSearch.Attempt(label) {
            calls?.incrementAndGet()
            if (delayMs > 0L) Thread.sleep(delayMs)
            answer()
        }

    private fun elapsedMs(block: () -> Unit): Long {
        val started = System.nanoTime()
        block()
        return (System.nanoTime() - started) / 1_000_000L
    }

    @Test
    fun `a healthy first endpoint is the only request`() {
        val second = AtomicInteger()
        val search = HedgedSearch(executor, hedgeDelayMs = 2_000L, deadlineMs = 5_000L)

        val result = search.run(
            listOf(attempt("a") { listOf("song") }, attempt("b", calls = second) { listOf("other") })
        ) { it.isNotEmpty() }

        assertEquals("a", result.winner?.label)
        assertEquals(0, second.get())
    }

    @Test
    fun `a failed or empty answer starts the next endpoint at once`() {
        val search = HedgedSearch(executor, hedgeDelayMs = 10_000L, deadlineMs = 20_000L)
        lateinit var result: HedgedSearch.Result<List<String>>

        val elapsed = elapsedMs {
            result = search.run(
                listOf(
                    attempt("blocked") { emptyList() },
                    attempt("broken") { throw IOException("reset") },
                    attempt("working") { listOf("song") }
                )
            ) { it.isNotEmpty() }
        }

        assertEquals("working", result.winner?.label)
        assertEquals(listOf("blocked", "broken", "working"), result.outcomes.map { it.label })
        assertTrue(result.outcomes[1].error is IOException)
        assertTrue(elapsed < 5_000L, "elapsed=$elapsed")
    }

    @Test
    fun `a hanging endpoint costs only the hedge delay`() {
        val search = HedgedSearch(executor, hedgeDelayMs = 100L, deadlineMs = 10_000L)
        lateinit var result: HedgedSearch.Result<List<String>>

        val elapsed = elapsedMs {
            result = search.run(
                listOf(attempt("hanging", delayMs = 5_000L) { listOf("late") }, attempt("fast") { listOf("song") })
            ) { it.isNotEmpty() }
        }

        assertEquals("fast", result.winner?.label)
        assertEquals(listOf("hanging"), result.unanswered)
        assertTrue(elapsed < 2_000L, "elapsed=$elapsed")
    }

    @Test
    fun `the keyword gives up at the deadline`() {
        val search = HedgedSearch(executor, hedgeDelayMs = 50L, deadlineMs = 300L)
        lateinit var result: HedgedSearch.Result<List<String>>

        val elapsed = elapsedMs {
            result = search.run(
                listOf(attempt("a", delayMs = 5_000L) { listOf("x") }, attempt("b", delayMs = 5_000L) { listOf("y") })
            ) { it.isNotEmpty() }
        }

        assertNull(result.winner)
        assertTrue(result.timedOut)
        assertEquals(listOf("a", "b"), result.unanswered)
        assertTrue(elapsed < 2_000L, "elapsed=$elapsed")
    }

    @Test
    fun `no endpoint with songs ends once all have answered`() {
        val search = HedgedSearch(executor, hedgeDelayMs = 10_000L, deadlineMs = 20_000L)

        val result = search.run(listOf(attempt("a") { emptyList() }, attempt("b") { null })) { it.isNotEmpty() }

        assertNull(result.winner)
        assertEquals(false, result.timedOut)
        assertEquals(2, result.outcomes.size)
    }

    @Test
    fun `qq request code reads the risk control answer`() {
        assertEquals(2001, QqSearchResponseParser.requestCode(JSONObject("""{"code":0,"req":{"code":2001,"data":{}}}""")))
        assertEquals(0, QqSearchResponseParser.requestCode(JSONObject("""{"code":0,"req_0":{"code":0}}""")))
        assertEquals(0, QqSearchResponseParser.requestCode(JSONObject("""{"code":0,"data":{}}""")))
        assertNull(QqSearchResponseParser.requestCode(JSONObject("""{"data":{}}""")))
    }
}
