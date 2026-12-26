# LiquidDroid Glass Patches

A universal [Morphe](https://morphe.software) patch that brings [**LiquidDroid**](https://github.com/NiladriHazra/LiquidDroid)'s optical Liquid Glass engine to **any** Android app — featuring live window backdrop capture, an authentic AGSL port of LiquidDroid's optical lens shader (`lens.wgsl` & `RuneBackdrop.kt`), spring-driven contact lighting, adaptive frame-budget quality scaling, and a live in-app Glass Mixer.

### How to use this patch

Click the button below, or manually add this repository URL to **Morphe Manager**: `https://github.com/abdulrahhmann/morphe-liquiddroid`

<a href="https://morphe.software/add-source?github=abdulrahhmann/morphe-liquiddroid">
  <img src=".github/assets/add-to-morphe.svg" alt="Add to Morphe" height="48">
</a>

## Patches list

<!-- PATCHES_START -->
> **[v1.0.0](https://github.com/abdulrahhmann/morphe-liquiddroid/releases/tag/v1.0.0)**&nbsp;&nbsp;&middot;&nbsp;&nbsp;`dev`&nbsp;&nbsp;&middot;&nbsp;&nbsp;**1 patch** across **0 apps**&nbsp;&nbsp;&middot;&nbsp;&nbsp;[Full details](PATCHES.md)

| # | App | Patches | Version | Package |
|---|---|---|---|---|
| 1 | [**Universal**](PATCHES.md#universal) | 1 | — | — |
<!-- PATCHES_END -->

## Features

- **Universal Compatibility**: Works on any Android APK without app-specific fingerprints (auto-initializes via an internal `ContentProvider`, with optional Morphe patch-time defaults written to manifest metadata).
- **Authentic LiquidDroid Optical Pipeline**:
  - **Live Window Backdrop Capture (Android 12+ / API 31+)**: Captures the live view hierarchy behind floating chrome using hardware `RenderNode` display lists and LiquidDroid's downsampled `GlassSample` grid (`step = 1/2/3` based on blur radius), skipping `SurfaceView`/`TextureView` so video playback remains glitch-free.
  - **AGSL Port of `lens.wgsl` (Android 13+ / API 33+)**: Continuous rounded-corner SDF, exact circular-sag optical `rolloff(distance, height)`, LiquidDroid's calibrated bevel & inward refraction reach (`Clear`: 18 dp / 32.5 dp; `Regular` / `RegularLarge`: 20 dp / 60 dp), display-space luminance compression & chroma grading, feathered `edge_gloss` specular rims, and soft Gaussian-CDF (`tail`) exterior shadows.
  - **Graceful Platform Fallbacks**: Uses `RenderEffect` blur + subtle `1.025x` optical magnification + LiquidDroid directional sheen stroke on Android 12 (API 31–32), and a multi-pass optical Canvas renderer on Android 8–11 (API 26–30).
  - **Calibrated LiquidDroid Material Recipes**: `Regular`, `Clear`, `Panel`, `Frosted`, and `Reduced Transparency` (automatically respecting Android's reduced-transparency / battery-saver accessibility state), plus **Tinted Glass** preservation for prominent colored buttons and FABs.
  - **Spring-Driven Contact Lighting**: Analytical spring model ported from LiquidDroid's `dynamics.rs` (10 Hz press rise, 2 Hz release dissipation) driving the Gaussian contact disk and directional refractive wave front without interfering with app touch listeners.
  - **Adaptive Quality Controller & Live FPS Meter**: Direct port of LiquidDroid's `quality.rs` using `Window.OnFrameMetricsAvailableListener` (6-frame warmup, 24-frame sliding bitmasks, automatic step-down `Full → Balanced → Frosted` when frame budgets are missed, and 2 s cooldown + 3 s headroom recovery), plus an optional non-interactive live FPS readout.
- **Full Surface Coverage & Clean Restoration**:
  - Transforms toolbars, app bars, bottom navigation bars, tab bars, navigation drawers, cards, list rows (`RecyclerView`/`ListView`), buttons, FABs, chips, search/input fields, and secondary windows (`AlertDialog`, `BottomSheetDialog`, `PopupWindow`, dropdowns) via `WindowManagerGlobal`.
  - Leaves media views (`ImageView`, `VideoView`, `SurfaceView`, `TextureView`, `WebView`, `GLSurfaceView`) crisp and untouched, and cleanly restores every original drawable when toggled off.
- **Live In-App LiquidDroid Mixer** (draggable glass pill or 3-finger tap anywhere):
  - Switch Material Recipe, Appearance (`System` / `Light` / `Dark`), Quality (`Automatic` / `Full` / `Balanced` / `Frosted`), Refraction, Adaptive Color, Diffusion, Contact Light & Haptics, Floating Pill visibility, and Show FPS in real time.

## Building locally

- Run `./gradlew buildAndroid`
- The built patch bundle is generated at `patches/build/libs/patches-*.mpp`
- Apply the `.mpp` bundle using [Morphe Desktop](https://github.com/MorpheApp/morphe-desktop) or Morphe Manager.

## Attribution & License

- Optical shaders, material parameters, spring dynamics, adaptive quality controller, and backdrop grid sampling are ported from [NiladriHazra/LiquidDroid](https://github.com/NiladriHazra/LiquidDroid) (Apache License 2.0).
- LiquidDroid Glass Patches is licensed under the [GNU General Public License v3.0](LICENSE). See [NOTICE](NOTICE) for Morphe Section 7 terms and third-party attributions.
