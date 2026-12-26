<div align="center">

# LiquidDroid Glass

**Universal Liquid Glass optical engine for any Android app — packaged for [Morphe](https://morphe.software).**

[![Release](https://img.shields.io/github/v/release/abdulrahhmann/morphe-liquiddroid?style=flat-square&label=release&color=0a84ff)](https://github.com/abdulrahhmann/morphe-liquiddroid/releases/latest)
[![Android](https://img.shields.io/badge/Android-12%2B%20recommended%20(8%2B%20supported)-3ddc84?style=flat-square&logo=android&logoColor=white)](https://github.com/abdulrahhmann/morphe-liquiddroid/releases/latest)
[![License](https://img.shields.io/badge/License-GPLv3-blue?style=flat-square)](LICENSE)

Ports [**NiladriHazra/LiquidDroid**](https://github.com/NiladriHazra/LiquidDroid)'s optical lens shader (`lens.wgsl`), live `RenderNode` backdrop capture (`RuneBackdrop`), analytical spring contact lighting (`dynamics.rs`), and frame-budget adaptive quality controller (`quality.rs`) into a zero-fingerprint universal Morphe patch.

<br>

<a href="https://morphe.software/add-source?github=abdulrahhmann/morphe-liquiddroid">
  <img src=".github/assets/add-to-morphe.svg" alt="Add to Morphe" height="48">
</a>

</div>

---

## Install in Morphe Manager

1. Open **Morphe Manager** → **Sources** → **+** → **Remote**.
2. Paste this source URL and tap **Add**:
   ```text
   https://raw.githubusercontent.com/abdulrahhmann/morphe-liquiddroid/dev/patches-bundle.json
   ```
   *(Alternatively, add `https://github.com/abdulrahhmann/morphe-liquiddroid` with **Pre-release patches** enabled, or import `patches-*.mpp` locally from [Releases](https://github.com/abdulrahhmann/morphe-liquiddroid/releases/latest).)*
3. Enable **Settings → Advanced → Expert mode**, select any APK, tick **LiquidDroid Glass**, and tap **Patch**.
4. Inside any patched app, tap the floating **LD** glass pill (or **3-finger tap** anywhere) to open the live **LiquidDroid Mixer**.

---

## Patches

<!-- PATCHES_START -->
> **[v1.1.0](https://github.com/abdulrahhmann/morphe-liquiddroid/releases/tag/v1.1.0)**&nbsp;&nbsp;&middot;&nbsp;&nbsp;`dev`&nbsp;&nbsp;&middot;&nbsp;&nbsp;**1 patch** across **0 apps**&nbsp;&nbsp;&middot;&nbsp;&nbsp;[Full details](PATCHES.md)

| # | App | Patches | Version | Package |
|---|---|---|---|---|
| 1 | [**Universal**](PATCHES.md#universal) | 1 | — | — |
<!-- PATCHES_END -->

---

## Highlights

### Optical Pipeline
| Android Version | Rendering Path |
|---|---|
| **Android 13+ (API 33+)** | Live `RenderNode` backdrop capture → LiquidDroid `GlassSample` downsampled grid → pre-blur → **AGSL port of `lens.wgsl`** (continuous corners, circular-sag refraction, luminance/chroma grading, feathered `edge_gloss`, spring contact light). |
| **Android 12 (API 31–32)** | Live `RenderNode` backdrop capture → `RenderEffect` blur + `1.025×` optical magnification + LiquidDroid directional sheen rim. |
| **Android 8–11 (API 26–30)** | Multi-pass optical Canvas glass with continuous corner silhouette, meniscus sheen, and spring contact glow. |

### Material Recipes
| Recipe | Optical Behavior |
|---|---|
| **Regular** | Calibrated diffusion (`12.25 dp`), `20 dp` bevel / up to `60 dp` inward reach, and display-space luminance compression. |
| **Clear** | Low diffusion (`0.78–1.45 dp`), crisp `18 dp` refracting rim, and optional wide 4-tap scatter at `Full` quality. |
| **Panel** | Higher opacity veil (`72%–79%`) for readable dialogs, sheets, and dense text. |
| **Frosted** | Backdrop blur and directional edge sheen with refraction disabled. |
| **Reduced** | Opaque fills with crisp boundaries (also auto-enabled when system Reduced Transparency or Battery Saver is active). |

### Surface Coverage & Live Controls
- **Universal**: Auto-initializes via an internal `ContentProvider` with zero app-specific fingerprints; transforms toolbars, bottom bars, tabs, cards, `RecyclerView` items, buttons, FABs (preserving brand colors as **Tinted Glass**), dialogs, bottom sheets, and popups while keeping media views (`ImageView`, `VideoView`, `SurfaceView`, `TextureView`, `WebView`) untouched.
- **Adaptive Quality & FPS Readout**: Tracks `FrameMetrics` using LiquidDroid's 24-frame sliding-window controller (`Full → Balanced → Frosted` step-down with cooldown/recovery) plus an optional non-interactive FPS badge.
- **Live Glass Mixer**: Switch Material Recipe, Appearance (`System` / `Light` / `Dark`), Quality (`Auto` / `Full` / `Balanced` / `Frosted`), Diffusion, Refraction, Adaptive Brand Tint, Contact Light, Haptics, Floating Pill visibility, and Show FPS in real time—or toggle off to cleanly restore every original view.

---

## Building Locally

```bash
./gradlew buildAndroid
```

The compiled bundle is written to `patches/build/libs/patches-*.mpp`.

---

## Credits & License

- Optical shaders, material calibration, spring dynamics, adaptive quality controller, and backdrop grid sampling are ported from [**NiladriHazra/LiquidDroid**](https://github.com/NiladriHazra/LiquidDroid) (Apache License 2.0).
- **LiquidDroid Glass Patches** is licensed under the [GNU General Public License v3.0](LICENSE). See [NOTICE](NOTICE) for Morphe Section 7 terms and third-party attributions.
