# Integrasi Cupcake Scrub Engine

## Tahap 1 — modul native terisolasi (selesai)

- Sumber C++/JNI dan kelas Kotlin engine dimasukkan sebagai komponen terpisah.
- Konfigurasi CMake/NDK dibatasi ke ABI target `arm64-v8a`.
- Namespace/applicationId CAPCAKE tetap `com.kanzz.editor`; minSdk, targetSdk, Media3, ONNX Runtime, dan dependensi lama dipertahankan.
- ExoPlayer tetap menjadi renderer preview aktif. MainActivity, audio, timeline UI, efek, export, dan data project belum diubah.

## Tahap 2 — adapter timeline dan kontrak Surface (source-ready, belum diaktifkan)

`CupcakeScrubEngineAdapter.kt` menjadi batas integrasi:
- Posisi sumber dihitung dari `sourceStartMs + (timelineOffsetMs × speed)`, dengan speed dibatasi pada rentang yang digunakan model klip.
- Hanya klip yang benar-benar mencakup posisi timeline yang dipilih. Area kosong tidak dialihkan ke klip lain.
- ID segmen timeline dan URI sumber dikirim terpisah agar split dari file yang sama tetap dikenali sebagai segmen berbeda.
- API adapter mencakup scrub, frame-step, attach/detach Surface, close, dan release tanpa mengubah ExoPlayer.
- `CupcakeScrubEngineSurfaceCallback` mengikat lifecycle SurfaceView khusus engine.
- Surface tetap dimiliki SurfaceHolder; adapter tidak memanggil `Surface.release()`.

Adapter belum dipanggil dari MainActivity. Tidak ada perubahan perilaku aplikasi pada tahap ini.

## Tahap 3 — renderer preview feature-gated (belum dimulai)

Buat host SurfaceView terpisah dan renderer switch eksplisit. Saat engine aktif, pastikan ExoPlayer tidak merender bersamaan ke area preview yang sama. ExoPlayer tetap tersedia sebagai fallback dan hanya boleh mengambil alih setelah engine detach selesai.

## Tahap 4 — validasi perangkat (belum dimulai)

Uji pemetaan klip tunggal, split, trim, speed 0.5x/1x/2x, batas klip, area kosong, pergantian URI, attach/detach berulang, close setelah detach, dan destroy/recreate. Setelah itu baru uji scrub maju/mundur dan frame-step pada INFINIX X6873 / Android 16 / arm64-v8a.

Sinkronisasi audio-video scrub-engine build #450 tetap baseline. Audio engine belum dihubungkan ke CAPCAKE; audio CAPCAKE lama tidak berubah.

## Catatan kompatibilitas

CAPCAKE memakai Kotlin Android Views, Media3 ExoPlayer/PlayerView, applicationId `com.kanzz.editor`, minSdk 29, compileSdk/targetSdk 35. Scrub engine memakai NDK MediaCodec/MediaExtractor, EGL/GLES, dan JNI. Surface engine mempunyai EGL window surface sendiri, sehingga Surface ExoPlayer dan Surface engine tidak boleh dipakai bersamaan sebagai output yang sama.
