package com.example

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import kotlin.random.Random

/**
 * Dual-transport Multi-Host & Nearest-Neighbor BLE Mesh relay coordinator:
 * 1) Primary: Local Wi-Fi subnet UDP JSON broadcast + direct unicast to every registered Host IP.
 * 2) Automatic Fallback & Hop-by-Hop Mesh: Delegates to [BleMeshRelayEngine], which maintains a
 *    dynamic link-state RSSI routing table (filtering active neighbors > -75 dBm), sorts to pick
 *    the absolute closest neighbor, and transfers the full alert packet via a BLE GATT handshake.
 * 3) Strict `event_id` deduplication cache on every node prevents infinite mesh loops.
 */
class NetworkRelayManager(
    private val context: Context,
    private val onTransportChanged: (ConnectionTransport) -> Unit,
    private val onAlertForHost: (packet: AlertPacket, via: ConnectionTransport) -> Unit,
    private val onPacketRelayed: (packet: AlertPacket, via: ConnectionTransport, nextHopLabel: String?) -> Unit,
    private val onRegisteredHostsChanged: (List<RegisteredHost>) -> Unit,
    private val onConnectedServantsChanged: (List<ConnectedServant>) -> Unit,
    private val onBleNeighborsChanged: (activeCount: Int, nearestSummary: String) -> Unit,
    private val onUnauthorizedAttempt: (UnauthorizedAttempt) -> Unit,
) {

    private var scope: CoroutineScope? = null
    private var mode: NodeMode = NodeMode.IDLE
    private var localHostRole: HostRole = HostRole.MAIN_HOST
    private var localDeviceName: String = AlertPacket.DEFAULT_DEVICE_NAME
    private var localTriggerWord: String = OfflineVoiceDetector.STRICT_TRIGGER_WORD
    private var localBatteryPercent: Int = 100

    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private val wifiManager =
        context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    private val bleMeshEngine = BleMeshRelayEngine(
        context = context,
        onPacketReceived = { packet, remoteAddr ->
            handleIncomingPacket(packet, ConnectionTransport.BLUETOOTH_HOP, remoteAddr)
        },
        onNeighborTableChanged = { activeCount, nearestSummary ->
            onBleNeighborsChanged(activeCount, nearestSummary)
        },
    )

    private var multicastLock: WifiManager.MulticastLock? = null
    private var udpSocket: DatagramSocket? = null
    private var udpListenerJob: Job? = null
    private var beaconJob: Job? = null
    private var wifiNetworkCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    private var isWifiAvailable: Boolean = false

    @Volatile
    private var lowPowerBleEnabled: Boolean = false

    private val seenLock = Any()
    private val seenEventIds = object : LinkedHashMap<String, Long>(MAX_SEEN_EVENTS, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean {
            return size > MAX_SEEN_EVENTS
        }
    }

    private val registryLock = Any()
    private val registeredHostsMap = LinkedHashMap<String, RegisteredHost>()
    private val connectedServantsMap = LinkedHashMap<String, ConnectedServant>()
    private val unauthorizedThrottleLock = Any()
    private val recentUnauthorizedMap = HashMap<String, Long>()

    fun start(
        nodeMode: NodeMode,
        deviceName: String,
        triggerWord: String = OfflineVoiceDetector.STRICT_TRIGGER_WORD,
        hostRole: HostRole = HostRole.MAIN_HOST,
        initialLowPower: Boolean = false,
        batteryPercent: Int = 100,
    ) {
        stop()
        if (nodeMode == NodeMode.IDLE) return

        mode = nodeMode
        localDeviceName = deviceName.trim().ifBlank { AlertPacket.DEFAULT_DEVICE_NAME }
        localTriggerWord = triggerWord.trim().ifBlank { OfflineVoiceDetector.STRICT_TRIGGER_WORD }
        localHostRole = hostRole
        lowPowerBleEnabled = initialLowPower
        localBatteryPercent = batteryPercent

        val activeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = activeScope

        isWifiAvailable = queryWifiConnected()
        registerWifiMonitor()
        acquireMulticastLock()

        startUdpListener(activeScope)
        bleMeshEngine.start(
            activeScope = activeScope,
            mode = nodeMode,
            deviceName = localDeviceName,
            lowPower = initialLowPower,
        )

        val persistedHosts = TriggerPreferences.getPairedHosts(context)
        persistedHosts.forEach { savedHost ->
            registerHostEntry(savedHost.deviceName, savedHost.role, savedHost.ipAddress)
        }

        if (nodeMode == NodeMode.HOSTING) {
            registerHostEntry(
                deviceName = localDeviceName,
                role = localHostRole,
                ipAddress = null,
            )
        }
        startPresenceBeaconLoop(activeScope)
        publishActiveTransport()
    }

    fun updateServantMetadata(
        triggerWord: String = localTriggerWord,
        batteryPercent: Int = localBatteryPercent,
        deviceName: String = localDeviceName,
    ) {
        localTriggerWord = triggerWord.trim().ifBlank { OfflineVoiceDetector.STRICT_TRIGGER_WORD }
        localBatteryPercent = batteryPercent
        localDeviceName = deviceName.trim().ifBlank { AlertPacket.DEFAULT_DEVICE_NAME }
        bleMeshEngine.updateDeviceName(localDeviceName)
        if (mode == NodeMode.SERVANT && queryWifiConnected()) {
            scope?.launch { sendServantBeaconUdp() }
        }
    }

    fun setLowPowerMode(enabled: Boolean) {
        if (lowPowerBleEnabled == enabled) return
        lowPowerBleEnabled = enabled
        if (mode == NodeMode.IDLE) return

        Log.i(TAG, "Updating BLE radio profile: lowPower=$enabled")
        bleMeshEngine.setLowPowerMode(enabled)
        if (mode == NodeMode.SERVANT && queryWifiConnected()) {
            scope?.launch { sendServantBeaconUdp() }
        }
    }

    fun ensureSocketsAlive() {
        if (mode == NodeMode.IDLE) return
        val activeScope = scope ?: return

        isWifiAvailable = queryWifiConnected()
        acquireMulticastLock()

        if (udpListenerJob?.isActive != true || udpSocket?.isClosed == true) {
            udpListenerJob?.cancel()
            startUdpListener(activeScope)
        }

        bleMeshEngine.ensureAlive(activeScope)
        publishActiveTransport()
    }

    fun stop() {
        mode = NodeMode.IDLE
        unregisterWifiMonitor()
        bleMeshEngine.stop()

        beaconJob?.cancel()
        beaconJob = null

        try {
            udpSocket?.close()
        } catch (_: Exception) {
        } finally {
            udpSocket = null
        }
        udpListenerJob?.cancel()
        udpListenerJob = null

        synchronized(registryLock) {
            registeredHostsMap.clear()
            connectedServantsMap.clear()
        }
        onRegisteredHostsChanged(emptyList())
        onConnectedServantsChanged(emptyList())

        releaseMulticastLock()
        scope?.cancel()
        scope = null

        onTransportChanged(ConnectionTransport.NONE)
    }

    fun broadcastLocalAlert(
        eventId: String,
        alertType: AlertType,
        triggerWord: String,
        loudnessDb: Int,
        deviceName: String,
    ) {
        val currentPin = HouseholdSecurity.getHouseholdPin(context)
        val packet = AlertPacket(
            eventId = eventId,
            alertType = alertType,
            hopCount = 0,
            ttl = AlertPacket.MAX_HOPS,
            triggerWord = triggerWord.ifBlank { OfflineVoiceDetector.STRICT_TRIGGER_WORD },
            loudnessDb = loudnessDb,
            deviceName = deviceName,
            senderNodeHash = bleMeshEngine.localHash(),
        ).withPinAuth(currentPin)

        if (!markEventSeen(packet.eventId)) return
        // Also record the compact BLE event ID so we ignore our own echoed air broadcast
        markEventSeen("ble-${java.lang.Long.toHexString(AlertPacket.compactEventIdToLong(packet.eventId))}")

        val currentScope = scope ?: return
        currentScope.launch {
            dispatchPacket(packet)
        }
    }

    private suspend fun dispatchPacket(packet: AlertPacket) {
        val wifiUp = queryWifiConnected()
        isWifiAvailable = wifiUp
        publishActiveTransport()

        val sentOverWifi = if (wifiUp) sendUdpToAllHosts(packet) else false
        if (sentOverWifi) {
            Log.i(
                TAG,
                "Dispatched authenticated ${packet.alertType} ${packet.eventId} from ${packet.deviceName} (${packet.loudnessDb}dB) over Wi-Fi UDP",
            )
        } else {
            onTransportChanged(ConnectionTransport.BLUETOOTH_HOP)
        }

        // Always emit high-power connectionless BLE ManufacturerData broadcast for through-wall / Wi-Fi-off delivery
        bleMeshEngine.broadcastHighPowerAlert(packet)
    }

    private fun handleIncomingPacket(packet: AlertPacket, via: ConnectionTransport, senderIp: String? = null) {
        // 1) Cryptographic Household PIN handshake verification before accepting or relaying
        if (!isPacketPinAuthorized(packet, senderIp)) {
            Log.w(
                TAG,
                "Unauthorized alert packet dropped from ${packet.deviceName} (${senderIp ?: "unknown"}) via $via",
            )
            if (mode == NodeMode.HOSTING) {
                reportUnauthorizedAttempt(
                    deviceName = packet.deviceName,
                    sourceAddress = senderIp.orEmpty(),
                    transport = via,
                    reason = "Alert blocked: missing or incorrect Household PIN",
                )
            }
            return
        }

        // 2) Cross-transport deduplication gate (prevents loops and duplicate Wi-Fi + BLE chimes)
        val compactBleKey = if (packet.eventId.startsWith("ble-")) {
            packet.eventId
        } else {
            "ble-${java.lang.Long.toHexString(AlertPacket.compactEventIdToLong(packet.eventId))}"
        }
        val isNewCanonical = markEventSeen(compactBleKey)
        val isNewRaw = if (packet.eventId != compactBleKey) markEventSeen(packet.eventId) else isNewCanonical
        if (!isNewCanonical || !isNewRaw) {
            return
        }

        Log.i(
            TAG,
            "Verified ${packet.alertType} ${packet.eventId} from ${packet.deviceName} (${packet.loudnessDb}dB) hop=${packet.hopCount} via=$via mode=$mode",
        )

        when (mode) {
            NodeMode.HOSTING -> {
                registerServantEntry(
                    deviceName = packet.deviceName,
                    triggerWord = packet.triggerWord,
                    isLowPowerMode = false,
                    batteryPercent = -1,
                    transport = via,
                    ipAddress = senderIp,
                )
                onAlertForHost(packet, via)
                if (via == ConnectionTransport.BLUETOOTH_HOP && queryWifiConnected() && packet.hopCount < packet.ttl) {
                    val currentPin = HouseholdSecurity.getHouseholdPin(context)
                    val bridged = packet.nextHop(bleMeshEngine.localHash()).withPinAuth(currentPin)
                    scope?.launch { sendUdpToAllHosts(bridged) }
                }
            }
            NodeMode.SERVANT -> {
                if (packet.hopCount < packet.ttl && packet.hopCount < AlertPacket.MAX_HOPS) {
                    val currentPin = HouseholdSecurity.getHouseholdPin(context)
                    val forwarded = packet.nextHop(bleMeshEngine.localHash()).withPinAuth(currentPin)
                    scope?.launch {
                        delay(Random.nextLong(120L, 320L))
                        val wifiUp = queryWifiConnected()
                        if (wifiUp) {
                            sendUdpToAllHosts(forwarded)
                            onPacketRelayed(forwarded, ConnectionTransport.WIFI, "Local Wi-Fi Hosts")
                        }
                        if (!wifiUp || via == ConnectionTransport.BLUETOOTH_HOP) {
                            val nextHopLabel = bleMeshEngine.broadcastHighPowerAlert(forwarded)
                            onPacketRelayed(forwarded, ConnectionTransport.BLUETOOTH_HOP, nextHopLabel)
                        }
                    }
                }
            }
            NodeMode.IDLE -> Unit
        }
    }

    private fun isPacketPinAuthorized(packet: AlertPacket, senderAddr: String?): Boolean {
        val expectedPin = HouseholdSecurity.getHouseholdPin(context)
        if (packet.pinHash.isNotBlank() && packet.pinTimestampSec > 0L) {
            if (HouseholdSecurity.verifyPinHash(expectedPin, packet.pinHash, packet.pinTimestampSec)) {
                return true
            }
        }
        if (packet.bleAuthTag != null) {
            if (HouseholdSecurity.verifyBleAuthTag(expectedPin, packet.bleAuthTag)) {
                return true
            }
        }
        val approvalKey = "${packet.deviceName.trim().lowercase()}|${senderAddr.orEmpty().trim().lowercase()}"
        return HouseholdSecurity.isDeviceExplicitlyApproved(context, approvalKey)
    }

    private fun isHeaderPinAuthorized(
        deviceName: String,
        senderAddr: String?,
        pinHash: String?,
        pinTimestampSec: Long,
    ): Boolean {
        val expectedPin = HouseholdSecurity.getHouseholdPin(context)
        if (HouseholdSecurity.verifyPinHash(expectedPin, pinHash, pinTimestampSec)) {
            return true
        }
        val approvalKey = "${deviceName.trim().lowercase()}|${senderAddr.orEmpty().trim().lowercase()}"
        return HouseholdSecurity.isDeviceExplicitlyApproved(context, approvalKey)
    }

    private fun reportUnauthorizedAttempt(
        deviceName: String,
        sourceAddress: String,
        transport: ConnectionTransport,
        reason: String,
    ) {
        val cleanName = deviceName.trim().ifBlank { "Unknown Device" }
        val cleanAddr = sourceAddress.trim().ifBlank { if (transport == ConnectionTransport.WIFI) "LAN" else "BLE" }
        val throttleKey = "${cleanName.lowercase()}|${cleanAddr.lowercase()}"
        val now = SystemClock.elapsedRealtime()
        val shouldEmit = synchronized(unauthorizedThrottleLock) {
            val last = recentUnauthorizedMap[throttleKey] ?: 0L
            if (now - last < UNAUTHORIZED_PROMPT_COOLDOWN_MS) {
                false
            } else {
                recentUnauthorizedMap[throttleKey] = now
                true
            }
        }
        if (!shouldEmit) return

        onUnauthorizedAttempt(
            UnauthorizedAttempt(
                id = java.util.UUID.randomUUID().toString(),
                deviceName = cleanName,
                sourceAddress = cleanAddr,
                transport = transport,
                reason = reason,
                timestampMillis = System.currentTimeMillis(),
            ),
        )
    }

    private fun markEventSeen(eventId: String): Boolean {
        val now = SystemClock.elapsedRealtime()
        synchronized(seenLock) {
            val iterator = seenEventIds.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (now - entry.value > EVENT_CACHE_TTL_MS) {
                    iterator.remove()
                }
            }
            if (seenEventIds.containsKey(eventId)) {
                return false
            }
            seenEventIds[eventId] = now
            return true
        }
    }

    // -------------------------------------------------------------------------
    // LAN Presence Beacons (Multi-Host Registration + Live Connected Servants)
    // -------------------------------------------------------------------------

    private fun startPresenceBeaconLoop(activeScope: CoroutineScope) {
        beaconJob?.cancel()
        beaconJob = activeScope.launch {
            while (isActive && mode != NodeMode.IDLE) {
                if (queryWifiConnected()) {
                    if (mode == NodeMode.HOSTING) {
                        sendHostBeaconUdp()
                    } else if (mode == NodeMode.SERVANT) {
                        sendServantBeaconUdp()
                    }
                }
                pruneStalePeers()
                delay(BEACON_INTERVAL_MS)
            }
        }
    }

    private fun sendHostBeaconUdp() {
        try {
            val nowSec = HouseholdSecurity.currentEpochSeconds()
            val pinHash = HouseholdSecurity.computePinHash(HouseholdSecurity.getHouseholdPin(context), nowSec)
            val json = JSONObject().apply {
                put("type", AlertPacket.FRAME_TYPE_HOST_BEACON)
                put("v", AlertPacket.PROTOCOL_VERSION)
                put("device_name", localDeviceName)
                put("host_role", localHostRole.name)
                put("pin_hash", pinHash)
                put("pin_ts", nowSec)
            }.toString().toByteArray(Charsets.UTF_8)

            val targets = resolveBroadcastAddresses()
            DatagramSocket().use { socket ->
                socket.broadcast = true
                targets.forEach { addr ->
                    socket.send(DatagramPacket(json, json.size, addr, UDP_PORT))
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Host beacon send failed: ${e.message}")
        }
    }

    private fun sendServantBeaconUdp() {
        try {
            val nowSec = HouseholdSecurity.currentEpochSeconds()
            val pinHash = HouseholdSecurity.computePinHash(HouseholdSecurity.getHouseholdPin(context), nowSec)
            val json = JSONObject().apply {
                put("type", AlertPacket.FRAME_TYPE_SERVANT_BEACON)
                put("v", AlertPacket.PROTOCOL_VERSION)
                put("device_name", localDeviceName)
                put("trigger_word", localTriggerWord)
                put("low_power", lowPowerBleEnabled)
                put("battery_pct", localBatteryPercent)
                put("pin_hash", pinHash)
                put("pin_ts", nowSec)
            }.toString().toByteArray(Charsets.UTF_8)

            val targets = resolveBroadcastAddresses()
            DatagramSocket().use { socket ->
                socket.broadcast = true
                targets.forEach { addr ->
                    socket.send(DatagramPacket(json, json.size, addr, UDP_PORT))
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Servant beacon send failed: ${e.message}")
        }
    }

    private fun handleHostBeacon(raw: String, senderIp: String?) {
        try {
            val obj = JSONObject(raw)
            if (obj.optString("type") != AlertPacket.FRAME_TYPE_HOST_BEACON) return
            val name = obj.optString("device_name", "").trim().ifBlank { return }
            val pinHash = obj.optString("pin_hash", "")
            val pinTs = obj.optLong("pin_ts", 0L)
            if (!isHeaderPinAuthorized(name, senderIp, pinHash, pinTs)) {
                Log.w(TAG, "Dropped unauthenticated host_beacon from $name (${senderIp ?: "unknown"})")
                return
            }
            val role = runCatching {
                HostRole.valueOf(obj.optString("host_role", HostRole.SECONDARY_HOST.name))
            }.getOrDefault(HostRole.SECONDARY_HOST)
            registerHostEntry(name, role, senderIp)
        } catch (_: Exception) {
        }
    }

    private fun handleServantBeacon(raw: String, senderIp: String?) {
        if (mode != NodeMode.HOSTING) return
        try {
            val obj = JSONObject(raw)
            if (obj.optString("type") != AlertPacket.FRAME_TYPE_SERVANT_BEACON) return
            val name = obj.optString("device_name", "").trim().ifBlank { return }
            val pinHash = obj.optString("pin_hash", "")
            val pinTs = obj.optLong("pin_ts", 0L)

            if (!isHeaderPinAuthorized(name, senderIp, pinHash, pinTs)) {
                Log.w(TAG, "Unauthorized SERVANT registration dropped from $name (${senderIp ?: "unknown"})")
                reportUnauthorizedAttempt(
                    deviceName = name,
                    sourceAddress = senderIp.orEmpty(),
                    transport = ConnectionTransport.WIFI,
                    reason = "Servant registration blocked: invalid or missing Household PIN",
                )
                return
            }

            val trigger = obj.optString("trigger_word", OfflineVoiceDetector.STRICT_TRIGGER_WORD).trim()
            val lowPower = obj.optBoolean("low_power", false)
            val batteryPct = obj.optInt("battery_pct", -1)
            registerServantEntry(
                deviceName = name,
                triggerWord = trigger,
                isLowPowerMode = lowPower,
                batteryPercent = batteryPct,
                transport = ConnectionTransport.WIFI,
                ipAddress = senderIp,
            )
        } catch (_: Exception) {
        }
    }

    private fun registerHostEntry(deviceName: String, role: HostRole, ipAddress: String?) {
        val now = SystemClock.elapsedRealtime()
        val key = "${deviceName.lowercase()}|${ipAddress.orEmpty()}"
        val snapshot: List<RegisteredHost> = synchronized(registryLock) {
            registeredHostsMap[key] = RegisteredHost(
                deviceName = deviceName,
                role = role,
                ipAddress = ipAddress,
                lastSeenElapsedMs = now,
            )
            registeredHostsMap.values
                .sortedWith(compareBy<RegisteredHost> { it.role != HostRole.MAIN_HOST }.thenBy { it.deviceName })
        }
        onRegisteredHostsChanged(snapshot)
    }

    private fun registerServantEntry(
        deviceName: String,
        triggerWord: String,
        isLowPowerMode: Boolean,
        batteryPercent: Int,
        transport: ConnectionTransport,
        ipAddress: String?,
    ) {
        val now = SystemClock.elapsedRealtime()
        val key = deviceName.trim().lowercase()
        val snapshot: List<ConnectedServant> = synchronized(registryLock) {
            val existing = connectedServantsMap[key]
            connectedServantsMap[key] = ConnectedServant(
                deviceName = deviceName.trim(),
                triggerWord = triggerWord.ifBlank { existing?.triggerWord ?: OfflineVoiceDetector.STRICT_TRIGGER_WORD },
                isLowPowerMode = isLowPowerMode,
                batteryPercent = if (batteryPercent >= 0) batteryPercent else (existing?.batteryPercent ?: -1),
                transport = transport,
                ipAddress = ipAddress ?: existing?.ipAddress,
                lastSeenElapsedMs = now,
            )
            connectedServantsMap.values.sortedBy { it.deviceName.lowercase() }
        }
        onConnectedServantsChanged(snapshot)
    }

    private fun pruneStalePeers() {
        val now = SystemClock.elapsedRealtime()
        var hostsSnapshot: List<RegisteredHost>? = null
        var servantsSnapshot: List<ConnectedServant>? = null

        synchronized(registryLock) {
            var hostsChanged = false
            val hostIt = registeredHostsMap.entries.iterator()
            while (hostIt.hasNext()) {
                val entry = hostIt.next()
                val isSelfHost = mode == NodeMode.HOSTING && entry.value.ipAddress == null
                if (!isSelfHost && now - entry.value.lastSeenElapsedMs > PEER_STALE_TIMEOUT_MS) {
                    hostIt.remove()
                    hostsChanged = true
                }
            }
            if (hostsChanged) {
                hostsSnapshot = registeredHostsMap.values
                    .sortedWith(compareBy<RegisteredHost> { it.role != HostRole.MAIN_HOST }.thenBy { it.deviceName })
            }

            var servantsChanged = false
            val servantIt = connectedServantsMap.entries.iterator()
            while (servantIt.hasNext()) {
                val entry = servantIt.next()
                if (now - entry.value.lastSeenElapsedMs > PEER_STALE_TIMEOUT_MS) {
                    servantIt.remove()
                    servantsChanged = true
                }
            }
            if (servantsChanged) {
                servantsSnapshot = connectedServantsMap.values.sortedBy { it.deviceName.lowercase() }
            }
        }

        hostsSnapshot?.let { onRegisteredHostsChanged(it) }
        servantsSnapshot?.let { onConnectedServantsChanged(it) }
    }

    // -------------------------------------------------------------------------
    // Primary Transport: Local Wi-Fi UDP Broadcast + Registered Host Unicast
    // -------------------------------------------------------------------------

    private fun startUdpListener(activeScope: CoroutineScope) {
        udpListenerJob = activeScope.launch {
            while (isActive) {
                try {
                    val socket = DatagramSocket(null).apply {
                        reuseAddress = true
                        broadcast = true
                        bind(InetSocketAddress(UDP_PORT))
                    }
                    udpSocket = socket
                    val buffer = ByteArray(1024)

                    while (isActive && !socket.isClosed) {
                        val datagram = DatagramPacket(buffer, buffer.size)
                        socket.receive(datagram)
                        val payload = String(datagram.data, 0, datagram.length, Charsets.UTF_8)
                        val senderIp = datagram.address?.hostAddress

                        when {
                            payload.contains("\"host_beacon\"") -> handleHostBeacon(payload, senderIp)
                            payload.contains("\"servant_beacon\"") -> handleServantBeacon(payload, senderIp)
                            else -> {
                                AlertPacket.fromJsonFrame(payload)?.let { packet ->
                                    handleIncomingPacket(packet, ConnectionTransport.WIFI, senderIp)
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    if (isActive) {
                        Log.w(TAG, "UDP listener interrupted: ${e.message}")
                        delay(1500L)
                    }
                }
            }
        }
    }

    private fun sendUdpToAllHosts(packet: AlertPacket): Boolean {
        return try {
            val payload = packet.toJsonFrame().toByteArray(Charsets.UTF_8)
            val targets = linkedSetOf<InetAddress>()
            targets.addAll(resolveBroadcastAddresses())

            val knownIps = synchronized(registryLock) {
                registeredHostsMap.values.mapNotNull { it.ipAddress }
            }
            knownIps.forEach { ip ->
                runCatching { targets.add(InetAddress.getByName(ip)) }
            }

            DatagramSocket().use { socket ->
                socket.broadcast = true
                repeat(2) { attempt ->
                    targets.forEach { address ->
                        runCatching {
                            val datagram = DatagramPacket(payload, payload.size, address, UDP_PORT)
                            socket.send(datagram)
                        }
                    }
                    if (attempt == 0) Thread.sleep(60L)
                }
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "UDP broadcast failed, falling back to BLE Mesh: ${e.message}")
            false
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
        } catch (e: Exception) {
            Log.w(TAG, "Could not enumerate subnet broadcast addresses", e)
        }
        try {
            addresses.add(InetAddress.getByName("255.255.255.255"))
        } catch (_: Exception) {
        }
        return addresses.toList()
    }

    private fun registerWifiMonitor() {
        val cm = connectivityManager ?: return
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                isWifiAvailable = true
                publishActiveTransport()
                if (mode == NodeMode.HOSTING) {
                    scope?.launch { sendHostBeaconUdp() }
                } else if (mode == NodeMode.SERVANT) {
                    scope?.launch { sendServantBeaconUdp() }
                }
            }

            override fun onLost(network: Network) {
                isWifiAvailable = queryWifiConnected()
                publishActiveTransport()
            }
        }
        wifiNetworkCallback = callback
        try {
            cm.registerNetworkCallback(request, callback)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register Wi-Fi NetworkCallback", e)
        }
    }

    private fun unregisterWifiMonitor() {
        val cm = connectivityManager ?: return
        val cb = wifiNetworkCallback ?: return
        try {
            cm.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        } finally {
            wifiNetworkCallback = null
        }
    }

    @Suppress("DEPRECATION")
    private fun queryWifiConnected(): Boolean {
        val cm = connectivityManager ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val active = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(active) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        } else {
            val info = cm.activeNetworkInfo
            info != null && info.isConnected && info.type == ConnectivityManager.TYPE_WIFI
        }
    }

    private fun acquireMulticastLock() {
        try {
            if (multicastLock == null) {
                multicastLock = wifiManager?.createMulticastLock("CallRelay::WifiBroadcast")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (multicastLock?.isHeld == false) {
                multicastLock?.acquire()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not acquire MulticastLock", e)
        }
    }

    private fun releaseMulticastLock() {
        try {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        } catch (_: Exception) {
        } finally {
            multicastLock = null
        }
    }

    private fun publishActiveTransport() {
        if (mode == NodeMode.IDLE) {
            onTransportChanged(ConnectionTransport.NONE)
            return
        }
        val transport = if (isWifiAvailable) {
            ConnectionTransport.WIFI
        } else {
            ConnectionTransport.BLUETOOTH_HOP
        }
        onTransportChanged(transport)
    }

    companion object {
        private const val TAG = "NetworkRelayManager"
        const val UDP_PORT = 45871
        private const val MAX_SEEN_EVENTS = 256
        private const val EVENT_CACHE_TTL_MS = 5 * 60 * 1000L
        private const val BEACON_INTERVAL_MS = 15_000L
        private const val PEER_STALE_TIMEOUT_MS = 60_000L
        private const val UNAUTHORIZED_PROMPT_COOLDOWN_MS = 30_000L
    }
}
