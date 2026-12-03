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

- [x] **1:** Import, trim, draggable text, export
- [x] **2:** Landscape editor: AE-style layer rows, multi-clip, split, text layers, sliding panels
- [x] **2.5:** Autosave, undo/redo, projects page (multiple saved projects)
- [x] **3:** Keyframes. Every editable property is a track (position, scale, rotation, opacity, text size) with AE-style ◆ keys, easing, and pinch/twist on the preview

## Roadmap

1. **Full-screen preview:** double-tap the preview. Vertical edits rotate to fill the screen; horizontal edits stay horizontal.
2. **Media pool:** every shot added to a project lives in a floating media-pool window, which replaces the add-clip button. Tap to play any clip. Later: in/out points in the pool, then insert or overwrite into the timeline (Avid/Resolve style).
3. **Multi-select:** tap to toggle selection, then move, cut or duplicate several layers together.
4. **Transform tools:** corner pin, skew, flip, uniform and non-uniform scale. Every new parameter is keyframeable by default.
5. **Real multi-video compositor:** picture-in-picture and opacity over other clips, not just over black.
6. Background removal and greenscreen keyer, tracking, colour.
