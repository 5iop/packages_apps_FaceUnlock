#!/usr/bin/env python3
"""JVM queue concurrency test with executor-backed Handler; not Android camera acceptance."""
import pathlib, subprocess, tempfile, os, sys
project = pathlib.Path(__file__).resolve().parents[2]
rom = pathlib.Path(sys.argv[1]).resolve()
java = rom / 'prebuilts/jdk/jdk21/linux-x86'
with tempfile.TemporaryDirectory(prefix='sense-queue-') as tmp:
    temp = pathlib.Path(tmp)
    (temp / 'Android.kt').write_text('''package android.os
import java.util.concurrent.Executors
class Looper {
    companion object {
        val local = ThreadLocal<Looper>()
        fun myLooper(): Looper? = local.get()
    }
}
class Handler {
    val looper = Looper()
    private val executor = Executors.newSingleThreadExecutor()
    fun post(runnable: Runnable): Boolean {
        executor.submit { Looper.local.set(looper); runnable.run() }
        return true
    }
    fun close() { executor.shutdownNow() }
}
''')
    jar = temp / 'queue.jar'
    subprocess.run([str(rom / 'external/kotlinc/bin/kotlinc'), str(temp / 'Android.kt'),
                    str(project / 'src/co/aospa/sense/util/ServiceQueue.kt'),
                    str(project / 'tests/host/QueueTest.kt'), '-include-runtime', '-d', str(jar)],
                   env=dict(os.environ, JAVA_HOME=str(java)), check=True)
    subprocess.run([str(java / 'bin/java'), '-jar', str(jar)], check=True, timeout=30)
