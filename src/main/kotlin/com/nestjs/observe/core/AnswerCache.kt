package com.nestjs.observe.core

import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException

private const val MINUTE = 60_000L
private const val FRESH_MS = 5 * MINUTE

/** An answer this old is not shown while a newer one cannot be had. */
private const val USABLE_MS = 60 * MINUTE
private const val MAX_ENTRIES = 200
private const val FIRST_PAUSE_MS = MINUTE
private const val LONGEST_PAUSE_MS = 15 * MINUTE

/**
 * Answers by the request they answered, and the one place that decides
 * whether to ask. Nothing here runs on a timer: an answer is asked for when
 * someone looks at code it is about, and not again for five minutes. After a
 * failure every request waits, longer each time, so an IDE left open on a
 * train does not knock once per file.
 */
class AnswerCache(private val now: () -> Long = System::currentTimeMillis) {
    private class Entry(val value: Any, val at: Long)

    private val entries = LinkedHashMap<Any, Entry>()
    private val inFlight = HashMap<Any, CompletableFuture<Any>>()
    private var pausedUntil = 0L
    private var pauseMs = 0L

    /** Bumped by `clear`, so an answer to a question from before is dropped. */
    private var generation = 0

    /** The newest usable answer, however it stands with freshness. */
    @Suppress("UNCHECKED_CAST")
    @Synchronized
    fun <T : Any> peek(key: Any): T? =
        entries[key]?.takeIf { now() - it.at < USABLE_MS }?.value as T?

    /** Whether looking again now would ask the server. */
    @Synchronized
    fun isDue(key: Any): Boolean =
        key !in inFlight && now() >= pausedUntil && entries[key].let { it == null || now() - it.at >= FRESH_MS }

    /**
     * A fresh answer, or null when it is not the time to ask for one. Blocks
     * while `ask` runs, also for a second caller with the same key.
     */
    @Suppress("UNCHECKED_CAST")
    fun <T : Any> get(key: Any, ask: () -> T): T? {
        val mine = CompletableFuture<Any>()
        var running: CompletableFuture<Any>? = null
        var startedIn = 0
        synchronized(this) {
            running = inFlight[key]
            if (running == null) {
                if (!isDue(key)) {
                    return peek(key)
                }
                inFlight[key] = mine
                startedIn = generation
            }
        }
        running?.let {
            try {
                return it.get() as T
            } catch (error: ExecutionException) {
                throw error.cause ?: error
            }
        }
        try {
            val value = ask()
            synchronized(this) {
                if (startedIn == generation) {
                    pauseMs = 0
                    store(key, value)
                }
            }
            mine.complete(value)
            return value
        } catch (error: Throwable) {
            synchronized(this) {
                // Giving up on a question is not the server failing to answer it.
                if (startedIn == generation && error is ApiFailure) {
                    pause(error)
                }
            }
            mine.completeExceptionally(error)
            throw error
        } finally {
            synchronized(this) { inFlight.remove(key, mine) }
        }
    }

    /** Forgets everything, the pause included: a new sign-in, or a refresh asked for. */
    @Synchronized
    fun clear() {
        generation += 1
        entries.clear()
        inFlight.clear()
        pausedUntil = 0
        pauseMs = 0
    }

    private fun store(key: Any, value: Any) {
        entries.remove(key)
        entries[key] = Entry(value, now())
        if (entries.size > MAX_ENTRIES) {
            entries.remove(entries.keys.first())
        }
    }

    private fun pause(failure: ApiFailure) {
        // A refusal will not change by asking again; being offline may, soon.
        pauseMs = when {
            failure.kind != FailureKind.UNREACHABLE -> LONGEST_PAUSE_MS
            pauseMs == 0L -> FIRST_PAUSE_MS
            else -> minOf(LONGEST_PAUSE_MS, pauseMs * 2)
        }
        pausedUntil = now() + pauseMs
    }
}
