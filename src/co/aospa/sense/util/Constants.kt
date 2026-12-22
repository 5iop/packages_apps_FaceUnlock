package co.aospa.sense.util

object Constants {

    const val EXTRA_KEY_CHALLENGE_TOKEN = "hw_auth_token"
    const val EXTRA_KEY_LAUNCHED_CONFIRM = "launched_confirm_lock"

    /**
     * Hardware auth token of the enrollment that created the templates of this user. Stored as a
     * string, like every other value written by [PreferenceHelper].
     */
    const val SHARED_KEY_ENROLL_TOKEN = "token"

    /**
     * Every enrolled face template of one user, encoded by [FaceIdCodec]. Replaced the single
     * [SHARED_KEY_FACE_ID] record; the old key is kept in sync for older readers.
     */
    const val SHARED_KEY_FACE_IDS = "face_ids"

    /** Schema version of [SHARED_KEY_FACE_IDS]; records written by older builds do not have it. */
    const val SHARED_KEY_FACE_REGISTRY_VERSION = "face_ids_version"

    /**
     * Identifier of the template that has been saved by the vendor engine but not yet recorded in
     * [SHARED_KEY_FACE_IDS]. Written immediately before the record is committed so that an
     * interrupted enrollment can be reconciled instead of leaving an unregistered template behind.
     */
    const val SHARED_KEY_PENDING_FACE_ID = "pending_face_id"
    const val SHARED_KEY_NATIVE_WRITE_IN_PROGRESS = "native_write_in_progress"

    /**
     * The only template identifier a single-template build knew about. Still the value reported to
     * older readers, and the source of the one-time migration into [SHARED_KEY_FACE_IDS].
     */
    const val SHARED_KEY_FACE_ID = "name"

    const val SHARED_KEY_SDK_VERSION = "sdk_version"

    /** Mirrors [SHARED_KEY_FACE_IDS] for readers that only want to know whether a face exists. */
    const val SHARED_KEY_FACE_UNLOCK_AVAILABLE = "property_faceunlock_available"

    /** Schema version written by this build, see [SHARED_KEY_FACE_REGISTRY_VERSION]. */
    const val FACE_REGISTRY_VERSION = 1

    /** Used when the framework configuration does not contain a usable template limit. */
    const val DEFAULT_MAX_TEMPLATES_PER_USER = 20

    const val MSG_UNLOCK_DARKLIGHT = 30
    const val MSG_UNLOCK_FACE_BLUR = 28
    const val MSG_UNLOCK_FACE_MULTI = 27
    const val MSG_UNLOCK_FACE_NOT_COMPLETE = 29
    const val MSG_UNLOCK_FACE_NOT_FOUND = 5
    const val MSG_UNLOCK_FACE_OFFSET_LEFT = 8
    const val MSG_UNLOCK_FACE_OFFSET_RIGHT = 10
    const val MSG_UNLOCK_FACE_ROTATED_LEFT = 15
    const val MSG_UNLOCK_FACE_ROTATED_RIGHT = 17
    const val MSG_UNLOCK_FACE_SCALE_TOO_LARGE = 7
    const val MSG_UNLOCK_FACE_SCALE_TOO_SMALL = 6
    const val MSG_UNLOCK_FAILED = 3
    const val MSG_UNLOCK_HALF_SHADOW = 32
    const val MSG_UNLOCK_HIGHLIGHT = 31
    const val MSG_UNLOCK_KEEP = 19
}
