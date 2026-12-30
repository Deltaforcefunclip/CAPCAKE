# Media3 explicit Surface bridge

Date: 2026-12-30
Branch: feature/overlay-gpu-transform-audit

## Dependency verified

The app pins all Media3 modules to `1.12.0-beta01`:
- media3-exoplayer
- media3-ui
- media3-transformer
- media3-effect

The isolated bridge uses the ExoPlayer renderer APIs:
- `getRendererCount()`, `getRendererType()`, and `getRenderer()`;
- `createMessage(Renderer)`;
- `Renderer.MSG_SET_VIDEO_OUTPUT_RESOLUTION` with Android `Size`;
- `Player.COMMAND_SET_VIDEO_SURFACE` and `setVideoSurface(Surface?)`.

The output-resolution message is sent after the caller has configured the Media3 video effects chain. The bridge accepts only the default `MediaCodecVideoRenderer`, because Media3 documents the video-effects pipeline as unsupported for custom/extension renderers.

## Isolated adapter

`Media3ExplicitSurfaceBridge.kt` is deliberately not connected to MainActivity. It:
- requires calls on `ExoPlayer.applicationLooper`;
- requires the caller to confirm effects were configured before attach;
- validates Surface and output dimensions;
- attaches the explicit Surface and waits up to 2 seconds for the output-resolution message to be delivered; if delivery is not confirmed, it retains the attached state so the caller can perform a safe detach;
- records Surface ownership as soon as ExoPlayer accepts the output; if the resolution message fails, the bridge remains detachable;
- clears the player's tracked Surface on detach, then waits up to 2 seconds for a final null-output renderer message; it reports success only when that message is confirmed delivered, otherwise it retains the attached state and the caller must not release the Surface;
- does not own or release the supplied Surface.

This is an API/lifecycle adapter for a controlled test player, not a production Overlay integration. Do not route a production Overlay session away from PlayerView until a tested restoration/fallback handoff and the complete lifecycle are implemented.

## Required next verification

1. Run the branch CI compile and unit tests.
2. Verify a controlled Media3 player with the existing Chroma Key/effects chain outputs to an EGL input Surface.
3. Verify detach completes before SurfaceTexture/Surface release.
4. Exercise output resize and player release on the application looper.
5. Keep PlayerView production rendering unchanged until pixel parity and device tests pass.

## Source references

- AndroidX Media3 ExoPlayer API: https://developer.android.com/reference/androidx/media3/exoplayer/ExoPlayer
- AndroidX Media3 Renderer API: https://developer.android.com/reference/androidx/media3/exoplayer/Renderer
- MediaCodecVideoRenderer output messages: https://developer.android.com/reference/androidx/media3/exoplayer/video/MediaCodecVideoRenderer
