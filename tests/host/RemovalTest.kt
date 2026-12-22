package co.aospa.sense.util

fun removalTests() {
    class Fake : NativeRemovalVerifier.Engine, NativeRemovalVerifier.RestoreStorage {
        var prepareCode = 0
        var deleteCode = 0
        var resetCode = 0
        var countValue = 0
        var unreadable = false
        var leaveFile = false
        var throwDelete = false
        var resets = 0
        val files = mutableSetOf(0, 1)
        val deleted = mutableListOf<Int>()
        override fun prepare() = prepareCode
        override fun delete(index: Int): Int {
            if (throwDelete) error("fake SDK failure")
            deleted.add(index)
            if (deleteCode == 0 && !leaveFile) files.remove(index)
            return deleteCode
        }
        override fun count() = countValue
        override fun reset(): Int { resets++; return resetCode }
        override fun indices(): Set<Int>? = if (unreadable) null else files.toSet()
        override fun exists(index: Int) = files.contains(index)
        fun run(all: Boolean = true) = NativeRemovalVerifier(this, this).remove(intArrayOf(1, 2), all)
    }
    check(Fake().run() == NativeRemovalVerifier.Result.COMPLETE)
    var f = Fake(); f.prepareCode = -1
    check(f.run() == NativeRemovalVerifier.Result.PREPARE_FAILED && f.resets == 0)
    f = Fake(); f.deleteCode = -1
    check(f.run() == NativeRemovalVerifier.Result.DELETE_FAILED && f.deleted.size == 1 && f.resets == 1)
    f = Fake(); f.leaveFile = true
    check(f.run() == NativeRemovalVerifier.Result.RESTORE_REMAINS)
    f = Fake(); f.countValue = 1
    check(f.run() == NativeRemovalVerifier.Result.ENGINE_NOT_EMPTY)
    f = Fake(); f.countValue = -1
    check(f.run() == NativeRemovalVerifier.Result.ENGINE_NOT_EMPTY)
    f = Fake(); f.unreadable = true
    check(f.run() == NativeRemovalVerifier.Result.STORAGE_INVALID)
    f = Fake(); f.throwDelete = true
    check(f.run() == NativeRemovalVerifier.Result.SDK_EXCEPTION && f.resets == 1)
    f = Fake(); f.resetCode = -1
    check(f.run() == NativeRemovalVerifier.Result.RESET_FAILED)
    f = Fake(); f.files.clear()
    check(NativeRemovalVerifier(f, f).remove(intArrayOf(), true) == NativeRemovalVerifier.Result.COMPLETE)
    f = Fake()
    check(NativeRemovalVerifier(f, f).remove(intArrayOf(1), false) == NativeRemovalVerifier.Result.COMPLETE)
    check(f.files == setOf(1))
    println("PASS: native deletion return codes, partial failure, residue, count, reset and exceptions")
}
