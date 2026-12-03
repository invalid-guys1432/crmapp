package com.linkcrm.tracker

import android.content.Context
import android.location.Location
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal const val DEFAULT_GATEWAY = "https://crm.vyntel.in"
private const val OLD_GATEWAY = "https://staging.linkcrm.example.com"

enum class TrackingStatus {
    IDLE,
    STARTING,
    ACTIVE,
    OFFLINE,
    END_SHIFT_PENDING,
    PERMISSION_DENIED,
    LOCATION_DISABLED,
    SHIFT_ENDED_REMOTELY,
    SESSION_EXPIRED,
    ACCESS_UNAVAILABLE
}

data class TrackerUiState(
    val serverUrl: String = DEFAULT_GATEWAY,
    val isSignedIn: Boolean = false,
    val mfaRequired: Boolean = false,
    val employeeName: String? = null,
    val employeeRole: String? = null,
    val activeShift: ShiftInfo? = null,
    val pendingEndShiftId: String? = null,
    val isCollecting: Boolean = false,
    val status: TrackingStatus = TrackingStatus.IDLE,
    val lastUploadAt: String? = null,
    val statusBanner: String? = null,
    val errorMessage: String? = null,
    val isBusy: Boolean = false
)

/**
 * Process-wide singleton coordinating LinkCRM API state, persisted pending-end state,
 * serial live-only ping gating (30s stationary / 25m movement), and reconciliation.
 */
class TrackerRepository private constructor(context: Context) {

    companion object {
        private const val PREFS_NAME = "linkcrm_tracker_state"
        private const val KEY_BASE_URL = "base_url"
        private const val KEY_ACTIVE_SHIFT_ID = "active_shift_id"
        private const val KEY_PENDING_END_SHIFT_ID = "pending_end_shift_id"
        private const val KEY_LAST_UPLOAD_AT = "last_upload_at"

        private const val STATIONARY_INTERVAL_MS = 30_000L
        private const val MOVEMENT_THRESHOLD_METERS = 25f

        @Volatile
        private var instance: TrackerRepository? = null

        fun getInstance(context: Context): TrackerRepository =
            instance ?: synchronized(this) {
                instance ?: TrackerRepository(context.applicationContext).also { instance = it }
            }
    }

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val api = LinkCrmApiClient(appContext)

    @Volatile
    private var trackingSession: String? = null
    private val uploadMutex = Mutex()
    private var lastSentTimeMs: Long = 0L
    private var lastSentLocation: Location? = null
    @Volatile
    private var needsReconcileBeforePing: Boolean = false

    private val _uiState = MutableStateFlow(
        TrackerUiState(
            serverUrl = prefs.getString(KEY_BASE_URL, null)?.takeUnless { it == OLD_GATEWAY }
                ?: DEFAULT_GATEWAY,
            pendingEndShiftId = prefs.getString(KEY_PENDING_END_SHIFT_ID, null),
            lastUploadAt = prefs.getString(KEY_LAST_UPLOAD_AT, null)
        )
    )
    val uiState: StateFlow<TrackerUiState> = _uiState.asStateFlow()

    init {
        val gateway = api.configureBaseUrl(_uiState.value.serverUrl).getOrElse {
            api.configureBaseUrl(DEFAULT_GATEWAY).getOrThrow()
        }
        _uiState.update { it.copy(serverUrl = gateway) }
        if (_uiState.value.pendingEndShiftId != null) {
            _uiState.update {
                it.copy(
                    status = TrackingStatus.END_SHIFT_PENDING,
                    statusBanner = "End shift pending. Collection is stopped and will finish once online."
                )
            }
        }
    }

    fun updateServerUrl(url: String): Boolean {
        val result = api.configureBaseUrl(url)
        return if (result.isSuccess) {
            val normalized = result.getOrThrow()
            prefs.edit().putString(KEY_BASE_URL, normalized).apply()
            _uiState.update { it.copy(serverUrl = normalized, errorMessage = null) }
            true
        } else {
            _uiState.update { it.copy(errorMessage = result.exceptionOrNull()?.message) }
            false
        }
    }

    suspend fun checkExistingSession() {
        val session = api.sessionCookie()
        _uiState.update { it.copy(isBusy = true, errorMessage = null) }
        when (val res = api.getSession()) {
            is ApiResult.Success -> {
                _uiState.update {
                    it.copy(
                        isSignedIn = true,
                        employeeName = res.data.name,
                        employeeRole = res.data.role,
                        isBusy = false
                    )
                }
                reconcileShiftState()
            }
            is ApiResult.HttpError -> {
                if (res.code == 401) {
                    if (session != null && session == api.sessionCookie()) api.clearSessionCookies()
                    _uiState.update { it.copy(isSignedIn = false, isBusy = false) }
                } else {
                    _uiState.update { it.copy(isBusy = false, errorMessage = res.title) }
                }
            }
            is ApiResult.NetworkError -> {
                // Keep pending-end visible if offline on launch
                _uiState.update { it.copy(isBusy = false) }
            }
        }
    }

    suspend fun login(
        serverUrl: String,
        workspace: String,
        email: String,
        password: String,
        mfaCode: String?
    ) {
        if (!updateServerUrl(serverUrl)) return
        _uiState.update { it.copy(isBusy = true, errorMessage = null) }

        when (val res = api.login(workspace, email, password, mfaCode)) {
            is ApiResult.Success -> {
                _uiState.update {
                    it.copy(
                        isSignedIn = true,
                        mfaRequired = false,
                        employeeName = res.data.name,
                        employeeRole = res.data.role,
                        isBusy = false,
                        errorMessage = null
                    )
                }
                reconcileShiftState()
            }
            is ApiResult.HttpError -> {
                val needsMfa = res.code == 401 &&
                    res.title.equals("Authenticator code required", ignoreCase = true)
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        mfaRequired = needsMfa || it.mfaRequired,
                        errorMessage = if (needsMfa) "Enter your 6-digit authenticator code." else (res.detail ?: res.title)
                    )
                }
            }
            is ApiResult.NetworkError -> {
                _uiState.update { it.copy(isBusy = false, errorMessage = res.message) }
            }
        }
    }

    suspend fun logout() {
        LocationTrackingService.stop(appContext)
        runCatching { api.logout() }
        api.clearSessionCookies()
        clearPersistedShiftState()
        _uiState.update {
            TrackerUiState(serverUrl = it.serverUrl, isSignedIn = false)
        }
    }

    suspend fun reconcileShiftState(): ShiftInfo? {
        val pendingId = prefs.getString(KEY_PENDING_END_SHIFT_ID, null)
        when (val res = api.getTrackingMe()) {
            is ApiResult.Success -> {
                val serverShift = res.data.shift
                val lastTs = res.data.lastPing?.timestamp ?: _uiState.value.lastUploadAt
                if (lastTs != null) {
                    prefs.edit().putString(KEY_LAST_UPLOAD_AT, lastTs).apply()
                }

                // Handle pending offline End Shift safely: never end a different shift.
                if (pendingId != null) {
                    if (serverShift != null && serverShift.id == pendingId) {
                        completeEndShiftCall(lat = null, lng = null, expectedShiftId = pendingId)
                    } else {
                        // Original shift already ended or replaced; clear pending end without touching any other shift.
                        setPendingEndShiftId(null)
                        _uiState.update {
                            it.copy(
                                activeShift = serverShift,
                                pendingEndShiftId = null,
                                isCollecting = false,
                                lastUploadAt = lastTs,
                                status = TrackingStatus.IDLE,
                                statusBanner = "Previous shift is already closed."
                            )
                        }
                    }
                    return _uiState.value.activeShift
                }

                saveActiveShiftId(serverShift?.id)
                _uiState.update { state ->
                    val nextStatus = when {
                        serverShift == null && state.isCollecting -> TrackingStatus.SHIFT_ENDED_REMOTELY
                        serverShift == null -> TrackingStatus.IDLE
                        state.isCollecting -> TrackingStatus.ACTIVE
                        else -> TrackingStatus.IDLE
                    }
                    state.copy(
                        activeShift = serverShift,
                        lastUploadAt = lastTs,
                        status = nextStatus,
                        statusBanner = if (serverShift != null && !state.isCollecting) {
                            "Active shift found (${serverShift.dateIst ?: "today"}). Tap Resume Tracking to collect GPS."
                        } else state.statusBanner
                    )
                }
                if (serverShift == null) {
                    LocationTrackingService.stop(appContext)
                    setCollecting(false)
                }
                return serverShift
            }
            is ApiResult.HttpError -> {
                handleAuthOrAccessError(res.code, res.title)
                return null
            }
            is ApiResult.NetworkError -> {
                _uiState.update {
                    it.copy(
                        status = if (pendingId != null) TrackingStatus.END_SHIFT_PENDING else TrackingStatus.OFFLINE,
                        errorMessage = res.message
                    )
                }
                return null
            }
        }
    }

    /**
     * Called only after explicit employee tap on "Start Shift" and permission approval.
     */
    suspend fun startShift(initialLocation: Location?): Boolean {
        if (_uiState.value.pendingEndShiftId != null) {
            reconcileShiftState()
            if (_uiState.value.pendingEndShiftId != null) return false
        }

        _uiState.update { it.copy(isBusy = true, status = TrackingStatus.STARTING, errorMessage = null) }
        return when (val res = api.startShift(initialLocation?.latitude, initialLocation?.longitude)) {
            is ApiResult.Success -> {
                saveActiveShiftId(res.data.id)
                resetPingThrottle()
                _uiState.update {
                    it.copy(
                        activeShift = res.data,
                        isBusy = false,
                        status = TrackingStatus.ACTIVE,
                        statusBanner = "Shift active. Background tracking enabled."
                    )
                }
                true
            }
            is ApiResult.HttpError -> {
                _uiState.update { it.copy(isBusy = false) }
                when (res.code) {
                    409 -> {
                        // Already active for current IST day; reconcile before resuming.
                        val reconciled = reconcileShiftState()
                        reconciled != null
                    }
                    401, 403 -> {
                        handleAuthOrAccessError(res.code, res.title)
                        false
                    }
                    else -> {
                        _uiState.update { it.copy(status = TrackingStatus.IDLE, errorMessage = res.detail ?: res.title) }
                        false
                    }
                }
            }
            is ApiResult.NetworkError -> {
                _uiState.update { it.copy(isBusy = false) }
                if (res.isTimeout) {
                    // Timeout may have succeeded on the server; reconcile first.
                    val reconciled = reconcileShiftState()
                    if (reconciled != null) return true
                }
                _uiState.update { it.copy(status = TrackingStatus.OFFLINE, errorMessage = res.message) }
                false
            }
        }
    }

    /**
     * Called on explicit "Resume Tracking" tap. Reconciles with /api/v1/tracking/me first.
     */
    suspend fun prepareResumeTracking(): Boolean {
        _uiState.update { it.copy(isBusy = true, errorMessage = null) }
        val serverShift = reconcileShiftState()
        _uiState.update { it.copy(isBusy = false) }
        if (serverShift != null && _uiState.value.pendingEndShiftId == null) {
            resetPingThrottle()
            return true
        }
        return false
    }

    /**
     * Immediately halts collection and cancels pending uploads, even if offline or without GPS.
     */
    suspend fun endShiftImmediately(lastKnownLocation: Location?) {
        val currentShiftId = _uiState.value.activeShift?.id
            ?: prefs.getString(KEY_ACTIVE_SHIFT_ID, null)
            ?: _uiState.value.pendingEndShiftId

        // Stop native collection immediately before any network call.
        LocationTrackingService.stop(appContext)
        setCollecting(false)

        if (currentShiftId == null) {
            _uiState.update { it.copy(status = TrackingStatus.IDLE, statusBanner = "No active shift.") }
            return
        }

        // Persist pending-end immediately so app kills/restarts never lose it.
        setPendingEndShiftId(currentShiftId)
        _uiState.update {
            it.copy(
                isBusy = true,
                status = TrackingStatus.END_SHIFT_PENDING,
                statusBanner = "Ending shift..."
            )
        }

        completeEndShiftCall(
            lat = lastKnownLocation?.latitude,
            lng = lastKnownLocation?.longitude,
            expectedShiftId = currentShiftId
        )
    }

    private suspend fun completeEndShiftCall(lat: Double?, lng: Double?, expectedShiftId: String) {
        when (val res = api.endShift(lat, lng)) {
            is ApiResult.Success -> {
                clearPersistedShiftState()
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        activeShift = null,
                        pendingEndShiftId = null,
                        isCollecting = false,
                        status = TrackingStatus.IDLE,
                        statusBanner = "Shift ended.",
                        errorMessage = null
                    )
                }
            }
            is ApiResult.HttpError -> {
                _uiState.update { it.copy(isBusy = false) }
                when (res.code) {
                    401, 403 -> handleAuthOrAccessError(res.code, res.title)
                    404, 409 -> {
                        // Already ended on server
                        clearPersistedShiftState()
                        _uiState.update {
                            it.copy(
                                activeShift = null,
                                pendingEndShiftId = null,
                                status = TrackingStatus.IDLE,
                                statusBanner = "Shift already ended."
                            )
                        }
                    }
                    else -> {
                        _uiState.update {
                            it.copy(
                                status = TrackingStatus.END_SHIFT_PENDING,
                                statusBanner = "End shift pending",
                                errorMessage = res.detail ?: res.title
                            )
                        }
                    }
                }
            }
            is ApiResult.NetworkError -> {
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        pendingEndShiftId = expectedShiftId,
                        status = TrackingStatus.END_SHIFT_PENDING,
                        statusBanner = "End shift pending. Collection is off; will finish once online.",
                        errorMessage = res.message
                    )
                }
            }
        }
    }

    fun onNetworkRestored() {
        needsReconcileBeforePing = true
    }

    suspend fun handleReconnectIfPendingEnd() {
        if (prefs.getString(KEY_PENDING_END_SHIFT_ID, null) != null && api.sessionCookie() != null) {
            reconcileShiftState()
        }
    }

    /**
     * Serial, live-only GPS ping upload gated by 30s stationary or 25m movement.
     * Returns false if the foreground service should stop immediately.
     */
    suspend fun onFreshLocationFix(location: Location): Boolean {
        if (!_uiState.value.isCollecting || _uiState.value.pendingEndShiftId != null) {
            return false
        }

        val session = trackingSession
        if (session == null || session != api.sessionCookie()) {
            LocationTrackingService.stop(appContext)
            setCollecting(false)
            return false
        }

        val now = System.currentTimeMillis()
        val elapsed = now - lastSentTimeMs
        val movedMeters = lastSentLocation?.distanceTo(location) ?: Float.MAX_VALUE
        val shouldUpload = lastSentTimeMs == 0L ||
            elapsed >= STATIONARY_INTERVAL_MS ||
            movedMeters >= MOVEMENT_THRESHOLD_METERS

        if (!shouldUpload) return true

        // Non-blocking lock: if a ping is already in flight, drop older fixes and wait for a fresh fix.
        if (!uploadMutex.tryLock()) return true
        return try {
            val expectedShiftId = _uiState.value.activeShift?.id ?: prefs.getString(KEY_ACTIVE_SHIFT_ID, null)
            if (expectedShiftId == null) {
                return false
            }

            if (needsReconcileBeforePing) {
                val me = api.getTrackingMe()
                when (me) {
                    is ApiResult.Success -> {
                        if (me.data.shift?.id != expectedShiftId) {
                            stopDueToRemoteEnd()
                            return false
                        }
                        needsReconcileBeforePing = false
                    }
                    is ApiResult.HttpError -> {
                        handleAuthOrAccessError(me.code, me.title)
                        return false
                    }
                    is ApiResult.NetworkError -> {
                        _uiState.update {
                            it.copy(status = TrackingStatus.OFFLINE, statusBanner = "Offline. Waiting to reconnect...")
                        }
                        return true
                    }
                }
            }

            val accuracy = if (location.hasAccuracy()) location.accuracy.toDouble() else null
            val speed = if (location.hasSpeed()) location.speed.toDouble() else null

            when (val res = api.sendPing(location.latitude, location.longitude, accuracy, speed, session)) {
                is ApiResult.Success -> {
                    lastSentTimeMs = System.currentTimeMillis()
                    lastSentLocation = location
                    prefs.edit().putString(KEY_LAST_UPLOAD_AT, res.data.recordedAt).apply()
                    _uiState.update {
                        it.copy(
                            status = TrackingStatus.ACTIVE,
                            lastUploadAt = res.data.recordedAt,
                            statusBanner = "Tracking active",
                            errorMessage = null
                        )
                    }
                    true
                }
                is ApiResult.HttpError -> {
                    if (session != api.sessionCookie()) return false
                    when (res.code) {
                        401, 403 -> {
                            handleAuthOrAccessError(res.code, res.title)
                            false
                        }
                        409 -> {
                            // Shift absent or ended remotely; reconcile and stop if original shift is gone.
                            val me = api.getTrackingMe()
                            if (me is ApiResult.Success && me.data.shift?.id == expectedShiftId) {
                                true
                            } else {
                                stopDueToRemoteEnd()
                                false
                            }
                        }
                        else -> {
                            _uiState.update { it.copy(errorMessage = res.detail ?: res.title) }
                            true
                        }
                    }
                }
                is ApiResult.NetworkError -> {
                    needsReconcileBeforePing = true
                    _uiState.update {
                        it.copy(
                            status = TrackingStatus.OFFLINE,
                            statusBanner = "Offline. Will resume with a fresh GPS fix after reconnecting."
                        )
                    }
                    true
                }
            }
        } finally {
            uploadMutex.unlock()
        }
    }

    fun setCollecting(collecting: Boolean) {
        trackingSession = if (collecting) api.sessionCookie() else null
        _uiState.update {
            it.copy(
                isCollecting = collecting,
                status = if (collecting) TrackingStatus.ACTIVE else it.status
            )
        }
    }

    fun reportPermissionDenied() {
        _uiState.update {
            it.copy(
                status = TrackingStatus.PERMISSION_DENIED,
                statusBanner = "Location permission is required to track an active shift. You can still end your shift without GPS."
            )
        }
    }

    fun reportLocationDisabled() {
        _uiState.update {
            it.copy(
                status = TrackingStatus.LOCATION_DISABLED,
                statusBanner = "Device Location/GPS is turned off. Enable Location services to send updates, or End Shift without GPS."
            )
        }
    }

    private fun stopDueToRemoteEnd() {
        clearPersistedShiftState()
        _uiState.update {
            it.copy(
                activeShift = null,
                isCollecting = false,
                status = TrackingStatus.SHIFT_ENDED_REMOTELY,
                statusBanner = "Your shift was ended remotely. Tracking has stopped."
            )
        }
    }

    private fun handleAuthOrAccessError(code: Int, title: String?) {
        LocationTrackingService.stop(appContext)
        if (code == 401) {
            api.clearSessionCookies()
            _uiState.update {
                it.copy(
                    isSignedIn = false,
                    isCollecting = false,
                    status = TrackingStatus.SESSION_EXPIRED,
                    errorMessage = "Session expired. Please sign in again."
                )
            }
        } else if (code == 403) {
            _uiState.update {
                it.copy(
                    isCollecting = false,
                    status = TrackingStatus.ACCESS_UNAVAILABLE,
                    errorMessage = title ?: "Tracking access is unavailable for this account."
                )
            }
        }
    }

    private fun resetPingThrottle() {
        lastSentTimeMs = 0L
        lastSentLocation = null
        needsReconcileBeforePing = false
    }

    private fun saveActiveShiftId(id: String?) {
        prefs.edit().apply {
            if (id != null) putString(KEY_ACTIVE_SHIFT_ID, id) else remove(KEY_ACTIVE_SHIFT_ID)
        }.apply()
    }

    private fun setPendingEndShiftId(id: String?) {
        prefs.edit().apply {
            if (id != null) putString(KEY_PENDING_END_SHIFT_ID, id) else remove(KEY_PENDING_END_SHIFT_ID)
        }.apply()
    }

    private fun clearPersistedShiftState() {
        prefs.edit()
            .remove(KEY_ACTIVE_SHIFT_ID)
            .remove(KEY_PENDING_END_SHIFT_ID)
            .apply()
    }
}