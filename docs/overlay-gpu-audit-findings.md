# Overlay GPU audit findings

Date: 2026-12-30
Branch: feature/overlay-gpu-transform-audit
Scope: audit only; production PlayerView path remains unchanged.

## Confirmed repository state

- `OverlayGpuPreviewView.kt` exists and is a standalone single-input EGL renderer.
- `OverlayGpuTransformSnapshot.kt` is a read-only adapter and is not connected to MainActivity.
- MainActivity still owns one ExoPlayer + PlayerView per active video Overlay session.
- Existing Chroma Key is a Media3 `GlEffect`; it must remain upstream of the final compositor.
- No multi-input EGL renderer or production switch has been implemented.

## Transform parity blockers

The current snapshot must not yet be treated as an exact representation of PlayerView:

1. `canvasWidth` and `canvasHeight` are captured but not consumed by `applyTo()`.
2. The fitted PlayerView width/height are recorded but not passed to the GPU view. The current shader instead derives fit from source dimensions and the GPU TextureView dimensions. Those coordinate spaces are not guaranteed to match.
3. The adapter captures translation but not pivot values or the final view-to-parent matrix. Production transforms are applied around the PlayerView center; the shader's normalized-space transform is not yet proven equivalent for non-square canvases or rotated bounds.
4. `clipBounds` is a view-space clip. The current shader applies the resulting normalized values in source UV space before the texture matrix. This can differ when scale/rotation are applied and must not be considered crop parity.
5. The SurfaceTexture producer transform matrix is applied, but its interaction with the current crop and vertical coordinate convention still needs a pixel comparison.

Until these are resolved, the GPU layer must remain on PlayerView fallback. Do not change production transform/export equations to accommodate the shader.

## Media3 explicit Surface requirements

The AndroidX Media3 ExoPlayer API documents that video effects continue to be a supported pipeline when a Surface is passed directly, subject to the documented limitations. However, unlike SurfaceView/TextureView/SurfaceHolder output, direct Surface output requires the application to signal the output resolution to the video renderer using `Renderer.MSG_SET_VIDEO_OUTPUT_RESOLUTION` after configuring video effects. The caller must also clear the player's output with `setVideoSurface(null)` before the Surface is destroyed.

Implementation consequences:

- Keep the existing Media3 effects chain, including Chroma Key; do not port these effects into the final compositor.
- Do not attach a compositor Surface until the renderer target and output-resolution message path are implemented and verified against the exact Media3 dependency version.
- Perform player output attach/detach on the player's application looper.
- The compositor owns the Surface/SurfaceTexture lifetime; the player must detach before those objects are released.
- Preserve PlayerView as fallback for unsupported effects, failed Surface attachment, or lifecycle uncertainty.

Reference: AndroidX Media3 ExoPlayer API reference, `setVideoEffects` and `setVideoSurface` documentation:
https://developer.android.com/reference/androidx/media3/exoplayer/ExoPlayer

## Next safe implementation sequence

1. Build a multi-input EGL owner independently of MainActivity, with one OES texture/SurfaceTexture/Surface per input and one shared GL owner thread.
2. Add generation + source identity checks to every input callback and enforce owner-thread resource teardown.
3. Implement ordered per-layer draw passes, rebinding the active external OES texture for each pass.
4. Add a transform contract that represents the final PlayerView-to-parent matrix and view-space clip, rather than inferring these from source UV values.
5. Add an explicit Media3 Surface-output adapter that signals output resolution and proves the existing effects chain remains active.
6. Only then run geometric/pixel parity tests against PlayerView and export. Production integration remains gated until those tests pass.

## EGL owner-thread operation result safety

The multi-input renderer's synchronous GL dispatcher must not report a timeout after posting a resource operation while allowing that operation to continue in the background. A caller could otherwise treat a timed-out create/remove as failed even though the GL thread later mutates resource ownership. The dispatcher now waits for the posted task's actual result; `close()` retains its separate bounded shutdown protocol and leaves the GL thread alive if teardown does not complete.

## Safety boundary

This audit does not enable GPU rendering in MainActivity, does not alter the PlayerView production path, and does not modify export geometry, Chroma Key, playback, audio, or Overlay scrubbing.


## EGL presentation failure visibility

- `OverlayMultiInputEglRenderer.renderNow()` now checks the boolean result of
  `eglSwapBuffers()` instead of silently treating every draw as presented.
- Failed swaps log the EGL error code on the first failure and every 60th
  consecutive-count milestone, avoiding per-frame log flooding.
- The renderer deliberately does not destroy/recreate EGL resources from the
  draw callback. A bad surface or lost context needs an explicit lifecycle
  transition by its owner; automatic teardown here could race decoder surfaces.
- This is diagnostic hardening, not proof of runtime recovery. Device testing
  must still verify surface recreation and context-loss behavior.

## EGL construction failure cleanup

- EGL display initialization, config selection, and context creation now use temporary local handles. The renderer publishes them only after the complete context is valid; partial failures destroy any created context and terminate an initialized display.
- Shader compilation/linking now releases every shader and candidate program on failure. A failed link cannot leave a nonzero, unusable program that prevents a later start from retrying initialization.
- Swap failure logging now counts consecutive failures and resets after a successful presentation.
- These changes harden construction and diagnostics only. They do not implement automatic context-loss recovery; decoder surfaces must still be detached before an owner-controlled renderer rebuild.
