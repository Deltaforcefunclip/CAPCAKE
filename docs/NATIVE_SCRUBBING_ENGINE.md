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

## Current prototype: native MediaCodec decoder
The isolated decoder prototype now:
- Opens a caller-provided file descriptor through AMediaExtractor (the native layer duplicates the descriptor).
- Selects the first video track and configures an AMediaCodec decoder against a caller-provided Surface.
- Runs synchronous codec dequeue operations on a dedicated native worker thread.
- Coalesces seek commands and snapshots the requested generation together with its target under one command lock.
- Flushes, seeks to a sync sample, and restarts the codec before decoding toward the requested timestamp.
- Rejects stale output generations and renders at most the requested frame per seek.
- Exposes generation, decoded/rendered/dropped counters and last rendered PTS through nativeStats().

The decoder registry uses shared ownership so a concurrent lookup cannot retain a dangling decoder pointer after the registry entry is removed. This does not make the prototype production-ready: its lifecycle and Surface behavior still require device stress tests.

## Next milestones
1. Confirm the latest native build and unit-test workflow passes.
2. Add an isolated Android instrumentation/test harness using a known local MP4 and a dedicated Surface.
3. Exercise rapid alternating seeks, continuous forward/backward scrubs, seek-to-end, surface teardown, and decoder release.
4. Measure request-to-render latency, stale-frame rejection, and memory/resource behavior on physical devices.
5. Add bounded frame cache and directional read-ahead only after the single-frame decoder is validated.
6. Integrate behind a feature gate, preserving the old scrub path as fallback until device testing passes.

## Safety constraints
- Do not modify normal playback or Frame Step in this phase.
- Do not switch the production preview to native decoding until the decoder passes stress tests.
- Keep the safe baseline branch immutable.
