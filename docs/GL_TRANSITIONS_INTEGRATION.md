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

Media3's documented workaround for two-source GLSL transitions is a time-aligned multi-sequence composition, not a custom multi-input `GlShaderProgram`:
1. Create two video sequences for the transition interval. Sequence A supplies the outgoing clip; sequence B supplies the incoming clip.
2. Use `EditedMediaItemSequence.Builder.addGap(durationUs)` to align the sequences before and after the overlap. The gap produces a black 1x1 frame.
3. In `VideoCompositorSettings`, position the two active inputs into non-overlapping regions of one intermediate output frame (for example, left and right halves). Explicitly discard the 1x1 gap inputs so they cannot cover valid video.
4. Apply a composition-level single-input `GlEffect` to the compositor output. The effect samples the two packed regions as outgoing and incoming images.
5. For times outside the overlap, ensure the compositor/effect path emits only the active clip at normal output geometry; never expose the packed layout to the final output.
6. Keep audio on the existing timeline/audio sequences; transition rendering must not alter global frame-rate aggregation or existing overlay input ordering.
7. Reuse the same transition timing, shader source, parameters, and coordinate mapping in preview and export.

Important: this workaround still needs a small proof-of-concept composition against the exact Media3 version used by CUPCAKE (1.12.0-beta01). Do not assume composition-level effects or gap filtering behave identically without compiling and rendering a test clip.

## Implementation gates

### Gate A — renderer contract
- Build a minimal two-sequence proof of concept using `addGap`, compositor positioning, and explicit 1x1 gap filtering.
- Verify the composition-level effect receives the expected packed dimensions and both source images in known regions.
- Define aspect-ratio handling, UV orientation, and timestamp/progress mapping.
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
- Media3 multi-sequence transition workaround discussion: https://github.com/androidx/media/issues/2376
- Media3 Composition: https://developer.android.com/reference/androidx/media3/transformer/Composition
