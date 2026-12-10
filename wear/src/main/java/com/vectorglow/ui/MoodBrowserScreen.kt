package com.vectorglow.ui

import android.app.Activity
import android.content.Intent
import android.speech.RecognizerIntent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.hierarchicalFocusGroup
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnItemScope
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.foundation.requestFocusOnHierarchyActive
import androidx.wear.compose.foundation.rotary.RotaryScrollableDefaults
import androidx.wear.compose.foundation.rotary.rotaryScrollable
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.ProgressIndicatorDefaults
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TimeText
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import com.vectorglow.data.model.MoodScene
import com.vectorglow.data.remote.MoodGenerationPhase
import com.vectorglow.data.remote.MoodSearchMatch
import com.vectorglow.domain.animation.RgbColor
import com.vectorglow.ui.theme.NightPalette
import kotlin.math.roundToInt
import kotlinx.coroutines.yield

private val TealAccent = Color(0xFF2DD4BF)
private val TealSurface = Color(0xFF0E2930)

/**
 * Screen 2: **Mood Selector / Browser**
 *
 * Dedicated `HorizontalPager` page adjacent to `PaletteScreen`, using Wear Compose Material 3
 * `ScreenScaffold` + `TransformingLazyColumn` with isolated rotary/bezel scroll focus, OLED
 * color-bar pills with centered fade-out scrim, and a 3 o'clock voice search button driving
 * [MoodBrowserSearchState].
 */
@Composable
fun MoodBrowserScreen(
    uiState: VectorGlowUiState,
    isPageActive: Boolean,
    onSelectMood: (MoodScene) -> Unit,
    onBeforeVoiceSearchLaunch: () -> Unit,
    onVoiceSearchTranscript: (String) -> Unit,
    onVoiceSearchCancelled: () -> Unit,
    onVoiceUnavailable: () -> Unit,
    onConfirmSearchMatch: (MoodSearchMatch) -> Unit,
    onCancelSearch: () -> Unit,
    onGenerateFromSearch: (String) -> Unit,
) {
    val searchState = uiState.moodBrowserSearchState
    val isShowingMatches = searchState is MoodBrowserSearchState.ShowingMatches
    val isNoStrongMatch = searchState is MoodBrowserSearchState.NoStrongMatch
    val isOverlayActive = isShowingMatches || isNoStrongMatch
    val isSearching = searchState is MoodBrowserSearchState.Searching
    val isGenerating = uiState.moodGenerationPhase == MoodGenerationPhase.PAINTING ||
        uiState.moodGenerationPhase == MoodGenerationPhase.MIXING

    val browseListState = rememberTransformingLazyColumnState()
    val matchListState = rememberTransformingLazyColumnState()
    val noMatchScrollState = rememberScrollState()
    val browseFocusRequester = remember { FocusRequester() }
    val matchFocusRequester = remember { FocusRequester() }
    val noMatchFocusRequester = remember { FocusRequester() }

    val speechLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val matches = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            val transcript = matches?.firstOrNull()?.trim()
            if (!transcript.isNullOrBlank()) {
                onVoiceSearchTranscript(transcript)
            } else {
                onVoiceSearchCancelled()
            }
        } else {
            onVoiceSearchCancelled()
        }
    }

    BackHandler(enabled = isPageActive && isOverlayActive) {
        onCancelSearch()
    }

    val savedScenes = uiState.settings.savedScenes
    val isBrowseEmpty = savedScenes.isEmpty()
    val noMatchTranscript = (searchState as? MoodBrowserSearchState.NoStrongMatch)?.transcript

    LaunchedEffect(isPageActive, isShowingMatches, isNoStrongMatch, isBrowseEmpty, noMatchTranscript) {
        if (!isPageActive) return@LaunchedEffect
        yield()
        when {
            isShowingMatches -> {
                runCatching { matchListState.scrollToItem(0) }
                runCatching { matchFocusRequester.requestFocus() }
            }
            isNoStrongMatch -> {
                runCatching { noMatchScrollState.scrollTo(0) }
                runCatching { noMatchFocusRequester.requestFocus() }
            }
            else -> {
                runCatching { browseFocusRequester.requestFocus() }
            }
        }
    }

    val transformationSpec = rememberTransformationSpec()
    val layoutDirection = LocalLayoutDirection.current

    ScreenScaffold(
        scrollState = if (isShowingMatches) matchListState else browseListState,
        timeText = { TimeText() },
        // Disable right-edge ScrollIndicator so it never overlaps the 3 o'clock mic button.
        scrollIndicator = {},
        modifier = Modifier
            .fillMaxSize()
            .background(NightPalette.Black),
    ) { scaffoldPadding ->
        val startPad = scaffoldPadding.calculateStartPadding(layoutDirection).coerceAtLeast(10.dp)
        val endPad = scaffoldPadding.calculateEndPadding(layoutDirection).coerceAtLeast(10.dp)
        val topPad = scaffoldPadding.calculateTopPadding()
        val bottomPad = scaffoldPadding.calculateBottomPadding()

        val browseContentPadding = PaddingValues(
            start = startPad,
            end = endPad,
            top = topPad + 6.dp,
            bottom = bottomPad + 12.dp,
        )
        val pickerContentPadding = PaddingValues(
            start = startPad,
            end = endPad,
            top = topPad + 10.dp,
            bottom = bottomPad + 12.dp,
        )

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(NightPalette.Black),
        ) {
            // Main persisted mood list (or clean empty state)
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .hierarchicalFocusGroup(active = isPageActive && !isOverlayActive),
            ) {
                if (savedScenes.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .requestFocusOnHierarchyActive()
                            .focusRequester(browseFocusRequester)
                            .focusable()
                            .onRotaryScrollEvent { isPageActive && !isOverlayActive }
                            .padding(start = 24.dp, end = 48.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = "No saved moods",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Color.White,
                                textAlign = TextAlign.Center,
                            )
                            Text(
                                text = "Use mic to search or paint",
                                fontSize = 10.sp,
                                color = NightPalette.DimText,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                } else {
                    TransformingLazyColumn(
                        state = browseListState,
                        contentPadding = browseContentPadding,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        userScrollEnabled = !isOverlayActive,
                        rotaryScrollableBehavior = null,
                        modifier = Modifier
                            .fillMaxSize()
                            .requestFocusOnHierarchyActive()
                            .rotaryScrollable(
                                behavior = RotaryScrollableDefaults.behavior(
                                    scrollableState = browseListState,
                                    hapticFeedbackEnabled = true,
                                ),
                                focusRequester = browseFocusRequester,
                            ),
                    ) {
                        items(
                            items = savedScenes,
                            key = { it.id },
                        ) { scene ->
                            val isActive = scene.id == uiState.activeMoodId
                            MoodPillRow(
                                scene = scene,
                                isActive = isActive,
                                matchSimilarity = null,
                                asymmetricEndPadding = true,
                                transformationSpec = transformationSpec,
                                onClick = { onSelectMood(scene) },
                            )
                        }
                    }
                }
            }

            // Compact top generation / sync status banner when painting/mixing/error on this screen
            val topBannerText = when (uiState.moodGenerationPhase) {
                MoodGenerationPhase.PAINTING -> "Painting..."
                MoodGenerationPhase.MIXING -> "Mixing..."
                MoodGenerationPhase.ERROR -> uiState.moodGenerationMessage
                else -> null
            }
            if (topBannerText != null && !isOverlayActive) {
                val isErr = uiState.moodGenerationPhase == MoodGenerationPhase.ERROR
                Text(
                    text = topBannerText,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Medium,
                    color = if (isErr) Color(0xFFFCA5A5) else TealAccent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = topPad + 2.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xDE101216))
                        .border(
                            width = 1.dp,
                            color = if (isErr) NightPalette.EmberRed.copy(alpha = 0.65f) else TealAccent.copy(alpha = 0.45f),
                            shape = RoundedCornerShape(10.dp),
                        )
                        .padding(horizontal = 10.dp, vertical = 3.dp),
                )
            }

            // 3 o'clock (40.dp) floating speech search button (visible in Idle & Searching; hidden on ShowingMatches / NoStrongMatch)
            if (searchState.isSpeechButtonVisible) {
                SpeechSearchFloatingButton(
                    isBusy = isSearching || isGenerating,
                    onClick = {
                        onBeforeVoiceSearchLaunch()
                        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                            putExtra(
                                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
                            )
                            putExtra(RecognizerIntent.EXTRA_PROMPT, "Search or paint mood")
                        }
                        runCatching { speechLauncher.launch(intent) }
                            .onFailure { onVoiceUnavailable() }
                    },
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .padding(end = 4.dp),
                )
            }

            // Focused Strong-Match Picker Overlay (replaces 3 o'clock speech button)
            if (searchState is MoodBrowserSearchState.ShowingMatches) {
                val blockingInteraction = remember { MutableInteractionSource() }
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0xE6000000))
                        .focusProperties { canFocus = false }
                        .clickable(
                            interactionSource = blockingInteraction,
                            indication = null,
                            onClick = {},
                        )
                        .hierarchicalFocusGroup(active = isPageActive && isShowingMatches),
                ) {
                    TransformingLazyColumn(
                        state = matchListState,
                        contentPadding = pickerContentPadding,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        rotaryScrollableBehavior = null,
                        modifier = Modifier
                            .fillMaxSize()
                            .requestFocusOnHierarchyActive()
                            .rotaryScrollable(
                                behavior = RotaryScrollableDefaults.behavior(
                                    scrollableState = matchListState,
                                    hapticFeedbackEnabled = true,
                                ),
                                focusRequester = matchFocusRequester,
                            ),
                    ) {
                        item(key = "matches_header") {
                            Text(
                                text = "\"${searchState.transcript}\"",
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Medium,
                                color = TealAccent.copy(alpha = 0.90f),
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 2.dp),
                            )
                        }

                        items(
                            items = searchState.matches,
                            key = { "match_${it.scene.id}" },
                        ) { match ->
                            MoodPillRow(
                                scene = match.scene,
                                isActive = match.scene.id == uiState.activeMoodId,
                                matchSimilarity = match.similarity,
                                asymmetricEndPadding = false,
                                transformationSpec = transformationSpec,
                                onClick = { onConfirmSearchMatch(match) },
                            )
                        }

                        item(key = "matches_generate_new") {
                            ActionPillButton(
                                label = "+ Generate new",
                                containerColor = TealSurface,
                                borderColor = TealAccent,
                                textColor = Color.White,
                                enabled = !isGenerating,
                                onClick = { onGenerateFromSearch(searchState.transcript) },
                            )
                        }

                        item(key = "matches_cancel") {
                            ActionPillButton(
                                label = "Cancel",
                                containerColor = Color(0xFF18181B),
                                borderColor = Color.White.copy(alpha = 0.18f),
                                textColor = NightPalette.DimText,
                                enabled = true,
                                onClick = onCancelSearch,
                            )
                        }
                    }
                }
            }

            // Tap-to-confirm fallback overlay when 0 strong matches or backend unreachable / 503 / timeout
            if (searchState is MoodBrowserSearchState.NoStrongMatch) {
                val blockingInteraction = remember { MutableInteractionSource() }
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0xE6000000))
                        .focusProperties { canFocus = false }
                        .clickable(
                            interactionSource = blockingInteraction,
                            indication = null,
                            onClick = {},
                        )
                        .hierarchicalFocusGroup(active = isPageActive && isNoStrongMatch),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .requestFocusOnHierarchyActive()
                            .rotaryScrollable(
                                behavior = RotaryScrollableDefaults.behavior(
                                    scrollableState = noMatchScrollState,
                                    hapticFeedbackEnabled = true,
                                ),
                                focusRequester = noMatchFocusRequester,
                            )
                            .verticalScroll(noMatchScrollState)
                            .padding(
                                start = startPad + 8.dp,
                                end = endPad + 8.dp,
                                top = topPad + 8.dp,
                                bottom = bottomPad + 12.dp,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            if (searchState.isOffline || uiState.browserServerOfflineBanner != null) {
                                Text(
                                    text = uiState.browserServerOfflineBanner ?: "Server offline",
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Color(0xFFFCA5A5),
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(Color(0x33EF4444))
                                        .padding(horizontal = 10.dp, vertical = 3.dp),
                                )
                            } else {
                                Text(
                                    text = "No strong match",
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = NightPalette.DimText,
                                )
                            }

                            ActionPillButton(
                                label = "+ Generate \"${searchState.transcript}\"",
                                containerColor = TealSurface,
                                borderColor = TealAccent,
                                textColor = Color.White,
                                enabled = !isGenerating,
                                maxLines = 2,
                                onClick = { onGenerateFromSearch(searchState.transcript) },
                            )

                            ActionPillButton(
                                label = "Cancel",
                                containerColor = Color(0xFF18181B),
                                borderColor = Color.White.copy(alpha = 0.18f),
                                textColor = NightPalette.DimText,
                                enabled = true,
                                onClick = onCancelSearch,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TransformingLazyColumnItemScope.MoodPillRow(
    scene: MoodScene,
    isActive: Boolean,
    matchSimilarity: Float?,
    asymmetricEndPadding: Boolean,
    transformationSpec: androidx.wear.compose.material3.lazy.TransformationSpec,
    onClick: () -> Unit,
) {
    val transformation = remember(this, transformationSpec) {
        SurfaceTransformation(transformationSpec)
    }
    val barColors = remember(
        scene.id,
        scene.wirePaletteHex,
        scene.paletteHex,
        scene.zoneAssignments,
        scene.assignments,
    ) {
        MoodColorBarHelper.resolveBarHexes(scene).map { hex ->
            Color(RgbColor.fromHex(hex).toArgbInt())
        }
    }

    val density = LocalDensity.current
    var pillWidthPx by remember { mutableFloatStateOf(0f) }
    var textWidthPx by remember { mutableFloatStateOf(0f) }

    val startInsetPx = with(density) { 24.dp.toPx() }
    val endInsetPx = with(density) { (if (asymmetricEndPadding) 44.dp else 24.dp).toPx() }
    val textPadPx = with(density) { 10.dp.toPx() }
    val featherPx = with(density) { 24.dp.toPx() }

    val scrimStops = remember(
        pillWidthPx,
        textWidthPx,
        asymmetricEndPadding,
    ) {
        val centerFrac = if (pillWidthPx > 0f && asymmetricEndPadding) {
            ((startInsetPx + (pillWidthPx - startInsetPx - endInsetPx) * 0.5f) / pillWidthPx)
                .coerceIn(0.40f, 0.52f)
        } else {
            0.5f
        }
        val halfWidthFrac = if (pillWidthPx > 0f && textWidthPx > 0f) {
            ((textWidthPx * 0.5f + textPadPx) / pillWidthPx)
        } else {
            0.20f
        }
        val featherFrac = if (pillWidthPx > 0f) {
            (featherPx / pillWidthPx)
        } else {
            0.14f
        }
        MoodScrimMath.buildHorizontalScrimStops(
            centerFraction = centerFrac,
            textHalfWidthFraction = halfWidthFrac,
            featherFraction = featherFrac,
        ).map { (pos, alpha) ->
            pos to Color.Black.copy(alpha = alpha)
        }.toTypedArray()
    }

    val pillShape = RoundedCornerShape(26.dp)
    val borderWidth = if (isActive) 1.5.dp else 1.dp
    val borderColor = if (isActive) Color.White.copy(alpha = 0.95f) else Color.White.copy(alpha = 0.14f)

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .transformedHeight(this, transformationSpec)
            .graphicsLayer { with(transformation) { applyContainerTransformation() } }
            .height(52.dp)
            .clip(pillShape)
            .onSizeChanged { size -> pillWidthPx = size.width.toFloat() }
            .background(Brush.horizontalGradient(colors = barColors))
            .background(Brush.horizontalGradient(colorStops = scrimStops))
            .border(width = borderWidth, color = borderColor, shape = pillShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            modifier = Modifier
                .fillMaxWidth()
                .graphicsLayer { with(transformation) { applyContentTransformation() } }
                .padding(
                    start = 24.dp,
                    end = if (asymmetricEndPadding) 44.dp else 24.dp,
                    top = if (matchSimilarity != null) 2.dp else 4.dp,
                    bottom = if (matchSimilarity != null) 2.dp else 4.dp,
                ),
        ) {
            Text(
                text = scene.title,
                fontSize = 12.sp,
                lineHeight = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                onTextLayout = { layout ->
                    val widestLine = (0 until layout.lineCount)
                        .maxOfOrNull { idx -> layout.getLineRight(idx) - layout.getLineLeft(idx) }
                        ?: 0f
                    if (widestLine > 0f) {
                        textWidthPx = widestLine
                    }
                },
            )
            if (matchSimilarity != null) {
                Spacer(modifier = Modifier.height(1.dp))
                Text(
                    text = "${(matchSimilarity * 100f).roundToInt().coerceIn(0, 100)}%",
                    fontSize = 9.sp,
                    lineHeight = 10.sp,
                    fontWeight = FontWeight.Medium,
                    color = TealAccent.copy(alpha = 0.92f),
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun ActionPillButton(
    label: String,
    containerColor: Color,
    borderColor: Color,
    textColor: Color,
    enabled: Boolean,
    maxLines: Int = 1,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(22.dp)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .clip(shape)
            .background(containerColor)
            .border(width = 1.dp, color = borderColor, shape = shape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 9.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            fontSize = 11.sp,
            lineHeight = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = if (enabled) textColor else textColor.copy(alpha = 0.5f),
            textAlign = TextAlign.Center,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SpeechSearchFloatingButton(
    isBusy: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .size(40.dp)
            .clip(CircleShape)
            .background(Color(0xD90A0A0A))
            .border(
                width = 1.5.dp,
                color = if (isBusy) TealAccent.copy(alpha = 0.45f) else TealAccent,
                shape = CircleShape,
            )
            .clickable(enabled = !isBusy, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (isBusy) {
            CircularProgressIndicator(
                modifier = Modifier.size(22.dp),
                colors = ProgressIndicatorDefaults.colors(
                    indicatorColor = TealAccent,
                    trackColor = Color.White.copy(alpha = 0.14f),
                ),
                strokeWidth = 2.2.dp,
            )
        } else {
            Canvas(modifier = Modifier.size(18.dp)) {
                val w = size.width
                val h = size.height
                val stroke = 1.6.dp.toPx()
                val glyphColor = Color.White
                drawRoundRect(
                    color = glyphColor,
                    topLeft = Offset(w * 0.34f, h * 0.12f),
                    size = Size(w * 0.32f, h * 0.46f),
                    cornerRadius = CornerRadius(w * 0.16f, w * 0.16f),
                )
                drawArc(
                    color = glyphColor,
                    startAngle = 0f,
                    sweepAngle = 180f,
                    useCenter = false,
                    topLeft = Offset(w * 0.22f, h * 0.28f),
                    size = Size(w * 0.56f, h * 0.44f),
                    style = Stroke(width = stroke, cap = StrokeCap.Round),
                )
                drawLine(
                    color = glyphColor,
                    start = Offset(w * 0.5f, h * 0.72f),
                    end = Offset(w * 0.5f, h * 0.88f),
                    strokeWidth = stroke,
                    cap = StrokeCap.Round,
                )
                drawLine(
                    color = glyphColor,
                    start = Offset(w * 0.34f, h * 0.88f),
                    end = Offset(w * 0.66f, h * 0.88f),
                    strokeWidth = stroke,
                    cap = StrokeCap.Round,
                )
            }
        }
    }
}
