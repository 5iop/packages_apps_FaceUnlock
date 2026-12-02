package co.aospa.sense.util

import android.content.Context
import android.util.Log

/**
 * The face templates enrolled for one Android user.
 *
 * Every enrollment appends one entry, so a user may have several templates and any of them can
 * authenticate. The record is kept in the same per-user shared preferences as the vendor engine
 * state, and is the only place the list exists: [co.aospa.sense.SenseService] reads it to answer
 * enumerate, feature count and removal requests, and to decide which identifier to report for an
 * authenticated face.
 *
 * Templates are identified by the vendor feature index plus [FaceIdCodec.BIOMETRIC_ID_OFFSET]. A
 * record written by a single-template build (only [Constants.SHARED_KEY_FACE_ID]) is migrated the
 * first time it is loaded, keeping the face the user already enrolled.
 */
class FaceTemplateRegistry(context: Context) {

    private val mPreferenceHelper = PreferenceHelper(context)

    /** Enrolled templates, ascending. Reads only what is on disk, see [load] for the migration. */
    fun ids(): IntArray =
        FaceIdCodec.decode(mPreferenceHelper.getStringValueByKey(Constants.SHARED_KEY_FACE_IDS))

    fun count(): Int = ids().size

    fun isEmpty(): Boolean = count() == 0

    fun contains(biometricId: Int): Boolean = ids().contains(biometricId)

    /** Identifier reported for a successful authentication; 0 when nothing is enrolled. */
    fun representativeId(): Int = ids().firstOrNull() ?: 0

    /** Template that has been saved by the engine but not recorded yet, 0 when there is none. */
    fun pendingId(): Int = mPreferenceHelper.getIntValueByKey(Constants.SHARED_KEY_PENDING_FACE_ID)

    /**
     * Loads the record, migrating the one-time single-template form exactly once. Returns the
     * enrolled templates so callers do not have to read them again.
     */
    fun load(): IntArray {
        val stored = ids()
        val version = mPreferenceHelper.getIntValueByKey(
            Constants.SHARED_KEY_FACE_REGISTRY_VERSION, 0
        )
        if (version >= Constants.FACE_REGISTRY_VERSION) {
            return stored
        }

        val legacyId = mPreferenceHelper.getIntValueByKey(Constants.SHARED_KEY_FACE_ID)
        val migrated = when {
            stored.isNotEmpty() -> stored
            legacyId > 0 -> intArrayOf(legacyId)
            else -> IntArray(0)
        }
        mPreferenceHelper.commit {
            putInt(Constants.SHARED_KEY_FACE_REGISTRY_VERSION, Constants.FACE_REGISTRY_VERSION)
            putString(Constants.SHARED_KEY_FACE_IDS, FaceIdCodec.encode(migrated))
        }
        if (migrated.isNotEmpty()) {
            Log.i(TAG, "Migrated the single template record to ${FaceIdCodec.encode(migrated)}")
        }
        return migrated
    }

    /**
     * Marks [biometricId] as saved by the engine but not recorded yet. Callers clear it again with
     * [clearPending] or by committing the enrollment, so a template that never reached the record
     * can be dropped on the next start instead of authenticating while it is unknown.
     */
    fun markPending(biometricId: Int): Boolean =
        mPreferenceHelper.commit {
            putInt(Constants.SHARED_KEY_PENDING_FACE_ID, biometricId)
        }

    fun clearPending(): Boolean =
        mPreferenceHelper.commit { remove(Constants.SHARED_KEY_PENDING_FACE_ID) }

    /**
     * Appends [biometricId] together with the enrollment [token] in one commit, so the record can
     * never contain a template without the token that proves how it was created. The legacy single
     * identifier and the availability mirror are written in the same commit.
     */
    fun commitEnrollment(biometricId: Int, token: ByteArray?): Boolean {
        val enrolled = ids()
        if (!enrolled.contains(biometricId)) {
            val updated = FaceIdCodec.encode(enrolled + biometricId)
            return mPreferenceHelper.commit {
                putString(Constants.SHARED_KEY_FACE_IDS, updated)
                putInt(Constants.SHARED_KEY_FACE_REGISTRY_VERSION, Constants.FACE_REGISTRY_VERSION)
                if (token != null) {
                    putString(Constants.SHARED_KEY_ENROLL_TOKEN, String(token))
                }
                putInt(Constants.SHARED_KEY_FACE_ID, FaceIdCodec.decode(updated).first())
                putInt(Constants.SHARED_KEY_FACE_UNLOCK_AVAILABLE, 1)
                remove(Constants.SHARED_KEY_PENDING_FACE_ID)
            }
        }

        Log.e(TAG, "Template $biometricId is already recorded")
        return false
    }

    /**
     * Replaces the record with [remainingIds] after the vendor templates have been deleted. The
     * token and the availability mirror are cleared once the last template is gone.
     */
    fun commitRemoval(remainingIds: IntArray): Boolean {
        val hasToken = mPreferenceHelper.getByteArrayValueByKey(Constants.SHARED_KEY_ENROLL_TOKEN) != null
        val enrolled = remainingIds.isNotEmpty() && hasToken
        return mPreferenceHelper.commit {
            putString(Constants.SHARED_KEY_FACE_IDS, FaceIdCodec.encode(remainingIds))
            putInt(Constants.SHARED_KEY_FACE_REGISTRY_VERSION, Constants.FACE_REGISTRY_VERSION)
            if (remainingIds.isNotEmpty()) {
                putInt(Constants.SHARED_KEY_FACE_ID, remainingIds.first())
            } else {
                remove(Constants.SHARED_KEY_FACE_ID)
                remove(Constants.SHARED_KEY_ENROLL_TOKEN)
            }
            putInt(Constants.SHARED_KEY_FACE_UNLOCK_AVAILABLE, if (enrolled) 1 else 0)
            remove(Constants.SHARED_KEY_PENDING_FACE_ID)
        }
    }

    private companion object {
        const val TAG = "Sense:FaceTemplates"
    }
}
