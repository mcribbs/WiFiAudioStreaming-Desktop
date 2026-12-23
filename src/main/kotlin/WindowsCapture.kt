// SPDX-License-Identifier: EUPL-1.2-or-later
import kotlinx.coroutines.delay
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal class CaptureFailed(message: String) : IllegalStateException(message)

/** JNI owns one process-wide WASAPI session. Open, poll and release it on
 * one COM thread. Only the server coroutine waits between attempts. */
internal class WindowsCapture(
    private val open: () -> Boolean,
    private val read: () -> Int,
    private val close: () -> Unit,
    private val error: () -> String,
    private val now: () -> Long = System::nanoTime,
    private val pause: suspend (Long) -> Unit = { delay(it) }
) {
    private companion object {
        val inUse = AtomicBoolean()
        val backoff = longArrayOf(300, 500, 1000, 2000, 4000, 4000, 4000, 4000)
    }

    private val owner = Executors.newSingleThreadExecutor { task ->
        Thread(task, "WFAS-WASAPI").apply { isDaemon = true }
    }
    private var active = false
    private var opened = false
    private var attempts = 0
    private var openedAt = 0L
    private var awaitingFrames = false
    var failure = ""
        private set

    // The caller already runs on Dispatchers.IO. join also ensures an
    // interrupted caller cannot leave a native operation running unobserved.
    private fun <T> onOwner(action: () -> T): T =
        CompletableFuture.supplyAsync(action, owner).join()

    @Synchronized fun start(): Boolean {
        if (!inUse.compareAndSet(false, true)) {
            failure = "Loopback capture already in use"
            owner.shutdown()
            return false
        }
        active = true
        try {
            return tryOpen()
        } finally {
            if (!opened) stop()
        }
    }

    private fun tryOpen(): Boolean {
        opened = onOwner(open)
        if (opened) {
            openedAt = now()
            awaitingFrames = true
        } else failure = error().ifBlank { "Loopback open failed" }
        return opened
    }

    private fun log(message: String) {
        System.err.println("[WASAPI] ${java.time.Instant.now()} $message")
    }

    private fun release() {
        if (opened) {
            opened = false
            onOwner(close)
        }
    }

    @Synchronized fun stop() {
        if (!active) return
        active = false
        try {
            release()
        } finally {
            owner.shutdown()
            inUse.set(false)
        }
    }

    /** Single reader. Zero includes ordinary idle and silent output.
     * A successful open alone must not reset a flapping session's budget. */
    suspend fun next(): Int? {
        while (true) {
            val wait = synchronized(this) {
                if (!active) return null
                if (opened) {
                    val count = try {
                        onOwner(read)
                    } catch (e: java.util.concurrent.CompletionException) {
                        val cause = e.cause
                        if (cause is kotlin.coroutines.cancellation.CancellationException) throw cause
                        if (cause !is Exception) throw e
                        failure = cause.toString()
                        null
                    }
                    if (count != null && count >= 0) {
                        if (count > 0 && awaitingFrames) {
                            awaitingFrames = false
                            log("first samples delivered: $count")
                        }
                        if (now() - openedAt >= 5_000_000_000L) attempts = 0
                        return count
                    }
                    if (count != null) failure = error().ifBlank { "Loopback read failed" }
                    release()
                }
                if (attempts == backoff.size) {
                    stop()
                    throw CaptureFailed("WASAPI recovery exhausted after $attempts attempts: $failure")
                }
                val ms = backoff[attempts++]
                log("$failure; reopen $attempts/${backoff.size} in ${ms}ms")
                ms
            }
            pause(wait)
            synchronized(this) {
                if (!active) return null
                if (tryOpen()) log("reopened on attempt $attempts")
            }
        }
    }
}
