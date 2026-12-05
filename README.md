# CineGate — Pro Cinema Camera for Android

[![Android](https://img.shields.io/badge/Android-7.0%2B%20(API%2024)-3DDC84?logo=android&logoColor=white)](#download)
[![Camera2](https://img.shields.io/badge/Camera2-Direct%20HAL-F59E0B)](#tiered-hardware-capability-engine)
[![OpenGL ES 3.0](https://img.shields.io/badge/OpenGL%20ES-3.0%20Shaders-38BDF8)](#pro-cinematography-features)

**CineGate** is a native Android pro-cinema camera built with **Kotlin**, direct **Camera2**, **OpenGL ES 3.0** shaders, and **C++ NDK** hooks. It brings Open Gate video, Log color profiles, live `.cube` 3D LUT monitoring, GPU cinematography scopes, and optional Tier 1 CinemaDNG RAW capture across flagship `LEVEL_3` phones down to mid-range `LIMITED` HAL devices.

---

## Download

### Option 1: Direct APK Download
[![Download CineGate APK](https://img.shields.io/badge/Download_APK-CineGate_v1.0-F59E0B?style=for-the-badge&logo=android&logoColor=0A0A0C)](docs/CineGate-v1.0.apk)

*(You can also download from the **Releases** tab on the right side of this repository once uploaded.)*

### Option 2: Download Website (GitHub Pages)
This repository includes a ready-to-host download website in [`docs/index.html`](docs/index.html). After pushing to GitHub:
1. Export your APK from AI Studio's **Settings** menu, rename it to `CineGate-v1.0.apk`, and upload it into the `docs/` folder in GitHub (click **Add file → Upload files** inside `docs/`).
2. Open your repository's **Settings → Pages**, set **Source** to **Deploy from a branch** → `main` → `/docs`, and click **Save**. Your download website and README download button will both serve `CineGate-v1.0.apk` directly.

### How to Install on Android
1. Download `CineGate-v1.0.apk` on your Android phone (Android 7.0 / API 24 or higher).
2. Tap the downloaded APK and allow **Install unknown apps** for your browser or file manager if prompted.
3. Open **CineGate** and grant **Camera** and **Microphone** permissions so the hardware profiler can inspect your lenses.

---

## Tiered Hardware Capability Engine

On startup, `DeviceCapabilityProfiler` inspects every rear and front lens via `CameraCharacteristics` and unlocks the highest pipeline supported by your hardware:

| Tier | Target Hardware | Capabilities Unlocked |
| :--- | :--- | :--- |
| **Tier 1 — Flagship RAW** | `LEVEL_3` / `FULL` + `RAW_SENSOR` | Uncompressed CinemaDNG RAW sequence via C++ NDK ring buffer, native 10-bit HLG/Log, full active-array Open Gate |
| **Tier 2 — 10-Bit HEVC** | `FULL` Camera2 (no RAW) | 10-bit H.265/HEVC high-bitrate encoding, full 4:3 Open Gate surface streams, full manual Camera2 control |
| **Tier 3 — Log-Sim** | Mid-range `LIMITED` HAL (Exynos / MediaTek) | Simulated 4:3 Open Gate, OEM de-processing (`EDGE_MODE_OFF`, `NOISE_REDUCTION_MODE_OFF`), real-time GLES 3.0 Log curve + high-bitrate HEVC |

---

## Pro Cinematography Features

- **Direct Camera2 Manual Controls:** 180° shutter angle lock or manual shutter speed, clamped ISO, smooth manual rack focus, Kelvin & Tint white balance matrix, 24/25/30/60 fps, and toggleable OIS/EIS.
- **OpenGL ES 3.0 Pipeline:** Real-time Log tone-mapping shader, `.cube` 3D LUT loader for live monitoring (clean Log recording with optional Bake LUT), Sobel Focus Peaking, IRE False Color, Zebras, Anamorphic de-squeeze, and live RGB/Luma Histogram.
- **Gallery-Ready Recording & Audio:** Hardware `MediaCodec` H.265/H.264 recording with 0-based synchronized A/V timestamps, 48 kHz stereo PCM audio with preamp gain and VU meters, external USB-C SSD support via Storage Access Framework, and live thermal/frame-drop telemetry.
