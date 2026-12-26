# Integrasi Cupcake Scrub Engine

## Tahap 1 — modul native terisolasi (selesai)

- Sumber C++/JNI dan kelas Kotlin engine dimasukkan sebagai komponen terpisah.
- Konfigurasi CMake/NDK dibatasi ke ABI target `arm64-v8a`.
- Namespace/applicationId CAPCAKE tetap `com.kanzz.editor`; dependensi lama dipertahankan.
- ExoPlayer tetap menjadi renderer preview aktif. MainActivity, audio, timeline UI, efek, export, dan data project belum diubah.

## Tahap 2 — adapter timeline dan kontrak Surface (source-ready, belum diaktifkan)

`CupcakeScrubEngineAdapter.kt` menjadi batas integrasi:
- Posisi timeline dipetakan ke source PTS dengan trim, speed, split, batas klip, dan area kosong.
- ID segmen timeline dan URI sumber dikirim terpisah agar split dari file yang sama tetap dikenali.
- API adapter mencakup scrub, frame-step, attach/detach Surface, close, dan release.
- Adapter tidak mengambil alih kepemilikan Surface dari host.
- Adapter belum dipanggil dari MainActivity.

## Tahap 3 — fondasi renderer hand-off (source-ready, belum diaktifkan)

Sudah tersedia:
- Host TextureView khusus engine yang terpisah dari PlayerView.
- Renderer policy dan lifecycle controller murni Kotlin.
- Native attach/detach diserialisasi pada satu worker. Callback detach baru dikirim setelah operasi native detach selesai.
- ExoPlayer tidak disembunyikan permanen; fallback menunggu detach selesai.

Belum tersedia: bridge yang mengeksekusi effect controller pada Main thread dan mengatur PlayerView/TextureView. Tidak ada renderer switching runtime.

**Temuan audit penting:** TextureHost saat ini masih melakukan attach otomatis ketika TextureView tersedia. Pola ini tidak boleh langsung dipakai bersama lifecycle controller, karena controller juga harus menjadi satu-satunya pemilik keputusan attach/detach. Sebelum bridge dibuat, host harus diubah menjadi host Surface pasif; attach/detach hanya dilakukan sebagai respons terhadap effect controller. Saat TextureView dihancurkan, Surface dan SurfaceTexture harus tetap hidup sampai callback detach selesai.

## Tahap 4 — lifecycle controller (lulus CI awal)

- State machine mengatur attach → tunggu frame pertama → tampilkan engine.
- Playback, scrub selesai, Activity pause, editor tersembunyi, dan Surface hilang memicu hand-off aman kembali ke ExoPlayer.
- Attach yang masih berjalan harus selesai dan di-detach sebelum ExoPlayer mengambil alih.
- Kegagalan attach melakukan fallback tanpa retry loop.
- 7 unit test awal lulus pada cupcake asli build #2093.

## Tahap 5 — hardening pergantian Surface (sedang divalidasi)

- Lifecycle controller sekarang memberi identitas generasi pada setiap Surface.
- Callback attach dan frame dari Surface lama tidak boleh dianggap milik Surface baru.
- Jika Surface dihancurkan lalu dibuat ulang saat attach masih berjalan, controller harus detach Surface lama terlebih dahulu, baru attach Surface baru.
- Dua unit test tambahan memeriksa race destroy/recreate dan callback frame terlambat.
- Perubahan ini belum mengaktifkan renderer dan masih menunggu hasil CI terbaru.

## Batas integrasi dan validasi perangkat

Belum ada perubahan MainActivity dan belum ada renderer switching runtime. ExoPlayer tetap renderer aktif. Audio engine belum dihubungkan ke CAPCAKE; audio CAPCAKE lama tidak berubah. Sinkronisasi A/V Scrub Engine build #450 tetap baseline.

Setelah bridge dan host pasif selesai, validasi perangkat mencakup klip tunggal, split, trim, speed 0.5x/1x/2x, batas klip, area kosong, pergantian URI, attach/detach berulang, close setelah detach, destroy/recreate, scrub maju/mundur, dan frame-step pada INFINIX X6873 / Android 16 / arm64-v8a.

## Catatan kompatibilitas

CAPCAKE memakai Kotlin Android Views, Media3 ExoPlayer/PlayerView, applicationId `com.kanzz.editor`, minSdk 29, compileSdk/targetSdk 35. Scrub engine memakai NDK MediaCodec/MediaExtractor, EGL/GLES, dan JNI. Surface engine mempunyai EGL window surface sendiri; Surface milik ExoPlayer dan engine tidak boleh dipakai bersamaan sebagai output preview yang sama.
