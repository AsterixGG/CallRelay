package com.example

import android.content.Context
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.nio.ByteBuffer
import java.util.UUID

enum class NodeMode {
    IDLE,
    HOSTING,
    SERVANT,
}

enum class HostRole {
    MAIN_HOST,
    SECONDARY_HOST,
}

enum class AlertType {
    VOICE,
    MANUAL_RING,
}

enum class ConnectionTransport {
    NONE,
    WIFI,
    BLUETOOTH_HOP,
}

data class RegisteredHost(
    val deviceName: String,
    val role: HostRole,
    val ipAddress: String?,
    val lastSeenElapsedMs: Long,
)

data class ConnectedServant(
    val deviceName: String,
    val triggerWord: String,
    val isLowPowerMode: Boolean,
    val batteryPercent: Int,
    val transport: ConnectionTransport,
    val ipAddress: String?,
    val lastSeenElapsedMs: Long,
)

data class AlertLogEntry(
    val eventId: String,
    val alertType: AlertType,
    val deviceName: String,
    val triggerWord: String,
    val loudnessDb: Int,
    val comparisonText: String,
    val transport: ConnectionTransport,
    val hopCount: Int,
    val timestampMillis: Long,
)

data class UnauthorizedAttempt(
    val id: String,
    val deviceName: String,
    val sourceAddress: String,
    val transport: ConnectionTransport,
    val reason: String,
    val timestampMillis: Long,
) {
    fun approvalKey(): String = "${deviceName.trim().lowercase()}|${sourceAddress.trim().lowercase()}"
}

data class AlertPacket(
    val eventId: String,
    val alertType: AlertType = AlertType.VOICE,
    val hopCount: Int = 0,
    val ttl: Int = MAX_HOPS,
    val triggerWord: String = OfflineVoiceDetector.STRICT_TRIGGER_WORD,
    val loudnessDb: Int = DEFAULT_LOUDNESS_DB,
    val deviceName: String = DEFAULT_DEVICE_NAME,
    val senderNodeHash: Int = 0,
    val pinHash: String = "",
    val pinTimestampSec: Long = 0L,
    val bleAuthTag: ByteArray? = null,
) {
    fun nextHop(fromNodeHash: Int = senderNodeHash): AlertPacket = copy(
        hopCount = hopCount + 1,
        senderNodeHash = fromNodeHash,
    )

    fun withPinAuth(pin: String, nowSec: Long = HouseholdSecurity.currentEpochSeconds()): AlertPacket {
        return copy(
            pinTimestampSec = nowSec,
            pinHash = HouseholdSecurity.computePinHash(pin, nowSec),
            bleAuthTag = HouseholdSecurity.computeBleAuthTag(pin, nowSec),
        )
    }

    /**
     * JSON alert packet used across local Wi-Fi UDP, BLE GATT nearest-neighbor handshakes, and Classic RFCOMM relays.
     */
    fun toJsonFrame(): String {
        val cleanDevice = deviceName.trim().ifBlank { DEFAULT_DEVICE_NAME }.take(32)
        val cleanTrigger = triggerWord.trim().ifBlank { OfflineVoiceDetector.STRICT_TRIGGER_WORD }.take(32)
        return JSONObject().apply {
            put("type", FRAME_TYPE_ALERT)
            put("v", PROTOCOL_VERSION)
            put("event_id", eventId)
            put("alert_type", alertType.name)
            put("hop", hopCount)
            put("ttl", ttl)
            put("trigger_word", cleanTrigger)
            put("trigger_name", cleanTrigger)
            put("loudness_db", loudnessDb.coerceIn(0, 140))
            put("device_name", cleanDevice)
            put("servant_name", cleanDevice)
            put("sender_hash", senderNodeHash)
            if (pinHash.isNotBlank() && pinTimestampSec > 0L) {
                put("pin_hash", pinHash)
                put("pin_ts", pinTimestampSec)
            }
        }.toString()
    }

    /**
     * Compact 22-byte connectionless BLE Manufacturer Data payload (`addManufacturerData`):
     * - Byte  0    : flags = (frameKind:2 = 01 | alertType:1 | hopCount:3 | reserved:2)
     * - Bytes 1..8 : compact 64-bit Event ID (derived from UUID MSB ^ LSB for deduplication)
     * - Bytes 9..12: 4-byte SHA-256 Household PIN hash tag
     * - Byte  13   : loudness_db (0..140)
     * - Bytes 14..21: 8-byte UTF-8 device name (zero-padded)
     * Total BLE 4.0 AD size = 3 (flags) + 4 (Mfr header + ID) + 22 = 29 bytes <= 31-byte limit.
     */
    fun toBleManufacturerData(pin: String = HouseholdSecurity.DEFAULT_HOUSEHOLD_PIN): ByteArray {
        val compactEventLong = compactEventIdToLong(eventId)
        val typeBit = if (alertType == AlertType.MANUAL_RING) 1 else 0
        val headerByte = ((BLE_FRAME_KIND_ALERT shl 6) or
            (typeBit shl 5) or
            ((hopCount.coerceIn(0, 7) and 0x07) shl 2)).toByte()
        val pinTag = bleAuthTag?.takeIf { it.size == HouseholdSecurity.BLE_AUTH_TAG_SIZE }
            ?: HouseholdSecurity.computeBleAuthTag(pin)
        val safeDb = loudnessDb.coerceIn(0, 140).toByte()

        val rawName = deviceName.trim().ifBlank { DEFAULT_DEVICE_NAME }.toByteArray(Charsets.UTF_8)
        val fixedName = ByteArray(BLE_MFR_INLINE_NAME_BYTES)
        System.arraycopy(rawName, 0, fixedName, 0, minOf(rawName.size, BLE_MFR_INLINE_NAME_BYTES))

        return ByteBuffer.allocate(BLE_MFR_PAYLOAD_SIZE)
            .put(headerByte)
            .putLong(compactEventLong)
            .put(pinTag)
            .put(safeDb)
            .put(fixedName)
            .array()
    }

    /**
     * Full UTF-8 custom device name (up to 22 bytes) carried in the companion BLE Scan Response.
     */
    fun toBleDeviceNameData(): ByteArray {
        val clean = deviceName.trim().ifBlank { DEFAULT_DEVICE_NAME }
        val raw = clean.toByteArray(Charsets.UTF_8)
        return if (raw.size <= BLE_MAX_DEVICE_NAME_BYTES) raw else raw.copyOf(BLE_MAX_DEVICE_NAME_BYTES)
    }

    companion object {
        const val FRAME_TYPE_ALERT = "alert"
        const val FRAME_TYPE_HOST_BEACON = "host_beacon"
        const val FRAME_TYPE_SERVANT_BEACON = "servant_beacon"
        const val PROTOCOL_VERSION = 3
        const val MAX_HOPS = 6
        const val BLE_FRAME_KIND_ALERT = 1
        const val BLE_FRAME_KIND_PRESENCE = 2
        const val BLE_MFR_PAYLOAD_SIZE = 22
        const val BLE_MFR_INLINE_NAME_BYTES = 8
        const val BLE_MAX_DEVICE_NAME_BYTES = 22
        const val DEFAULT_LOUDNESS_DB = 65
        const val DEFAULT_DEVICE_NAME = "Servant 1"

        fun compactEventIdToLong(eventId: String): Long {
            return try {
                val uuid = UUID.fromString(eventId)
                uuid.mostSignificantBits xor uuid.leastSignificantBits
            } catch (_: IllegalArgumentException) {
                val uuid = UUID.nameUUIDFromBytes(eventId.toByteArray(Charsets.UTF_8))
                uuid.mostSignificantBits xor uuid.leastSignificantBits
            }
        }

        fun fromJsonFrame(raw: String): AlertPacket? {
            val trimmed = raw.trim()
            if (!trimmed.startsWith("{")) return null
            return try {
                val obj = JSONObject(trimmed)
                val type = obj.optString("type", FRAME_TYPE_ALERT)
                if (type != FRAME_TYPE_ALERT) return null
                val eventId = obj.optString("event_id", "").trim()
                if (eventId.isEmpty()) return null
                val alertType = runCatching {
                    AlertType.valueOf(obj.optString("alert_type", AlertType.VOICE.name))
                }.getOrDefault(AlertType.VOICE)
                val hop = obj.optInt("hop", 0).coerceAtLeast(0)
                val ttl = obj.optInt("ttl", MAX_HOPS).coerceIn(1, MAX_HOPS)
                val trigger = obj.optString("trigger_word", "")
                    .ifBlank { obj.optString("trigger_name", OfflineVoiceDetector.STRICT_TRIGGER_WORD) }
                    .trim()
                val loudnessDb = obj.optInt("loudness_db", DEFAULT_LOUDNESS_DB).coerceIn(20, 140)
                val customName = obj.optString("device_name", "")
                    .ifBlank { obj.optString("servant_name", DEFAULT_DEVICE_NAME) }
                    .trim()
                    .ifBlank { DEFAULT_DEVICE_NAME }
                val senderHash = obj.optInt("sender_hash", 0)
                val pinHash = obj.optString("pin_hash", "").trim()
                val pinTs = obj.optLong("pin_ts", 0L)

                AlertPacket(
                    eventId = eventId,
                    alertType = alertType,
                    hopCount = hop,
                    ttl = ttl,
                    triggerWord = trigger,
                    loudnessDb = loudnessDb,
                    deviceName = customName,
                    senderNodeHash = senderHash,
                    pinHash = pinHash,
                    pinTimestampSec = pinTs,
                )
            } catch (_: Exception) {
                null
            }
        }

        fun fromBleManufacturerData(
            primaryBytes: ByteArray,
            fullNameBytes: ByteArray? = null,
        ): AlertPacket? {
            if (primaryBytes.size < BLE_MFR_PAYLOAD_SIZE) return null
            val buffer = ByteBuffer.wrap(primaryBytes)
            val header = buffer.get().toInt() and 0xFF
            val frameKind = (header ushr 6) and 0x03
            if (frameKind != BLE_FRAME_KIND_ALERT) return null

            val isManualRing = ((header ushr 5) and 0x01) == 1
            val hop = (header ushr 2) and 0x07
            val compactEventLong = buffer.long
            val authTag = ByteArray(HouseholdSecurity.BLE_AUTH_TAG_SIZE).also { buffer.get(it) }
            val loudnessDb = (buffer.get().toInt() and 0xFF).coerceIn(20, 140)
            val inlineNameBytes = ByteArray(BLE_MFR_INLINE_NAME_BYTES).also { buffer.get(it) }

            val fullDecoded = fullNameBytes
                ?.let { runCatching { String(it, Charsets.UTF_8).trim('\u0000', ' ') }.getOrNull() }
                ?.takeIf { it.isNotBlank() }
            val inlineDecoded = runCatching {
                String(inlineNameBytes, Charsets.UTF_8).trim('\u0000', ' ')
            }.getOrNull()?.takeIf { it.isNotBlank() }

            val resolvedName = fullDecoded ?: inlineDecoded ?: DEFAULT_DEVICE_NAME
            val canonicalEventId = "ble-${java.lang.Long.toHexString(compactEventLong)}"

            return AlertPacket(
                eventId = canonicalEventId,
                alertType = if (isManualRing) AlertType.MANUAL_RING else AlertType.VOICE,
                hopCount = hop,
                ttl = MAX_HOPS,
                triggerWord = OfflineVoiceDetector.STRICT_TRIGGER_WORD,
                loudnessDb = loudnessDb,
                deviceName = resolvedName,
                bleAuthTag = authTag,
            )
        }
    }
}

data class NodeStatus(
    val mode: NodeMode = NodeMode.IDLE,
    val hostRole: HostRole = HostRole.MAIN_HOST,
    val transport: ConnectionTransport = ConnectionTransport.NONE,
    val triggerWord: String = OfflineVoiceDetector.STRICT_TRIGGER_WORD,
    val deviceName: String = AlertPacket.DEFAULT_DEVICE_NAME,
    val detailMessage: String = "",
    val lastAlertTimeMillis: Long? = null,
    val lastLoudnessDb: Int? = null,
    val relayedCount: Int = 0,
    val registeredHosts: List<RegisteredHost> = emptyList(),
    val connectedServants: List<ConnectedServant> = emptyList(),
    val alertLogs: List<AlertLogEntry> = emptyList(),
    val bleNeighborCount: Int = 0,
    val nearestNeighborSummary: String = "",
    val unauthorizedAttemptsCount: Int = 0,
    val pendingAuthPrompt: UnauthorizedAttempt? = null,
    val voskModelMissing: Boolean = false,
    val activeModelLabel: String = "",
    val isLowPowerMode: Boolean = false,
    val batteryPercent: Int = 100,
    val isCharging: Boolean = true,
    val isPowerSaveActive: Boolean = false,
)

object NodeStateStore {
    private const val MAX_ALERT_LOGS = 30
    private val _status = MutableStateFlow(NodeStatus())
    val status: StateFlow<NodeStatus> = _status.asStateFlow()

    fun update(transform: (NodeStatus) -> NodeStatus) {
        _status.update(transform)
    }

    fun appendAlertLog(entry: AlertLogEntry) {
        _status.update { current ->
            val updated = (listOf(entry) + current.alertLogs).take(MAX_ALERT_LOGS)
            current.copy(
                alertLogs = updated,
                lastAlertTimeMillis = entry.timestampMillis,
                lastLoudnessDb = entry.loudnessDb,
            )
        }
    }

    fun resetToIdle(
        triggerWord: String = _status.value.triggerWord,
        deviceName: String = _status.value.deviceName,
        hostRole: HostRole = _status.value.hostRole,
    ) {
        _status.value = NodeStatus(
            mode = NodeMode.IDLE,
            hostRole = hostRole,
            transport = ConnectionTransport.NONE,
            triggerWord = triggerWord,
            deviceName = deviceName,
        )
    }
}

object TriggerPreferences {
    private const val PREFS_NAME = "call_relay_prefs"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_TRIGGER_WORD = "trigger_word"
    private const val KEY_DEVICE_NAME = "device_name"
    private const val KEY_HOST_ROLE = "host_role"
    private const val KEY_LOCK_TO_APP = "lock_to_app"
    private const val KEY_LAST_MODE = "last_mode"
    private const val KEY_BATTERY_OPT_PROMPTED = "battery_opt_prompted"
    private const val KEY_PAIRED_HOSTS = "paired_hosts_json"

    fun getDeviceId(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_DEVICE_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val created = UUID.randomUUID().toString()
        prefs.edit().putString(KEY_DEVICE_ID, created).apply()
        return created
    }

    fun getPairedHosts(context: Context): List<RegisteredHost> {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_PAIRED_HOSTS, null)
            ?: return emptyList()
        return try {
            val array = org.json.JSONArray(raw)
            val list = mutableListOf<RegisteredHost>()
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                val name = obj.optString("device_name", "").trim()
                if (name.isEmpty()) continue
                val role = runCatching {
                    HostRole.valueOf(obj.optString("role", HostRole.SECONDARY_HOST.name))
                }.getOrDefault(HostRole.SECONDARY_HOST)
                val ip = obj.optString("ip", "").takeIf { it.isNotBlank() }
                list.add(RegisteredHost(name, role, ip, 0L))
            }
            list
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun addPairedHost(context: Context, host: RegisteredHost) {
        val existing = getPairedHosts(context)
            .filterNot { it.deviceName.equals(host.deviceName, ignoreCase = true) }
        val updated = existing + host
        val array = org.json.JSONArray()
        updated.forEach { item ->
            array.put(
                JSONObject().apply {
                    put("device_name", item.deviceName)
                    put("role", item.role.name)
                    put("ip", item.ipAddress.orEmpty())
                },
            )
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PAIRED_HOSTS, array.toString())
            .apply()
    }

    fun getTriggerWord(context: Context): String {
        val saved = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_TRIGGER_WORD, OfflineVoiceDetector.STRICT_TRIGGER_WORD)
            .orEmpty()
            .trim()
        return saved.ifBlank { OfflineVoiceDetector.STRICT_TRIGGER_WORD }
    }

    fun saveTriggerWord(context: Context, word: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_TRIGGER_WORD, word.trim())
            .apply()
    }

    fun getDeviceName(context: Context): String {
        val saved = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_DEVICE_NAME, null)
            ?.trim()
        if (!saved.isNullOrBlank()) return saved
        val modelFallback = Build.MODEL?.trim().orEmpty()
        return if (modelFallback.isNotBlank()) modelFallback.take(24) else AlertPacket.DEFAULT_DEVICE_NAME
    }

    fun saveDeviceName(context: Context, name: String) {
        val cleaned = name.trim().ifBlank { AlertPacket.DEFAULT_DEVICE_NAME }.take(32)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_DEVICE_NAME, cleaned)
            .apply()
    }

    fun getHostRole(context: Context): HostRole {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_HOST_ROLE, HostRole.MAIN_HOST.name)
        return runCatching { HostRole.valueOf(raw ?: HostRole.MAIN_HOST.name) }
            .getOrDefault(HostRole.MAIN_HOST)
    }

    fun saveHostRole(context: Context, role: HostRole) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_HOST_ROLE, role.name)
            .apply()
    }

    fun isLockToAppEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_LOCK_TO_APP, false)
    }

    fun setLockToAppEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_LOCK_TO_APP, enabled)
            .apply()
    }

    fun getLastMode(context: Context): NodeMode {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LAST_MODE, NodeMode.IDLE.name)
        return runCatching { NodeMode.valueOf(raw ?: NodeMode.IDLE.name) }
            .getOrDefault(NodeMode.IDLE)
    }

    fun saveLastMode(context: Context, mode: NodeMode) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_MODE, mode.name)
            .apply()
    }

    fun hasPromptedBatteryOptimization(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_BATTERY_OPT_PROMPTED, false)
    }

    fun markBatteryOptimizationPrompted(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_BATTERY_OPT_PROMPTED, true)
            .apply()
    }
}
