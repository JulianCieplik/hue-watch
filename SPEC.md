# VectorGlow — Standalone Wear OS Spatial Light Controller

> **Target IDE:** Google Antigravity IDE (Agentic Development)  
> **Target Hardware:** Samsung Galaxy Watch 7 (Wear OS, Bluetooth 5.3, Digital Touch Bezel)  
> **MVP Lights:** 3x Philips Hue White & Color Ambiance Bluetooth Bulbs (Model `LCA004`, Direct BLE GATT)  
> **License:** MIT or Apache-2.0 (Open Source — trademark-safe naming, no "Philips/Hue" in primary brand)

---

## 1. Project Overview & Goals

**VectorGlow** is a standalone Wear OS application that lets users control smart lights from stationary anchor points—specifically **Bed** and **Sofa**—by pointing their forearm at a lamp, raising/lowering their arm to dim, scrubbing a circular rotating color palette with the watch bezel, and running spatial wrap-around animations across the mapped light field.

### Core Architectural Principles
1. **Standalone First (No Bridge or Phone Required for MVP):** The Galaxy Watch 7 communicates directly with 3 bonded Hue bulbs over Bluetooth Low Energy (`BluetoothGatt`).
2. **Backend-Agnostic `LightController` Interface:** All spatial math, gesture state machines, and UI are strictly decoupled from the transport layer so `HueBridgeClipV2Controller` (future) and `VirtualRoomLightController` (stretch goal) drop in with zero UI/math refactoring.
3. **Eyes-Closed / Nighttime Friendly:** Pure black OLED UI (`#000000`), minimal dim red/amber accents, and haptic-first feedback so users can operate lights from bed at 03:00 without looking at the screen.
4. **Battery-Safe Sensor Lifecycle:** Sensors and BLE connections are only active while the app is in the foreground, with automatic idle timeouts.

---

## 2. System Architecture & Repository Structure

```text
vectorglow/
├── SPEC.md
├── README.md                    # Wireless ADB sideloading & BLE bonding guide
├── wear/                        # Standalone Wear OS App (Kotlin + Jetpack Compose)
│   ├── src/main/java/com/vectorglow/
│   │   ├── data/
│   │   │   ├── model/           # LightTarget, AnchorProfile, Palette, AnimationMode
│   │   │   └── storage/         # DataStore / EncryptedSharedPreferences
│   │   ├── domain/
│   │   │   ├── math/            # 3D vector projection, cosine similarity, (u, w, theta)
│   │   │   ├── gesture/         # Aiming -> Dimming -> Idle state machine
│   │   │   └── animation/       # Cyclic palette sampler & directional/circular engine
│   │   ├── hardware/
│   │   │   ├── LightController.kt           # Transport-agnostic interface
│   │   │   ├── BleLightController.kt        # Direct Hue BLE GATT + per-MAC write queue
│   │   │   ├── ClipV2LightController.kt     # [Future] Hue Bridge REST / Entertainment API
│   │   │   └── VirtualRoomController.kt     # [Stretch] WebSocket/HTTP client for N-lamp mock
│   │   ├── sensor/
│   │   │   └── OrientationTracker.kt        # TYPE_ROTATION_VECTOR -> world-space forearm vector
│   │   └── ui/
│   │       ├── theme/           # Pure black OLED nighttime theme
│   │       ├── AimingScreen.kt  # Live pointing + pitch-to-dim + dot map
│   │       ├── PaletteScreen.kt # Rotating color ring + bezel input + light pinning
│   │       ├── AnimationScreen.kt # Direction selector + speed/phase bezel control
│   │       └── CalibrationScreen.kt # 2-second sample averaging per bulb
│   └── src/test/                # Unit tests for vector math, hysteresis, & GATT queueing
└── mock-room-service/           # [Stretch Goal] Python FastAPI + Web Canvas + Gemini API
```

---

## 3. Core Data Models

```kotlin
enum class AnchorId { BED, SOFA }

data class LightTarget(
    val id: String,                      // BLE MAC address (e.g., "F6:4A:14:8A:C5:56") or virtual ID
    val name: String,                    // e.g., "Ceiling", "Nightstand", "Floor"
    val directionVector: FloatArray,     // Normalized 3D unit vector [x, y, z] in world space (ENU)
    val coneThresholdCos: Float = 0.90f, // ~25.8 deg cone tolerance
    val pinnedPaletteOffset: Float? = null // Optional fixed slot [0.0, 1.0) on rotating color wheel
)

data class AnchorProfile(
    val id: AnchorId,
    val targets: List<LightTarget>
)

data class LightState(
    val isOn: Boolean,
    val brightness: Float,               // 0.0f..1.0f
    val cieX: Float? = null,             // CIE 1931 x (0.0f..1.0f)
    val cieY: Float? = null,             // CIE 1931 y (0.0f..1.0f)
    val mirek: Int? = null               // Color temperature (153..500)
)

enum class AnimationMode {
    LEFT_TO_RIGHT,
    RIGHT_TO_LEFT,
    DOWN_TO_UP,
    UP_TO_DOWN,
    CIRCULAR_CW,
    CIRCULAR_CCW
}
```

---

## 4. Hardware Transport Layer (MVP: Direct BLE GATT)

### 4.1 Verified Philips Hue BLE GATT Specification
Tested and verified on `LCA004` bulbs (Software `1.116.5`):

* **Primary Light Control Service UUID:** `932c32bd-0000-47a2-835a-a8d455b859dd`
* **Characteristics:**
  * `932c32bd-0002-47a2-835a-a8d455b859dd` — **Power:** 1 byte (`0x00` = Off, `0x01` = On)
  * `932c32bd-0003-47a2-835a-a8d455b859dd` — **Brightness:** 1 byte (`0x01` = Min, `0xFE` = Max)
  * `932c32bd-0004-47a2-835a-a8d455b859dd` — **Color Temp:** 2 bytes (little-endian mirek)
  * `932c32bd-0005-47a2-835a-a8d455b859dd` — **Color (CIE xy):** 4 bytes (`uint16_le(x * 65535)`, `uint16_le(y * 65535)`)
  * `932c32bd-0007-47a2-835a-a8d455b859dd` — **Combined State (TLV):** Packs power, brightness, and color into a single atomic write (preferred for smooth dimming and animations).

### 4.2 Wear OS BLE Constraints & Mitigations
1. **OS-Level Bonding:** Bulbs reject writes unless bonded. App must scan for `Hue color lamp` devices and invoke `device.createBond()`.
2. **Sequential Per-MAC Write Queue:** Android `BluetoothGatt` drops concurrent writes on the same connection. Implement a coroutine-based queue per MAC address that awaits `onCharacteristicWrite` before dispatching the next packet.
3. **Coalescing / Throttling:** During live pitch-to-dim or bezel scrubbing, coalesce pending updates to the **latest** state per bulb at a max rate of **1 write per 100–150 ms**.
4. **Auto-Reconnect:** Wear OS drops idle GATT connections after ~30 seconds. Monitor `onConnectionStateChange` and transparently reconnect when the user interacts.

---

## 5. Spatial Math & Gesture Engine

### 5.1 3D Vector Pointing (Gimbal-Lock Free)
To work reliably while lying on your back, side, or stomach in bed:
1. Read `Sensor.TYPE_ROTATION_VECTOR` (fused accelerometer + gyro + magnetometer).
2. Convert to a $3 \times 3$ rotation matrix $R$ via `SensorManager.getRotationMatrixFromVector`.
3. Extract the watch's local forearm axis $\mathbf{a}_{\text{local}}$ (configurable `+X` or `-X` for left/right wrist and crown orientation) and transform to world coordinates (East-North-Up):
   $$\mathbf{v}_{\text{live}} = R \cdot \mathbf{a}_{\text{local}}$$
4. Normalize $\mathbf{v}_{\text{live}}$ and compute cosine similarity against every calibrated target $\mathbf{v}_i$ in the active `AnchorProfile`:
   $$s_i = \mathbf{v}_{\text{live}} \cdot \mathbf{v}_i$$
5. **Target Lock with Hysteresis:**
   * Lock onto target $i$ if $s_i > \text{coneThresholdCos}$ (default $0.90$, $\approx 25.8^\circ$) and $s_i$ is the highest score.
   * Maintain lock until $s_i < 0.85$ ($\approx 31.8^\circ$) to prevent edge jitter.
   * Trigger a **double-tap haptic buzz** upon lock.

### 5.2 Calibration Flow (Per Anchor Profile)
* User selects `BED` or `SOFA`, selects a bonded bulb (which briefly pulses to identify itself), points at it for **2 seconds**, and the app averages ~50 normalized $\mathbf{v}_{\text{live}}$ samples to bake in static local magnetic distortion (e.g., mattress springs).

### 5.3 Pitch-to-Dim State Machine
* **Trigger / Clutch:** Launch app via Watch 7 double-press Home button.
* **States:**
  * `AIMING`: Tracks $\mathbf{v}_{\text{live}}$. Once locked onto a bulb, user taps screen or holds wrist steady for 400 ms to enter `DIMMING`.
  * `DIMMING`: Target stays locked. Track change in world elevation angle $\Delta \alpha = \arcsin(v_{\text{live}, z}) - \alpha_{\text{lock}}$. Map $\Delta \alpha \in [-35^\circ, +35^\circ]$ to brightness $[0\%, 100\%]$ with a small dead zone ($\pm 3^\circ$) and low-pass filter. Emit subtle haptic ticks every 5% step.
  * **Bed Mode Night-Safe Ramp:** If turning a bulb on from `OFF` in `BED` profile, initialize at **1% warm amber/red** before ramping brightness.
  * `IDLE / AUTO-EXIT`: Automatically unregister sensors, close BLE connections, and exit after **10 seconds** of inactivity (disabled while an active animation timer is running).

---

## 6. Rotating Color Palette UI & Light Pinning

* **Visual Design:** Circular color ring around the perimeter of the Watch 7 screen on a `#000000` background.
* **Bezel Control:** Bind Wear OS `onRotaryScrollEvent` (Galaxy Watch 7 touch bezel) to rotate the palette smoothly with subtle haptic detents at each color stop.
* **Two Pinning Modes:**
  1. **Single-Light Lock:** Point at or tap a light, rotate the bezel to preview colors live on that bulb, and tap to **fix** the color.
  2. **Multi-Light Harmony Rotation:** Pin all 3 lights to specific angular offsets (`pinnedPaletteOffset`) around the ring. Rotating the bezel shifts all pinned lights simultaneously around the palette while preserving their relative color spacing.

---

## 7. Spatial Directional & Circular Wrap-Around Animations

Using the already-calibrated 3D vectors $\mathbf{v}_i$ from the active `AnchorProfile`, compute a 2D light field with zero extra setup:

1. **Field Center:** $\mathbf{c} = \frac{\sum \mathbf{v}_i}{\|\sum \mathbf{v}_i\|}$.
2. **Tangent Basis:** Construct local horizontal right axis $\mathbf{r} = \frac{\mathbf{c} \times \mathbf{u}_{\text{up}}}{\|\mathbf{c} \times \mathbf{u}_{\text{up}}\|}$ and local vertical up axis $\mathbf{u} = \mathbf{r} \times \mathbf{c}$.
3. **2D & Polar Projection:** Project each light $\mathbf{v}_i$ onto $(\mathbf{r}, \mathbf{u})$ and min-max normalize across all mapped lights to $[0, 1]$:
   * $u_i \in [0, 1]$ (Left to Right)
   * $w_i \in [0, 1]$ (Bottom to Top)
   * $\theta_i = \frac{\operatorname{atan2}(w_i - 0.5,\; u_i - 0.5)}{2\pi} \bmod 1$ (Polar angle around center)
4. **Cyclic Palette Sampling:** Let $P(t)$ be a cyclic color palette defined for $t \in [0, 1)$ with seamless wrap-around. As phase $\phi \in [0, 1)$ advances over time (or is manually scrubbed with the touch bezel):
   * **Left $\rightarrow$ Right:** $P((u_i - \phi) \bmod 1)$
   * **Right $\leftarrow$ Left:** $P((u_i + \phi) \bmod 1)$
   * **Down $\uparrow$ Up:** $P((w_i - \phi) \bmod 1)$
   * **Up $\downarrow$ Down:** $P((w_i + \phi) \bmod 1)$
   * **Circular (CW / CCW):** $P((\theta_i \pm \phi) \bmod 1)$
5. **Watch UI & Battery Guard:** Display a minimal dot map of $(u_i, w_i)$ inside the rotating ring showing live colors and wave direction. Run animations in an active foreground session with a configurable auto-stop timer (e.g., 15 / 30 / 60 min).

---

## 8. Stretch Goal: N-Lamp Virtual Mock Service + Gemini AI Scene & ASCII Engine

Once the 3-bulb BLE MVP is complete, add a local virtual room service behind the same `LightController` interface (`VirtualRoomController`):

* **Virtual Room Server (`mock-room-service/`):**
  * Lightweight Python FastAPI + WebSocket server + HTML5 Canvas room visualizer.
  * Configurable for **$N$ virtual lamps** (e.g., 10, 50, or a $10 \times 10$ = 100-lamp ceiling/wall grid) with known $(u_i, w_i)$ coordinates.
* **Gemini AI Scene & Pattern Generation:**
  * Prompt Gemini to generate rich spatial scenes, multi-stop cyclic palettes, or **scrolling ASCII / pixel-art frames** (e.g., waves, rain, text, geometric patterns) mapped directly onto the $N$-lamp $(u, w)$ grid.
  * The Watch 7 acts as the live physical controller—spinning the touch bezel to scrub frames, reverse direction, or dim the entire virtual room in real time.

---

## 9. Antigravity IDE Implementation Phases

* **Phase 1 — BLE Foundation & Sensor Logger:**
  * Scaffold Wear OS Kotlin/Compose project.
  * Implement `LightController` and `BleLightController` with per-MAC sequential GATT write queue and `0002`/`0003`/`0005`/`0007` encoders.
  * Deploy via wireless ADB to Watch 7 and verify toggling/dimming all 3 physical `LCA004` bulbs.
* **Phase 2 — Spatial Math, Calibration & Pitch-to-Dim:**
  * Implement `OrientationTracker`, 3D vector math, and unit tests.
  * Build `CalibrationScreen` (`BED` / `SOFA` profiles) and `AimingScreen` with haptic lock + pitch-to-dim.
* **Phase 3 — Rotating Color Palette & Spatial Animations:**
  * Build `PaletteScreen` with `onRotaryScrollEvent` bezel control and single/multi-light pinning.
  * Build `AnimationScreen` with $(u, w, \theta)$ projection, 6 wrap-around motion modes, dot-map preview, and foreground timer.
* **Phase 4 — Stretch Goal (Virtual N-Lamp Mock + Gemini):**
  * Build `mock-room-service` (FastAPI + browser canvas) and `VirtualRoomController`.
  * Add Gemini prompt endpoint for generating spatial palettes and 100-lamp ASCII/pixel animations.
