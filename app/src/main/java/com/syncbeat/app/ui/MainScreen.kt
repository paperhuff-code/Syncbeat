package com.syncbeat.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

private val StatusGreen = Color(0xFF22C55E)
private val StatusAmber = Color(0xFFF59E0B)
private val StatusRed = Color(0xFFEF4444)

@Composable
fun MainScreen(viewModel: MainViewModel) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val clipboard = LocalClipboardManager.current
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var copiedRecently by remember { mutableStateOf(false) }

    LaunchedEffect(copiedRecently) {
        if (copiedRecently) {
            delay(2_000L)
            copiedRecently = false
        }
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

            ShizukuStatusCard(
                status = state.shizukuStatus,
                uid = state.shizukuUid,
                userServiceConnected = state.userServiceConnected,
                onRequestPermission = viewModel::requestShizukuPermission,
                onRefresh = viewModel::refreshShizukuState,
            )

            TargetAppsCard(
                apps = state.targetApps,
                enabled = !state.isCapturing && !state.isBusyStarting,
                onToggleApp = viewModel::toggleApp,
            )

            CaptureControlCard(
                state = state,
                onSelectPrivilegedMode = viewModel::setPrivilegedCapture,
                onStartCapture = viewModel::startCapture,
                onStopCapture = viewModel::stopCapture,
            )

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
            text = "Phase 1 · Shizuku AudioPolicy Feasibility Spike",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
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
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = badgeColor.copy(alpha = 0.16f),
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
                                .background(badgeColor),
                        )
                        Text(
                            text = badgeText,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = badgeColor,
                        )
                    }
                }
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
private fun TargetAppsCard(
    apps: List<TargetAppState>,
    enabled: Boolean,
    onToggleApp: (String) -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = "Target Apps",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = "Matched via RULE_MATCH_UID + USAGE_MEDIA",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(4.dp))
            for (app in apps) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(enabled = enabled) { onToggleApp(app.packageName) }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = app.isSelected,
                        onCheckedChange = { if (enabled) onToggleApp(app.packageName) },
                        enabled = enabled,
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = app.displayName,
                            style = MaterialTheme.typography.bodyLarge,
                            color = if (enabled) {
                                MaterialTheme.colorScheme.onSurface
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                        Text(
                            text = app.packageName,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        text = if (app.isInstalled) "Installed" else "Not found",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (app.isInstalled) StatusGreen else StatusAmber,
                    )
                }
            }
        }
    }
}

@Composable
private fun CaptureControlCard(
    state: MainUiState,
    onSelectPrivilegedMode: (Boolean) -> Unit,
    onStartCapture: () -> Unit,
    onStopCapture: () -> Unit,
) {
    val hasSelection = state.targetApps.any { it.isSelected }
    val modeEditable = !state.isCapturing && !state.isBusyStarting
    val canStart = state.shizukuStatus == ShizukuStatus.READY && hasSelection && !state.isBusyStarting
    val formatLabel = if (state.allowPrivilegedCapture) "16 kHz · 16-bit Mono" else "48 kHz · 16-bit Stereo"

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
                    text = "Loopback Capture",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = formatLabel,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (!state.allowPrivilegedCapture) {
                        Button(
                            onClick = { onSelectPrivilegedMode(false) },
                            enabled = modeEditable,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(text = "48 kHz Stereo", fontSize = 12.sp)
                        }
                        OutlinedButton(
                            onClick = { onSelectPrivilegedMode(true) },
                            enabled = modeEditable,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(text = "16 kHz Privileged", fontSize = 12.sp)
                        }
                    } else {
                        OutlinedButton(
                            onClick = { onSelectPrivilegedMode(false) },
                            enabled = modeEditable,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(text = "48 kHz Stereo", fontSize = 12.sp)
                        }
                        Button(
                            onClick = { onSelectPrivilegedMode(true) },
                            enabled = modeEditable,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(text = "16 kHz Privileged", fontSize = 12.sp)
                        }
                    }
                }
                Text(
                    text = if (state.allowPrivilegedCapture) {
                        "allowPrivilegedPlaybackCapture(true) — Android caps AudioMix at 16 kHz mono."
                    } else {
                        "allowPrivilegedPlaybackCapture(false) — full 48 kHz stereo; tests if targets allow loopback."
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (state.isCapturing || state.isBusyStarting) {
                Button(
                    onClick = onStopCapture,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = StatusRed,
                        contentColor = Color.White,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "Stop Capture",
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
                        text = "Start Capture",
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }

            Text(
                text = state.statusSummary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (state.isCapturing) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = StatusAmber.copy(alpha = 0.14f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "Exclusive ROUTE_FLAG_LOOP_BACK active — phone speakers are intentionally silent until Stop or app close.",
                        style = MaterialTheme.typography.bodySmall,
                        color = StatusAmber,
                        modifier = Modifier.padding(10.dp),
                    )
                }
            }

            AudioMeterBar(rmsDb = state.rmsDb, rmsAmplitude = state.rmsAmplitude)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                MetricTile(
                    label = "Non-Zero Frames",
                    value = String.format(Locale.US, "%,d", state.nonZeroFrames),
                    highlight = state.nonZeroFrames > 0L,
                )
                MetricTile(
                    label = "Total Frames",
                    value = String.format(Locale.US, "%,d", state.totalFrames),
                    highlight = false,
                )
                MetricTile(
                    label = "Elapsed",
                    value = String.format(Locale.US, "%.1f s", state.elapsedMs / 1_000.0),
                    highlight = false,
                )
            }
        }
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
    highlight: Boolean,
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
            color = if (highlight) StatusGreen else MaterialTheme.colorScheme.onSurface,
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
    val listState = rememberLazyListState()

    LaunchedEffect(logs.size) {
        if (logs.isNotEmpty()) {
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
                Text(
                    text = "Diagnostics Log",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = onClear) {
                        Text(text = "Clear")
                    }
                    Button(onClick = onCopy) {
                        Text(text = if (copiedRecently) "Copied!" else "Copy Log")
                    }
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
                                        "PCM stats:" in line -> Color(0xFF86EFAC)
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
