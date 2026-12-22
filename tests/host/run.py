#!/usr/bin/env python3
"""Small isolated JVM regression; does not start Soong or use ROM out/.

Android/PreferenceHelper fakes test registry decisions, not Android disk atomicity or native I/O.
Usage: python3 tests/host/run.py /path/to/lineage-23.2
"""
import pathlib
import subprocess
import sys
import tempfile

project = pathlib.Path(__file__).resolve().parents[2]
rom = pathlib.Path(sys.argv[1]).resolve()
kotlinc = rom / 'external/kotlinc/bin/kotlinc'
java_home = rom / 'prebuilts/jdk/jdk21/linux-x86'
import os
env = dict(os.environ, JAVA_HOME=str(java_home))
with tempfile.TemporaryDirectory(prefix='sense-registry-test-') as directory:
    temp = pathlib.Path(directory)
    (temp / 'Context.kt').write_text('''package android.content
open class Context
interface SharedPreferences {
    interface Editor {
        fun putInt(key: String, value: Int)
        fun putString(key: String, value: String)
        fun remove(key: String)
    }
}
''')
    (temp / 'Log.kt').write_text('package android.util\nobject Log { fun e(tag: String, message: String): Int = 0 }\n')
    (temp / 'PreferenceHelper.kt').write_text('''package co.aospa.sense.util
import android.content.Context
import android.content.SharedPreferences
class PreferenceHelper(context: Context) {
    companion object {
        val values = mutableMapOf<String, Any>()
        var failCommit = false
    }
    fun getStringValueByKey(key: String): String? = values[key] as String?
    fun getIntValueByKey(key: String, fallback: Int = -1): Int = values[key] as Int? ?: fallback
    fun getByteArrayValueByKey(key: String): ByteArray? = (values[key] as String?)?.toByteArray()
    class Editor : SharedPreferences.Editor {
        private val next = values.toMutableMap()
        override fun putInt(key: String, value: Int) { next[key] = value }
        override fun putString(key: String, value: String) { next[key] = value }
        override fun remove(key: String) { next.remove(key) }
        fun commit(): Boolean {
            // SharedPreferences can publish the memory update even when disk commit fails.
            values.clear(); values.putAll(next)
            return !failCommit
        }
    }
    fun commit(block: SharedPreferences.Editor.() -> Unit): Boolean = Editor().apply(block).commit()
}
''')
    sources = [project / 'src/co/aospa/sense/util' / name for name in
               ('Constants.kt', 'FaceIdCodec.kt', 'FaceTemplateRegistry.kt', 'NativeRemovalVerifier.kt')]
    sources += list(temp.glob('*.kt')) + [project / 'tests/host/RegistryTest.kt', project / 'tests/host/RemovalTest.kt']
    subprocess.run([str(kotlinc), *map(str, sources), '-include-runtime', '-d', str(temp / 'test.jar')],
                   env=env, check=True)
    subprocess.run([str(java_home / 'bin/java'), '-jar', str(temp / 'test.jar')], check=True)
