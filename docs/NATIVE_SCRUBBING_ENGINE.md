# Native Scrubbing Engine — Architecture and Implementation Plan

## Safe baseline

- Repository: `Deltaforcefunclip/CAPCAKE`
- Last installed and user-accepted baseline: `acb6159cfa69b91772e2e68608353d1d999fda57`
- Baseline branch: `safe/last-installed-2026-12-17`
- Development branch: `feature/native-scrubbing-engine`
- Both branches were created directly from the baseline commit. Do not rewrite or push development changes into the safe branch.

## Goals

Build a dedicated native scrubbing engine for CUPCAKE, initially alongside the existing Kotlin/Media3 implementation. The engine must prioritize the newest playhead position, avoid an unbounded seek queue, keep decoder work off the UI thread, and prevent stale frames from replacing newer frames.

Success is measured by perceived preview responsiveness during continuous scrubbing, not by attempting to decode every intermediate pointer position.

## Non-goals / invariants

- Do not modify normal playback behavior.
- Do not modify the existing Frame Step reader, proxy, controls, or timing.
- Do not remove the existing scrub implementation until the native path has passed device testing.
- Do not make native output visible to users until lifecycle, synchronization, and fallback behavior are proven.
- Preserve the existing RIFE library and its native build target.

## Current project facts

- Android app uses Kotlin, Android Views, Media3 ExoPlayer/Transformer.
- minSdk is 29 and only `arm64-v8a` is currently packaged.
- NDK is pinned to 26.1.10909125; CMake is 3.22.1; C++17 is enabled.
- `app/src/main/cpp/CMakeLists.txt` currently builds `rifejni` from the existing RIFE source. The scrubbing engine must be a separate shared-library target, not folded into or allowed to change the RIFE target.
- Existing normal scrubbing is Media3/ExoPlayer + generated proxy. Frame Step is a separate path and must remain untouched.

## Proposed architecture

### Kotlin control plane
Owns project/clip identity, URI and permission handling, lifecycle, UI state, and the existing fallback. It sends normalized source requests to JNI and accepts only callbacks tagged with the current session/request generation.

### C++ request scheduler
Owns a bounded latest-request-wins mailbox, request sequence numbers, cancellation/session generations, worker lifecycle, and stale-result rejection. Pointer movement must overwrite pending work rather than append an unbounded queue. A decode already in progress may finish, but its result must be discarded if superseded.

### Native decode backend (next stage)
Evaluate Android NDK `AMediaExtractor` + `AMediaCodec` for hardware decoding. Source URI/content access must be passed safely from Kotlin (for example, a duplicated file descriptor); never assume every source is a filesystem path. Seek to a preceding sync sample, decode forward to the target timestamp, and report actual presentation timestamps.

### Frame delivery
Do not assume a Surface/Bitmap route before inspecting CUPCAKE's current preview surface ownership. Compare:
1. decoder output to a dedicated Surface/SurfaceTexture with a controlled handoff; and
2. decoder output to ImageReader/YUV with an explicit conversion/render stage.

Choose the route that avoids copying full-resolution frames and does not destabilize Media3 playback. Frame delivery must carry request sequence and PTS so stale output cannot flash after a newer seek.

### Cache/read-ahead
Start with a small bounded cache keyed by source identity + timestamp/frame index. Add directional read-ahead only after latest-request scheduling and measured decode latency are stable. Cache memory must be budgeted and observable.

## Implementation gates

1. **Build isolation:** add a separate `scrubengine` CMake target and a minimal JNI/Kotlin bridge. Confirm the existing RIFE target and APK build remain unchanged.
2. **Scheduler tests:** verify burst requests collapse to the newest pending request, cancellation invalidates old sessions, and callbacks never publish stale sequence numbers.
3. **Decoder prototype:** test local and content-URI inputs, keyframe seek + forward decode, real PTS, repeated forward/backward seeks, and decoder teardown/recovery.
4. **Preview integration:** connect native frames behind a feature flag while keeping the old path available as fallback.
5. **Device validation:** test on the user's Infinix GT 30 Pro 5G with long clips, continuous start-to-end scrubs, reverse scrubs, rapid direction changes, and memory pressure.
6. **Promotion:** only after successful repeated tests should native scrubbing become the default. Playback and Frame Step remain separate.

## Diagnostics required

Log request sequence, session generation, target PTS, actual output PTS, time-to-first-frame, decode duration, dropped/stale frame count, cache hit/miss, decoder restart reason, and active backend. Avoid logging private source paths or content.

## Initial engineering rule

Do not tune proxy generation further as a substitute for this engine. First prove bounded request scheduling and native decoder behavior independently; then compare measured time-to-first-frame against the current path.
