package com.example

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BluetoothConnected
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.ui.theme.CallRelayTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            CallRelayTheme {
                CallRelayHomeScreen()
            }
        }
    }
}

@Composable
fun CallRelayHomeScreen(
    viewModel: MainViewModel = viewModel(),
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val focusManager = LocalFocusManager.current
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    var pendingStartMode by remember { mutableStateOf<NodeMode?>(null) }

    val isHostActive = uiState.nodeStatus.mode == NodeMode.HOSTING
    val isServantActive = uiState.nodeStatus.mode == NodeMode.SERVANT
    val lockdownActive = isServantActive && uiState.lockToApp

    LaunchedEffect(Unit) {
        HostPairingManager.ensureListening(context)
        promptIgnoreBatteryOptimizationsIfFirstLaunch(context)
    }

    LaunchedEffect(lockdownActive) {
        activity?.applyServantLockdownMode(lockdownActive)
    }

    BackHandler(enabled = lockdownActive) {
        // Intercept Back press while Servant Lockdown Mode ("Lock to App") is active
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        val requestedMode = pendingStartMode ?: return@rememberLauncherForActivityResult
        pendingStartMode = null
        val savedDevice = viewModel.saveDeviceName()

        when (requestedMode) {
            NodeMode.HOSTING -> {
                viewModel.showFeedback(null)
                TriggerPreferences.saveHostRole(context, HostRole.MAIN_HOST)
                NodeService.startHost(context, savedDevice, HostRole.MAIN_HOST)
            }
            NodeMode.SERVANT -> {
                val micGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
                    results[Manifest.permission.RECORD_AUDIO] == true ||
                    ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED
                if (!micGranted) {
                    viewModel.showFeedback(context.getString(R.string.error_mic_permission))
                    return@rememberLauncherForActivityResult
                }
                viewModel.showFeedback(null)
                NodeService.startServant(
                    context = context,
                    triggerWord = OfflineVoiceDetector.STRICT_TRIGGER_WORD,
                    deviceName = savedDevice,
                )
            }
            NodeMode.IDLE -> Unit
        }
    }

    fun launchWithPermissions(targetMode: NodeMode) {
        focusManager.clearFocus()
        val savedDevice = viewModel.saveDeviceName()

        val requiredPermissions = requiredPermissionsForMode(targetMode)
        val missing = requiredPermissions.filter { perm ->
            ContextCompat.checkSelfPermission(context, perm) != PackageManager.PERMISSION_GRANTED
        }

        if (missing.isEmpty()) {
            viewModel.showFeedback(null)
            if (targetMode == NodeMode.HOSTING) {
                TriggerPreferences.saveHostRole(context, HostRole.MAIN_HOST)
                NodeService.startHost(context, savedDevice, HostRole.MAIN_HOST)
            } else if (targetMode == NodeMode.SERVANT) {
                NodeService.startServant(
                    context = context,
                    triggerWord = OfflineVoiceDetector.STRICT_TRIGGER_WORD,
                    deviceName = savedDevice,
                )
            }
        } else {
            pendingStartMode = targetMode
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    if (uiState.showPairDialog) {
        HostDiscoveryDialog(
            discoveredDevices = uiState.discoveredDevices,
            isScanning = uiState.isScanningPeers,
            pairingProgress = uiState.pairingProgress,
            onRescan = viewModel::rescanLocalDevices,
            onPairSelected = viewModel::pairWithDevice,
            onDismiss = viewModel::closeAddHostDialog,
        )
    }

    uiState.incomingPairRequest?.let { request ->
        IncomingPairPromptDialog(
            request = request,
            onAccept = { viewModel.respondToIncomingPair(true) },
            onDecline = { viewModel.respondToIncomingPair(false) },
        )
    }

    // Host-side authorization prompt when an unrecognized device fails Household PIN verification
    uiState.nodeStatus.pendingAuthPrompt?.let { attempt ->
        UnauthorizedDeviceDialog(
            attempt = attempt,
            onAuthorize = { viewModel.respondToUnauthorizedAttempt(attempt, approve = true) },
            onReject = { viewModel.respondToUnauthorizedAttempt(attempt, approve = false) },
        )
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 600.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 24.dp),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(20.dp)) {
                    // Material 3 Clean Header Bar
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = stringResource(R.string.app_name),
                                style = MaterialTheme.typography.headlineLarge,
                                color = MaterialTheme.colorScheme.onBackground,
                            )
                            Text(
                                text = uiState.savedDeviceName,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        ActiveModePillBadge(status = uiState.nodeStatus)
                    }

                    // Device Name Material 3 SurfaceContainerHigh Card
                    DeviceNameCard(
                        value = uiState.deviceNameInput,
                        isSavedConfirmed = uiState.showDeviceSavedConfirmation,
                        onValueChange = viewModel::onDeviceNameInputChanged,
                        onSave = {
                            viewModel.saveDeviceName()
                            focusManager.clearFocus()
                        },
                    )

                    // Household Security PIN & Silent-Reject Privacy Card
                    HouseholdSecurityPinCard(
                        pinInput = uiState.householdPinInput,
                        isSavedConfirmed = uiState.showPinSavedConfirmation,
                        validationError = uiState.pinValidationError,
                        silentRejectEnabled = uiState.silentRejectUnauthorized,
                        onPinChanged = viewModel::onHouseholdPinInputChanged,
                        onSavePin = {
                            if (viewModel.saveHouseholdPin()) {
                                focusManager.clearFocus()
                            }
                        },
                        onSilentRejectChanged = viewModel::setSilentRejectUnauthorized,
                    )

                    when {
                        isHostActive -> {
                            HostDashboardPanel(
                                status = uiState.nodeStatus,
                                onAddAnotherHostClick = viewModel::openAddHostDialog,
                            )
                        }
                        isServantActive -> {
                            ServantActiveCenterPanel(
                                deviceName = uiState.savedDeviceName,
                                ringSentFlash = uiState.showRingSentFlash,
                                lockToApp = uiState.lockToApp,
                                onRingClick = {
                                    viewModel.pulseRingSentFeedback()
                                    NodeService.triggerManualRing(context, uiState.savedDeviceName)
                                },
                                onLockToAppChanged = viewModel::setLockToApp,
                            )
                        }
                        else -> {
                            StrictOkayTriggerInfoCard()

                            if (!uiState.feedbackMessage.isNullOrBlank()) {
                                Surface(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(16.dp),
                                    color = MaterialTheme.colorScheme.tertiaryContainer,
                                ) {
                                    Text(
                                        text = uiState.feedbackMessage.orEmpty(),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                                        modifier = Modifier.padding(16.dp),
                                    )
                                }
                            }

                            // Pill-Shaped Primary Role Action Surfaces (HOST & SERVANT)
                            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                                RolePillActionCard(
                                    title = stringResource(R.string.action_host),
                                    subtitle = stringResource(R.string.action_host_subtitle),
                                    icon = Icons.Filled.Headphones,
                                    iconDescription = stringResource(R.string.cd_host_icon),
                                    isPrimaryStyle = true,
                                    testTag = "host_mode_button",
                                    onClick = { launchWithPermissions(NodeMode.HOSTING) },
                                )

                                RolePillActionCard(
                                    title = stringResource(R.string.action_servant),
                                    subtitle = stringResource(R.string.action_servant_subtitle),
                                    icon = Icons.Filled.Mic,
                                    iconDescription = stringResource(R.string.cd_servant_icon),
                                    isPrimaryStyle = false,
                                    testTag = "servant_mode_button",
                                    onClick = { launchWithPermissions(NodeMode.SERVANT) },
                                )
                            }

                            LockToAppToggleCard(
                                checked = uiState.lockToApp,
                                onCheckedChange = viewModel::setLockToApp,
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(24.dp))

                // Bottom Telemetry Card & Pill-Shaped Stop Button
                StatusAndStopFooter(
                    status = uiState.nodeStatus,
                    onStopClick = {
                        viewModel.showFeedback(null)
                        activity?.applyServantLockdownMode(false)
                        NodeService.stop(context)
                    },
                )
            }
        }
    }
}

@Composable
private fun DeviceNameCard(
    value: String,
    isSavedConfirmed: Boolean,
    onValueChange: (String) -> Unit,
    onSave: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.device_name_label),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = value,
                    onValueChange = onValueChange,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("device_name_input"),
                    placeholder = {
                        Text(
                            text = stringResource(R.string.device_name_placeholder),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Words,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { onSave() }),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = MaterialTheme.colorScheme.primary,
                        unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
                        focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
                        unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
                        focusedTextColor = MaterialTheme.colorScheme.onSurface,
                        unfocusedTextColor = MaterialTheme.colorScheme.onSurface,
                        cursorColor = MaterialTheme.colorScheme.primary,
                    ),
                )

                FilledTonalButton(
                    onClick = onSave,
                    modifier = Modifier
                        .height(56.dp)
                        .testTag("save_device_name_button"),
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = if (isSavedConfirmed) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.primaryContainer
                        },
                        contentColor = if (isSavedConfirmed) {
                            MaterialTheme.colorScheme.onPrimary
                        } else {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        },
                    ),
                ) {
                    if (isSavedConfirmed) {
                        Icon(
                            imageVector = Icons.Filled.Check,
                            contentDescription = stringResource(R.string.cd_save_icon),
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = stringResource(R.string.action_saved),
                            style = MaterialTheme.typography.labelLarge,
                        )
                    } else {
                        Text(
                            text = stringResource(R.string.action_save),
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HouseholdSecurityPinCard(
    pinInput: String,
    isSavedConfirmed: Boolean,
    validationError: String?,
    silentRejectEnabled: Boolean,
    onPinChanged: (String) -> Unit,
    onSavePin: () -> Unit,
    onSilentRejectChanged: (Boolean) -> Unit,
) {
    var pinVisible by remember { mutableStateOf(false) }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Filled.Key,
                    contentDescription = stringResource(R.string.cd_pin_icon),
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp),
                )
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = stringResource(R.string.household_pin_label),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = stringResource(R.string.household_pin_subtitle),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = pinInput,
                    onValueChange = onPinChanged,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("household_pin_input"),
                    placeholder = {
                        Text(
                            text = stringResource(R.string.household_pin_placeholder),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    visualTransformation = if (pinVisible) {
                        VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    trailingIcon = {
                        IconButton(
                            onClick = { pinVisible = !pinVisible },
                            modifier = Modifier.testTag("toggle_pin_visibility_button"),
                        ) {
                            Icon(
                                imageVector = if (pinVisible) {
                                    Icons.Filled.VisibilityOff
                                } else {
                                    Icons.Filled.Visibility
                                },
                                contentDescription = stringResource(R.string.cd_toggle_pin_visibility),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.NumberPassword,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { onSavePin() }),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = MaterialTheme.colorScheme.primary,
                        unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
                        focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
                        unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
                        focusedTextColor = MaterialTheme.colorScheme.onSurface,
                        unfocusedTextColor = MaterialTheme.colorScheme.onSurface,
                        cursorColor = MaterialTheme.colorScheme.primary,
                    ),
                )

                FilledTonalButton(
                    onClick = onSavePin,
                    modifier = Modifier
                        .height(56.dp)
                        .testTag("save_household_pin_button"),
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = if (isSavedConfirmed) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.primaryContainer
                        },
                        contentColor = if (isSavedConfirmed) {
                            MaterialTheme.colorScheme.onPrimary
                        } else {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        },
                    ),
                ) {
                    if (isSavedConfirmed) {
                        Icon(
                            imageVector = Icons.Filled.Check,
                            contentDescription = stringResource(R.string.cd_save_icon),
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = stringResource(R.string.action_saved),
                            style = MaterialTheme.typography.labelLarge,
                        )
                    } else {
                        Text(
                            text = stringResource(R.string.action_save),
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            }

            if (!validationError.isNullOrBlank()) {
                Text(
                    text = validationError,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLowest,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.silent_reject_title),
                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = stringResource(R.string.silent_reject_subtitle),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Switch(
                        checked = silentRejectEnabled,
                        onCheckedChange = onSilentRejectChanged,
                        modifier = Modifier.testTag("silent_reject_switch"),
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                            checkedTrackColor = MaterialTheme.colorScheme.primary,
                            uncheckedThumbColor = MaterialTheme.colorScheme.outline,
                            uncheckedTrackColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                            uncheckedBorderColor = MaterialTheme.colorScheme.outlineVariant,
                        ),
                    )
                }
            }
        }
    }
}

@Composable
private fun StrictOkayTriggerInfoCard() {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.size(48.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Filled.GraphicEq,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(24.dp),
                    )
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = stringResource(R.string.trigger_strict_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = stringResource(R.string.trigger_strict_subtitle),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "GRAMMAR ${OfflineVoiceDetector.TARGET_GRAMMAR}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

@Composable
private fun ServantActiveCenterPanel(
    deviceName: String,
    ringSentFlash: Boolean,
    lockToApp: Boolean,
    onRingClick: () -> Unit,
    onLockToAppChanged: (Boolean) -> Unit,
) {
    val ringContainer by animateColorAsState(
        targetValue = if (ringSentFlash) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.primary
        },
        animationSpec = spring(),
        label = "ringPillContainer",
    )
    val ringContent by animateColorAsState(
        targetValue = if (ringSentFlash) {
            MaterialTheme.colorScheme.onPrimaryContainer
        } else {
            MaterialTheme.colorScheme.onPrimary
        },
        animationSpec = spring(),
        label = "ringPillContent",
    )

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Prominent Material 3 Pill-Shaped [ RING ] Panic Action Surface
        Surface(
            onClick = onRingClick,
            modifier = Modifier
                .fillMaxWidth()
                .height(148.dp)
                .testTag("manual_ring_button"),
            shape = CircleShape,
            color = ringContainer,
            contentColor = ringContent,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 28.dp, vertical = 20.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(
                    imageVector = Icons.Filled.NotificationsActive,
                    contentDescription = stringResource(R.string.cd_ring_icon),
                    modifier = Modifier.size(36.dp),
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = if (ringSentFlash) {
                        stringResource(R.string.action_ring_sent)
                    } else {
                        stringResource(R.string.action_ring)
                    },
                    style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold),
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.action_ring_subtitle, deviceName),
                    style = MaterialTheme.typography.bodyMedium,
                    color = ringContent.copy(alpha = 0.85f),
                )
            }
        }

        StrictOkayTriggerInfoCard()

        LockToAppToggleCard(
            checked = lockToApp,
            onCheckedChange = onLockToAppChanged,
        )
    }
}

@Composable
private fun RolePillActionCard(
    title: String,
    subtitle: String,
    icon: ImageVector,
    iconDescription: String,
    isPrimaryStyle: Boolean,
    testTag: String,
    onClick: () -> Unit,
) {
    val containerColor = if (isPrimaryStyle) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val contentColor = if (isPrimaryStyle) {
        MaterialTheme.colorScheme.onPrimary
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    val subtitleColor = if (isPrimaryStyle) {
        MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.82f)
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }

    Surface(
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .height(92.dp)
            .testTag(testTag),
        shape = CircleShape,
        color = containerColor,
        contentColor = contentColor,
        border = if (isPrimaryStyle) {
            null
        } else {
            BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        },
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 24.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Surface(
                shape = CircleShape,
                color = if (isPrimaryStyle) {
                    MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.16f)
                } else {
                    MaterialTheme.colorScheme.primaryContainer
                },
                modifier = Modifier.size(48.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = icon,
                        contentDescription = iconDescription,
                        tint = if (isPrimaryStyle) {
                            MaterialTheme.colorScheme.onPrimary
                        } else {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        },
                        modifier = Modifier.size(24.dp),
                    )
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleLarge,
                    color = contentColor,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = subtitleColor,
                )
            }
        }
    }
}

@Composable
private fun LockToAppToggleCard(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceContainerLowest,
                    modifier = Modifier.size(40.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Filled.Lock,
                            contentDescription = stringResource(R.string.cd_lock_icon),
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = stringResource(R.string.lock_to_app_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = stringResource(R.string.lock_to_app_subtitle),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Spacer(modifier = Modifier.width(12.dp))

            Switch(
                checked = checked,
                onCheckedChange = onCheckedChange,
                modifier = Modifier.testTag("lock_to_app_switch"),
                colors = SwitchDefaults.colors(
                    checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                    checkedTrackColor = MaterialTheme.colorScheme.primary,
                    uncheckedThumbColor = MaterialTheme.colorScheme.outline,
                    uncheckedTrackColor = MaterialTheme.colorScheme.surfaceContainerLowest,
                    uncheckedBorderColor = MaterialTheme.colorScheme.outlineVariant,
                ),
            )
        }
    }
}

@Composable
private fun ActiveModePillBadge(status: NodeStatus) {
    val isActive = status.mode != NodeMode.IDLE
    Surface(
        shape = CircleShape,
        color = if (isActive) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(
                        if (isActive) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.outline
                        },
                    ),
            )
            Text(
                text = when {
                    status.mode == NodeMode.IDLE -> stringResource(R.string.mode_idle).uppercase()
                    status.mode == NodeMode.HOSTING -> {
                        if (status.hostRole == HostRole.MAIN_HOST) "PRIMARY HOST" else "SECONDARY HOST"
                    }
                    status.isLowPowerMode -> "LOW PWR"
                    else -> "SERVANT"
                },
                style = MaterialTheme.typography.labelMedium,
                color = if (isActive) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
    }
}

@Composable
private fun StatusAndStopFooter(
    status: NodeStatus,
    onStopClick: () -> Unit,
) {
    val modeLabel = when {
        status.mode == NodeMode.IDLE -> stringResource(R.string.mode_idle)
        status.mode == NodeMode.HOSTING -> {
            if (status.hostRole == HostRole.MAIN_HOST) {
                stringResource(R.string.mode_hosting_main)
            } else {
                stringResource(R.string.mode_hosting_secondary)
            }
        }
        status.isLowPowerMode -> stringResource(R.string.mode_servant_low_power)
        else -> stringResource(R.string.mode_servant_normal)
    }

    val connectionLabel = when (status.transport) {
        ConnectionTransport.WIFI -> stringResource(R.string.connection_wifi)
        ConnectionTransport.BLUETOOTH_HOP -> stringResource(R.string.connection_bluetooth_hop)
        ConnectionTransport.NONE -> stringResource(R.string.connection_none)
    }

    val isRunning = status.mode != NodeMode.IDLE

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Telemetry rows strictly in JetBrains Mono
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLowest,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    TelemetryRow(
                        label = stringResource(R.string.status_mode_label).uppercase(),
                        value = modeLabel,
                        valueTestTag = "status_mode_text",
                    )
                    TelemetryRow(
                        label = stringResource(R.string.status_connection_label).uppercase(),
                        value = connectionLabel,
                        valueTestTag = "status_connection_text",
                    )
                    if (isRunning) {
                        val bleSummary = if (status.nearestNeighborSummary.isNotBlank()) {
                            "${status.nearestNeighborSummary} [${status.bleNeighborCount} > -75dBm]"
                        } else {
                            "Scanning (>-75 dBm)"
                        }
                        TelemetryRow(
                            label = stringResource(R.string.status_ble_mesh_label).uppercase(),
                            value = bleSummary,
                            valueTestTag = "status_ble_mesh_text",
                        )
                        if (status.mode == NodeMode.HOSTING && status.unauthorizedAttemptsCount > 0) {
                            TelemetryRow(
                                label = stringResource(R.string.status_unauth_blocked_label).uppercase(),
                                value = "${status.unauthorizedAttemptsCount} DROPPED",
                                valueTestTag = "status_unauth_count_text",
                            )
                        }
                    }
                }
            }

            if (isRunning && status.registeredHosts.isNotEmpty()) {
                val hostNames = status.registeredHosts.joinToString(", ") { host ->
                    val tag = if (host.role == HostRole.MAIN_HOST) "1°" else "2°"
                    "${host.deviceName} ($tag)"
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.BluetoothConnected,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = "HOSTS (${status.registeredHosts.size}): $hostNames",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("status_hosts_text"),
                    )
                }
            }

            if (status.detailMessage.isNotBlank()) {
                Text(
                    text = status.detailMessage,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("status_detail_text"),
                )
            }

            if (isRunning) {
                Button(
                    onClick = onStopClick,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp)
                        .testTag("stop_service_button"),
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                    ),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Stop,
                        contentDescription = stringResource(R.string.cd_stop_icon),
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.action_stop),
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            } else {
                OutlinedButton(
                    onClick = onStopClick,
                    enabled = false,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                        .testTag("stop_service_button"),
                    shape = CircleShape,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Stop,
                        contentDescription = stringResource(R.string.cd_stop_icon),
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.action_stop),
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
        }
    }
}

@Composable
private fun TelemetryRow(
    label: String,
    value: String,
    valueTestTag: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.testTag(valueTestTag),
        )
    }
}

@Suppress("DEPRECATION")
private fun Activity.applyServantLockdownMode(enabled: Boolean) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
        setShowWhenLocked(enabled)
    } else {
        if (enabled) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
        }
    }

    val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
    val isCurrentlyPinned = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        am?.lockTaskModeState != ActivityManager.LOCK_TASK_MODE_NONE
    } else {
        am?.isInLockTaskMode == true
    }

    runCatching {
        if (enabled && !isCurrentlyPinned) {
            startLockTask()
        } else if (!enabled && isCurrentlyPinned) {
            stopLockTask()
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@SuppressLint("BatteryLife")
private fun promptIgnoreBatteryOptimizationsIfFirstLaunch(context: Context) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
    if (pm.isIgnoringBatteryOptimizations(context.packageName)) return
    if (TriggerPreferences.hasPromptedBatteryOptimization(context)) return

    TriggerPreferences.markBatteryOptimizationPrompted(context)
    runCatching {
        val intent = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:${context.packageName}"),
        )
        context.startActivity(intent)
    }
}

private fun requiredPermissionsForMode(mode: NodeMode): List<String> {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
        return emptyList()
    }

    val permissions = mutableListOf<String>()

    if (mode == NodeMode.SERVANT) {
        permissions.add(Manifest.permission.RECORD_AUDIO)
    }

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        permissions.add(Manifest.permission.BLUETOOTH_SCAN)
        permissions.add(Manifest.permission.BLUETOOTH_CONNECT)
        permissions.add(Manifest.permission.BLUETOOTH_ADVERTISE)
    } else {
        permissions.add(Manifest.permission.ACCESS_FINE_LOCATION)
    }

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        permissions.add(Manifest.permission.POST_NOTIFICATIONS)
    }

    return permissions
}
