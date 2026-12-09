# OVERNIGHT_NOTES.md — Phase 1 Standalone Wear OS 3-Bulb BLE MVP

**Branch:** `feat/phase1-ble-mvp`  
**Status:** Complete & verified (`assembleDebug` + 26/26 `testDebugUnitTest` passing)

---

## 1. Summary of What Was Built

### Build & Project Scaffold
- **Gradle & AGP Stack:** Gradle **9.7.1** wrapper (`gradle/wrapper/gradle-wrapper.properties`), Android Gradle Plugin **9.5.3** (`gradle/libs.versions.toml`), built-in Kotlin **2.2.10** with `kotlin-compose` and `kotlin-serialization` plugins, compatible with **JDK 25** (`25.0.4.1`) while targeting **Java 17 bytecode** (`major version: 61`, verified via `javap`).
- **SDK & Wear OS Configuration (`wear/build.gradle.kts`, `wear/src/main/AndroidManifest.xml`):**
  - `compileSdk = 36`, `minSdk = 30`, `targetSdk = 36`.
  - Standalone Wear OS metadata (`com.google.android.wearable.standalone=true`), `android.hardware.type.watch`, `android.hardware.bluetooth_le`.
  - All BLE permissions: legacy `BLUETOOTH`, `BLUETOOTH_ADMIN`, `ACCESS_COARSE_LOCATION`, `ACCESS_FINE_LOCATION` (`maxSdkVersion="30"`), plus modern `BLUETOOTH_SCAN` (`neverForLocation`), `BLUETOOTH_CONNECT`, `VIBRATE`, and `WAKE_LOCK`.

### Data Models & Persistence (Aligned with `self_evaluation_hue_watch.md`)
- `wear/src/main/java/com/vectorglow/data/model/Models.kt`:
  - `AnchorId` uses `BED` and `COUCH` (with `AnchorId.fromName` also accepting `"SOFA"` from `SPEC.md` as an alias for `COUCH`).
  - `BulbCoordinate` uses `@SerialName("u_x")` and `@SerialName("w_y")` normalized coordinates.
  - `MoodScene` and `LightAssignment` use `{ title, palette_hex, assignments }` (`@SerialName("palette_hex")`, `@SerialName("hue_light_id")`, `@SerialName("area_tag")`, `@SerialName("anchor_profile")`).
  - `LightTarget`, `AnchorProfile`, `LightState`, `AnimationMode`, `ForearmAxis` (`+X` / `-X`), `CapabilityType`, `ConnectionStatus`.
- `wear/src/main/java/com/vectorglow/data/model/DefaultProfiles.kt`: Default 3-bulb `BED` and `COUCH` profiles (`Nightstand`, `Ceiling`, `Floor`) with projected `(u_x, w_y)` coordinates and built-in night/day `MoodScene` presets (`Bedtime Ember`, `Midsummer Drift`, `Nordic Aurora`, `Midnight Crimson`).
- `wear/src/main/java/com/vectorglow/data/storage/ProfileRepository.kt`: Jetpack DataStore + `kotlinx.serialization` persistence for calibrated profiles, active anchor, wrist forearm axis, and scenes.

### Hardware BLE Transport & Queueing
- `wear/src/main/java/com/vectorglow/hardware/LightController.kt`: Transport-agnostic `LightController` interface (`StateFlow` state/connection streams + power, brightness, CIE xy, mirek, scene apply, pulse identify, disconnect).
- `wear/src/main/java/com/vectorglow/hardware/HueBleCodec.kt`: Verified `LCA004` UUIDs (`932c32bd-0000/0002/0003/0004/0005/0007-47a2-835a-a8d455b859dd`) and binary payload encoders for Power (`0002`), Brightness (`0003`: `0x01..0xFE`), Color Temp (`0004`: LE mirek `153..500`), CIE xy (`0005`: dual LE `uint16`), and Combined State TLV (`0007`: tags `0x01` power, `0x02` brightness, `0x03` mirek, `0x04` CIE xy, `0x05` transition).
- `wear/src/main/java/com/vectorglow/hardware/PerMacGattWriteQueue.kt`: Single-worker-per-MAC sequential GATT write actor ensuring same-MAC packets never overlap, cross-MAC writes run in parallel, and live state bursts coalesce to the latest state with a `120 ms` minimum write interval.
- `wear/src/main/java/com/vectorglow/hardware/BleLightController.kt`: Wear OS `BluetoothGatt` implementation with `onCharacteristicWrite` completion synchronization, transparent reconnect on idle GATT drops, fallback to `0002`/`0003`/`0004`/`0005` if `0007` is absent, and explicit user-triggered `startHueScanForBonding` / `requestBond` helpers.
- `wear/src/main/java/com/vectorglow/hardware/SimulatedLightController.kt`: In-memory demo controller allowing full UI/gesture exploration without live BLE hardware.

### 3D Spatial Math, Gesture State Machine & Animations
- `wear/src/main/java/com/vectorglow/domain/math/VectorMath.kt`: Pure-Kotlin quaternion-to-rotation-matrix (`TYPE_ROTATION_VECTOR` -> ENU $3 \times 3$ matrix), configurable `+X`/`-X` forearm projection, cosine similarity, world elevation angle $\arcsin(v_z)$, 50-sample calibration vector averaging, and positive Euclidean `wrapUnit`.
- `wear/src/main/java/com/vectorglow/domain/math/SpatialFieldProjector.kt`: Computes field center $\mathbf{c}$, tangent basis $(\mathbf{r}, \mathbf{u})$ with zenith singularity fallback, min-max normalized `(u_x, w_y)`, and polar angle $\theta_i$.
- `wear/src/main/java/com/vectorglow/sensor/OrientationTracker.kt`: Foreground-only `Sensor.TYPE_ROTATION_VECTOR` listener feeding `VectorMath`.
- `wear/src/main/java/com/vectorglow/domain/gesture/GestureStateMachine.kt`:
  - Cone lock hysteresis (`> 0.90f` acquire, hold down to `< 0.85f`).
  - Tap clutch OR `400 ms` steady-hold entry into `DIMMING`.
  - Pitch-to-dim across $\Delta \alpha \in [-35^\circ, +35^\circ]$ with $\pm 3^\circ$ dead zone, exponential low-pass filter (`0.25f`), and `5%` step haptic cues.
  - Bed-mode night-safe ramp: turning on an `OFF` bulb in `AnchorId.BED` initializes at `1%` warm amber (`0.60, 0.38` / `500` mirek) before ramping brightness upward.
  - `10 s` inactivity timeout transitioning to `IDLE` (paused whenever an animation is running).
- `wear/src/main/java/com/vectorglow/domain/animation/ColorSpace.kt`, `CyclicPalette.kt`, `SpatialAnimationEngine.kt`: sRGB D65 $\leftrightarrow$ CIE 1931 `xy` conversions, seamless cyclic palette `P(t)`, multi-light harmony offset rotation, and all 6 `AnimationMode` wrap-around formulas (`LEFT_TO_RIGHT`, `RIGHT_TO_LEFT`, `DOWN_TO_UP`, `UP_TO_DOWN`, `CIRCULAR_CW`, `CIRCULAR_CCW`).

### Wear OS Jetpack Compose UI
- `wear/src/main/java/com/vectorglow/ui/theme/VectorGlowTheme.kt`: Pure black `#000000` OLED nighttime theme with dim crimson/amber accents.
- `wear/src/main/java/com/vectorglow/ui/Haptics.kt`: Double-tap lock buzz, dim enter/5% step ticks, and bezel detents.
- `wear/src/main/java/com/vectorglow/ui/AimingScreen.kt`: Anchor switcher (`BED`/`COUCH`), live `(u_x, w_y)` dot map + reticle, pitch-to-dim arc gauge, tap clutch, and touch fallback controls.
- `wear/src/main/java/com/vectorglow/ui/PaletteScreen.kt`: Perimeter circular rotating color ring bound to `onRotaryScrollEvent` (+ touch drag fallback), Single-Light Lock vs Multi-Light Harmony Rotation toggle, and built-in scene preset cycling.
- `wear/src/main/java/com/vectorglow/ui/AnimationScreen.kt`: 6-mode motion selector, live `(u_x, w_y)` dot-map preview, rotary speed/phase scrubbing, and `15m / 30m / 60m` foreground auto-stop timer.
- `wear/src/main/java/com/vectorglow/ui/CalibrationScreen.kt`: `BED`/`COUCH` and `+X`/`-X` axis toggles, `Pulse ID`, 2-second (~50 sample) calibration averager, Demo/BLE switch, runtime permission request, and user-initiated Hue bulb scan/bond controls.
- `wear/src/main/java/com/vectorglow/MainActivity.kt` & `wear/src/main/java/com/vectorglow/ui/VectorGlowViewModel.kt`: `AppScaffold` + `HorizontalPagerScaffold` + `HorizontalPager` with foreground sensor lifecycle management and 10s idle exit hook.

---

## 2. Build & Unit Test Results

- **`.\gradlew.bat clean assembleDebug testDebugUnitTest --no-daemon`:** `BUILD SUCCESSFUL` (46 tasks executed, 0 errors).
  - APK artifact: `wear/build/outputs/apk/debug/wear-debug.apk` (34,769,381 bytes).
  - Bytecode check (`javap -v LightController.class`): `major version: 61` (Java 17 bytecode).
- **Unit Tests (`26 tests, 0 failures, 0 errors, 0 skipped`):**
  - `VectorMathTest` (8 tests): identity/`+X`/`-X`, 90° Z yaw (3- & 4-elem quaternions), forearm roll gimbal-lock invariance, $\arcsin(v_z)$ elevation, 50-sample averaging, orthonormal tangent basis + `(u_x, w_y, theta)` projection, zenith fallback, `wrapUnit` edge cases.
  - `GestureStateMachineTest` (5 tests): `0.90`/`0.85` cone hysteresis, `400 ms` steady-hold + jitter reset, `±3°` dead zone & `[-35°, +35°]` dimming + `5%` haptic steps, `BED` 1% night-safe turn-on, `10 s` idle timeout & active-animation guard.
  - `SpatialAnimationAndPaletteTest` (5 tests): all 6 `AnimationMode` wrap-around formulas, `CyclicPalette` 0/1 seam continuity + stop interpolation, multi-light harmony rotation preserving `pinnedPaletteOffset`, `evaluateFrame` + phase advancement, sRGB $\leftrightarrow$ CIE `xy` D65 primary & white-point round-trips.
  - `HueBleCodecAndQueueTest` (5 tests): `LCA004` UUID constants, `0002`/`0003`/`0004`/`0005` byte encodings, `0007` TLV OFF/ON/xy/mirek/transition packets, per-MAC strict write serialization + cross-MAC parallelism, and `120 ms` coalescing burst collapse.
  - `SceneSchemaAlignmentTest` (3 tests): `BED`/`COUCH` (+ `"SOFA"` alias), `(u_x, w_y)` JSON keys, and `{ title, palette_hex, assignments }` scene serialization/deserialization.

---

## 3. Defaults & Assumptions Made

1. **Gradle / AGP / Kotlin / Wear Compose Compatibility:** Selected **Gradle 9.7.1** (cached locally) + **AGP 9.5.3** (latest stable 9.5.x on Google Maven, using AGP built-in Kotlin `2.2.10`) + **Wear Compose Material 3 `1.6.2`** (`compileSdk = 36`, matching the locally installed `android-36` SDK platform).
2. **Default Active Transport:** Starts on `SimulatedLightController` (`SIM` mode) so UI, dot map, palette ring, and animations work immediately without live BLE hardware or runtime permissions; switching to `LIVE BLE` in `CalibrationScreen` requests `BLUETOOTH_SCAN`/`BLUETOOTH_CONNECT` and activates `BleLightController`.
3. **Default Bulb IDs & Profiles:** Pre-populated 3 sample MAC addresses (`F6:4A:14:8A:C5:56`, `D4:1B:81:4C:92:10`, `A8:9C:22:1F:77:03`) for `Nightstand`, `Ceiling`, and `Floor` under `BED` and `COUCH` anchor profiles.
4. **Hue BLE `0007` Combined TLV Tags:** Implemented standard Philips Hue BLE TLV tags (`0x01` On/Off, `0x02` Brightness `1..254`, `0x03` Color Temp `153..500` LE, `0x04` CIE `xy` dual `uint16` LE, `0x05` Transition deciseconds LE), with automatic fallback to sequential individual writes (`0002` / `0003` / `0004` / `0005`) if a bulb omits `0007`.
5. **Color Conversion:** Used standard sRGB D65 $\leftrightarrow$ CIE 1931 `xy` matrices (`IEC 61966-2-1`), whose `(0.64, 0.33)`, `(0.30, 0.60)`, `(0.15, 0.06)` primaries fall inside Hue `LCA004` Gamut C without harsh clipping.
6. **Pitch-to-Dim Mapping:** Mapped $\Delta \alpha \in [-35^\circ, +35^\circ]$ (with $\pm 3^\circ$ dead zone and `0.25f` exponential low-pass filter) piecewise around `baseBrightness` (`0%` at $-35^\circ$, `baseBrightness` inside $\pm 3^\circ$, `100%` at $+35^\circ$) so locking onto a dimmed or `OFF` bulb never jumps straight to 50%.
7. **Schema Alignment:** Used `AnchorId { BED, COUCH }`, `BulbCoordinate(u_x, w_y)`, and `MoodScene { title, palette_hex, assignments }` per `self_evaluation_hue_watch.md`, while preserving `"SOFA"` parsing compatibility in `AnchorId.fromName`.

---

## 4. Remaining TODOs

- **On-Watch Verification (Galaxy Watch 7 + Physical `LCA004` Bulbs):**
  - Sideload `wear-debug.apk` via Wireless ADB (`adb install`) and verify bonding (`createBond()`), `0007` TLV transitions, and `0002`/`0003`/`0005` fallback on physical bulbs.
  - Validate rotary bezel scroll sensitivity (`verticalScrollPixels / 1100f`) and haptic crispness on Watch 7 One UI Watch / Wear OS 5.
  - Run 2-second calibration in bedroom/living-room to capture real ENU vectors including static magnetic offsets.
- **UI Polish / Mapping Management:**
  - Allow reassigning discovered/bonded BLE MAC addresses directly onto existing `Nightstand` / `Ceiling` / `Floor` slots in `CalibrationScreen`.
- **Phase 2 & Stretch Goals (Out of Scope for Phase 1):**
  - FastAPI + PostgreSQL (`pgvector`) + `gemini-2.5-flash` voice/RAG backend returning `{ transcript, title, palette_hex, assignments }`.
  - Implement `HueBridgeClipV2Controller` and `VirtualRoomController` (`mock-room-service/`) behind `LightController`.
