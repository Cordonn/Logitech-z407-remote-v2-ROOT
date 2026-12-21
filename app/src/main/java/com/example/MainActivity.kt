package com.example

import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.ui.Z407RemoteScreen
import com.example.ui.Z407SplashOverlay
import com.example.ui.Z407ViewModel
import com.example.ui.theme.Z407RemoteTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(
                android.graphics.Color.TRANSPARENT,
                android.graphics.Color.TRANSPARENT,
            ),
        )
        setContent {
            Z407RemoteTheme {
                val viewModel: Z407ViewModel = viewModel()
                val uiState by viewModel.uiState.collectAsStateWithLifecycle()
                var showSplash by rememberSaveable { mutableStateOf(true) }

                LaunchedEffect(showSplash) {
                    enableEdgeToEdge(
                        statusBarStyle = if (showSplash) {
                            SystemBarStyle.light(
                                android.graphics.Color.TRANSPARENT,
                                android.graphics.Color.TRANSPARENT,
                            )
                        } else {
                            SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                        },
                    )
                }

                val permissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestMultiplePermissions(),
                ) { results ->
                    viewModel.onPermissionsResult(results)
                }

                val enableBluetoothLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.StartActivityForResult(),
                ) {
                    viewModel.autoConnectIfReady()
                }

                LifecycleEventEffect(Lifecycle.Event.ON_START) {
                    viewModel.setForeground(true)
                }

                LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
                    viewModel.autoConnectIfReady()
                }

                LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
                    viewModel.setForeground(false)
                }

                LaunchedEffect(uiState.isEnvironmentReady, showSplash) {
                    if (showSplash || !uiState.isEnvironmentReady) return@LaunchedEffect
                    val required = viewModel.requiredPermissions()
                    if (required.isNotEmpty() && !uiState.hasBluetoothPermissions) {
                        permissionLauncher.launch(required)
                    }
                }

                Box(modifier = Modifier.fillMaxSize()) {
                    Z407RemoteScreen(
                        uiState = uiState,
                        onRequestPermissions = {
                            val required = viewModel.requiredPermissions()
                            if (required.isNotEmpty()) {
                                permissionLauncher.launch(required)
                            }
                        },
                        onEnableBluetoothClick = {
                            runCatching {
                                enableBluetoothLauncher.launch(
                                    Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE),
                                )
                            }.onFailure {
                                viewModel.autoConnectIfReady()
                            }
                        },
                        onForceConnectClick = { viewModel.forceReconnect() },
                        onToggleRootForceConnect = { enabled ->
                            viewModel.setRootForceConnectEnabled(enabled)
                        },
                        onRootForceConnectClick = { macOverride ->
                            viewModel.forceConnectWithRoot(targetMacOverride = macOverride)
                        },
                        onHandshakeClick = { viewModel.sendHandshake() },
                        onUpdateMac = { newMac -> viewModel.updateMacAddress(newMac) },
                        onCommandClick = { cmd, label, source ->
                            viewModel.sendCommand(cmd, label, source)
                        },
                        onButtonVibrate = { viewModel.vibratePulse() },
                        onBassStepButton = { delta -> viewModel.stepBass(delta) },
                        onVolumeStepButton = { delta -> viewModel.stepVolume(delta) },
                        onBassStepCommitted = { target -> viewModel.applyBassStepChange(target) },
                        onVolumeStepCommitted = { target -> viewModel.applyVolumeStepChange(target) },
                        onToggleLogExpanded = { viewModel.toggleLogExpanded() },
                        onClearLogs = { viewModel.clearLogs() },
                        onGetLogsText = { viewModel.formatLogsForClipboard() },
                        onStatusFeedbackShown = { viewModel.clearStatusFeedback() },
                    )

                    AnimatedVisibility(
                        visible = showSplash,
                        exit = fadeOut(animationSpec = tween(durationMillis = 150)),
                    ) {
                        Z407SplashOverlay(
                            isAppReady = uiState.isEnvironmentReady,
                            onFinished = { showSplash = false },
                        )
                    }
                }
            }
        }
    }
}
