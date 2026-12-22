package co.aospa.sense.util

/** Pure decision layer. The count is the SDK native count, NOT Vendor.getFeatureCount(). */
class NativeRemovalVerifier(private val engine: Engine, private val storage: RestoreStorage) {
    interface Engine {
        fun prepare(): Int
        fun delete(index: Int): Int
        fun count(): Int
        fun reset(): Int
    }
    interface RestoreStorage {
        /** null means unreadable or malformed, not empty. */
        fun indices(): Set<Int>?
        fun exists(index: Int): Boolean
    }
    enum class Result {
        COMPLETE, PREPARE_FAILED, DELETE_FAILED, RESTORE_REMAINS,
        ENGINE_NOT_EMPTY, STORAGE_INVALID, RESET_FAILED, SDK_EXCEPTION
    }

    fun remove(ids: IntArray, all: Boolean): Result {
        var result = Result.SDK_EXCEPTION
        var prepared = false
        try {
            if (engine.prepare() != 0) return Result.PREPARE_FAILED
            prepared = true
            result = removePrepared(ids, all)
        } catch (_: Exception) {
            result = Result.SDK_EXCEPTION
        } finally {
            if (prepared) {
                try {
                    if (engine.reset() != 0) result = Result.RESET_FAILED
                } catch (_: Exception) {
                    result = Result.RESET_FAILED
                }
            }
        }
        return result
    }

    private fun removePrepared(ids: IntArray, all: Boolean): Result {
        val targets = ids.map { FaceIdCodec.toNativeIndex(it) }.toMutableSet()
        if (all) targets.addAll(storage.indices() ?: return Result.STORAGE_INVALID)
        for (index in targets) {
            if (index < 0) return Result.STORAGE_INVALID
            // Do not clear remaining IDs or claim partial success after any SDK failure.
            if (engine.delete(index) != 0) return Result.DELETE_FAILED
            if (storage.exists(index)) return Result.RESTORE_REMAINS
        }
        if (all) {
            if (engine.count() != 0) return Result.ENGINE_NOT_EMPTY
            val remaining = storage.indices() ?: return Result.STORAGE_INVALID
            if (remaining.isNotEmpty()) return Result.RESTORE_REMAINS
        }
        return Result.COMPLETE
    }
}
