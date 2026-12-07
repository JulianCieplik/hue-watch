# SPEC_GENERATION.md — Standalone Voice-to-Mood AI Lighting Pipeline (MVP)

## 1. Overview & Architecture

The **Voice-to-Mood** MVP runs **standalone on the Galaxy Watch 7** without a companion phone app or separate server. The watch transcribes speech natively, calls the Gemini REST API directly over Wi-Fi (or Bluetooth internet proxy), and pushes the resulting harmonized palette directly to the 3 bonded Philips Hue BLE bulbs.

### End-to-End Flow
1. **Trigger (Wear OS):** On `PaletteScreen` (Mood View), the user taps the **Speak Bubble** button.
2. **Speech-to-Text:** The watch launches Android's built-in `RecognizerIntent.ACTION_RECOGNIZE_SPEECH` activity and receives the raw text transcript (e.g., `"midsummer in Sweden"` or `"football match between Poland and Ireland"`).
3. **Stage 1 — Creative Scene & Motif Expansion (`gemini-4-hydrogen`, `LOW` thinking):** Identifies the core visual or symbolic essence of the user's request—whether an atmospheric landscape or iconic cultural/flag colors—and returns a refined title close to the user's phrasing plus a concise 2–3 sentence visual brief.
4. **Stage 2 — Master Painter Harmonization (`gemini-4-hydrogen`, `LOW` thinking, Structured JSON):** Translates Stage 1's brief into an ordered 3–6 color cyclic palette (`palette_hex`) and preselects the best colors, palette slot indices, and brightness levels for the user's current `Left`, `Center`, and `Right` lighting layout.
5. **Live BLE Application:** The watch maps `Left / Center / Right` dynamically to the 3 calibrated physical bulbs by ascending `u_x` coordinate, loads `palette_hex` into the rotating color wheel, pins each bulb to its `palette_index`, writes CIE `xy` + brightness in parallel over BLE, and persists the generated `MoodScene`.

*(Phase 3 / Future Backend Note: Once the watch UX and prompt quality are validated, `MoodGeneratorRepository` can be swapped behind its interface to call a FastAPI backend with RAG over saved scenes and server-side API key management.)*

---

## 2. Gemini 4 Hydrogen REST Contract

### Endpoint & Authentication
- **Method & URL:** `POST https://generativelanguage.googleapis.com/v1beta/models/gemini-4-hydrogen:generateContent`
- **Headers:**
  - `Content-Type: application/json`
  - `x-goog-api-key: <BuildConfig.GEMINI_API_KEY>`

### Model Constraints (`gemini-4-hydrogen`)
- **Always set `thinkingLevel = "LOW"`:** `gemini-4-hydrogen` defaults to `HIGH`, which adds unnecessary latency for a smartwatch interaction.
- **Set `maxOutputTokens = 1024`:** Internal thinking tokens (`thoughtsTokenCount`, ~150–200 tokens at `LOW`) count against `maxOutputTokens`; setting `1024` prevents mid-JSON truncation.
- **Do NOT set `thinkingBudget` or `MINIMAL`:** Both return HTTP `400 INVALID_ARGUMENT` on Gemini 4 models.
- **Omit `temperature`, `topP`, and `topK`:** In-range values are ignored on `gemini-4-hydrogen` and out-of-range values return HTTP `400`. Control creative vs. analytical behavior entirely through `systemInstruction`.
- **Skip `thought` parts when parsing:** Iterate `candidates[0].content.parts` and read `text` from the first part where `optBoolean("thought", false) == false`.
- **Structured JSON:** Always include both `"responseMimeType": "application/json"` and `"responseSchema"` inside `generationConfig`.

---

## 3. Two-Stage Prompt & Schema Design

Separating **visual/symbolic concept extraction** (Stage 1) from **color theory, palette ordering, and spatial bulb assignment** (Stage 2) keeps both atmospheric moods and event/team motifs accurate and well-balanced.

### Stage 1: Creative Scene & Motif Director
- **Input:** User's transcribed phrase + active anchor profile (`BED` or `COUCH`).
- **System Instruction:**
  > You are a creative visual director and lighting concept designer. Given a user's spoken lighting request and room posture (`BED` or `COUCH`):
  > 1. Produce a short, clean `title` (2–5 words) that stays close to the user's original words.
  > 2. Identify the **most important visual or symbolic aspect** of the request and write a concise `scene_description` (2–3 sentences):
  >    - For **atmospheric, nature, or mood prompts** (e.g., seasons, places, emotions), paint the sky/ambient light, natural or architectural elements, and color nuances (e.g., soft pastels, golden hour, deep twilight).
  >    - For **events, sports matches, countries, teams, holidays, or named themes** (e.g., a football match between two nations), explicitly call out the iconic colors and stripe/pattern order of the relevant flags, jerseys, or symbols first before adding ambient context.
  > 3. If `profile` is `BED`, lean toward calmer, lower-glare evening interpretations unless the user explicitly asks for bright daylight or an energetic event.

**Stage 1 REST Request Body:**
```json
{
  "systemInstruction": {
    "parts": [{ "text": "<Stage 1 system instruction>" }]
  },
  "contents": [
    {
      "role": "user",
      "parts": [{ "text": "Profile: COUCH\nUser request: <transcribed speech>" }]
    }
  ],
  "generationConfig": {
    "maxOutputTokens": 1024,
    "thinkingConfig": { "thinkingLevel": "LOW" },
    "responseMimeType": "application/json",
    "responseSchema": {
      "type": "OBJECT",
      "properties": {
        "title": { "type": "STRING" },
        "scene_description": { "type": "STRING" }
      },
      "required": ["title", "scene_description"]
    }
  }
}
```

---

### Stage 2: Master Painter & Lighting Colorist
- **Input:** Stage 1's `title`, `scene_description`, active `profile` (`BED` or `COUCH`), and the user's spatial lamp layout (`["Left", "Center", "Right"]` for 3 lamps).
- **System Instruction:**
  > You are a master painter and architectural lighting colorist skilled in color theory, complementary/analogous/split-complementary harmonies, flag/team color fidelity, and Philips Hue RGB LED rendering (Gamut C).
  >
  > Given a scene title, visual description, posture (`BED` or `COUCH`), and the user's spatial room zones (`Left`, `Center`, `Right`):
  > 1. Compose an ordered cyclic `palette_hex` array of **3 to 6** valid `#RRGGBB` colors:
  >    - For atmospheric moods, order stops smoothly so adjacent hues blend harmoniously around the watch's rotating color wheel.
  >    - For symbolic/flag motifs, preserve the full recognizable color sequence in order (repeating a separator color such as `#FFFFFF` when part of flag stripes so rotating the wheel cycles cleanly across all team/flag colors).
  > 2. Avoid muddy browns, dull grays, or near-black hex values (LED bulbs render dark hex codes poorly; express dimness via `brightness` instead).
  > 3. Preselect one color from `palette_hex` (referencing its exact `palette_index` and `hex`) plus a `brightness` (`1..100`) for each zone in `assignments` (`Left`, `Center`, `Right`):
  >    - When `palette_hex` has more colors than physical lamps (e.g., 5 palette stops for 3 lamps), choose the 3 most iconic and spatially balanced colors for the initial room view while leaving the remaining colors in `palette_hex` for wheel rotation.
  >    - Place the focal/bridge hue on `Center` and harmonizing or contrasting accents on `Left` and `Right`.
  > 4. If `profile` is `BED`, keep brightness in a comfortable night-safe range (`15..65`) unless the scene explicitly demands bright daylight or energetic event lighting.

**Stage 2 REST Request Body:**
```json
{
  "systemInstruction": {
    "parts": [{ "text": "<Stage 2 system instruction>" }]
  },
  "contents": [
    {
      "role": "user",
      "parts": [{
        "text": "Profile: COUCH\nLampCount: 3\nLayout: Left, Center, Right\nTitle: <stage1.title>\nDescription: <stage1.scene_description>"
      }]
    }
  ],
  "generationConfig": {
    "maxOutputTokens": 1024,
    "thinkingConfig": { "thinkingLevel": "LOW" },
    "responseMimeType": "application/json",
    "responseSchema": {
      "type": "OBJECT",
      "properties": {
        "title": { "type": "STRING" },
        "palette_hex": {
          "type": "ARRAY",
          "items": { "type": "STRING" }
        },
        "assignments": {
          "type": "ARRAY",
          "items": {
            "type": "OBJECT",
            "properties": {
              "area": { "type": "STRING", "enum": ["Left", "Center", "Right"] },
              "palette_index": { "type": "INTEGER" },
              "hex": { "type": "STRING" },
              "brightness": { "type": "INTEGER" }
            },
            "required": ["area", "palette_index", "hex", "brightness"]
          }
        }
      },
      "required": ["title", "palette_hex", "assignments"]
    }
  }
}
```

---

## 4. Reference Examples (Few-Shot Behavior)

Include these two contrasting examples in prompt design/testing to verify both atmospheric and symbolic generation paths.

### Example A — Atmospheric Mood (`"Midsummer in Sweden"`)
- **Spoken Input:** `"Midsummer in Sweden"` (`Profile: COUCH`, 3 lamps)
- **Stage 1 Output:**
```json
{
  "title": "Midsummer in Sweden",
  "scene_description": "Bright Nordic summer sky at golden hour, lush green meadow grass, and wildflower blossoms in soft pastel pink, sunlit yellow, and airy sky blue."
}
```
- **Stage 2 Output (4-color harmonized palette → 3 lamps):**
```json
{
  "title": "Midsummer in Sweden",
  "palette_hex": ["#2E8B57", "#FFD700", "#FF69B4", "#87CEEB"],
  "assignments": [
    { "area": "Left", "palette_index": 0, "hex": "#2E8B57", "brightness": 88 },
    { "area": "Center", "palette_index": 1, "hex": "#FFD700", "brightness": 95 },
    { "area": "Right", "palette_index": 3, "hex": "#87CEEB", "brightness": 84 }
  ]
}
```

### Example B — Symbolic / Event Motif (`"Football match between Poland and Ireland"`)
- **Spoken Input:** `"Football match between Poland and Ireland"` (`Profile: COUCH`, 3 lamps)
- **Stage 1 Output (extracts the key visual motif — both national flags):**
```json
{
  "title": "Poland vs. Ireland Match",
  "scene_description": "The Polish flag is red and white striped, and the Irish flag is green, white, and orange striped. Energetic match-day stadium lighting contrasting crimson red and emerald green across crisp white."
}
```
- **Stage 2 Output (full 5-stop flag palette `[red, white, green, white, orange]` → preselects `[red, white, green]` for 3 lamps):**
```json
{
  "title": "Poland vs. Ireland Match",
  "palette_hex": ["#DC143C", "#FFFFFF", "#009A44", "#FFFFFF", "#FF8200"],
  "assignments": [
    { "area": "Left", "palette_index": 0, "hex": "#DC143C", "brightness": 90 },
    { "area": "Center", "palette_index": 1, "hex": "#FFFFFF", "brightness": 95 },
    { "area": "Right", "palette_index": 2, "hex": "#009A44", "brightness": 90 }
  ]
}
```
*Why this works well on the Watch 7:* Initially the 3 room lamps display **Red (`Left`), White (`Center`), and Green (`Right`)**—bridging Poland and Ireland cleanly across the room—while rotating the touch bezel on `PaletteScreen` smoothly rolls the pinned lights through the second **White** and Irish **Orange (`#FF8200`)** stops without losing stripe order.

---

## 5. Wear OS Implementation Details

### 5.1 Secret Management & Permissions
- Add `<uses-permission android:name="android.permission.INTERNET" />` to `wear/src/main/AndroidManifest.xml`. (`RECORD_AUDIO` is not required when delegating speech capture to `RecognizerIntent.ACTION_RECOGNIZE_SPEECH`.)
- Store the key in the gitignored root `local.properties`:
  ```properties
  GEMINI_API_KEY=your_google_ai_studio_key_here
  ```
- Read `GEMINI_API_KEY` in `wear/build.gradle.kts`, enable `buildFeatures { buildConfig = true }`, and expose `buildConfigField("String", "GEMINI_API_KEY", "\"$geminiApiKey\"")` (falling back to `""` if missing so builds never crash).

### 5.2 Client Repository (`MoodGeneratorRepository.kt`)
- Execute both REST requests on `Dispatchers.IO` using `HttpURLConnection` (or `OkHttpClient` if already present) with 15 s connect/read timeouts and `org.json.JSONObject` parsing.
- **Response Parsing:** Iterate `candidates[0].content.parts` and select `text` from the first non-thought part (`!part.optBoolean("thought", false)`).
- **Validation & Guards:**
  - Validate every hex string with `^#[0-9A-Fa-f]{6}$`, clamp `brightness` to `1..100`, and coerce `palette_index` into `0 until palette_hex.size` (resolving `hex` from `palette_hex[palette_index]` if needed).
  - Enforce a 5-second cooldown between generations and disable automatic retries on HTTP `429` or `5xx` responses to protect Free-tier quotas.
- Keep the interface (`suspend fun generateMood(transcript: String, profile: AnchorId, lampCount: Int = 3): Result<GeneratedMood>`) backend-agnostic so a future FastAPI + RAG implementation can be swapped in without changing UI or BLE code.

### 5.3 Spatial `Left / Center / Right` Mapping
1. Sort the 3 calibrated `LightTarget`s in the active `AnchorProfile` (`BED` or `COUCH`) by ascending `u_x`:
   - Index `0` → `"Left"`
   - Index `1` → `"Center"`
   - Index `2` → `"Right"`
2. For each `AreaAssignment`:
   - Convert `#RRGGBB` → CIE 1931 `(x, y)` via `ColorSpace.srgbToCieXy()`.
   - Pin each bulb's ring offset using `palette_index.toFloat() / palette_hex.size` (rather than searching by hex string, which avoids ambiguity when colors like `#FFFFFF` appear twice in a flag palette).
   - Apply power `ON`, brightness, and CIE `xy` across all 3 bulbs in parallel via `PerMacGattWriteQueue`.

### 5.4 Mood View UI (`PaletteScreen.kt`) & Screen Wake
- Place a compact **Speak Bubble** icon button in the center/bottom safe area of `PaletteScreen` so it does not collide with the outer color ring or `HorizontalPager` edge swipes.
- Keep `WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON` active whenever generation state is `PAINTING` or `MIXING` (~4–5 s total across both stages) so Wear OS does not doze before the scene applies.
- **UI States:**
  - `IDLE`: Speak bubble button ready.
  - `PAINTING` / `MIXING`: Compact loading indicator (`"Painting..."` during Stage 1 → `"Mixing..."` during Stage 2).
  - `APPLIED`: Displays generated `title`, updates the color ring to `palette_hex`, and plays a short confirmation haptic.
  - `ERROR`: Shows concise status (`"Add GEMINI_API_KEY"`, `"Cooldown"`, `"Rate limited"`, or `"Try again"`) while leaving current bulb states untouched.

---

## 6. Verification Checklist

1. Tap the Speak Bubble on `PaletteScreen` → native Wear OS voice prompt opens.
2. Test **Example A** (`"Midsummer in Sweden"`) → verify `MoodGen` logs Stage 1 + Stage 2 HTTP `200`, ring updates to 4 pastel/summer stops, and all 3 bulbs shift simultaneously.
3. Test **Example B** (`"Football match between Poland and Ireland"`) → verify Stage 1 identifies both flags, Stage 2 returns the 5-stop flag palette with `Left = Red`, `Center = White`, `Right = Green`, and rotating the touch bezel rolls **Orange** smoothly onto the lamps.