package com.example

import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket

data class DiscoveredDevice(
    val deviceId: String,
    val deviceName: String,
    val ipAddress: String,
    val tcpPort: Int,
    val currentMode: String,
    val lastSeenElapsedMs: Long,
)

data class IncomingPairRequest(
    val primaryHostId: String,
    val primaryHostName: String,
    val primaryHostIp: String,
    val sharedTriggerWord: String,
    val pinVerified: Boolean = true,
)

sealed class PairingProgress {
    data object Idle : PairingProgress()
    data class Pairing(val targetName: String) : PairingProgress()
    data class Success(val message: String) : PairingProgress()
    data class Error(val message: String) : PairingProgress()
}

/**
 * Hikvision-style offline local Wi-Fi device discovery & direct TCP Host pairing engine.
 * - UDP Port 45872: Subnet broadcast discovery (`discover_req` -> unicast `discover_resp`).
 * - TCP Port 45873: Direct Wi-Fi pairing handshake (`pair_request` -> `pair_accept` / `pair_decline`)
 *   that syncs shared configuration and promotes the accepted phone into Secondary Host mode.
 */
object HostPairingManager {

    private const val TAG = "HostPairingManager"
    const val UDP_DISCOVERY_PORT = 45872
    const val TCP_PAIRING_PORT = 45873
    private const val SCAN_BROADCAST_INTERVAL_MS = 2_000L
    private const val HANDSHAKE_TIMEOUT_MS = 45_000L

    private var appContext: Context? = null
    private var scope: CoroutineScope? = null
    private var udpResponderSocket: DatagramSocket? = null
    private var tcpServerSocket: ServerSocket? = null
    private var scanJob: Job? = null

    private val discoveredLock = Any()
    private val discoveredMap = LinkedHashMap<String, DiscoveredDevice>()

    private val _discoveredDevices = MutableStateFlow<List<DiscoveredDevice>>(emptyList())
    val discoveredDevices: StateFlow<List<DiscoveredDevice>> = _discoveredDevices.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val _pairingProgress = MutableStateFlow<PairingProgress>(PairingProgress.Idle)
    val pairingProgress: StateFlow<PairingProgress> = _pairingProgress.asStateFlow()

    private val _incomingRequest = MutableStateFlow<IncomingPairRequest?>(null)
    val incomingRequest: StateFlow<IncomingPairRequest?> = _incomingRequest.asStateFlow()

    @Volatile
    private var pendingDecision: CompletableDeferred<Boolean>? = null

    @Synchronized
    fun ensureListening(context: Context) {
        appContext = context.applicationContext
        if (scope != null) return

        val activeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = activeScope
        startUdpDiscoveryListener(activeScope)
        startTcpPairingServer(activeScope)
    }

    fun startDiscoveryScan() {
        val ctx = appContext ?: return
        ensureListening(ctx)

        synchronized(discoveredLock) {
            discoveredMap.clear()
        }
        _discoveredDevices.value = emptyList()
        _pairingProgress.value = PairingProgress.Idle
        _isScanning.value = true

        scanJob?.cancel()
        scanJob = scope?.launch {
            while (isActive && _isScanning.value) {
                broadcastDiscoveryProbe(ctx)
                delay(SCAN_BROADCAST_INTERVAL_MS)
            }
        }
    }

    fun stopDiscoveryScan() {
        _isScanning.value = false
        scanJob?.cancel()
        scanJob = null
    }

    fun clearPairingProgress() {
        _pairingProgress.value = PairingProgress.Idle
    }

    /**
     * Primary Host sends a direct TCP pairing handshake over local Wi-Fi to the selected phone.
     */
    fun sendPairingHandshake(
        target: DiscoveredDevice,
        primaryHostName: String,
        sharedTriggerWord: String,
        onPairedSuccess: (RegisteredHost) -> Unit,
    ) {
        val ctx = appContext ?: return
        ensureListening(ctx)
        stopDiscoveryScan()

        val myDeviceId = TriggerPreferences.getDeviceId(ctx)
        _pairingProgress.value = PairingProgress.Pairing(target.deviceName)

        scope?.launch {
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(target.ipAddress, target.tcpPort), 6_000)
                    socket.soTimeout = HANDSHAKE_TIMEOUT_MS.toInt()

                    val nowSec = HouseholdSecurity.currentEpochSeconds()
                    val pinHash = HouseholdSecurity.computePinHash(HouseholdSecurity.getHouseholdPin(ctx), nowSec)
                    val requestJson = JSONObject().apply {
                        put("type", "pair_request")
                        put("primary_host_id", myDeviceId)
                        put("primary_host_name", primaryHostName.ifBlank { "Primary Host" })
                        put("shared_trigger_word", sharedTriggerWord.trim())
                        put("pin_hash", pinHash)
                        put("pin_ts", nowSec)
                    }.toString()

                    val writer = OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8)
                    writer.write(requestJson + "\n")
                    writer.flush()

                    val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                    val responseLine = reader.readLine()
                    if (responseLine.isNullOrBlank()) {
                        _pairingProgress.value = PairingProgress.Error("No response from ${target.deviceName}.")
                        return@launch
                    }

                    val resp = JSONObject(responseLine)
                    val accepted = resp.optString("type") == "pair_accept"
                    if (accepted) {
                        val confirmedName = resp.optString("device_name", target.deviceName)
                            .trim()
                            .ifBlank { target.deviceName }
                        val paired = RegisteredHost(
                            deviceName = confirmedName,
                            role = HostRole.SECONDARY_HOST,
                            ipAddress = target.ipAddress,
                            lastSeenElapsedMs = SystemClock.elapsedRealtime(),
                        )
                        TriggerPreferences.addPairedHost(ctx, paired)
                        onPairedSuccess(paired)
                        _pairingProgress.value =
                            PairingProgress.Success("Paired $confirmedName as Secondary Host!")
                    } else {
                        _pairingProgress.value =
                            PairingProgress.Error("${target.deviceName} declined the pairing request.")
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "TCP pairing handshake failed with ${target.ipAddress}: ${e.message}")
                _pairingProgress.value = PairingProgress.Error(
                    "Could not reach ${target.deviceName} on local Wi-Fi.",
                )
            }
        }
    }

    /**
     * Called on the Secondary device when the user taps [ Accept & Pair ] or [ Decline ].
     */
    fun respondToIncomingPairRequest(accepted: Boolean) {
        val ctx = appContext
        val request = _incomingRequest.value
        _incomingRequest.value = null

        if (accepted && ctx != null && request != null) {
            if (request.sharedTriggerWord.isNotBlank()) {
                TriggerPreferences.saveTriggerWord(ctx, request.sharedTriggerWord)
            }
            TriggerPreferences.saveHostRole(ctx, HostRole.SECONDARY_HOST)
            TriggerPreferences.addPairedHost(
                ctx,
                RegisteredHost(
                    deviceName = request.primaryHostName,
                    role = HostRole.MAIN_HOST,
                    ipAddress = request.primaryHostIp,
                    lastSeenElapsedMs = SystemClock.elapsedRealtime(),
                ),
            )
            val myDeviceName = TriggerPreferences.getDeviceName(ctx)
            NodeService.startHost(ctx, myDeviceName, HostRole.SECONDARY_HOST)
        }

        pendingDecision?.complete(accepted)
        pendingDecision = null
    }

    private fun startUdpDiscoveryListener(activeScope: CoroutineScope) {
        activeScope.launch {
            while (isActive) {
                try {
                    val socket = DatagramSocket(null).apply {
                        reuseAddress = true
                        broadcast = true
                        bind(InetSocketAddress(UDP_DISCOVERY_PORT))
                    }
                    udpResponderSocket = socket
                    val buf = ByteArray(1024)

                    while (isActive && !socket.isClosed) {
                        val packet = DatagramPacket(buf, buf.size)
                        socket.receive(packet)
                        val text = String(packet.data, 0, packet.length, Charsets.UTF_8).trim()
                        val senderIp = packet.address?.hostAddress ?: continue
                        val senderPort = packet.port
                        handleUdpDiscoveryMessage(text, senderIp, senderPort)
                    }
                } catch (e: Exception) {
                    if (isActive) {
                        Log.w(TAG, "UDP discovery listener restarted: ${e.message}")
                        delay(1500L)
                    }
                }
            }
        }
    }

    private fun handleUdpDiscoveryMessage(raw: String, senderIp: String, senderPort: Int) {
        val ctx = appContext ?: return
        val myDeviceId = TriggerPreferences.getDeviceId(ctx)
        try {
            val obj = JSONObject(raw)
            when (obj.optString("type")) {
                "discover_req" -> {
                    val requesterId = obj.optString("device_id", "")
                    if (requesterId == myDeviceId) return

                    // Reply directly to the Primary Host with our custom device name & TCP port
                    val reply = JSONObject().apply {
                        put("type", "discover_resp")
                        put("device_id", myDeviceId)
                        put("device_name", TriggerPreferences.getDeviceName(ctx))
                        put("current_mode", NodeStateStore.status.value.mode.name)
                        put("tcp_port", TCP_PAIRING_PORT)
                    }.toString().toByteArray(Charsets.UTF_8)

                    DatagramSocket().use { replySocket ->
                        val targetAddr = InetAddress.getByName(senderIp)
                        replySocket.send(DatagramPacket(reply, reply.size, targetAddr, UDP_DISCOVERY_PORT))
                        if (senderPort != UDP_DISCOVERY_PORT) {
                            replySocket.send(DatagramPacket(reply, reply.size, targetAddr, senderPort))
                        }
                    }
                }
                "discover_resp" -> {
                    val peerId = obj.optString("device_id", "").trim()
                    if (peerId.isEmpty() || peerId == myDeviceId) return
                    val peerName = obj.optString("device_name", "Android Device").trim()
                    val peerMode = obj.optString("current_mode", "IDLE")
                    val tcpPort = obj.optInt("tcp_port", TCP_PAIRING_PORT)

                    val updatedList = synchronized(discoveredLock) {
                        discoveredMap[peerId] = DiscoveredDevice(
                            deviceId = peerId,
                            deviceName = peerName,
                            ipAddress = senderIp,
                            tcpPort = tcpPort,
                            currentMode = peerMode,
                            lastSeenElapsedMs = SystemClock.elapsedRealtime(),
                        )
                        discoveredMap.values.sortedBy { it.deviceName.lowercase() }
                    }
                    _discoveredDevices.value = updatedList
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun broadcastDiscoveryProbe(ctx: Context) {
        try {
            val probe = JSONObject().apply {
                put("type", "discover_req")
                put("device_id", TriggerPreferences.getDeviceId(ctx))
                put("device_name", TriggerPreferences.getDeviceName(ctx))
            }.toString().toByteArray(Charsets.UTF_8)

            val targets = resolveBroadcastAddresses()
            DatagramSocket().use { socket ->
                socket.broadcast = true
                targets.forEach { addr ->
                    runCatching {
                        socket.send(DatagramPacket(probe, probe.size, addr, UDP_DISCOVERY_PORT))
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Discovery broadcast probe failed: ${e.message}")
        }
    }

    private fun startTcpPairingServer(activeScope: CoroutineScope) {
        activeScope.launch {
            while (isActive) {
                try {
                    val server = ServerSocket().apply {
                        reuseAddress = true
                        bind(InetSocketAddress(TCP_PAIRING_PORT))
                    }
                    tcpServerSocket = server

                    while (isActive && !server.isClosed) {
                        val client = server.accept()
                        launch {
                            handleIncomingTcpClient(client)
                        }
                    }
                } catch (e: Exception) {
                    if (isActive) {
                        Log.w(TAG, "TCP pairing server restarted: ${e.message}")
                        delay(2000L)
                    }
                }
            }
        }
    }

    private suspend fun handleIncomingTcpClient(client: Socket) {
        val ctx = appContext ?: return
        client.use { socket ->
            try {
                socket.soTimeout = 10_000
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                val line = reader.readLine() ?: return
                val obj = JSONObject(line)
                if (obj.optString("type") != "pair_request") return

                val primaryId = obj.optString("primary_host_id", "")
                val primaryName = obj.optString("primary_host_name", "Primary Host").trim()
                val triggerWord = obj.optString("shared_trigger_word", "").trim()
                val primaryIp = socket.inetAddress?.hostAddress.orEmpty()
                val pinHash = obj.optString("pin_hash", "")
                val pinTs = obj.optLong("pin_ts", 0L)
                val pinVerified = HouseholdSecurity.verifyPinHash(
                    expectedPin = HouseholdSecurity.getHouseholdPin(ctx),
                    providedHash = pinHash,
                    providedTimestampSec = pinTs,
                )

                if (!pinVerified && HouseholdSecurity.isSilentRejectEnabled(ctx)) {
                    Log.w(TAG, "Silently rejected unauthorized TCP pair_request from $primaryName ($primaryIp)")
                    val decline = JSONObject().apply {
                        put("type", "pair_decline")
                        put("device_id", TriggerPreferences.getDeviceId(ctx))
                        put("device_name", TriggerPreferences.getDeviceName(ctx))
                    }.toString()
                    val writer = OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8)
                    writer.write(decline + "\n")
                    writer.flush()
                    return
                }

                val decision = CompletableDeferred<Boolean>()
                pendingDecision?.complete(false)
                pendingDecision = decision

                _incomingRequest.value = IncomingPairRequest(
                    primaryHostId = primaryId,
                    primaryHostName = primaryName,
                    primaryHostIp = primaryIp,
                    sharedTriggerWord = triggerWord,
                    pinVerified = pinVerified,
                )

                val accepted = withTimeoutOrNull(HANDSHAKE_TIMEOUT_MS) { decision.await() } ?: false
                if (_incomingRequest.value?.primaryHostId == primaryId) {
                    _incomingRequest.value = null
                }

                val response = JSONObject().apply {
                    put("type", if (accepted) "pair_accept" else "pair_decline")
                    put("device_id", TriggerPreferences.getDeviceId(ctx))
                    put("device_name", TriggerPreferences.getDeviceName(ctx))
                }.toString()

                val writer = OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8)
                writer.write(response + "\n")
                writer.flush()
            } catch (e: Exception) {
                Log.w(TAG, "Incoming TCP pairing handshake error: ${e.message}")
            }
        }
    }

    private fun resolveBroadcastAddresses(): List<InetAddress> {
        val addresses = linkedSetOf<InetAddress>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces != null && interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                iface.interfaceAddresses.forEach { ifaceAddr ->
                    ifaceAddr.broadcast?.let { addresses.add(it) }
                }
            }
        } catch (_: Exception) {
        }
        try {
            addresses.add(InetAddress.getByName("255.255.255.255"))
        } catch (_: Exception) {
        }
        return addresses.toList()
    }
}
