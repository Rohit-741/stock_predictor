# ClearView

An Android app that upscales video to as much as 4K, raises its frame rate and improves its colour, entirely on
the phone. It has no internet permission, so videos cannot leave the device.

## Features

- **AI upscaling** to 1080p, 1440p or 4K, as far as the phone's video encoder allows
  - *Fast* (QuickSRNet): sharpens clean 720p and 1080p footage
  - *Detail* (Real-ESRGAN general): rebuilds old, small or heavily compressed video
  - *Animation* (Real-ESRGAN anime video): anime and cartoons
- **Smooth motion**: 2x or 4x frame rate with AI in-between frames (RIFE), which skips scene cuts
- **Colour and detail**: exposure, contrast, highlights, shadows, saturation, vibrance, warmth, tint, sharpness,
  clarity, noise reduction, vignette, film grain, presets, and automatic enhancement
- Live preview, before/after test on a single frame with a time estimate, trimming
- Exports in the background; sound is kept; HDR is converted to SDR

## Build

Open this folder in Android Studio, or with JDK 17+ and the Android SDK installed:

    ./gradlew assembleRelease                 # app/build/outputs/apk/release/app-release.apk
    ./gradlew testDebugUnitTest               # logic tests
    ./gradlew connectedDebugAndroidTest       # real exports on a connected phone or emulator

On Windows use `gradlew.bat`. Needs Android 10 or later on a 64-bit device. The release build is signed with the
local debug key so that it can be installed directly; use your own key to publish it.

## How it works

Media3 Transformer handles decoding, sound, encoding and muxing. `effectsFor()` in `export/Exporter.kt` lists the
steps for each frame: smooth motion, noise reduction, AI upscaling, colour.

| Folder | Contents |
| --- | --- |
| `core/` | Size planning, tiling, automatic enhancement (plain Kotlin, unit tested) |
| `ai/` | Runs the TFLite networks on the GPU, falling back to the CPU |
| `gl/` | The OpenGL steps |
| `export/` | Reading video details, the Transformer set-up, the background service |
| `ui/` | Compose screens |

Things worth knowing before changing it:

- Frames are enlarged in overlapping 288 px tiles. Tiles that did not change since the last frame are reused.
- `OneFrameAhead` in `Exporter.kt` matters: without it, Media3 can drop the last frames of a slow export.
- RIFE only estimates motion, at 512x288; the full-size frames are then warped by a shader.
- Detail and Animation always enlarge 4x, so sources above a quarter of the output size are reduced first.
- `tools/convert_models.py` recreates the bundled networks from the published weights.

## Limits

- Much slower than real time, above all Detail at 4K. Test a frame first and process short clips.
- An interrupted export starts again from the beginning.
- The networks have a fixed idea of what detail looks like: they can invent texture and garble small text.

The bundled networks are the work of others under open-source licences: see
`app/src/main/assets/models/LICENSES.txt`.
