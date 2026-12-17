# CUPCAKE Native Scrubbing Engine

## Baseline and isolation
- Safe baseline: `acb6159cfa69b91772e2e68608353d1d999fda57`.
- Development branch: `feature/native-scrubbing-engine`.
- The existing Kotlin/Media3 scrub and playback paths remain untouched while the native engine is developed.

## RIFE audit
The current source declares `RifeNative` as a native RIFE v4.6 engine and explicitly documents that it is **not connected to the Motion Blur workflow**. The main editor activity contains no RIFE references. The RIFE implementation only exposes model loading, image interpolation, GPU diagnostics, and counters through its JNI wrapper.

For this development branch only, RIFE is removed from the native build to free the CMake target and avoid carrying an unused ncnn/RIFE dependency into the new engine. The safe branch is unchanged. This is a reversible removal; RIFE can be restored later if a real product workflow needs it.

## Current native foundation: request scheduler
The first native component is a small JNI scheduler:
- Each submitted playhead position receives a monotonically increasing generation.
- Consumers can check whether work still belongs to the newest generation.
- Cancel invalidates every outstanding generation.
- Native counters expose submitted/cancelled counts and latest requested position.

This is intentionally not a decoder yet. It establishes stale-work rejection without changing the active preview path.

## Next milestones
1. Validate JNI load and scheduler behavior in CI.
2. Add a dedicated MediaExtractor/MediaCodec decoder worker with strict ownership and teardown.
3. Deliver only frames whose generation is still current.
4. Add bounded frame cache and directional read-ahead.
5. Integrate behind a feature gate, preserving the old scrub path as fallback until device testing passes.

## Safety constraints
- Do not modify normal playback or Frame Step in this phase.
- Do not switch the production preview to native decoding until the decoder passes stress tests.
- Keep the safe baseline branch immutable.
