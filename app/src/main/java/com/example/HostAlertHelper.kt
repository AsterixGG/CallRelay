package com.example

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.sin

/**
 * Handles HOST-side headphone alerts (on Main Host AND all Secondary Hosts) when an alert arrives:
 * 1) Temporarily ducks/pauses active music or video via AudioManager.requestAudioFocus.
 * 2) Plays a distinct synthesized chime directly into wired or Bluetooth headphones:
 *    - Voice Call Alert: crisp ascending chime
 *    - Manual [ RING ] Alert: urgent doorbell-style triple chime
 * 3) Fires a rich, multi-line high-priority heads-up notification:
 *    - Voice Alert : "Somebody called [Name]! (via [Custom Device Name])" + "[X] dB — As loud as [Comparison]"
 *    - Manual Ring : "🔔 Manual Ring from [Custom Device Name]!"
 */
class HostAlertHelper(private val context: Context) {

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var activeFocusRequest: AudioFocusRequest? = null
    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { }

    init {
        ensureAlertNotificationChannel()
    }

    fun triggerAlert(packet: AlertPacket, via: ConnectionTransport) {
        postHeadsUpNotification(packet, via)
        scope.launch {
            playHeadphoneAlertChime(isManualRing = packet.alertType == AlertType.MANUAL_RING)
        }
    }

    fun release() {
        abandonAudioFocus()
        scope.cancel()
    }

    private suspend fun playHeadphoneAlertChime(isManualRing: Boolean) {
        val granted = requestTransientDuckFocus()
        Log.i(
            TAG,
            "Audio focus granted=$granted, manualRing=$isManualRing, headphonesConnected=${isHeadphoneConnected()}",
        )

        val pcmData = if (isManualRing) generateManualRingChimePcm() else generateVoiceAlertChimePcm()
        var track: AudioTrack? = null
        try {
            val minBufferSize = AudioTrack.getMinBufferSize(
                SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            val bufferBytes = maxOf(pcmData.size * 2, minBufferSize)
            track = buildAudioTrack(bufferBytes)
            track.write(pcmData, 0, pcmData.size)
            track.play()

            val durationMs = (pcmData.size * 1000L) / SAMPLE_RATE_HZ
            delay(durationMs + 250L)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to play headphone alert chime", e)
        } finally {
            try {
                track?.stop()
                track?.release()
            } catch (_: Exception) {
            }
            abandonAudioFocus()
        }
    }

    private fun buildAudioTrack(bufferBytes: Int): AudioTrack {
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE_HZ)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(format)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(bufferBytes)
                .build()
        } else {
            AudioTrack(
                attributes,
                format,
                bufferBytes,
                AudioTrack.MODE_STATIC,
                AudioManager.AUDIO_SESSION_ID_GENERATE,
            )
        }
    }

    private fun generateVoiceAlertChimePcm(): ShortArray {
        val tones = listOf(
            880.0 to 130,
            1174.66 to 140,
            1318.51 to 240,
            0.0 to 160,
            880.0 to 130,
            1174.66 to 140,
            1318.51 to 280,
        )
        return synthesizeTones(tones, amplitude = 0.75)
    }

    /**
     * Distinct doorbell-style high-urgency chime for manual [ RING ] panic button alerts.
     */
    private fun generateManualRingChimePcm(): ShortArray {
        val tones = listOf(
            1567.98 to 160, // G6
            1046.50 to 240, // C6
            0.0 to 110,
            1567.98 to 160,
            1046.50 to 240,
            0.0 to 110,
            1567.98 to 180,
            1046.50 to 320,
        )
        return synthesizeTones(tones, amplitude = 0.85)
    }

    private fun synthesizeTones(tones: List<Pair<Double, Int>>, amplitude: Double): ShortArray {
        val totalSamples = tones.sumOf { (_, ms) -> (SAMPLE_RATE_HZ * ms) / 1000 }
        val pcm = ShortArray(totalSamples)
        var offset = 0

        for ((freqHz, durationMs) in tones) {
            val count = (SAMPLE_RATE_HZ * durationMs) / 1000
            val fadeSamples = minOf((SAMPLE_RATE_HZ * 15) / 1000, count / 4)
            for (i in 0 until count) {
                if (freqHz <= 0.0) {
                    pcm[offset + i] = 0
                } else {
                    val envelope = when {
                        i < fadeSamples -> i.toDouble() / fadeSamples
                        i > count - fadeSamples -> (count - i).toDouble() / fadeSamples
                        else -> 1.0
                    }
                    val phase = 2.0 * PI * freqHz * i / SAMPLE_RATE_HZ
                    val sample = (0.76 * sin(phase) + 0.24 * sin(2.0 * phase)) * envelope
                    pcm[offset + i] = (sample * Short.MAX_VALUE * amplitude).toInt().toShort()
                }
            }
            offset += count
        }
        return pcm
    }

    @Suppress("DEPRECATION")
    private fun requestTransientDuckFocus(): Boolean {
        val am = audioManager ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val attributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(attributes)
                .setWillPauseWhenDucked(false)
                .setOnAudioFocusChangeListener(focusChangeListener)
                .build()
            activeFocusRequest = request
            am.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } else {
            am.requestAudioFocus(
                focusChangeListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
            ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
    }

    @Suppress("DEPRECATION")
    private fun abandonAudioFocus() {
        val am = audioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            activeFocusRequest?.let { am.abandonAudioFocusRequest(it) }
            activeFocusRequest = null
        } else {
            am.abandonAudioFocus(focusChangeListener)
        }
    }

    @Suppress("DEPRECATION")
    fun isHeadphoneConnected(): Boolean {
        val am = audioManager ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { device ->
                device.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    device.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    device.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    device.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        device.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
            }
        } else {
            am.isWiredHeadsetOn || am.isBluetoothA2dpOn || am.isBluetoothScoOn
        }
    }

    private fun postHeadsUpNotification(packet: AlertPacket, via: ConnectionTransport) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
        }

        val sourceDevice = packet.deviceName.trim().ifBlank { AlertPacket.DEFAULT_DEVICE_NAME }
        val viaLabel = when (via) {
            ConnectionTransport.WIFI -> context.getString(R.string.connection_wifi)
            ConnectionTransport.BLUETOOTH_HOP -> context.getString(R.string.connection_bluetooth_hop)
            ConnectionTransport.NONE -> ""
        }

        val title: String
        val summaryLine: String
        val expandedBody: String

        if (packet.alertType == AlertType.MANUAL_RING) {
            title = "\uD83D\uDD14 Manual Ring from $sourceDevice!"
            summaryLine = "Someone tapped RING on $sourceDevice — check in now."
            expandedBody = buildString {
                append(summaryLine)
                if (viaLabel.isNotBlank()) {
                    append("\nDelivered over $viaLabel")
                    if (packet.hopCount > 0) {
                        append(" • ${packet.hopCount} hop${if (packet.hopCount > 1) "s" else ""}")
                    }
                }
            }
        } else {
            val resolvedName = packet.triggerWord.trim()
                .ifBlank { TriggerPreferences.getTriggerWord(context) }
                .ifBlank { "your name" }
            title = "Somebody called $resolvedName! (via $sourceDevice)"
            summaryLine = DecibelCalculator.formatLoudnessBody(packet.loudnessDb)
            expandedBody = buildString {
                append(summaryLine)
                if (viaLabel.isNotBlank()) {
                    append("\nDelivered over $viaLabel")
                    if (packet.hopCount > 0) {
                        append(" • ${packet.hopCount} hop${if (packet.hopCount > 1) "s" else ""}")
                    }
                }
            }
        }

        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        val pendingIntent = PendingIntent.getActivity(context, 1001, openIntent, flags)

        val notification = NotificationCompat.Builder(context, ALERT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_callrelay_notification)
            .setContentTitle(title)
            .setContentText(summaryLine)
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .setBigContentTitle(title)
                    .bigText(expandedBody),
            )
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setDefaults(NotificationCompat.DEFAULT_VIBRATE)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        NotificationManagerCompat.from(context).notify(ALERT_NOTIFICATION_ID, notification)
    }

    private fun ensureAlertNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
            val channel = NotificationChannel(
                ALERT_CHANNEL_ID,
                context.getString(R.string.notif_channel_alert_name),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = context.getString(R.string.notif_channel_alert_desc)
                enableVibration(true)
                setSound(null, null)
            }
            manager.createNotificationChannel(channel)
        }
    }

    companion object {
        private const val TAG = "HostAlertHelper"
        private const val SAMPLE_RATE_HZ = 44100
        private const val ALERT_CHANNEL_ID = "call_relay_alerts"
        private const val ALERT_NOTIFICATION_ID = 2002
    }
}
