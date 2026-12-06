package com.example

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.util.UUID

/**
 * Nearby CallRelay peer observed via BLE presence Manufacturer Data advertisements.
 */
data class BleNeighborEntry(
    val nodeIdHash: Int,
    val address: String,
    val role: NodeMode,
    val rssiDbm: Int,
    val shortName: String,
    val lastSeenElapsedMs: Long,
)

/**
 * High-Power Connectionless BLE Broadcasting & Unfiltered Low-Latency Scanner Engine.
 *
 * Replaces fragile GATT socket connections with instant air-packet broadcasting for reliable
 * long-range wall penetration (8+ ft across rooms):
 * - Advertiser (Servant / Relay): Uses `ADVERTISE_TX_POWER_HIGH` + `ADVERTISE_MODE_BALANCED`
 *   with `setConnectable(false)` and packs the 22-byte alert payload (event ID, Household PIN
 *   SHA-256 hash tag, loudness dB, device name) directly into `addManufacturerData()`.
 * - Scanner (Host / Relay): Uses `SCAN_MODE_LOW_LATENCY` with NO filters (`startScan(null, ...)`),
 *   continuously scanning the air and extracting matching Manufacturer ID packets instantly with
 *   zero connection handshake overhead.
 * - Keeps Classic Bluetooth RFCOMM as an automatic fallback only on legacy devices whose chipset
 *   reports `isMultipleAdvertisementSupported == false`.
 */
class BleMeshRelayEngine(
    private val context: Context,
    private val onPacketReceived: (packet: AlertPacket, remoteAddress: String?) -> Unit,
    private val onNeighborTableChanged: (activeCount: Int, nearestSummary: String) -> Unit,
) {

    private val bluetoothManager =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter?
        get() = bluetoothManager?.adapter

    private val localNodeHash: Int = TriggerPreferences.getDeviceId(context).hashCode()

    private var scope: CoroutineScope? = null
    private var activeMode: NodeMode = NodeMode.IDLE
    private var localDeviceName: String = AlertPacket.DEFAULT_DEVICE_NAME

    @Volatile
    private var lowPowerEnabled: Boolean = false

    @Volatile
    private var isBleScanning: Boolean = false

    private var bleScanCallback: ScanCallback? = null
    private var bleAdvertiseCallback: AdvertiseCallback? = null
    private var bleAlertBurstJob: Job? = null
    private var neighborPruneJob: Job? = null

    private var rfcommServerSocket: BluetoothServerSocket? = null
    private var rfcommAcceptJob: Job? = null

    private val neighborLock = Any()
    private val neighborRoutingTable = LinkedHashMap<Int, BleNeighborEntry>()

    fun localHash(): Int = localNodeHash

    fun isBluetoothReady(): Boolean {
        val adapter = bluetoothAdapter ?: return false
        return try {
            adapter.isEnabled
        } catch (_: SecurityException) {
            false
        }
    }

    fun start(
        activeScope: CoroutineScope,
        mode: NodeMode,
        deviceName: String,
        lowPower: Boolean,
    ) {
        stop()
        scope = activeScope
        activeMode = mode
        localDeviceName = deviceName.trim().ifBlank { AlertPacket.DEFAULT_DEVICE_NAME }
        lowPowerEnabled = lowPower

        if (!isBluetoothReady()) {
            onNeighborTableChanged(0, "")
            return
        }

        startBleScanning()
        startPresenceAdvertising()
        startClassicRfcommServer(activeScope)
        startNeighborPruneLoop(activeScope)
    }

    fun updateDeviceName(name: String) {
        localDeviceName = name.trim().ifBlank { AlertPacket.DEFAULT_DEVICE_NAME }
        if (activeMode != NodeMode.IDLE && isBluetoothReady() && bleAlertBurstJob?.isActive != true) {
            startPresenceAdvertising()
        }
    }

    fun setLowPowerMode(enabled: Boolean) {
        if (lowPowerEnabled == enabled) return
        lowPowerEnabled = enabled
        if (activeMode == NodeMode.IDLE || !isBluetoothReady()) return

        stopBleScanning()
        startBleScanning()
        if (bleAlertBurstJob?.isActive != true) {
            startPresenceAdvertising()
        }
    }

    fun ensureAlive(activeScope: CoroutineScope) {
        if (activeMode == NodeMode.IDLE || !isBluetoothReady()) return
        scope = activeScope
        if (!isBleScanning) {
            startBleScanning()
        }
        if (bleAdvertiseCallback == null) {
            startPresenceAdvertising()
        }
        if (rfcommAcceptJob?.isActive != true) {
            startClassicRfcommServer(activeScope)
        }
    }

    fun stop() {
        activeMode = NodeMode.IDLE
        neighborPruneJob?.cancel()
        neighborPruneJob = null
        bleAlertBurstJob?.cancel()
        bleAlertBurstJob = null

        stopBleAdvertising()
        stopBleScanning()

        try {
            rfcommServerSocket?.close()
        } catch (_: Exception) {
        } finally {
            rfcommServerSocket = null
        }
        rfcommAcceptJob?.cancel()
        rfcommAcceptJob = null

        synchronized(neighborLock) {
            neighborRoutingTable.clear()
        }
        onNeighborTableChanged(0, "")
    }

    /**
     * Broadcasts an alert packet connectionlessly at maximum BLE TX power (`ADVERTISE_TX_POWER_HIGH`,
     * `ADVERTISE_MODE_BALANCED`) using `addManufacturerData(CALLRELAY_MANUFACTURER_ID, payload)`.
     * Returns the nearest detected neighbor label (if any) for UI telemetry.
     */
    fun broadcastHighPowerAlert(packet: AlertPacket): String? {
        val adapter = bluetoothAdapter
        if (adapter == null || !isBluetoothReady()) {
            Log.w(TAG, "Bluetooth disabled; cannot broadcast high-power BLE alert")
            return null
        }

        val outbound = packet.copy(senderNodeHash = localNodeHash)
        val nearestLabel = getNearestNeighborSummary()

        val advertised = startHighPowerManufacturerAlertBurst(adapter, outbound)
        if (!advertised) {
            Log.i(TAG, "BLE peripheral advertising unavailable; falling back to Classic RFCOMM")
            sendViaClassicRfcomm(adapter, outbound)
        }
        return nearestLabel.ifBlank { "BLE Air Broadcast" }
    }

    private fun getNearestNeighborSummary(): String {
        val now = SystemClock.elapsedRealtime()
        synchronized(neighborLock) {
            pruneStaleNeighborsLocked(now)
            val best = neighborRoutingTable.values
                .filter { it.nodeIdHash != localNodeHash && it.rssiDbm > RSSI_THRESHOLD_DBM }
                .maxByOrNull { it.rssiDbm }
            return best?.let { "${it.shortName} (${it.rssiDbm} dBm)" }.orEmpty()
        }
    }

    // -------------------------------------------------------------------------
    // High-Power Connectionless BLE Advertising (Manufacturer Data, <= 22 bytes)
    // -------------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    private fun startHighPowerManufacturerAlertBurst(
        adapter: BluetoothAdapter,
        packet: AlertPacket,
    ): Boolean {
        if (!hasBluetoothAdvertisePermission()) return false
        if (!adapter.isMultipleAdvertisementSupported) return false
        val advertiser: BluetoothLeAdvertiser = adapter.bluetoothLeAdvertiser ?: return false

        stopBleAdvertising()

        // High-Power Connectionless Broadcast: ADVERTISE_TX_POWER_HIGH + ADVERTISE_MODE_BALANCED
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(false)
            .setTimeout(BLE_ALERT_BURST_MS)
            .build()

        val currentPin = HouseholdSecurity.getHouseholdPin(context)
        val manufacturerPayload = packet.toBleManufacturerData(currentPin)

        val primaryData = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addManufacturerData(CALLRELAY_MANUFACTURER_ID, manufacturerPayload)
            .build()

        val scanResponse = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addManufacturerData(CALLRELAY_NAME_MANUFACTURER_ID, packet.toBleDeviceNameData())
            .build()

        val callback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                Log.i(
                    TAG,
                    "High-power BLE ManufacturerData broadcast active (TX=HIGH, bytes=${manufacturerPayload.size}, device=${packet.deviceName})",
                )
            }

            override fun onStartFailure(errorCode: Int) {
                Log.w(TAG, "High-power BLE broadcast failed (code=$errorCode), using RFCOMM fallback")
                scope?.launch { sendViaClassicRfcomm(adapter, packet) }
            }
        }
        bleAdvertiseCallback = callback

        return try {
            advertiser.startAdvertising(settings, primaryData, scanResponse, callback)
            bleAlertBurstJob?.cancel()
            bleAlertBurstJob = scope?.launch {
                delay(BLE_ALERT_BURST_MS.toLong())
                if (activeMode != NodeMode.IDLE) {
                    startPresenceAdvertising()
                }
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "High-power BLE broadcast threw: ${e.message}")
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun startPresenceAdvertising() {
        if (activeMode == NodeMode.IDLE || !hasBluetoothAdvertisePermission()) return
        val adapter = bluetoothAdapter ?: return
        if (!adapter.isEnabled || !adapter.isMultipleAdvertisementSupported) return
        val advertiser: BluetoothLeAdvertiser = adapter.bluetoothLeAdvertiser ?: return

        stopBleAdvertising()

        // Compact 17-byte Presence Manufacturer Data frame:
        // Byte 0: (frameKind=2 << 6) | roleCode (1=HOST, 2=SERVANT)
        // Bytes 1..4: localNodeHash
        // Bytes 5..16: up to 12 bytes UTF-8 shortName
        val roleCode = if (activeMode == NodeMode.HOSTING) ROLE_CODE_HOST else ROLE_CODE_SERVANT
        val headerByte = ((AlertPacket.BLE_FRAME_KIND_PRESENCE shl 6) or (roleCode and 0x03)).toByte()
        val shortNameBytes = localDeviceName.toByteArray(Charsets.UTF_8).let {
            if (it.size <= PRESENCE_MAX_NAME_BYTES) it else it.copyOf(PRESENCE_MAX_NAME_BYTES)
        }
        val presencePayload = ByteBuffer.allocate(PRESENCE_MIN_BYTES + shortNameBytes.size)
            .put(headerByte)
            .putInt(localNodeHash)
            .put(shortNameBytes)
            .array()

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(
                if (lowPowerEnabled) {
                    AdvertiseSettings.ADVERTISE_MODE_LOW_POWER
                } else {
                    AdvertiseSettings.ADVERTISE_MODE_BALANCED
                },
            )
            .setTxPowerLevel(
                if (lowPowerEnabled) {
                    AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM
                } else {
                    AdvertiseSettings.ADVERTISE_TX_POWER_HIGH
                },
            )
            .setConnectable(false)
            .setTimeout(0)
            .build()

        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addManufacturerData(CALLRELAY_MANUFACTURER_ID, presencePayload)
            .build()

        val callback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                Log.d(TAG, "Connectionless BLE presence beacon active for $localDeviceName")
            }

            override fun onStartFailure(errorCode: Int) {
                Log.w(TAG, "BLE presence beacon failed (code=$errorCode)")
            }
        }
        bleAdvertiseCallback = callback
        try {
            advertiser.startAdvertising(settings, data, callback)
        } catch (e: Exception) {
            Log.w(TAG, "BLE presence advertise threw: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopBleAdvertising() {
        val callback = bleAdvertiseCallback ?: return
        bleAdvertiseCallback = null
        if (!hasBluetoothAdvertisePermission()) return
        try {
            bluetoothAdapter?.bluetoothLeAdvertiser?.stopAdvertising(callback)
        } catch (_: Exception) {
        }
    }

    // -------------------------------------------------------------------------
    // Continuous Unfiltered Low-Latency BLE Scanner (Host / Relay)
    // -------------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    private fun startBleScanning() {
        if (isBleScanning || !hasBluetoothScanPermission()) return
        val adapter = bluetoothAdapter ?: return
        if (!adapter.isEnabled) return

        val scanner: BluetoothLeScanner = adapter.bluetoothLeScanner ?: return

        val scanMode = if (lowPowerEnabled) {
            ScanSettings.SCAN_MODE_LOW_POWER
        } else {
            ScanSettings.SCAN_MODE_LOW_LATENCY
        }

        val settings = ScanSettings.Builder()
            .setScanMode(scanMode)
            .build()

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult?) {
                val res = result ?: return
                val record = res.scanRecord ?: return

                // Inspect incoming air packet for CallRelay's unique Manufacturer ID
                val mfrData = record.getManufacturerSpecificData(CALLRELAY_MANUFACTURER_ID) ?: return
                if (mfrData.isEmpty()) return

                val frameKind = (mfrData[0].toInt() and 0xFF) ushr 6
                when (frameKind) {
                    AlertPacket.BLE_FRAME_KIND_ALERT -> {
                        val fullNameData = record.getManufacturerSpecificData(CALLRELAY_NAME_MANUFACTURER_ID)
                        val packet = AlertPacket.fromBleManufacturerData(mfrData, fullNameData) ?: return
                        onPacketReceived(packet, res.device?.address)
                    }
                    AlertPacket.BLE_FRAME_KIND_PRESENCE -> {
                        recordBleNeighbor(res.device?.address.orEmpty(), res.rssi, mfrData)
                    }
                }
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>?) {
                results?.forEach { onScanResult(ScanSettings.CALLBACK_TYPE_ALL_MATCHES, it) }
            }

            override fun onScanFailed(errorCode: Int) {
                Log.w(TAG, "BLE unfiltered scan failed with code=$errorCode")
                isBleScanning = false
            }
        }

        bleScanCallback = callback
        try {
            // Unfiltered continuous scanning (null filters) so air packets are captured immediately
            scanner.startScan(null, settings, callback)
            isBleScanning = true
            Log.i(TAG, "Unfiltered BLE scanner started (mode=${if (lowPowerEnabled) "LOW_POWER" else "LOW_LATENCY"})")
        } catch (e: Exception) {
            Log.w(TAG, "Unable to start BLE scan: ${e.message}")
            isBleScanning = false
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopBleScanning() {
        val callback = bleScanCallback ?: return
        bleScanCallback = null
        isBleScanning = false
        if (!hasBluetoothScanPermission()) return
        try {
            bluetoothAdapter?.bluetoothLeScanner?.stopScan(callback)
        } catch (_: Exception) {
        }
    }

    // -------------------------------------------------------------------------
    // RSSI Presence Telemetry Table
    // -------------------------------------------------------------------------

    private fun startNeighborPruneLoop(activeScope: CoroutineScope) {
        neighborPruneJob?.cancel()
        neighborPruneJob = activeScope.launch {
            while (isActive && activeMode != NodeMode.IDLE) {
                delay(NEIGHBOR_PRUNE_INTERVAL_MS)
                val changed = synchronized(neighborLock) {
                    pruneStaleNeighborsLocked(SystemClock.elapsedRealtime())
                }
                if (changed) {
                    publishNeighborTelemetry()
                }
            }
        }
    }

    private fun recordBleNeighbor(
        address: String,
        rssiDbm: Int,
        presenceBytes: ByteArray,
    ) {
        if (presenceBytes.size < PRESENCE_MIN_BYTES) return
        val buffer = ByteBuffer.wrap(presenceBytes)
        val header = buffer.get().toInt() and 0xFF
        val roleCode = header and 0x03
        val remoteHash = buffer.int
        if (remoteHash == localNodeHash) return

        val role = if (roleCode == ROLE_CODE_HOST) NodeMode.HOSTING else NodeMode.SERVANT
        val nameBytes = ByteArray(presenceBytes.size - PRESENCE_MIN_BYTES)
        buffer.get(nameBytes)
        val shortName = runCatching { String(nameBytes, Charsets.UTF_8).trim('\u0000', ' ') }
            .getOrNull()
            .orEmpty()
            .ifBlank { if (role == NodeMode.HOSTING) "Host" else "Servant" }

        val now = SystemClock.elapsedRealtime()
        synchronized(neighborLock) {
            val previous = neighborRoutingTable[remoteHash]
            val smoothedRssi = if (previous != null && now - previous.lastSeenElapsedMs < 8_000L) {
                ((previous.rssiDbm * 3) + (rssiDbm * 7)) / 10
            } else {
                rssiDbm
            }
            neighborRoutingTable[remoteHash] = BleNeighborEntry(
                nodeIdHash = remoteHash,
                address = address,
                role = role,
                rssiDbm = smoothedRssi,
                shortName = shortName,
                lastSeenElapsedMs = now,
            )
            pruneStaleNeighborsLocked(now)
        }
        publishNeighborTelemetry()
    }

    private fun pruneStaleNeighborsLocked(nowElapsedMs: Long): Boolean {
        var removed = false
        val it = neighborRoutingTable.entries.iterator()
        while (it.hasNext()) {
            if (nowElapsedMs - it.next().value.lastSeenElapsedMs > NEIGHBOR_TTL_MS) {
                it.remove()
                removed = true
            }
        }
        return removed
    }

    private fun publishNeighborTelemetry() {
        val now = SystemClock.elapsedRealtime()
        val (activeCount, summary) = synchronized(neighborLock) {
            pruneStaleNeighborsLocked(now)
            val active = neighborRoutingTable.values
                .filter { it.nodeIdHash != localNodeHash && it.rssiDbm > RSSI_THRESHOLD_DBM }
                .sortedByDescending { it.rssiDbm }
            val nearest = active.firstOrNull()?.let { "${it.shortName} (${it.rssiDbm} dBm)" }.orEmpty()
            Pair(active.size, nearest)
        }
        onNeighborTableChanged(activeCount, summary)
    }

    // -------------------------------------------------------------------------
    // Classic Bluetooth RFCOMM Fallback (only for legacy devices lacking BLE Adv)
    // -------------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    private fun startClassicRfcommServer(activeScope: CoroutineScope) {
        if (!hasBluetoothConnectPermission()) return
        val adapter = bluetoothAdapter ?: return
        if (!adapter.isEnabled) return

        rfcommAcceptJob = activeScope.launch {
            while (isActive) {
                try {
                    val server = adapter.listenUsingInsecureRfcommWithServiceRecord(
                        RFCOMM_SERVICE_NAME,
                        RFCOMM_SERVICE_UUID,
                    )
                    rfcommServerSocket = server
                    while (isActive) {
                        val client = server.accept() ?: break
                        launch {
                            client.use { socket ->
                                val reader = BufferedReader(InputStreamReader(socket.inputStream, Charsets.UTF_8))
                                val line = reader.readLine()
                                if (!line.isNullOrBlank()) {
                                    AlertPacket.fromJsonFrame(line)?.let { pkt ->
                                        onPacketReceived(pkt, socket.remoteDevice?.address)
                                    }
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    if (isActive) {
                        Log.w(TAG, "RFCOMM server loop paused: ${e.message}")
                        delay(3000L)
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun sendViaClassicRfcomm(adapter: BluetoothAdapter, packet: AlertPacket) {
        if (!hasBluetoothConnectPermission()) return
        val bonded: Set<BluetoothDevice> = try {
            adapter.bondedDevices.orEmpty()
        } catch (_: SecurityException) {
            emptySet()
        }
        if (bonded.isEmpty()) return

        val frameBytes = (packet.toJsonFrame() + "\n").toByteArray(Charsets.UTF_8)
        bonded.forEach { device ->
            scope?.launch {
                try {
                    val socket = device.createInsecureRfcommSocketToServiceRecord(RFCOMM_SERVICE_UUID)
                    socket.use {
                        it.connect()
                        it.outputStream.write(frameBytes)
                        it.outputStream.flush()
                    }
                } catch (_: Exception) {
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Runtime Permission Helpers (API 22 - API 35)
    // -------------------------------------------------------------------------

    private fun hasBluetoothScanPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun hasBluetoothAdvertisePermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_ADVERTISE) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun hasBluetoothConnectPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    companion object {
        private const val TAG = "BleMeshRelayEngine"

        // Unique 16-bit BLE Manufacturer IDs for CallRelay connectionless air packets
        const val CALLRELAY_MANUFACTURER_ID = 0xC411
        const val CALLRELAY_NAME_MANUFACTURER_ID = 0xC412

        const val RSSI_THRESHOLD_DBM = -85
        private const val NEIGHBOR_TTL_MS = 45_000L
        private const val NEIGHBOR_PRUNE_INTERVAL_MS = 10_000L
        private const val BLE_ALERT_BURST_MS = 6_000

        private const val ROLE_CODE_HOST = 1
        private const val ROLE_CODE_SERVANT = 2
        private const val PRESENCE_MIN_BYTES = 5 // 1 byte header + 4 bytes nodeHash
        private const val PRESENCE_MAX_NAME_BYTES = 12

        private const val RFCOMM_SERVICE_NAME = "CallRelayMesh"
        private val RFCOMM_SERVICE_UUID: UUID =
            UUID.fromString("8c411000-6b4e-4d58-9c33-6c6172656c61")
    }
}
