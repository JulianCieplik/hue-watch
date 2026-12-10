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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.ScrollInfoProvider
import androidx.wear.compose.foundation.hierarchicalFocusGroup
import androidx.wear.compose.foundation.lazy.AutoCenteringParams
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnItemScope
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.foundation.requestFocusOnHierarchyActive
import androidx.wear.compose.foundation.rotary.RotaryScrollableDefaults
import androidx.wear.compose.foundation.rotary.rotaryScrollable
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.LocalTextStyle
import androidx.wear.compose.material3.ProgressIndicatorDefaults
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TimeText
import androidx.wear.compose.material3.lazy.TransformationSpec
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import com.vectorglow.data.model.MoodScene
import com.vectorglow.data.remote.MoodGenerationPhase
import com.vectorglow.data.remote.MoodSearchMatch
import com.vectorglow.data.storage.SceneSyncReconciler
import com.vectorglow.domain.animation.RgbColor
import com.vectorglow.ui.theme.NightPalette
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.yield

private val TealAccent = Color(0xFF2DD4BF)

internal sealed interface MoodListSlot {
    data class Mood(val scene: MoodScene, val sceneIndex: Int) : MoodListSlot
    data object SentinelDot : MoodListSlot
}

/**
 * Pure circular list indexing and entry-centering helpers for [MoodBrowserScreen].
 *
 * When `scenes.size >= 4`, the list loops seamlessly using a virtual cycle of `scenes.size + 1`,
 * where the final slot (`slotInCycle == scenes.size`) is a non-clickable [MoodListSlot.SentinelDot].
 */
internal object MoodBrowserListMath {
    const val CIRCULAR_MIN_SCENES = 4
    const val VIRTUAL_LOOP_CYCLES = 2_000

    fun isCircular(sceneCount: Int): Boolean = sceneCount >= CIRCULAR_MIN_SCENES

    fun cycleLength(sceneCount: Int): Int =
        if (isCircular(sceneCount)) sceneCount + 1 else sceneCount

    fun totalItemCount(sceneCount: Int): Int = when {
        sceneCount <= 0 -> 0
        isCircular(sceneCount) -> cycleLength(sceneCount) * VIRTUAL_LOOP_CYCLES
        else -> sceneCount
    }

    fun middleCycleStart(sceneCount: Int): Int =
        if (isCircular(sceneCount)) (VIRTUAL_LOOP_CYCLES / 2) * cycleLength(sceneCount) else 0

    fun slotAt(scenes: List<MoodScene>, virtualIndex: Int): MoodListSlot? {
        if (scenes.isEmpty() || virtualIndex < 0) return null
        if (!isCircular(scenes.size)) {
            val scene = scenes.getOrNull(virtualIndex) ?: return null
            return MoodListSlot.Mood(scene = scene, sceneIndex = virtualIndex)
        }
        val cycleLen = cycleLength(scenes.size)
        val slotInCycle = virtualIndex % cycleLen
        return if (slotInCycle < scenes.size) {
            MoodListSlot.Mood(scene = scenes[slotInCycle], sceneIndex = slotInCycle)
        } else {
            MoodListSlot.SentinelDot
        }
    }

    fun itemKey(scenes: List<MoodScene>, virtualIndex: Int): Any {
        if (!isCircular(scenes.size)) {
            return scenes[virtualIndex].id
        }
        val cycleLen = cycleLength(scenes.size)
        val cycleIndex = virtualIndex / cycleLen
        val slotInCycle = virtualIndex % cycleLen
        return if (slotInCycle < scenes.size) {
            "loop_${cycleIndex}_${scenes[slotInCycle].id}"
        } else {
            "loop_sentinel_$cycleIndex"
        }
    }

    fun resolveEntryScrollIndex(
        scenes: List<MoodScene>,
        activeMoodId: String?,
    ): Int? {
        if (scenes.isEmpty()) return null
        val activeIndex = activeMoodId?.let { id ->
            scenes.indexOfFirst { it.id == id }
        } ?: -1
        return if (isCircular(scenes.size)) {
            val base = middleCycleStart(scenes.size)
            if (activeIndex >= 0) base + activeIndex else base
        } else {
            if (activeIndex >= 0) activeIndex else null
        }
    }
}

internal sealed interface SearchPickerEntry {
    data class Match(val match: MoodSearchMatch) : SearchPickerEntry
    data class CreateMood(val transcript: String) : SearchPickerEntry
    data object ReturnToBrowser : SearchPickerEntry
}

internal sealed interface SearchPickerSlot {
    data class Entry(val entry: SearchPickerEntry) : SearchPickerSlot
    data object SentinelDot : SearchPickerSlot
}

/**
 * Pure circular list indexing and initial centering helpers for the search results overlay.
 *
 * Mirrors [MoodBrowserListMath]: loops seamlessly with an `(entryCount + 1)` virtual cycle
 * (trailing [SearchPickerSlot.SentinelDot]) when combined items >= 4, and stays non-looping
 * when < 4 so duplicates never appear on screen simultaneously.
 */
internal object SearchPickerMath {
    const val CIRCULAR_MIN_ITEMS = MoodBrowserListMath.CIRCULAR_MIN_SCENES
    const val VIRTUAL_LOOP_CYCLES = MoodBrowserListMath.VIRTUAL_LOOP_CYCLES

    fun buildEntries(searchState: MoodBrowserSearchState): List<SearchPickerEntry> = when (searchState) {
        is MoodBrowserSearchState.ShowingMatches ->
            searchState.matches.map { SearchPickerEntry.Match(it) } +
                SearchPickerEntry.CreateMood(searchState.transcript) +
                SearchPickerEntry.ReturnToBrowser
        is MoodBrowserSearchState.NoStrongMatch ->
            listOf(
                SearchPickerEntry.CreateMood(searchState.transcript),
                SearchPickerEntry.ReturnToBrowser,
            ) + searchState.fallbackMatches.map { SearchPickerEntry.Match(it) }
        else -> emptyList()
    }

    fun isCircular(entryCount: Int): Boolean = entryCount >= CIRCULAR_MIN_ITEMS

    fun cycleLength(entryCount: Int): Int =
        if (isCircular(entryCount)) entryCount + 1 else entryCount

    fun totalItemCount(entryCount: Int): Int = when {
        entryCount <= 0 -> 0
        isCircular(entryCount) -> cycleLength(entryCount) * VIRTUAL_LOOP_CYCLES
        else -> entryCount
    }

    fun middleCycleStart(entryCount: Int): Int =
        if (isCircular(entryCount)) (VIRTUAL_LOOP_CYCLES / 2) * cycleLength(entryCount) else 0

    fun initialCenterIndex(entries: List<SearchPickerEntry>): Int =
        if (isCircular(entries.size)) middleCycleStart(entries.size) else 0

    fun slotAt(entries: List<SearchPickerEntry>, virtualIndex: Int): SearchPickerSlot? {
        if (entries.isEmpty() || virtualIndex < 0) return null
        if (!isCircular(entries.size)) {
            return entries.getOrNull(virtualIndex)?.let { SearchPickerSlot.Entry(it) }
        }
        val cycleLen = cycleLength(entries.size)
        val slotInCycle = virtualIndex % cycleLen
        return if (slotInCycle < entries.size) {
            SearchPickerSlot.Entry(entries[slotInCycle])
        } else {
            SearchPickerSlot.SentinelDot
        }
    }

    fun itemKey(entries: List<SearchPickerEntry>, virtualIndex: Int): Any {
        if (!isCircular(entries.size)) {
            return when (val entry = entries[virtualIndex]) {
                is SearchPickerEntry.Match -> "picker_match_${entry.match.scene.id}"
                is SearchPickerEntry.CreateMood -> "picker_create_mood"
                SearchPickerEntry.ReturnToBrowser -> "picker_return"
            }
        }
        val cycleLen = cycleLength(entries.size)
        val cycleIndex = virtualIndex / cycleLen
        val slotInCycle = virtualIndex % cycleLen
        return if (slotInCycle < entries.size) {
            when (val entry = entries[slotInCycle]) {
                is SearchPickerEntry.Match -> "picker_loop_${cycleIndex}_match_${entry.match.scene.id}"
                is SearchPickerEntry.CreateMood -> "picker_loop_${cycleIndex}_create_mood"
                SearchPickerEntry.ReturnToBrowser -> "picker_loop_${cycleIndex}_return"
            }
        } else {
            "picker_loop_${cycleIndex}_sentinel"
        }
    }
}

/**
 * Screen 2: **Mood Selector / Browser**
 *
 * Dedicated `HorizontalPager` page adjacent to `PaletteScreen`, using Wear Compose Material 3
 * `ScreenScaffold` + `TransformingLazyColumn` with isolated rotary/bezel scroll focus, OLED
 * color-bar cards with bottom-up fade and shadowed bottom-left titles, seamless circular scroll + sentinel dot for 4+ moods,
 * active-mood centering on entry, and a 3 o'clock voice search button driving [MoodBrowserSearchState].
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
    onBrightnessHoldStart: (MoodScene) -> Float = { 0.5f },
    onBrightnessHoldUpdate: (Float, Boolean) -> Unit = { _, _ -> },
    onBrightnessHoldEnd: (Float) -> Unit = {},
) {
    val searchState = uiState.moodBrowserSearchState
    val isShowingMatches = searchState is MoodBrowserSearchState.ShowingMatches
    val isNoStrongMatch = searchState is MoodBrowserSearchState.NoStrongMatch
    val isOverlayActive = isShowingMatches || isNoStrongMatch
    val isSearching = searchState is MoodBrowserSearchState.Searching
    val isGenerating = uiState.moodGenerationPhase == MoodGenerationPhase.PAINTING ||
        uiState.moodGenerationPhase == MoodGenerationPhase.MIXING

    val savedScenes = remember(uiState.settings.savedScenes) {
        SceneSyncReconciler.sortBrowseOrder(uiState.settings.savedScenes)
    }
    val initialAnchorIndex = remember {
        MoodBrowserListMath.resolveEntryScrollIndex(
            scenes = savedScenes,
            activeMoodId = uiState.activeMoodId,
        ) ?: -1
    }

    val browseListState = rememberTransformingLazyColumnState(
        initialAnchorItemIndex = initialAnchorIndex,
    )
    val matchListState = rememberScalingLazyListState(initialCenterItemIndex = 0)
    val browseFocusRequester = remember { FocusRequester() }
    val matchFocusRequester = remember { FocusRequester() }
    var pendingCenterOnEntry by remember { mutableStateOf(true) }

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

    BackHandler(enabled = searchState !is MoodBrowserSearchState.Idle) {
        onCancelSearch()
    }

    val isBrowseEmpty = savedScenes.isEmpty()
    val searchEntries = remember(searchState) {
        SearchPickerMath.buildEntries(searchState)
    }
    val searchOverlayKey = when (searchState) {
        is MoodBrowserSearchState.ShowingMatches ->
            "showing:${searchState.transcript}:${searchState.matches.map { it.scene.id }}"
        is MoodBrowserSearchState.NoStrongMatch ->
            "nomatch:${searchState.transcript}:${searchState.isOffline}:${searchState.fallbackMatches.map { it.scene.id }}"
        else -> null
    }

    LaunchedEffect(isPageActive) {
        if (!isPageActive) {
            pendingCenterOnEntry = true
        }
    }

    LaunchedEffect(
        isPageActive,
        isOverlayActive,
        savedScenes,
        uiState.activeMoodId,
    ) {
        if (!isPageActive || isOverlayActive || savedScenes.isEmpty()) return@LaunchedEffect
        if (pendingCenterOnEntry) {
            val targetIndex = MoodBrowserListMath.resolveEntryScrollIndex(
                scenes = savedScenes,
                activeMoodId = uiState.activeMoodId,
            )
            yield()
            if (targetIndex != null && !browseListState.isScrollInProgress) {
                runCatching { browseListState.scrollToItem(targetIndex, 0) }
            }
            pendingCenterOnEntry = false
        } else if (!browseListState.isScrollInProgress) {
            // Keep anchor safely inside the middle region if list cardinality crosses the 4-mood threshold
            // while already on the page, without disturbing manual scroll position.
            if (MoodBrowserListMath.isCircular(savedScenes.size)) {
                val cycleLen = MoodBrowserListMath.cycleLength(savedScenes.size)
                val anchor = browseListState.anchorItemIndex
                if (anchor in 0 until cycleLen) {
                    val relocated = MoodBrowserListMath.middleCycleStart(savedScenes.size) + anchor
                    yield()
                    if (!browseListState.isScrollInProgress) {
                        runCatching {
                            browseListState.scrollToItem(relocated, browseListState.anchorItemScrollOffset)
                        }
                    }
                }
            } else if (browseListState.anchorItemIndex >= savedScenes.size) {
                val fallback = MoodBrowserListMath.resolveEntryScrollIndex(
                    scenes = savedScenes,
                    activeMoodId = uiState.activeMoodId,
                ) ?: 0
                yield()
                if (!browseListState.isScrollInProgress) {
                    runCatching { browseListState.scrollToItem(fallback, 0) }
                }
            }
        }
    }

    LaunchedEffect(isPageActive, isOverlayActive, searchOverlayKey, isBrowseEmpty) {
        if (!isPageActive) return@LaunchedEffect
        yield()
        if (isOverlayActive) {
            val initialIndex = SearchPickerMath.initialCenterIndex(searchEntries)
            runCatching { matchListState.scrollToItem(initialIndex, 0) }
            runCatching { matchFocusRequester.requestFocus() }
        } else {
            runCatching { browseFocusRequester.requestFocus() }
        }
    }

    val transformationSpec = rememberTransformationSpec()
    val layoutDirection = LocalLayoutDirection.current
    val scaffoldScrollInfoProvider = remember(isOverlayActive, matchListState, browseListState) {
        if (isOverlayActive) ScrollInfoProvider(matchListState) else ScrollInfoProvider(browseListState)
    }

    ScreenScaffold(
        scrollInfoProvider = scaffoldScrollInfoProvider,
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
                        val totalItems = MoodBrowserListMath.totalItemCount(savedScenes.size)
                        items(
                            count = totalItems,
                            key = { index -> MoodBrowserListMath.itemKey(savedScenes, index) },
                            contentType = { index ->
                                when (MoodBrowserListMath.slotAt(savedScenes, index)) {
                                    is MoodListSlot.Mood -> "mood_pill"
                                    MoodListSlot.SentinelDot, null -> "mood_sentinel"
                                }
                            },
                        ) { index ->
                            when (val slot = MoodBrowserListMath.slotAt(savedScenes, index)) {
                                is MoodListSlot.Mood -> {
                                    val isActive = slot.scene.id == uiState.activeMoodId
                                    MoodPillRow(
                                        scene = slot.scene,
                                        isActive = isActive,
                                        matchSimilarity = null,
                                        asymmetricEndPadding = true,
                                        transformationSpec = transformationSpec,
                                        activeRamp = uiState.activeBrightnessRamp,
                                        onClick = { onSelectMood(slot.scene) },
                                        onBrightnessHoldStart = onBrightnessHoldStart,
                                        onBrightnessHoldUpdate = onBrightnessHoldUpdate,
                                        onBrightnessHoldEnd = onBrightnessHoldEnd,
                                    )
                                }
                                MoodListSlot.SentinelDot -> {
                                    MoodCycleSentinelDot(transformationSpec = transformationSpec)
                                }
                                null -> Unit
                            }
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

            // Circular/finite ScalingLazyColumn search picker overlay for both ShowingMatches and NoStrongMatch
            if (isOverlayActive) {
                val blockingInteraction = remember { MutableInteractionSource() }
                val isCircularSearch = SearchPickerMath.isCircular(searchEntries.size)
                val totalSearchItems = SearchPickerMath.totalItemCount(searchEntries.size)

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
                        .hierarchicalFocusGroup(active = isPageActive && isOverlayActive),
                ) {
                    ScalingLazyColumn(
                        state = matchListState,
                        contentPadding = pickerContentPadding,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        autoCentering = if (isCircularSearch) null else AutoCenteringParams(itemIndex = 0),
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
                        items(
                            count = totalSearchItems,
                            key = { index -> SearchPickerMath.itemKey(searchEntries, index) },
                        ) { index ->
                            when (val slot = SearchPickerMath.slotAt(searchEntries, index)) {
                                is SearchPickerSlot.Entry -> when (val entry = slot.entry) {
                                    is SearchPickerEntry.Match -> {
                                        MoodPillCard(
                                            scene = entry.match.scene,
                                            isActive = entry.match.scene.id == uiState.activeMoodId,
                                            matchSimilarity = entry.match.similarity,
                                            asymmetricEndPadding = false,
                                            activeRamp = uiState.activeBrightnessRamp,
                                            onClick = { onConfirmSearchMatch(entry.match) },
                                            onBrightnessHoldStart = onBrightnessHoldStart,
                                            onBrightnessHoldUpdate = onBrightnessHoldUpdate,
                                            onBrightnessHoldEnd = onBrightnessHoldEnd,
                                        )
                                    }
                                    is SearchPickerEntry.CreateMood -> {
                                        CreateMoodBar(
                                            enabled = !isGenerating,
                                            onClick = { onGenerateFromSearch(entry.transcript) },
                                        )
                                    }
                                    SearchPickerEntry.ReturnToBrowser -> {
                                        ReturnToBrowserBar(onClick = onCancelSearch)
                                    }
                                }
                                SearchPickerSlot.SentinelDot -> {
                                    SentinelDotRow()
                                }
                                null -> Unit
                            }
                        }
                    }

                    val offlineBannerText = if (
                        searchState is MoodBrowserSearchState.NoStrongMatch &&
                        (searchState.isOffline || uiState.browserServerOfflineBanner != null)
                    ) {
                        uiState.browserServerOfflineBanner ?: "Server offline"
                    } else {
                        null
                    }
                    if (offlineBannerText != null) {
                        Text(
                            text = offlineBannerText,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFFFCA5A5),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = topPad + 2.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0x33EF4444))
                                .padding(horizontal = 10.dp, vertical = 3.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TransformingLazyColumnItemScope.MoodCycleSentinelDot(
    transformationSpec: TransformationSpec,
) {
    val transformation = remember(this, transformationSpec) {
        SurfaceTransformation(transformationSpec)
    }
    SentinelDotRow(
        modifier = Modifier
            .transformedHeight(this, transformationSpec)
            .graphicsLayer { with(transformation) { applyContainerTransformation() } },
    )
}

@Composable
private fun SentinelDotRow(
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(5.dp)
                .clip(CircleShape)
                .background(Color.White.copy(alpha = 0.42f)),
        )
    }
}

@Composable
private fun TransformingLazyColumnItemScope.MoodPillRow(
    scene: MoodScene,
    isActive: Boolean,
    matchSimilarity: Float?,
    asymmetricEndPadding: Boolean,
    transformationSpec: TransformationSpec,
    activeRamp: BrightnessRampUiState?,
    onClick: () -> Unit,
    onBrightnessHoldStart: (MoodScene) -> Float,
    onBrightnessHoldUpdate: (Float, Boolean) -> Unit,
    onBrightnessHoldEnd: (Float) -> Unit,
) {
    val transformation = remember(this, transformationSpec) {
        SurfaceTransformation(transformationSpec)
    }
    MoodPillCard(
        scene = scene,
        isActive = isActive,
        matchSimilarity = matchSimilarity,
        asymmetricEndPadding = asymmetricEndPadding,
        activeRamp = activeRamp,
        onClick = onClick,
        onBrightnessHoldStart = onBrightnessHoldStart,
        onBrightnessHoldUpdate = onBrightnessHoldUpdate,
        onBrightnessHoldEnd = onBrightnessHoldEnd,
        modifier = Modifier
            .transformedHeight(this, transformationSpec)
            .graphicsLayer { with(transformation) { applyContainerTransformation() } },
        contentModifier = Modifier.graphicsLayer { with(transformation) { applyContentTransformation() } },
    )
}

@Composable
private fun MoodPillCard(
    scene: MoodScene,
    isActive: Boolean,
    matchSimilarity: Float?,
    asymmetricEndPadding: Boolean,
    activeRamp: BrightnessRampUiState?,
    onClick: () -> Unit,
    onBrightnessHoldStart: (MoodScene) -> Float,
    onBrightnessHoldUpdate: (Float, Boolean) -> Unit,
    onBrightnessHoldEnd: (Float) -> Unit,
    modifier: Modifier = Modifier,
    contentModifier: Modifier = Modifier,
) {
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

    val cardShape = RoundedCornerShape(16.dp)
    val borderWidth = if (isActive) 1.5.dp else 1.dp
    val borderColor = if (isActive) {
        Color(MoodScrimMath.ACTIVE_BORDER_HEX).copy(alpha = MoodScrimMath.ACTIVE_BORDER_ALPHA)
    } else {
        Color.White.copy(alpha = 0.14f)
    }
    val bottomFadeBrush = remember {
        Brush.verticalGradient(
            colorStops = MoodScrimMath.BOTTOM_FADE_STOPS.map { (pos, alpha) ->
                pos to if (alpha == 0f) Color.Transparent else Color.Black.copy(alpha = alpha)
            }.toTypedArray(),
        )
    }
    val titleShadow = remember {
        Shadow(
            color = Color.Black.copy(alpha = MoodScrimMath.TEXT_SHADOW_ALPHA),
            offset = Offset(0f, 1f),
            blurRadius = MoodScrimMath.TEXT_SHADOW_BLUR_RADIUS,
        )
    }
    val textStyleWithShadow = LocalTextStyle.current.copy(shadow = titleShadow)
    val rampBrightness = activeRamp?.takeIf { it.heldSceneId == scene.id }?.brightness

    val coroutineScope = rememberCoroutineScope()
    val hapticFeedback = LocalHapticFeedback.current
    val currentScene by rememberUpdatedState(scene)
    val currentOnClick by rememberUpdatedState(onClick)
    val currentOnHoldStart by rememberUpdatedState(onBrightnessHoldStart)
    val currentOnHoldUpdate by rememberUpdatedState(onBrightnessHoldUpdate)
    val currentOnHoldEnd by rememberUpdatedState(onBrightnessHoldEnd)

    val titleEndPad = when {
        rampBrightness != null && asymmetricEndPadding -> 82.dp
        rampBrightness != null -> 52.dp
        asymmetricEndPadding -> 44.dp
        else -> 14.dp
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(52.dp)
            .clip(cardShape)
            .background(Brush.horizontalGradient(colors = barColors))
            .background(bottomFadeBrush)
            .border(width = borderWidth, color = borderColor, shape = cardShape)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                onClick {
                    currentOnClick()
                    true
                }
            }
            .pointerInput(scene.id) {
                detectBrightnessHoldGesture(
                    hapticFeedback = hapticFeedback,
                    coroutineScope = coroutineScope,
                    pass = PointerEventPass.Main,
                    shouldStartHold = { downPos, containerSize ->
                        val w = containerSize.width.toFloat()
                        w > 0f && downPos.x in (w * 0.20f)..(w * 0.80f)
                    },
                    onTap = { currentOnClick() },
                    onHoldStart = { currentOnHoldStart(currentScene) },
                    onHoldUpdate = { brightness, ascending ->
                        currentOnHoldUpdate(brightness, ascending)
                    },
                    onHoldEnd = { finalBrightness ->
                        currentOnHoldEnd(finalBrightness)
                    },
                )
            },
        contentAlignment = Alignment.BottomStart,
    ) {
        if (rampBrightness != null) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(fraction = rampBrightness.coerceIn(0f, 1f))
                    .align(Alignment.CenterStart)
                    .background(Color.White.copy(alpha = 0.22f)),
            )
        }

        Column(
            horizontalAlignment = Alignment.Start,
            verticalArrangement = Arrangement.Bottom,
            modifier = contentModifier
                .fillMaxWidth()
                .padding(
                    start = 14.dp,
                    end = titleEndPad,
                    top = 4.dp,
                    bottom = 6.dp,
                ),
        ) {
            Text(
                text = scene.title,
                fontSize = 12.sp,
                lineHeight = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
                textAlign = TextAlign.Start,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                style = textStyleWithShadow,
            )
            if (matchSimilarity != null) {
                Spacer(modifier = Modifier.height(1.dp))
                Text(
                    text = "${(matchSimilarity * 100f).roundToInt().coerceIn(0, 100)}%",
                    fontSize = 9.sp,
                    lineHeight = 10.sp,
                    fontWeight = FontWeight.Medium,
                    color = TealAccent.copy(alpha = 0.92f),
                    textAlign = TextAlign.Start,
                    maxLines = 1,
                    style = textStyleWithShadow,
                )
            }
        }

        if (rampBrightness != null) {
            Text(
                text = "${(rampBrightness * 100f).roundToInt().coerceIn(0, 100)}%",
                fontSize = 12.sp,
                lineHeight = 14.sp,
                fontWeight = FontWeight.Bold,
                color = Color.White,
                style = textStyleWithShadow,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(
                        end = if (asymmetricEndPadding) 46.dp else 14.dp,
                        bottom = 6.dp,
                    ),
            )
        }
    }
}

@Composable
private fun CreateMoodBar(
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cardShape = RoundedCornerShape(16.dp)
    val baseGradient = remember {
        Brush.horizontalGradient(
            colors = listOf(
                Color(0xFF0B0E12),
                Color(0xFF151A22),
                Color(0xFF0D1015),
            ),
        )
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(52.dp)
            .clip(cardShape)
            .background(baseGradient)
            .drawBehind {
                val center = Offset(size.width * 0.36f, size.height * 0.46f)
                val baseRadius = (size.height * 0.44f).coerceAtLeast(1f)
                val maxHorizRadius = (min(center.x, size.width - center.x) * 0.85f).coerceAtLeast(baseRadius)
                val scaleX = (maxHorizRadius / baseRadius).coerceAtLeast(1f)
                withTransform({
                    scale(scaleX = scaleX, scaleY = 1.0f, pivot = center)
                }) {
                    drawCircle(
                        brush = Brush.radialGradient(
                            0.0f to Color(0xFF2B3442).copy(alpha = 0.38f),
                            0.55f to Color(0xFF2B3442).copy(alpha = 0.14f),
                            1.0f to Color.Transparent,
                            center = center,
                            radius = baseRadius,
                        ),
                        radius = baseRadius,
                        center = center,
                    )
                }
            }
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.BottomStart,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 4.dp, bottom = 6.dp),
        ) {
            Text(
                text = "Create mood",
                fontSize = 12.sp,
                lineHeight = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (enabled) Color(0xFFE0E4EA) else Color(0xFFE0E4EA).copy(alpha = 0.5f),
                textAlign = TextAlign.Start,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.width(6.dp))
            AiSparkleIcon(enabled = enabled)
        }
    }
}

@Composable
private fun AiSparkleIcon(
    enabled: Boolean,
    modifier: Modifier = Modifier,
) {
    val iconAlpha = if (enabled) 1f else 0.5f
    Canvas(modifier = modifier.size(18.dp)) {
        val w = size.width
        val h = size.height

        fun drawFourPointStar(cx: Float, cy: Float, radius: Float, color: Color, waistFactor: Float = 0.05f) {
            val waist = radius * waistFactor
            val path = Path().apply {
                moveTo(cx, cy - radius)
                quadraticTo(cx + waist, cy - waist, cx + radius, cy)
                quadraticTo(cx + waist, cy + waist, cx, cy + radius)
                quadraticTo(cx - waist, cy + waist, cx - radius, cy)
                quadraticTo(cx - waist, cy - waist, cx, cy - radius)
                close()
            }
            drawPath(path = path, color = color)
        }

        // Main white 4-point AI star
        drawFourPointStar(
            cx = w * 0.38f,
            cy = h * 0.54f,
            radius = w * 0.34f,
            color = Color.White.copy(alpha = iconAlpha),
        )

        // Delicate warm-yellow accent sparkles clustered outside upper-right and lower-right edges
        drawFourPointStar(
            cx = w * 0.77f,
            cy = h * 0.25f,
            radius = w * 0.11f,
            color = Color(0xFFFFD54F).copy(alpha = iconAlpha),
        )
        drawFourPointStar(
            cx = w * 0.90f,
            cy = h * 0.44f,
            radius = w * 0.07f,
            color = Color(0xFFFFE082).copy(alpha = iconAlpha),
        )
        drawFourPointStar(
            cx = w * 0.76f,
            cy = h * 0.78f,
            radius = w * 0.09f,
            color = Color(0xFFFFD54F).copy(alpha = iconAlpha),
        )
    }
}

@Composable
private fun ReturnToBrowserBar(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(52.dp)
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(22.dp)) {
            val w = size.width
            val h = size.height
            val strokeWidth = 2.dp.toPx()
            val arrowColor = Color(0xFFD0D5DC).copy(alpha = 0.78f)
            val stroke = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round)

            val returnPath = Path().apply {
                moveTo(w * 0.28f, h * 0.72f)
                lineTo(w * 0.62f, h * 0.72f)
                arcTo(
                    rect = Rect(
                        left = w * 0.42f,
                        top = h * 0.32f,
                        right = w * 0.82f,
                        bottom = h * 0.72f,
                    ),
                    startAngleDegrees = 90f,
                    sweepAngleDegrees = -180f,
                    forceMoveTo = false,
                )
                lineTo(w * 0.24f, h * 0.32f)
            }
            drawPath(path = returnPath, color = arrowColor, style = stroke)

            val headPath = Path().apply {
                moveTo(w * 0.38f, h * 0.18f)
                lineTo(w * 0.24f, h * 0.32f)
                lineTo(w * 0.38f, h * 0.46f)
            }
            drawPath(path = headPath, color = arrowColor, style = stroke)
        }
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
