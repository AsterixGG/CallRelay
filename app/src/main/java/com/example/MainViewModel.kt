package com.example

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class MainUiState(
    val triggerInput: String = OfflineVoiceDetector.STRICT_TRIGGER_WORD,
    val savedTriggerWord: String = OfflineVoiceDetector.STRICT_TRIGGER_WORD,
    val deviceNameInput: String = AlertPacket.DEFAULT_DEVICE_NAME,
    val savedDeviceName: String = AlertPacket.DEFAULT_DEVICE_NAME,
    val householdPinInput: String = HouseholdSecurity.DEFAULT_HOUSEHOLD_PIN,
    val savedHouseholdPin: String = HouseholdSecurity.DEFAULT_HOUSEHOLD_PIN,
    val silentRejectUnauthorized: Boolean = false,
    val showPinSavedConfirmation: Boolean = false,
    val pinValidationError: String? = null,
    val hostRole: HostRole = HostRole.MAIN_HOST,
    val lockToApp: Boolean = false,
    val showSavedConfirmation: Boolean = false,
    val showDeviceSavedConfirmation: Boolean = false,
    val showRingSentFlash: Boolean = false,
    val feedbackMessage: String? = null,
    val showPairDialog: Boolean = false,
    val discoveredDevices: List<DiscoveredDevice> = emptyList(),
    val isScanningPeers: Boolean = false,
    val pairingProgress: PairingProgress = PairingProgress.Idle,
    val incomingPairRequest: IncomingPairRequest? = null,
    val nodeStatus: NodeStatus = NodeStatus(),
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val initialTrigger = TriggerPreferences.getTriggerWord(application)
    private val initialDeviceName = TriggerPreferences.getDeviceName(application)
    private val initialPin = HouseholdSecurity.getHouseholdPin(application)
    private val initialSilentReject = HouseholdSecurity.isSilentRejectEnabled(application)
    private val initialHostRole = TriggerPreferences.getHostRole(application)
    private val initialLockToApp = TriggerPreferences.isLockToAppEnabled(application)

    private val triggerInputFlow = MutableStateFlow(initialTrigger)
    private val savedTriggerFlow = MutableStateFlow(initialTrigger)
    private val deviceNameInputFlow = MutableStateFlow(initialDeviceName)
    private val savedDeviceNameFlow = MutableStateFlow(initialDeviceName)
    private val hostRoleFlow = MutableStateFlow(initialHostRole)

    private val pinInputFlow = MutableStateFlow(initialPin)
    private val savedPinFlow = MutableStateFlow(initialPin)
    private val silentRejectFlow = MutableStateFlow(initialSilentReject)
    private val pinSavedConfirmFlow = MutableStateFlow(false)
    private val pinErrorFlow = MutableStateFlow<String?>(null)

    private val lockToAppFlow = MutableStateFlow(initialLockToApp)
    private val savedConfirmFlow = MutableStateFlow(false)
    private val deviceSavedConfirmFlow = MutableStateFlow(false)
    private val ringSentFlashFlow = MutableStateFlow(false)
    private val feedbackFlow = MutableStateFlow<String?>(null)
    private val showPairDialogFlow = MutableStateFlow(false)

    init {
        HostPairingManager.ensureListening(application)
    }

    private val inputsFlow = combine(
        triggerInputFlow,
        savedTriggerFlow,
        deviceNameInputFlow,
        savedDeviceNameFlow,
        hostRoleFlow,
    ) { trigger, savedTrigger, deviceName, savedDeviceName, hostRole ->
        InputsSnapshot(trigger, savedTrigger, deviceName, savedDeviceName, hostRole)
    }

    private val securityFlow = combine(
        pinInputFlow,
        savedPinFlow,
        silentRejectFlow,
        pinSavedConfirmFlow,
        pinErrorFlow,
    ) { pinInput, savedPin, silentReject, pinSavedConfirm, pinError ->
        SecuritySnapshot(pinInput, savedPin, silentReject, pinSavedConfirm, pinError)
    }

    private val flagsFlow = combine(
        lockToAppFlow,
        savedConfirmFlow,
        deviceSavedConfirmFlow,
        ringSentFlashFlow,
        feedbackFlow,
    ) { lockToApp, savedConfirm, deviceSavedConfirm, ringFlash, feedback ->
        FlagsSnapshot(lockToApp, savedConfirm, deviceSavedConfirm, ringFlash, feedback)
    }

    private val pairingFlow = combine(
        showPairDialogFlow,
        HostPairingManager.discoveredDevices,
        HostPairingManager.isScanning,
        HostPairingManager.pairingProgress,
        HostPairingManager.incomingRequest,
    ) { showDialog, devices, scanning, progress, incoming ->
        PairingSnapshot(showDialog, devices, scanning, progress, incoming)
    }

    val uiState: StateFlow<MainUiState> = combine(
        inputsFlow,
        securityFlow,
        flagsFlow,
        pairingFlow,
        NodeStateStore.status,
    ) { inputs, security, flags, pairing, nodeStatus ->
        MainUiState(
            triggerInput = inputs.triggerInput,
            savedTriggerWord = inputs.savedTriggerWord,
            deviceNameInput = inputs.deviceNameInput,
            savedDeviceName = inputs.savedDeviceName,
            householdPinInput = security.pinInput,
            savedHouseholdPin = security.savedPin,
            silentRejectUnauthorized = security.silentReject,
            showPinSavedConfirmation = security.pinSavedConfirm,
            pinValidationError = security.pinError,
            hostRole = inputs.hostRole,
            lockToApp = flags.lockToApp,
            showSavedConfirmation = flags.showSavedConfirmation,
            showDeviceSavedConfirmation = flags.showDeviceSavedConfirmation,
            showRingSentFlash = flags.showRingSentFlash,
            feedbackMessage = flags.feedbackMessage,
            showPairDialog = pairing.showPairDialog,
            discoveredDevices = pairing.discoveredDevices,
            isScanningPeers = pairing.isScanning,
            pairingProgress = pairing.pairingProgress,
            incomingPairRequest = pairing.incomingRequest,
            nodeStatus = nodeStatus,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = MainUiState(
            triggerInput = initialTrigger,
            savedTriggerWord = initialTrigger,
            deviceNameInput = initialDeviceName,
            savedDeviceName = initialDeviceName,
            householdPinInput = initialPin,
            savedHouseholdPin = initialPin,
            silentRejectUnauthorized = initialSilentReject,
            hostRole = initialHostRole,
            lockToApp = initialLockToApp,
            nodeStatus = NodeStateStore.status.value,
        ),
    )

    fun onDeviceNameInputChanged(value: String) {
        deviceNameInputFlow.value = value
        deviceSavedConfirmFlow.value = false
    }

    fun onHouseholdPinInputChanged(value: String) {
        val digitsOnly = value.filter { it.isDigit() }.take(HouseholdSecurity.PIN_LENGTH)
        pinInputFlow.value = digitsOnly
        pinSavedConfirmFlow.value = false
        pinErrorFlow.value = null
    }

    fun saveHouseholdPin(): Boolean {
        val raw = pinInputFlow.value
        if (!HouseholdSecurity.isValidPinInput(raw)) {
            pinErrorFlow.value = getApplication<Application>().getString(R.string.error_invalid_pin)
            return false
        }
        val saved = HouseholdSecurity.saveHouseholdPin(getApplication(), raw)
        pinInputFlow.value = saved
        savedPinFlow.value = saved
        pinErrorFlow.value = null

        viewModelScope.launch {
            pinSavedConfirmFlow.value = true
            delay(1_800L)
            pinSavedConfirmFlow.value = false
        }
        return true
    }

    fun setSilentRejectUnauthorized(enabled: Boolean) {
        silentRejectFlow.value = enabled
        HouseholdSecurity.setSilentRejectEnabled(getApplication(), enabled)
        if (enabled) {
            NodeStateStore.update { it.copy(pendingAuthPrompt = null) }
        }
    }

    fun respondToUnauthorizedAttempt(attempt: UnauthorizedAttempt, approve: Boolean) {
        if (approve) {
            HouseholdSecurity.approveDevice(getApplication(), attempt.approvalKey())
            NodeStateStore.update {
                it.copy(
                    pendingAuthPrompt = null,
                    detailMessage = "Authorized ${attempt.deviceName} (${attempt.sourceAddress})",
                )
            }
        } else {
            NodeStateStore.update {
                it.copy(
                    pendingAuthPrompt = null,
                    detailMessage = "Rejected unauthorized device ${attempt.deviceName}",
                )
            }
        }
    }

    fun setLockToApp(enabled: Boolean) {
        lockToAppFlow.value = enabled
        TriggerPreferences.setLockToAppEnabled(getApplication(), enabled)
    }

    fun saveDeviceName(): String {
        val cleaned = deviceNameInputFlow.value.trim().ifBlank { AlertPacket.DEFAULT_DEVICE_NAME }
        TriggerPreferences.saveDeviceName(getApplication(), cleaned)
        deviceNameInputFlow.value = cleaned
        savedDeviceNameFlow.value = cleaned

        NodeStateStore.update { it.copy(deviceName = cleaned) }

        viewModelScope.launch {
            deviceSavedConfirmFlow.value = true
            delay(1_800L)
            deviceSavedConfirmFlow.value = false
        }
        return cleaned
    }

    fun openAddHostDialog() {
        showPairDialogFlow.value = true
        HostPairingManager.startDiscoveryScan()
    }

    fun rescanLocalDevices() {
        HostPairingManager.startDiscoveryScan()
    }

    fun closeAddHostDialog() {
        showPairDialogFlow.value = false
        HostPairingManager.stopDiscoveryScan()
        HostPairingManager.clearPairingProgress()
    }

    fun pairWithDevice(target: DiscoveredDevice) {
        val myName = saveDeviceName()
        val sharedTrigger = savedTriggerFlow.value
        HostPairingManager.sendPairingHandshake(
            target = target,
            primaryHostName = myName,
            sharedTriggerWord = sharedTrigger,
            onPairedSuccess = { pairedHost ->
                NodeStateStore.update { status ->
                    val existing = status.registeredHosts.filterNot {
                        it.deviceName.equals(pairedHost.deviceName, ignoreCase = true)
                    }
                    status.copy(
                        registeredHosts = existing + pairedHost,
                        detailMessage = "Paired ${pairedHost.deviceName} as Secondary Host",
                    )
                }
            },
        )
    }

    fun respondToIncomingPair(accepted: Boolean) {
        val incoming = HostPairingManager.incomingRequest.value
        if (accepted && incoming != null) {
            if (incoming.sharedTriggerWord.isNotBlank()) {
                triggerInputFlow.value = incoming.sharedTriggerWord
                savedTriggerFlow.value = incoming.sharedTriggerWord
            }
            hostRoleFlow.value = HostRole.SECONDARY_HOST
        }
        HostPairingManager.respondToIncomingPairRequest(accepted)
    }

    fun pulseRingSentFeedback() {
        viewModelScope.launch {
            ringSentFlashFlow.value = true
            delay(1_500L)
            ringSentFlashFlow.value = false
        }
    }

    fun showFeedback(message: String?) {
        feedbackFlow.value = message
    }

    private data class InputsSnapshot(
        val triggerInput: String,
        val savedTriggerWord: String,
        val deviceNameInput: String,
        val savedDeviceName: String,
        val hostRole: HostRole,
    )

    private data class SecuritySnapshot(
        val pinInput: String,
        val savedPin: String,
        val silentReject: Boolean,
        val pinSavedConfirm: Boolean,
        val pinError: String?,
    )

    private data class FlagsSnapshot(
        val lockToApp: Boolean,
        val showSavedConfirmation: Boolean,
        val showDeviceSavedConfirmation: Boolean,
        val showRingSentFlash: Boolean,
        val feedbackMessage: String?,
    )

    private data class PairingSnapshot(
        val showPairDialog: Boolean,
        val discoveredDevices: List<DiscoveredDevice>,
        val isScanning: Boolean,
        val pairingProgress: PairingProgress,
        val incomingRequest: IncomingPairRequest?,
    )
}
