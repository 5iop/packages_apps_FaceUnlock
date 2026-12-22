package co.aospa.sense.util

import android.content.Context
import co.aospa.sense.vendor.impl.MegviiFaceUnlockImpl
import java.io.File

/** Adapter for the existing SDK; never reads or copies biometric file contents. */
class NativeTemplateStore(context: Context) {
    private val directory = context.getDir("faceunlock_data", Context.MODE_PRIVATE)

    fun deleteAndVerify(ids: IntArray, all: Boolean): NativeRemovalVerifier.Result {
        val sdk = MegviiFaceUnlockImpl.getInstance()
        val engine = object : NativeRemovalVerifier.Engine {
            override fun prepare() = sdk.prepare()
            override fun delete(index: Int) = sdk.deleteFeature(index)
            override fun count() = sdk.getFeatureCount()
            override fun reset() = sdk.reset()
        }
        val storage = object : NativeRemovalVerifier.RestoreStorage {
            override fun exists(index: Int) = File(directory, "restore_$index").exists()
            override fun indices(): Set<Int>? {
                val files = directory.listFiles() ?: return null
                val indices = mutableSetOf<Int>()
                for (file in files) {
                    if (!file.name.startsWith("restore_")) continue
                    val suffix = file.name.removePrefix("restore_")
                    val index = suffix.toIntOrNull() ?: return null
                    if (index < 0 || index.toString() != suffix) return null
                    indices.add(index)
                }
                return indices
            }
        }
        return NativeRemovalVerifier(engine, storage).remove(ids, all)
    }
}
