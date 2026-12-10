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
import androidx.compose.runtime.saveable.rememberSaveable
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
import com.vectorglow.ui.BleScanScreen
import com.vectorglow.ui.BulbMapperScreen
import com.vectorglow.ui.GestureCalibrationScreen
import com.vectorglow.ui.MoodBrowserScreen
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

            val initialPage = remember { viewModel.determineStartupPage() }
            val pagerState = rememberPagerState(
                initialPage = initialPage,
                pageCount = { VectorGlowViewModel.PAGE_COUNT },
            )
            val coroutineScope = rememberCoroutineScope()
            var hasRequestedStartupPermissions by rememberSaveable { mutableStateOf(false) }

            val permissionLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.RequestMultiplePermissions(),
            ) { results ->
                hasBlePermissions = results.values.all { it }
                if (hasBlePermissions) {
                    viewModel.onBlePermissionsGranted()
                    if (pagerState.currentPage == VectorGlowViewModel.PAGE_BLE_SCAN &&
                        viewModel.hasBondedBulbs()
                    ) {
                        coroutineScope.launch {
                            pagerState.animateScrollToPage(VectorGlowViewModel.PAGE_PALETTE)
                        }
                    }
                }
            }

            LaunchedEffect(Unit) {
                if (!hasBlePermissions && !hasRequestedStartupPermissions) {
                    hasRequestedStartupPermissions = true
                    permissionLauncher.launch(BleLightController.requiredRuntimePermissions())
                }
            }

            LaunchedEffect(hasBlePermissions) {
                if (hasBlePermissions && !viewModel.hasBondedBulbs() && !viewModel.uiState.value.isScanningBle) {
                    viewModel.startBleScan()
                }
            }

            LaunchedEffect(uiState.startupRedirectToScan) {
                if (uiState.startupRedirectToScan) {
                    viewModel.consumeStartupRedirectToScan()
                    if (pagerState.currentPage == VectorGlowViewModel.PAGE_PALETTE &&
                        !pagerState.isScrollInProgress
                    ) {
                        pagerState.animateScrollToPage(VectorGlowViewModel.PAGE_BLE_SCAN)
                    }
                }
            }

            DisposableEffect(lifecycleOwner) {
                val observer = LifecycleEventObserver { _, event ->
                    when (event) {
                        Lifecycle.Event.ON_START -> {
                            hasBlePermissions = checkBlePermissions(context)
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
                                VectorGlowViewModel.PAGE_AIMING -> AimingScreen(
                                    uiState = uiState,
                                    onCenterTap = viewModel::onAimingScreenTap,
                                )
                                VectorGlowViewModel.PAGE_PALETTE -> PaletteScreen(
                                    uiState = uiState,
                                    isPageActive = pagerState.currentPage == VectorGlowViewModel.PAGE_PALETTE,
                                    onRotateDelta = viewModel::rotatePaletteByDelta,
                                    onTogglePinMode = viewModel::togglePalettePinMode,
                                    onSelectTarget = viewModel::selectPaletteTarget,
                                    onCycleScenePreset = viewModel::selectScenePreset,
                                    onBeforeVoiceLaunch = viewModel::notifyVoiceLaunchFeedback,
                                    onVoiceTranscript = viewModel::generateMoodFromTranscript,
                                    onVoiceUnavailable = viewModel::onVoiceRecognitionUnavailable,
                                    onBrightnessHoldStart = { viewModel.onBrightnessHoldStart(scene = null) },
                                    onBrightnessHoldUpdate = viewModel::onBrightnessHoldUpdate,
                                    onBrightnessHoldEnd = viewModel::onBrightnessHoldEnd,
                                )
                                VectorGlowViewModel.PAGE_MOOD_BROWSER -> MoodBrowserScreen(
                                    uiState = uiState,
                                    isPageActive = pagerState.currentPage == VectorGlowViewModel.PAGE_MOOD_BROWSER,
                                    onSelectMood = viewModel::selectScenePreset,
                                    onBeforeVoiceSearchLaunch = viewModel::onBrowserVoiceLaunch,
                                    onVoiceSearchTranscript = viewModel::searchBrowserMoods,
                                    onVoiceSearchCancelled = viewModel::onBrowserVoiceCancelled,
                                    onVoiceUnavailable = viewModel::onBrowserVoiceUnavailable,
                                    onConfirmSearchMatch = viewModel::confirmBrowserSearchMatch,
                                    onCancelSearch = viewModel::cancelBrowserSearch,
                                    onGenerateFromSearch = viewModel::generateFromBrowserSearch,
                                    onBrightnessHoldStart = { scene -> viewModel.onBrightnessHoldStart(scene = scene) },
                                    onBrightnessHoldUpdate = viewModel::onBrightnessHoldUpdate,
                                    onBrightnessHoldEnd = viewModel::onBrightnessHoldEnd,
                                )
                                VectorGlowViewModel.PAGE_BULB_MAPPER -> BulbMapperScreen(
                                    uiState = uiState,
                                    onPulseBulb = viewModel::pulseBulb,
                                    onZoneCrossedHaptic = viewModel::onMapperZoneCrossed,
                                    onSaveLayout = viewModel::saveMappedLayout,
                                )
                                VectorGlowViewModel.PAGE_CALIBRATION -> GestureCalibrationScreen(
                                    uiState = uiState,
                                    onSelectZone = viewModel::selectCalibrationZone,
                                    onPulseZone = viewModel::pulseSelectedCalibrationZone,
                                    onRequestCalibration = viewModel::requestCalibrationConfirmation,
                                    onConfirmCalibration = viewModel::confirmAndStartCalibration,
                                    onCancelCalibration = viewModel::cancelCalibration,
                                )
                                else -> BleScanScreen(
                                    uiState = uiState,
                                    isPageActive = pagerState.currentPage == VectorGlowViewModel.PAGE_BLE_SCAN,
                                    hasBlePermissions = hasBlePermissions,
                                    onRequestBlePermissions = {
                                        permissionLauncher.launch(BleLightController.requiredRuntimePermissions())
                                    },
                                    onToggleBleScan = {
                                        if (uiState.isScanningBle) viewModel.stopBleScan() else viewModel.startBleScan()
                                    },
                                    onBondDevice = viewModel::bondBleDevice,
                                    onConnectDevice = viewModel::connectBleDevice,
                                    onPulseDevice = viewModel::pulseBulb,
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
