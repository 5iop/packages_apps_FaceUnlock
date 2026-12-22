package co.aospa.sense.util

import android.os.Handler
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

fun main() {
    val handler = Handler()
    val queue = ServiceQueue(handler)
    val workers = Executors.newFixedThreadPool(8)
    val finished = CountDownLatch(200)
    var count = 0
    val threads = mutableSetOf<Long>()
    repeat(200) {
        workers.submit {
            queue.call {
                threads.add(Thread.currentThread().id)
                val before = count
                Thread.yield()
                count = before + 1
                // Queue-local calls must execute inline, not wait for themselves.
                check(queue.call { 7 } == 7)
            }
            finished.countDown()
        }
    }
    check(finished.await(15, TimeUnit.SECONDS))
    check(queue.call { count } == 200)
    check(queue.call { threads.size } == 1)
    val events = mutableListOf<Int>()
    queue.post { events.add(1) }
    queue.call { check(events == listOf(1)); events.add(2) }
    check(queue.call { events.toList() } == listOf(1, 2))
    check(runCatching { queue.call<Int> { error("injected") } }.isFailure)
    check(queue.call { 42 } == 42)
    workers.shutdownNow()
    handler.close()
    println("PASS: queue parallel callers, single owner, FIFO, reentrancy and exception survival")
}
