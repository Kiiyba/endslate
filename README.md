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
- [x] **5:** Audio layers (each clip's sound is its own linked layer; music rows; keyframeable volume in dB), waveforms, media pool (viewer, in/out, Insert / Overwrite / Add)
- [x] **4:** Real layer stacking (every overlapping clip plays and composites; preview player pool + export compositor) and multi-select (touch-and-hold, tap to toggle; move/split/duplicate/delete together)
- [x] **3:** Keyframes. Every editable property is a track (position, scale, rotation, opacity, text size) with AE-style ◆ keys, easing, and pinch/twist on the preview

## Roadmap

**Next (decided):**
- **Trim mode** (toolbar toggle, DaVinci-style). Dragging a tail out pushes every layer after it, and dragging a head in pulls them back, so no gaps are left. Sliding the middle of a clip slips it (same place and length, different source frames). Layers spanning the edit point stay untouched.
- **Replace clip** (media pool). Swaps the source and keeps position, frame count, transforms, keyframes and everything else. If the new source is too short, it fills what it can and the clip shortens.
- **Copy / paste layer properties.** Paste opens a checklist (Resolve-style) and works onto multiple layers. Keyframes come along.

**Later:**
1. **Full-screen preview:** double-tap the preview. Vertical edits rotate to fill the screen; horizontal edits stay horizontal.
2. **Drag from the media pool** straight onto the timeline (same as Add).
4. **Transform tools:** corner pin, skew, flip, uniform and non-uniform scale. Every new parameter is keyframeable by default.
6. Background removal and greenscreen keyer, tracking, colour.
