package com.syncbeat.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.InputChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.syncbeat.app.BuildConfig
import com.syncbeat.app.R
import com.syncbeat.app.data.DeviceRole
import com.syncbeat.app.data.SyncBeatPrefs
import com.syncbeat.app.net.DiscoveredHost
import com.syncbeat.app.service.ConnectionState
import com.syncbeat.app.service.SessionMode
import com.syncbeat.app.service.ShizukuStatus
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs

private val StatusGreen = Color(0xFF22C55E)
private val StatusAmber = Color(0xFFF59E0B)
private val StatusRed = Color(0xFFEF4444)

@Composable
fun MainScreen(
    viewModel: MainViewModel,
    onRequestNotificationPermission: () -> Unit,
    onOpenBatterySettings: () -> Unit,
    onEnsureNotificationPrompt: () -> Unit,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val allowlistCatalog by viewModel.allowlistCatalog.collectAsStateWithLifecycle()
    val clipboard = LocalClipboardManager.current
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var copiedRecently by remember { mutableStateOf(false) }
    var showAllowlistDialog by remember { mutableStateOf(false) }

    LaunchedEffect(copiedRecently) {
        if (copiedRecently) {
            delay(2_000L)
            copiedRecently = false
        }
    }

    LaunchedEffect(state.isCapturing, state.isBusyStarting) {
        if (state.isCapturing || state.isBusyStarting) {
            showAllowlistDialog = false
        }
    }

    if (showAllowlistDialog && state.deviceRole == DeviceRole.HOST) {
        AllowlistDialog(
            catalog = allowlistCatalog,
            selectedApps = state.targetApps,
            onSetAllowed = viewModel::setPackageAllowed,
            onDismiss = { showAllowlistDialog = false },
        )
    }

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding(),
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            HeaderSection()

            RoleSelectorCard(
                selectedRole = state.deviceRole,
                enabled = state.canSwitchRole,
                onSelectRole = viewModel::setRole,
            )

            if (state.deviceRole == DeviceRole.HOST) {
                ShizukuStatusCard(
                    status = state.shizukuStatus,
                    uid = state.shizukuUid,
                    userServiceConnected = state.userServiceConnected,
                    onRequestPermission = viewModel::requestShizukuPermission,
                    onRefresh = viewModel::refreshShizukuState,
                )

                HostNetworkCard(
                    state = state,
                    onRefresh = viewModel::refreshNetwork,
                    onDisconnectClient = viewModel::disconnectPeer,
                )

                PowerAndPermissionsCard(
                    batteryUnrestricted = state.batteryUnrestricted,
                    notificationsGranted = state.notificationsGranted,
                    onOpenBatterySettings = onOpenBatterySettings,
                    onRequestNotificationPermission = onRequestNotificationPermission,
                )

                TargetAppsCard(
                    apps = state.targetApps,
                    enabled = !state.isCapturing && !state.isBusyStarting,
                    onRemoveApp = viewModel::toggleApp,
                    onManageAllowlist = {
                        viewModel.openAllowlistManager()
                        showAllowlistDialog = true
                    },
                )

                TestBeatCard(
                    isActive = state.isTestBeatActive,
                    onToggle = { enabled ->
                        if (enabled) onEnsureNotificationPrompt()
                        viewModel.setTestBeatEnabled(enabled)
                    },
                )

                PlaybackAndCaptureCard(
                    state = state,
                    onStartCapture = {
                        onEnsureNotificationPrompt()
                        viewModel.startCapture()
                    },
                    onStopSession = viewModel::stopSession,
                )
            } else {
                ClientNetworkCard(
                    state = state,
                    onManualIpChange = viewModel::setManualHostIp,
                    onConnectManual = {
                        onEnsureNotificationPrompt()
                        if (!viewModel.connectManualHost()) {
                            scope.launch {
                                snackbarHostState.showSnackbar("Enter a valid IPv4 address (e.g. 192.168.43.1)")
                            }
                        }
                    },
                    onConnectDiscovered = { host ->
                        onEnsureNotificationPrompt()
                        viewModel.connectToDiscoveredHost(host)
                    },
                    onConnectGateway = { gw ->
                        onEnsureNotificationPrompt()
                        viewModel.connectToGateway(gw)
                    },
                    onDisconnect = viewModel::disconnectPeer,
                    onRefresh = viewModel::refreshNetwork,
                )

                PowerAndPermissionsCard(
                    batteryUnrestricted = state.batteryUnrestricted,
                    notificationsGranted = state.notificationsGranted,
                    onOpenBatterySettings = onOpenBatterySettings,
                    onRequestNotificationPermission = onRequestNotificationPermission,
                )

                ClientPlaybackCard(state = state)

                SpeakerOffsetCalibrationCard(
                    manualOffsetMs = state.manualOffsetMs,
                    onOffsetChange = viewModel::setManualOffsetMs,
                    onNudge = viewModel::nudgeManualOffsetMs,
                )
            }

            DiagnosticsLogCard(
                logs = state.logs,
                copiedRecently = copiedRecently,
                onClear = viewModel::clearLog,
                onCopy = {
                    clipboard.setText(AnnotatedString(viewModel.buildCopyableReport()))
                    copiedRecently = true
                    scope.launch {
                        snackbarHostState.showSnackbar("Diagnostics log copied to clipboard")
                    }
                },
            )

            Spacer(modifier = Modifier.height(8.dp))
        }
    }
}

@Composable
private fun HeaderSection() {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = "SyncBeat",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onBackground,
        )
        Text(
            text = "v${BuildConfig.VERSION_NAME}",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RoleSelectorCard(
    selectedRole: DeviceRole,
    enabled: Boolean,
    onSelectRole: (DeviceRole) -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                DeviceRole.entries.forEachIndexed { index, role ->
                    SegmentedButton(
                        selected = role == selectedRole,
                        onClick = { onSelectRole(role) },
                        enabled = enabled,
                        shape = SegmentedButtonDefaults.itemShape(
                            index = index,
                            count = DeviceRole.entries.size,
                        ),
                        label = {
                            Text(
                                text = when (role) {
                                    DeviceRole.HOST -> "Host (Sender)"
                                    DeviceRole.CLIENT -> "Client (Receiver)"
                                },
                                fontWeight = FontWeight.SemiBold,
                            )
                        },
                    )
                }
            }
            if (!enabled) {
                Text(
                    text = "Stop playback or disconnect before switching role.",
                    style = MaterialTheme.typography.labelSmall,
                    color = StatusAmber,
                )
            }
        }
    }
}

@Composable
private fun StatusBadge(
    text: String,
    color: Color,
) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = color.copy(alpha = 0.16f),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(color),
            )
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = color,
            )
        }
    }
}

@Composable
private fun HostNetworkCard(
    state: MainUiState,
    onRefresh: () -> Unit,
    onDisconnectClient: () -> Unit,
) {
    val badgeColor = when (state.connectionState) {
        ConnectionState.CONNECTED -> StatusGreen
        ConnectionState.LISTENING -> MaterialTheme.colorScheme.primary
        else -> StatusAmber
    }
    val ipDisplay = when {
        state.localLanIp != null && state.hostTcpPort > 0 -> "${state.localLanIp}:${state.hostTcpPort}"
        state.localLanIp != null -> state.localLanIp
        else -> "No Wi-Fi / Hotspot IP"
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Network & Pairing",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                StatusBadge(text = state.connectionState.label, color = badgeColor)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Host LAN / Hotspot IP",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = ipDisplay,
                        style = MaterialTheme.typography.titleSmall,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                        color = if (state.localLanIp != null) MaterialTheme.colorScheme.onSurface else StatusAmber,
                    )
                }
                OutlinedButton(onClick = onRefresh) {
                    Text(text = "Refresh")
                }
            }

            Text(
                text = "NSD: ${state.nsdStatus} · MulticastLock: ${if (state.multicastLockHeld) "held" else "off"}",
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (state.localLanIp == null) {
                Text(
                    text = "Connect to Wi-Fi or enable Mobile Hotspot, then tap Refresh.",
                    style = MaterialTheme.typography.labelSmall,
                    color = StatusAmber,
                )
            }

            if (state.isConnected) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = StatusGreen.copy(alpha = 0.14f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Client Connected",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = StatusGreen,
                            )
                            Text(
                                text = "${state.peerDevice ?: "Client"} · ${state.peerIp ?: "?"}",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                        Button(
                            onClick = onDisconnectClient,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = StatusRed,
                                contentColor = Color.White,
                            ),
                        ) {
                            Text(text = "Disconnect")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ClientNetworkCard(
    state: MainUiState,
    onManualIpChange: (String) -> Unit,
    onConnectManual: () -> Unit,
    onConnectDiscovered: (DiscoveredHost) -> Unit,
    onConnectGateway: (String) -> Unit,
    onDisconnect: () -> Unit,
    onRefresh: () -> Unit,
) {
    val badgeColor = when (state.connectionState) {
        ConnectionState.CONNECTED -> StatusGreen
        ConnectionState.CONNECTING -> StatusAmber
        ConnectionState.DISCOVERING -> MaterialTheme.colorScheme.primary
        else -> StatusRed
    }
    val gatewayIp = state.wifiGatewayIp
    val showGatewayChip = !gatewayIp.isNullOrBlank() &&
        state.discoveredHosts.none { it.hostIp == gatewayIp }

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Pair with Host",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                StatusBadge(text = state.connectionState.label, color = badgeColor)
            }

            if (state.isConnected || state.isConnecting) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = (if (state.isConnected) StatusGreen else StatusAmber).copy(alpha = 0.14f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = if (state.isConnected) {
                                "Host: ${state.peerDevice ?: "SyncBeat Host"} (${state.peerIp ?: "?"})"
                            } else {
                                "Connecting to ${state.peerIp ?: "?"}:${state.hostTcpPort}..."
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "Stream: ${state.clientStreamState} · Wi-Fi socket bound: ${if (state.clientWifiBound) "yes" else "no"}",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Button(
                            onClick = onDisconnect,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = StatusRed,
                                contentColor = Color.White,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = if (state.isConnecting) "Cancel Connection" else "Disconnect",
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "NSD: ${state.nsdStatus} · MulticastLock: ${if (state.multicastLockHeld) "held" else "off"}",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onRefresh) {
                        Text(text = "Refresh")
                    }
                }

                if (state.discoveredHosts.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "Discovered Hosts",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        for (host in state.discoveredHosts) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onConnectDiscovered(host) },
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = host.serviceName,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                        Text(
                                            text = "${host.hostIp}:${host.port}",
                                            style = MaterialTheme.typography.bodySmall,
                                            fontFamily = FontFamily.Monospace,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    Text(
                                        text = "Connect",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }
                            }
                        }
                    }
                }

                if (showGatewayChip && gatewayIp != null) {
                    AssistChip(
                        onClick = { onConnectGateway(gatewayIp) },
                        label = {
                            Text(
                                text = "Gateway / Hotspot ($gatewayIp)",
                                fontFamily = FontFamily.Monospace,
                            )
                        },
                        colors = AssistChipDefaults.assistChipColors(
                            containerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                            labelColor = MaterialTheme.colorScheme.primary,
                        ),
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = state.manualHostIp,
                        onValueChange = onManualIpChange,
                        label = { Text(text = "Manual Host IP") },
                        placeholder = { Text(text = "192.168.1.x") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        modifier = Modifier.weight(1f),
                    )
                    Button(
                        onClick = onConnectManual,
                        enabled = state.manualHostIp.isNotBlank(),
                    ) {
                        Text(text = "Connect")
                    }
                }
            }
        }
    }
}

@Composable
private fun ShizukuStatusCard(
    status: ShizukuStatus,
    uid: Int?,
    userServiceConnected: Boolean,
    onRequestPermission: () -> Unit,
    onRefresh: () -> Unit,
) {
    val badgeColor = when (status) {
        ShizukuStatus.NOT_RUNNING -> StatusRed
        ShizukuStatus.PERMISSION_NEEDED -> StatusAmber
        ShizukuStatus.READY -> StatusGreen
    }
    val badgeText = if (status == ShizukuStatus.READY && uid != null) {
        "${status.label} · UID $uid"
    } else {
        status.label
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Shizuku",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                StatusBadge(text = badgeText, color = badgeColor)
            }

            if (status == ShizukuStatus.READY) {
                Text(
                    text = "UserService: ${if (userServiceConnected) "Connected" else "Will bind on Start"}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = onRequestPermission,
                    enabled = status == ShizukuStatus.PERMISSION_NEEDED,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(text = "Request Shizuku Permission")
                }
                OutlinedButton(onClick = onRefresh) {
                    Text(text = "Refresh")
                }
            }
        }
    }
}

@Composable
private fun PowerAndPermissionsCard(
    batteryUnrestricted: Boolean,
    notificationsGranted: Boolean,
    onOpenBatterySettings: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Battery Optimization",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                StatusBadge(
                    text = if (batteryUnrestricted) "Unrestricted" else "Optimized",
                    color = if (batteryUnrestricted) StatusGreen else StatusAmber,
                )
            }

            Text(
                text = if (batteryUnrestricted) {
                    "Exempt from Doze / One UI background throttling during screen-off streaming."
                } else {
                    "Set SyncBeat to Unrestricted on One UI so Wi-Fi audio survives screen lock."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (batteryUnrestricted) {
                    OutlinedButton(
                        onClick = onOpenBatterySettings,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(text = "Battery Settings")
                    }
                } else {
                    Button(
                        onClick = onOpenBatterySettings,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(text = "Set Unrestricted")
                    }
                }

                if (!notificationsGranted) {
                    OutlinedButton(onClick = onRequestNotificationPermission) {
                        Text(text = "Allow Alerts")
                    }
                }
            }

            if (!notificationsGranted) {
                Text(
                    text = "Notification permission denied — foreground service still runs, but the one-tap Stop notification is hidden.",
                    style = MaterialTheme.typography.labelSmall,
                    color = StatusAmber,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun TargetAppsCard(
    apps: List<TargetAppState>,
    enabled: Boolean,
    onRemoveApp: (String) -> Unit,
    onManageAllowlist: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Target Apps",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                StatusBadge(
                    text = "${apps.size} selected",
                    color = if (apps.isNotEmpty()) StatusGreen else StatusAmber,
                )
            }

            Text(
                text = "Matched via RULE_MATCH_UID + USAGE_MEDIA (SyncBeat excluded)",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (apps.isEmpty()) {
                Text(
                    text = "No apps selected. Tap Manage Allowlist to pick installed apps.",
                    style = MaterialTheme.typography.bodySmall,
                    color = StatusAmber,
                )
            } else {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    for (app in apps) {
                        val chipTint = if (app.isInstalled) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            StatusAmber
                        }
                        InputChip(
                            selected = true,
                            enabled = enabled,
                            onClick = { if (enabled) onRemoveApp(app.packageName) },
                            label = {
                                Text(
                                    text = if (app.isInstalled) app.displayName else "${app.displayName} (missing)",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            trailingIcon = {
                                Icon(
                                    painter = painterResource(id = R.drawable.ic_close),
                                    contentDescription = "Remove ${app.displayName}",
                                    modifier = Modifier.size(16.dp),
                                )
                            },
                            colors = InputChipDefaults.inputChipColors(
                                selectedContainerColor = chipTint.copy(alpha = 0.16f),
                                selectedLabelColor = if (app.isInstalled) MaterialTheme.colorScheme.onSurface else StatusAmber,
                                selectedTrailingIconColor = chipTint,
                            ),
                        )
                    }
                }
            }

            OutlinedButton(
                onClick = onManageAllowlist,
                enabled = enabled,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(text = "Manage Allowlist")
            }

            if (!enabled) {
                Text(
                    text = "Stop Capture to edit the allowlist.",
                    style = MaterialTheme.typography.labelSmall,
                    color = StatusAmber,
                )
            }
        }
    }
}

@Composable
private fun AllowlistDialog(
    catalog: AllowlistCatalogState,
    selectedApps: List<TargetAppState>,
    onSetAllowed: (String, Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val selectedSet = remember(selectedApps) { selectedApps.map { it.packageName }.toSet() }
    var searchQuery by remember { mutableStateOf("") }
    val filteredApps = remember(catalog.apps, searchQuery) {
        val query = searchQuery.trim()
        if (query.isEmpty()) {
            catalog.apps
        } else {
            catalog.apps.filter { app ->
                app.displayName.contains(query, ignoreCase = true) ||
                    app.packageName.contains(query, ignoreCase = true)
            }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.86f)
                .padding(horizontal = 16.dp, vertical = 24.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column {
                        Text(
                            text = "Manage Allowlist",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "${selectedSet.size} selected · selected apps pinned at top",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Button(onClick = onDismiss) {
                        Text(text = "Done")
                    }
                }

                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text(text = "Search app name or package") },
                    singleLine = true,
                    leadingIcon = {
                        Icon(
                            painter = painterResource(id = R.drawable.ic_search),
                            contentDescription = "Search",
                            modifier = Modifier.size(20.dp),
                        )
                    },
                    trailingIcon = {
                        if (searchQuery.isNotEmpty()) {
                            IconButton(onClick = { searchQuery = "" }) {
                                Icon(
                                    painter = painterResource(id = R.drawable.ic_close),
                                    contentDescription = "Clear search",
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )

                when {
                    catalog.isLoading && catalog.apps.isEmpty() -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                CircularProgressIndicator()
                                Text(
                                    text = "Loading installed apps...",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }

                    filteredApps.isEmpty() -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "No matching launchable apps found.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    else -> {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            items(items = filteredApps, key = { it.packageName }) { app ->
                                val isSelected = app.packageName in selectedSet
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable { onSetAllowed(app.packageName, !isSelected) }
                                        .padding(horizontal = 4.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    if (app.icon != null) {
                                        Image(
                                            bitmap = app.icon,
                                            contentDescription = app.displayName,
                                            contentScale = ContentScale.Fit,
                                            modifier = Modifier
                                                .size(40.dp)
                                                .clip(RoundedCornerShape(8.dp)),
                                        )
                                    } else {
                                        Box(
                                            modifier = Modifier
                                                .size(40.dp)
                                                .clip(RoundedCornerShape(8.dp))
                                                .background(MaterialTheme.colorScheme.surfaceVariant),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                text = app.displayName.firstOrNull()?.uppercaseChar()?.toString() ?: "?",
                                                style = MaterialTheme.typography.titleMedium,
                                                fontWeight = FontWeight.SemiBold,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = app.displayName,
                                            style = MaterialTheme.typography.bodyLarge,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
                                        Text(
                                            text = app.packageName,
                                            style = MaterialTheme.typography.bodySmall,
                                            fontFamily = FontFamily.Monospace,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    Checkbox(
                                        checked = isSelected,
                                        onCheckedChange = { checked -> onSetAllowed(app.packageName, checked) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TestBeatCard(
    isActive: Boolean,
    onToggle: (Boolean) -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 12.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = "Test Beat (120 BPM)",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "Monotonic 5 ms producer feeding local Oboe + UDP stream to paired Client (stops active capture).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = isActive,
                onCheckedChange = onToggle,
            )
        }
    }
}

@Composable
private fun PlaybackAndCaptureCard(
    state: MainUiState,
    onStartCapture: () -> Unit,
    onStopSession: () -> Unit,
) {
    val hasSelection = state.targetApps.any { it.isSelected }
    val canStart = state.shizukuStatus == ShizukuStatus.READY && hasSelection && !state.isBusyStarting
    val isActive = state.isCapturing || state.isTestBeatActive || state.isBusyStarting

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Host Playback & Stream",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                FormatPill()
            }

            if (isActive) {
                Button(
                    onClick = onStopSession,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = StatusRed,
                        contentColor = Color.White,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = if (state.isTestBeatActive) "Stop Test Beat" else "Stop Capture",
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            } else {
                Button(
                    onClick = onStartCapture,
                    enabled = canStart,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "Start Capture (180 ms Delay)",
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }

            Text(
                text = state.statusSummary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            AudioMeterBar(rmsDb = state.rmsDb, rmsAmplitude = state.rmsAmplitude)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                val fillColor = when {
                    !isActive -> MaterialTheme.colorScheme.onSurface
                    state.isPrimed && state.bufferFillMs in 150.0..235.0 -> StatusGreen
                    else -> StatusAmber
                }
                val xrunColor = when {
                    state.xRunCount > 0L -> StatusRed
                    state.sessionMode != SessionMode.IDLE -> StatusGreen
                    else -> MaterialTheme.colorScheme.onSurface
                }
                MetricTile(
                    label = "Buffer Fill",
                    value = if (isActive) String.format(Locale.US, "%.1f ms", state.bufferFillMs) else "—",
                    color = fillColor,
                )
                MetricTile(
                    label = "Oboe XRuns",
                    value = state.xRunCount.toString(),
                    color = xrunColor,
                )
                MetricTile(
                    label = "Rate / Burst",
                    value = if (state.oboeSampleRate > 0L) "${state.oboeSampleRate} / ${state.oboeFramesPerBurst}" else "—",
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                MetricTile(
                    label = "UDP Sent",
                    value = String.format(Locale.US, "%,d", state.packetsSent),
                    color = if (state.packetsSent > 0L) StatusGreen else MaterialTheme.colorScheme.onSurface,
                )
                MetricTile(
                    label = "NACK Reqs",
                    value = state.nackRequests.toString(),
                    color = MaterialTheme.colorScheme.onSurface,
                )
                MetricTile(
                    label = "Resent",
                    value = state.nackPacketsResent.toString(),
                    color = if (state.nackPacketsResent > 0L) StatusAmber else MaterialTheme.colorScheme.onSurface,
                )
                MetricTile(
                    label = "Sync Echo",
                    value = state.hostSyncRespSent.toString(),
                    color = if (state.hostSyncRespSent > 0L) StatusGreen else MaterialTheme.colorScheme.onSurface,
                )
            }

            Text(
                text = String.format(
                    Locale.US,
                    "Primed: %s · DAC TS: %s · Re-primes: %d · Trims: %d · TX Err: %d · Elapsed: %.1fs",
                    if (state.isPrimed) "yes" else "no",
                    if (state.dacTimestampValid) "hw" else "est",
                    state.reprimeCount,
                    state.trimCount,
                    state.udpSendErrors,
                    state.elapsedMs / 1_000.0,
                ),
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            LocksSummaryLine(state = state)

            if (state.streamInfo != "Idle") {
                Text(
                    text = state.streamInfo,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ClientPlaybackCard(state: MainUiState) {
    val isPlaying = state.isClientPlaying
    val clockBadgeText = when {
        state.clockLocked -> "Clock Locked"
        state.isConnected -> "Locking..."
        else -> "Unlocked"
    }
    val clockBadgeColor = when {
        state.clockLocked -> StatusGreen
        state.isConnected -> StatusAmber
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val absErr = abs(state.syncErrorMs)
    val errorColor = when {
        !isPlaying || !state.clockLocked -> MaterialTheme.colorScheme.onSurface
        absErr < 5.0 -> StatusGreen
        absErr <= 15.0 -> StatusAmber
        else -> StatusRed
    }
    val ratioPpm = (state.resampleRatio - 1.0) * 1_000_000.0
    val targetFillMs = (180.0 + state.manualOffsetMs).coerceAtLeast(10.0)

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Client Playback & Sync",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                StatusBadge(text = clockBadgeText, color = clockBadgeColor)
            }

            Text(
                text = state.statusSummary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            AudioMeterBar(rmsDb = state.rmsDb, rmsAmplitude = state.rmsAmplitude)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                val fillColor = when {
                    !isPlaying -> MaterialTheme.colorScheme.onSurface
                    state.isPrimed && state.bufferFillMs in (targetFillMs - 55.0)..(targetFillMs + 55.0) -> StatusGreen
                    else -> StatusAmber
                }
                val xrunColor = when {
                    state.xRunCount > 0L -> StatusRed
                    isPlaying -> StatusGreen
                    else -> MaterialTheme.colorScheme.onSurface
                }
                MetricTile(
                    label = "Buffer Fill",
                    value = if (isPlaying) String.format(Locale.US, "%.1f ms", state.bufferFillMs) else "—",
                    color = fillColor,
                )
                MetricTile(
                    label = "Oboe XRuns",
                    value = state.xRunCount.toString(),
                    color = xrunColor,
                )
                MetricTile(
                    label = "Rate / Burst",
                    value = if (state.oboeSampleRate > 0L) "${state.oboeSampleRate} / ${state.oboeFramesPerBurst}" else "—",
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                MetricTile(
                    label = "Min RTT",
                    value = if (state.minRttMs >= 0.0) String.format(Locale.US, "%.2f ms", state.minRttMs) else "—",
                    color = when {
                        state.minRttMs < 0.0 -> MaterialTheme.colorScheme.onSurface
                        state.minRttMs < 10.0 -> StatusGreen
                        state.minRttMs < 25.0 -> StatusAmber
                        else -> StatusRed
                    },
                )
                MetricTile(
                    label = "Clock Skew",
                    value = if (state.clockSyncSamples >= 2L) String.format(Locale.US, "%+.1f ppm", state.clockSkewPpm) else "—",
                    color = MaterialTheme.colorScheme.onSurface,
                )
                MetricTile(
                    label = "Sync Error",
                    value = if (isPlaying) String.format(Locale.US, "%+.2f ms", state.syncErrorMs) else "—",
                    color = errorColor,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                MetricTile(
                    label = "Resample Ratio",
                    value = if (isPlaying) {
                        String.format(Locale.US, "%.5f (%+.0f)", state.resampleRatio, ratioPpm)
                    } else {
                        "—"
                    },
                    color = MaterialTheme.colorScheme.onSurface,
                )
                MetricTile(
                    label = "Coarse Snaps",
                    value = state.coarseSnapCount.toString(),
                    color = when {
                        state.coarseSnapCount > 0L -> StatusAmber
                        isPlaying -> StatusGreen
                        else -> MaterialTheme.colorScheme.onSurface
                    },
                )
                MetricTile(
                    label = "Manual Offset",
                    value = String.format(Locale.US, "%+.1f ms", state.manualOffsetMs),
                    color = if (state.manualOffsetMs == 0f) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.primary,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                MetricTile(
                    label = "Received",
                    value = String.format(Locale.US, "%,d", state.packetsReceived),
                    color = if (state.packetsReceived > 0L) StatusGreen else MaterialTheme.colorScheme.onSurface,
                )
                MetricTile(
                    label = "Missing",
                    value = state.packetsMissingDetected.toString(),
                    color = if (state.packetsMissingDetected > 0L) StatusAmber else MaterialTheme.colorScheme.onSurface,
                )
                MetricTile(
                    label = "NACK Recv",
                    value = state.packetsRecoveredNack.toString(),
                    color = if (state.packetsRecoveredNack > 0L) StatusGreen else MaterialTheme.colorScheme.onSurface,
                )
                MetricTile(
                    label = "Drops",
                    value = state.packetsUnrecoveredDropped.toString(),
                    color = if (state.packetsUnrecoveredDropped > 0L) StatusRed else MaterialTheme.colorScheme.onSurface,
                )
            }

            Text(
                text = String.format(
                    Locale.US,
                    "Primed: %s · DAC TS: %s · Sync Samples: %d · Held: %d · OOO: %d · Re-primes: %d",
                    if (state.isPrimed) "yes" else "no",
                    if (state.dacTimestampValid) "hw" else "est",
                    state.clockSyncSamples,
                    state.jitterHeldPackets,
                    state.outOfOrderPackets,
                    state.reprimeCount,
                ),
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            LocksSummaryLine(state = state)

            if (state.streamInfo != "Idle") {
                Text(
                    text = state.streamInfo,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun SpeakerOffsetCalibrationCard(
    manualOffsetMs: Float,
    onOffsetChange: (Float) -> Unit,
    onNudge: (Float) -> Unit,
) {
    val directionLabel = when {
        manualOffsetMs > 0f -> "later"
        manualOffsetMs < 0f -> "earlier"
        else -> "neutral"
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Speaker Offset Calibration",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                StatusBadge(
                    text = String.format(Locale.US, "%+.1f ms (%s)", manualOffsetMs, directionLabel),
                    color = if (manualOffsetMs == 0f) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary,
                )
            }

            Text(
                text = "Fine-tune hardware DAC/speaker latency live. Positive delays this phone later; negative shifts earlier.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Slider(
                value = manualOffsetMs,
                onValueChange = onOffsetChange,
                valueRange = SyncBeatPrefs.MIN_MANUAL_OFFSET_MS..SyncBeatPrefs.MAX_MANUAL_OFFSET_MS,
                modifier = Modifier.fillMaxWidth(),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "-150 ms (earlier)",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "0 ms",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "+150 ms (later)",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = { onNudge(-1f) },
                    enabled = manualOffsetMs > SyncBeatPrefs.MIN_MANUAL_OFFSET_MS,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(text = "-1 ms", fontFamily = FontFamily.Monospace)
                }
                OutlinedButton(
                    onClick = { onOffsetChange(0f) },
                    enabled = manualOffsetMs != 0f,
                    modifier = Modifier.weight(1.2f),
                ) {
                    Text(text = "Reset (0 ms)")
                }
                OutlinedButton(
                    onClick = { onNudge(1f) },
                    enabled = manualOffsetMs < SyncBeatPrefs.MAX_MANUAL_OFFSET_MS,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(text = "+1 ms", fontFamily = FontFamily.Monospace)
                }
            }
        }
    }
}

@Composable
private fun LocksSummaryLine(state: MainUiState) {
    Text(
        text = String.format(
            Locale.US,
            "WakeLock: %s · Wi-Fi LL: %s · Multicast: %s · SID: %d",
            if (state.wakeLockHeld) "held" else "off",
            if (state.wifiLowLatencyHeld) "held" else "off",
            if (state.multicastLockHeld) "held" else "off",
            state.activeSessionId,
        ),
        style = MaterialTheme.typography.labelSmall,
        fontFamily = FontFamily.Monospace,
        color = if (state.wakeLockHeld && state.wifiLowLatencyHeld) StatusGreen else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun FormatPill() {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Text(
            text = "48 kHz · 16-bit Stereo",
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun AudioMeterBar(rmsDb: Double, rmsAmplitude: Double) {
    val dbMin = -60.0
    val dbMax = 0.0
    val normalized = ((rmsDb - dbMin) / (dbMax - dbMin)).coerceIn(0.0, 1.0).toFloat()

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "RMS Level",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = String.format(Locale.US, "%.1f dB (amp %.4f)", rmsDb, rmsAmplitude),
                style = MaterialTheme.typography.labelMedium,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }

        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(20.dp)
                .clip(RoundedCornerShape(8.dp)),
        ) {
            val radius = CornerRadius(8.dp.toPx(), 8.dp.toPx())
            drawRoundRect(
                color = Color(0xFF222634),
                size = size,
                cornerRadius = radius,
            )
            if (normalized > 0f) {
                val fillWidth = size.width * normalized
                val brush = Brush.horizontalGradient(
                    0.0f to StatusGreen,
                    0.7f to StatusAmber,
                    1.0f to StatusRed,
                    startX = 0f,
                    endX = size.width,
                )
                drawRoundRect(
                    brush = brush,
                    size = Size(fillWidth, size.height),
                    cornerRadius = radius,
                )
            }
            val ticks = listOf(-48.0, -36.0, -24.0, -12.0, -6.0)
            for (tick in ticks) {
                val x = (((tick - dbMin) / (dbMax - dbMin)) * size.width).toFloat()
                drawLine(
                    color = Color(0x660F1117),
                    start = Offset(x, 0f),
                    end = Offset(x, size.height),
                    strokeWidth = 2f,
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            for (label in listOf("-60", "-48", "-36", "-24", "-12", "0 dB")) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun MetricTile(
    label: String,
    value: String,
    color: Color,
) {
    Column {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.titleSmall,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold,
            color = color,
        )
    }
}

@Composable
private fun DiagnosticsLogCard(
    logs: List<String>,
    copiedRecently: Boolean,
    onClear: () -> Unit,
    onCopy: () -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val listState = rememberLazyListState()

    LaunchedEffect(logs.size, expanded) {
        if (expanded && logs.isNotEmpty()) {
            listState.animateScrollToItem(logs.lastIndex)
        }
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { expanded = !expanded }
                        .padding(vertical = 8.dp, horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        painter = painterResource(
                            id = if (expanded) R.drawable.ic_chevron_up else R.drawable.ic_chevron_down,
                        ),
                        contentDescription = if (expanded) "Collapse diagnostics log" else "Expand diagnostics log",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = "Diagnostics Log",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "(${logs.size})",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Button(onClick = onCopy) {
                    Text(text = if (copiedRecently) "Copied!" else "Copy Log")
                }
            }

            AnimatedVisibility(visible = expanded) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Monotonic timeline (no wall-clock timestamps)",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        TextButton(onClick = onClear) {
                            Text(text = "Clear")
                        }
                    }

                    SelectionContainer {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(300.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0xFF0A0C10))
                                .border(1.dp, Color(0xFF222634), RoundedCornerShape(10.dp))
                                .padding(10.dp),
                        ) {
                            if (logs.isEmpty()) {
                                Text(
                                    text = "No log entries yet.",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            } else {
                                LazyColumn(
                                    state = listState,
                                    verticalArrangement = Arrangement.spacedBy(3.dp),
                                    modifier = Modifier.fillMaxSize(),
                                ) {
                                    items(logs) { line ->
                                        Text(
                                            text = line,
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 11.sp,
                                            lineHeight = 14.sp,
                                            color = when {
                                                "ERROR" in line || "FAILED" in line -> Color(0xFFFCA5A5)
                                                "WARN" in line -> Color(0xFFFCD34D)
                                                "Auto-stopped:" in line -> Color(0xFFFCD34D)
                                                "Host stats:" in line ||
                                                    "Client stats:" in line ||
                                                    "ClockSync" in line ||
                                                    "Oboe stats:" in line ||
                                                    "Pipe writer:" in line -> Color(0xFF86EFAC)
                                                else -> Color(0xFFD1D5DB)
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
