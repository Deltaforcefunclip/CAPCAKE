# Integrasi Cupcake Scrub Engine

## Tahap 1 — memasukkan modul native secara terisolasi

Kode engine dan library native ditempatkan di repository CAPCAKE pada branch integrasi, tetapi belum dihubungkan ke UI atau jalur playback aplikasi.

### Batas perubahan
- Namespace aplikasi tetap `com.kanzz.editor`; applicationId, minSdk, targetSdk, Media3, ONNX Runtime, dan fitur editor dipertahankan.
- Kelas engine memakai package terpisah `com.cupcake.scrubengine` agar simbol JNI C++ tetap cocok tanpa mengubah source JNI.
- Library C++ dibangun untuk ABI target `arm64-v8a`.
- ExoPlayer tetap menjadi jalur preview aktif. Belum ada perubahan pada MainActivity, timeline, audio, efek, export, atau data project.
- Belum ada pemanggilan `NativeScrubEngine` dari aplikasi; tahap ini hanya memvalidasi kompilasi Kotlin dan build native.

## Tahap 2 — adapter dan pemetaan timeline (belum dimulai)

Petakan klip timeline ke source URI, source in/out, speed, dan offset playback. Jangan mengirim waktu timeline mentah sebagai source time. Tetapkan kepemilikan Surface preview dan lifecycle attach/detach sebelum runtime wiring.

## Tahap 3 — preview feature-gated (belum dimulai)

Tambahkan adapter di belakang flag internal. ExoPlayer tetap menjadi fallback. Uji satu klip sederhana terlebih dahulu; jangan mengganti playback utama atau audio pada tahap ini.

## Tahap 4 — validasi dan perluasan (belum dimulai)

Validasi import, attach/detach, scrub maju/mundur, step, pause/resume, pergantian klip, dan destroy/recreate pada INFINIX X6873 / Android 16 / arm64-v8a. Pertahankan sinkronisasi audio-video engine #450; jangan mengubah audio clock atau seek mode tanpa bukti regresi.

## Catatan kompatibilitas

CAPCAKE memakai Kotlin Android Views, Media3 ExoPlayer/PlayerView, applicationId `com.kanzz.editor`, minSdk 29, compileSdk/targetSdk 35. Scrub engine memakai NDK MediaCodec/MediaExtractor, EGL/GLES, dan JNI. Engine memiliki surface EGL sendiri, sehingga Surface yang sama tidak boleh digunakan bersamaan oleh ExoPlayer dan engine. Integrasi preview memerlukan adapter renderer/surface yang eksplisit sebelum runtime wiring.
