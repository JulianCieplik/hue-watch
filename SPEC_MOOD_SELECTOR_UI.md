# VectorGlow — Mood Selector UI Spec (`MoodBrowserScreen.kt`)
> Backend & API contract: see [SPEC_PHASE2_DB_RAG.md](./SPEC_PHASE2_DB_RAG.md)

## 1. Surface & Navigation Placement
- **Surface:** Dedicated page inside the existing Wear OS `HorizontalPager` (NOT a ProtoLayout `TileService`), positioned directly adjacent to `PaletteScreen` so saved moods are one horizontal swipe away.
- **Screen Container:** Wear Compose Material 3 `ScreenScaffold` wrapping a vertically scrollable `TransformingLazyColumn` (scales/morphs rows gracefully at the top and bottom of the round Galaxy Watch 7 display).
- **Rotary / Bezel Focus Isolation:**
  - When `MoodBrowserScreen` is the active pager page, the Watch 7 touch bezel (`Modifier.rotaryScrollable`) MUST scroll the mood list with subtle haptic scroll ticks.
  - Rotating the bezel on `MoodBrowserScreen` MUST NOT mutate `PaletteScreen`'s `ringRotation` or send BLE writes until a mood is explicitly tapped.

## 2. Mood Row Anatomy — Color Bar with Center Fade-Out Scrim
Each item in `TransformingLazyColumn` is a full-width rounded pill (`height = 52.dp`, `RoundedCornerShape(26.dp)`, `clipToBounds`) designed for OLED legibility:

1. **Layer 1 — Horizontal Color Bar (Background):**
   - Renders the mood's `palette_hex` stops left-to-right across the pill width (`Brush.horizontalGradient` using all 3–6 stops in order; if a mood only has 3 assignments, render `[Left, Center, Right]` in spatial order).
   - Keep saturation full on the outer flanks so the user recognizes each mood at a glance without reading the title.
2. **Layer 2 — Center Fade-Out Scrim (Around the Text):**
   - Draw a centered dark fade over the color bar so the colors visibly fade out into near-black around the title and return cleanly on the left and right edges.
   - Implementation: Measure the title bounds (via `onTextLayout` or `drawWithContent`) and draw an elliptical/horizontal radial-like dark scrim centered on the text box:
     - Solid/near-solid OLED black (`Color(0xEB000000)` / ~92% alpha) directly behind the text glyphs + `10.dp` horizontal padding.
     - Smooth alpha feather (`0.92f -> 0.55f -> 0.0f`) over `22.dp–28.dp` outward on both left and right sides so bright stops (`#FFFFFF`, `#FFFF00`, `#00FFFF`) never wash out white text while the flanks stay vivid.
   - Fallback if measuring dynamically is noisy during scroll morphing: symmetric horizontal stop scrim across the pill (`0.00f -> Transparent`, `0.16f -> Transparent`, `0.30f -> Black(0.88f)`, `0.50f -> Black(0.94f)`, `0.70f -> Black(0.88f)`, `0.84f -> Transparent`, `1.00f -> Transparent`).
3. **Layer 3 — Centered Title Typography:**
   - Mood `title` centered horizontally and vertically inside the pill (`TextAlign.Center`, `maxLines = 2`, `TextOverflow.Ellipsis`, crisp white `#FFFFFF`, `FontWeight.SemiBold`).
   - Optional micro metadata: During active RAG search results only, show a tiny similarity pill/caption (e.g., `92%`) subtly below or tucked at the top-center inside the faded zone—never over raw bright colors.
4. **Layer 4 — Active Mood Indicator:**
   - The currently applied mood gets a crisp `1.5.dp` white/accent inner border so the user sees which mood is live in the room.
   - Non-active moods use a subtle `1.dp` low-alpha border (`Color.White.copy(alpha = 0.14f)`) to separate adjacent dark-faded bars.

## 3. Side Voice-Search Button & Expandable Match Picker
- **Idle State (Normal Browse):**
  - Floating `40.dp` circular speech button anchored at **3 o'clock (`Alignment.CenterEnd`, `padding(end = 4.dp)`)** with translucent dark OLED fill (`Color(0xD90A0A0A)`), `1.5.dp` teal/cyan ring border, and a mic/search icon.
  - Disable or offset the default right-edge `ScrollIndicator` so it never overlaps the mic button.
  - Keep title padding asymmetric (`start = 24.dp, end = 44.dp`) so the 3 o'clock button never clips mood titles on the main list.
- **Listening / Searching State:**
  - Speech button swaps its icon to a compact indeterminate `CircularProgressIndicator` (keeping `FLAG_KEEP_SCREEN_ON` active) while Wear OS STT captures speech and `POST /api/v1/moods/search` runs.
- **Strong Matches State (Replaces Speech Button):**
  - When RAG returns one or more strong matches (is_strong_match == true, using the backend's EMBEDDING_THRESHOLD), **hide the 3 o'clock speech button** and expand a focused, selectable scrollable list (`TransformingLazyColumn` inside a dark scrim overlay `Color(0xE6000000)` with `ScreenScaffold` `contentPadding` passed through).
  - **Rotary Focus Transfer:** Automatically shift Wear OS rotary/bezel focus to the match picker list so bezel scrolling only moves through the strong matches (never scrolling the underlying browse list or rotating `PaletteScreen`).
  - **Match Row Styling:** Reuse the exact same rounded color-bar + centered fade-out scrim pill from Section 2, with a subtle match percentage (e.g., `93%`) tucked inside the faded center zone under the title.
  - **Bottom Actions in Picker:**
    - Compact `"+ Generate new"` pill at the bottom of the match list in case none of the strong matches is what the user meant.
    - Compact dismiss/cancel action (or system back/right-swipe) that collapses the match list without changing the active room lights and restores the 3 o'clock speech button.

## 4. Interaction & State Machine (`MoodBrowserSearchState`)
Model the search UI explicitly with four states:
1. **`Idle`** — Normal scrollable browse list of all persisted moods (`GET /api/v1/moods`, cached locally in `PersistedSettings.savedScenes`) + 3 o'clock speech search button visible.
   - Tapping any mood bar in `Idle` applies it immediately to the 3 BLE bulbs, updates `PaletteScreen`, resets `ringRotation = 0f`, and preserves locked `12 / 4 / 8` markers.
2. **`Searching`** — STT capture + `POST /api/v1/moods/search` in flight; 3 o'clock button shows progress spinner.
3. **`ShowingMatches(transcript, matches)`** — Speech button is hidden and replaced by the scrollable strong-match picker:
   - **Tap a match to confirm:**
     1. Apply that mood's `palette_hex` and `Left / Center / Right` assignments immediately to the 3 bonded BLE bulbs with a confirmation haptic tick.
     2. Update `PaletteScreen` (`ringRotation = 0f`, `12 / 4 / 8` markers intact) and highlight the confirmed mood as active.
     3. Collapse the match picker immediately and transition back to **`Idle`** (3 o'clock speech button returns).
   - **Tap Cancel / Back:** Collapse the match picker without touching BLE lights and return to **`Idle`** (speech button returns).
   - **Tap `"+ Generate new"`:** Hand `transcript` to the Phase 1 two-stage `gemini-4-hydrogen` generator, apply + `POST /api/v1/moods`, then collapse back to **`Idle`**.
4. **`NoStrongMatch(transcript, isOffline)`** — If 0 matches pass is_strong_match == true (using the backend's EMBEDDING_THRESHOLD) or backend is unreachable:
   - Replace the speech button with a compact confirmation overlay offering `"+ Generate \"<transcript>\""` and `Cancel`.
   - Confirming runs on-watch `gemini-4-hydrogen` generation, applies the new mood, attempts `POST /api/v1/moods` (when online), and collapses back to **`Idle`** with the speech button restored.

## 5. Edge Cases & Offline Resilience
- **Zero Saved Moods:** Center a clean empty state (`"No saved moods"` + `"Use mic to search or paint"`) with the 3 o'clock speech button still active.
- **Backend Unreachable / Timeout:** Silently fall back to locally cached `PersistedSettings.savedScenes` for browsing; if voice search fails due to offline backend, show a brief toast/banner (`"Server offline"`) and offer direct on-watch Gemini generation for that transcript.
- **Duplicate / Very Long Titles:** Clamp to `maxLines = 2` with `TextOverflow.Ellipsis` so pill height stays uniform across the list.

## 6. Verification & Tests
- **Unit Tests:**
  - State machine transitions: `Idle -> Searching -> ShowingMatches -> (Confirm tap) -> Idle` (verifying speech button visibility toggles `true -> false -> true`, match list collapses, confirmed mood applies to BLE + `PaletteScreen`, `ringRotation = 0f`, and `12 / 4 / 8` markers stay invariant).
  - Cancel path: `ShowingMatches -> (Cancel) -> Idle` leaves active lights unchanged and restores the speech button.
  - Zero strong matches / offline path: `Idle -> Searching -> NoStrongMatch -> (Generate or Cancel) -> Idle`.
  - Scrim fade math helper returns `>= 0.85f` opacity in the center text span and `0.0f` at both outer edges (`0f` and `1f`).
- **On-Device Check (Galaxy Watch 7):**
  - Tap 3 o'clock speech button → speak a phrase matching 2+ saved moods → verify the speech button disappears, the scrollable match list opens with bezel scrolling working cleanly, and tapping one match applies the lights, collapses the list, and brings the 3 o'clock speech button right back.
