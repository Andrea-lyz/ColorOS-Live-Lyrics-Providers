package io.github.andrealtb.coloroslyrics.provider.universal.api

import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Asks several equivalent endpoints for one answer without waiting on the slow ones.
 *
 * Attempts start in order. The next one starts as soon as the latest answers without a usable
 * value, or once [hedgeDelayMs] passes with no answer, so a healthy first endpoint stays the only
 * request while a hanging one costs at most the hedge delay. The first usable answer wins; after
 * [deadlineMs] the search gives up and attempts still running are left to their own timeouts,
 * their answers ignored.
 */
internal class HedgedSearch(
    private val executor: Executor,
    private val hedgeDelayMs: Long,
    private val deadlineMs: Long
) {
    class Attempt<T>(val label: String, val call: () -> T?)

    class Outcome<T>(val label: String, val value: T?, val error: Throwable?, val elapsedMs: Long)

    class Result<T>(
        val winner: Outcome<T>?,
        /** Answers received before the search ended, in arrival order. */
        val outcomes: List<Outcome<T>>,
        /** Labels started but not answered when the search ended. */
        val unanswered: List<String>,
        val timedOut: Boolean
    )

    fun <T : Any> run(attempts: List<Attempt<T>>, usable: (T) -> Boolean): Result<T> {
        if (attempts.isEmpty()) return Result(null, emptyList(), emptyList(), false)
        val answers = LinkedBlockingQueue<Outcome<T>>()
        val started = mutableListOf<String>()
        val outcomes = mutableListOf<Outcome<T>>()
        val begin = nowMs()
        val deadline = begin + deadlineMs
        var nextStartAt = 0L

        fun startNext() {
            val attempt = attempts[started.size]
            started += attempt.label
            nextStartAt = nowMs() + hedgeDelayMs
            val startedAt = nowMs()
            executor.execute {
                val outcome = try {
                    Outcome(attempt.label, attempt.call(), null, nowMs() - startedAt)
                } catch (error: Throwable) {
                    Outcome<T>(attempt.label, null, error, nowMs() - startedAt)
                }
                answers.put(outcome)
            }
        }

        fun unanswered(): List<String> = started - outcomes.map { it.label }.toSet()

        startNext()
        while (outcomes.size < started.size || started.size < attempts.size) {
            val now = nowMs()
            if (now >= deadline) return Result(null, outcomes, unanswered(), timedOut = true)
            val canStart = started.size < attempts.size
            val waitUntil = if (canStart) minOf(nextStartAt, deadline) else deadline
            val outcome = answers.poll((waitUntil - now).coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            if (outcome == null) {
                if (canStart && nowMs() >= nextStartAt) startNext()
                continue
            }
            outcomes += outcome
            val value = outcome.value
            if (value != null && usable(value)) return Result(outcome, outcomes, unanswered(), timedOut = false)
            if (started.size < attempts.size) startNext()
        }
        return Result(null, outcomes, emptyList(), timedOut = false)
    }

    private fun nowMs(): Long = System.nanoTime() / 1_000_000L
}
