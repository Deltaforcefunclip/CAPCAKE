# CUPCAKE GL Transitions Integration

## Current state

The starter catalog and timeline metadata are present:
- `GlTransitionCatalog.kt`
- Six upstream GLSL transition assets under `app/src/main/assets/transitions/`
- `VideoTransition.glTransitionName` and `parametersJson`
- `VideoClipManager.setGlTransition(...)`
- `TimelineStateCodec` persistence for transition selection and parameters

Preview is wired for the four native preview modes exposed by the picker. Export is not yet wired: the current production Transformer composition still ignores GL transition metadata. The isolated Fade renderer remains a proof-of-concept, and the pure export planner now validates adjacency, source bounds, duration clamping, and per-clip speed before any production composition changes.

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

Device validation update: the user confirmed both the isolated two-source Fade render and the debug-only three-segment full-timeline render on the device. The latter successfully concatenated outgoing pre-roll, the rendered 1-second Fade interval, and incoming remainder into one continuous video. The user then installed the audio-preservation diagnostic and confirmed that the complete timeline with original source audio works as expected. The diagnostic keeps outgoing audio through the transition window and switches to incoming audio at the transition end; it intentionally does not perform an audio crossfade. These tests validate the isolated three-segment video/audio assembly for the tested inputs. The user has now also confirmed that the debug-only 60 FPS diagnostic succeeds for both mixed-source combinations (outgoing 30 FPS → incoming 60 FPS, and outgoing 60 FPS → incoming 30 FPS), with the selected 60 FPS output cadence. The intermediate GL transition remains at its native cadence; target-FPS aggregation is applied only during final assembly. This does not yet validate production overlays/text, clip-level effects, multiple transitions, or production export FPS.

## Implementation gates

### Gate A — renderer contract
- [x] Implement an isolated two-source Fade effect and side-by-side packing contract.
- [x] Add a pure export planner and tests for adjacency, source bounds, duration clamping, and per-clip speed.
- [x] Build and run the isolated two-source Fade proof of concept on-device; user confirmed the rendered result looks correct.
- [x] Build and device-test a video-only three-segment timeline proof of concept: outgoing pre-roll + rendered transition interval + incoming remainder.
- Verify the composition-level effect receives the expected packed dimensions and both source images in known regions.
- Define aspect-ratio handling, UV orientation, and timestamp/progress mapping.
- [x] Add preview tests for progress boundaries, clip adjacency, duration clamping, and source timestamps at non-unit speeds.
- [x] Add export-planner tests for supported shader names and source-range validation.
- [x] Verify the isolated Fade render on-device for the tested source pair and aspect ratio.
- [ ] Verify packed-frame UV orientation and timeline timestamps at clip boundaries against Media3 1.12.0-beta01.
- [x] Device-test the isolated final-assembly 60 FPS path with both mixed input-FPS combinations; user confirmed both exports succeed at the selected 60 FPS.
- Preserve the current main-video/overlay compositor input ordering when no GL transition is active.

### Gate B — production timeline integration
- [x] Validate the isolated Fade renderer on the user's device.
- [x] Validate isolated three-segment audio continuity on-device (outgoing audio through the transition, incoming audio after it; no gain crossfade yet).
- [ ] Pre-render or compose only the outgoing-tail/incoming-head transition interval while preserving the production main audio timeline and audio automation.
- [ ] Splice the rendered transition interval into the production main-video sequence without changing overlay/text sequence order.
- [ ] Verify no black frame, no timeline gap, no audio shift, and exact output FPS with overlays both disabled and enabled.
- [ ] Keep non-Fade GL names out of production export until their own renderer paths pass the same validation.

### Gate C — UI and project workflow
- Add a TRANSISI action at the boundary between adjacent main-track clips.
- Show the catalog, duration, and supported shader parameters.
- Persist edits and restore them when the project reopens.
- Preview and export must use the same transition snapshot. Production export currently still ignores GL transition metadata; the isolated diagnostic success must not be mistaken for production integration.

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
