package co.aospa.sense.util

import android.content.Context

private fun checkRejected(value: String?) {
    check(FaceIdCodec.decodeChecked(value) == null) { "Accepted invalid encoding" }
}

fun main() {
    removalTests()
    check(FaceIdCodec.decodeChecked("")!!.isEmpty())
    check(FaceIdCodec.decode("1,3,2147483647").contentEquals(intArrayOf(1, 3, Int.MAX_VALUE)))
    listOf(null, "0", "-1", "1,1", "2,1", "01", "+1", " 1", "1,", "1,x", "2147483648")
        .forEach(::checkRejected)
    check(FaceIdCodec.encode(intArrayOf(3, 1)) == "1,3")
    check(runCatching { FaceIdCodec.encode(intArrayOf(1, 1)) }.isFailure)
    check(runCatching { FaceIdCodec.toNativeIndex(0) }.isFailure)
    check(runCatching { FaceIdCodec.toBiometricId(Int.MAX_VALUE) }.isFailure)
    check(FaceIdCodec.toBiometricId(0) == 1)
    check(FaceIdCodec.toNativeIndex(1) == 0)

    fun fresh(): FaceTemplateRegistry {
        PreferenceHelper.values.clear()
        PreferenceHelper.failCommit = false
        return FaceTemplateRegistry(Context())
    }
    var registry = fresh()
    check(!registry.isConsistent())
    check(registry.load().isEmpty())
    check(registry.isConsistent())
    check(registry.commitEnrollment(3, null))
    check(registry.commitEnrollment(1, null))
    check(registry.representativeId() == 1)
    check(!registry.commitEnrollment(1, null))
    check(!registry.commitEnrollment(0, null))
    check(registry.count() == 2)

    PreferenceHelper.values[Constants.SHARED_KEY_FACE_IDS] = "1,bad,3"
    check(!registry.isConsistent())
    check(registry.ids().isEmpty())
    check(!registry.commitEnrollment(4, null))

    registry = fresh()
    PreferenceHelper.values[Constants.SHARED_KEY_FACE_REGISTRY_VERSION] = 99
    PreferenceHelper.values[Constants.SHARED_KEY_FACE_IDS] = "1"
    check(registry.load().isEmpty())
    check(!registry.isConsistent())
    check(PreferenceHelper.values[Constants.SHARED_KEY_FACE_REGISTRY_VERSION] == 99)

    registry = fresh()
    PreferenceHelper.values[Constants.SHARED_KEY_FACE_IDS] = "1"
    check(registry.load().isEmpty())
    check(!registry.isConsistent())

    registry = fresh()
    PreferenceHelper.values[Constants.SHARED_KEY_FACE_ID] = 2
    check(registry.load().contentEquals(intArrayOf(2)))
    check(registry.isConsistent())

    registry = fresh()
    PreferenceHelper.values[Constants.SHARED_KEY_FACE_ID] = 2
    PreferenceHelper.failCommit = true
    check(registry.load().isEmpty())
    check(!registry.isConsistent())
    registry = fresh()
    registry.load()
    PreferenceHelper.failCommit = true
    check(!registry.commitEnrollment(1, null))
    check(!registry.isConsistent())
    PreferenceHelper.failCommit = false
    check(!registry.commitEnrollment(2, null))
    registry = fresh()
    registry.load()
    check(registry.commitEnrollment(1, null))
    check(registry.beginNativeWrite())
    check(!registry.isConsistent())
    // A new process must retain the fence; existing IDs remain available for cleanup.
    registry = FaceTemplateRegistry(Context())
    check(registry.load().contentEquals(intArrayOf(1)))
    check(!registry.isConsistent())
    check(!registry.beginNativeWrite())
    check(registry.finishNativeWriteWithoutSave())
    check(registry.isConsistent())
    check(registry.beginNativeWrite())
    check(registry.markPending(2))
    check(registry.commitEnrollment(2, null))
    check(registry.isConsistent())
    check(registry.count() == 2)
    check(registry.beginRemoval())
    check(!registry.isConsistent())
    registry = FaceTemplateRegistry(Context())
    check(!registry.isConsistent())
    check(registry.commitRemoval(intArrayOf()))
    check(registry.isConsistent())
    check(registry.isEmpty())

    registry = fresh()
    registry.load()
    PreferenceHelper.failCommit = true
    check(!registry.beginNativeWrite())
    check(!registry.isConsistent())
    println("PASS: codec, registry, durable native-write/removal fence and restart tests")
}
