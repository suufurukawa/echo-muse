package jp.nuits.echomuse.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.AudioRecord
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Surface
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import jp.nuits.echomuse.audio.AndroidMic24kCapture
import jp.nuits.echomuse.audio.AndroidPcm24kTrack
import jp.nuits.echomuse.audio.PlaybackSpeed
import jp.nuits.echomuse.audio.EarconPlayer
import jp.nuits.echomuse.ble.AndroidBlePairingServer
import jp.nuits.echomuse.protocol.AuthRejectionGate
import jp.nuits.echomuse.protocol.AvatarAssets
import jp.nuits.echomuse.protocol.AvatarSync
import jp.nuits.echomuse.protocol.CallSilenceTimer
import jp.nuits.echomuse.protocol.DeviceDescription
import jp.nuits.echomuse.protocol.GadgetIdentity
import jp.nuits.echomuse.protocol.GadgetStateStore
import jp.nuits.echomuse.protocol.LinkOutcome
import jp.nuits.echomuse.protocol.LinkSession
import jp.nuits.echomuse.protocol.WakeGate
import jp.nuits.echomuse.protocol.RotationGate
import jp.nuits.echomuse.protocol.MuseApi
import jp.nuits.echomuse.protocol.MuseVmEntry
import jp.nuits.echomuse.protocol.NoiseHeader
import jp.nuits.echomuse.protocol.RealtimeVoiceCall
import jp.nuits.echomuse.protocol.SavedPairing
import jp.nuits.echomuse.protocol.ServerHosts
import jp.nuits.echomuse.protocol.VoiceCallEvent
import jp.nuits.echomuse.protocol.VoicePcmSource
import jp.nuits.echomuse.rtc.RealtimeVideoCall
import jp.nuits.echomuse.rtc.VideoCallEvent
import jp.nuits.echomuse.video.AndroidH264SurfaceDecoder
import jp.nuits.echomuse.ui.MainActivity
import jp.nuits.echomuse.wakeword.PreRollFrameBuffer
import jp.nuits.echomuse.wakeword.WakeSensitivity
import jp.nuits.echomuse.wakeword.WakeWordDetector
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.LocalDateTime
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

enum class ScreenStage {
    SETUP,
    STANDBY,
    CALL,
}

enum class CallPhase {
    IDLE,
    CONNECTING,
    WAKING_VM,
    LISTENING,
    THINKING,
    SPEAKING,
}

enum class ErrorSeverity {
    NONE,
    NETWORK_WARNING,
    AUTH_REQUIRED,
}

data class EchoMuseUiState(
    val initialized: Boolean = false,
    val hasMicPermission: Boolean = false,
    val bleName: String = "MuseGadget------",
    val nodeId: String = "gadget-------",
    val hasSdkToken: Boolean = false,
    val sdkTokenFingerprint: String = "未設定",
    val sdkTokenMasked: String = "",
    val isPaired: Boolean = false,
    val pairedOwnerKey: String = "",
    val pairedUsername: String = "",
    val museName: String = "Muse",
    val linkConnected: Boolean = false,
    val suspendedVmId: String? = null,
    val linkStatusText: String = "未ペアリング",
    val pairingWindowOpen: Boolean = false,
    val pairingRemainingSec: Int = 0,
    val pairingStatusText: String = "",
    val wakeWordEnabled: Boolean = true,
    val wakeSensitivity: WakeSensitivity = WakeSensitivity.DEFAULT,
    val playbackSpeed: Float = 1.0f,
    val wakeListeningActive: Boolean = false,
    val hardwareMicMuted: Boolean = false,
    val micRms: Int = 0,
    val lastWakeScore: Float = 0f,
    val callPhase: CallPhase = CallPhase.IDLE,
    val transcriptText: String = "",
    val hangupSeconds: Int = 0,
    val pinnedNotice: String = "",
    val nightDimEnabled: Boolean = false,
    // Build #9: registered-phone presence lock, power save, scheduled night mode.
    val phoneRegistered: Boolean = false,
    val registeredPhoneName: String = "",
    val phoneConnected: Boolean = false,
    val idlePowerSave: Boolean = false,
    val idleTimeoutMin: Int = 10,
    val nightModeActive: Boolean = false,
    val nightStartMin: Int = 23 * 60,
    val nightEndMin: Int = 7 * 60,
    val nightScreenBlack: Boolean = false,
    val nightMemoRecording: Boolean = false,
    val nightMemoNotice: Boolean = false,
    val pendingNightMemoCount: Int = 0,
    // Build #10: grace after registration, night tap wake override.
    val phoneLockGraceActive: Boolean = false,
    val nightWakeOverride: Boolean = false,
    val videoCallEnabled: Boolean = false,
    val avatarAssets: AvatarAssets = AvatarAssets(),
    val liveVideoActive: Boolean = false,
    val liveVideoWidth: Int = 0,
    val liveVideoHeight: Int = 0,
    val videoTransport: String = "",
    val errorSeverity: ErrorSeverity = ErrorSeverity.NONE,
    val errorMessage: String = "",
    val setupOverrideStep: Int? = null, // null = automatic, 1 = Token step, 2 = BLE Pairing step
    val postHangupGuardUntilElapsedMs: Long = 0L,
) {
    internal fun observeVm(owner: String, vmId: String, suspended: Boolean): EchoMuseUiState {
        if (!isPaired || pairedOwnerKey != owner || linkConnected) return this
        // Keep the notice until the control link registers, even if the VM is already starting.
        if (suspendedVmId == vmId) return this
        if (!suspended) return copy(suspendedVmId = null)
        return copy(suspendedVmId = vmId, errorSeverity = ErrorSeverity.NONE, errorMessage = "")
    }

    val effectiveStage: ScreenStage
        get() = when {
            callPhase != CallPhase.IDLE -> ScreenStage.CALL
            setupOverrideStep != null -> ScreenStage.SETUP
            !hasSdkToken || !isPaired -> ScreenStage.SETUP
            else -> ScreenStage.STANDBY
        }

    val effectiveSetupStep: Int
        get() = setupOverrideStep ?: if (!hasSdkToken) 1 else if (!isPaired) 2 else 3

    /** True when a registered phone is required but not connected. */
    val phoneLockActive: Boolean
        get() = phoneRegistered && !phoneConnected

    /** Settings may only change while the registered phone is connected
     *  (or before any phone has been registered, for first-time setup). */
    val settingsLocked: Boolean
        get() = phoneLockActive && !phoneLockGraceActive
}

@SuppressLint("StaticFieldLeak")
object EchoMuseRuntime {
    private const val TAG = "EchoMuse"
    private val runtimeExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e(TAG, "Unhandled background coroutine exception", throwable)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + runtimeExceptionHandler)
    private val _state = MutableStateFlow(EchoMuseUiState())
    val state: StateFlow<EchoMuseUiState> = _state.asStateFlow()
    internal val commandPermissions = CommandPermissions()

    private var appContext: Context? = null
    private var store: GadgetStateStore? = null
    private var bleServer: AndroidBlePairingServer? = null
    private var pairingCountdownJob: Job? = null
    private data class OwnedControlSession(
        val ownerKey: String,
        val session: LinkSession,
    )

    private var linkLoopJob: Job? = null
    private var linkStopDeferred: CompletableDeferred<Unit>? = null
    private val activeControlLink = AtomicReference<OwnedControlSession?>(null)
    @Volatile
    private var activeLinkOwnerKey: String = ""
    @Volatile
    private var avatarSyncOwnerKey: String = ""
    private var tokenRotateJob: Job? = null
    private var audioLoopJob: Job? = null

    private val callLock = Any()
    private var nextCallGen: Long = 0L
    @Volatile
    private var activeCallGen: Long = 0L
    @Volatile
    private var activeCallOwnerKey: String = ""
    private var activeCallJob: Job? = null
    private var activeCallTrack: AndroidPcm24kTrack? = null

    private data class PendingEndCall(
        val ownerKey: String,
        val callId: String,
        val bodyBytes: ByteArray,
        val createdAtElapsedMs: Long,
        var attempts: Int = 0,
    )
    private val pendingEndCallsLock = Any()
    private val pendingEndCalls = ArrayDeque<PendingEndCall>()
    private val endCallFlushMutex = Mutex()

    private data class CachedVmTarget(
        val ownerKey: String,
        val vmId: String,
        val vmAuthToken: String,
        val noiseHost: String,
        val apiRoot: String,
        val cachedAtElapsedMs: Long,
    )

    private class PrewarmedVoiceLink(
        val target: CachedVmTarget,
        val session: LinkSession,
        val stopSignal: CompletableDeferred<Unit>,
        val job: Job,
        val createdAtElapsedMs: Long,
    )

    private const val VM_CACHE_MAX_AGE_MS = 25 * 60_000L
    private const val PREWARM_MAX_AGE_MS = 25 * 60_000L
    private const val POST_HANGUP_GUARD_MS = 1_000L
    private const val WAKE_CHIME_MUTE_MS = 340L
    private const val READY_CHIME_MUTE_MS = 190L
    private const val PENDING_END_CALL_TTL_MS = 10 * 60_000L
    private const val AVATAR_SYNC_INTERVAL_MS = 10_000L
    private const val CALL_AVATAR_SYNC_INTERVAL_MS = 2_000L

    private val prewarmLock = Any()
    @Volatile
    private var cachedVmTarget: CachedVmTarget? = null
    private var prewarmedVoiceLink: PrewarmedVoiceLink? = null
    private var prewarmLauncherJob: Job? = null

    @Volatile
    private var currentVoiceCall: RealtimeVoiceCall? = null
    @Volatile
    private var currentVideoCall: RealtimeVideoCall? = null
    private var avatarSyncJob: Job? = null
    private var avatarSyncLoopJob: Job? = null
    private val h264Decoder = AndroidH264SurfaceDecoder(
        onFirstFrameRendered = { w, h ->
            Log.i(TAG, "First live H.264 character frame rendered (${w}x${h})")
            _state.update { s ->
                if (isCallActive && s.callPhase != CallPhase.IDLE) {
                    s.copy(liveVideoActive = true, liveVideoWidth = w, liveVideoHeight = h)
                } else s
            }
        },
        onVideoSizeChanged = { w, h ->
            _state.update { s ->
                if (isCallActive && s.callPhase != CallPhase.IDLE) {
                    s.copy(liveVideoWidth = w, liveVideoHeight = h)
                } else s
            }
        },
    )
    private val preRollBuffer = PreRollFrameBuffer()
    private val detectorResetRequested = AtomicBoolean(false)

    // ---- Build #9: phone presence lock / power save / night mode / night memo ----
    @Volatile
    private var registeredPhoneAddress: String = ""
    @Volatile
    private var lastActivityElapsedMs: Long = SystemClock.elapsedRealtime()
    private var presenceLoopJob: Job? = null
    private var aclReceiver: BroadcastReceiver? = null
    private var nightVolumeSaved: Int = -1
    private var memoDeliveryInProgress: Boolean = false
        set(value) {
            field = value
            // Build #10: night memo delivery must not play the reply aloud.
            jp.nuits.echomuse.audio.SilentPlayback.enabled = value
        }
    @Volatile
    private var phoneLockGraceUntilElapsedMs: Long = 0L

    // Build #11: last ACL connect/disconnect event for the registered
    // phone. getConnectedDevices() (including A2DP sink / AVRCP) did not
    // report the phone on the real device, so once an ACL event has been
    // seen it is authoritative and polling must not overwrite it.
    @Volatile
    private var aclPhoneConnected: Boolean? = null

    // Build #14: side-chat destinations + Bluetooth profile proxies.
    @Volatile
    private var activeCallChatName: String = ChatTargets.MAIN
    private val btProfileProxies = mutableMapOf<Int, BluetoothProfile>()
    private var btProxyRequested = false
    @Volatile
    private var lastBtReconnectAttemptMs: Long = 0L

    // Build #16: public-API phone link via RFCOMM.
    // Build #14 called the hidden BluetoothProfile.connect() via
    // reflection; the device denied it. Build #15 held a GATT link over
    // BR/EDR; on the real device every attempt failed with status 133
    // and the ACL still dropped seconds after connecting, so the GATT
    // retries themselves may have been disturbing the link.
    // Instead: no GATT at all. Open an RFCOMM socket (public API) to a
    // service the phone offers and hold it open; a held socket keeps
    // the ACL up. Candidates are tried in order and every step is
    // logged, so if this still fails the next log shows exactly which
    // services the phone offers (SDP UUIDs), the A2DP-sink/AVRCP
    // profile states, and the ACL disconnect extras.
    @Volatile
    private var phoneSocket: BluetoothSocket? = null
    @Volatile
    private var phoneSocketAddress: String = ""
    @Volatile
    private var phoneSocketConnected: Boolean = false
    @Volatile
    private var phoneSocketAttempting: Boolean = false
    @Volatile
    private var phoneSdpRequestedMs: Long = 0L
    private var lastMemoDeliveryAttemptElapsedMs: Long = 0L

    // Night memo capture state (guarded by memoLock).
    private val memoLock = Any()
    private var memoBuffer: ByteArrayOutputStream? = null
    private var memoStartedElapsedMs: Long = 0L
    private var memoLastLoudElapsedMs: Long = 0L
    private var memoHeardSpeech: Boolean = false

    private fun prefs() = appContext?.getSharedPreferences("echo_muse", Context.MODE_PRIVATE)

    /** Build #10: tapping the night screen returns to standby; memo
     *  recording at night starts only from "Hey Muse". */
    fun wakeFromNightTap() {
        _state.update { it.copy(nightWakeOverride = true) }
        // Build #11: after a night tap wake, normal conversation is allowed
        // and the night volume mute is lifted until the override expires.
        applyNightVolume(false)
        noteUserActivity()
    }

    fun noteUserActivity() {
        lastActivityElapsedMs = SystemClock.elapsedRealtime()
        if (_state.value.idlePowerSave) {
            _state.update { it.copy(idlePowerSave = false) }
        }
    }

    private fun loadBuild9Settings(ctx: Context) {
        val prefs = ctx.getSharedPreferences("echo_muse", Context.MODE_PRIVATE)
        registeredPhoneAddress = prefs.getString("registered_phone_address", "") ?: ""
        val phoneName = prefs.getString("registered_phone_name", "") ?: ""
        _state.update {
            it.copy(
                phoneRegistered = registeredPhoneAddress.isNotEmpty(),
                registeredPhoneName = phoneName,
                idleTimeoutMin = prefs.getInt("idle_timeout_min", 10),
                nightStartMin = prefs.getInt("night_start_min", 23 * 60),
                nightEndMin = prefs.getInt("night_end_min", 7 * 60),
                nightScreenBlack = prefs.getBoolean("night_screen_black", false),
                pendingNightMemoCount = nightMemoFiles().size,
            )
        }
    }

    /** Bonded Bluetooth devices the user can register as their phone. */
    fun bondedBluetoothDevices(): List<Pair<String, String>> {
        val ctx = appContext ?: return emptyList()
        return try {
            val manager = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val adapter = manager?.adapter ?: return emptyList()
            @Suppress("MissingPermission")
            adapter.bondedDevices.orEmpty().map { device ->
                @Suppress("MissingPermission")
                val name = try { device.name } catch (_: Exception) { null }
                (name?.takeIf { it.isNotBlank() } ?: "Bluetoothデバイス") to device.address
            }.sortedBy { it.first }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun registerPhone(name: String, address: String) {
        if (_state.value.settingsLocked) return
        registeredPhoneAddress = address
        aclPhoneConnected = null
        if (phoneSocketAddress != address) closePhoneSocket()
        prefs()?.edit()
            ?.putString("registered_phone_address", address)
            ?.putString("registered_phone_name", name)
            ?.apply()
        // Build #10 safety: for 10 minutes after registration (or until the
        // phone is first detected as connected), settings stay unlocked and
        // the power-save screen does not take over, so a detection failure
        // cannot lock the user out.
        phoneLockGraceUntilElapsedMs = SystemClock.elapsedRealtime() + 10 * 60_000L
        _state.update {
            it.copy(
                phoneRegistered = true, registeredPhoneName = name,
                phoneConnected = false, phoneLockGraceActive = true,
            )
        }
        refreshPhoneConnection()
        noteUserActivity()
    }

    /** Clears the phone registration. Callable from settings (only while the
     *  registered phone is connected) and from ADB via AdminCommandReceiver. */
    fun clearPhoneRegistration() {
        registeredPhoneAddress = ""
        aclPhoneConnected = null
        closePhoneSocket()
        prefs()?.edit()
            ?.remove("registered_phone_address")
            ?.remove("registered_phone_name")
            ?.apply()
        phoneLockGraceUntilElapsedMs = 0L
        _state.update {
            it.copy(
                phoneRegistered = false, registeredPhoneName = "",
                phoneConnected = false, phoneLockGraceActive = false,
            )
        }
        noteUserActivity()
    }

    fun setIdleTimeoutMin(minutes: Int) {
        if (_state.value.settingsLocked) return
        val value = minutes.coerceIn(0, 120) // 0 = never (build #10)
        prefs()?.edit()?.putInt("idle_timeout_min", value)?.apply()
        _state.update { it.copy(idleTimeoutMin = value) }
        noteUserActivity()
    }

    fun setNightStartMin(minutes: Int) {
        if (_state.value.settingsLocked) return
        val value = ((minutes % (24 * 60)) + 24 * 60) % (24 * 60)
        prefs()?.edit()?.putInt("night_start_min", value)?.apply()
        _state.update { it.copy(nightStartMin = value) }
        noteUserActivity()
        evaluatePresenceAndModes()
    }

    fun setNightEndMin(minutes: Int) {
        if (_state.value.settingsLocked) return
        val value = ((minutes % (24 * 60)) + 24 * 60) % (24 * 60)
        prefs()?.edit()?.putInt("night_end_min", value)?.apply()
        _state.update { it.copy(nightEndMin = value) }
        noteUserActivity()
        evaluatePresenceAndModes()
    }

    fun setNightScreenBlack(black: Boolean) {
        if (_state.value.settingsLocked) return
        prefs()?.edit()?.putBoolean("night_screen_black", black)?.apply()
        _state.update { it.copy(nightScreenBlack = black) }
        noteUserActivity()
    }

    private fun isRegisteredPhoneConnected(): Boolean {
        val address = registeredPhoneAddress
        if (address.isEmpty()) return false
        // Build #11: an ACL event, once seen, decides. Polling below must
        // not flip an ACL-confirmed connection back to disconnected.
        // Build #16: a held RFCOMM socket to the phone means the ACL
        // is up, even if an ACL broadcast was missed.
        if (phoneSocketConnected && phoneSocketAddress == address) return true
        aclPhoneConnected?.let { return it }
        val ctx = appContext ?: return false
        return try {
            val manager = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
                ?: return false
            val profiles = intArrayOf(
                BluetoothProfile.A2DP,
                BluetoothProfile.HEADSET,
                BluetoothProfile.HID_DEVICE,
                BluetoothProfile.GATT,
                11, // A2DP_SINK (build #10: phone connects as A2DP sink)
                12, // AVRCP_CONTROLLER (build #10)
            )
            profiles.any { profile ->
                try {
                    @Suppress("MissingPermission")
                    manager.getConnectedDevices(profile).any { it.address == address }
                } catch (_: Exception) {
                    false
                }
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun refreshPhoneConnection() {
        if (registeredPhoneAddress.isEmpty()) return
        val connected = isRegisteredPhoneConnected()
        if (_state.value.phoneConnected != connected) {
            Log.i(TAG, "Registered phone connected=$connected")
            _state.update { it.copy(phoneConnected = connected) }
            if (connected) {
                phoneLockGraceUntilElapsedMs = 0L
                if (_state.value.phoneLockGraceActive) {
                    _state.update { it.copy(phoneLockGraceActive = false) }
                }
                noteUserActivity()
            }
        }
    }

    private fun registerAclReceiver(ctx: Context) {
        if (aclReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val device: BluetoothDevice? =
                    intent?.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                if (intent?.action == BluetoothDevice.ACTION_UUID &&
                    device?.address == registeredPhoneAddress
                ) {
                    // Build #16 diagnostics: fresh SDP result.
                    @Suppress("DEPRECATION")
                    val uuids = intent.getParcelableArrayExtra(BluetoothDevice.EXTRA_UUID)
                        ?.joinToString(",") { it.toString() }
                    Log.i(TAG, "Registered phone SDP uuids=[$uuids]")
                    return
                }
                if (device?.address != null && device.address == registeredPhoneAddress) {
                    // Build #11: trust the ACL event itself. The profile
                    // re-check used before never reported the phone as
                    // connected on the real device.
                    val connected =
                        intent?.action == BluetoothDevice.ACTION_ACL_CONNECTED
                    aclPhoneConnected = connected
                    // Build #16 diagnostics: dump every extra (a hidden
                    // disconnect reason, if present, shows up here).
                    val extras = intent?.extras?.keySet()?.joinToString(",") { key ->
                        "$key=${intent.extras?.get(key)}"
                    }
                    Log.i(TAG, "Registered phone ACL connected=$connected extras=[$extras]")
                    if (_state.value.phoneConnected != connected) {
                        _state.update { it.copy(phoneConnected = connected) }
                    }
                    if (connected) {
                        phoneLockGraceUntilElapsedMs = 0L
                        if (_state.value.phoneLockGraceActive) {
                            _state.update { it.copy(phoneLockGraceActive = false) }
                        }
                        noteUserActivity()
                    } else {
                        // Try to bring the link back right away instead of
                        // waiting for the next presence tick.
                        lastBtReconnectAttemptMs = 0L
                        maintainPhoneBluetooth()
                    }
                }
            }
        }
        try {
            val filter = IntentFilter().apply {
                addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
                addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
                addAction(BluetoothDevice.ACTION_UUID)
            }
            ctx.registerReceiver(receiver, filter)
            aclReceiver = receiver
        } catch (_: Exception) {
        }
    }

    private fun isNightNow(now: LocalDateTime = LocalDateTime.now()): Boolean {
        val start = _state.value.nightStartMin
        val end = _state.value.nightEndMin
        if (start == end) return false
        val minute = now.hour * 60 + now.minute
        return if (start < end) {
            minute in start until end
        } else {
            minute >= start || minute < end
        }
    }

    private fun applyNightVolume(night: Boolean) {
        val ctx = appContext ?: return
        try {
            val audio = ctx.getSystemService(AudioManager::class.java) ?: return
            if (night) {
                if (nightVolumeSaved < 0) {
                    nightVolumeSaved = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                }
                audio.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
            } else if (nightVolumeSaved >= 0) {
                audio.setStreamVolume(AudioManager.STREAM_MUSIC, nightVolumeSaved, 0)
                nightVolumeSaved = -1
            }
        } catch (_: Exception) {
        }
    }

    // Build #14/#16: keep A2DP-sink / AVRCP-controller profile proxies
    // open and hold a public-API RFCOMM socket to the phone so the ACL
    // stays up and reconnects by itself. Before this, the app only
    // detected the phone; with no profile held open the phone dropped
    // the connection again right after connecting.
    private fun maintainPhoneBluetooth() {
        val address = registeredPhoneAddress
        if (address.isEmpty()) return
        val ctx = appContext ?: return
        try {
            val manager = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
                ?: return
            val adapter = manager.adapter ?: return
            if (!adapter.isEnabled) return
            if (!btProxyRequested) {
                btProxyRequested = true
                for (profile in intArrayOf(11, 12)) { // A2DP_SINK, AVRCP_CONTROLLER
                    try {
                        adapter.getProfileProxy(ctx, object : BluetoothProfile.ServiceListener {
                            override fun onServiceConnected(p: Int, proxy: BluetoothProfile) {
                                synchronized(btProfileProxies) { btProfileProxies[p] = proxy }
                                Log.i(TAG, "Bluetooth profile proxy connected: $p")
                            }
                            override fun onServiceDisconnected(p: Int) {
                                synchronized(btProfileProxies) { btProfileProxies.remove(p) }
                                btProxyRequested = false
                            }
                        }, profile)
                    } catch (_: Exception) {
                    }
                }
            }
            @Suppress("MissingPermission")
            val device = adapter.getRemoteDevice(address)
            if (phoneSocketConnected && phoneSocketAddress == address) return
            if (phoneSocketAttempting) return
            val now = SystemClock.elapsedRealtime()
            if (now - lastBtReconnectAttemptMs < 30_000L) return
            lastBtReconnectAttemptMs = now
            // Diagnostics (build #16): bond state, device type, cached
            // SDP UUIDs, and profile connection states. These decide
            // which RFCOMM service can hold the link.
            try {
                @Suppress("MissingPermission")
                val uuids = device.uuids?.joinToString(",") { it.uuid.toString() }
                @Suppress("MissingPermission")
                Log.i(
                    TAG,
                    "Phone BT diag bond=${device.bondState} type=${device.type} " +
                        "uuids=[$uuids]",
                )
            } catch (e: Exception) {
                Log.w(TAG, "Phone BT diag failed: ${e.message}")
            }
            synchronized(btProfileProxies) {
                for ((profile, proxy) in btProfileProxies) {
                    try {
                        @Suppress("MissingPermission")
                        Log.i(
                            TAG,
                            "Phone BT profile $profile state=" +
                                "${proxy.getConnectionState(device)} connected=" +
                                "${proxy.connectedDevices.map { it.address }}",
                        )
                    } catch (e: Exception) {
                        Log.w(TAG, "Phone BT profile $profile diag failed: ${e.message}")
                    }
                }
            }
            // Refresh the SDP cache at most every 10 minutes; the result
            // arrives as ACTION_UUID and is logged by the ACL receiver
            // path below via a one-shot receiver.
            if (now - phoneSdpRequestedMs > 10 * 60_000L) {
                phoneSdpRequestedMs = now
                try {
                    @Suppress("MissingPermission")
                    val ok = device.fetchUuidsWithSdp()
                    Log.i(TAG, "Phone fetchUuidsWithSdp: $ok")
                } catch (e: Exception) {
                    Log.w(TAG, "Phone fetchUuidsWithSdp failed: ${e.message}")
                }
            }
            try {
                @Suppress("MissingPermission")
                if (device.bondState != BluetoothDevice.BOND_BONDED) {
                    @Suppress("MissingPermission")
                    val ok = device.createBond()
                    Log.i(TAG, "Phone createBond attempt: $ok")
                    return
                }
            } catch (_: Exception) {
            }
            phoneSocketAttempting = true
            Thread({
                try {
                    connectPhoneSocket(device, address)
                } finally {
                    phoneSocketAttempting = false
                }
            }, "echo-muse-phone-bt").apply { isDaemon = true }.start()
        } catch (_: Exception) {
        }
    }

    /** Build #16: try RFCOMM services in order until one connects, then
     *  hold the socket open. Runs on a background thread (connect blocks). */
    private fun connectPhoneSocket(device: BluetoothDevice, address: String) {
        // SPP first (harmless if present), then OBEX Object Push, then
        // Hands-Free Audio Gateway. PBAP is deliberately excluded: it
        // can prompt the phone for contact access.
        val candidates = listOf(
            "SPP" to UUID.fromString("00001101-0000-1000-8000-00805f9b34fb"),
            "OPP" to UUID.fromString("00001105-0000-1000-8000-00805f9b34fb"),
            "HFP-AG" to UUID.fromString("0000111f-0000-1000-8000-00805f9b34fb"),
        )
        for ((name, uuid) in candidates) {
            if (registeredPhoneAddress != address) return
            var socket: BluetoothSocket? = null
            try {
                @Suppress("MissingPermission")
                socket = device.createRfcommSocketToServiceRecord(uuid)
                Log.i(TAG, "Phone RFCOMM $name connecting")
                @Suppress("MissingPermission")
                socket.connect()
                phoneSocket = socket
                phoneSocketAddress = address
                phoneSocketConnected = true
                aclPhoneConnected = true
                Log.i(TAG, "Phone RFCOMM $name connected; holding socket")
                if (!_state.value.phoneConnected) {
                    _state.update { it.copy(phoneConnected = true) }
                }
                phoneLockGraceUntilElapsedMs = 0L
                if (_state.value.phoneLockGraceActive) {
                    _state.update { it.copy(phoneLockGraceActive = false) }
                }
                noteUserActivity()
                // Hold: block reading until the phone closes the socket.
                try {
                    val input = socket.inputStream
                    val buffer = ByteArray(256)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        Log.i(TAG, "Phone RFCOMM $name read $read bytes")
                    }
                    Log.i(TAG, "Phone RFCOMM $name closed by phone")
                } catch (e: Exception) {
                    Log.i(TAG, "Phone RFCOMM $name read ended: ${e.message}")
                }
                return
            } catch (e: Exception) {
                Log.i(TAG, "Phone RFCOMM $name failed: ${e.message}")
                try { socket?.close() } catch (_: Exception) {}
            } finally {
                if (phoneSocket === socket) {
                    phoneSocket = null
                    phoneSocketConnected = false
                    try { socket?.close() } catch (_: Exception) {}
                    // Link lost: retry soon instead of waiting 30 s.
                    lastBtReconnectAttemptMs = 0L
                }
            }
        }
        Log.i(TAG, "Phone RFCOMM: no candidate service connected")
    }

    /** Build #16: drop the RFCOMM socket when registration is cleared. */
    private fun closePhoneSocket() {
        try { phoneSocket?.close() } catch (_: Exception) {}
        phoneSocket = null
        phoneSocketAddress = ""
        phoneSocketConnected = false
    }

    private fun evaluatePresenceAndModes() {
        maintainPhoneBluetooth()
        refreshPhoneConnection()
        if (_state.value.phoneLockGraceActive &&
            SystemClock.elapsedRealtime() >= phoneLockGraceUntilElapsedMs
        ) {
            _state.update { it.copy(phoneLockGraceActive = false) }
        }
        if (_state.value.nightWakeOverride) {
            val wakeMin = _state.value.idleTimeoutMin.takeIf { it > 0 } ?: 10
            if (!_state.value.nightModeActive ||
                SystemClock.elapsedRealtime() - lastActivityElapsedMs >= wakeMin * 60_000L
            ) {
                _state.update { it.copy(nightWakeOverride = false) }
                // Build #11: back to night mode (mute) after idle timeout.
                if (_state.value.nightModeActive) applyNightVolume(true)
            }
        }
        val st = _state.value
        val night = isNightNow()
        if (night != st.nightModeActive) {
            Log.i(TAG, "Night mode active=$night")
            _state.update { it.copy(nightModeActive = night) }
            applyNightVolume(night && !_state.value.nightWakeOverride)
            if (night) {
                // Entering night mode counts as inactivity for the power-save screen.
                lastActivityElapsedMs = SystemClock.elapsedRealtime() -
                    (st.idleTimeoutMin.takeIf { it > 0 } ?: 10) * 60_000L
            } else {
                noteUserActivity()
                maybeDeliverNightMemos()
            }
        }
        val idle = !isCallActive &&
            !_state.value.nightMemoRecording &&
            _state.value.idleTimeoutMin > 0 &&
            SystemClock.elapsedRealtime() - lastActivityElapsedMs >=
            _state.value.idleTimeoutMin * 60_000L
        if (idle != _state.value.idlePowerSave) {
            _state.update { it.copy(idlePowerSave = idle) }
        }
        if (!night) {
            maybeDeliverNightMemos()
        }
    }

    private fun ensurePresenceLoop() {
        if (presenceLoopJob?.isActive == true) return
        presenceLoopJob = scope.launch {
            while (isActive) {
                try {
                    evaluatePresenceAndModes()
                } catch (_: Exception) {
                }
                delay(5_000L)
            }
        }
    }

    // ---- Night memo ----

    private fun nightMemoDir(): File? {
        val ctx = appContext ?: return null
        return File(ctx.filesDir, "night_memos").apply { mkdirs() }
    }

    private fun nightMemoFiles(): List<File> {
        val dir = nightMemoDir() ?: return emptyList()
        return dir.listFiles { f -> f.isFile && f.name.endsWith(".pcm") }
            ?.sortedBy { it.name } ?: emptyList()
    }

    /** Starts local memo recording (night mode). No voice reply is played. */
    fun startNightMemoRecording() {
        if (_state.value.nightMemoRecording || isCallActive) return
        synchronized(memoLock) {
            memoBuffer = ByteArrayOutputStream()
            memoStartedElapsedMs = SystemClock.elapsedRealtime()
            memoLastLoudElapsedMs = memoStartedElapsedMs
            memoHeardSpeech = false
        }
        detectorResetRequested.set(true)
        _state.update { it.copy(nightMemoRecording = true, nightMemoNotice = false) }
        Log.i(TAG, "Night memo recording started")
    }

    private fun onMemoFrame(pcmBytes: ByteArray, rms: Int, nowElapsed: Long) {
        var shouldFinish = false
        synchronized(memoLock) {
            val buffer = memoBuffer ?: return
            buffer.write(pcmBytes)
            if (rms >= 350) {
                memoHeardSpeech = true
                memoLastLoudElapsedMs = nowElapsed
            }
            val elapsed = nowElapsed - memoStartedElapsedMs
            val silenceMs = nowElapsed - memoLastLoudElapsedMs
            shouldFinish = elapsed >= 60_000L ||
                (memoHeardSpeech && silenceMs >= 2_500L) ||
                (!memoHeardSpeech && elapsed >= 10_000L)
        }
        if (shouldFinish) finishNightMemoRecording()
    }

    private fun finishNightMemoRecording() {
        val bytes: ByteArray
        val heard: Boolean
        synchronized(memoLock) {
            bytes = memoBuffer?.toByteArray() ?: ByteArray(0)
            heard = memoHeardSpeech
            memoBuffer = null
        }
        var saved = false
        if (heard && bytes.isNotEmpty()) {
            try {
                val dir = nightMemoDir()
                if (dir != null) {
                    val name = "memo_" + System.currentTimeMillis() + ".pcm"
                    File(dir, name).writeBytes(bytes)
                    saved = true
                }
            } catch (e: Exception) {
                Log.w(TAG, "Night memo save failed: ${e.message}")
            }
        }
        Log.i(TAG, "Night memo recording finished saved=$saved bytes=${bytes.size}")
        _state.update {
            it.copy(
                nightMemoRecording = false,
                nightMemoNotice = saved,
                pendingNightMemoCount = nightMemoFiles().size,
            )
        }
        if (saved) {
            scope.launch {
                delay(6_000L)
                _state.update { it.copy(nightMemoNotice = false) }
            }
        }
        noteUserActivity()
    }

    /**
     * Delivers saved night memos after night mode ends (default 07:00) by
     * starting a voice call whose input is the recorded PCM instead of the
     * microphone. Muse hears the memo as the user's utterance and replies
     * aloud, which serves as the morning report. Files are deleted only
     * after the memo audio has been fully sent in a connected call.
     */
    private fun maybeDeliverNightMemos() {
        if (memoDeliveryInProgress || isCallActive) return
        if (_state.value.nightModeActive) return
        val files = nightMemoFiles()
        if (files.isEmpty()) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastMemoDeliveryAttemptElapsedMs < 10 * 60_000L) return
        lastMemoDeliveryAttemptElapsedMs = now
        val combined = ByteArrayOutputStream()
        val silence = ByteArray(RealtimeVoiceCall.SAMPLE_RATE * 2) // 1 s
        for ((index, file) in files.withIndex()) {
            try {
                if (index > 0) combined.write(silence)
                combined.write(file.readBytes())
            } catch (_: Exception) {
            }
        }
        val pcm = combined.toByteArray()
        if (pcm.isEmpty()) return
        Log.i(TAG, "Delivering ${files.size} night memo(s), ${pcm.size} bytes")
        memoDeliveryInProgress = true
        startVoiceCallInternal(memoPcm = pcm, memoFiles = files)
    }


    private val isCallActive: Boolean
        get() = activeCallGen != 0L

    private fun isCallGenActive(gen: Long): Boolean =
        gen != 0L && activeCallGen == gen

    private const val DEVICE_GUIDE_MD = """# Amazon Echo Show 5 (2nd Gen)

A bedside and desk smart display running Echo Muse on LineageOS 18.1 with a 960x480 touchscreen, dual-microphone array, speaker, and local Hey Muse wake-word detection.

- Supports hands-free realtime voice conversations and live captions on screen.
- Supports `device.health` to inspect uptime, memory, Wi-Fi and wake-word status.
- Supports `display.card` to pin or clear a short reminder or status note on the ambient clock screen.
- Use `audio.set_volume` for media volume and `display.set_brightness` for system brightness. Both take an integer percent (0-100).
- Use `media.play`, `media.pause`, `media.next`, `media.previous`, and `media.now_playing` for the active Android media player. Use pause for stop requests. These commands cannot launch a player.
- On permission_required, explain the requested access and ask the user to allow it and return to Echo Muse. On permission_pending, wait for the user. Do not repeat the command or claim success. The device retries once on return and displays the result locally.
- Voice calls can go to the main chat or to a named side chat. Use `chat.current` to see the current and next call destinations, `chat.list` for registered names, `chat.switch` (name) to choose the destination from the next call, and `chat.create` (name, select, confirmed) to create a new side chat. Switching never moves the call in progress; it applies from the next call, so tell the user to end the call and say Hey Muse again.
- Before `chat.create`, ask the user for confirmation because creating sends a first message ("このチャットを Echo Muse での会話に使います。") into the new chat. Only pass confirmed=true after the user agrees. If the result is confirmation_required, ask and retry.
- Use the spoken name the user chose for a side chat. Never read out thread IDs. "Main" (メイン) returns calls to the main chat."""

    fun initialize(context: Context) {
        val ctx = context.applicationContext
        synchronized(this) {
            if (appContext == null) {
                appContext = ctx
                val savedSpeed = ctx.getSharedPreferences("echo_muse", Context.MODE_PRIVATE)
                    .getFloat("playback_speed", 1.0f)
                    PlaybackSpeed.value = savedSpeed
                _state.update { it.copy(playbackSpeed = savedSpeed) }
                store = GadgetStateStore(File(ctx.filesDir, "musegadget"))
                loadBuild9Settings(ctx)
                registerAclReceiver(ctx)
            }
        }
        refreshStateFromDisk()
        ensureBackgroundLoops()
        ensurePresenceLoop()
        refreshPhoneConnection()
        evaluatePresenceAndModes()
    }

    fun refreshPermissions() {
        val ctx = appContext ?: return
        val hasMic = ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        _state.update { it.copy(hasMicPermission = hasMic) }
        if (hasMic) {
            ensureAudioLoop()
        }
    }

    fun attachVideoSurface(surface: Surface?) {
        h264Decoder.attachSurface(surface)
        if (surface != null) {
            currentVideoCall?.requestKeyframe()
        }
    }

    fun toggleVideoCallMode() {
        if (_state.value.settingsLocked) return
        _state.update { it.copy(videoCallEnabled = !it.videoCallEnabled) }
        noteUserActivity()
    }

    internal fun attachStoreForTest(testStore: GadgetStateStore?, initialState: EchoMuseUiState? = null) {
        linkStopDeferred?.complete(Unit)
        linkLoopJob?.cancel()
        linkLoopJob = null
        avatarSyncJob?.cancel()
        avatarSyncJob = null
        clearPrewarmedVoiceLink(clearVmCache = true)
        clearPendingEndCalls()
        activeControlLink.set(null)
        activeLinkOwnerKey = ""
        avatarSyncOwnerKey = ""
        activeCallOwnerKey = ""
        store = testStore
        if (initialState != null) {
            _state.value = initialState
        }
    }

    fun refreshStateFromDisk() = refreshStateFromDiskInternal(null)

    internal fun refreshStateFromDiskInternal(
        onDuringDiskLoadForTest: (() -> Unit)? = null,
        onBeforeAvatarReconcileForTest: (() -> Unit)? = null,
    ) {
        val st = store ?: return
        val baseDir = st.dir
        val ident = st.loadOrCreateIdentity()
        val token = try { st.loadSdkToken() } catch (_: Exception) { null }
        val initialPairing = st.loadPairing()
        onBeforeAvatarReconcileForTest?.invoke()
        val (reconciledOwner, cachedAvatar) = AvatarSync.reconcileAndLoadCache(baseDir) {
            st.loadPairing()?.ownerKey() ?: ""
        }
        val pairing = if ((initialPairing?.ownerKey() ?: "") == reconciledOwner) {
            initialPairing
        } else {
            st.loadPairing()
        }
        val ownerKey = pairing?.ownerKey() ?: ""
        val effectiveCachedAvatar = if (cachedAvatar.ownerKey == ownerKey) cachedAvatar else AvatarAssets()
        val hasMic = appContext?.let {
            it.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        } ?: _state.value.hasMicPermission
        val masked = if (!token.isNullOrBlank() && token.length >= 16) {
            "${token.take(9)}••••${token.takeLast(4)}"
        } else {
            ""
        }
        onDuringDiskLoadForTest?.invoke()

        _state.update { prev ->
            if ((st.loadPairing()?.ownerKey() ?: "") != ownerKey) {
                return@update prev
            }
            val sameOwner = ownerKey.isNotEmpty() && prev.pairedOwnerKey == ownerKey
            val hasLiveSession = ownerKey.isNotEmpty() && hasLiveControlSession(ownerKey)
            val effectiveConnected = sameOwner && hasLiveSession && prev.linkConnected
            val effectiveName = if (sameOwner) prev.museName else "Muse"
            prev.copy(
                initialized = true,
                hasMicPermission = hasMic,
                bleName = ident.bleName,
                nodeId = ident.nodeId,
                hasSdkToken = !token.isNullOrBlank(),
                sdkTokenFingerprint = GadgetStateStore.sdkTokenFingerprint(token),
                sdkTokenMasked = masked,
                isPaired = pairing != null,
                pairedOwnerKey = ownerKey,
                pairedUsername = pairing?.username ?: "",
                museName = effectiveName,
                linkConnected = effectiveConnected,
                suspendedVmId = if (sameOwner) prev.suspendedVmId else null,
                avatarAssets = if (!sameOwner) {
                    effectiveCachedAvatar
                } else if (prev.avatarAssets.ownerKey == ownerKey && prev.avatarAssets.hasAnyMedia) {
                    prev.avatarAssets
                } else if (effectiveCachedAvatar.hasAnyMedia) {
                    effectiveCachedAvatar
                } else {
                    prev.avatarAssets
                },
                pinnedNotice = if (sameOwner) prev.pinnedNotice else "",
                transcriptText = if (sameOwner) prev.transcriptText else "",
                linkStatusText = if (pairing == null) {
                    "未ペアリング"
                } else if (effectiveConnected) {
                    "$effectiveName 接続済み"
                } else {
                    "$effectiveName 接続待機中"
                },
                errorSeverity = if (pairing != null && prev.errorSeverity == ErrorSeverity.AUTH_REQUIRED) ErrorSeverity.NONE else prev.errorSeverity,
                errorMessage = if (pairing != null && prev.errorSeverity == ErrorSeverity.AUTH_REQUIRED) "" else prev.errorMessage,
            )
        }
    }

    fun setSdkToken(rawToken: String): Result<Unit> {
        val st = store ?: return Result.failure(IllegalStateException("Not initialized"))
        return try {
            st.saveSdkToken(rawToken)
            refreshStateFromDisk()
            _state.update {
                it.copy(
                    setupOverrideStep = if (!it.isPaired) 2 else it.setupOverrideStep,
                    errorSeverity = ErrorSeverity.NONE,
                    errorMessage = "",
                )
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun openSetupStep(step: Int?) {
        _state.update { it.copy(setupOverrideStep = step) }
        if (step == null && _state.value.pairingWindowOpen) {
            stopBlePairing()
        }
    }

    fun setWakeWordEnabled(enabled: Boolean) {
        if (_state.value.settingsLocked) return
        _state.update { it.copy(wakeWordEnabled = enabled) }
        detectorResetRequested.set(true)
        noteUserActivity()
    }

    fun setWakeSensitivity(next: WakeSensitivity) {
        if (_state.value.settingsLocked) return
        if (_state.value.wakeSensitivity == next) return
        _state.update { it.copy(wakeSensitivity = next) }
        restartAudioLoop()
    }

    fun setPlaybackSpeed(next: Float) {
        if (_state.value.settingsLocked) return
        PlaybackSpeed.value = next
        _state.update { it.copy(playbackSpeed = next) }
        appContext?.getSharedPreferences("echo_muse", Context.MODE_PRIVATE)
            ?.edit()?.putFloat("playback_speed", next)?.apply()
    }

    fun toggleNightDim() {
        _state.update { it.copy(nightDimEnabled = !it.nightDimEnabled) }
    }

    fun startBlePairing(timeoutSec: Int = 600) {
        val ctx = appContext ?: return
        val st = store ?: return
        stopBlePairing()

        val server = AndroidBlePairingServer(
            context = ctx,
            store = st,
            onStatusUpdate = { msg ->
                _state.update { it.copy(pairingStatusText = msg) }
            },
            onProvisionCommitted = {
                handleProvisionCommitted()
            },
            onPairedSuccess = { saved ->
                handlePairingCompleted(expectedOwnerKey = saved.ownerKey())
            },
            onClosed = ::handleBleServerClosed,
        )
        try {
            val ident: GadgetIdentity = server.start(timeoutSec)
            bleServer = server
            _state.update {
                it.copy(
                    bleName = ident.bleName,
                    pairingWindowOpen = true,
                    pairingRemainingSec = timeoutSec,
                    pairingStatusText = "BLEアドバタイズ開始中...",
                )
            }
            pairingCountdownJob?.cancel()
            pairingCountdownJob = scope.launch {
                var rem = timeoutSec
                while (rem > 0 && isActive && _state.value.pairingWindowOpen) {
                    delay(1000L)
                    rem -= 1
                    _state.update { s -> if (s.pairingWindowOpen) s.copy(pairingRemainingSec = rem) else s }
                }
            }
        } catch (e: Exception) {
            _state.update {
                it.copy(
                    pairingWindowOpen = false,
                    pairingStatusText = "BLE開始エラー: ${e.message}",
                )
            }
        }
    }

    internal fun handleBleServerClosed(reason: String) {
        pairingCountdownJob?.cancel()
        _state.update {
            it.copy(
                pairingWindowOpen = false,
                pairingRemainingSec = 0,
                pairingStatusText = if (reason.isNotEmpty()) reason else it.pairingStatusText,
            )
        }
    }

    fun stopBlePairing() {
        pairingCountdownJob?.cancel()
        bleServer?.stop()
        bleServer = null
        _state.update { it.copy(pairingWindowOpen = false, pairingRemainingSec = 0) }
    }

    private fun prunePendingEndCallsLocked(now: Long = SystemClock.elapsedRealtime()): String {
        val st = store
        if (st != null) {
            val liveOwner = st.loadPairing()?.ownerKey() ?: ""
            if (liveOwner.isEmpty()) {
                pendingEndCalls.clear()
            } else {
                pendingEndCalls.removeIf {
                    now - it.createdAtElapsedMs > PENDING_END_CALL_TTL_MS || it.ownerKey != liveOwner
                }
            }
            return liveOwner
        }
        pendingEndCalls.removeIf { now - it.createdAtElapsedMs > PENDING_END_CALL_TTL_MS }
        return ""
    }

    internal fun pendingEndCallCountForTest(ownerKey: String? = null): Int =
        synchronized(pendingEndCallsLock) {
            if (ownerKey == null) pendingEndCalls.size
            else pendingEndCalls.count { it.ownerKey == ownerKey }
        }

    private fun evictStaleOwnerResources(newOwnerKey: String) {
        if (newOwnerKey.isEmpty() || (avatarSyncOwnerKey.isNotEmpty() && avatarSyncOwnerKey != newOwnerKey)) {
            avatarSyncJob?.cancel()
            avatarSyncJob = null
            avatarSyncOwnerKey = ""
        }
        if (isCallActive && activeCallOwnerKey != newOwnerKey) {
            hangupCall("owner_switched")
        }
        synchronized(pendingEndCallsLock) {
            if (store != null) {
                prunePendingEndCallsLocked()
            } else if (newOwnerKey.isEmpty()) {
                pendingEndCalls.clear()
            } else {
                pendingEndCalls.removeIf { it.ownerKey != newOwnerKey }
            }
        }
        val liveOwner = store?.loadPairing()?.ownerKey() ?: newOwnerKey
        val cachedOwner = cachedVmTarget?.ownerKey
        val prewarmOwner = synchronized(prewarmLock) { prewarmedVoiceLink?.target?.ownerKey }
        if (liveOwner.isEmpty() ||
            (cachedOwner != null && cachedOwner != liveOwner) ||
            (prewarmOwner != null && prewarmOwner != liveOwner)
        ) {
            clearPrewarmedVoiceLink(clearVmCache = true)
        }
    }

    private fun hasLiveControlSession(ownerKey: String? = null): Boolean {
        val cur = activeControlLink.get() ?: return false
        if (!cur.session.isReadyAndOpen) {
            activeControlLink.compareAndSet(cur, null)
            return false
        }
        return ownerKey == null || cur.ownerKey == ownerKey
    }

    internal fun handleProvisionCommitted() {
        val ownerKey = store?.loadPairing()?.ownerKey() ?: return
        evictStaleOwnerResources(ownerKey)
        activeControlLink.updateAndGet { cur ->
            val liveOwner = store?.loadPairing()?.ownerKey() ?: ""
            if (liveOwner.isNotEmpty() && cur?.ownerKey == liveOwner && cur.session.isReadyAndOpen) cur else null
        }
        refreshStateFromDisk()
        if (store?.pairingMatchesOwner(ownerKey) != true) return
        val alreadyConnected = hasLiveControlSession(ownerKey)
        if (!alreadyConnected && (activeLinkOwnerKey != ownerKey || linkLoopJob?.isActive != true)) {
            restartLinkLoop(forOwnerKey = ownerKey, clearVmCache = cachedVmTarget?.ownerKey != ownerKey)
        }
    }

    internal fun handlePairingCompleted(
        expectedOwnerKey: String? = null,
        onDuringDiskLoadForTest: (() -> Unit)? = null,
    ) {
        val st = store
        val current = st?.loadPairing() ?: return
        val ownerKey = current.ownerKey()
        if (ownerKey.isEmpty() || (expectedOwnerKey != null && expectedOwnerKey != ownerKey)) return
        evictStaleOwnerResources(ownerKey)
        activeControlLink.updateAndGet { cur ->
            val liveOwner = st.loadPairing()?.ownerKey() ?: ""
            if (liveOwner.isNotEmpty() && cur?.ownerKey == liveOwner && cur.session.isReadyAndOpen) cur else null
        }
        refreshStateFromDiskInternal(onDuringDiskLoadForTest)
        if (!st.pairingMatchesOwner(ownerKey)) return
        _state.update { prev ->
            if (!prev.isPaired || prev.pairedOwnerKey != ownerKey || !st.pairingMatchesOwner(ownerKey)) {
                prev
            } else {
                prev.copy(
                    pairingWindowOpen = false,
                    pairingRemainingSec = 0,
                    setupOverrideStep = 3,
                    errorSeverity = ErrorSeverity.NONE,
                    errorMessage = "",
                )
            }
        }
        if (!st.pairingMatchesOwner(ownerKey)) return
        val alreadyConnected = hasLiveControlSession(ownerKey)
        if (!alreadyConnected && (activeLinkOwnerKey != ownerKey || linkLoopJob?.isActive != true)) {
            restartLinkLoop(forOwnerKey = ownerKey, clearVmCache = cachedVmTarget?.ownerKey != ownerKey)
        }
    }

    fun unpairDevice() {
        hangupCall("unpair")
        stopBlePairing()
        activeControlLink.set(null)
        activeLinkOwnerKey = ""
        linkStopDeferred?.complete(Unit)
        linkLoopJob?.cancel()
        linkLoopJob = null
        avatarSyncJob?.cancel()
        avatarSyncJob = null
        avatarSyncOwnerKey = ""
        val st = store
        st?.unpair()
        if (st != null) {
            synchronized(pendingEndCallsLock) { prunePendingEndCallsLocked() }
            AvatarSync.reconcileAndLoadCache(st.dir) { st.loadPairing()?.ownerKey() ?: "" }
        } else {
            clearPendingEndCalls()
            appContext?.let { AvatarSync.clearCache(File(it.filesDir, "musegadget")) }
        }
        clearPrewarmedVoiceLink(clearVmCache = true)
        refreshStateFromDisk()
        _state.update { prev ->
            if (st != null && st.loadPairing() != null) prev
            else prev.copy(
                isPaired = false,
                pairedOwnerKey = "",
                pairedUsername = "",
                linkConnected = false,
                suspendedVmId = null,
                linkStatusText = "未ペアリング",
                museName = "Muse",
                avatarAssets = AvatarAssets(),
                pinnedNotice = "",
                transcriptText = "",
                setupOverrideStep = 2,
            )
        }
    }

    fun reconnectNow() {
        _state.update { it.copy(errorSeverity = ErrorSeverity.NONE, errorMessage = "") }
        restartLinkLoop()
    }

    fun applyUiPreview(mode: String) {
        when (mode) {
            "standby" -> {
                hangupCall("ui_preview")
                _state.update {
                    it.copy(
                        hasSdkToken = true,
                        isPaired = true,
                        linkConnected = true,
                        linkStatusText = "Muse 接続済み",
                        wakeWordEnabled = true,
                        callPhase = CallPhase.IDLE,
                        hangupSeconds = 0,
                        setupOverrideStep = null,
                        errorSeverity = ErrorSeverity.NONE,
                    )
                }
            }
            "speaking" -> _state.update {
                it.copy(
                    callPhase = CallPhase.SPEAKING,
                    transcriptText = "おはようございます。今日の東京は晴れで最高気温は14度です。午前10時から設計レビューの予定が入っています。準備しておきたい資料や確認事項はありますか？",
                )
            }
            "listening" -> _state.update {
                it.copy(
                    callPhase = CallPhase.LISTENING,
                    transcriptText = "",
                    micRms = 1100,
                )
            }
            "reset" -> {
                hangupCall("ui_preview")
                _state.update {
                    it.copy(
                        callPhase = CallPhase.IDLE,
                        hangupSeconds = 0,
                        transcriptText = "",
                        setupOverrideStep = null,
                        errorSeverity = ErrorSeverity.NONE,
                        errorMessage = "",
                    )
                }
                refreshStateFromDisk()
            }
        }
    }

    /**
     * Entry point for "Hey Muse" and screen tap.
     * Build #9 gates: while a registered phone is disconnected nothing
     * starts; during scheduled night mode only local memo recording starts.
     * A call already in progress is never interrupted by phone disconnection.
     */
    fun startVoiceCall() {
        refreshPhoneConnection()
        val st = _state.value
        if (st.phoneLockActive) {
            Log.i(TAG, "Call start blocked: registered phone not connected")
            return
        }
        if (st.nightModeActive && !st.nightWakeOverride) {
            // Night memo recording starts only from "Hey Muse" on the night
            // screen. After a tap wake (nightWakeOverride) a normal call
            // starts instead (build #11).
            startNightMemoRecording()
            return
        }
        noteUserActivity()
        startVoiceCallInternal(memoPcm = null, memoFiles = emptyList())
    }

    private fun startVoiceCallInternal(memoPcm: ByteArray?, memoFiles: List<File>) {
        if (_state.value.suspendedVmId != null) {
            if (memoPcm != null) memoDeliveryInProgress = false
            return
        }
        val nowElapsed = SystemClock.elapsedRealtime()
        if (nowElapsed < _state.value.postHangupGuardUntilElapsedMs) {
            if (memoPcm != null) memoDeliveryInProgress = false
            return
        }
        val st = store ?: run {
            if (memoPcm != null) memoDeliveryInProgress = false
            return
        }
        val pairing = st.loadPairing()
        if (pairing == null) {
            if (memoPcm != null) memoDeliveryInProgress = false
            _state.update { it.copy(setupOverrideStep = if (it.hasSdkToken) 2 else 1) }
            return
        }
        // Build #14: fix the chat destination once, at call start. A
        // corrupted destination file blocks the call instead of silently
        // falling back to the main chat.
        val chatStore = chatTargetsStore()
        val destinationThreadId: String?
        val destinationName: String
        when (val loaded = chatStore?.load(pairing.ownerKey())) {
            is ChatTargetsStore.LoadResult.Ok -> {
                destinationThreadId = loaded.targets.threadId
                destinationName = loaded.targets.selected
            }
            else -> {
                if (memoPcm != null) memoDeliveryInProgress = false
                _state.update {
                    it.copy(
                        errorSeverity = ErrorSeverity.NETWORK_WARNING,
                        errorMessage = "通話先の設定を読み取れませんでした",
                    )
                }
                return
            }
        }
        activeCallChatName = destinationName
        if (memoPcm == null && !_state.value.hasMicPermission) {
            _state.update {
                it.copy(
                    errorSeverity = ErrorSeverity.NETWORK_WARNING,
                    errorMessage = "マイク権限が許可されていません",
                )
            }
            return
        }

        val callGen: Long
        synchronized(callLock) {
            if (activeCallGen != 0L) {
                if (memoPcm != null) memoDeliveryInProgress = false
                return
            }
            if (SystemClock.elapsedRealtime() < _state.value.postHangupGuardUntilElapsedMs) {
                if (memoPcm != null) memoDeliveryInProgress = false
                return
            }
            callGen = ++nextCallGen
            activeCallGen = callGen
            activeCallOwnerKey = pairing.ownerKey()
        }

        // Discard pre-wake audio so the spoken "Hey Muse" wake phrase (and local wake chime)
        // is never transmitted to Muse as a user chat utterance.
        preRollBuffer.startCapture(
            includePreRoll = false,
            muteUntilElapsedMs = SystemClock.elapsedRealtime() + WAKE_CHIME_MUTE_MS,
        )
        detectorResetRequested.set(true)
        wakeDisplayAndBringToFront()
        if (memoPcm == null) EarconPlayer.playWakeChime()

        _state.update { s ->
            if (isCallGenActive(callGen)) {
                s.copy(
                    callPhase = CallPhase.CONNECTING,
                    hangupSeconds = 0,
                    transcriptText = "",
                    liveVideoActive = false,
                    videoTransport = "",
                    errorSeverity = ErrorSeverity.NONE,
                    errorMessage = "",
                )
            } else s
        }

        val launchedJob = scope.launch {
            val pm = appContext?.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val wl = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "echomuse:voicecall")?.apply {
                acquire(310_000L)
            }
            @Suppress("DEPRECATION")
            val screenWl = pm?.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                    PowerManager.ACQUIRE_CAUSES_WAKEUP or
                    PowerManager.ON_AFTER_RELEASE,
                "echomuse:callscreen",
            )?.apply {
                acquire(310_000L)
            }
            var track: AndroidPcm24kTrack? = null
            var voiceLinkStop: CompletableDeferred<Unit>? = null
            val callStartMs = SystemClock.elapsedRealtime()
            try {
                val ownerKey = pairing.ownerKey()
                val apiRoot = ServerHosts.apiRoot(pairing.apiUrlV2)
                flushPendingEndCalls(ownerKey)

                suspend fun openFreshVoiceSession(allowCache: Boolean): Pair<LinkSession, CompletableDeferred<Unit>>? {
                    if (!isCallGenActive(callGen)) return null
                    var targetVmId = ""
                    var targetToken = ""
                    var targetNoiseHost = ServerHosts.noiseHost(pairing.noiseHost)

                    val cached = cachedVmTarget
                    if (allowCache &&
                        cached != null &&
                        cached.ownerKey == ownerKey &&
                        (SystemClock.elapsedRealtime() - cached.cachedAtElapsedMs) < VM_CACHE_MAX_AGE_MS
                    ) {
                        targetVmId = cached.vmId
                        targetToken = cached.vmAuthToken
                        targetNoiseHost = cached.noiseHost
                        Log.i(TAG, "startVoiceCall: using cached VM target $targetVmId (skip GET /vms)")
                    } else {
                        var (vms, status) = MuseApi.fetchVmsWithStatus(pairing.accessToken, apiRoot)
                        if (!isCallGenActive(callGen)) return null
                        if (status == 401) {
                            val (updated, _) = rotateDeviceTokenWithStatus(pairing)
                            if (!isCallGenActive(callGen) || !st.pairingMatchesOwner(ownerKey)) return null
                            if (!updated) {
                                _state.update { s ->
                                    if (isCallGenActive(callGen)) s.copy(
                                        errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                        errorMessage = "トークンを更新できませんでした。しばらくして再試行してください。",
                                    ) else s
                                }
                                return null
                            }
                            val refreshed = st.loadPairing()?.takeIf { it.ownerKey() == ownerKey } ?: return null
                            val retry = MuseApi.fetchVmsWithStatus(refreshed.accessToken, apiRoot)
                            vms = retry.first
                            status = retry.second
                        }
                        if (!isCallGenActive(callGen)) return null
                        if (vms.isEmpty()) {
                            _state.update { s ->
                                if (isCallGenActive(callGen)) {
                                    s.copy(
                                        errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                        errorMessage = if (isNetworkOnline()) "Muse VM一覧を取得できませんでした (HTTP ${status ?: "接続失敗"})" else "Wi-Fiが切断されています",
                                    )
                                } else s
                            }
                            return null
                        }
                        val targetVm: MuseVmEntry = MuseApi.selectVm(vms, pairing.preferredVmId) ?: vms.first()
                        targetVmId = MuseApi.vmSessionId(targetVm)
                        targetToken = targetVm.vmAuthToken
                        if (targetVmId.isEmpty()) {
                            _state.update { s ->
                                if (isCallGenActive(callGen)) {
                                    s.copy(
                                        errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                        errorMessage = "接続先Muse VM IDが解決できませんでした",
                                    )
                                } else s
                            }
                            return null
                        }
                        cacheVmTarget(ownerKey, targetVmId, targetToken, targetNoiseHost, apiRoot)
                    }

                    val dummyDesc = buildDeviceDescription(pairing.nodeId)
                    for (attempt in 1..2) {
                        if (!isCallGenActive(callGen)) return null
                        val stopDef = CompletableDeferred<Unit>()
                        val candidate = LinkSession(
                            noiseHost = targetNoiseHost,
                            vmId = targetVmId,
                            vmAuthToken = targetToken,
                            device = dummyDesc,
                            registerDevice = false,
                            appId = "hatch-web",
                            ownerGuard = { st.pairingMatchesOwner(ownerKey) },
                        )
                        val sessJob = launch {
                            val outcome = candidate.run(stopDef)
                            if (outcome == LinkOutcome.UNREACHABLE && attempt == 1 && isCallGenActive(callGen)) {
                                _state.update { s ->
                                    if (isCallGenActive(callGen) && s.callPhase != CallPhase.IDLE) {
                                        s.copy(callPhase = CallPhase.WAKING_VM)
                                    } else s
                                }
                                wakeGate.request(ownerKey, targetVmId) {
                                    if (!isCallGenActive(callGen)) return@request null
                                    val current = st.loadPairing()?.takeIf { it.ownerKey() == ownerKey } ?: return@request null
                                    MuseApi.wakeVm(current.accessToken, targetVmId, ServerHosts.apiRoot(current.apiUrlV2))
                                }
                            }
                        }
                        try {
                            candidate.waitTransportReady(20_000L)
                            if (!isCallGenActive(callGen)) {
                                stopDef.complete(Unit)
                                sessJob.cancel()
                                return null
                            }
                            return candidate to stopDef
                        } catch (e: CancellationException) {
                            stopDef.complete(Unit)
                            sessJob.cancel()
                            throw e
                        } catch (_: Exception) {
                            stopDef.complete(Unit)
                            sessJob.join()
                            if (!isCallGenActive(callGen)) return null
                            if (attempt == 1) {
                                _state.update { s ->
                                    if (isCallGenActive(callGen) && s.callPhase != CallPhase.IDLE) {
                                        s.copy(callPhase = CallPhase.WAKING_VM)
                                    } else s
                                }
                                delay(4000L)
                                if (!isCallGenActive(callGen)) return null
                                val latestAccess = st.loadPairing()?.takeIf { it.ownerKey() == ownerKey }?.accessToken ?: return null
                                val refreshedVms = MuseApi.fetchVmsWithStatus(latestAccess, apiRoot).first
                                val updated = MuseApi.selectVm(refreshedVms, targetVmId)
                                if (updated != null) {
                                    targetVmId = MuseApi.vmSessionId(updated).ifEmpty { targetVmId }
                                    targetToken = updated.vmAuthToken
                                    cacheVmTarget(ownerKey, targetVmId, targetToken, targetNoiseHost, apiRoot)
                                }
                            }
                        }
                    }
                    _state.update { s ->
                        if (isCallGenActive(callGen)) {
                            s.copy(
                                errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                errorMessage = "Muse VMへの接続がタイムアウトしました。しばらくして再試行してください。",
                            )
                        } else s
                    }
                    return null
                }

                if (!isCallGenActive(callGen)) return@launch
                val createdTrack = AndroidPcm24kTrack()
                synchronized(callLock) {
                    if (!isCallGenActive(callGen)) {
                        createdTrack.release()
                        return@launch
                    }
                    track = createdTrack
                    activeCallTrack = createdTrack
                }

                var memoOffset = 0
                var memoFullySent = false
                var memoFilesDeleted = false
                fun deleteDeliveredMemoFiles() {
                    if (memoFilesDeleted || memoFiles.isEmpty()) return
                    memoFilesDeleted = true
                    for (file in memoFiles) {
                        try { file.delete() } catch (_: Exception) { }
                    }
                    _state.update { it.copy(pendingNightMemoCount = nightMemoFiles().size) }
                    Log.i(TAG, "Night memo files delivered and deleted")
                }
                val pcmSource = object : VoicePcmSource {
                    override suspend fun nextFrame(): ByteArray? {
                        if (memoPcm != null) {
                            // Replay the recorded memo at realtime pace, then
                            // send silence so the server endpointing can finish.
                            delay(RealtimeVoiceCall.FRAME_MS)
                            if (!isCallGenActive(callGen)) return null
                            if (memoOffset >= memoPcm.size) {
                                memoFullySent = true
                                return ByteArray(RealtimeVoiceCall.FRAME_BYTES)
                            }
                            val end = minOf(memoOffset + RealtimeVoiceCall.FRAME_BYTES, memoPcm.size)
                            val frame = ByteArray(RealtimeVoiceCall.FRAME_BYTES)
                            System.arraycopy(memoPcm, memoOffset, frame, 0, end - memoOffset)
                            memoOffset = end
                            if (memoOffset >= memoPcm.size) memoFullySent = true
                            return frame
                        }
                        while (isCallGenActive(callGen)) {
                            val frame = preRollBuffer.pollTriggeredFrame()
                            if (frame != null) return frame
                            delay(10L)
                        }
                        return null
                    }

                    override fun backlogBytes(): Int? {
                        // Memo replay paces itself in nextFrame(); reporting a
                        // backlog would make the input loop send at catch-up rate.
                        if (memoPcm != null) return null
                        val b = preRollBuffer.backlogBytes()
                        return if (b > RealtimeVoiceCall.FRAME_BYTES) b else null
                    }
                }

                val silenceTimer = CallSilenceTimer { seconds ->
                    if (isCallGenActive(callGen)) {
                        _state.update { if (isCallGenActive(callGen)) it.copy(hangupSeconds = seconds) else it }
                        Log.i(TAG, "Silence countdown: $seconds")
                    }
                }
                var activeRespId: String? = null
                val transcriptBuilder = StringBuilder()
                var readyReceived = false

                fun buildCall(session: LinkSession, usedPrewarmed: Boolean): RealtimeVoiceCall =
                    RealtimeVoiceCall(
                        session = session,
                        deviceId = pairing.nodeId,
                        screen = true,
                        // Memo replay must not be dropped by the half-duplex mic gate.
                        halfDuplex = memoPcm == null,
                        silenceTimer = silenceTimer,
                        overallTimeoutSec = 300.0,
                        onRemoteCleanupFailed = { failedCallId, bodyBytes ->
                            enqueuePendingEndCall(ownerKey, failedCallId, bodyBytes)
                        },
                        threadId = destinationThreadId,
                        onEvent = { ev ->
                            if (!isCallGenActive(callGen)) return@RealtimeVoiceCall
                            when (ev) {
                                is VoiceCallEvent.Ready -> {
                                    readyReceived = true
                                    val elapsed = SystemClock.elapsedRealtime() - callStartMs
                                    Log.i(TAG, "VoiceCall READY in ${elapsed}ms (prewarmed=$usedPrewarmed)")
                                    preRollBuffer.muteUntil(SystemClock.elapsedRealtime() + READY_CHIME_MUTE_MS)
                                    if (memoPcm == null) EarconPlayer.playReadyChime()
                                    _state.update { s ->
                                        if (isCallGenActive(callGen) && s.callPhase != CallPhase.IDLE) {
                                            s.copy(callPhase = CallPhase.LISTENING)
                                        } else s
                                    }
                                }
                                is VoiceCallEvent.WorkingChanged -> {
                                    _state.update { s ->
                                        if (!isCallGenActive(callGen) || s.callPhase == CallPhase.IDLE) s
                                        else if (ev.working && s.callPhase != CallPhase.SPEAKING) s.copy(callPhase = CallPhase.THINKING)
                                        else if (!ev.working && s.callPhase == CallPhase.THINKING) s.copy(callPhase = CallPhase.LISTENING)
                                        else s
                                    }
                                }
                                is VoiceCallEvent.TranscriptDelta -> {
                                    if (memoPcm != null && memoFullySent) deleteDeliveredMemoFiles()
                                    val cleaned = sanitizeDisplayText(ev.text)
                                    if (ev.responseId != activeRespId) {
                                        activeRespId = ev.responseId
                                        if (transcriptBuilder.isNotEmpty()) transcriptBuilder.append("\n\n")
                                    }
                                    transcriptBuilder.append(cleaned)
                                    silenceTimer.reply(transcriptBuilder.takeLast(32).toString())
                                    val textNow = transcriptBuilder.toString().takeLast(2400)
                                    _state.update { s ->
                                        if (isCallGenActive(callGen) && s.callPhase != CallPhase.IDLE) {
                                            s.copy(callPhase = CallPhase.SPEAKING, transcriptText = textNow)
                                        } else s
                                    }
                                }
                                is VoiceCallEvent.TranscriptDone -> {
                                    val cleaned = sanitizeDisplayText(ev.text)
                                    if (cleaned.isNotEmpty()) {
                                        silenceTimer.reply(cleaned)
                                        if (transcriptBuilder.isEmpty()) {
                                            transcriptBuilder.append(cleaned)
                                        }
                                        _state.update { s ->
                                            if (isCallGenActive(callGen) && s.callPhase != CallPhase.IDLE) {
                                                s.copy(transcriptText = transcriptBuilder.toString().takeLast(2400))
                                            } else s
                                        }
                                    }
                                }
                                is VoiceCallEvent.AudioLevel -> {
                                    _state.update { s ->
                                        if (!isCallGenActive(callGen) || s.callPhase == CallPhase.IDLE) s
                                        else {
                                            val nextPhase = when {
                                                ev.speaking -> CallPhase.SPEAKING
                                                s.callPhase == CallPhase.SPEAKING -> CallPhase.LISTENING
                                                else -> s.callPhase
                                            }
                                            s.copy(micRms = ev.micRms, callPhase = nextPhase)
                                        }
                                    }
                                }
                                is VoiceCallEvent.PlaybackFlushed -> {
                                    _state.update { s ->
                                        if (isCallGenActive(callGen) && s.callPhase != CallPhase.IDLE) {
                                            s.copy(callPhase = CallPhase.LISTENING)
                                        } else s
                                    }
                                }
                                is VoiceCallEvent.InputSuppressed -> Unit
                            }
                        },
                    )

                val useVideoCall = memoPcm == null && _state.value.videoCallEnabled
                h264Decoder.resetSession()

                suspend fun runOnSession(session: LinkSession, usedPrewarmed: Boolean) {
                    if (!isCallGenActive(callGen)) return
                    if (useVideoCall) {
                        val vcall = RealtimeVideoCall(
                            session = session,
                            deviceId = pairing.nodeId,
                            threadId = destinationThreadId,
                            videoSink = h264Decoder,
                            halfDuplex = true,
                            silenceTimer = silenceTimer,
                            overallTimeoutSec = 300.0,
                            onRemoteCleanupFailed = { failedCallId, bodyBytes ->
                                enqueuePendingEndCall(ownerKey, failedCallId, bodyBytes)
                            },
                            onEvent = { ev ->
                                if (!isCallGenActive(callGen)) return@RealtimeVideoCall
                                when (ev) {
                                    is VideoCallEvent.Connected -> {
                                        readyReceived = true
                                        val elapsed = SystemClock.elapsedRealtime() - callStartMs
                                        Log.i(TAG, "VideoCall READY in ${elapsed}ms via ${ev.transport} (prewarmed=$usedPrewarmed)")
                                        preRollBuffer.muteUntil(SystemClock.elapsedRealtime() + READY_CHIME_MUTE_MS)
                                        EarconPlayer.playReadyChime()
                                        _state.update { s ->
                                            if (isCallGenActive(callGen) && s.callPhase != CallPhase.IDLE) {
                                                s.copy(callPhase = CallPhase.LISTENING, videoTransport = ev.transport)
                                            } else s
                                        }
                                    }
                                    is VideoCallEvent.VideoFrame -> {
                                        _state.update { s ->
                                            if (isCallGenActive(callGen) &&
                                                s.callPhase != CallPhase.IDLE &&
                                                (s.liveVideoWidth != ev.width || s.liveVideoHeight != ev.height)
                                            ) {
                                                s.copy(liveVideoWidth = ev.width, liveVideoHeight = ev.height)
                                            } else s
                                        }
                                    }
                                    is VideoCallEvent.AudioLevel -> {
                                        _state.update { s ->
                                            if (!isCallGenActive(callGen) || s.callPhase == CallPhase.IDLE) s
                                            else {
                                                val nextPhase = if (ev.speaking) CallPhase.SPEAKING else CallPhase.LISTENING
                                                s.copy(micRms = ev.micRms, callPhase = nextPhase)
                                            }
                                        }
                                    }
                                }
                            },
                        )
                        synchronized(callLock) {
                            if (!isCallGenActive(callGen)) return
                            currentVideoCall = vcall
                        }
                        val reason = vcall.run(pcmSource, track!!)
                        Log.i(TAG, "Call finished: $reason")
                    } else {
                        val vcall = buildCall(session, usedPrewarmed)
                        synchronized(callLock) {
                            if (!isCallGenActive(callGen)) return
                            currentVoiceCall = vcall
                        }
                        val reason = vcall.run(pcmSource, track!!)
                        Log.i(TAG, "Call finished: $reason")
                    }
                }

                val prewarmed = takePrewarmedVoiceLink(ownerKey)
                if (prewarmed != null) {
                    voiceLinkStop = prewarmed.stopSignal
                    Log.i(TAG, "startVoiceCall: fast-path prewarmed Noise session (${SystemClock.elapsedRealtime() - callStartMs}ms, video=$useVideoCall)")
                    try {
                        runOnSession(prewarmed.session, usedPrewarmed = true)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (readyReceived || !isCallGenActive(callGen)) throw e
                        Log.w(TAG, "Prewarmed session failed before Ready (${e.message}); retrying with fresh session")
                        synchronized(callLock) {
                            if (isCallGenActive(callGen)) {
                                currentVoiceCall = null
                                currentVideoCall = null
                            }
                        }
                        voiceLinkStop?.complete(Unit)
                        voiceLinkStop = null
                        cachedVmTarget = null
                        val fresh = openFreshVoiceSession(allowCache = false) ?: return@launch
                        voiceLinkStop = fresh.second
                        runOnSession(fresh.first, usedPrewarmed = false)
                    }
                } else {
                    val fresh = openFreshVoiceSession(allowCache = true) ?: return@launch
                    voiceLinkStop = fresh.second
                    Log.i(TAG, "startVoiceCall: fresh Noise transport ready in ${SystemClock.elapsedRealtime() - callStartMs}ms (video=$useVideoCall)")
                    runOnSession(fresh.first, usedPrewarmed = false)
                }
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                if (isCallGenActive(callGen)) {
                    _state.update {
                        it.copy(
                            errorSeverity = ErrorSeverity.NETWORK_WARNING,
                            errorMessage = "通話エラー: ${e.message ?: "切断されました"}",
                        )
                    }
                }
            } finally {
                var endedAsActiveCall = false
                synchronized(callLock) {
                    if (activeCallGen == callGen) {
                        endedAsActiveCall = true
                        activeCallGen = 0L
                        activeCallOwnerKey = ""
                        activeCallJob = null
                        currentVoiceCall = null
                        currentVideoCall = null
                        activeCallTrack = null
                    }
                }
                voiceLinkStop?.complete(Unit)
                try {
                    track?.release()
                } catch (_: Exception) {
                }
                if (memoPcm != null) memoDeliveryInProgress = false
                if (endedAsActiveCall) {
                    h264Decoder.resetSession()
                    preRollBuffer.reset()
                    detectorResetRequested.set(true)
                    if (memoPcm == null) EarconPlayer.playEndChime()
                    noteUserActivity()
                    _state.update {
                        it.copy(
                            callPhase = CallPhase.IDLE,
                            hangupSeconds = 0,
                            micRms = 0,
                            liveVideoActive = false,
                            videoTransport = "",
                            postHangupGuardUntilElapsedMs = SystemClock.elapsedRealtime() + POST_HANGUP_GUARD_MS,
                        )
                    }
                    if (_state.value.isPaired && _state.value.linkConnected) {
                        ensurePrewarmedVoiceLink(delayMs = 500L)
                        triggerAvatarSync(delayMs = 1_500L)
                    }
                }
                try {
                    if (screenWl?.isHeld == true) screenWl.release()
                } catch (_: Exception) {
                }
                try {
                    if (wl?.isHeld == true) wl.release()
                } catch (_: Exception) {
                }
            }
        }
        synchronized(callLock) {
            if (activeCallGen == callGen) {
                activeCallJob = launchedJob
            } else {
                launchedJob.cancel()
            }
        }
    }

    private fun wakeDisplayAndBringToFront() {
        val ctx = appContext ?: return
        try {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            @Suppress("DEPRECATION")
            val pulse = pm?.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                    PowerManager.ACQUIRE_CAUSES_WAKEUP or
                    PowerManager.ON_AFTER_RELEASE,
                "echomuse:wakeword_wakeup",
            )
            pulse?.acquire(10_000L)
        } catch (_: Exception) {
        }
        try {
            val launch = Intent(ctx, MainActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                )
            }
            ctx.startActivity(launch)
        } catch (_: Exception) {
        }
    }

    fun bargeInCall() {
        val voice = currentVoiceCall
        val video = currentVideoCall
        if (voice == null && video == null) return
        scope.launch {
            try {
                voice?.bargeIn()
                video?.bargeIn()
            } catch (_: Exception) {
            }
        }
    }

    fun hangupCall(reason: String = "user_hangup") {
        var jobToCancel: Job? = null
        var voiceToStop: RealtimeVoiceCall? = null
        var videoToStop: RealtimeVideoCall? = null
        var trackToRelease: AndroidPcm24kTrack? = null
        var wasActive = false
        val guardUntil = SystemClock.elapsedRealtime() + POST_HANGUP_GUARD_MS

        synchronized(callLock) {
            if (activeCallGen != 0L || _state.value.callPhase != CallPhase.IDLE) {
                wasActive = true
                activeCallGen = 0L
                activeCallOwnerKey = ""
                jobToCancel = activeCallJob
                activeCallJob = null
                voiceToStop = currentVoiceCall
                currentVoiceCall = null
                videoToStop = currentVideoCall
                currentVideoCall = null
                trackToRelease = activeCallTrack
                activeCallTrack = null
            }
        }

        preRollBuffer.reset()
        detectorResetRequested.set(true)
        h264Decoder.resetSession()

        _state.update {
            it.copy(
                callPhase = CallPhase.IDLE,
                hangupSeconds = 0,
                micRms = 0,
                liveVideoActive = false,
                videoTransport = "",
                postHangupGuardUntilElapsedMs = guardUntil,
            )
        }

        if (wasActive) {
            EarconPlayer.playEndChime()
        }

        val tr = trackToRelease
        if (tr != null) {
            scope.launch {
                try {
                    tr.release()
                } catch (_: Exception) {
                }
            }
        }
        voiceToStop?.requestHangup(reason)
        videoToStop?.requestHangup(reason)
        jobToCancel?.cancel()

        if (wasActive && _state.value.isPaired && _state.value.linkConnected) {
            ensurePrewarmedVoiceLink(delayMs = 700L)
            triggerAvatarSync(delayMs = 1_500L)
        }
    }

    private fun clearPendingEndCalls() {
        synchronized(pendingEndCallsLock) {
            pendingEndCalls.clear()
        }
    }

    internal fun enqueuePendingEndCall(
        ownerKey: String,
        callId: String,
        bodyBytes: ByteArray,
        autoFlush: Boolean = true,
    ) {
        if (ownerKey.isEmpty()) return
        val st = store
        if (st != null && !st.pairingMatchesOwner(ownerKey)) return
        val now = SystemClock.elapsedRealtime()
        val queued = synchronized(pendingEndCallsLock) {
            if (st != null && !st.pairingMatchesOwner(ownerKey)) {
                pendingEndCalls.removeIf { it.ownerKey != (st.loadPairing()?.ownerKey() ?: "") }
                false
            } else {
                pendingEndCalls.removeIf {
                    now - it.createdAtElapsedMs > PENDING_END_CALL_TTL_MS ||
                        it.ownerKey != ownerKey ||
                        it.callId == callId
                }
                while (pendingEndCalls.size >= 4) {
                    pendingEndCalls.removeFirst()
                }
                pendingEndCalls.addLast(
                    PendingEndCall(
                        ownerKey = ownerKey,
                        callId = callId,
                        bodyBytes = bodyBytes,
                        createdAtElapsedMs = now,
                    )
                )
                true
            }
        }
        if (!queued) return
        Log.w(TAG, "Queued fallback /voice/end-call cleanup for call_id=$callId")
        if (autoFlush) {
            scope.launch {
                flushPendingEndCalls(ownerKey)
            }
        }
    }

    internal suspend fun flushPendingEndCalls(
        ownerKey: String,
        onBeforeSnapshotLockForTest: (() -> Unit)? = null,
        requestTimeoutMs: Long = 5_000L,
    ) = endCallFlushMutex.withLock {
        if (ownerKey.isEmpty()) return@withLock
        val st = store
        if (st != null && !st.pairingMatchesOwner(ownerKey)) {
            synchronized(pendingEndCallsLock) { prunePendingEndCallsLocked() }
            return@withLock
        }
        val link = activeControlLink.get() ?: return@withLock
        if (link.ownerKey != ownerKey) return@withLock
        val ctrlSession = link.session
        if (!ctrlSession.isReadyAndOpen) return@withLock
        onBeforeSnapshotLockForTest?.invoke()
        val now = SystemClock.elapsedRealtime()
        val snapshot = synchronized(pendingEndCallsLock) {
            val liveOwner = prunePendingEndCallsLocked(now)
            if (st != null && liveOwner != ownerKey) {
                emptyList()
            } else {
                pendingEndCalls.filter { it.ownerKey == ownerKey }
            }
        }
        for (item in snapshot) {
            if (item.ownerKey != link.ownerKey) continue
            if (st != null && !st.pairingMatchesOwner(ownerKey)) break
            if (activeControlLink.get() !== link || !ctrlSession.isReadyAndOpen) break
            var done = false
            try {
                val (status, resp) = ctrlSession.request(
                    method = "POST",
                    path = "/voice/end-call",
                    body = item.bodyBytes,
                    headers = listOf(NoiseHeader("Content-Type", "application/json")),
                    timeoutMs = requestTimeoutMs,
                )
                if (status in 200..299) {
                    val json = runCatching { JSONObject(String(resp, Charsets.UTF_8)) }.getOrNull()
                    val res = json?.optJSONObject("result")
                    if (json?.optBoolean("ok", false) == true && res?.optBoolean("ok", false) == true) {
                        done = true
                        Log.i(TAG, "Fallback /voice/end-call acknowledged for call_id=${item.callId}")
                    }
                } else if (status in 400..499) {
                    done = true
                }
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                Log.w(TAG, "Fallback /voice/end-call timed out for call_id=${item.callId}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Fallback /voice/end-call retry failed for call_id=${item.callId}: ${e.message}")
            }
            synchronized(pendingEndCallsLock) {
                prunePendingEndCallsLocked()
                val match = pendingEndCalls.firstOrNull { it.callId == item.callId && it.ownerKey == ownerKey }
                if (match != null) {
                    if (done || match.attempts + 1 >= 3) {
                        pendingEndCalls.remove(match)
                    } else {
                        match.attempts += 1
                    }
                }
            }
        }
    }

    private fun sanitizeDisplayText(raw: String): String =
        buildString(raw.length) {
            for (ch in raw) {
                if (ch == '\n' || ch == '\t' || ch.code >= 0x20) append(ch)
            }
        }

    private fun ensureBackgroundLoops() {
        ensureLinkLoop()
        ensureTokenRotationLoop()
        ensureAvatarSyncLoop()
        if (_state.value.hasMicPermission) {
            ensureAudioLoop()
        }
    }

    private fun ensureAvatarSyncLoop() {
        if (avatarSyncLoopJob?.isActive == true) return
        avatarSyncLoopJob = scope.launch {
            // Interrupt the standby delay on call entry, not on every mic level or phase change.
            state.map { it.callPhase != CallPhase.IDLE }.distinctUntilChanged().collectLatest { inCall ->
                val interval = if (inCall) CALL_AVATAR_SYNC_INTERVAL_MS else AVATAR_SYNC_INTERVAL_MS
                while (isActive) {
                    delay(interval)
                    val current = state.value
                    if (current.isPaired && current.linkConnected) triggerAvatarSync()
                }
            }
        }
    }

    @Synchronized
    private fun triggerAvatarSync(delayMs: Long = 0L) {
        val st = store ?: return
        if (appContext == null) return
        if (avatarSyncJob?.isActive == true) return
        avatarSyncJob = scope.launch {
            if (delayMs > 0L) delay(delayMs)
            val pairing = st.loadPairing() ?: return@launch
            val link = activeControlLink.get() ?: return@launch
            val ownerKey = pairing.ownerKey()
            val session = link.session
            if (link.ownerKey != ownerKey || !session.isReadyAndOpen) return@launch
            avatarSyncOwnerKey = ownerKey
            val synced = AvatarSync.sync(session, st.dir, ownerKey) { updated ->
                if (st.pairingMatchesOwner(ownerKey)) {
                    _state.update { s ->
                        if (s.pairedOwnerKey == ownerKey || s.pairedOwnerKey.isEmpty()) s.copy(avatarAssets = updated) else s
                    }
                }
            }
            if (st.pairingMatchesOwner(ownerKey) && _state.value.avatarAssets != synced) {
                _state.update { s ->
                    if (s.pairedOwnerKey == ownerKey || s.pairedOwnerKey.isEmpty()) s.copy(avatarAssets = synced) else s
                }
            }
        }
    }

    private fun restartLinkLoop(forOwnerKey: String = store?.loadPairing()?.ownerKey() ?: "", clearVmCache: Boolean = false) {
        clearPrewarmedVoiceLink(clearVmCache = clearVmCache)
        val oldStop = linkStopDeferred
        linkStopDeferred = null
        oldStop?.complete(Unit)
        linkLoopJob?.cancel()
        linkLoopJob = null
        activeControlLink.set(null)
        _state.update { s ->
            if (s.isPaired && s.linkConnected) {
                s.copy(
                    linkConnected = false,
                    linkStatusText = "${s.museName} 再接続中...",
                )
            } else {
                s
            }
        }
        activeLinkOwnerKey = forOwnerKey
        ensureLinkLoop()
    }

    private fun cacheVmTarget(
        ownerKey: String,
        vmId: String,
        vmAuthToken: String,
        noiseHost: String,
        apiRoot: String,
    ) {
        cachedVmTarget = CachedVmTarget(
            ownerKey = ownerKey,
            vmId = vmId,
            vmAuthToken = vmAuthToken,
            noiseHost = noiseHost,
            apiRoot = apiRoot,
            cachedAtElapsedMs = SystemClock.elapsedRealtime(),
        )
    }

    private fun clearPrewarmedVoiceLink(clearVmCache: Boolean) {
        synchronized(prewarmLock) {
            prewarmLauncherJob?.cancel()
            prewarmLauncherJob = null
            prewarmedVoiceLink?.let { link ->
                link.stopSignal.complete(Unit)
                link.job.cancel()
            }
            prewarmedVoiceLink = null
            if (clearVmCache) {
                cachedVmTarget = null
            }
        }
    }

    private fun takePrewarmedVoiceLink(ownerKey: String): PrewarmedVoiceLink? {
        synchronized(prewarmLock) {
            prewarmLauncherJob?.cancel()
            prewarmLauncherJob = null
            val existing = prewarmedVoiceLink ?: return null
            prewarmedVoiceLink = null
            val ageMs = SystemClock.elapsedRealtime() - existing.createdAtElapsedMs
            if (existing.target.ownerKey == ownerKey &&
                ageMs < PREWARM_MAX_AGE_MS &&
                existing.session.isReadyAndOpen
            ) {
                return existing
            }
            existing.stopSignal.complete(Unit)
            existing.job.cancel()
            return null
        }
    }

    private fun ensurePrewarmedVoiceLink(delayMs: Long = 0L) {
        val st = store ?: return
        val pairing = st.loadPairing() ?: return
        val target = cachedVmTarget ?: return
        if (isCallActive || !isNetworkOnline()) return
        if (target.ownerKey != pairing.ownerKey()) return

        synchronized(prewarmLock) {
            val existing = prewarmedVoiceLink
            if (existing != null &&
                existing.target.ownerKey == target.ownerKey &&
                existing.target.vmId == target.vmId &&
                existing.job.isActive &&
                (SystemClock.elapsedRealtime() - existing.createdAtElapsedMs) < PREWARM_MAX_AGE_MS
            ) {
                return
            }
            prewarmLauncherJob?.cancel()
            prewarmLauncherJob = scope.launch {
                if (delayMs > 0L) delay(delayMs)
                if (isCallActive || !isNetworkOnline()) return@launch
                val curTarget = cachedVmTarget ?: return@launch
                val curPairing = st.loadPairing() ?: return@launch
                val ownerKey = curPairing.ownerKey()
                if (curTarget.ownerKey != ownerKey) return@launch

                val stopDef = CompletableDeferred<Unit>()
                val candidate = LinkSession(
                    noiseHost = curTarget.noiseHost,
                    vmId = curTarget.vmId,
                    vmAuthToken = curTarget.vmAuthToken,
                    device = buildDeviceDescription(curPairing.nodeId),
                    registerDevice = false,
                    appId = "hatch-web",
                    ownerGuard = { st.pairingMatchesOwner(ownerKey) },
                )
                val startedAt = SystemClock.elapsedRealtime()
                lateinit var holder: PrewarmedVoiceLink
                val runJob = scope.launch(start = CoroutineStart.LAZY) {
                    val outcome = candidate.run(stopDef)
                    var shouldRewarm = false
                    synchronized(prewarmLock) {
                        if (prewarmedVoiceLink === holder) {
                            prewarmedVoiceLink = null
                            shouldRewarm = outcome == LinkOutcome.CLOSED &&
                                _state.value.linkConnected &&
                                !isCallActive &&
                                (SystemClock.elapsedRealtime() - startedAt) >= 15_000L
                        }
                    }
                    if (shouldRewarm) {
                        ensurePrewarmedVoiceLink(delayMs = 5_000L)
                    }
                }
                holder = PrewarmedVoiceLink(
                    target = curTarget,
                    session = candidate,
                    stopSignal = stopDef,
                    job = runJob,
                    createdAtElapsedMs = startedAt,
                )
                synchronized(prewarmLock) {
                    prewarmedVoiceLink?.let { prev ->
                        prev.stopSignal.complete(Unit)
                        prev.job.cancel()
                    }
                    prewarmedVoiceLink = holder
                }
                runJob.start()
                try {
                    candidate.waitTransportReady(20_000L)
                    Log.i(TAG, "Voice Noise session prewarmed in ${SystemClock.elapsedRealtime() - startedAt}ms (vm=${curTarget.vmId})")
                } catch (e: CancellationException) {
                    synchronized(prewarmLock) {
                        if (prewarmedVoiceLink === holder) {
                            prewarmedVoiceLink = null
                        }
                    }
                    stopDef.complete(Unit)
                    runJob.cancel()
                    throw e
                } catch (_: Exception) {
                    synchronized(prewarmLock) {
                        if (prewarmedVoiceLink === holder) {
                            prewarmedVoiceLink = null
                        }
                    }
                    stopDef.complete(Unit)
                    runJob.cancel()
                }
            }
        }
    }

    internal fun handleControlRegistered(
        ownerKey: String,
        pairingUsername: String,
        vmId: String,
        vmAuthToken: String,
        noiseHost: String,
        apiRoot: String,
        session: LinkSession,
        resolvedMuseName: String?,
    ) {
        val st = store
        if (ownerKey.isEmpty() || !session.isReadyAndOpen) return
        if (st != null && !st.pairingMatchesOwner(ownerKey)) return
        val link = activeControlLink.updateAndGet { cur ->
            when {
                cur == null -> OwnedControlSession(ownerKey, session)
                cur.ownerKey == ownerKey && cur.session === session -> cur
                cur.ownerKey == ownerKey && cur.session.isReadyAndOpen && cur.session.sessionSeq > session.sessionSeq -> cur
                else -> OwnedControlSession(ownerKey, session)
            }
        }
        if (link == null || link.session !== session || !session.isReadyAndOpen) {
            if (link?.session === session && !session.isReadyAndOpen) {
                activeControlLink.compareAndSet(link, null)
            }
            return
        }
        if (st != null && !st.pairingMatchesOwner(ownerKey)) {
            activeControlLink.compareAndSet(link, null)
            return
        }
        cacheVmTarget(ownerKey, vmId, vmAuthToken, noiseHost, apiRoot)
        val diskAvatar = if (st != null) {
            val (liveOwner, loaded) = AvatarSync.reconcileAndLoadCache(st.dir) {
                st.loadPairing()?.ownerKey() ?: ""
            }
            if (liveOwner == ownerKey) loaded else return
        } else {
            AvatarAssets()
        }
        val name = resolvedMuseName?.takeIf { it.isNotBlank() } ?: "Muse"
        _state.update { prev ->
            if (activeControlLink.get() !== link || !session.isReadyAndOpen || (st != null && !st.pairingMatchesOwner(ownerKey))) {
                prev
            } else {
                val sameOwner = prev.pairedOwnerKey == ownerKey
                prev.copy(
                    isPaired = true,
                    pairedOwnerKey = ownerKey,
                    pairedUsername = pairingUsername,
                    museName = name,
                    linkConnected = true,
                    linkStatusText = "$name 接続済み",
                    suspendedVmId = null,
                    avatarAssets = if (!sameOwner) {
                        diskAvatar
                    } else if (prev.avatarAssets.ownerKey == ownerKey && prev.avatarAssets.hasAnyMedia) {
                        prev.avatarAssets
                    } else {
                        diskAvatar
                    },
                    pinnedNotice = if (sameOwner) prev.pinnedNotice else "",
                    transcriptText = if (sameOwner) prev.transcriptText else "",
                    errorSeverity = ErrorSeverity.NONE,
                    errorMessage = "",
                )
            }
        }
        val hasPendingEndCalls = synchronized(pendingEndCallsLock) {
            pendingEndCalls.any { it.ownerKey == ownerKey }
        }
        if (hasPendingEndCalls) {
            scope.launch {
                flushPendingEndCalls(ownerKey)
            }
        }
        if (!isCallActive) ensurePrewarmedVoiceLink()
        triggerAvatarSync()
    }

    private fun ensureLinkLoop() {
        if (appContext == null) return
        if (linkLoopJob?.isActive == true) return
        linkLoopJob = scope.launch {
            var backoffMs = 2000L
            val authGate = AuthRejectionGate()
            while (isActive) {
                val st = store
                val pairing = st?.loadPairing()
                if (st == null || pairing == null) {
                    activeLinkOwnerKey = ""
                    _state.update { it.copy(linkConnected = false, linkStatusText = "未ペアリング") }
                    delay(3000L)
                    continue
                }
                val ownerKey = pairing.ownerKey()
                activeLinkOwnerKey = ownerKey
                if (!isNetworkOnline()) {
                    if (st.pairingMatchesOwner(ownerKey)) {
                        _state.update {
                            it.copy(
                                linkConnected = false,
                                linkStatusText = "Wi-Fi未接続",
                                errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                errorMessage = "Wi-Fiが切断されています",
                            )
                        }
                    }
                    delay(4000L)
                    continue
                }

                val apiRoot = ServerHosts.apiRoot(pairing.apiUrlV2)
                val (vms, status) = MuseApi.fetchVmsWithStatus(pairing.accessToken, apiRoot)
                if (!isActive || !st.pairingMatchesOwner(ownerKey)) continue
                if (authGate.onFetchStatus(ownerKey, status)) {
                    val rotResult = rotateDeviceTokenWithStatus(pairing)
                    val waitMs = authGate.delayAfterRefreshMs(ownerKey, rotResult.first, rotResult.second)
                    if (isActive && waitMs > 0L && st.pairingMatchesOwner(ownerKey)) {
                        _state.update {
                            it.copy(
                                linkConnected = false,
                                linkStatusText = "認証更新待機中",
                                errorSeverity = ErrorSeverity.NETWORK_WARNING,
                                errorMessage = if (rotResult.first) {
                                    "サーバーでトークンが拒否されました。しばらくして再試行します。"
                                } else {
                                    "トークン更新に一時失敗しました。再試行します。"
                                },
                            )
                        }
                        delay(waitMs)
                    }
                    continue
                }
                val chosen = MuseApi.selectVm(vms, pairing.preferredVmId)
                val vmId = chosen?.let { MuseApi.vmSessionId(it) } ?: ""
                if (chosen == null || vmId.isEmpty()) {
                    if (st.pairingMatchesOwner(ownerKey)) {
                        _state.update { it.copy(linkConnected = false, linkStatusText = "VM取得待機中") }
                    }
                    delay(backoffMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(60_000L)
                    continue
                }

                _state.update { it.observeVm(ownerKey, vmId, chosen.suspended) }
                val stopDef = CompletableDeferred<Unit>()
                linkStopDeferred = stopDef
                val noiseHost = ServerHosts.noiseHost(pairing.noiseHost)
                val sessionStartMs = SystemClock.elapsedRealtime()
                lateinit var session: LinkSession
                session = LinkSession(
                    noiseHost = noiseHost,
                    vmId = vmId,
                    vmAuthToken = chosen.vmAuthToken,
                    device = buildDeviceDescription(pairing.nodeId),
                    registerDevice = true,
                    ownerGuard = { st.pairingMatchesOwner(ownerKey) },
                    onRegistered = { resolvedMuseName ->
                        handleControlRegistered(
                            ownerKey = ownerKey,
                            pairingUsername = pairing.username,
                            vmId = vmId,
                            vmAuthToken = chosen.vmAuthToken,
                            noiseHost = noiseHost,
                            apiRoot = apiRoot,
                            session = session,
                            resolvedMuseName = resolvedMuseName,
                        )
                    },
                    onCommand = { cmdName, params ->
                        if (!st.pairingMatchesOwner(ownerKey)) {
                            JSONObject().put("ok", false).put("error", "unpaired")
                        } else {
                            dispatchDeviceCommand(cmdName, params, ownerKey)
                        }
                    },
                )

                val outcome = runControlSession(ownerKey, session, stopDef)
                if (!isActive) break
                if (!st.pairingMatchesOwner(ownerKey)) continue

                when (outcome) {
                    LinkOutcome.UNPAIRED -> {
                        if (st.unpairIfOwner(ownerKey)) {
                            handleAuthUnpaired("remote_unpair", "Muse側からペアリングが解除されました")
                        }
                    }
                    LinkOutcome.UNREACHABLE -> {
                        wakeGate.request(ownerKey, vmId) {
                            val current = st.loadPairing()?.takeIf { it.ownerKey() == ownerKey } ?: return@request null
                            MuseApi.wakeVm(current.accessToken, vmId, ServerHosts.apiRoot(current.apiUrlV2))
                        }
                        delay(5000L)
                    }
                    LinkOutcome.STOPPED -> delay(500L)
                    else -> {
                        val livedMs = SystemClock.elapsedRealtime() - sessionStartMs
                        backoffMs = if (livedMs >= 30_000L) 1500L else (backoffMs * 2).coerceAtMost(60_000L)
                        delay(backoffMs)
                    }
                }
            }
        }
    }

    private fun ensureTokenRotationLoop() {
        if (tokenRotateJob?.isActive == true) return
        tokenRotateJob = scope.launch {
            while (isActive) {
                delay(60_000L)
                val pairing = store?.loadPairing() ?: continue
                val ageSec = (System.currentTimeMillis() / 1000L) - pairing.accessTokenSavedAt
                if (ageSec >= 3 * 3600L && isNetworkOnline()) {
                    rotateDeviceTokenWithStatus(pairing)
                }
            }
        }
    }

    private val wakeGate = WakeGate(SystemClock::elapsedRealtime)
    private val rotationGate = RotationGate(SystemClock::elapsedRealtime)

    internal suspend fun runControlSession(
        ownerKey: String,
        session: LinkSession,
        stopDef: CompletableDeferred<Unit>,
    ): LinkOutcome {
        val st = store
        val outcome = try {
            session.run(stopDef)
        } finally {
            activeControlLink.updateAndGet { cur ->
                if (cur != null && (cur.session === session || !cur.session.isReadyAndOpen)) null else cur
            }
        }
        if (!currentCoroutineContext().isActive) return outcome
        if (st != null && !st.pairingMatchesOwner(ownerKey)) return outcome
        _state.update { s ->
            if (hasLiveControlSession(ownerKey)) s
            else s.copy(
                linkConnected = false,
                linkStatusText = if (s.isPaired) "${s.museName} 再接続中..." else "未ペアリング",
            )
        }
        return outcome
    }

    internal fun handleAuthUnpaired(hangupReason: String, message: String) {
        val st = store
        val stillPaired = st?.loadPairing() != null
        if (!stillPaired) {
            stopBlePairing()
            linkStopDeferred?.complete(Unit)
            activeControlLink.set(null)
            if (st != null) {
                synchronized(pendingEndCallsLock) { prunePendingEndCallsLocked() }
                AvatarSync.reconcileAndLoadCache(st.dir) { st.loadPairing()?.ownerKey() ?: "" }
            } else {
                clearPendingEndCalls()
                appContext?.let { AvatarSync.clearCache(File(it.filesDir, "musegadget")) }
            }
            clearPrewarmedVoiceLink(clearVmCache = true)
            avatarSyncJob?.cancel()
            avatarSyncJob = null
            avatarSyncOwnerKey = ""
            hangupCall(hangupReason)
        }
        refreshStateFromDisk()
        _state.update { s ->
            if (s.isPaired || st?.loadPairing() != null) s else s.copy(
                pairedOwnerKey = "",
                pairedUsername = "",
                linkConnected = false,
                linkStatusText = "未ペアリング",
                avatarAssets = AvatarAssets(),
                museName = "Muse",
                pinnedNotice = "",
                transcriptText = "",
                setupOverrideStep = if (s.hasSdkToken) 2 else 1,
                errorSeverity = ErrorSeverity.AUTH_REQUIRED,
                pairingStatusText = message,
                errorMessage = message,
            )
        }
    }

    private suspend fun rotateDeviceTokenWithStatus(pairing: SavedPairing): Pair<Boolean, Int?> =
        rotationGate.run(pairing.refreshToken) {
            val st = store ?: return@run false to null
            val result = st.rotate(pairing) {
                MuseApi.refreshDeviceToken(
                    refreshToken = pairing.refreshToken,
                    deviceId = pairing.nodeId,
                    apiRoot = ServerHosts.apiRoot(pairing.apiUrlV2),
                    sdkToken = try { st.loadSdkToken() } catch (_: Exception) { null },
                )
            }
            if (result.first || result.second == 401) clearPrewarmedVoiceLink(clearVmCache = true)
            if (result.second == 401 && st.loadPairing() == null) {
                handleAuthUnpaired("refresh_rejected", "デバイストークンが拒否されました。再ペアリングしてください。")
            }
            result
        }

    internal fun levelForPercent(percent: Int, max: Int): Int = (percent * max / 100.0).roundToInt()

    internal fun buildDeviceDescription(nodeId: String): DeviceDescription {
        fun percentCommand(description: String) = JSONObject()
            .put("description", description)
            .put("required", JSONObject().put("percent", JSONObject()
                .put("type", "integer").put("description", "Absolute percentage from 0 to 100 inclusive.")))
            .put("optional", JSONObject())
        val healthCmd = JSONObject()
            .put("description", "Report uptime, free memory, Wi-Fi state, and Hey Muse wake-word status on Echo Show 5.")
            .put("required", JSONObject())
            .put("optional", JSONObject())
        val cardCmd = JSONObject()
            .put("description", "Show or clear a short text note on the Echo Show 5 ambient standby display.")
            .put("required", JSONObject().put("text", JSONObject().put("type", "string").put("description", "Note text to pin on screen, or empty string to clear.")))
            .put("optional", JSONObject())
        fun chatCommand(description: String, required: JSONObject, optional: JSONObject) = JSONObject()
            .put("description", description)
            .put("required", required)
            .put("optional", optional)
        val nameArg = JSONObject().put("type", "string")
            .put("description", "Spoken name of the side chat, or Main for the main chat.")
        return DeviceDescription(
            nodeId = nodeId,
            displayName = "Echo Show 5",
            version = MuseApi.APP_VERSION,
            modelId = "echo-show-5-cronos",
            modelName = "Amazon Echo Show 5 2nd Gen",
            guide = DEVICE_GUIDE_MD,
            commands = mapOf(
                "chat.current" to chatCommand(
                    "Report the chat destination of the current call and of the next call.",
                    JSONObject(), JSONObject(),
                ),
                "chat.list" to chatCommand(
                    "List Main and the registered side-chat names for voice calls.",
                    JSONObject(), JSONObject(),
                ),
                "chat.switch" to chatCommand(
                    "Choose the voice-call destination from the next call. The call in progress does not move.",
                    JSONObject().put("name", nameArg), JSONObject(),
                ),
                "chat.create" to chatCommand(
                    "Create a new side chat for voice calls. Requires confirmed=true after asking the user, because a first message is sent into the new chat.",
                    JSONObject().put("name", nameArg)
                        .put("confirmed", JSONObject().put("type", "boolean")
                            .put("description", "True only after the user agreed to create the chat.")),
                    JSONObject().put("select", JSONObject().put("type", "boolean")
                        .put("description", "Also select it for the next call (default true).")),
                ),
                "device.health" to healthCmd,
                "display.card" to cardCmd,
                "audio.set_volume" to percentCommand("Set media volume to the nearest supported step. Zero mutes playback."),
                "display.set_brightness" to percentCommand("Set manual system brightness. Zero means minimum, not screen off. Night dim still overrides brightness outside calls."),
            ) + MediaControls.descriptions.mapValues { (_, description) ->
                JSONObject().put("description", description)
                    .put("required", JSONObject()).put("optional", JSONObject())
            },
        )
    }

    private fun chatTargetsStore(): ChatTargetsStore? {
        val ctx = appContext ?: return null
        return ChatTargetsStore(File(File(ctx.filesDir, "musegadget"), "call-chats.json"))
    }

    // Build #14: chat.current / list / switch / create.
    private suspend fun executeChatCommand(name: String, params: JSONObject, ownerKey: String): JSONObject {
        fun err(reason: String) = JSONObject().put("ok", false).put("error", reason)
        if (store?.pairingMatchesOwner(ownerKey) != true) return err("unpaired")
        val chatStore = chatTargetsStore() ?: return err("device unavailable")
        val loaded = chatStore.load(ownerKey)
        if (loaded !is ChatTargetsStore.LoadResult.Ok) return err("chat destinations corrupted")
        val targets = loaded.targets
        return when (name) {
            "chat.current" -> JSONObject().put("ok", true).put(
                "payload",
                JSONObject()
                    .put("active", if (isCallActive) activeCallChatName else targets.selected)
                    .put("next", targets.selected),
            )
            "chat.list" -> JSONObject().put("ok", true).put(
                "payload",
                JSONObject().put(
                    "names",
                    org.json.JSONArray(listOf(ChatTargets.MAIN) + targets.threads.keys.sorted()),
                ).put("next", targets.selected),
            )
            "chat.switch" -> {
                val dest = params.optString("name", "").trim()
                if (dest.isEmpty()) return err("name is required")
                val normalized = if (dest.equals("main", true) || dest == "メイン") ChatTargets.MAIN else dest
                if (normalized != ChatTargets.MAIN && normalized !in targets.threads) {
                    return err("unknown chat name: $dest")
                }
                chatStore.save(ownerKey, targets.copy(selected = normalized))
                JSONObject().put("ok", true).put(
                    "payload",
                    JSONObject().put("next", normalized)
                        .put("note", "Applies from the next call. End this call and say Hey Muse again."),
                )
            }
            "chat.create" -> {
                val dest = params.optString("name", "").trim()
                if (dest.isEmpty()) return err("name is required")
                if (dest.equals("main", true) || dest == "メイン") return err("Main already exists")
                if (dest in targets.threads) return err("chat already exists: $dest")
                if (!params.optBoolean("confirmed", false)) return err("confirmation_required")
                val link = activeControlLink.get()
                if (link == null || link.ownerKey != ownerKey || !link.session.isReadyAndOpen) {
                    return err("not connected")
                }
                val nodeId = store?.loadPairing()?.nodeId ?: return err("unpaired")
                val threadId = java.util.UUID.randomUUID().toString()
                val sent = try {
                    link.session.sendChat(
                        "このチャットを Echo Muse での会話に使います。",
                        threadId,
                        nodeId,
                    )
                } catch (_: Exception) {
                    false
                }
                if (!sent) return err("could not create chat")
                val select = params.optBoolean("select", true)
                val updated = targets.copy(
                    selected = if (select) dest else targets.selected,
                    threads = targets.threads + (dest to threadId),
                )
                chatStore.save(ownerKey, updated)
                JSONObject().put("ok", true).put(
                    "payload",
                    JSONObject().put("created", dest).put("next", updated.selected)
                        .put("note", "Applies from the next call. End this call and say Hey Muse again."),
                )
            }
            else -> err("unknown command: $name")
        }
    }

    internal suspend fun dispatchDeviceCommand(name: String, params: JSONObject, ownerKey: String): JSONObject {
        if (commandPermissions.isPending(name, ownerKey, SystemClock.elapsedRealtime())) {
            return CommandPermissions.pendingError()
        }
        if (name.startsWith("chat.")) {
            return executeChatCommand(name, params, ownerKey)
        }
        val result = executeDeviceCommand(name, params, ownerKey)
        if (result.optString("error") != CommandPermissions.REQUIRED) return result
        return withContext(Dispatchers.Main.immediate) {
            if (store?.pairingMatchesOwner(ownerKey) != true) {
                JSONObject().put("ok", false).put("error", "unpaired")
            } else {
                commandPermissions.request(name, params, ownerKey, SystemClock.elapsedRealtime())
            }
        }
    }

    internal fun executeDeviceCommand(
        name: String,
        params: JSONObject,
        ownerKey: String? = null,
        onBeforeStateUpdateForTest: (() -> Unit)? = null,
    ): JSONObject {
        return when (name) {
            in MediaControls.descriptions -> {
                if (ownerKey == null || store?.pairingMatchesOwner(ownerKey) != true) {
                    return JSONObject().put("ok", false).put("error", "unpaired")
                }
                val ctx = appContext ?: return JSONObject().put("ok", false).put("error", "device unavailable")
                if (!MediaControls.hasAccess(ctx)) return CommandPermissions.missingAccess()
                MediaControls.execute(ctx, name)
            }
            "audio.set_volume", "display.set_brightness" -> {
                fun errorResult(reason: String) = JSONObject().put("ok", false).put("error", reason)
                val value = (params.opt("percent") as? Number)?.toDouble()
                if (value == null || value !in 0.0..100.0 || value % 1.0 != 0.0) {
                    return errorResult("percent must be an integer from 0 to 100")
                }
                if (ownerKey == null || store?.pairingMatchesOwner(ownerKey) != true) {
                    return errorResult("unpaired")
                }
                val ctx = appContext ?: return errorResult("device unavailable")
                val payload = JSONObject()
                if (name == "audio.set_volume") {
                    val audio = ctx.getSystemService(AudioManager::class.java)
                        ?: return errorResult("audio unavailable")
                    if (audio.isVolumeFixed) return errorResult("volume is fixed")
                    val stream = AudioManager.STREAM_MUSIC
                    val max = audio.getStreamMaxVolume(stream)
                    audio.setStreamVolume(stream, levelForPercent(value.toInt(), max), 0)
                    val actual = audio.getStreamVolume(stream)
                    payload.put("percent", (actual * 100.0 / max).roundToInt())
                        .put("level", actual).put("max_level", max)
                } else {
                    if (!Settings.System.canWrite(ctx)) {
                        return CommandPermissions.missingAccess()
                    }
                    val resolver = ctx.contentResolver
                    val level = levelForPercent(value.toInt(), 255).coerceAtLeast(1)
                    if (!Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS, level) ||
                        !Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
                    ) return errorResult("could not set manual brightness")
                    payload.put("percent", value.toInt()).put("level", level)
                        .put("night_dim_enabled", _state.value.nightDimEnabled)
                }
                JSONObject().put("ok", true).put("payload", payload)
            }
            "device.health" -> {
                val rt = Runtime.getRuntime()
                val s = _state.value
                val payload = JSONObject()
                    .put("uptime_seconds", SystemClock.elapsedRealtime() / 1000L)
                    .put("jvm_used_mb", (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024))
                    .put("wake_word_enabled", s.wakeWordEnabled)
                    .put("wake_listening_active", s.wakeListeningActive)
                    .put("hardware_mic_muted", s.hardwareMicMuted)
                JSONObject().put("ok", true).put("payload", payload)
            }
            "display.card" -> {
                val st = store
                if (ownerKey != null && st != null && !st.pairingMatchesOwner(ownerKey)) {
                    return JSONObject().put("ok", false).put("error", "unpaired")
                }
                val text = sanitizeDisplayText(params.optString("text", "")).trim().take(200)
                onBeforeStateUpdateForTest?.invoke()
                var accepted = true
                _state.update { prev ->
                    val ownerValid = ownerKey == null ||
                        ((st == null || st.pairingMatchesOwner(ownerKey)) &&
                            (prev.pairedOwnerKey == ownerKey || (st == null && prev.pairedOwnerKey.isEmpty())))
                    if (!ownerValid) {
                        accepted = false
                        prev
                    } else {
                        prev.copy(pinnedNotice = text)
                    }
                }
                if (!accepted) {
                    JSONObject().put("ok", false).put("error", "unpaired")
                } else {
                    JSONObject().put("ok", true).put("payload", JSONObject().put("pinned", text))
                }
            }
            else -> JSONObject().put("ok", false).put("error", "unknown command: $name")
        }
    }

    private fun restartAudioLoop() {
        val prev = audioLoopJob
        audioLoopJob = null
        ensureAudioLoop(waitForPrevious = prev)
    }

    private fun ensureAudioLoop(waitForPrevious: Job? = null) {
        if (audioLoopJob?.isActive == true) return
        audioLoopJob = scope.launch {
            if (waitForPrevious != null) {
                try {
                    waitForPrevious.cancelAndJoin()
                } catch (_: Exception) {
                }
            }
            while (isActive) {
                if (!_state.value.hasMicPermission) {
                    _state.update { it.copy(wakeListeningActive = false) }
                    delay(2000L)
                    continue
                }
                var record: AudioRecord? = null
                var detector: WakeWordDetector? = null
                try {
                    val sensitivity = _state.value.wakeSensitivity
                    detector = WakeWordDetector(sensitivity)
                    record = AndroidMic24kCapture().openRecord()
                    record.startRecording()

                    val frameShorts = ShortArray(RealtimeVoiceCall.FRAME_SAMPLES) // 960 samples @ 24 kHz = 40 ms
                    var zeroFrames = 0
                    var consecutiveReadErrors = 0

                    while (isActive && _state.value.hasMicPermission) {
                        var readTotal = 0
                        var readErr = 0
                        while (readTotal < frameShorts.size && isActive) {
                            val n = record.read(frameShorts, readTotal, frameShorts.size - readTotal)
                            if (n < 0) {
                                readErr = n
                                break
                            }
                            if (n == 0) {
                                delay(10L)
                                break
                            }
                            readTotal += n
                        }
                        if (readErr < 0) {
                            consecutiveReadErrors += 1
                            if (consecutiveReadErrors >= 5 || readErr == AudioRecord.ERROR_DEAD_OBJECT) {
                                throw IllegalStateException("AudioRecord read failed ($readErr)")
                            }
                            delay(20L)
                            continue
                        }
                        consecutiveReadErrors = 0
                        if (readTotal <= 0) continue

                        val nowElapsed = SystemClock.elapsedRealtime()
                        if (AndroidMic24kCapture.isPureDigitalSilence(frameShorts, readTotal)) {
                            zeroFrames = (zeroFrames + 1).coerceAtMost(1000)
                        } else {
                            zeroFrames = 0
                        }
                        val hwMuted = zeroFrames >= 15 // >= 0.6s pure zero samples from privacy FPGA gate

                        val callActive = isCallActive
                        if (_state.value.nightMemoRecording) {
                            val pcmBytes = AndroidMic24kCapture.shortsToLittleEndianBytes(frameShorts, readTotal)
                            var sumSq = 0.0
                            for (i in 0 until readTotal) {
                                val v = frameShorts[i].toDouble()
                                sumSq += v * v
                            }
                            val rms = if (readTotal > 0) kotlin.math.sqrt(sumSq / readTotal).toInt() else 0
                            onMemoFrame(pcmBytes, rms, nowElapsed)
                        } else if (callActive && !memoDeliveryInProgress) {
                            val pcmBytes = AndroidMic24kCapture.shortsToLittleEndianBytes(frameShorts, readTotal)
                            preRollBuffer.pushFrame(pcmBytes, nowElapsed)
                        }

                        if (detectorResetRequested.compareAndSet(true, false)) {
                            detector.reset()
                        }

                        val inCooldown = nowElapsed < _state.value.postHangupGuardUntilElapsedMs
                        val curState = _state.value
                        val shouldDetect = !callActive &&
                            !curState.nightMemoRecording &&
                            !inCooldown &&
                            curState.wakeWordEnabled &&
                            curState.suspendedVmId == null &&
                            curState.isPaired &&
                            curState.effectiveStage == ScreenStage.STANDBY &&
                            !hwMuted

                        var woke = false
                        if (shouldDetect) {
                            val amplified = ShortArray(readTotal) { i ->
                                (frameShorts[i].toInt() * 4).coerceIn(-32768, 32767).toShort()
                            }
                            woke = detector.feed24k(amplified, readTotal)
                        }

                        val cur = _state.value
                        if (woke || cur.wakeListeningActive != shouldDetect || cur.hardwareMicMuted != hwMuted) {
                            val score = if (woke) detector.takePeakScore() else 0f
                            _state.update { s ->
                                s.copy(
                                    wakeListeningActive = shouldDetect,
                                    hardwareMicMuted = hwMuted,
                                    lastWakeScore = if (score > 0f) score else s.lastWakeScore,
                                )
                            }
                        }

                        if (woke && !isCallActive) {
                            detector.reset()
                            startVoiceCall()
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Audio capture loop restarting after error: ${e.message}")
                    _state.update { it.copy(wakeListeningActive = false) }
                    delay(1500L)
                } finally {
                    try {
                        record?.stop()
                    } catch (_: Exception) {
                    }
                    try {
                        record?.release()
                    } catch (_: Exception) {
                    }
                    try {
                        detector?.close()
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    private fun isNetworkOnline(): Boolean {
        val ctx = appContext ?: return false
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
}

class EchoMuseService : Service() {
    companion object {
        const val CHANNEL_ID = "echomuse_resident"
        const val NOTIFICATION_ID = 1001

        fun start(context: Context) {
            val intent = Intent(context, EchoMuseService::class.java)
            context.startForegroundService(intent)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification())
        EchoMuseRuntime.initialize(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        EchoMuseRuntime.initialize(this)
        EchoMuseRuntime.refreshPermissions()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(
            CHANNEL_ID,
            "Echo Muse 常駐サービス",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Hey Muse ウェイクワード待受と Muse 接続を維持します"
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(): Notification {
        val pi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Echo Muse")
            .setContentText("Muse スマートディスプレイ待受中")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }
}

class AdminCommandReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_SET_TOKEN = "jp.nuits.echomuse.ACTION_SET_TOKEN"
        const val ACTION_START_PAIRING = "jp.nuits.echomuse.ACTION_START_PAIRING"
        const val ACTION_STOP_PAIRING = "jp.nuits.echomuse.ACTION_STOP_PAIRING"
        const val ACTION_START_CALL = "jp.nuits.echomuse.ACTION_START_CALL"
        const val ACTION_HANGUP = "jp.nuits.echomuse.ACTION_HANGUP"
        const val ACTION_TOGGLE_WAKEWORD = "jp.nuits.echomuse.ACTION_TOGGLE_WAKEWORD"
        // Build #9: clear the registered-phone lock (e.g. after changing phones).
        // adb shell am broadcast -a jp.nuits.echomuse.ACTION_CLEAR_PHONE_REGISTRATION \
        //   -n jp.nuits.echomuse/.service.AdminCommandReceiver
        const val ACTION_CLEAR_PHONE_REGISTRATION =
            "jp.nuits.echomuse.ACTION_CLEAR_PHONE_REGISTRATION"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val act = intent?.action ?: return
        EchoMuseRuntime.initialize(context)
        when (act) {
            ACTION_SET_TOKEN -> {
                val tok = intent.getStringExtra("token") ?: ""
                val res = EchoMuseRuntime.setSdkToken(tok)
                resultCode = if (res.isSuccess) 0 else 1
                resultData = if (res.isSuccess) {
                    "OK: ${EchoMuseRuntime.state.value.sdkTokenFingerprint}"
                } else {
                    "ERROR: ${res.exceptionOrNull()?.message}"
                }
            }
            ACTION_START_PAIRING -> {
                EchoMuseRuntime.openSetupStep(2)
                EchoMuseRuntime.startBlePairing()
                resultCode = 0
                resultData = "OK: BLE advertising as ${EchoMuseRuntime.state.value.bleName}"
            }
            ACTION_STOP_PAIRING -> {
                EchoMuseRuntime.stopBlePairing()
                resultCode = 0
                resultData = "OK: stopped"
            }
            ACTION_START_CALL -> {
                EchoMuseRuntime.startVoiceCall()
                resultCode = 0
                resultData = "OK: starting call"
            }
            ACTION_HANGUP -> {
                EchoMuseRuntime.hangupCall()
                resultCode = 0
                resultData = "OK: hangup"
            }
            ACTION_CLEAR_PHONE_REGISTRATION -> {
                EchoMuseRuntime.clearPhoneRegistration()
                resultCode = 0
                resultData = "OK: phone registration cleared"
            }
            ACTION_TOGGLE_WAKEWORD -> {
                val next = !EchoMuseRuntime.state.value.wakeWordEnabled
                EchoMuseRuntime.setWakeWordEnabled(next)
                resultCode = 0
                resultData = "OK: wakeWordEnabled=$next"
            }
            "jp.nuits.echomuse.ACTION_PREVIEW_UI" -> {
                val mode = intent.getStringExtra("mode") ?: "reset"
                EchoMuseRuntime.applyUiPreview(mode)
                resultCode = 0
                resultData = "OK: preview=$mode"
            }
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == Intent.ACTION_BOOT_COMPLETED) {
            EchoMuseService.start(context)
            try {
                context.startActivity(
                    Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (_: Exception) {
            }
        }
    }
}
