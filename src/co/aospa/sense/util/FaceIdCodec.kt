package co.aospa.sense.util

/**
 * Identifier mapping and on-disk encoding of the enrolled face templates of one user.
 *
 * The framework talks about templates with biometric identifiers, the vendor engine with feature
 * indexes. A biometric identifier is always the feature index plus [BIOMETRIC_ID_OFFSET], which is
 * what a single-template build already stored. The encoding is a comma separated list of
 * identifiers in ascending order; nothing else is accepted back, so a corrupted or hand-edited
 * value degrades to the identifiers it still contains instead of failing the whole record.
 */
object FaceIdCodec {

    /**
     * The framework reserves 0 for "no template", so the first vendor feature index (0) is stored
     * as biometric identifier 1. Do not change: existing records use it.
     */
    const val BIOMETRIC_ID_OFFSET = 1

    fun toNativeIndex(biometricId: Int): Int = biometricId - BIOMETRIC_ID_OFFSET

    fun toBiometricId(nativeIndex: Int): Int = nativeIndex + BIOMETRIC_ID_OFFSET

    /** Encodes [ids] ascending, without duplicates and without non-positive entries. */
    fun encode(ids: IntArray): String {
        val normalized = ids.filter { it > 0 }.distinct().sorted()
        return normalized.joinToString(SEPARATOR)
    }

    fun decode(value: String?): IntArray {
        if (value.isNullOrEmpty()) {
            return IntArray(0)
        }
        val ids = value.split(SEPARATOR)
            .mapNotNull { it.trim().toIntOrNull() }
            .filter { it > 0 }
            .distinct()
            .sorted()
        return ids.toIntArray()
    }

    private const val SEPARATOR = ","
}
