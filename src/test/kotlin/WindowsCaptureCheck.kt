// SPDX-License-Identifier: EUPL-1.2-or-later
import kotlinx.coroutines.runBlocking

/** Run as WindowsCaptureCheck. No endpoint, network or real delays required. */
object WindowsCaptureCheck {
    @JvmStatic fun main(args: Array<String>) = runBlocking {
        var time = 0L
        var opens = 0
        var closes = 0
        var reads = 0
        val threads = mutableSetOf<Thread>()
        val waits = mutableListOf<Long>()
        val capture = WindowsCapture(
            open = { threads += Thread.currentThread(); ++opens != 2 },
            close = { threads += Thread.currentThread(); closes++ },
            read = {
                threads += Thread.currentThread()
                when (++reads) {
                    1, 2 -> 0
                    4 -> -1
                    7 -> throw IllegalStateException("reader failure")
                    else -> 512
                }
            },
            error = { if (opens == 2) "no device" else "AUDCLNT_E_DEVICE_INVALIDATED" },
            now = { time }, pause = { waits += it }
        )
        check(capture.start())
        try {
            repeat(2) { check(capture.next() == 0) }
            check(capture.next() == 512 && opens == 1)
            check(capture.next() == 512 && opens == 3 && closes == 1)
            time += 6_000_000_000L
            check(capture.next() == 512)
            check(capture.next() == 512 && opens == 4)
            check(waits == listOf(300L, 500L, 300L))
        } finally {
            capture.stop()
        }
        check(threads.size == 1 && closes == 3)
        check(capture.next() == null)

        var attempts = 0
        lateinit var stopping: WindowsCapture
        stopping = WindowsCapture({ attempts++; true }, { -1 }, {}, { "resume" },
            pause = { stopping.stop() })
        check(stopping.start())
        check(stopping.next() == null && attempts == 1)

        for (flapping in listOf(false, true)) {
            attempts = 0
            closes = 0
            val broken = WindowsCapture({ ++attempts == 1 || flapping }, { -1 },
                { closes++ }, { "device lost" }, now = { 0L }, pause = {})
            check(broken.start())
            check(runCatching { broken.next() }.exceptionOrNull() is CaptureFailed)
            check(attempts == 9 && closes == if (flapping) 9 else 1)
            broken.stop()
        }
        val unavailable = WindowsCapture({ false }, { 0 }, { error("double release") }, { "no device" })
        check(!unavailable.start() && unavailable.failure == "no device")
        println("WindowsCaptureCheck passed")
    }
}
