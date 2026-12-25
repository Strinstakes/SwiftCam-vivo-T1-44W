# SwiftCam for vivo T1 44W (`vivo V2153`)

A minimal, zero-cache Camera2 Android app built and tuned specifically for **vivo T1 44W (`vivo V2153`) running Android 14 / Funtouch OS 14**.

- **Tiny footprint**: ~`298 KB` R8-shrunk release APK (`minSdk 31`, `targetSdk 34`), using Android framework Views + Camera2 directly with no Material/AppCompat/Compose overhead.
- **Zero disk cache (`0 B`)**: Photos, HDR outputs, DNGs, and MP4 videos stream directly into `DCIM/SwiftCam` via `MediaStore` (`IS_PENDING` atomic commits) with in-memory micro-thumbnails and orphan cleanup (`SwiftCamApp` / `MediaStorage`).
- **Instant video recording**: [`VideoRecorderEngine`](app/src/main/java/com/swiftcam/vivo/camera/VideoRecorderEngine.kt) keeps a pre-warmed persistent `MediaCodec` input surface + `MediaRecorder` attached in the session so tapping Record starts immediately without the 2–3s cold HAL rebuild delay, with live Pause/Resume and in-video JPEG snapshots.
- **Fast shutter & Pro controls**:
  - **Photo Modes**: `AUTO` (dynamic low-light FPS headroom), `FAST` (shutter-priority Auto-ISO solver via [`ExposureMath`](app/src/main/java/com/swiftcam/vivo/camera/ExposureMath.kt) up to `1/500s`), and `PRO` (EV-matched manual shutter / ISO 50+ / manual focus / optional 10-bit RAW DNG).
  - **Video Modes**: `AUTO` and `PRO` manual exposure/focus.
  - **HDR Mode**: Off by default for zero shutter lag; toggleable in Settings (supports HAL `SCENE_MODE_HDR` or striped low-RAM 3-frame [`HdrFusionProcessor`](app/src/main/java/com/swiftcam/vivo/hdr/HdrFusionProcessor.kt)).
- **Automatic Low-Light Night MFNR (`PHOTO AUTO` only)**: [`NightMfnrProcessor`](app/src/main/java/com/swiftcam/vivo/hdr/NightMfnrProcessor.kt) triggers automatically above a configurable ISO threshold (and never runs in `FAST` mode): 4-thread coarse-to-fine pyramid alignment across 4–6 burst frames, motion ghost rejection, edge-preserving chroma cleanup, black-anchored natural contrast LUT (preserving authentic dark shadows), and dark-zone coring sharpening.
- **Clean UX & Viewfinder**: Synchronized [`AspectSurfaceView`](app/src/main/java/com/swiftcam/vivo/ui/AspectSurfaceView.kt) swaps cleanly across `4:3` Photo and `16:9` Video transitions, non-blocking async camera pause for fast gallery transitions, and direct viewer package resolution (`Google Photos` / `Vivo Album` / system default).

## Verified `vivo V2153` Hardware Diagnostics (Android 14 / API 34)

Measured directly via [`DeviceProfiler`](app/src/main/java/com/swiftcam/vivo/camera/DeviceProfiler.kt) on `vivo V2153`:

- **Cam 0 · Rear (`LEVEL_3`)**:
  - Photo / HighRes JPEG / Max YUV / Max RAW / Pixel Array: `4080x3072`
  - Manual Shutter (`1/12864s .. 10.5s`), Manual ISO (`50 .. 3200`), RAW DNG (`Yes`)
  - HAL Scene HDR (`Yes`), Vendor Ext HDR (`No`), Camera2 HAL EIS (`No`)
  - FPS Ranges: `[10,10], [15,15], [15,24], [24,24], [15,30], [30,30]`
- **Cam 1 · Front (`LEVEL_3`)**:
  - JPEG / YUV / RAW / Pixel Array: `2304x1728`
  - Manual Shutter (`1/19430s .. 0.6s`), Manual ISO (`50 .. 800`), RAW DNG (`Yes`)
  - FPS Ranges: `[10,10], [15,15], [15,24], [24,24], [10,30], [14,30], [30,30]`

## Build & Test

Requires **Android SDK 34** (`build-tools 34.0.0`), **JDK 17**, and **Gradle 8.8+**.

```bash
gradle testDebugUnitTest assembleDebug
```

To produce a signed release APK, either set `SWIFTCAM_KS_FILE`, `SWIFTCAM_KS_PASS`, `SWIFTCAM_KEY_ALIAS`, and `SWIFTCAM_KEY_PASS` environment variables or add `keystore/signing.properties` (gitignored), then run:

```bash
gradle assembleRelease
```
