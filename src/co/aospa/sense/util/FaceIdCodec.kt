package co.aospa.sense.util

/**
 * Identifier mapping and on-disk encoding of the enrolled face templates of one user.
 *
 * The framework talks about templates with biometric identifiers, the vendor engine with feature
 * indexes. A biometric identifier is always the feature index plus [BIOMETRIC_ID_OFFSET], which is
 * what a single-template build already stored. The encoding is a comma separated list of
 * identifiers in ascending order. Malformed, duplicate, non-positive or non-canonical identifiers
 * reject the whole record; accepting a subset would conceal a disagreement with the native engine.
 */
object FaceIdCodec {

    /**
     * The framework reserves 0 for "no template", so the first vendor feature index (0) is stored
     * as biometric identifier 1. Do not change: existing records use it.
     */
    const val BIOMETRIC_ID_OFFSET = 1

    fun toNativeIndex(biometricId: Int): Int {
        require(biometricId > 0) { "Invalid biometric identifier" }
        return biometricId - BIOMETRIC_ID_OFFSET
    }

    fun toBiometricId(nativeIndex: Int): Int {
        require(nativeIndex >= 0 && nativeIndex < Int.MAX_VALUE) { "Invalid native index" }
        return nativeIndex + BIOMETRIC_ID_OFFSET
    }

    /** Encodes valid unique identifiers ascending; never silently drops invalid entries. */
    fun encode(ids: IntArray): String {
        require(ids.all { it > 0 } && ids.distinct().size == ids.size) {
            "Invalid template identifiers"
        }
        return ids.sorted().joinToString(SEPARATOR)
    }

    fun decode(value: String?): IntArray = decodeChecked(value)
        ?: throw IllegalArgumentException("Invalid template registry encoding")

    /** Null means corrupt or missing; an explicitly stored empty string means an empty registry. */
    fun decodeChecked(value: String?): IntArray? {
        if (value == null) return null
        if (value.isEmpty()) return IntArray(0)
        val ids = ArrayList<Int>()
        for (part in value.split(SEPARATOR)) {
            val id = part.toIntOrNull() ?: return null
            if (id <= 0 || part != id.toString() || (ids.lastOrNull() ?: 0) >= id) return null
            ids.add(id)
        }
        return ids.toIntArray()
    }

    private const val SEPARATOR = ","
}
