package co.aospa.sense.util

import android.os.Handler
import android.os.Looper
import java.util.concurrent.Callable
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** One owner for service state and all SDK calls. Never executes a timed-out queued call later. */
class ServiceQueue(private val handler: Handler) {
    fun <T> call(block: () -> T): T {
        if (Looper.myLooper() == handler.looper) return block()
        val task = FutureTask(Callable { block() })
        check(handler.post(task)) { "Service queue stopped" }
        try {
            return task.get(10, TimeUnit.SECONDS)
        } catch (e: TimeoutException) {
            // Do not interrupt native I/O already in progress. A queued task is cancelled; a
            // running task retains ownership until completion. Caller never retries implicitly.
            task.cancel(false)
            throw IllegalStateException("Service queue deadline exceeded", e)
        }
    }

    fun post(block: () -> Unit) {
        check(handler.post { block() }) { "Service queue stopped" }
    }
}
