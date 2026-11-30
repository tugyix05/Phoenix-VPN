package com.phoenix.phoenixvpn.vpn

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.wireguard.android.backend.Backend
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Statistics
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import com.google.firebase.crashlytics.FirebaseCrashlytics
import com.phoenix.phoenixvpn.network.EndpointInfo
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import javax.net.ssl.HttpsURLConnection

enum class TunnelConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    DISCONNECTING,
    ERROR
}

data class VpnUiState(
    val connectionState: TunnelConnectionState = TunnelConnectionState.DISCONNECTED,
    val activeTunnelName: String? = null,
    val rxBytes: Long = 0,
    val txBytes: Long = 0,
    val errorMessage: String? = null,
    /** True once a REAL handshake has landed for the current session (v1.40). */
    val handshakeLive: Boolean = false,
    /** Live handshake latency (ms from flow UP to handshake), not the stored list ms. */
    val livePingMs: Long? = null
)

class WireGuardManager(private val context: Context) {
    private val scope = CoroutineScope(Dispatchers.Main + Job())
    private var statsJob: Job? = null
    private var livePingJob: Job? = null
    private var autoTunnelJob: Job? = null
    private var periodicCheckJob: Job? = null

    private val backend: Backend by lazy {
        GoBackend(context.applicationContext)
    }

    private val _vpnState = MutableStateFlow(VpnUiState())
    val vpnState: StateFlow<VpnUiState> = _vpnState.asStateFlow()

    // Current walk candidate, for the UI mirror: walkEndpoints sets this
    // on every attempt (manual AND auto) and clears it when the walk
    // ends, so the hero can show "Connecting… <id>" during manager-scope
    // auto walks that carry no onCandidate callback.
    private val _walkCandidate = MutableStateFlow<EndpointInfo?>(null)
    val walkCandidate: StateFlow<EndpointInfo?> = _walkCandidate.asStateFlow()

    // v1.74: whether a walk is running (manual, auto, or failover),
    // for the immediate-connecting indicator. walkEndpoints sets this
    // true before the probe loop and false in its finally — the UI
    // layer mirrors it into PhoenixUiState.connecting, so the hero
    // spins from the walk's start (probe round included), not from
    // the first winner. Display-only signal; the walk never reads it.
    private val _walkActive = MutableStateFlow(false)
    val walkActive: StateFlow<Boolean> = _walkActive.asStateFlow()

    /**
     * v1.64 (P-Tunnel flow): fires when the watchdog confirms the current
     * endpoint is unusable — rx stalled through the grace period, or the
     * handshake went stale after having landed. v1.79: also fires when
     * the internet-health probe (generate_204 through the tunnel) fails
     * twice in a row while the underlying network is up — the rx-stall
     * watchdog is blind to that state by design (the ping's TCP
     * responses ARE rx). The UI layer fails over with a walk from the
     * successor (never a same-endpoint re-draw: single-endpoint on/off
     * looping is gone). Never fires while the user is driving (manual off).
     */
    private val _endpointDeadEvent = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val endpointDeadEvent: SharedFlow<Unit> = _endpointDeadEvent.asSharedFlow()

    /**
     * v1.62: fires on every underlying-network loss (NetworkCallback
     * onLost), before the debounced auto-tunnel rules run. The UI
     * layer uses it as the P-Tunnel-style feed rule's network trigger:
     * if a new feed is pending, the next walk starts from the new
     * feed's #1. Firing here (not in the rules) keeps the trigger
     * independent of whether auto-run is enabled.
     */
    private val _networkLostEvent = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val networkLostEvent: SharedFlow<Unit> = _networkLostEvent.asSharedFlow()

    private var currentTunnel: PhoenixTunnel? = null

    /** Pure handshake RTT (ms) from the last startTunnelAndAwaitHandshake —
     *  measured from tunnel-UP to handshake-complete, excluding setup. */
    @Volatile
    var lastHandshakeMs: Long? = null
        private set
    /** Last exception a startTunnelAndAwaitHandshake attempt threw (v1.56
     *  probe): null on clean timeout/landed attempts. Read by the probe
     *  so a thrown reason is visible in Log.e instead of the stripped
     *  Log.d line. */
    @Volatile
    var lastDrawError: Throwable? = null
        private set
    private var currentConfig: Config? = null

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var vpnNetworkCallback: ConnectivityManager.NetworkCallback? = null

    /**
     * Serializes every backend.setState() call. GoBackend keeps its tunnel
     * state (currentTunnel / currentTunnelHandle / currentConfig) in plain
     * unsynchronized fields, so concurrent setState() calls from the
     * failover loop, the network callback, the watchdog and the auto-run
     * rules can interleave and wedge the backend (stuck "connecting",
     * occasional native crash).
     */
    private val backendMutex = Mutex()
    /**
     * elapsedRealtime() of the last completed setState(DOWN). Before the
     * next setState(UP) we wait out [DOWN_UP_SETTLE_MS]: GoBackend's DOWN
     * tears the old tunnel down via VpnService.stopSelf(), whose onDestroy()
     * only runs later on the main thread — and that delayed onDestroy()
     * nulls the backend's current tunnel fields. Bringing a new tunnel UP
     * before it lands lets the stale onDestroy() kill the fresh tunnel
     * (TUN_CREATION_ERROR / dead handshake).
     */
    private var lastDownAt = 0L

    // Auto-tunnel state — the master switch is purely user-controlled and is
    // NEVER changed programmatically.
    private var isAutoRunEnabled = false
    private var userOverride = false

    // SharedPreferences-backed store (same file the UI layer uses — every
    // property reads prefs fresh, so this instance never goes stale).
    // The auto walk reads the base .conf and the cached list from here.
    private val endpointStore: EndpointStore by lazy { EndpointStore(context) }

    // Raw-UDP handshake prober (v1.72 parallel walk): probes without
    // touching the backend, so all candidates can be tried at once.
    private val prober = WgProber()

    // Manager-scope auto walk (v1.72 parallel walk): runs the same
    // probe-first walk as manual, so auto works with the app closed too.
    private var autoWalkJob: Job? = null

    // P-Tunnel rule: a walk that exhausted every candidate stays stopped
    // until a manual ON or a new feed. Without this, the 15s periodic
    // check would re-walk forever on a dead list.
    @Volatile
    private var autoWalkExhausted = false

    fun isAutoWalkExhausted(): Boolean = autoWalkExhausted
    fun setAutoWalkExhausted() { autoWalkExhausted = true }
    fun clearAutoWalkExhausted() { autoWalkExhausted = false }
    fun cancelAutoWalk() {
        autoWalkJob?.cancel()
        autoWalkJob = null
    }

    // Current underlying network (not the VPN network).
    private var currentUnderlyingNetwork: Network? = null
    /** Last-seen VALIDATED state of the underlying network (for edge detection). */
    private var wasValidated = false

    init {
        registerNetworkCallback()
    }

    class PhoenixTunnel(
        private val name: String,
        private val onStateChanged: (Tunnel.State) -> Unit
    ) : Tunnel {
        private val safeInterfaceName = sanitizeInterfaceName(name)
        override fun getName(): String = safeInterfaceName
        override fun onStateChange(newState: Tunnel.State) {
            onStateChanged(newState)
        }

        companion object {
            fun sanitizeInterfaceName(rawName: String): String {
                val filtered = rawName.filter {
                    it in 'a'..'z' || it in 'A'..'Z' || it == '_' || it == '-'
                        || it in '0'..'9'
                }
                val truncated = filtered.take(15).trimEnd('_', '-')
                return if (truncated.isEmpty() || Tunnel.isNameInvalid(truncated)) "wg0" else truncated
            }
        }
    }

    /** Tunnel interface name for an endpoint id ("1.2.3.4:500" -> "1234500"-ish). */
    fun tunnelNameFor(endpointId: String): String =
        PhoenixTunnel.sanitizeInterfaceName(endpointId)

    // ============================================================
    //  Public API
    // ============================================================

    fun setAutoRun(enabled: Boolean) {
        isAutoRunEnabled = enabled
        if (enabled) {
            userOverride = false
            startPeriodicCheck()
            scope.launch {
                checkAndApplyAutoTunnelRules(immediate = true)
            }
        } else {
            autoTunnelJob?.cancel()
            autoTunnelJob = null
            stopPeriodicCheck()
        }
    }

    fun setUserOverride(override: Boolean) {
        userOverride = override
    }

    fun isUserOverride(): Boolean = userOverride

    fun isAutoRunEnabled(): Boolean = isAutoRunEnabled

    /** Notification "ရပ်ရန်": manual-off semantics — override sticks, tunnel down. */
    fun handleNotificationStop() {
        userOverride = true
        scope.launch(Dispatchers.IO) {
            stopTunnel()
        }
    }

    fun checkVpnPermission(): Intent? {
        return VpnService.prepare(context)
    }

    suspend fun startTunnel(name: String, configContent: String) = withContext(Dispatchers.IO) {
        try {
            _vpnState.update {
                it.copy(
                    connectionState = TunnelConnectionState.CONNECTING,
                    activeTunnelName = name,
                    errorMessage = null
                )
            }

            VpnForegroundService.start(context)

            val parsedConfig = Config.parse(
                ByteArrayInputStream(configContent.toByteArray(Charsets.UTF_8))
            )
            currentConfig = parsedConfig

            val tunnel = PhoenixTunnel(name) { newState ->
                handleBackendState(name, newState)
            }
            currentTunnel = tunnel

            val resultState = setBackendState(tunnel, Tunnel.State.UP, parsedConfig)
            handleBackendState(name, resultState)
            // Service is already in the foreground (or was just re-delivered
            // via startForegroundService on the running service): mirror the
            // connected state into its notification.
            VpnForegroundService.updateTunnelState(context, connected = true)
            startStatsPolling(tunnel)
            acquireLocks()
        } catch (e: Exception) {
            // Failure cleanup is quiet: it must NOT set the user override
            // (that is reserved for an explicit manual-off). Auto-run stays
            // armed so a later retry can still fire.
            VpnForegroundService.stopQuiet(context)
            _vpnState.update {
                it.copy(
                    connectionState = TunnelConnectionState.ERROR,
                    errorMessage = e.localizedMessage ?: "Failed to connect tunnel"
                )
            }
        }
    }

    /**
     * Bring the tunnel DOWN.
     *
     * @param keepService when true, the foreground service (and its
     * notification) is kept alive while the tunnel goes down. Used for the
     * automatic no-internet stop: on internet return, [startTunnel] can then
     * re-establish the tunnel without a background startForegroundService()
     * call, which Android 12+ would reject with
     * ForegroundServiceStartNotAllowedException. The notification is updated
     * to the honest idle state. Manual paths keep the default false: a real
     * manual-off stops the service entirely.
     */
    suspend fun stopTunnel(keepService: Boolean = false) = withContext(Dispatchers.IO) {
        // A stop always wins over a manager auto walk — including the
        // between-attempts gap, where currentTunnel is already null.
        // (The manual walk runs in the caller's scope, not autoWalkJob,
        // so it is unaffected.)
        autoWalkJob?.cancel()
        autoWalkJob = null
        val tunnel = currentTunnel ?: return@withContext
        try {
            _vpnState.update { it.copy(connectionState = TunnelConnectionState.DISCONNECTING) }
            stopStatsPolling()
            releaseLocks()
            val resultState = setBackendState(tunnel, Tunnel.State.DOWN, null)
            handleBackendState(tunnel.name, resultState)
            currentTunnel = null
            currentConfig = null
            if (keepService) {
                VpnForegroundService.updateTunnelState(context, connected = false)
            } else {
                // Quiet stop: manual-off callers (notification "ရပ်ရန်",
                // power-button off) already set the user override
                // explicitly before calling. Internal callers (failover,
                // endpoint switch) must NOT poison it.
                VpnForegroundService.stopQuiet(context)
            }
        } catch (e: Exception) {
            if (!keepService) {
                VpnForegroundService.stopQuiet(context)
            }
            _vpnState.update {
                it.copy(
                    connectionState = TunnelConnectionState.ERROR,
                    errorMessage = e.localizedMessage ?: "Failed to stop tunnel"
                )
            }
        }
    }

    // ============================================================
    //  Connect with handshake wait (failover primitive)
    // ============================================================
    // Bring the tunnel UP for one endpoint and wait for the first handshake
    // response (rx > 0) up to [timeoutMs]. True = handshake completed: the
    // tunnel stays UP, stats polling runs, locks are held (same connected
    // state as [startTunnel]). False = timeout/failure: the tunnel is
    // brought back DOWN and the foreground service stopped, so the caller
    // can try the next endpoint. Never touches the auto-run rules.
    // [isTestDraw] (v1.54, live-measure only): a successful draw must
    // NEVER look like a real connection — no CONNECTED state, no
    // notification flip, no stats loop, no locks. The tunnel is UP at
    // the backend level and the caller stops it; the UI state stays
    // CONNECTING with this name until that stop lands.
    suspend fun startTunnelAndAwaitHandshake(
        name: String,
        configContent: String,
        timeoutMs: Long = 5000L,
        isTestDraw: Boolean = false
    ): Boolean = withContext(Dispatchers.IO) {
        var tunnel: PhoenixTunnel? = null
        // Reset at the start: early returns (e.g. setState timeout) must not
        // leave a stale value from a previous attempt.
        lastHandshakeMs = null
        lastDrawError = null
        // Stuck watchdog (v1.26): a single attempt can never legitimately
        // exceed the 15s setState timeout + 5s handshake poll + slack. Still
        // inside after 30s → wedged at the native level → non-fatal to
        // Crashlytics so it auto-reports with zero user action.
        val attemptJob = coroutineContext.job
        val attemptDone = AtomicBoolean(false)
        val watchdog = scope.launch {
            delay(STUCK_WATCHDOG_MS)
            if (!attemptJob.isCancelled && attemptDone.compareAndSet(false, true)) {
                withContext(Dispatchers.IO) { reportStuckAttempt(name) }
            }
        }
        attemptJob.invokeOnCompletion {
            attemptDone.set(true)
            watchdog.cancel()
        }
        try {
            _vpnState.update {
                it.copy(
                    connectionState = TunnelConnectionState.CONNECTING,
                    activeTunnelName = name,
                    errorMessage = null
                )
            }

            // The foreground service stays up across failover attempts
            // (started once here, stopped quietly only when every attempt
            // fails). Per-attempt stop/start churn used to poison the user
            // override via ACTION_STOP's manual-off semantics.
            VpnForegroundService.start(context)

            val parsedConfig = Config.parse(
                ByteArrayInputStream(configContent.toByteArray(Charsets.UTF_8))
            )
            currentConfig = parsedConfig

            // Empty state callback: _vpnState is driven manually below, so a
            // racy backend UP event can't mark us CONNECTED before the
            // handshake is confirmed (timestamp) or the first data byte
            // arrives.
            tunnel = PhoenixTunnel(name) { }
            currentTunnel = tunnel

            // Wall-clock baseline for handshake-timestamp detection: a
            // handshake timestamp at/after this proves the handshake
            // completed during THIS attempt (a stale value from an
            // earlier session can't pass). Captured before setState(UP)
            // so a handshake racing the call still counts.
            val attemptStartWallMs = System.currentTimeMillis()

            try {
                setBackendState(tunnel, Tunnel.State.UP, parsedConfig)
            } catch (te: TimeoutCancellationException) {
                // Wedged backend: fail THIS attempt cleanly so the caller
                // tries the next endpoint instead of hanging "connecting".
                Log.e(TAG, "setState UP timed out for $name")
                lastDrawError = te
                tunnel?.let { t ->
                    try {
                        setBackendState(t, Tunnel.State.DOWN, null)
                    } catch (_: Exception) {
                    }
                }
                handleBackendState(name, Tunnel.State.DOWN)
                currentTunnel = null
                currentConfig = null
                return@withContext false
            }

            var handshakeOk = false
            // Pure handshake baseline (wall-clock): tunnel is UP, handshake
            // init sent. Using the peer's handshake timestamp avoids the
            // 250ms poll quantization — this is the true network RTT.
            val tunnelUpWallMs = System.currentTimeMillis()
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            while (SystemClock.elapsedRealtime() < deadline) {
                if (!isActive) break
                val stats = try {
                    backend.getStatistics(tunnel)
                } catch (_: Exception) {
                    null
                }
                val rx = stats?.totalRx() ?: 0L
                // Fast path: handshake completed during THIS attempt — works
                // on idle lines with zero traffic (no need to wait for data).
                // Slow path: first data bytes arrived. Either proves the
                // endpoint is alive.
                var hsWallMs: Long? = null
                val hsDone = stats?.peers()?.any { k ->
                    val t = stats.peer(k)?.latestHandshakeEpochMillis() ?: 0L
                    if (t >= attemptStartWallMs) hsWallMs = t
                    t >= attemptStartWallMs
                } == true
                if (hsDone) {
                    // Pure handshake RTT, excluding tunnel setup.
                    hsWallMs?.let { lastHandshakeMs = it - tunnelUpWallMs }
                    handshakeOk = true
                    break
                }
                if (rx > 0) {
                    handshakeOk = true
                    break
                }
                delay(250)
            }

            if (!handshakeOk) {
                try {
                    setBackendState(tunnel, Tunnel.State.DOWN, null)
                } catch (_: Exception) {
                }
                handleBackendState(name, Tunnel.State.DOWN)
                currentTunnel = null
                currentConfig = null
                return@withContext false
            }

            if (isTestDraw) {
                // Test draw only: stay out of the real-connection
                // machinery entirely (see the [isTestDraw] note above).
                // The backend tunnel is UP and the handshake is
                // confirmed; the caller stops it right after.
                true
            } else {
                handleBackendState(name, Tunnel.State.UP)
                VpnForegroundService.updateTunnelState(context, connected = true)
                startStatsPolling(tunnel)
                acquireLocks()
                true
            }
        } catch (e: Exception) {
            if (e is TimeoutCancellationException) {
                // A DOWN-path timeout (UP timeouts are handled above):
                // attempt failure, not a user cancellation.
                Log.e(TAG, "setState DOWN timed out for $name")
                currentTunnel = null
                currentConfig = null
                _vpnState.update {
                    it.copy(
                        connectionState = TunnelConnectionState.DISCONNECTED,
                        activeTunnelName = null,
                        errorMessage = null
                    )
                }
                return@withContext false
            }
            if (e is kotlinx.coroutines.CancellationException) {
                // Cancelled mid-attempt (user tapped again): don't leak a
                // half-up tunnel behind a stuck CONNECTING. NonCancellable
                // so the DOWN actually runs despite the cancellation.
                withContext(NonCancellable) {
                    try {
                        tunnel?.let { setBackendState(it, Tunnel.State.DOWN, null) }
                    } catch (_: Exception) {
                    }
                }
                currentTunnel = null
                currentConfig = null
                _vpnState.update {
                    it.copy(
                        connectionState = TunnelConnectionState.DISCONNECTED,
                        activeTunnelName = null,
                        errorMessage = null
                    )
                }
                throw e
            }
            lastDrawError = e
            Log.d(TAG, "connect $name failed: ${e.message}")
            try {
                currentTunnel?.let { setBackendState(it, Tunnel.State.DOWN, null) }
            } catch (_: Exception) {
            }
            currentTunnel = null
            currentConfig = null
            _vpnState.update {
                it.copy(
                    connectionState = TunnelConnectionState.DISCONNECTED,
                    activeTunnelName = null,
                    errorMessage = null
                )
            }
            false
        }
    }

    /**
     * v1.72 parallel probe-first walk (first-wins, shared by manual and
     * auto — replaces the v1.64 two-speed sequential walk): one probe
     * round fires raw-UDP handshake initiations at EVERY candidate in
     * parallel (v1.77 R1: 2 fresh sockets/flows per endpoint = 2 draws
     * each round), and the first response wins. The winner then gets ONE
     * real tunnel attempt ([startTunnelAndAwaitHandshake], 5s) — v1.77
     * R2: the tunnel binds the winning probe flow's local port
     * (ListenPort), so the proven-live flow becomes the tunnel's flow
     * instead of a fresh ephemeral draw. If that fails, the next
     * responder (in response order) is tried. If a round finds no
     * responder within [PROBE_ROUND_TIMEOUT_MS], ALL candidates are
     * re-rolled with fresh sockets. The walk gives up after
     * [MAX_PROBE_ROUNDS] rounds with no winner and returns null
     * (exhaustion — never an endpoint-death verdict; a later manual ON
     * or new feed retries). Candidates = the full cached list in
     * publisher order (bundled trio only if no feed), minus
     * user-deleted, edits resolved, minus [excludeId] (manual is never
     * in the list). A pending new feed only clears its flag here —
     * start position is moot when every candidate is probed in
     * parallel, so [startId] is accepted for call-site compatibility
     * but no longer orders anything. The first handshake wins and
     * becomes the new last-connected.
     * [onCandidate] reports the winner being tunnel-attempted (the
     * manual walk uses it for its "Connecting… <id>" line).
     * [walkCandidate] mirrors the same winner for the UI, so auto
     * walks (no onCandidate) show it too.
     * Why probe-first: the attempt primitive is a full GoBackend tunnel
     * start (VpnService, one tunnel at a time, backend mutex + DOWN/UP
     * settle) — parallel tunnel starts would serialize and churn, so
     * the parallel part is raw-UDP probes only, and exactly ONE tunnel
     * is ever started. A late probe response can never switch the
     * tunnel: responders are only read inside the round, and the tunnel
     * is started only for the chosen winner.
     */
    suspend fun walkEndpoints(
        conf: String,
        startId: String?,
        excludeId: String?,
        onCandidate: ((EndpointInfo) -> Unit)? = null
    ): EndpointInfo? {
        val published = endpointStore.walkList()
        if (published.isEmpty()) return null
        // Consume the pending-feed flag (kept from the sequential walk):
        // the flag must not linger, even though start position is moot
        // when every candidate is probed in parallel.
        if (endpointStore.feedRestartPending) {
            endpointStore.feedRestartPending = false
        }
        val candidates = published.filter { it.id != excludeId }
        if (candidates.isEmpty()) return null
        // v1.74: publish walk-active BEFORE the probe loop (not on the
        // early returns above, so an empty list never flashes it).
        _walkActive.value = true
        // v1.77 R7: NAT mapping diagnostic — fire-and-forget, never
        // blocks the walk (two STUN binding requests, logs only).
        scope.launch { StunMapper.probeAndLog() }
        try {
            repeat(MAX_PROBE_ROUNDS) { round ->
                currentCoroutineContext().ensureActive()
                val responders = prober.probeRound(
                    candidates, PROBE_ROUND_TIMEOUT_MS, PROBE_RESPONDER_GRACE_MS
                )
                for (result in responders) {
                    val winner = result.endpoint
                    currentCoroutineContext().ensureActive()
                    onCandidate?.invoke(winner)
                    _walkCandidate.value = winner
                    // v1.77 R2: the tunnel binds the WINNING probe flow's
                    // local port (ListenPort) instead of a fresh ephemeral
                    // one — the flow the probe just proved live becomes
                    // the tunnel's flow. The probe socket is already
                    // closed (probeRound's finally); the gap to the bind
                    // is the 500ms DOWN/UP settle, far inside the CGNAT
                    // mapping lifetime. If the port is taken meanwhile,
                    // the bind fails cleanly and the next responder is
                    // tried — same as any other attempt failure.
                    val cfg = setListenPort(swapEndpoint(conf, winner.id), result.localPort)
                    Log.i(TAG, "R2: winner ${winner.id} probe port ${result.localPort} " +
                        "rtt ${result.rttMs}ms -> ListenPort=${result.localPort}")
                    val ok = try {
                        startTunnelAndAwaitHandshake(
                            tunnelNameFor(winner.id), cfg, WALK_TIMEOUT_MS
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Exception) {
                        false
                    }
                    if (ok) {
                        Log.i(TAG, "R2: port ${result.localPort} handshake OK " +
                            "(${lastHandshakeMs}ms) — winner flow became the tunnel")
                        endpointStore.currentEndpoint = winner.id
                        if (endpointStore.explicitEndpoint != null &&
                            endpointStore.explicitEndpoint != endpointStore.manualEndpoint
                        ) {
                            endpointStore.explicitEndpoint = null
                        }
                        return winner
                    }
                    Log.i(TAG, "R2: port ${result.localPort} tunnel attempt failed " +
                        "— try the next responder in response order.")
                    // Tunnel start failed for this responder (fresh draw)
                    // — try the next responder in response order.
                }
                // No responder, or every responder's tunnel start failed:
                // re-roll ALL candidates with fresh sockets next round.
                Log.i(TAG, "Walk round ${round + 1}: no winner — re-rolling")
            }
            return null
        } finally {
            _walkCandidate.value = null
            _walkActive.value = false
        }
    }

    /**
     * v1.72 auto-connect entry point (parallel probe-first walk): the
     * auto-run rules no longer start one default endpoint and re-roll
     * it forever — they run the same parallel walk as manual, in
     * manager scope, so auto works with the app closed too. Guards: auto must be on, no user
     * override, no walk already running, nothing connected/connecting,
     * VPN permission granted (without it every attempt would fail and
     * burn the walk into exhaustion — skip silently and retry later),
     * and a base .conf must exist. On exhaustion the flag sticks until
     * a manual ON or a new feed clears it.
     */
    fun requestAutoWalk() {
        if (!isAutoRunEnabled || userOverride) return
        if (autoWalkExhausted) return
        if (autoWalkJob?.isActive == true) return
        val state = _vpnState.value.connectionState
        if (state == TunnelConnectionState.CONNECTED ||
            state == TunnelConnectionState.CONNECTING
        ) return
        if (checkVpnPermission() != null) return
        val conf = endpointStore.baseConf ?: return
        // No-internet pre-check (user 2026-11-03): never start an auto
        // walk without a LIVE validated underlying network. Skip
        // silently WITHOUT setting exhausted — the 15s periodic check
        // or the next validated event retries. Rule 1's caps check can
        // pass on a stale cache; this fresh scan does not trust it, so
        // a walk cancelled mid-cycle by a flap does not restart while
        // the real networks are still down.
        if (!hasLiveUsableNetwork()) return
        autoWalkJob = scope.launch(Dispatchers.IO) {
            try {
                if (walkEndpoints(conf, startId = null, excludeId = null) != null) {
                    autoWalkExhausted = false
                } else {
                    autoWalkExhausted = true
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Log.e(TAG, "Auto walk failed", e)
                autoWalkExhausted = true
            }
        }
    }

    /**
     * Live usable-network scan: a FRESH pass over all underlying
     * networks for NOT_VPN + INTERNET + VALIDATED. Unlike
     * getUnderlyingNetworkCapabilities(), this never trusts the cached
     * currentUnderlyingNetwork — a stale-green cache must not
     * green-light a walk while the real networks are down.
     */
    private fun hasLiveUsableNetwork(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE)
            as? ConnectivityManager ?: return false
        for (network in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(network) ?: continue
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            ) {
                return true
            }
        }
        return false
    }

    /**
     * Stuck watchdog reporter (v1.26): a connect attempt still inside after
     * [STUCK_WATCHDOG_MS] is wedged at the native level (no Kotlin timeout
     * can interrupt it). Records a non-fatal to Crashlytics with the recent
     * log lines attached, so the failure auto-reports with zero user action.
     * Never throws — diagnostics must not break the VPN path.
     */
    private fun reportStuckAttempt(name: String) {
        try {
            val c = FirebaseCrashlytics.getInstance()
            c.setCustomKey("stuck_endpoint", name)
            c.setCustomKey("stuck_phase", "connect_attempt")
            c.log("Stuck watchdog fired for $name — recent log:")
            readRecentLogLines().forEach { c.log(it) }
            c.recordException(RuntimeException("VPN connect stuck >30s: $name"))
            Log.e(TAG, "Stuck watchdog: recorded non-fatal for $name")
        } catch (_: Exception) {
        }
    }

    private fun readRecentLogLines(): List<String> {
        return try {
            val proc = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-v", "time"))
            val out = proc.inputStream.bufferedReader().readText()
            proc.waitFor()
            out.lines()
                .filter { it.contains("PhoenixVpnManager") || it.contains("GoBackend") || it.contains("WireGuard") }
                .takeLast(60)
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** Replace the Endpoint line in the [Peer] section with the given value. */
    fun swapEndpoint(confText: String, endpoint: String): String {
        // The fetched .confs carry a single peer; replacing every Endpoint
        // line keeps multi-peer files consistent too. (No $ anchor: `.`
        // already stops at end-of-line, and `$` would clash with Kotlin
        // string templates.)
        return confText.replace(
            Regex("(?im)^\\s*Endpoint\\s*=.*"),
            "Endpoint = $endpoint"
        )
    }

    /**
     * v1.77 R2: set (or replace) the ListenPort line in the [Interface]
     * section to [port] — the winning probe flow's local port, so the
     * tunnel binds the flow the probe just proved live. Mechanism
     * (verified against the stock stack, no backend fork): the stock
     * wireguard-android Config parser reads `ListenPort` into
     * Interface.listenPort, GoBackend serializes it as UAPI
     * `listen_port=N`, and wireguard-go's UAPI handler sets
     * device.net.port = N and rebinds on exactly that port
     * (BindUpdate → bind.Open(port)). A port outside 1..65535, or a
     * conf with no [Interface] section, returns the conf unchanged —
     * the attempt then proceeds exactly as v1.76 did (ephemeral port),
     * so a bad port can never break a connect. A port taken between
     * probe-close and tunnel-bind fails the attempt cleanly (bind
     * error → next responder), same as any other attempt failure.
     */
    fun setListenPort(confText: String, port: Int): String {
        if (port !in 1..65535) return confText
        val existing = Regex("(?im)^\\s*ListenPort\\s*=.*")
        if (existing.containsMatchIn(confText)) {
            // Plain-String overload (same pattern as swapEndpoint): the
            // replacement holds only the port digits, so no $ or \ can
            // be misread as a group reference.
            return existing.replaceFirst(confText, "ListenPort = $port")
        }
        val interfaceHeader = Regex("(?im)^\\[Interface\\]\\s*$")
        if (!interfaceHeader.containsMatchIn(confText)) return confText
        return interfaceHeader.replaceFirst(confText, "[Interface]\nListenPort = $port")
    }

    /**
     * The ONLY way to call backend.setState(). Serializes callers, enforces
     * the DOWN→UP settle, and hard-bounds setState(UP) with a timeout so a
     * wedged backend can never leave the UI stuck at "connecting" forever —
     * it becomes a clean attempt failure instead.
     */
    private suspend fun setBackendState(
        tunnel: PhoenixTunnel,
        state: Tunnel.State,
        config: Config?,
        settleMs: Long = DOWN_UP_SETTLE_MS
    ): Tunnel.State = backendMutex.withLock {
        if (state == Tunnel.State.UP) {
            val waitMs = settleMs - (SystemClock.elapsedRealtime() - lastDownAt)
            if (waitMs > 0) delay(waitMs)
        }
        try {
            withTimeout(SET_STATE_TIMEOUT_MS) {
                backend.setState(tunnel, state, config)
            }
        } finally {
            if (state == Tunnel.State.DOWN) lastDownAt = SystemClock.elapsedRealtime()
        }
    }

    // ============================================================
    //  Backend State
    // ============================================================

    private fun handleBackendState(tunnelName: String, state: Tunnel.State) {
        when (state) {
            Tunnel.State.UP -> {
                _vpnState.update {
                    it.copy(
                        connectionState = TunnelConnectionState.CONNECTED,
                        activeTunnelName = tunnelName,
                        errorMessage = null
                    )
                }
            }
            Tunnel.State.DOWN -> {
                _vpnState.update {
                    it.copy(
                        connectionState = TunnelConnectionState.DISCONNECTED,
                        activeTunnelName = null
                    )
                }
            }
            Tunnel.State.TOGGLE -> { /* intermediate */ }
        }
    }

    private fun startStatsPolling(tunnel: PhoenixTunnel) {
        stopStatsPolling()
        lastRxBytes = -1L
        lastTxBytes = -1L
        lastRxProgressAt = System.currentTimeMillis()
        lastStaleRedrawAt = 0L
        deadStatsPolls = 0
        // Live-PING fix (2026-11-01, v1.62 walk regression): the walk's
        // startTunnelAndAwaitHandshake already measured the real
        // handshake latency in lastHandshakeMs, but the old code below
        // recomputed it as (handshake epoch - polling start), which is
        // negative when the handshake landed during the walk — coerced
        // to a fake 0 ms for the whole session. Capture the walk value
        // here and clear it, so a later polling restart (wake) cannot
        // reuse a stale walk value.
        val walkHandshakeMs = lastHandshakeMs
        lastHandshakeMs = null
        tunnelUpWallMs = System.currentTimeMillis()
        _vpnState.update { it.copy(handshakeLive = false, livePingMs = null) }
        statsJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                try {
                    val stats: Statistics? = backend.getStatistics(tunnel)
                    if (stats != null) {
                        val rx = stats.totalRx()
                        val tx = stats.totalTx()
                        _vpnState.update {
                            val landed = handshakeLanded(stats)
                            it.copy(
                                rxBytes = rx, txBytes = tx,
                                handshakeLive = it.handshakeLive || landed,
                                livePingMs = if (landed && it.livePingMs == null) {
                                    // Prefer the walk's live handshake
                                    // latency (real, this session). Else
                                    // the epoch-minus-polling-start value,
                                    // but ONLY if positive — a stale
                                    // handshake must never become 0 ms;
                                    // staying null shows "–" honestly.
                                    val walkMs = walkHandshakeMs
                                    val calc =
                                        latestHandshakeEpoch(stats) - tunnelUpWallMs
                                    when {
                                        walkMs != null && walkMs > 0 -> walkMs
                                        calc > 0 -> calc
                                        else -> it.livePingMs
                                    }
                                } else {
                                    it.livePingMs
                                },
                                // v1.48 re-sync: the CURRENT flow is warm but
                                // the UI state was stranded by a backend DOWN
                                // event during wake restarts — heal it here.
                                // The stats loop only runs while the tunnel
                                // is intended UP, so this can't mark a down
                                // tunnel connected. `landed` (not the sticky
                                // handshakeLive) proves THIS flow is warm.
                                connectionState = if (landed &&
                                    it.connectionState != TunnelConnectionState.CONNECTED
                                ) {
                                    TunnelConnectionState.CONNECTED
                                } else {
                                    it.connectionState
                                }
                            )
                        }
                        // Dead-tunnel detector (v1.69, UI fix): after a
                        // revoke the Go backend has NO peer at all
                        // (wgTurnOff ran), so stats carry no handshake
                        // epoch — while a live tunnel always keeps its
                        // peer entry. The existing watchdogs deliberately
                        // skip empty stats (staleHandshakeCheck returns
                        // on hs <= 0), so a silently dead tunnel left
                        // the UI stranded on CONNECTED forever. Only
                        // when this session already had a live handshake
                        // (connect-time has none yet) and the state is
                        // CONNECTED, count consecutive empty polls; 2 in
                        // a row (~6s) rules out the sub-second DOWN→UP
                        // rebind gap.
                        val uiState = _vpnState.value
                        if (uiState.connectionState == TunnelConnectionState.CONNECTED &&
                            uiState.handshakeLive &&
                            latestHandshakeEpoch(stats) == 0L
                        ) {
                            if (++deadStatsPolls >= DEAD_STATS_POLLS) {
                                handleDeadTunnelDetected()
                                return@launch
                            }
                        } else {
                            deadStatsPolls = 0
                        }
                        watchdogCheck(rx, tx)
                        staleHandshakeCheck(stats)
                    }
                } catch (_: Exception) {}
                delay(3000)
            }
        }
        startLivePing()
    }

    /** Newest peer handshake time (epoch ms) in [stats]; 0 when none landed. */
    private fun latestHandshakeEpoch(stats: Statistics): Long =
        stats.peers().maxOfOrNull { k ->
            stats.peer(k)?.latestHandshakeEpochMillis() ?: 0L
        } ?: 0L

    /**
     * True when a REAL handshake has landed for the current flow: a
     * peer handshake timestamp at/after this flow's UP (1s grace for a
     * handshake that raced the UP stamp). A stale timestamp from an
     * earlier session can never pass — it predates the flow.
     */
    private fun handshakeLanded(stats: Statistics): Boolean {
        val hs = latestHandshakeEpoch(stats)
        return hs > 0L && hs >= tunnelUpWallMs - 1000L
    }

    private fun stopStatsPolling() {
        statsJob?.cancel()
        statsJob = null
        stopLivePing()
    }

    /**
     * Live ping (v1.78): the first-handshake latency is ONE draw on MPT
     * and can read far above the steady RTT (field 2026-11-22: probe
     * 65ms, tunnel handshake 1.21s on the same flow) — so the PING
     * number is re-measured live through the tunnel itself. A TCP
     * connect to 1.1.1.1:443 goes through the VPN by default (the
     * updater needs a network-bound client precisely to AVOID it), and
     * is bound to the VPN network when one is found, so it can never
     * silently measure the direct path. First run 500ms after the stats
     * loop starts, then every 15s while connected; a failed probe keeps
     * the last value. Started/stopped with the stats loop, so it only
     * ever runs while connected. Deliberately NOT the probe RTT: the
     * user wants the live session measured, not the probe's number.
     * v1.79: the internet-health probe (checkInternetHealth) rides this
     * same 15s cadence, right after each ping measurement.
     */
    private fun startLivePing() {
        stopLivePing()
        livePingJob = scope.launch(Dispatchers.IO) {
            consecutiveHttpProbeFailures = 0
            delay(LIVE_PING_FIRST_DELAY_MS)
            while (isActive) {
                measureLivePingMs()?.let { ms ->
                    if (_vpnState.value.connectionState == TunnelConnectionState.CONNECTED) {
                        _vpnState.update { it.copy(livePingMs = ms) }
                    }
                }
                checkInternetHealth()
                delay(LIVE_PING_INTERVAL_MS)
            }
        }
    }

    private fun stopLivePing() {
        livePingJob?.cancel()
        livePingJob = null
    }

    /** One TCP-connect RTT through the tunnel to 1.1.1.1:443, or null on failure/timeout. */
    private fun measureLivePingMs(): Long? {
        var socket: Socket? = null
        return try {
            val t0 = SystemClock.elapsedRealtime()
            socket = Socket()
            vpnNetwork()?.bindSocket(socket)
            socket.connect(InetSocketAddress(LIVE_PING_HOST, LIVE_PING_PORT), LIVE_PING_TIMEOUT_MS)
            SystemClock.elapsedRealtime() - t0
        } catch (_: Exception) {
            null
        } finally {
            try {
                socket?.close()
            } catch (_: Exception) {
            }
        }
    }

    /** The VPN network, if Android currently has one (mirror of hasLiveUsableNetwork). */
    private fun vpnNetwork(): Network? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE)
            as? ConnectivityManager ?: return null
        for (network in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(network) ?: continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return network
        }
        return null
    }

    /**
     * Internet-health probe (v1.79): the v1.78 watchdog is blind to the
     * idle-stall state by design — the ping's TCP responses ARE rx, so
     * rx never goes flat while the tunnel forwards nothing. An HTTP GET
     * to connectivitycheck.gstatic.com/generate_204 through the VPN
     * measures REAL internet: 204 = the endpoint forwards; anything
     * else (or a timeout) = it does not. 2 consecutive failures
     * (~30s) fire the dead-endpoint event so the UI layer fails over
     * — the same event the watchdogs emit. Gated: only while
     * CONNECTED, only when the underlying network is up+validated (a
     * dead underlying network is not the endpoint's fault), never
     * while the user is driving, and capped at 3 failovers per 5 min
     * so a flapping endpoint can't storm the walk.
     */
    private fun checkInternetHealth() {
        if (_vpnState.value.connectionState != TunnelConnectionState.CONNECTED) {
            consecutiveHttpProbeFailures = 0
            return
        }
        if (userOverride) return
        // A dead underlying network is not the endpoint's fault — don't
        // even count the failure.
        if (!isUnderlyingNetworkUp()) {
            consecutiveHttpProbeFailures = 0
            return
        }
        if (isInternetHealthyThroughTunnel()) {
            consecutiveHttpProbeFailures = 0
            return
        }
        consecutiveHttpProbeFailures++
        Log.i(TAG, "Internet-health probe failed " +
            "($consecutiveHttpProbeFailures/$HTTP_PROBE_FAIL_COUNT)")
        if (consecutiveHttpProbeFailures < HTTP_PROBE_FAIL_COUNT) return
        consecutiveHttpProbeFailures = 0
        if (!httpProbeFailoverAllowed()) {
            Log.i(TAG, "Internet-health probe: failover cap reached " +
                "($HTTP_PROBE_FAILOVER_MAX per 5 min) — no failover")
            return
        }
        Log.i(TAG, "Internet-health probe: 2 consecutive failures — endpoint dead event")
        _endpointDeadEvent.tryEmit(Unit)
    }

    /** One HTTPS GET to generate_204 through the VPN; true only on HTTP 204. */
    private fun isInternetHealthyThroughTunnel(): Boolean {
        var conn: HttpsURLConnection? = null
        return try {
            val network = vpnNetwork() ?: return false
            conn = network.openConnection(URL(HTTP_PROBE_URL)) as? HttpsURLConnection
                ?: return false
            conn.connectTimeout = HTTP_PROBE_TIMEOUT_MS
            conn.readTimeout = HTTP_PROBE_TIMEOUT_MS
            conn.requestMethod = "GET"
            conn.instanceFollowRedirects = false
            conn.connect()
            conn.responseCode == 204
        } catch (_: Exception) {
            false
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    /** True when the underlying (non-VPN) network reports INTERNET + VALIDATED. */
    private fun isUnderlyingNetworkUp(): Boolean {
        val caps = getUnderlyingNetworkCapabilities() ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    /**
     * Failover cap for the HTTP probe: at most HTTP_PROBE_FAILOVER_MAX
     * probe failovers per HTTP_PROBE_FAILOVER_WINDOW_MS. Records the
     * firing when allowed.
     */
    private fun httpProbeFailoverAllowed(): Boolean {
        val now = System.currentTimeMillis()
        while (httpProbeFailoverAt.isNotEmpty() &&
            now - httpProbeFailoverAt.first() > HTTP_PROBE_FAILOVER_WINDOW_MS
        ) {
            httpProbeFailoverAt.removeFirst()
        }
        if (httpProbeFailoverAt.size >= HTTP_PROBE_FAILOVER_MAX) return false
        httpProbeFailoverAt.addLast(now)
        return true
    }

    /** Wall-clock stamp of the current flow's UP (set by stats polling). */
    private var tunnelUpWallMs: Long = 0L

    // v1.64 (P-Tunnel flow): the birth wake (v1.39) and the stall wake
    // (v1.48) are REMOVED — both looped DOWN→UP on a single endpoint
    // with no cap and never switched endpoints, which the user
    // explicitly rejected. A walk-verified connect lands its handshake
    // before CONNECTED, so no birth phase needs owning; a confirmed
    // mid-session stall or a stale handshake fires endpointDeadEvent
    // and the UI layer fails over with a walk from the successor.

    private var lastRxBytes: Long = -1L
    private var lastTxBytes: Long = -1L
    private var lastRxProgressAt: Long = 0L
    private var lastStaleRedrawAt: Long = 0L
    // Dead-tunnel detector (v1.69): consecutive empty-stats polls after
    // this session had a live handshake.
    private var deadStatsPolls: Int = 0
    // Internet-health probe (v1.79): consecutive failed generate_204
    // checks through the tunnel, and the timestamps of probe-triggered
    // failovers (cap: 3 per 5 min). Reset on every fresh connect.
    private var consecutiveHttpProbeFailures: Int = 0
    private val httpProbeFailoverAt = ArrayDeque<Long>()

    private suspend fun watchdogCheck(rx: Long, tx: Long) {
        val now = System.currentTimeMillis()
        if (rx != lastRxBytes) {
            lastRxBytes = rx
            lastTxBytes = tx
            lastRxProgressAt = now
            return
        }
        // Birth phase: a tunnel that has never received anything is not
        // "stalled" — walk-verified connects land their handshake before
        // CONNECTED, so rx == 0 here just means idle, not dead.
        if (rx == 0L) return
        // rx stalled. If tx is also flat the tunnel is simply idle — leave it.
        if (tx == lastTxBytes) return
        lastTxBytes = tx
        if (userOverride) return // user is driving — don't fight them
        if (now - lastRxProgressAt < WATCHDOG_STALL_MS) return
        // Confirmed stall (v1.64 P-Tunnel flow): NO same-endpoint
        // re-draw loop anymore — fire the dead-endpoint event and let
        // the UI layer fail over with a walk from the successor.
        Log.i(TAG, "Watchdog: confirmed stall — endpoint dead event")
        _endpointDeadEvent.tryEmit(Unit)
    }

    /**
     * Stale-handshake watchdog (v1.47, v1.64 P-Tunnel flow): the rx-stall
     * watchdog watches traffic counters, but WireGuard's own liveness
     * signal is the handshake clock — after RejectAfterTime (180s)
     * without a handshake the session keys are rejected by the protocol
     * itself. Once a real handshake has landed in this session, a
     * handshake older than STALE_HANDSHAKE_MS means the endpoint is
     * unusable — and v1.64 no longer re-draws it on the same endpoint.
     * It fires the dead-endpoint event instead, so the UI layer fails
     * over with a walk from the successor. The cooldown only spaces
     * repeat events. User override (manual-off) is never fought.
     */
    private suspend fun staleHandshakeCheck(stats: Statistics) {
        if (!_vpnState.value.handshakeLive) return
        // No UI-state gate (v1.48): stats decide — a stranded state must
        // not silently disable this watchdog.
        if (userOverride) return
        val hs = latestHandshakeEpoch(stats)
        if (hs <= 0L) return
        val now = System.currentTimeMillis()
        if (now - hs < STALE_HANDSHAKE_MS) return
        if (now - lastStaleRedrawAt < STALE_REDRAW_COOLDOWN_MS) return
        lastStaleRedrawAt = now
        Log.i(TAG, "Watchdog: handshake stale ${STALE_HANDSHAKE_MS}ms — endpoint dead event")
        _endpointDeadEvent.tryEmit(Unit)
    }

    // ============================================================
    //  Locks
    // ============================================================


    private fun acquireLocks() {
        try {
            if (wakeLock == null) {
                val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                wakeLock = powerManager?.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "PhoenixVPN:TunnelWakeLock"
                )?.apply {
                    setReferenceCounted(false)
                    acquire(12 * 60 * 60 * 1000L)
                }
            }
            if (wifiLock == null) {
                val wifiManager = context.applicationContext
                    .getSystemService(Context.WIFI_SERVICE) as? WifiManager
                wifiLock = wifiManager?.createWifiLock(
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                    "PhoenixVPN:TunnelWifiLock"
                )?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error acquiring locks", e)
        }
    }

    private fun releaseLocks() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
            wakeLock = null
            wifiLock?.let { if (it.isHeld) it.release() }
            wifiLock = null
        } catch (e: Exception) {
            Log.e(TAG, "Error releasing locks", e)
        }
    }

    // ============================================================
    //  Network Callback
    // ============================================================

    private fun registerNetworkCallback() {
        try {
            unregisterNetworkCallback()
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE)
                as? ConnectivityManager ?: return
            connectivityManager = cm

            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()

            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    currentUnderlyingNetwork = network
                    // No debounce here: onCapabilitiesChanged will signal
                    // VALIDATED, which is the prompt reconnect trigger.
                }

                override fun onLost(network: Network) {
                    if (currentUnderlyingNetwork == network) {
                        currentUnderlyingNetwork = null
                    }
                    wasValidated = false
                    onNetworkLost()
                }

                override fun onCapabilitiesChanged(
                    network: Network,
                    networkCapabilities: NetworkCapabilities
                ) {
                    currentUnderlyingNetwork = network
                    val validatedNow = networkCapabilities.hasCapability(
                        NetworkCapabilities.NET_CAPABILITY_VALIDATED
                    )
                    val justValidated = validatedNow && !wasValidated
                    wasValidated = validatedNow
                    if (justValidated) {
                        onNetworkValidated()
                    }
                }
            }
            networkCallback = callback
            cm.registerNetworkCallback(request, callback)

            // v1.68 revoke watch: a second callback that watches the VPN
            // network itself. The underlying-network callback above
            // explicitly excludes VPN (NET_CAPABILITY_NOT_VPN), so it can
            // never see a revoke. When another VPN takes over, Android
            // destroys our VPN network and this callback's onLost fires.
            val vpnRequest = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                .build()
            val vpnCallback = object : ConnectivityManager.NetworkCallback() {
                override fun onLost(network: Network) {
                    onVpnNetworkLost()
                }
            }
            vpnNetworkCallback = vpnCallback
            cm.registerNetworkCallback(vpnRequest, vpnCallback)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to register network callback", e)
        }
    }

    private fun unregisterNetworkCallback() {
        try {
            networkCallback?.let { callback ->
                connectivityManager?.unregisterNetworkCallback(callback)
            }
            vpnNetworkCallback?.let { callback ->
                connectivityManager?.unregisterNetworkCallback(callback)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to unregister", e)
        } finally {
            networkCallback = null
            vpnNetworkCallback = null
            connectivityManager = null
        }
    }

    /**
     * Internet-LOST path: 5s debounce (v1.79: was ~1s — MPT flaps
     * shorter than 5s stopped the tunnel, field 2026-11-26), then the
     * auto-tunnel rules are applied (they stop the tunnel: no usable net).
     * A flap that recovers inside the 5s never reaches the rules: the
     * validated event cancels this pending check (scheduleRulesCheck
     * cancels the previous job).
     *
     * NOTE: unlike the legacy build, this does NOT clear userOverride here.
     * A manual VPN-off must stick through network events; only an explicit
     * user action (tap connect / enable auto-run) clears it.
     */
    private fun onNetworkLost() {
        _networkLostEvent.tryEmit(Unit)
        scheduleRulesCheck(delayMs = NETWORK_LOST_DEBOUNCE_MS)
    }

    /**
     * Revoke path (v1.68): the VPN network disappearing while we are
     * CONNECTED means Android revoked our tunnel — another VPN took over.
     * Why this callback, not onRevoke: the tunnel is owned by the
     * library's GoBackend$VpnService, which has NO onRevoke override
     * (wireguard-android 1.0.20230706, source-verified) — the Android
     * default just calls stopSelf(), and its onDestroy→onStateChange(DOWN)
     * propagation evidently does not reach the UI (field: stays
     * Connected). So observe the OS network directly instead of depending
     * on the library's service lifecycle. Treated like a manual off:
     * userOverride sticks, so Auto ON never re-walks and steals the
     * tunnel back from the other VPN. CONNECTED-only guard: our own
     * disconnect already moves the state to DISCONNECTING/DISCONNECTED
     * before the network teardown arrives, and a mid-connect revoke is
     * left to the connect flow (no race with startTunnel).
     */
    private fun onVpnNetworkLost() {
        if (_vpnState.value.connectionState != TunnelConnectionState.CONNECTED) return
        Log.i(TAG, "VPN network lost while connected — revoked by another VPN, disconnecting")
        userOverride = true
        scope.launch(Dispatchers.IO) {
            stopTunnel(keepService = false)
        }
    }

    /**
     * Dead-tunnel path (v1.69, UI fix): the stats loop found the backend
     * has no live tunnel for us even though this session handshook —
     * the tunnel died silently (e.g. revoked by another VPN) without
     * any DOWN signal reaching the UI. Same treatment as a lost VPN
     * network: userOverride sticks so Auto never re-walks and steals
     * the tunnel back, then stop. The v1.68 onLost handler stays as
     * the fast path; this is the self-healing fallback.
     */
    private suspend fun handleDeadTunnelDetected() {
        Log.i(TAG, "Dead tunnel detected (stats empty after live handshake) — disconnecting UI")
        userOverride = true
        // v1.70: do NOT call stopTunnel() inline here — this runs inside
        // the stats-poller coroutine, and stopTunnel() cancels that very
        // job (stopStatsPolling) before reaching setState(DOWN), so the
        // DOWN call throws CancellationException ("b20 was cancelled")
        // and the catch turns it into ERROR while the VPN slot stays
        // held. Dispatch the stop to a fresh coroutine on the manager
        // scope instead: the new job is a sibling, so cancelling the
        // stats job can't kill it and setState(DOWN) runs normally.
        scope.launch(Dispatchers.IO) { stopTunnel(keepService = false) }
    }

    /**
     * Internet-GAINED path: fired when NET_CAPABILITY_VALIDATED newly appears
     * on the underlying (non-VPN) network. No 3s debounce — the rules run
     * promptly (≤500ms) so auto-reconnect lands within 2–3s of the OS
     * declaring the network usable.
     */
    private fun onNetworkValidated() {
        scheduleRulesCheck(delayMs = 500L)
    }

    private fun scheduleRulesCheck(delayMs: Long) {
        autoTunnelJob?.cancel()
        autoTunnelJob = scope.launch(Dispatchers.IO) {
            delay(delayMs)

            // Rebind if connected (Xiaomi-specific stalls). Serialized through
            // setBackendState; note this is a no-op when the tunnel and
            // config are unchanged (GoBackend short-circuits same refs).
            val tunnel = currentTunnel
            val config = currentConfig
            if (tunnel != null && config != null) {
                try {
                    setBackendState(tunnel, Tunnel.State.UP, config)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to rebind tunnel", e)
                }
            }

            checkAndApplyAutoTunnelRules()
        }
    }

    /**
     * Auto-tunnel rules:
     *   1. Stop on no usable internet (even Wi-Fi without internet).
     *   2. Respect user override (manual-off sticks).
     *   3. Auto-connect on Wi-Fi / Mobile data when enabled.
     * The master switch itself is NEVER changed here.
     */
    private suspend fun checkAndApplyAutoTunnelRules(immediate: Boolean = false) {
        if (!isAutoRunEnabled) return

        val caps = getUnderlyingNetworkCapabilities()

        val hasInternet = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        val isValidated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        val isWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val isCellular = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true

        Log.d(TAG, "AutoTunnel Check: internet=$hasInternet, validated=$isValidated, " +
                "wifi=$isWifi, cell=$isCellular, vpnState=${_vpnState.value.connectionState}")

        // ----- Rule 1: Stop on no usable internet -----
        if (!hasInternet || !isValidated) {
            if (_vpnState.value.connectionState == TunnelConnectionState.CONNECTED ||
                _vpnState.value.connectionState == TunnelConnectionState.CONNECTING
            ) {
                Log.d(TAG, "No usable network → stopping tunnel (service kept alive)")
                stopTunnel(keepService = true)
            }
            return
        }

        // ----- Rule 2: Respect user override -----
        if (userOverride && !immediate) {
            Log.d(TAG, "User override active → skip auto-connect")
            return
        }

        // ----- Rule 3: Auto-connect on Wi-Fi / Mobile data -----
        // v1.72 parallel walk: the SAME probe-first walk as manual, in
        // manager scope (requestAutoWalk carries the guards). No more
        // single-default-endpoint start + birth wake.
        if (isWifi || isCellular) {
            requestAutoWalk()
        }
    }

    /**
     * Capabilities of the non-VPN underlying network, so the real Wi-Fi/Data
     * state is visible even while the VPN is up.
     */
    private fun getUnderlyingNetworkCapabilities(): NetworkCapabilities? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE)
            as? ConnectivityManager ?: return null

        currentUnderlyingNetwork?.let { network ->
            val caps = cm.getNetworkCapabilities(network)
            if (caps != null &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            ) {
                return caps
            }
        }

        val allNetworks = cm.allNetworks
        for (network in allNetworks) {
            val caps = cm.getNetworkCapabilities(network) ?: continue
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            ) {
                currentUnderlyingNetwork = network
                return caps
            }
        }

        val activeCaps = cm.getNetworkCapabilities(cm.activeNetwork)
        if (activeCaps != null &&
            activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        ) {
            return activeCaps
        }

        return null
    }

    // ============================================================
    //  Periodic Check
    // ============================================================

    private fun startPeriodicCheck() {
        stopPeriodicCheck()
        periodicCheckJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(15000)
                if (isAutoRunEnabled) {
                    try {
                        checkAndApplyAutoTunnelRules()
                    } catch (e: Exception) {
                        Log.e(TAG, "Periodic check error", e)
                    }
                }
            }
        }
    }

    private fun stopPeriodicCheck() {
        periodicCheckJob?.cancel()
        periodicCheckJob = null
    }

    companion object {
        private const val TAG = "PhoenixVpnManager"

        /** rx stall window before the watchdog forces a re-handshake. */
        private const val WATCHDOG_STALL_MS = 12_000L
        /** Max re-handshakes per stall episode (resets when rx moves again). */
        /**
         * Stale-handshake trigger (v1.47): WireGuard's RejectAfterTime — a
         * session with no handshake for this long is protocol-dead.
         */
        private const val STALE_HANDSHAKE_MS = 180_000L
        /** Minimum gap between stale re-draws (the new flow's proving time). */
        private const val STALE_REDRAW_COOLDOWN_MS = 30_000L
        /**
         * Dead-tunnel detector (v1.69): consecutive stats polls with no
         * peer handshake at all before the UI is forced to DISCONNECTED.
         * 2 polls ≈ 6s — far longer than the sub-second DOWN→UP rebind
         * gap, so a transient empty read can never trip it.
         */
        private const val DEAD_STATS_POLLS = 2
        /**
         * DOWN→UP settle: lets a torn-down VpnService's delayed onDestroy()
         * finish before the next establish(), so it can't kill the fresh
         * tunnel. Applies only right after a DOWN; a fresh UP waits nothing.
         */
        private const val DOWN_UP_SETTLE_MS = 500L
        /**
         * v1.72 parallel walk timeouts, v1.77 R4: each responder's tunnel
         * attempt keeps the full 5s window (a proven responder deserves
         * the same chance a pass-2 candidate had); the probe round waits
         * 800ms for the first response (v1.76: 2s — live answers land
         * well under 1s, dead flows never answer in 5s, so the extra
         * 1.2s bought nothing) plus a 300ms grace for extra responders,
         * and re-rolls up to 3 empty rounds before the walk gives up
         * (exhaustion, never an endpoint-death verdict).
         */
        private const val WALK_TIMEOUT_MS = 5_000L
        private const val PROBE_ROUND_TIMEOUT_MS = 800L
        private const val PROBE_RESPONDER_GRACE_MS = 300L
        private const val MAX_PROBE_ROUNDS = 3
        /**
         * Hard backstop for backend.setState(): converts a wedged backend
         * into a clean attempt failure instead of a forever-"connecting" UI.
         * Normal UP completes in well under a second (local tun setup).
         */
        private const val SET_STATE_TIMEOUT_MS = 15_000L

        /**
         * Stuck watchdog for a single connect attempt (v1.26). One attempt
         * can never legitimately exceed the 15s setState timeout + 5s
         * handshake poll + slack — beyond this the backend is wedged at
         * the native level and the UI would sit at "connecting" forever.
         */
        private const val STUCK_WATCHDOG_MS = 30_000L

        /** Live ping (v1.78): TCP connect through the tunnel, see startLivePing. */
        private const val LIVE_PING_HOST = "1.1.1.1"
        private const val LIVE_PING_PORT = 443
        private const val LIVE_PING_INTERVAL_MS = 15_000L
        private const val LIVE_PING_FIRST_DELAY_MS = 500L
        private const val LIVE_PING_TIMEOUT_MS = 1_500

        /** Internet-LOST debounce (v1.79: 1s → 5s, MPT flap protection). */
        private const val NETWORK_LOST_DEBOUNCE_MS = 5_000L
        /**
         * Internet-health probe (v1.79): HTTPS 204 check through the
         * tunnel, see checkInternetHealth. 2 consecutive failures at
         * the 15s ping cadence (~30s) declare the endpoint dead;
         * at most 3 probe failovers per 5 min.
         */
        private const val HTTP_PROBE_URL = "https://connectivitycheck.gstatic.com/generate_204"
        private const val HTTP_PROBE_TIMEOUT_MS = 5_000
        private const val HTTP_PROBE_FAIL_COUNT = 2
        private const val HTTP_PROBE_FAILOVER_MAX = 3
        private const val HTTP_PROBE_FAILOVER_WINDOW_MS = 5 * 60_000L

        @Volatile
        private var INSTANCE: WireGuardManager? = null

        fun getInstance(context: Context): WireGuardManager {
            return INSTANCE ?: synchronized(this) {
                val instance = WireGuardManager(context.applicationContext)
                INSTANCE = instance
                instance
            }
        }
    }
}
