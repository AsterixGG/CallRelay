package com.example

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 100% offline on-device trigger detector powered by Vosk Android SDK.
 *
 * - Strictly constrains the Vosk recognizer grammar to `[ "ok", "okay", "[unk]" ]` so room chatter
 *   is ignored and an alert fires only when someone clearly says "Okay" / "Ok".
 * - Extracts `vosk-model-small-hi-0.22` (or fallback `vosk-model`) recursively from `context.assets`
 *   into internal storage `File(context.filesDir, "model")` on first launch, then boots `Model(path)`
 *   directly so voice detection initializes reliably without depending on external uuid markers.
 * - Shares a single 16 kHz PCM [AudioRecord] stream with [DecibelCalculator] for real-time 2-second
 *   peak dB SPL loudness measurement and 4s-on / 3s-off low-power duty cycling.
 */
class OfflineVoiceDetector(
    private val context: Context,
    private val onTriggerDetected: (eventId: String, matchedWord: String, peakLoudnessDb: Int) -> Unit,
    private val onStatusChanged: (message: String, modelMissing: Boolean, modelLabel: String) -> Unit,
) {

    private val modelLock = Any()
    private val decibelCalculator = DecibelCalculator()

    private var scope: CoroutineScope? = null
    private var captureJob: Job? = null
    private var model: Model? = null

    @Volatile
    private var lowPowerDutyCycleEnabled: Boolean = false

    @Volatile
    private var activeModelLabel: String = ""

    private val isActive = AtomicBoolean(false)
    private val lastTriggerElapsedMs = AtomicLong(0L)

    fun start(triggerWord: String = STRICT_TRIGGER_WORD, startInLowPowerDutyCycle: Boolean = false) {
        lowPowerDutyCycleEnabled = startInLowPowerDutyCycle

        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            onStatusChanged("Microphone permission required for SERVANT mode.", false, "")
            return
        }

        if (!isActive.compareAndSet(false, true)) {
            setDutyCycleMode(startInLowPowerDutyCycle)
            return
        }

        val activeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = activeScope
        runCatching { LibVosk.setLogLevel(LogLevel.WARNINGS) }

        activeScope.launch {
            // 1) Check optional high-RAM external storage override first
            val externalOverride = findExternalModelOverride()
            if (externalOverride != null) {
                activeModelLabel = externalOverride.name
                onStatusChanged("Loading external model (${externalOverride.name})...", false, activeModelLabel)
                try {
                    val loaded = Model(externalOverride.absolutePath)
                    if (!this@OfflineVoiceDetector.isActive.get()) {
                        loaded.close()
                        return@launch
                    }
                    synchronized(modelLock) { model = loaded }
                    launchAudioLoop()
                    return@launch
                } catch (e: Exception) {
                    Log.w(TAG, "External model load failed, falling back to bundled asset extraction", e)
                }
            }

            // 2) Ensure bundled `vosk-model-small-hi-0.22` is extracted into internal filesDir/model
            activeModelLabel = DEFAULT_MODEL_LABEL
            onStatusChanged("Preparing offline model ($DEFAULT_MODEL_LABEL)...", false, activeModelLabel)

            val extractedDir = ensureModelExtractedToInternalStorage(context.applicationContext)
            if (extractedDir == null || !isValidModelDirectory(extractedDir)) {
                this@OfflineVoiceDetector.isActive.set(false)
                Log.w(TAG, "Vosk model assets not found in assets/$ASSET_MODEL_DIR_PRIMARY or assets/$ASSET_MODEL_DIR_FALLBACK")
                onStatusChanged(
                    "Place $DEFAULT_MODEL_LABEL in assets/$ASSET_MODEL_DIR_PRIMARY (RING & BLE relay active).",
                    true,
                    "",
                )
                return@launch
            }

            if (!this@OfflineVoiceDetector.isActive.get()) return@launch

            try {
                onStatusChanged("Loading offline model from ${extractedDir.name}...", false, activeModelLabel)
                val loaded = Model(extractedDir.absolutePath)
                if (!this@OfflineVoiceDetector.isActive.get()) {
                    loaded.close()
                    return@launch
                }
                synchronized(modelLock) {
                    model = loaded
                }
                Log.i(TAG, "Vosk Model initialized successfully from ${extractedDir.absolutePath}")
                launchAudioLoop()
            } catch (e: Exception) {
                this@OfflineVoiceDetector.isActive.set(false)
                Log.e(TAG, "Failed to initialize Vosk Model from ${extractedDir.absolutePath}", e)
                onStatusChanged(
                    "Model init failed: ${e.message ?: "check bundled assets"}",
                    true,
                    "",
                )
            }
        }
    }

    /**
     * Checks whether the extracted Vosk model already exists inside `context.filesDir`
     * (`File(context.filesDir, "model")` or `File(context.filesDir, "vosk-model-small-hi-0.22")`).
     * If missing on first launch, recursively copies every file and folder from
     * `assets/vosk-model-small-hi-0.22` (or `assets/vosk-model`) into `File(context.filesDir, "model")`.
     */
    fun ensureModelExtractedToInternalStorage(appContext: Context): File? {
        val directNamedDir = File(appContext.filesDir, DEFAULT_MODEL_LABEL)
        if (isValidModelDirectory(directNamedDir)) {
            Log.i(TAG, "Found existing Vosk model in ${directNamedDir.absolutePath}")
            return directNamedDir
        }

        val targetModelDir = File(appContext.filesDir, INTERNAL_MODEL_DIR_NAME)
        val completionMarker = File(targetModelDir, EXTRACTION_MARKER_FILE)
        if (completionMarker.isFile && isValidModelDirectory(targetModelDir)) {
            Log.i(TAG, "Found extracted Vosk model in ${targetModelDir.absolutePath}")
            return targetModelDir
        }

        val assetRoot = resolveBundledAssetRoot(appContext) ?: return null

        Log.i(TAG, "First launch: recursively copying assets/$assetRoot -> ${targetModelDir.absolutePath}")
        return try {
            if (targetModelDir.exists()) {
                targetModelDir.deleteRecursively()
            }
            targetModelDir.mkdirs()

            copyAssetTreeRecursively(
                appContext = appContext,
                assetPath = assetRoot,
                destDir = targetModelDir,
            )

            if (isValidModelDirectory(targetModelDir)) {
                completionMarker.writeText(assetRoot)
                Log.i(TAG, "Finished extracting Vosk model into ${targetModelDir.absolutePath}")
                targetModelDir
            } else {
                Log.w(TAG, "Extracted directory ${targetModelDir.absolutePath} is missing required Vosk files")
                targetModelDir.deleteRecursively()
                null
            }
        } catch (e: Exception) {
            Log.e(TAG, "Recursive Vosk asset extraction failed", e)
            runCatching { targetModelDir.deleteRecursively() }
            null
        }
    }

    private fun resolveBundledAssetRoot(appContext: Context): String? {
        val candidates = listOf(ASSET_MODEL_DIR_PRIMARY, ASSET_MODEL_DIR_FALLBACK)
        for (candidate in candidates) {
            val entries = try {
                appContext.assets.list(candidate)?.toSet().orEmpty()
            } catch (_: IOException) {
                emptySet()
            }
            if (entries.contains("am") && entries.contains("conf") && entries.contains("graph")) {
                return candidate
            }
        }
        return null
    }

    @Throws(IOException::class)
    private fun copyAssetTreeRecursively(
        appContext: Context,
        assetPath: String,
        destDir: File,
    ) {
        val assetManager = appContext.assets
        val children = assetManager.list(assetPath)
        if (!children.isNullOrEmpty()) {
            if (!destDir.exists()) {
                destDir.mkdirs()
            }
            for (child in children) {
                if (child == "README.txt") continue
                val childAssetPath = "$assetPath/$child"
                val childDest = File(destDir, child)
                val grandChildren = assetManager.list(childAssetPath)
                if (!grandChildren.isNullOrEmpty()) {
                    copyAssetTreeRecursively(appContext, childAssetPath, childDest)
                } else {
                    copySingleAssetFile(appContext, childAssetPath, childDest)
                }
            }
        } else {
            copySingleAssetFile(appContext, assetPath, destDir)
        }
    }

    @Throws(IOException::class)
    private fun copySingleAssetFile(
        appContext: Context,
        assetFilePath: String,
        destFile: File,
    ) {
        destFile.parentFile?.let { parent ->
            if (!parent.exists()) parent.mkdirs()
        }
        appContext.assets.open(assetFilePath).use { input ->
            destFile.outputStream().use { output ->
                input.copyTo(output, bufferSize = COPY_BUFFER_BYTES)
            }
        }
    }

    fun setDutyCycleMode(enabled: Boolean) {
        val changed = lowPowerDutyCycleEnabled != enabled
        lowPowerDutyCycleEnabled = enabled
        if (!isActive.get()) return
        val hasModel = synchronized(modelLock) { model != null }
        if (hasModel && changed) {
            launchAudioLoop()
        }
    }

    fun stop() {
        isActive.set(false)
        captureJob?.cancel()
        captureJob = null
        decibelCalculator.clear()

        synchronized(modelLock) {
            try {
                model?.close()
            } catch (e: Exception) {
                Log.w(TAG, "Error closing Vosk Model", e)
            } finally {
                model = null
            }
        }

        scope?.cancel()
        scope = null
    }

    private fun launchAudioLoop() {
        captureJob?.cancel()
        val activeScope = scope ?: return

        if (lowPowerDutyCycleEnabled) {
            onStatusChanged("Low Power Listening (Battery <= 15%)", false, activeModelLabel)
        } else {
            onStatusChanged(
                "Listening offline ($activeModelLabel) for \"$STRICT_TRIGGER_WORD\"",
                false,
                activeModelLabel,
            )
        }

        captureJob = activeScope.launch {
            while (isActive && this@OfflineVoiceDetector.isActive.get()) {
                val dutyMode = lowPowerDutyCycleEnabled
                if (dutyMode) {
                    // Low-Power Duty Cycle: listen for 4 seconds, then release AudioRecord for 3 seconds
                    runAudioCaptureSession(maxDurationMs = DUTY_ON_MS)
                    if (isActive && this@OfflineVoiceDetector.isActive.get() && lowPowerDutyCycleEnabled) {
                        delay(DUTY_OFF_MS)
                    }
                } else {
                    // Normal Mode: continuous 24/7 listening until stopped or duty cycle changes
                    runAudioCaptureSession(maxDurationMs = null)
                    if (isActive && this@OfflineVoiceDetector.isActive.get()) {
                        delay(250L)
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun runAudioCaptureSession(maxDurationMs: Long?) {
        val loadedModel = synchronized(modelLock) { model } ?: return
        val minBufBytes = AudioRecord.getMinBufferSize(
            SAMPLE_RATE_INT,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBufBytes <= 0) {
            onStatusChanged("AudioRecord unsupported on this device.", false, activeModelLabel)
            return
        }

        val bufferBytes = maxOf(minBufBytes * 2, CHUNK_SAMPLES * 2 * 4)
        var audioRecord: AudioRecord? = null
        var recognizer: Recognizer? = null

        try {
            audioRecord = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE_INT,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferBytes,
            )
            if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
                audioRecord.release()
                audioRecord = AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    SAMPLE_RATE_INT,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferBytes,
                )
            }
            if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
                onStatusChanged("Unable to initialize microphone.", false, activeModelLabel)
                return
            }

            // Initialize Vosk strictly with the constrained "Okay" / "Ok" grammar
            recognizer = createStrictOkayRecognizer(loadedModel)

            val pcmChunk = ShortArray(CHUNK_SAMPLES)
            val startElapsed = SystemClock.elapsedRealtime()
            audioRecord.startRecording()

            while (isActive.get()) {
                if (maxDurationMs != null) {
                    if (!lowPowerDutyCycleEnabled) break
                    if (SystemClock.elapsedRealtime() - startElapsed >= maxDurationMs) break
                } else if (lowPowerDutyCycleEnabled) {
                    break
                }

                val samplesRead = audioRecord.read(pcmChunk, 0, pcmChunk.size)
                if (samplesRead <= 0) continue

                // 1) Update rolling 2-second peak dB SPL loudness via DecibelCalculator
                decibelCalculator.recordPcmChunk(pcmChunk, samplesRead)

                // 2) Feed exact same PCM frame to Vosk offline recognizer
                val isFinalized = recognizer.acceptWaveForm(pcmChunk, samplesRead)
                val json = if (isFinalized) recognizer.result else recognizer.partialResult
                val field = if (isFinalized) "text" else "partial"
                val transcript = extractField(json, field)
                if (transcript.isNotBlank()) {
                    evaluateTranscript(transcript)
                }
            }

            val finalTranscript = extractField(recognizer.finalResult, "text")
            if (finalTranscript.isNotBlank()) {
                evaluateTranscript(finalTranscript)
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "Microphone permission denied", e)
            onStatusChanged("Microphone permission denied.", false, activeModelLabel)
        } catch (e: Exception) {
            if (isActive.get()) {
                Log.w(TAG, "Audio capture session interrupted: ${e.message}")
            }
        } finally {
            try {
                audioRecord?.stop()
            } catch (_: Exception) {
            }
            try {
                audioRecord?.release()
            } catch (_: Exception) {
            }
            try {
                recognizer?.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun createStrictOkayRecognizer(loadedModel: Model): Recognizer {
        val targetGrammar = "[ \"ok\", \"okay\", \"[unk]\" ]"
        return try {
            Recognizer(loadedModel, SAMPLE_RATE_FLOAT, targetGrammar).apply {
                setMaxAlternatives(0)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Grammar-constrained recognizer init failed, falling back to full lexicon", e)
            Recognizer(loadedModel, SAMPLE_RATE_FLOAT).apply {
                setMaxAlternatives(0)
            }
        }
    }

    private fun evaluateTranscript(transcript: String) {
        if (!isActive.get() || transcript.isBlank()) return
        val normalized = transcript.trim().lowercase(Locale.ROOT)
        if (normalized == "[unk]") return

        val tokens = normalized.split(Regex("\\s+")).filter { it.isNotBlank() }
        val matched = tokens.any { token -> token in STRICT_MATCH_TOKENS }
        if (!matched) return

        val now = SystemClock.elapsedRealtime()
        val previous = lastTriggerElapsedMs.get()
        if (previous != 0L && now - previous < COOLDOWN_MS) {
            return
        }

        if (lastTriggerElapsedMs.compareAndSet(previous, now)) {
            val eventId = UUID.randomUUID().toString()
            val peakDb = decibelCalculator.getPeakDb()
            Log.i(
                TAG,
                "Strict trigger \"$STRICT_TRIGGER_WORD\" matched (transcript=\"$transcript\", peak=${peakDb}dB, event_id=$eventId)",
            )
            onTriggerDetected(eventId, STRICT_TRIGGER_WORD, peakDb)
        }
    }

    private fun findExternalModelOverride(): File? {
        val baseDir = context.getExternalFilesDir(null) ?: return null
        val candidates = listOf(
            File(baseDir, "vosk-model-hi-0.22"),
            File(baseDir, "vosk-model-en-in-0.5"),
            File(baseDir, "vosk-model"),
        )
        return candidates.firstOrNull { dir -> isValidModelDirectory(dir) }
    }

    private fun isValidModelDirectory(dir: File): Boolean {
        if (!dir.isDirectory) return false
        val hasAcoustic = File(dir, "am/final.mdl").isFile
        val hasConf = File(dir, "conf/mfcc.conf").isFile
        val hasGraph = File(dir, "graph/Gr.fst").isFile ||
            File(dir, "graph/HCLr.fst").isFile ||
            File(dir, "graph/HCLG.fst").isFile
        return hasAcoustic && hasConf && hasGraph
    }

    private fun extractField(json: String?, field: String): String {
        if (json.isNullOrBlank()) return ""
        return try {
            JSONObject(json).optString(field, "")
        } catch (_: Exception) {
            ""
        }
    }

    companion object {
        private const val TAG = "OfflineVoiceDetector"
        const val ASSET_MODEL_DIR_PRIMARY = "vosk-model-small-hi-0.22"
        const val ASSET_MODEL_DIR_FALLBACK = "vosk-model"
        private const val INTERNAL_MODEL_DIR_NAME = "model"
        private const val EXTRACTION_MARKER_FILE = ".extracted_ok"
        const val DEFAULT_MODEL_LABEL = "vosk-model-small-hi-0.22"
        const val STRICT_TRIGGER_WORD = "Okay"
        const val TARGET_GRAMMAR = "[ \"ok\", \"okay\", \"[unk]\" ]"

        private val STRICT_MATCH_TOKENS = setOf("ok", "okay", "\u0913\u0915\u0947")

        private const val COPY_BUFFER_BYTES = 16_384
        private const val SAMPLE_RATE_INT = 16000
        private const val SAMPLE_RATE_FLOAT = 16000.0f
        private const val CHUNK_SAMPLES = 1600 // 100 ms chunks at 16 kHz

        const val COOLDOWN_MS = 10_000L
        const val DUTY_ON_MS = 4_000L
        const val DUTY_OFF_MS = 3_000L
    }
}
