# CUPCAKE GL Transitions Integration

## Current state

The starter catalog and timeline metadata are present:
- `GlTransitionCatalog.kt`
- Six upstream GLSL transition assets under `app/src/main/assets/transitions/`
- `VideoTransition.glTransitionName` and `parametersJson`
- `VideoClipManager.setGlTransition(...)`
- `TimelineStateCodec` persistence for transition selection and parameters

The catalog is intentionally not wired to preview/export yet.

## Media3 constraint

Media3's standard `GlShaderProgram` processes one input texture at a time. Its default video compositor combines multiple inputs by overlaying them; it does not expose both source textures as independent sampler inputs to an arbitrary GL transition shader.

The supported integration strategy is therefore a packed-frame bridge:
1. Build two time-aligned video inputs for the outgoing and incoming clips.
2. During the transition interval, use compositor settings to place the two inputs into separate regions of a shared intermediate frame (left/right packed layout).
3. Apply a composition-level single-input `GlEffect` to that packed frame. The GL Transitions adapter samples the outgoing and incoming regions through `getFromColor(uv)` and `getToColor(uv)`.
4. Outside the transition interval, the adapter must output the correct single clip without exposing the packed layout.
5. Keep audio on the existing timeline/audio sequences; transition rendering must not alter the global frame-rate aggregation.
6. Reuse the same transition timing, shader source, parameters, and coordinate mapping in preview and export.

## Implementation gates

### Gate A — renderer contract
- Define packed texture layout, aspect-ratio handling, UV orientation, and timestamp/progress mapping.
- Add tests for progress endpoints (0 and 1), clip adjacency, duration clamping, and shader catalog integrity.
- Preserve the current main-video/overlay compositor input ordering when no GL transition is active.

### Gate B — first shader
- Implement and validate Fade first, because it is the simplest two-input shader.
- Verify no black frame, no gap, no audio shift, and exact output FPS.
- Only after Fade passes on-device, enable CrossZoom, DirectionalWipe, Cube, GlitchDisplace, and Pixelize.

### Gate C — UI and project workflow
- Add a TRANSISI action at the boundary between adjacent main-track clips.
- Show the catalog, duration, and supported shader parameters.
- Persist edits and restore them when the project reopens.
- Preview and export must use the same transition snapshot.

## Safety rules

- Never route a transition through the existing single-input clip effect list as if it had two video inputs.
- Do not modify the established global `VideoFrameAggregationParameters` path.
- Do not change overlay sequence ordering or audio sequence construction as part of the first Fade implementation.
- Keep legacy transitions working until the GL transition renderer has passed runtime validation.
- Treat unsupported shader uniforms as explicit defaults; do not silently pass zero values for parameters whose intended default is non-zero.

## Upstream references

- GL Transitions source: https://github.com/gl-transitions/gl-transitions
- Media3 GlShaderProgram: https://developer.android.com/reference/androidx/media3/effect/GlShaderProgram
- Media3 VideoCompositor: https://developer.android.com/reference/androidx/media3/effect/VideoCompositor
- Media3 Composition: https://developer.android.com/reference/androidx/media3/transformer/Composition
