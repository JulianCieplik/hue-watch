package com.vectorglow

import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.pager.HorizontalPager
import androidx.wear.compose.foundation.pager.rememberPagerState
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.HorizontalPageIndicator
import androidx.wear.compose.material3.HorizontalPagerScaffold
import com.vectorglow.hardware.BleLightController
import com.vectorglow.ui.AimingScreen
import com.vectorglow.ui.AnimationScreen
import com.vectorglow.ui.BulbMapperScreen
import com.vectorglow.ui.CalibrationScreen
import com.vectorglow.ui.PaletteScreen
import com.vectorglow.ui.VectorGlowViewModel
import com.vectorglow.ui.theme.NightPalette
import com.vectorglow.ui.theme.VectorGlowTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val viewModel: VectorGlowViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        viewModel.setIdleExitHandler {
            if (!isFinishing) {
                finish()
            }
        }

        setContent {
            val context = LocalContext.current
            val lifecycleOwner = LocalLifecycleOwner.current
            val uiState by viewModel.uiState.collectAsStateWithLifecycle()

            var hasBlePermissions by remember {
                mutableStateOf(checkBlePermissions(context))
            }

            val permissionLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.RequestMultiplePermissions(),
            ) { results ->
                hasBlePermissions = results.values.all { it }
                if (hasBlePermissions) {
                    viewModel.onBlePermissionsGranted()
                }
            }

            DisposableEffect(lifecycleOwner) {
                val observer = LifecycleEventObserver { _, event ->
                    when (event) {
                        Lifecycle.Event.ON_START -> {
                            viewModel.startForegroundSensors()
                            if (viewModel.uiState.value.keepScreenOn) {
                                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                            }
                        }
                        Lifecycle.Event.ON_STOP -> {
                            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                            viewModel.stopForegroundSensorsAndDisconnect()
                        }
                        else -> Unit
                    }
                }
                lifecycleOwner.lifecycle.addObserver(observer)
                onDispose {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    lifecycleOwner.lifecycle.removeObserver(observer)
                }
            }

            LaunchedEffect(uiState.keepScreenOn) {
                if (uiState.keepScreenOn) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }

            VectorGlowTheme {
                val pagerState = rememberPagerState(pageCount = { 5 })
                val coroutineScope = rememberCoroutineScope()

                LaunchedEffect(pagerState.currentPage) {
                    viewModel.onPageChanged(pagerState.currentPage)
                }

                AppScaffold(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(NightPalette.Black),
                ) {
                    HorizontalPagerScaffold(
                        pagerState = pagerState,
                        pageIndicator = {
                            HorizontalPageIndicator(pagerState = pagerState)
                        },
                    ) {
                        HorizontalPager(
                            state = pagerState,
                            modifier = Modifier.fillMaxSize(),
                        ) { page ->
                            when (page) {
                                0 -> AimingScreen(
                                    uiState = uiState,
                                    onToggleAnchor = viewModel::setActiveAnchor,
                                    onCenterTap = viewModel::onAimingScreenTap,
                                    onSelectDemoBulb = viewModel::setDemoAimAngle,
                                    onAdjustBrightness = viewModel::nudgeDemoPitch,
                                    onTogglePower = viewModel::toggleLightPower,
                                    onOpenCalibration = {
                                        coroutineScope.launch {
                                            pagerState.animateScrollToPage(3)
                                        }
                                    },
                                )
                                1 -> PaletteScreen(
                                    uiState = uiState,
                                    isPageActive = pagerState.currentPage == 1,
                                    onRotateDelta = viewModel::rotatePaletteByDelta,
                                    onToggleAnchor = viewModel::setActiveAnchor,
                                    onTogglePinMode = viewModel::togglePalettePinMode,
                                    onSelectTarget = viewModel::selectPaletteTarget,
                                    onCycleScenePreset = viewModel::selectScenePreset,
                                    onBeforeVoiceLaunch = viewModel::notifyVoiceLaunchFeedback,
                                    onVoiceTranscript = viewModel::generateMoodFromTranscript,
                                    onVoiceUnavailable = viewModel::onVoiceRecognitionUnavailable,
                                )
                                2 -> BulbMapperScreen(
                                    uiState = uiState,
                                    onToggleAnchor = viewModel::setActiveAnchor,
                                    onPulseBulb = viewModel::pulseBulb,
                                    onZoneCrossedHaptic = viewModel::onMapperZoneCrossed,
                                    onSaveLayout = viewModel::saveMappedLayout,
                                )
                                3 -> CalibrationScreen(
                                    uiState = uiState,
                                    hasBlePermissions = hasBlePermissions,
                                    onSelectAnchor = viewModel::setActiveAnchor,
                                    onSelectAxis = viewModel::setForearmAxis,
                                    onSelectTarget = viewModel::selectCalibrationTarget,
                                    onPulseIdentify = viewModel::pulseSelectedCalibrationBulb,
                                    onPulseDevice = viewModel::pulseBulb,
                                    onCalibrateTwoSeconds = viewModel::startTwoSecondCalibration,
                                    onToggleBleTransport = viewModel::setTransportMode,
                                    onRequestBlePermissions = {
                                        permissionLauncher.launch(BleLightController.requiredRuntimePermissions())
                                    },
                                    onToggleBleScan = {
                                        if (uiState.isScanningBle) viewModel.stopBleScan() else viewModel.startBleScan()
                                    },
                                    onBondDevice = viewModel::bondBleDevice,
                                )
                                else -> AnimationScreen(
                                    uiState = uiState,
                                    isPageActive = pagerState.currentPage == 4,
                                    onSelectMode = viewModel::setAnimationMode,
                                    onTogglePlay = viewModel::toggleAnimationRunning,
                                    onCycleTimer = viewModel::setAutoStopMinutes,
                                    onRotaryScrub = viewModel::adjustAnimationRotary,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    private fun checkBlePermissions(context: android.content.Context): Boolean {
        return BleLightController.requiredRuntimePermissions().all { permission ->
            ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
        }
    }
}
