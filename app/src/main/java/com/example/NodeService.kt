package com.example

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.util.UUID

/**
 * Persistent Foreground Service keeping SERVANT microphone listening, Manual [ RING ] dispatch,
 * local Wi-Fi Multi-Host UDP sockets, and multi-hop Bluetooth relay alive with screen off AND
 * during Android Battery Saver.
 */
class NodeService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var voiceDetector: OfflineVoiceDetector? = null
    private var relayManager: NetworkRelayManager? = null
    private var hostAlertHelper: HostAlertHelper? = null

    private var activeMode: NodeMode = NodeMode.IDLE
    private var activeHostRole: HostRole = HostRole.MAIN_HOST
    private var isLowPowerDutyCycle: Boolean = false
    private var batteryPercent: Int = 100
    private var isCharging: Boolean = true
    private var receiversRegistered: Boolean = false
    private var currentDeviceName: String = AlertPacket.DEFAULT_DEVICE_NAME
    private var currentTriggerWord: String = ""
    private var lastManualRingElapsedMs: Long = 0L

    private val systemPowerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_BATTERY_CHANGED -> handleBatteryUpdate(intent)
                PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> handlePowerSaveModeChanged()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureServiceNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_HOST -> {
                val deviceName = intent.getStringExtra(EXTRA_DEVICE_NAME)
                    ?.takeIf { it.isNotBlank() }
                    ?: TriggerPreferences.getDeviceName(this)
                val roleName = intent.getStringExtra(EXTRA_HOST_ROLE)
                val hostRole = runCatching { HostRole.valueOf(roleName ?: "") }
                    .getOrDefault(TriggerPreferences.getHostRole(this))
                startInMode(
                    mode = NodeMode.HOSTING,
                    triggerWord = TriggerPreferences.getTriggerWord(this),
                    deviceName = deviceName,
                    hostRole = hostRole,
                )
            }
            ACTION_START_SERVANT -> {
                val trigger = intent.getStringExtra(EXTRA_TRIGGER_WORD)
                    ?.takeIf { it.isNotBlank() }
                    ?: TriggerPreferences.getTriggerWord(this)
                val deviceName = intent.getStringExtra(EXTRA_DEVICE_NAME)
                    ?.takeIf { it.isNotBlank() }
                    ?: TriggerPreferences.getDeviceName(this)
                startInMode(
                    mode = NodeMode.SERVANT,
                    triggerWord = trigger,
                    deviceName = deviceName,
                )
            }
            ACTION_UPDATE_TRIGGER -> {
                val updatedTrigger = intent.getStringExtra(EXTRA_TRIGGER_WORD)
                    ?.trim()
                    .orEmpty()
                    .ifBlank { OfflineVoiceDetector.STRICT_TRIGGER_WORD }
                if (activeMode == NodeMode.SERVANT) {
                    currentTriggerWord = updatedTrigger
                    relayManager?.updateServantMetadata(triggerWord = updatedTrigger)
                    NodeStateStore.update { it.copy(triggerWord = updatedTrigger) }
                }
            }
            ACTION_MANUAL_RING -> {
                val deviceName = intent.getStringExtra(EXTRA_DEVICE_NAME)
                    ?.takeIf { it.isNotBlank() }
                    ?: currentDeviceName.ifBlank { TriggerPreferences.getDeviceName(this) }
                handleManualRingRequest(deviceName)
            }
            ACTION_STOP -> {
                stopAllAndFinish()
                return START_NOT_STICKY
            }
            null -> {
                val restoredMode = TriggerPreferences.getLastMode(this)
                if (restoredMode == NodeMode.IDLE) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                startInMode(
                    mode = restoredMode,
                    triggerWord = TriggerPreferences.getTriggerWord(this),
                    deviceName = TriggerPreferences.getDeviceName(this),
                    hostRole = TriggerPreferences.getHostRole(this),
                )
            }
        }
        return START_STICKY
    }

    private fun startInMode(
        mode: NodeMode,
        triggerWord: String = TriggerPreferences.getTriggerWord(this),
        deviceName: String = TriggerPreferences.getDeviceName(this),
        hostRole: HostRole = TriggerPreferences.getHostRole(this),
    ) {
        teardownEngines()
        activeMode = mode
        activeHostRole = hostRole
        currentDeviceName = deviceName.trim().ifBlank { AlertPacket.DEFAULT_DEVICE_NAME }
        currentTriggerWord = triggerWord.trim()
        TriggerPreferences.saveLastMode(this, mode)

        val stickyBattery = registerPowerReceivers()
        if (stickyBattery != null) {
            parseBatteryExtras(stickyBattery)
        }
        isLowPowerDutyCycle = computeLowPowerState(mode, batteryPercent, isCharging)
        val powerSaveActive = isSystemPowerSaveMode()

        acquireWakeLock(forceRefresh = true)

        val notification = buildForegroundNotification(mode, isLowPowerDutyCycle, currentDeviceName, hostRole)
        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            when (mode) {
                NodeMode.HOSTING -> ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                NodeMode.SERVANT -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                    } else {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                    }
                }
                NodeMode.IDLE -> 0
            }
        } else {
            0
        }

        try {
            ServiceCompat.startForeground(this, SERVICE_NOTIFICATION_ID, notification, serviceType)
        } catch (e: SecurityException) {
            Log.e(TAG, "Foreground service type permission missing; falling back", e)
            val fallbackType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            } else {
                0
            }
            ServiceCompat.startForeground(this, SERVICE_NOTIFICATION_ID, notification, fallbackType)
        }

        NodeStateStore.update {
            it.copy(
                mode = mode,
                hostRole = hostRole,
                triggerWord = currentTriggerWord,
                deviceName = currentDeviceName,
                isLowPowerMode = isLowPowerDutyCycle,
                batteryPercent = batteryPercent,
                isCharging = isCharging,
                isPowerSaveActive = powerSaveActive,
                detailMessage = defaultDetailMessage(mode, isLowPowerDutyCycle, hostRole),
                voskModelMissing = false,
            )
        }

        val alertHelper = if (mode == NodeMode.HOSTING) HostAlertHelper(this) else null
        hostAlertHelper = alertHelper

        val relay = NetworkRelayManager(
            context = this,
            onTransportChanged = { transport ->
                NodeStateStore.update { it.copy(transport = transport) }
            },
            onAlertForHost = { packet, via ->
                alertHelper?.triggerAlert(packet, via)
                val resolvedName = packet.triggerWord.ifBlank {
                    TriggerPreferences.getTriggerWord(this).ifBlank { "your name" }
                }
                val comparison = if (packet.alertType == AlertType.MANUAL_RING) {
                    "Manual Ring panic alert"
                } else {
                    DecibelCalculator.formatLoudnessBody(packet.loudnessDb)
                }
                NodeStateStore.appendAlertLog(
                    AlertLogEntry(
                        eventId = packet.eventId,
                        alertType = packet.alertType,
                        deviceName = packet.deviceName,
                        triggerWord = resolvedName,
                        loudnessDb = packet.loudnessDb,
                        comparisonText = comparison,
                        transport = via,
                        hopCount = packet.hopCount,
                        timestampMillis = System.currentTimeMillis(),
                    ),
                )
                val summary = if (packet.alertType == AlertType.MANUAL_RING) {
                    "\uD83D\uDD14 Manual Ring from ${packet.deviceName}!"
                } else {
                    "Somebody called $resolvedName! (${packet.deviceName}, ${packet.loudnessDb} dB)"
                }
                NodeStateStore.update { it.copy(detailMessage = summary) }
            },
            onPacketRelayed = { packet, via, nextHopLabel ->
                NodeStateStore.update {
                    val hopTarget = if (!nextHopLabel.isNullOrBlank()) " -> $nextHopLabel" else ""
                    it.copy(
                        relayedCount = it.relayedCount + 1,
                        detailMessage = "Relayed ${packet.deviceName} (hop #${packet.hopCount})$hopTarget via ${
                            if (via == ConnectionTransport.WIFI) "Wi-Fi" else "BLE Mesh"
                        }",
                    )
                }
            },
            onRegisteredHostsChanged = { hosts ->
                NodeStateStore.update { it.copy(registeredHosts = hosts) }
            },
            onConnectedServantsChanged = { servants ->
                NodeStateStore.update { it.copy(connectedServants = servants) }
            },
            onBleNeighborsChanged = { activeCount, nearestSummary ->
                NodeStateStore.update {
                    it.copy(
                        bleNeighborCount = activeCount,
                        nearestNeighborSummary = nearestSummary,
                    )
                }
            },
            onUnauthorizedAttempt = { attempt ->
                val silentReject = HouseholdSecurity.isSilentRejectEnabled(this)
                Log.w(
                    TAG,
                    "Unauthorized attempt logged from ${attempt.deviceName} (${attempt.sourceAddress}); silentReject=$silentReject",
                )
                NodeStateStore.update { current ->
                    current.copy(
                        unauthorizedAttemptsCount = current.unauthorizedAttemptsCount + 1,
                        pendingAuthPrompt = if (silentReject) {
                            current.pendingAuthPrompt
                        } else {
                            attempt
                        },
                        detailMessage = "Blocked unauthorized device: ${attempt.deviceName} (${attempt.sourceAddress})",
                    )
                }
            },
        )
        relayManager = relay
        relay.start(
            nodeMode = mode,
            deviceName = currentDeviceName,
            triggerWord = currentTriggerWord,
            hostRole = hostRole,
            initialLowPower = isLowPowerDutyCycle,
            batteryPercent = batteryPercent,
        )

        if (mode == NodeMode.SERVANT) {
            val detector = OfflineVoiceDetector(
                context = this,
                onTriggerDetected = { eventId, matchedWord, peakDb ->
                    relay.broadcastLocalAlert(
                        eventId = eventId,
                        alertType = AlertType.VOICE,
                        triggerWord = matchedWord,
                        loudnessDb = peakDb,
                        deviceName = currentDeviceName,
                    )
                    NodeStateStore.update {
                        it.copy(
                            lastAlertTimeMillis = System.currentTimeMillis(),
                            lastLoudnessDb = peakDb,
                            detailMessage = "$currentDeviceName heard \"$matchedWord\" — ${DecibelCalculator.formatLoudnessBody(peakDb)}",
                        )
                    }
                },
                onStatusChanged = { message, modelMissing, modelLabel ->
                    NodeStateStore.update {
                        it.copy(
                            activeModelLabel = modelLabel,
                            detailMessage = if (isLowPowerDutyCycle && !modelMissing) {
                                getString(R.string.notif_servant_low_power_title)
                            } else {
                                message
                            },
                            voskModelMissing = modelMissing,
                        )
                    }
                },
            )
            voiceDetector = detector
            detector.start(currentTriggerWord, startInLowPowerDutyCycle = isLowPowerDutyCycle)
        }
    }

    private fun handleManualRingRequest(deviceName: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastManualRingElapsedMs < MANUAL_RING_DEBOUNCE_MS) return
        lastManualRingElapsedMs = now

        currentDeviceName = deviceName.trim().ifBlank { AlertPacket.DEFAULT_DEVICE_NAME }
        val relay = relayManager ?: return
        val eventId = UUID.randomUUID().toString()
        val trigger = currentTriggerWord.ifBlank { TriggerPreferences.getTriggerWord(this) }

        relay.broadcastLocalAlert(
            eventId = eventId,
            alertType = AlertType.MANUAL_RING,
            triggerWord = trigger,
            loudnessDb = 95,
            deviceName = currentDeviceName,
        )
        NodeStateStore.update {
            it.copy(
                lastAlertTimeMillis = System.currentTimeMillis(),
                detailMessage = "\uD83D\uDD14 Manual Ring sent from $currentDeviceName to all Hosts!",
            )
        }
    }

    private fun handleBatteryUpdate(intent: Intent) {
        parseBatteryExtras(intent)
        val shouldUseLowPower = computeLowPowerState(activeMode, batteryPercent, isCharging)
        val changed = shouldUseLowPower != isLowPowerDutyCycle
        isLowPowerDutyCycle = shouldUseLowPower

        relayManager?.updateServantMetadata(batteryPercent = batteryPercent)

        NodeStateStore.update { current ->
            current.copy(
                batteryPercent = batteryPercent,
                isCharging = isCharging,
                isLowPowerMode = shouldUseLowPower,
                detailMessage = if (changed && !current.voskModelMissing) {
                    defaultDetailMessage(activeMode, shouldUseLowPower, activeHostRole)
                } else {
                    current.detailMessage
                },
            )
        }

        if (changed && activeMode == NodeMode.SERVANT) {
            Log.i(
                TAG,
                "SERVANT power-cut duty cycle changed: lowPower=$shouldUseLowPower (battery=$batteryPercent%, charging=$isCharging)",
            )
            voiceDetector?.setDutyCycleMode(shouldUseLowPower)
            relayManager?.setLowPowerMode(shouldUseLowPower)
            updateForegroundNotification()
        }
    }

    private fun handlePowerSaveModeChanged() {
        val powerSaveActive = isSystemPowerSaveMode()
        Log.i(TAG, "System Battery Saver changed: active=$powerSaveActive — verifying wake lock and sockets")

        acquireWakeLock(forceRefresh = true)
        relayManager?.ensureSocketsAlive()

        NodeStateStore.update { it.copy(isPowerSaveActive = powerSaveActive) }
    }

    private fun parseBatteryExtras(intent: Intent) {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        if (level >= 0 && scale > 0) {
            batteryPercent = ((level * 100) / scale).coerceIn(0, 100)
        }
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        isCharging = plugged != 0
    }

    private fun computeLowPowerState(mode: NodeMode, pct: Int, charging: Boolean): Boolean {
        return mode == NodeMode.SERVANT && !charging && pct <= LOW_POWER_BATTERY_THRESHOLD
    }

    private fun isSystemPowerSaveMode(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return pm.isPowerSaveMode
    }

    private fun defaultDetailMessage(mode: NodeMode, lowPower: Boolean, hostRole: HostRole): String {
        return when {
            mode == NodeMode.HOSTING -> {
                val roleLabel = if (hostRole == HostRole.MAIN_HOST) "Main Host" else "Secondary Host"
                "$roleLabel ($currentDeviceName) — ${getString(R.string.notif_host_text)}"
            }
            mode == NodeMode.SERVANT && lowPower -> getString(R.string.notif_servant_low_power_title)
            mode == NodeMode.SERVANT -> "$currentDeviceName — ${getString(R.string.notif_servant_text)}"
            else -> ""
        }
    }

    private fun registerPowerReceivers(): Intent? {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        }
        if (receiversRegistered) {
            return registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }
        receiversRegistered = true
        return ContextCompat.registerReceiver(
            this,
            systemPowerReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    private fun unregisterPowerReceivers() {
        if (!receiversRegistered) return
        receiversRegistered = false
        try {
            unregisterReceiver(systemPowerReceiver)
        } catch (_: Exception) {
        }
    }

    private fun stopAllAndFinish() {
        TriggerPreferences.saveLastMode(this, NodeMode.IDLE)
        unregisterPowerReceivers()
        teardownEngines()
        releaseWakeLock()
        activeMode = NodeMode.IDLE
        isLowPowerDutyCycle = false
        NodeStateStore.resetToIdle(
            triggerWord = TriggerPreferences.getTriggerWord(this),
            deviceName = TriggerPreferences.getDeviceName(this),
            hostRole = TriggerPreferences.getHostRole(this),
        )
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun teardownEngines() {
        voiceDetector?.stop()
        voiceDetector = null

        relayManager?.stop()
        relayManager = null

        hostAlertHelper?.release()
        hostAlertHelper = null
    }

    private fun acquireWakeLock(forceRefresh: Boolean = false) {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        if (forceRefresh) {
            releaseWakeLock()
        }
        if (wakeLock?.isHeld == true) return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {
        } finally {
            wakeLock = null
        }
    }

    private fun updateForegroundNotification() {
        if (activeMode == NodeMode.IDLE) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        manager.notify(
            SERVICE_NOTIFICATION_ID,
            buildForegroundNotification(activeMode, isLowPowerDutyCycle, currentDeviceName, activeHostRole),
        )
    }

    private fun buildForegroundNotification(
        mode: NodeMode,
        lowPower: Boolean,
        deviceLabel: String,
        hostRole: HostRole,
    ): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val immutableFlag =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            100,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or immutableFlag,
        )

        val stopIntent = Intent(this, NodeService::class.java).apply { action = ACTION_STOP }
        val stopPendingIntent = PendingIntent.getService(
            this,
            101,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or immutableFlag,
        )

        val roleTag = if (hostRole == HostRole.MAIN_HOST) "Main Host" else "Secondary Host"
        val title = when {
            mode == NodeMode.HOSTING -> "$roleTag active ($deviceLabel)"
            lowPower -> getString(R.string.notif_servant_low_power_title)
            else -> "$deviceLabel — ${getString(R.string.notif_servant_title)}"
        }
        val text = when {
            mode == NodeMode.HOSTING -> getString(R.string.notif_host_text)
            lowPower -> "$deviceLabel • ${getString(R.string.notif_servant_low_power_text)}"
            else -> getString(R.string.notif_servant_text)
        }

        return NotificationCompat.Builder(this, SERVICE_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_callrelay_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(contentPendingIntent)
            .addAction(
                android.R.drawable.ic_media_pause,
                getString(R.string.action_stop),
                stopPendingIntent,
            )
            .build()
    }

    private fun ensureServiceNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
            val channel = NotificationChannel(
                SERVICE_CHANNEL_ID,
                getString(R.string.notif_channel_service_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.notif_channel_service_desc)
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        unregisterPowerReceivers()
        teardownEngines()
        releaseWakeLock()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "NodeService"
        private const val WAKE_LOCK_TAG = "CallRelay::NodeWakeLock"
        private const val SERVICE_CHANNEL_ID = "call_relay_service"
        private const val SERVICE_NOTIFICATION_ID = 2001
        const val LOW_POWER_BATTERY_THRESHOLD = 15
        private const val MANUAL_RING_DEBOUNCE_MS = 1_500L

        const val ACTION_START_HOST = "com.example.action.START_HOST"
        const val ACTION_START_SERVANT = "com.example.action.START_SERVANT"
        const val ACTION_UPDATE_TRIGGER = "com.example.action.UPDATE_TRIGGER"
        const val ACTION_MANUAL_RING = "com.example.action.MANUAL_RING"
        const val ACTION_STOP = "com.example.action.STOP"
        const val EXTRA_TRIGGER_WORD = "extra_trigger_word"
        const val EXTRA_DEVICE_NAME = "extra_device_name"
        const val EXTRA_HOST_ROLE = "extra_host_role"

        fun startHost(context: Context, deviceName: String, hostRole: HostRole) {
            val intent = Intent(context, NodeService::class.java).apply {
                action = ACTION_START_HOST
                putExtra(EXTRA_DEVICE_NAME, deviceName)
                putExtra(EXTRA_HOST_ROLE, hostRole.name)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun startServant(context: Context, triggerWord: String, deviceName: String) {
            val intent = Intent(context, NodeService::class.java).apply {
                action = ACTION_START_SERVANT
                putExtra(EXTRA_TRIGGER_WORD, triggerWord)
                putExtra(EXTRA_DEVICE_NAME, deviceName)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun updateTriggerWord(context: Context, triggerWord: String) {
            val intent = Intent(context, NodeService::class.java).apply {
                action = ACTION_UPDATE_TRIGGER
                putExtra(EXTRA_TRIGGER_WORD, triggerWord)
            }
            context.startService(intent)
        }

        fun triggerManualRing(context: Context, deviceName: String) {
            val intent = Intent(context, NodeService::class.java).apply {
                action = ACTION_MANUAL_RING
                putExtra(EXTRA_DEVICE_NAME, deviceName)
            }
            context.startService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, NodeService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }
}
