# Overlay GPU compositor: multi-input integration design

Status: implementation plan derived from the current production Overlay pipeline.
Scope: video Overlay layers only. Image Overlay remains on its existing ImageView path during the first GPU rollout.

## Production facts

- `MainActivity` owns one `OverlayPreviewSession` per active video clip.
- Each session currently owns an ExoPlayer and PlayerView.
- Active clips are sorted by `trackIndex`; their PlayerViews are attached to `previewFrameContainer` and assigned elevation using `visualGroupElevation("OVERLAY") + trackIndex * 0.01f`.
- `applyOverlayPreviewTransform()` resolves the production PlayerView size, alpha, scale, rotation and translation.
- `applyOverlayPreviewCropClip()` resolves crop through PlayerView.clipBounds.
- `buildOverlayPreviewEffects()` installs the existing Media3 GL effects, including Chroma Key and other layer effects, on each ExoPlayer.
- Image Overlay and image effects use a separate ImageView path.
- Source changes, active-clip changes and export suspension already stop/release Overlay players and remove their PlayerViews.

## Target topology

```
Main preview / master clock
  |
  +-- Overlay session A / Media3 decoder + existing Media3 effects
  |       -> private Surface -> SurfaceTexture A -> OES texture A
  |
  +-- Overlay session B / Media3 decoder + existing Media3 effects
  |       -> private Surface -> SurfaceTexture B -> OES texture B
  |
  +-- Overlay session N / Media3 decoder + existing Media3 effects
          -> private Surface -> SurfaceTexture N -> OES texture N

All OES inputs
  -> one EGL/GL owner thread
  -> ordered alpha composite (trackIndex, stable clip order)
  -> one transparent TextureView output
  -> previewFrameContainer
```

The compositor must draw each OES texture as a separate pass in ascending production layer order. It must not attempt to bind several external OES textures to one shader sampler simultaneously. A single shared shader program can be reused per pass by rebinding the active OES texture and updating that layer's transform uniforms.

## Layer contract

Every input layer needs:
- stable clip ID and source identity;
- monotonically increasing generation/epoch;
- decoder output Surface and owned SurfaceTexture/OES texture;
- source dimensions and SurfaceTexture transform matrix;
- resolved production transform snapshot;
- opacity and crop;
- track index plus stable tie-break order;
- visibility/active state.

The render owner must reject callbacks whose clip ID, source identity or generation no longer matches the current layer. Removing/replacing a clip must detach its player output first, then release its Surface, SurfaceTexture and GL texture on the GL owner thread. A stale frame callback must never update a newly assigned texture slot.

## Transform parity rules

- The compositor consumes the transform already resolved by CUPCAKE; it does not derive export geometry or redefine the preview transform.
- The adapter must capture the final post-layout PlayerView values only after layout and crop application complete.
- Non-uniform scale, unsupported clipping, or any transform the shader cannot represent must keep that layer on PlayerView fallback until support is proven.
- The GPU pass must account for the SurfaceTexture producer matrix, view/canvas coordinate direction, rotation pivot and premultiplied-alpha convention.
- Crop must remain clipping, not rescaling.
- The current single-input shader's fit/rotation equations are not approved as production-equivalent merely because they compile.

## Effects and Media3 boundary

Keep `buildOverlayPreviewEffects()` and the existing per-player Media3 effects as the source of truth. The compositor is a final composition stage, not a replacement Chroma Key/color-effect implementation. Before connecting a decoder to a compositor input Surface, verify that the exact Media3 version and configured video-effect chain continue to execute when the player output is changed from PlayerView to an explicit Surface. If not, retain PlayerView for that session; do not silently drop effects.

## Resource and fallback policy

- Start with a small configurable maximum number of simultaneous GPU video inputs; excess layers remain on PlayerView fallback.
- Never allocate an input for an image clip.
- Allocate only for clips active at the master timeline position.
- Reuse a slot only after the old producer has detached and its generation has advanced.
- Clear OES textures and cached frame state on source replacement, clip removal, project reset, export suspension and view destruction.
- Keep PlayerView path available behind a rollout gate until device tests confirm parity and stability.
- Do not create a second player/decoder solely for GPU preview; re-route the existing session's output only when the full lifecycle is supported.

## Required validation before production switch

1. One video layer: portrait, landscape and square sources.
2. Two and then several layers: ordering, overlap, opacity and transparent pixels.
3. Crop, rotation, scale, translation and zoom animation at different canvas aspect ratios.
4. Chroma Key and every currently supported video effect.
5. Image Overlay interleaved with video Overlay, preserving existing image order/effects.
6. Source replacement, trim, split, deletion, project switch and export suspension while frames are arriving.
7. Repeated attach/detach and Activity pause/resume; verify no GL thread violation, stale callback, leaked Surface or unbounded texture growth.
8. Pixel/geometric comparison against PlayerView preview and exported output on the target INFINIX X6873.

## Current rollout boundary

This commit documents the integration contract only. The experimental single-input view remains standalone, PlayerView remains the production renderer, and no user-facing rendering path is changed by this design note.
