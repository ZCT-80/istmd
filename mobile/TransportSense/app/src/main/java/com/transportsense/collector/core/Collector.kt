package com.transportsense.collector.core

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.transportsense.collector.bt.BtLink
import com.transportsense.collector.bt.Protocol
import com.transportsense.collector.model.PeerStatus
import com.transportsense.collector.model.Position
import com.transportsense.collector.model.SamplingRates
import com.transportsense.collector.model.TransportMode
import com.transportsense.collector.record.SensorCatalog
import com.transportsense.collector.record.SessionInfo
import com.transportsense.collector.record.SessionRecorder
import com.transportsense.collector.service.CollectorService
import com.transportsense.collector.sync.SyncScheduler
import com.transportsense.collector.sync.SyncSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

/**
 * Application-wide coordinator: Bluetooth links, role handling, session start/stop.
 *
 * Topology: every non-hand phone runs an RFCOMM server; the hand phone connects
 * to the paired phones the user selected (max. 3) and acts as the coordinator.
 * Data is never sent over Bluetooth – each phone writes its own files.
 */
@SuppressLint("MissingPermission")
object Collector {
    private const val TAG = "Collector"
    private const val PREFS = "collector"
    private const val LINK_TIMEOUT_MS = 15_000L
    private const val AUTO_CONNECT_INTERVAL_MS = 10_000L

    private lateinit var app: Context
    private lateinit var prefs: SharedPreferences
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _state = MutableStateFlow(CollectorState())
    val state: StateFlow<CollectorState> = _state.asStateFlow()

    /** Role the networking is currently configured for (may differ from state.position while the picker is open). */
    @Volatile private var role: Position? = null

    private val links = ConcurrentHashMap<String, BtLink>()
    private val connecting: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val connectMutex = Mutex()
    private val clockSamples = ConcurrentHashMap<String, ArrayDeque<LongArray>>()

    private var serverJob: Job? = null
    @Volatile private var serverSocket: BluetoothServerSocket? = null

    private val recorderLock = Any()
    @Volatile private var recorder: SessionRecorder? = null

    @Volatile private var followerClockOffset: Long? = null
    @Volatile private var followerClockRtt: Long? = null

    private var tickCount = 0L
    @Volatile private var lastAutoConnect = 0L

    private val adapter: BluetoothAdapter?
        get() = app.getSystemService(BluetoothManager::class.java)?.adapter

    // ================================================================ init

    fun init(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val saved = prefs.getStringSet("peer_addresses", emptySet())?.toSet() ?: emptySet()
        _state.update {
            it.copy(
                lastPosition = Position.fromName(prefs.getString("last_position", null)),
                lastLabel = TransportMode.fromName(prefs.getString("last_label", null)),
                lastRate = prefs.getInt("last_rate", SamplingRates.DEFAULT),
                btAvailable = adapter != null,
                savedPeerAddresses = saved,
            )
        }
        SyncSettings.init(app)
        scope.launch(Dispatchers.IO) {
            runCatching {
                SyncScheduler.schedulePeriodic(app)
                SyncScheduler.enqueueExport(app)
                SyncScheduler.enqueueUpload(app, manual = false)
            }.onFailure { Log.w(TAG, "sync scheduling failed", it) }
        }
        scope.launch {
            while (isActive) {
                runCatching { tick() }.onFailure { Log.w(TAG, "tick failed", it) }
                delay(1000)
            }
        }
    }

    // ================================================================ public API

    fun selectPosition(pos: Position) {
        val s = _state.value
        if (s.session != null && role != pos) {
            postMessage("Stop the running session before changing the position.")
            _state.update { it.copy(position = role) }
            return
        }
        prefs.edit().putString("last_position", pos.name).apply()
        val prev = role
        role = pos
        _state.update { it.copy(position = pos, lastPosition = pos, group = emptyList()) }
        startService()

        if (pos == Position.HAND) {
            stopServer()
            if (prev != Position.HAND) {
                closeAllLinks()
                _state.update { it.copy(handLink = null) }
            }
            ensurePeerEntries()
            lastAutoConnect = 0L
            reconnectAll()
        } else {
            if (prev == Position.HAND) {
                closeAllLinks()
                _state.update { it.copy(peers = emptyMap()) }
            }
            startServer()
            links.values.forEach { it.send(Protocol.hello(pos, DeviceInfo.deviceName())) }
        }
    }

    /** Show the position picker again (connections stay up until a new position is chosen). */
    fun openPositionPicker() {
        if (_state.value.session != null) {
            postMessage("Stop the running session before changing the position.")
            return
        }
        _state.update { it.copy(position = null) }
    }

    fun bondedDevices(): List<BondedDevice> = try {
        adapter?.bondedDevices
            ?.map { BondedDevice(it.address, it.name ?: it.address) }
            ?.sortedBy { it.name.lowercase() }
            ?: emptyList()
    } catch (e: SecurityException) {
        emptyList()
    }

    fun setSavedPeers(addresses: Set<String>) {
        val chosen = addresses.take(7).toSet()
        prefs.edit().putStringSet("peer_addresses", chosen).apply()
        val removed = _state.value.savedPeerAddresses - chosen
        removed.forEach { links[it]?.close() }
        _state.update { s -> s.copy(savedPeerAddresses = chosen, peers = s.peers.filterKeys { it in chosen }) }
        ensurePeerEntries()
        reconnectAll()
    }

    fun reconnectAll() {
        _state.value.savedPeerAddresses.forEach { connect(it) }
    }

    /** Hand phone: start a session on this phone and on all connected phones. */
    fun startSession(label: TransportMode, rateHz: Int) {
        if (role != Position.HAND || _state.value.session != null) return
        prefs.edit().putString("last_label", label.name).putInt("last_rate", rateHz).apply()
        _state.update { it.copy(lastLabel = label, lastRate = rateHz) }
        val now = System.currentTimeMillis()
        val id = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(now)) +
            "_" + Random.nextInt(0x10000).toString(16).padStart(4, '0')
        val peers = _state.value.peers.values
            .filter { it.connected }
            .map { "${it.position?.name ?: "UNKNOWN"}|${it.name}|${it.address}" }
        try {
            startLocal(id, label, rateHz, now, peers)
        } catch (e: Exception) {
            Log.e(TAG, "start failed", e)
            postMessage("Could not start recording: ${e.message}")
            return
        }
        val msg = Protocol.start(id, label, rateHz, now)
        links.values.forEach { it.send(msg) }
    }

    /** Hand: stops the whole group. Follower: stops only this phone. */
    fun stopSession() {
        val s = _state.value.session ?: return
        if (role == Position.HAND) {
            val msg = Protocol.stop(s.sessionId)
            links.values.forEach { it.send(msg) }
        }
        stopLocal()
    }

    fun onPermissionsChanged() {
        _state.update { it.copy(btAvailable = adapter != null) }
        if (role != null) {
            startService(force = true)
            if (role == Position.HAND) reconnectAll() else startServer()
        }
    }

    /** Hand phone: send the current server settings to all connected phones. */
    fun broadcastSyncConfig() {
        if (role != Position.HAND) return
        val msg = Protocol.config(SyncSettings.current(app).sharedJson())
        links.values.forEach { it.send(msg) }
    }

    fun clearMessage() = _state.update { it.copy(message = null) }

    fun shutdown() {
        val wasRecording = _state.value.session != null
        stopSession()
        scope.launch {
            if (wasRecording) delay(700) // let the STOP message reach the other phones
            stopServer()
            closeAllLinks()
            role = null
            _state.update { it.copy(position = null, peers = emptyMap(), handLink = null, group = emptyList()) }
            app.stopService(Intent(app, CollectorService::class.java))
        }
    }

    // ================================================================ local recording

    private fun startLocal(id: String, label: TransportMode, rate: Int, handStart: Long, peers: List<String>) {
        synchronized(recorderLock) {
            val existing = recorder
            if (existing != null) {
                if (existing.info.sessionId == id) return
                existing.stop("superseded")
                recorder = null
                SyncScheduler.onSessionFinished(app)
            }
            val pos = role ?: throw IllegalStateException("No position selected")
            val isHand = pos == Position.HAND
            val info = SessionInfo(
                sessionId = id,
                position = pos,
                label = label,
                rateHz = rate,
                handStartWallMs = handStart,
                clockOffsetMs = if (isHand) 0L else followerClockOffset,
                clockRttMs = if (isHand) 0L else followerClockRtt,
                peersAtStart = peers,
            )
            val r = SessionRecorder(app, info)
            r.start()
            recorder = r
            _state.update {
                it.copy(session = ActiveSession(id, label, rate, handStart, System.currentTimeMillis()))
            }
        }
        if (!CollectorService.running) startService()
        pushLocalStatus()
    }

    private fun stopLocal() {
        val stopped = synchronized(recorderLock) {
            val r = recorder
            r?.stop("completed")
            recorder = null
            _state.update { it.copy(session = null) }
            r != null
        }
        if (stopped) runCatching { SyncScheduler.onSessionFinished(app) }.onFailure { Log.w(TAG, "sync", it) }
        pushLocalStatus()
    }

    // ================================================================ periodic tick

    private fun tick() {
        tickCount++
        val local = buildLocalStatus()
        _state.update { it.copy(local = local, btEnabled = adapter?.isEnabled == true) }
        val r = role ?: return
        val nowEl = SystemClock.elapsedRealtime()

        // dead-link detection (the other side sends something every second)
        links.values.forEach { if (nowEl - it.lastRxElapsed > LINK_TIMEOUT_MS) it.close() }

        if (r == Position.HAND) {
            val peers = _state.value.peers.values
            val group = listOf(local) + peers
                .filter { p -> p.status != null && (p.connected || p.status.recording) }
                .map { p ->
                    p.status!!.copy(
                        linkOk = p.connected,
                        lastSeenSec = ((nowEl - p.lastSeenElapsed) / 1000).toInt(),
                    )
                }
            val msg = Protocol.group(group)
            links.values.forEach { it.send(msg) }
            if (tickCount % 5 == 0L) {
                val ping = Protocol.ping(System.currentTimeMillis())
                links.values.forEach { it.send(ping) }
            }
            if (nowEl - lastAutoConnect > AUTO_CONNECT_INTERVAL_MS) {
                lastAutoConnect = nowEl
                reconnectAll()
            }
        } else {
            pushLocalStatus(local)
        }
    }

    private fun pushLocalStatus(local: PeerStatus = buildLocalStatus()) {
        if (role == null || role == Position.HAND) return
        val msg = Protocol.status(local)
        links.values.forEach { it.send(msg) }
    }

    private fun buildLocalStatus(): PeerStatus {
        val rec = recorder
        val snap = rec?.snapshot()
        val pos = role
        return PeerStatus(
            position = pos,
            deviceName = DeviceInfo.deviceName(),
            recording = rec != null,
            sessionId = rec?.info?.sessionId,
            label = rec?.info?.label,
            rateHz = rec?.info?.rateHz ?: 0,
            elapsedMs = snap?.elapsedMs ?: 0,
            samples = snap?.samples ?: 0,
            actualHz = snap?.actualHz ?: 0f,
            battery = DeviceInfo.batteryPercent(app),
            batteryTempC = DeviceInfo.batteryTempC(app),
            freeMb = DeviceInfo.freeStorageMb(app),
            gpsEnabled = DeviceInfo.gpsEnabled(app),
            satsUsed = snap?.satsUsed ?: 0,
            satsInView = snap?.satsInView ?: 0,
            hasFix = snap?.hasRecentFix ?: false,
            missingSensors = SensorCatalog.missingRequired(app),
            permissionsOk = Permissions.allGranted(app),
            clockSynced = pos == Position.HAND || followerClockOffset != null,
        )
    }

    // ================================================================ hand role: client connections

    private fun ensurePeerEntries() {
        val names = bondedDevices().associate { it.address to it.name }
        _state.update { s ->
            val m = s.peers.toMutableMap()
            s.savedPeerAddresses.forEach { a ->
                if (a !in m) m[a] = PeerUi(address = a, name = names[a] ?: a)
            }
            s.copy(peers = m)
        }
    }

    private fun updatePeer(address: String, f: (PeerUi) -> PeerUi) {
        _state.update { s ->
            val cur = s.peers[address] ?: PeerUi(address = address)
            s.copy(peers = s.peers + (address to f(cur)))
        }
    }

    private fun connect(address: String) {
        if (role != Position.HAND) return
        if (links[address]?.isOpen == true) return
        if (!connecting.add(address)) return
        updatePeer(address) { it.copy(connecting = true) }
        scope.launch(Dispatchers.IO) {
            try {
                connectMutex.withLock {
                    if (role != Position.HAND) return@withLock
                    val ad = adapter ?: throw IOException("Bluetooth not available")
                    if (!Permissions.hasBluetooth(app)) throw IOException("Bluetooth permission missing")
                    if (!ad.isEnabled) throw IOException("Bluetooth is off")
                    runCatching { ad.cancelDiscovery() }
                    val device = ad.getRemoteDevice(address)
                    val sock: BluetoothSocket = device.createRfcommSocketToServiceRecord(Protocol.SERVICE_UUID)
                    try {
                        sock.connect()
                    } catch (e: IOException) {
                        runCatching { sock.close() }
                        throw IOException("App not reachable on this device")
                    }
                    val link = BtLink(sock, scope, ::onHandMessage, ::onLinkClosed)
                    links.put(address, link)?.close()
                    clockSamples.remove(address)
                    updatePeer(address) {
                        it.copy(
                            name = link.name, connected = true, connecting = false, error = null,
                            lastSeenElapsed = SystemClock.elapsedRealtime(), clockOffsetMs = null, clockRttMs = null,
                        )
                    }
                    link.start()
                    link.send(Protocol.hello(Position.HAND, DeviceInfo.deviceName()))
                    if (SyncSettings.current(app).isServerConfigured) {
                        link.send(Protocol.config(SyncSettings.current(app).sharedJson()))
                    }
                    // initial clock sync burst
                    scope.launch {
                        repeat(10) {
                            if (!link.isOpen) return@launch
                            link.send(Protocol.ping(System.currentTimeMillis()))
                            delay(200)
                        }
                    }
                }
            } catch (e: Exception) {
                updatePeer(address) {
                    it.copy(connecting = false, connected = links[address]?.isOpen == true, error = e.message ?: e.javaClass.simpleName)
                }
            } finally {
                connecting.remove(address)
                updatePeer(address) { it.copy(connecting = false) }
            }
        }
    }

    private fun onHandMessage(link: BtLink, m: org.json.JSONObject) {
        val now = SystemClock.elapsedRealtime()
        when (m.optString("t")) {
            Protocol.HELLO -> {
                val pos = Position.fromName(m.optString("pos"))
                updatePeer(link.address) {
                    it.copy(position = pos, name = m.optString("name").ifBlank { it.name }, lastSeenElapsed = now)
                }
                // Late join: a phone (re)connected while a session is running.
                val s = _state.value.session
                if (s != null && pos != null && pos != Position.HAND) {
                    link.send(Protocol.start(s.sessionId, s.label, s.rateHz, s.handStartWallMs))
                }
            }
            Protocol.PONG -> {
                val t0 = m.getLong("t0")
                val t1 = m.getLong("t1")
                val t2 = System.currentTimeMillis()
                val rtt = t2 - t0
                val offset = t1 - (t0 + t2) / 2
                val dq = clockSamples.getOrPut(link.address) { ArrayDeque() }
                val best = synchronized(dq) {
                    dq.addLast(longArrayOf(offset, rtt))
                    while (dq.size > 15) dq.removeFirst()
                    dq.minBy { it[1] }
                }
                updatePeer(link.address) { it.copy(clockOffsetMs = best[0], clockRttMs = best[1], lastSeenElapsed = now) }
                link.send(Protocol.clock(best[0], best[1]))
            }
            Protocol.STATUS -> {
                val st = PeerStatus.fromJson(m.getJSONObject("s"))
                updatePeer(link.address) { it.copy(status = st, position = st.position ?: it.position, lastSeenElapsed = now) }
                // A phone still records a session that is no longer running (missed STOP while disconnected).
                val current = _state.value.session?.sessionId
                if (st.recording && st.sessionId != null && st.sessionId != current) {
                    link.send(Protocol.stop(st.sessionId))
                }
            }
            Protocol.START_ACK -> {
                if (!m.optBoolean("ok", true)) {
                    updatePeer(link.address) { it.copy(error = "Start failed: ${m.optString("err")}") }
                    postMessage("${link.name}: could not start (${m.optString("err")})")
                }
            }
        }
    }

    // ================================================================ follower role: server

    private fun startServer() {
        if (serverJob?.isActive == true) return
        serverJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                val ad = adapter
                if (ad == null || !Permissions.hasBluetooth(app) || !ad.isEnabled) {
                    _state.update { it.copy(serverListening = false) }
                    delay(2000)
                    continue
                }
                try {
                    val ss = ad.listenUsingRfcommWithServiceRecord(Protocol.SERVICE_NAME, Protocol.SERVICE_UUID)
                    serverSocket = ss
                    _state.update { it.copy(serverListening = true) }
                    while (isActive) {
                        val sock = ss.accept()
                        onFollowerAccepted(sock)
                    }
                } catch (e: IOException) {
                    Log.i(TAG, "server socket: ${e.message}")
                } catch (e: SecurityException) {
                    Log.w(TAG, "server socket permission", e)
                } finally {
                    runCatching { serverSocket?.close() }
                    serverSocket = null
                    _state.update { it.copy(serverListening = false) }
                }
                delay(1500)
            }
        }
    }

    private fun stopServer() {
        serverJob?.cancel()
        serverJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        _state.update { it.copy(serverListening = false) }
    }

    private fun onFollowerAccepted(sock: BluetoothSocket) {
        // only one hand phone at a time
        links.values.toList().forEach { it.close() }
        val link = BtLink(sock, scope, ::onFollowerMessage, ::onLinkClosed)
        links[link.address] = link
        _state.update {
            it.copy(handLink = HandLinkUi(link.address, link.name, true, SystemClock.elapsedRealtime()))
        }
        link.start()
        link.send(Protocol.hello(role, DeviceInfo.deviceName()))
        link.send(Protocol.status(buildLocalStatus()))
    }

    private fun onFollowerMessage(link: BtLink, m: org.json.JSONObject) {
        val now = SystemClock.elapsedRealtime()
        _state.update { s ->
            val h = s.handLink
            if (h != null && h.address == link.address) s.copy(handLink = h.copy(connected = true, lastSeenElapsed = now)) else s
        }
        when (m.optString("t")) {
            Protocol.HELLO -> _state.update {
                it.copy(handLink = HandLinkUi(link.address, m.optString("name").ifBlank { link.name }, true, now))
            }
            Protocol.PING -> link.send(Protocol.pong(m.getLong("t0"), System.currentTimeMillis()))
            Protocol.CLOCK -> {
                val off = m.getLong("offset")
                val rtt = m.getLong("rtt")
                followerClockOffset = off
                followerClockRtt = rtt
                recorder?.updateClock(off, rtt)
                _state.update { it.copy(clockOffsetMs = off, clockRttMs = rtt) }
            }
            Protocol.START -> {
                val id = m.optString("id")
                val label = TransportMode.fromName(m.optString("label"))
                val rate = m.optInt("rate")
                if (id.isBlank() || label == null || rate !in SamplingRates.ALL) {
                    link.send(Protocol.startAck(id, false, "invalid parameters"))
                    return
                }
                val result = runCatching { startLocal(id, label, rate, m.optLong("hand_start"), emptyList()) }
                result.exceptionOrNull()?.let { Log.e(TAG, "remote start failed", it) }
                link.send(Protocol.startAck(id, result.isSuccess, result.exceptionOrNull()?.message))
            }
            Protocol.STOP -> {
                val id = m.optString("id")
                val cur = recorder?.info?.sessionId
                if (cur != null && (id.isBlank() || id == cur)) stopLocal()
            }
            Protocol.CONFIG -> {
                val cfg = m.optJSONObject("cfg") ?: return
                val changed = SyncSettings.applyFromHand(app, cfg)
                if (changed) scope.launch(Dispatchers.IO) { runCatching { SyncScheduler.onSettingsChanged(app) } }
            }
            Protocol.GROUP -> {
                val arr = m.optJSONArray("devices") ?: return
                val list = List(arr.length()) { PeerStatus.fromJson(arr.getJSONObject(it)) }
                _state.update { it.copy(group = list) }
            }
        }
    }

    // ================================================================ shared

    private fun onLinkClosed(link: BtLink) {
        links.remove(link.address, link)
        if (links.containsKey(link.address)) return // replaced by a newer link
        if (role == Position.HAND) {
            updatePeer(link.address) { it.copy(connected = false) }
        } else {
            _state.update { s ->
                val h = s.handLink
                if (h != null && h.address == link.address) s.copy(handLink = h.copy(connected = false)) else s
            }
        }
    }

    private fun closeAllLinks() {
        links.values.toList().forEach { it.close() }
        links.clear()
    }

    private fun postMessage(text: String) = _state.update { it.copy(message = text) }

    private fun startService(force: Boolean = false) {
        if (CollectorService.running && !force) return
        // A foreground service of type location/connectedDevice needs the matching runtime permission.
        if (!Permissions.hasLocation(app) && !Permissions.hasBluetooth(app)) return
        try {
            ContextCompat.startForegroundService(app, Intent(app, CollectorService::class.java))
        } catch (e: Exception) {
            Log.w(TAG, "could not start foreground service", e)
        }
    }
}
