package co.aospa.sense

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Camera
import android.hardware.biometrics.BiometricFaceConstants
import android.hardware.camera2.CameraManager
import android.os.*
import android.util.Log
import android.util.SparseArray
import androidx.core.content.ContextCompat

import co.aospa.sense.controller.FaceAuthenticationController
import co.aospa.sense.controller.FaceEnrollController
import co.aospa.sense.camera.CameraUtil
import co.aospa.sense.util.Constants
import co.aospa.sense.util.FaceIdCodec
import co.aospa.sense.util.ServiceQueue
import co.aospa.sense.util.NativeRemovalVerifier
import co.aospa.sense.util.NativeTemplateStore
import co.aospa.sense.util.FaceTemplateRegistry
import co.aospa.sense.util.PreferenceHelper
import co.aospa.sense.util.SenseUserContext
import co.aospa.sense.util.Util
import co.aospa.sense.vendor.Vendor
import co.aospa.sense.vendor.VendorImpl

import java.util.*

import vendor.aospa.biometrics.face.ISenseService
import vendor.aospa.biometrics.face.ISenseServiceReceiver

class SenseService : Service() {

    private lateinit var mIdleTimeoutIntent: PendingIntent
    private lateinit var mLockoutTimeoutIntent: PendingIntent
    private var mAlarmManager: AlarmManager? = null
    private var mCameraAuthController: FaceAuthenticationController? = null
    private var mCameraEnrollController: FaceEnrollController? = null
    private var mEnrollCallback: FaceEnrollController.CameraCallback? = null
    private var mCameraManager: CameraManager? = null
    private var mUserContext: Context = this
    private var mPreferenceHelper: PreferenceHelper? = null
    private var mRegistry: FaceTemplateRegistry? = null
    private var mVendorImpl: Vendor? = null
    private val mUserStates = mutableMapOf<Int, UserState>()
    private val mReceivers = SparseArray<ISenseServiceReceiver>()
    private var mIsVendorInit = false
    private var mCameraId = 0
    private var mChallengeCount = 0
    private var mUserId = 0
    private var mAuthenticationErrorCount = 0
    private var mAuthenticationErrorThrottleCount = 0
    private var mLockoutType = LOCKOUT_TYPE_DISABLED
    private var mChallenge: Long = 0
    private var mOnIdleTimer = false
    private var mOnLockoutTimer = false
    private var mUserUnlocked = false
    private var mIsAuthenticated = false

    /**
     * Bumped on every user switch. Camera callbacks carry the generation they were created in so
     * a request of the previous user can never report into the account that is active now.
     */
    private var mGeneration = 0

    /** Bumped for every enroll and authenticate request, see [RequestContext]. */
    private var mRequestSequence = 0
    private var mActiveRequest = 0

    private val mLockoutLock = Any()
    private val mAuthErrorLock = Any()

    /** Identifies the user and the single enroll or authenticate request a callback belongs to. */
    private data class RequestContext(
        val userId: Int,
        val generation: Int,
        val requestId: Int,
        val receiver: ISenseServiceReceiver?
    )

    private data class UserState(
        var authenticationErrorCount: Int = 0,
        var authenticationErrorThrottleCount: Int = 0,
        var lockoutType: Int = LOCKOUT_TYPE_DISABLED,
        var onIdleTimer: Boolean = false,
        var onLockoutTimer: Boolean = false,
        var userUnlocked: Boolean = false
    )

    private val mReceiver: BroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            queue.post { receiveOnQueue(intent) }
        }

        private fun receiveOnQueue(intent: Intent) {
            val action = intent.action
            if (Util.IS_DEBUG_LOGGING) {
                Log.d(TAG, "OnReceive intent = $intent")
            }
            val userId = intent.getIntExtra(Intent.EXTRA_USER_ID, mUserId)
            val state = mUserStates[userId]
            when (action) {
                ALARM_TIMEOUT_FREEZED -> if (userId == mUserId) {
                    synchronized(mLockoutLock) { mLockoutType = LOCKOUT_TYPE_IDLE }
                } else {
                    state?.lockoutType = LOCKOUT_TYPE_IDLE
                    state?.onIdleTimer = false
                }
                ALARM_FAIL_TIMEOUT_LOCKOUT -> if (userId == mUserId) {
                    cancelLockoutTimer()
                    synchronized(mLockoutLock) { mLockoutType = LOCKOUT_TYPE_DISABLED }
                    synchronized(mAuthErrorLock) { mAuthenticationErrorCount = 0 }
                } else {
                    state?.lockoutType = LOCKOUT_TYPE_DISABLED
                    state?.authenticationErrorCount = 0
                    state?.onLockoutTimer = false
                }
                Intent.ACTION_SCREEN_OFF, Intent.ACTION_USER_PRESENT -> {
                    if (action == Intent.ACTION_SCREEN_OFF) {
                        stopCurrentWork()
                        mActiveRequest = 0
                        mGeneration += 1
                    }
                    mUserUnlocked = action == Intent.ACTION_USER_PRESENT
                    updateTimersAndLockout()
                }
            }
        }
    }

    private var mCameraAvailabilityCallback: CameraManager.AvailabilityCallback? = null

    private fun createAvailabilityCallback(context: RequestContext) =
        object : CameraManager.AvailabilityCallback() {
            override fun onCameraAvailable(cameraId: String) {
                check(Looper.myLooper() == mWorkHandler!!.looper)
                if (cameraId.toIntOrNull() != mCameraId ||
                    !isCurrentRequest(context, "camera available") ||
                    mActiveAuthContext !== context || !mIsAuthenticated) return
                unregisterCameraAvailabilityCallback()
                mIsAuthenticated = false
                onAuthenticated(context)
            }
        }

    private var mActiveAuthContext: RequestContext? = null

    private var mWorkHandler: FaceHandler? = null
    private lateinit var queue: ServiceQueue

    override fun onStartCommand(intent: Intent, flags: Int, startId: Int): Int {
        return START_REDELIVER_INTENT
    }

    override fun onBind(intent: Intent): IBinder {
        // The framework binds the service as the user it serves and passes the user explicitly.
        // Fall back to the user this service instance belongs to, never to the system user.
        val userId = intent.getIntExtra(Intent.EXTRA_USER_ID, Util.getUserId(this))
        if (Util.IS_DEBUG_LOGGING) Log.i(TAG, "onBind for user $userId")
        return SenseServiceWrapper(userId)
    }

    override fun onCreate() {
        super.onCreate()
        if (Util.IS_DEBUG_LOGGING) Log.i(TAG, "onCreate")
        mCameraManager = getSystemService(CameraManager::class.java)
        mCameraId = CameraUtil.getCameraId(this)
        val handlerThread = HandlerThread(TAG, -2)
        handlerThread.start()
        mWorkHandler = FaceHandler(handlerThread.looper)
        queue = ServiceQueue(mWorkHandler!!)
        mAlarmManager = getSystemService(AlarmManager::class.java)
        queue.call { activateUser(Util.getUserId(this)) }
        val intentFilter = IntentFilter()
        intentFilter.addAction(ALARM_TIMEOUT_FREEZED)
        intentFilter.addAction(ALARM_FAIL_TIMEOUT_LOCKOUT)
        intentFilter.addAction(Intent.ACTION_SCREEN_OFF)
        intentFilter.addAction(Intent.ACTION_USER_PRESENT)
        intentFilter.priority = IntentFilter.SYSTEM_HIGH_PRIORITY
        registerReceiver(mReceiver, intentFilter, Context.RECEIVER_NOT_EXPORTED)
        if (Util.IS_DEBUG_LOGGING) {
            Log.d(TAG, "OnCreate end")
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (Util.IS_DEBUG_LOGGING) {
            Log.d(TAG, "onDestroy")
        }
        unregisterReceiver(mReceiver)
        queue.call {
            stopCurrentWork()
            mActiveRequest = 0
            mGeneration += 1
            unregisterCameraAvailabilityCallback()
            mWorkHandler!!.removeCallbacksAndMessages(null)
            mVendorImpl?.release()
        }
        mWorkHandler!!.looper.quitSafely()
    }

    private fun activateUser(userId: Int) {
        check(Looper.myLooper() == mWorkHandler!!.looper)
        if (mPreferenceHelper != null && mUserId == userId) {
            return
        }

        if (mPreferenceHelper != null) {
            stopCurrentWork()
            mWorkHandler!!.removeMessages(MSG_CHALLENGE_TIMEOUT)
            mUserStates[mUserId] = UserState(
                mAuthenticationErrorCount,
                mAuthenticationErrorThrottleCount,
                mLockoutType,
                mOnIdleTimer,
                mOnLockoutTimer,
                mUserUnlocked
            )
            mVendorImpl?.release()
        }

        val state = mUserStates.getOrPut(userId) { UserState() }
        mGeneration += 1
        mActiveRequest = 0
        mActiveAuthContext = null
        mUserId = userId
        mUserContext = SenseUserContext(this, userId)
        mPreferenceHelper = PreferenceHelper(mUserContext)
        mRegistry = FaceTemplateRegistry(mUserContext).also { registry ->
            Log.i(TAG, "User $userId has ${registry.load().size} face template(s)")
        }
        mVendorImpl = VendorImpl(mUserContext)
        mAuthenticationErrorCount = state.authenticationErrorCount
        mAuthenticationErrorThrottleCount = state.authenticationErrorThrottleCount
        mLockoutType = state.lockoutType
        mOnIdleTimer = state.onIdleTimer
        mOnLockoutTimer = state.onLockoutTimer
        mUserUnlocked = state.userUnlocked
        mIdleTimeoutIntent = timerIntent(ALARM_TIMEOUT_FREEZED, userId)
        mLockoutTimeoutIntent = timerIntent(ALARM_FAIL_TIMEOUT_LOCKOUT, userId)
        mChallenge = 0
        mChallengeCount = 0
        mIsAuthenticated = false
        mIsVendorInit = false
        initVendor()
        dropUnrecordedTemplate(userId)
    }

    private fun timerIntent(action: String, userId: Int): PendingIntent =
        PendingIntent.getBroadcast(
            applicationContext,
            userId,
            Intent(action).putExtra(Intent.EXTRA_USER_ID, userId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    private fun initVendor() {
        if (mIsVendorInit || Util.isFaceUnlockDisabledByDPM(mUserContext)) {
            return
        }
        mVendorImpl!!.init()
        mIsVendorInit = true
    }

    /**
     * Removes the template of an enrollment that saved a feature but was interrupted before the
     * record was committed. Without this the vendor engine would accept a face that the framework
     * does not know about.
     */
    private fun dropUnrecordedTemplate(userId: Int) {
        if (mUserId != userId) {
            return
        }
        val registry = mRegistry ?: return
        val pending = registry.pendingId()
        if (pending <= 0) {
            return
        }
        if (registry.contains(pending) && registry.isConsistent()) {
            registry.clearPending()
            return
        }
        Log.w(TAG, "Dropping template $pending of an interrupted enrollment")
        // Vendor.deleteFeature discards the native status. Do not erase the only evidence
        // of an interrupted save or silently make this engine usable again.
        Log.e(TAG, "Interrupted enrollment requires verified native reconciliation")
    }

    /** Number of templates per user this build accepts, taken from the framework configuration. */
    private fun maxTemplatesPerUser(): Int {
        val max = resources.getInteger(
            com.android.internal.R.integer.config_faceMaxTemplatesPerUser
        )
        return if (max > 0) max else Constants.DEFAULT_MAX_TEMPLATES_PER_USER
    }

    private fun newRequest(userId: Int): RequestContext {
        stopCurrentWork()
        // A successful frame from the previous request must never arm a later request's
        // camera-availability completion, even when both requests belong to the same user.
        mIsAuthenticated = false
        unregisterCameraAvailabilityCallback()
        mActiveAuthContext = null
        val requestId = ++mRequestSequence
        mActiveRequest = requestId
        return RequestContext(userId, mGeneration, requestId, mReceivers.get(userId))
    }

    private fun isCurrentRequest(context: RequestContext, caller: String? = null): Boolean {
        val current = context.userId == mUserId &&
                context.generation == mGeneration &&
                context.requestId == mActiveRequest
        if (!current && caller != null) {
            Log.d(TAG, "Ignoring stale $caller of user ${context.userId} (active $mUserId)")
        }
        return current
    }

    private fun currentReceiver(): ISenseServiceReceiver? = mReceivers.get(mUserId)

    private fun receiverFor(context: RequestContext): ISenseServiceReceiver? =
        if (isCurrentRequest(context)) context.receiver else null

    private fun unregisterCameraAvailabilityCallback() {
        val callback = mCameraAvailabilityCallback ?: return
        mCameraAvailabilityCallback = null
        try {
            mCameraManager?.unregisterAvailabilityCallback(callback)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Camera availability callback was not registered", e)
        }
    }

    private fun onAuthenticated(context: RequestContext) {
        if (!isCurrentRequest(context, "onAuthenticated")) return
        val registry = mRegistry
        if (registry == null || !registry.isConsistent() || registry.isEmpty()) {
            Log.e(TAG, "Matched a face but no template is recorded, refusing the result")
            try {
                receiverFor(context)?.onError(BiometricFaceConstants.FACE_ERROR_UNABLE_TO_PROCESS, 0)
            } catch (e: RemoteException) {
                e.printStackTrace()
            }
            stopAuthentication()
            return
        }
        try {
            val receiver = receiverFor(context)
            val biometricId = registry.representativeId()
            val token = mPreferenceHelper!!.getByteArrayValueByKey(Constants.SHARED_KEY_ENROLL_TOKEN)
            resetLockoutCount()
            stopAuthentication()
            receiver?.onAuthenticated(biometricId, context.userId, token)
        } catch (e: RemoteException) {
            e.printStackTrace()
        }
    }

    private fun stopEnroll() {
        val controller = mCameraEnrollController ?: return
        val callback = mEnrollCallback
        mCameraEnrollController = null
        mEnrollCallback = null
        if (callback != null) {
            controller.stop(callback)
        }
        mVendorImpl!!.saveFeatureStop()
        mActiveRequest = 0
    }

    private fun stopAuthentication() {
        synchronized(this) {
            mCameraAuthController?.stop()
            mCameraAuthController = null
        }
        mVendorImpl!!.compareStop()
        mIsAuthenticated = false
        mActiveRequest = 0
        mActiveAuthContext = null
        unregisterCameraAvailabilityCallback()
    }

    private fun stopCurrentWork() {
        if (mCameraAuthController != null) {
            try {
                currentReceiver()?.onError(BiometricFaceConstants.FACE_ERROR_USER_CANCELED, 0)
            } catch (e: RemoteException) {
                e.printStackTrace()
            }
            stopAuthentication()
        }
        if (mCameraEnrollController != null) {
            try {
                currentReceiver()?.onError(BiometricFaceConstants.FACE_ERROR_USER_CANCELED, 0)
            } catch (e2: RemoteException) {
                e2.printStackTrace()
            }
            stopEnroll()
        }
    }

    private fun startIdleTimer() {
        mOnIdleTimer = true
        mAlarmManager!!.set(
            AlarmManager.ELAPSED_REALTIME,
            SystemClock.elapsedRealtime() + DEFAULT_IDLE_TIMEOUT_MS,
            mIdleTimeoutIntent
        )
    }

    private fun cancelIdleTimer() {
        mOnIdleTimer = false
        mAlarmManager!!.cancel(mIdleTimeoutIntent)
    }

    private fun startLockoutTimer() {
        val elapsedRealtime = SystemClock.elapsedRealtime() + FAIL_LOCKOUT_TIMEOUT_MS
        mOnLockoutTimer = true
        mAlarmManager!!.set(AlarmManager.ELAPSED_REALTIME, elapsedRealtime, mLockoutTimeoutIntent)
    }

    private fun cancelLockoutTimer() {
        if (mOnLockoutTimer) {
            mAlarmManager!!.cancel(mLockoutTimeoutIntent)
            mOnLockoutTimer = false
        }
    }

    private fun increaseAndCheckLockout() {
        if (mOnLockoutTimer || mLockoutType != LOCKOUT_TYPE_DISABLED) {
            return
        }
        synchronized(mAuthErrorLock) {
            mAuthenticationErrorCount += 1
            mAuthenticationErrorThrottleCount += 1
            if (Util.IS_DEBUG_LOGGING) Log.d(
                TAG,
                "increaseAndCheckLockout, mAuthErrorCount =$mAuthenticationErrorCount, mAuthErrorThrottleCount =$mAuthenticationErrorThrottleCount"
            )
            if (Util.IS_DEBUG_LOGGING) Log.d(TAG, "userUnlocked =$mUserUnlocked")
            if (mUserUnlocked && mAuthenticationErrorCount == MAX_FAILED_ATTEMPTS_LOCKOUT_TIMED) {
                Log.d(TAG, "Too many attempts, lockout permanent because device is unlocked")
                synchronized(mLockoutLock) { mLockoutType = LOCKOUT_TYPE_PERMANENT }
                cancelLockoutTimer()
            } else if (mAuthenticationErrorThrottleCount == MAX_FAILED_ATTEMPTS_LOCKOUT_PERMANENT) {
                synchronized(mLockoutLock) {
                    Log.d(TAG, "Too many attempts, lockout permanent")
                    mLockoutType = LOCKOUT_TYPE_PERMANENT
                }
                cancelLockoutTimer()
            } else if (mAuthenticationErrorCount == MAX_FAILED_ATTEMPTS_LOCKOUT_TIMED) {
                synchronized(mLockoutLock) {
                    Log.d(TAG, "Too many attempts, lockout for 30s")
                    mLockoutType = LOCKOUT_TYPE_TIMED
                }
                mAuthenticationErrorCount = 0
                startLockoutTimer()
            }
        }
    }

    private fun updateTimersAndLockout() {
        if ((mRegistry?.count() ?: 0) > 0 && !mUserUnlocked) {
            if (!mOnIdleTimer) {
                cancelIdleTimer()
                startIdleTimer()
            }
        } else {
            cancelIdleTimer()
            resetLockoutCount()
        }
    }

    private fun resetLockoutCount() {
        synchronized(mAuthErrorLock) {
            mAuthenticationErrorCount = 0
            mAuthenticationErrorThrottleCount = 0
        }
        synchronized(mLockoutLock) {
            mLockoutType = LOCKOUT_TYPE_DISABLED
        }
        cancelLockoutTimer()
    }

    private fun sendLockoutError() {
        var errorCode = 0
        when (mLockoutType) {
            LOCKOUT_TYPE_PERMANENT -> errorCode =
                BiometricFaceConstants.FACE_ERROR_LOCKOUT_PERMANENT
            LOCKOUT_TYPE_TIMED -> errorCode = BiometricFaceConstants.FACE_ERROR_LOCKOUT
            LOCKOUT_TYPE_IDLE -> errorCode = BiometricFaceConstants.FACE_ERROR_VENDOR
        }
        try {
            currentReceiver()?.onError(errorCode, 0)
        } catch (e2: RemoteException) {
            e2.printStackTrace()
        }
    }

    private fun createAuthCallback(context: RequestContext) =
        object : FaceAuthenticationController.ServiceCallback {
            override fun handlePreviewData(data: ByteArray?, width: Int, height: Int): Int =
                queue.call { previewOnQueue(data, width, height) }
            private fun previewOnQueue(data: ByteArray?, width: Int, height: Int): Int {
                if (!isCurrentRequest(context, "handlePreviewData")) {
                    return -1
                }
                val imageData = IntArray(20)
                val result = mVendorImpl!!.compare(data, width, height, 0, true, true, imageData)
                if (Util.IS_DEBUG_LOGGING) Log.d(
                    TAG,
                    "handlePreviewData result = $result" +
                            " run: fake = ${imageData[0]}, low = ${imageData[1]}" +
                            ", compare score:${imageData[2]} live score:${imageData[3].toDouble() / 100.0}"
                )
                synchronized(this@SenseService) {
                    if (!isCurrentRequest(context, "handlePreviewData")) {
                        return -1
                    }
                    if (result == 0) {
                        mIsAuthenticated = true
                        mCameraAuthController?.stop()
                    }
                }
                return result
            }

            override fun setDetectArea(size: Camera.Size?) {
                queue.post { if (isCurrentRequest(context) && size != null)
                    mVendorImpl!!.setDetectArea(0, 0, size.height, size.width) }
            }

            override fun onTimeout(withFace: Boolean) { queue.post { timeoutOnQueue(withFace) } }
            private fun timeoutOnQueue(withFace: Boolean) {
                if (!isCurrentRequest(context, "onTimeout")) {
                    return
                }
                if (Util.IS_DEBUG_LOGGING) Log.d(TAG, "onTimeout, withFace=$withFace")
                try {
                    if (withFace) {
                        increaseAndCheckLockout()
                    }
                    if (mLockoutType != LOCKOUT_TYPE_DISABLED) {
                        sendLockoutError()
                    } else {
                        receiverFor(context)?.onAuthenticated(
                            0,
                            -1,
                            mPreferenceHelper?.getByteArrayValueByKey(
                                Constants.SHARED_KEY_ENROLL_TOKEN
                            )
                        )
                    }
                } catch (e: RemoteException) {
                    e.printStackTrace()
                }
                stopAuthentication()
            }

            override fun onCameraError() { queue.post { errorOnQueue() } }
            private fun errorOnQueue() {
                if (!isCurrentRequest(context, "onCameraError")) return
                try {
                    receiverFor(context)?.onError(BiometricFaceConstants.FACE_ERROR_CANCELED, 0)
                } catch (e: RemoteException) {
                    e.printStackTrace()
                }
                stopAuthentication()
            }
        }

    private fun createEnrollCallback(context: RequestContext, token: ByteArray?) =
        object : FaceEnrollController.CameraCallback {
            private val mImage = ByteArray(IMAGE_SIZE)
            private val mSavedFeature = ByteArray(FEATURE_SIZE)

            override fun handleSaveFeatureResult(i: Int) {}

            override fun onFaceDetected() {}

            override fun handleSaveFeature(data: ByteArray?, width: Int, height: Int, angle: Int): Int =
                queue.call { saveOnQueue(data, width, height, angle) }
            private fun saveOnQueue(data: ByteArray?, width: Int, height: Int, angle: Int): Int {
                if (!isCurrentRequest(context, "handleSaveFeature")) {
                    return -1
                }
                // Fence the native write durably before it can create an unknown template.
                // A crash, exception or stale completion leaves the fence set and authentication
                // remains disabled across process restarts; never guess that the engine is empty.
                val registry = mRegistry ?: return -1
                if (!registry.beginNativeWrite()) {
                    receiverFor(context)?.onError(
                        BiometricFaceConstants.FACE_ERROR_UNABLE_TO_PROCESS, 0
                    )
                    stopEnroll()
                    return -1
                }
                val imageData = IntArray(1)
                val result = mVendorImpl!!.saveFeature(
                    data,
                    width,
                    height,
                    angle,
                    true,
                    mSavedFeature,
                    mImage,
                    imageData
                )
                synchronized(this@SenseService) {
                    if (!isCurrentRequest(context, "handleSaveFeature")) {
                        return -1
                    }
                    try {
                        if (result == 0) {
                            onTemplateSaved(context, token, FaceIdCodec.toBiometricId(imageData[0]))
                        } else if (result == Constants.MSG_UNLOCK_KEEP) {
                            if (!registry.finishNativeWriteWithoutSave()) return -1
                            receiverFor(context)?.onEnrollResult(
                                FaceIdCodec.toBiometricId(imageData[0]),
                                context.userId,
                                1
                            )
                        } else if (result > 0) {
                            // Positive SDK quality/progress statuses did not complete a save.
                            if (!registry.finishNativeWriteWithoutSave()) return -1
                        }
                    } catch (e: RemoteException) {
                        e.printStackTrace()
                    }
                }
                return result
            }

            override fun setDetectArea(size: Camera.Size?) {
                queue.post { if (isCurrentRequest(context) && size != null)
                    mVendorImpl!!.setDetectArea(0, 0, size.height, size.width) }
            }

            override fun onTimeout() { queue.post { timeoutOnQueue() } }
            private fun timeoutOnQueue() {
                if (!isCurrentRequest(context, "onTimeout")) {
                    return
                }
                try {
                    stopEnroll()
                    currentReceiver()?.onError(BiometricFaceConstants.FACE_ERROR_TIMEOUT, 0)
                } catch (e: RemoteException) {
                    e.printStackTrace()
                }
            }

            override fun onCameraError() { queue.post { errorOnQueue() } }
            private fun errorOnQueue() {
                if (!isCurrentRequest(context, "onCameraError")) return
                try {
                    stopEnroll()
                    currentReceiver()?.onError(BiometricFaceConstants.FACE_ERROR_CANCELED, 0)
                } catch (e: RemoteException) {
                    e.printStackTrace()
                }
            }
        }

    /**
     * Records a template the vendor engine has just saved. The identifier is marked as pending
     * before the record is committed so a crash in between leaves a trace, and the template is
     * dropped again when the record cannot be written: a face the framework does not know about
     * must never unlock the device.
     */
    private fun onTemplateSaved(context: RequestContext, token: ByteArray?, biometricId: Int) {
        val registry = mRegistry ?: return
        val receiver = receiverFor(context)
        if (!isCurrentRequest(context, "onTemplateSaved")) {
            return
        }
        if (!registry.markPending(biometricId) || !registry.commitEnrollment(biometricId, token)) {
            Log.e(TAG, "Could not record template $biometricId, dropping it")
            // Keep the durable write fence/pending evidence: a void vendor delete is not
            // proof that the unrecorded native template has actually disappeared.
            stopEnroll()
            try {
                receiver?.onError(BiometricFaceConstants.FACE_ERROR_UNABLE_TO_PROCESS, 0)
            } catch (e: RemoteException) {
                e.printStackTrace()
            }
            return
        }
        Log.i(TAG, "Recorded template $biometricId, ${registry.count()} enrolled")
        stopEnroll()
        try {
            receiver?.onEnrollResult(biometricId, context.userId, 0)
        } catch (e: RemoteException) {
            e.printStackTrace()
        }
    }

    private inner class SenseServiceWrapper(private val userId: Int) : ISenseService.Stub() {
        private fun activateUser() {
            this@SenseService.activateUser(userId)
        }

        override fun getFeature(feature: Int, faceId: Int): Boolean =
            queue.call { getFeatureOnQueue(feature, faceId) }
        private fun getFeatureOnQueue(feature: Int, faceId: Int): Boolean {
            activateUser()
            return false
        }

        override fun setFeature(feature: Int, enable: Boolean, cryptoToken: ByteArray?, faceId: Int) =
            queue.call { setFeatureOnQueue(feature, enable, cryptoToken, faceId) }
        private fun setFeatureOnQueue(feature: Int, enable: Boolean, cryptoToken: ByteArray?, faceId: Int) {
            activateUser()
        }

        override fun setCallback(faceServiceReceiver: ISenseServiceReceiver?) =
            queue.call { setCallbackOnQueue(faceServiceReceiver) }
        private fun setCallbackOnQueue(faceServiceReceiver: ISenseServiceReceiver?) {
            activateUser()
            stopCurrentWork()
            if (faceServiceReceiver == null) {
                mReceivers.remove(userId)
            } else {
                mReceivers.put(userId, faceServiceReceiver)
            }
            // Replacing a receiver is not permission to redirect an in-flight result. A new
            // framework request must establish its own captured receiver.
            mActiveRequest = 0
            mIsAuthenticated = false
            mActiveAuthContext = null
            unregisterCameraAvailabilityCallback()
        }

        override fun enroll(cryptoToken: ByteArray?, timeout: Int, disabledFeatures: IntArray?) =
            queue.call { enrollOnQueue(cryptoToken, timeout, disabledFeatures) }
        private fun enrollOnQueue(cryptoToken: ByteArray?, timeout: Int, disabledFeatures: IntArray?) {
            activateUser()
            if (Util.IS_DEBUG_LOGGING) Log.d(TAG, "enroll")
            val registry = mRegistry!!
            val refusal = when {
                Util.isFaceUnlockDisabledByDPM(mUserContext) -> "face unlock is disabled by policy"
                !registry.isConsistent() -> "template registry requires reconciliation"
                mChallenge == 0L -> "there is no enrollment challenge"
                cryptoToken == null -> "there is no hardware auth token"
                registry.count() >= maxTemplatesPerUser() ->
                    "user $userId already has ${registry.count()} of ${maxTemplatesPerUser()} templates"
                else -> null
            }
            if (refusal != null) {
                Log.e(TAG, "Could not enroll: $refusal")
                try {
                    currentReceiver()?.onError(
                        if (mChallenge == 0L || cryptoToken == null) {
                            BiometricFaceConstants.FACE_ERROR_TIMEOUT
                        } else {
                            BiometricFaceConstants.FACE_ERROR_UNABLE_TO_PROCESS
                        },
                        0
                    )
                } catch (e: RemoteException) {
                    e.printStackTrace()
                }
                return
            }

            val context = newRequest(userId)
            resetLockoutCount()
            mWorkHandler!!.post {
                if (!isCurrentRequest(context, "enroll")) {
                    return@post
                }
                initVendor()
                mVendorImpl!!.saveFeatureStart()
                val callback = createEnrollCallback(context, cryptoToken)
                synchronized(this) {
                    if (!isCurrentRequest(context, "enroll")) {
                        return@synchronized
                    }
                    val previous = mEnrollCallback
                    if (mCameraEnrollController != null && previous != null) {
                        // A previous enrollment did not finish. Drop its callback so the camera is
                        // released instead of being shared with a request nobody listens to.
                        Log.w(TAG, "Dropping the callback of an unfinished enrollment")
                        mCameraEnrollController!!.stop(previous)
                    }
                    mCameraEnrollController = FaceEnrollController.instance
                    mEnrollCallback = callback
                    mCameraEnrollController?.start(callback, 0)
                }
            }
        }

        override fun cancel() = queue.call { cancelOnQueue() }
        private fun cancelOnQueue() {
            activateUser()
            if (Util.IS_DEBUG_LOGGING) Log.d(TAG, "cancel")
            // A queued cancel belongs to the request that existed at the Binder entry, not to
            // whichever user/request happens to be active when the work queue reaches it.
            val context = RequestContext(userId, mGeneration, mActiveRequest, mReceivers.get(userId))
            val receiver = mReceivers.get(userId)
            mWorkHandler!!.post {
                if (!isCurrentRequest(context, "cancel")) return@post
                if (mCameraAuthController != null) {
                    stopAuthentication()
                }
                if (mCameraEnrollController != null) {
                    stopEnroll()
                }
                try {
                    receiver?.onError(BiometricFaceConstants.FACE_ERROR_CANCELED, 0)
                } catch (e: RemoteException) {
                    e.printStackTrace()
                }
            }
        }

        override fun authenticate(operationId: Long) = queue.call { authenticateOnQueue(operationId) }
        private fun authenticateOnQueue(operationId: Long) {
            activateUser()
            if (Util.IS_DEBUG_LOGGING) Log.d(TAG, "authenticate")
            val registry = mRegistry!!
            when {
                !Util.isFaceUnlockAvailable(mUserContext) ||
                        ContextCompat.checkSelfPermission(
                            this@SenseService.applicationContext,
                            Manifest.permission.CAMERA
                        ) != 0 -> {
                    Log.e(TAG, "Could not authenticate: face unlock is unavailable")
                    try {
                        currentReceiver()?.onError(BiometricFaceConstants.FACE_ERROR_CANCELED, 0)
                    } catch (e: RemoteException) {
                        e.printStackTrace()
                    }
                }
                Util.isFaceUnlockDisabledByDPM(mUserContext) -> {
                    Log.e(TAG, "Could not authenticate: face unlock is disabled by policy")
                    try {
                        currentReceiver()?.onError(BiometricFaceConstants.FACE_ERROR_CANCELED, 0)
                    } catch (e: RemoteException) {
                        e.printStackTrace()
                    }
                }
                mLockoutType != LOCKOUT_TYPE_DISABLED -> sendLockoutError()
                !registry.isConsistent() || registry.isEmpty() -> {
                    Log.e(TAG, "Could not authenticate: no template is recorded")
                    try {
                        currentReceiver()?.onError(
                            BiometricFaceConstants.FACE_ERROR_UNABLE_TO_PROCESS, 0
                        )
                    } catch (e: RemoteException) {
                        e.printStackTrace()
                    }
                }
                else -> {
                    val context = newRequest(userId)
                    unregisterCameraAvailabilityCallback()
                    mIsAuthenticated = false
                    mActiveAuthContext = context
                    val availabilityCallback = createAvailabilityCallback(context)
                    mCameraAvailabilityCallback = availabilityCallback
                    mCameraManager!!.registerAvailabilityCallback(
                        availabilityCallback, mWorkHandler
                    )
                    mWorkHandler!!.post {
                        if (!isCurrentRequest(context, "authenticate")) {
                            return@post
                        }
                        initVendor()
                        mVendorImpl!!.compareStart()
                        val callback = createAuthCallback(context)
                        synchronized(this) {
                            if (!isCurrentRequest(context, "authenticate")) {
                                return@synchronized
                            }
                            mCameraAuthController?.stop()
                            mCameraAuthController = FaceAuthenticationController(
                                this@SenseService,
                                callback
                            )
                            mCameraAuthController!!.start()
                        }
                    }
                }
            }
        }

        override fun remove(biometricId: Int) = queue.call { removeOnQueue(biometricId) }
        private fun removeOnQueue(biometricId: Int) {
            activateUser()
            if (Util.IS_DEBUG_LOGGING) Log.d(TAG, "remove $biometricId")
            val context = newRequest(userId)
            mWorkHandler!!.post {
                if (!isCurrentRequest(context, "remove")) {
                    return@post
                }
                initVendor()
                val registry = mRegistry!!
                val enrolled = registry.ids()
                val pending = registry.pendingId()
                val targets = when {
                    biometricId == 0 -> when {
                        pending > 0 && !enrolled.contains(pending) -> enrolled + pending
                        else -> enrolled
                    }
                    enrolled.contains(biometricId) -> intArrayOf(biometricId)
                    else -> IntArray(0)
                }
                if (targets.isEmpty() && biometricId != 0) {
                    Log.w(TAG, "Removing unknown template $biometricId")
                    try {
                        // A single unknown id is echoed back so that the framework can reconcile
                        // its cache; remove-all reports an empty removal so the request fails
                        // immediately instead of timing out.
                        receiverFor(context)?.onRemoved(
                            if (biometricId > 0) intArrayOf(biometricId) else IntArray(0),
                            context.userId
                        )
                    } catch (e: RemoteException) {
                        e.printStackTrace()
                    }
                    mActiveRequest = 0
                    return@post
                }

                val verified = try {
                    if (!registry.beginRemoval()) {
                        false
                    } else {
                        val result = NativeTemplateStore(mUserContext)
                            .deleteAndVerify(targets, biometricId == 0)
                        if (result != NativeRemovalVerifier.Result.COMPLETE) {
                            Log.e(TAG, "Native removal refused: $result")
                        }
                        result == NativeRemovalVerifier.Result.COMPLETE
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Native removal verification failed", e)
                    false
                }
                if (!verified) {
                    receiverFor(context)?.onError(
                        BiometricFaceConstants.FACE_ERROR_UNABLE_TO_REMOVE, 0
                    )
                    mActiveRequest = 0
                    return@post
                }
                val remaining = enrolled.filter { !targets.contains(it) }.toIntArray()
                val receiver = receiverFor(context)
                if (!registry.commitRemoval(remaining)) {
                    Log.e(TAG, "Could not record the removal of ${targets.joinToString()}")
                    try {
                        receiver?.onError(BiometricFaceConstants.FACE_ERROR_UNABLE_TO_REMOVE, 0)
                    } catch (e: RemoteException) {
                        e.printStackTrace()
                    }
                    mActiveRequest = 0
                    return@post
                }
                Log.i(
                    TAG,
                    "Removed ${targets.joinToString()}, ${remaining.size} template(s) left"
                )
                mActiveRequest = 0
                try {
                    receiver?.onRemoved(targets, context.userId)
                } catch (e: RemoteException) {
                    e.printStackTrace()
                }
            }
        }

        override fun enumerate(): Int = queue.call { enumerateOnQueue() }
        private fun enumerateOnQueue(): Int {
            activateUser()
            val context = newRequest(userId)
            val faceIds = mRegistry!!.ids()
            mWorkHandler!!.post {
                if (!isCurrentRequest(context, "enumerate")) {
                    return@post
                }
                val receiver = receiverFor(context)
                mActiveRequest = 0
                if (receiver == null) {
                    Log.e(TAG, "No receiver to enumerate ${faceIds.joinToString()}")
                    return@post
                }
                if (Util.IS_DEBUG_LOGGING) Log.d(TAG, "enumerate ${faceIds.joinToString()}")
                try {
                    receiver.onEnumerate(faceIds, context.userId)
                } catch (e: RemoteException) {
                    e.printStackTrace()
                }
            }
            return 0
        }

        override fun getFeatureCount(): Int = queue.call { getFeatureCountOnQueue() }
        private fun getFeatureCountOnQueue(): Int {
            activateUser()
            return mRegistry!!.count()
        }

        override fun generateChallenge(timeout: Int): Long = queue.call { generateChallengeOnQueue(timeout) }
        private fun generateChallengeOnQueue(timeout: Int): Long {
            activateUser()
            if (Util.IS_DEBUG_LOGGING) Log.d(TAG, "generateChallenge + $timeout")
            if (mChallengeCount <= 0 || mChallenge == 0L) {
                mChallenge = Random().nextLong()
            }
            mChallengeCount += 1
            mWorkHandler!!.removeMessages(MSG_CHALLENGE_TIMEOUT)
            mWorkHandler!!.sendEmptyMessageDelayed(MSG_CHALLENGE_TIMEOUT, timeout * 1000L)
            return mChallenge
        }

        override fun revokeChallenge(): Int = queue.call { revokeChallengeOnQueue() }
        private fun revokeChallengeOnQueue(): Int {
            activateUser()
            if (Util.IS_DEBUG_LOGGING) Log.d(TAG, "revokeChallenge")
            mChallengeCount -= 1
            if (mChallengeCount <= 0 && mChallenge != 0L) {
                mChallenge = 0
                mChallengeCount = 0
                mWorkHandler!!.removeMessages(MSG_CHALLENGE_TIMEOUT)
                stopCurrentWork()
            }
            return 0
        }

        /**
         * Not implemented: the framework only uses this identifier to invalidate cached hardware
         * auth tokens, and the vendor engine does not expose one. See FACE-MULTI-PLAN.md.
         */
        override fun getAuthenticatorId(): Int = queue.call { getAuthenticatorIdOnQueue() }
        private fun getAuthenticatorIdOnQueue(): Int {
            activateUser()
            return -1
        }

        override fun resetLockout(cryptoToken: ByteArray?) = queue.call { resetLockoutOnQueue(cryptoToken) }
        private fun resetLockoutOnQueue(cryptoToken: ByteArray?) {
            activateUser()
            resetLockoutCount()
        }
    }

    private inner class FaceHandler(looper: Looper?) : Handler(
        looper!!
    ) {
        override fun handleMessage(message: Message) {
            if (message.what == MSG_CHALLENGE_TIMEOUT) {
                mChallenge = 0
                mChallengeCount = 0
                stopCurrentWork()
            }
        }
    }

    companion object {
        private const val TAG = "SenseService"
        private const val ALARM_FAIL_TIMEOUT_LOCKOUT = "co.aospa.sense.ACTION_LOCKOUT_RESET"
        private const val ALARM_TIMEOUT_FREEZED = "co.aospa.sense.freezedtimeout"
        private const val DEFAULT_IDLE_TIMEOUT_MS = (3600000 * 4 // 4 hours
                ).toLong()
        private const val FAIL_LOCKOUT_TIMEOUT_MS: Long = 30000 // 30 seconds
        private const val MAX_FAILED_ATTEMPTS_LOCKOUT_PERMANENT = 10
        private const val MAX_FAILED_ATTEMPTS_LOCKOUT_TIMED = 5
        private const val MSG_CHALLENGE_TIMEOUT = 100
        private const val LOCKOUT_TYPE_DISABLED = 0
        private const val LOCKOUT_TYPE_TIMED = 1
        private const val LOCKOUT_TYPE_PERMANENT = 2
        private const val LOCKOUT_TYPE_IDLE = 3
        private const val FEATURE_SIZE = 10000
        private const val IMAGE_SIZE = 40000
    }
}
