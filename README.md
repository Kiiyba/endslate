# Endslate

A layer-based video editor with VFX for Android, built for short phone-shot social videos. It's a personal project, tuned for a Galaxy S22.

## Install

Open **Releases** on your phone and download the newest `endslate-N.apk`. Every push to `main` builds a new one automatically.

## How it's built

| Piece | Job |
|---|---|
| Kotlin + Jetpack Compose | App code and UI |
| Media3 ExoPlayer | Preview playback |
| Media3 Transformer | Export: decode → effects → encode |
| Media3 effects (OpenGL) | GPU layer compositing |

Layers store their position and size as fractions of the frame (0–1), not as pixels. That lets the small preview and the full-resolution export share the same maths.

## Milestones

- [x] **1:** Import a clip, trim it, add a draggable text layer, export to `Movies/Endslate`
- [x] **2:** Landscape editor: AE-style layer rows, multi-clip, split, text layers, sliding panels
- [x] **2.5:** Autosave, undo/redo, projects page (multiple saved projects)
- [ ] **3:** Keyframes for transform and opacity
- [ ] **4:** Background removal and greenscreen keyer
- [ ] **5:** Tracking, so layers stick to moving objects
- [ ] **6:** Colour adjustments and blend modes
