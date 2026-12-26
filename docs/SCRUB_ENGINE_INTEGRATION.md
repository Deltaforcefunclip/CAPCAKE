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

Lifecycle bridge effect controller sudah tersedia sebagai kelas terisolasi (Tahap 6). Pengaturan PlayerView/TextureView melalui implementasi visibility dan pemasangan ke MainActivity belum dilakukan. Tidak ada renderer switching runtime.

## Tahap 4 — lifecycle controller (lulus CI)

- State machine mengatur attach → tunggu frame pertama → tampilkan engine.
- Playback, scrub selesai, Activity pause, editor tersembunyi, dan Surface hilang memicu hand-off aman kembali ke ExoPlayer.
- Attach yang masih berjalan harus selesai dan di-detach sebelum ExoPlayer mengambil alih.
- Kegagalan attach melakukan fallback tanpa retry loop.
- cupcake asli build #2093 lulus 7 tes awal. Hardening berikutnya juga lulus build #2094–#2096.

## Tahap 5 — Surface generation dan host pasif (lulus cupcake asli build #2099)

- Setiap Surface mempunyai generation ID.
- Callback attach/frame dari Surface lama tidak boleh dianggap milik Surface baru.
- Jika Surface dihancurkan lalu dibuat ulang saat attach masih berjalan, controller harus detach Surface lama terlebih dahulu, baru attach Surface baru.
- Dua tes tambahan memeriksa race destroy/recreate dan callback frame terlambat.
- `CupcakeScrubEngineTextureHost` sekarang pasif: tidak lagi memanggil adapter/JNI attach atau detach otomatis.
- Host memberi Surface dan generation kepada listener lifecycle bridge.
- Surface/SurfaceTexture yang sudah dihancurkan ditahan sampai bridge mengonfirmasi native detach selesai melalui `releaseAfterNativeDetach(generation)`. Jika attach untuk generation tersebut gagal atau belum pernah dimulai, bridge boleh melepaskannya setelah memastikan tidak ada native reference.
- Perubahan host pasif lulus cupcake asli build #2099. Bridge Tahap 6 sudah lolos CI #2103 dan pembaruan dokumentasinya lolos #2104. Keduanya belum dihubungkan ke MainActivity.

## Tahap 6 — lifecycle bridge terisolasi (lulus cupcake asli build #2103 dan #2104)

`CupcakePreviewRendererLifecycleBridge.kt` sekarang menjadi satu-satunya eksekutor effect controller:
- Semua event host, perubahan lifecycle, dan callback native diarahkan ke Main thread.
- Memetakan generation milik TextureHost ke generation milik controller; kedua penghitung tidak diasumsikan sama.
- Attach memakai Surface lease yang cocok dengan `attachGeneration`; callback membawa generation asal.
- Detach diserialisasi melalui adapter. Lease retired baru dilepas setelah callback detach native selesai.
- Lease Surface yang masih aktif tetap dipertahankan saat hand-off ke ExoPlayer, sehingga Surface yang sama dapat dipakai lagi pada gesture scrub berikutnya.
- Frame callback stale/failed tidak dapat mengaktifkan renderer engine.
- Visibilitas renderer diserahkan melalui interface; bridge belum dipasang ke MainActivity dan belum mengubah PlayerView.
- Implementasi bridge lolos kompilasi dan seluruh tes JVM pada cupcake asli build #2103. Dokumentasi tahap integrasi terbaru juga lolos build #2104.
- Kelulusan CI ini memvalidasi kompatibilitas source, bukan validasi runtime Surface/native pada perangkat.

## Kontrak bridge yang wajib dipertahankan

1. Semua event TextureView dan controller diproses di Main thread.
2. Saat menerima Surface tersedia, bridge menyimpan pasangan `generation → Surface`, lalu memberi tahu controller.
3. Untuk effect ATTACH, bridge mengambil Surface yang cocok dengan `snapshot().attachGeneration`; callback attach mengembalikan hasil beserta generation yang sama.
4. Untuk effect DETACH, bridge memanggil adapter.detachSurface. Hanya setelah callback detach, bridge memanggil `onEngineDetached()` dan melepaskan lease Surface lama yang sudah retired.
5. Jika attach gagal pada Surface yang sudah retired, bridge melepaskan lease tanpa native detach karena attach tidak berhasil.
6. Callback frame harus membawa generation attach saat request dibuat; callback stale diabaikan.
7. Bridge tidak boleh menampilkan engine sebelum callback frame pertama untuk generation aktif.
8. ExoPlayer hanya ditampilkan kembali setelah native detach selesai. Host tidak pernah mengatur visibilitas PlayerView.

## Batas integrasi dan validasi perangkat

Belum ada perubahan MainActivity dan belum ada renderer switching runtime. ExoPlayer tetap renderer aktif. Audio engine belum dihubungkan ke CAPCAKE; audio CAPCAKE lama tidak berubah. Sinkronisasi A/V Scrub Engine build #450 tetap baseline.

Setelah bridge dan host pasif selesai, validasi perangkat mencakup klip tunggal, split, trim, speed 0.5x/1x/2x, batas klip, area kosong, pergantian URI, attach/detach berulang, close setelah detach, destroy/recreate, scrub maju/mundur, dan frame-step pada INFINIX X6873 / Android 16 / arm64-v8a.

## Catatan kompatibilitas

CAPCAKE memakai Kotlin Android Views, Media3 ExoPlayer/PlayerView, applicationId `com.kanzz.editor`, minSdk 29, compileSdk/targetSdk 35. Scrub engine memakai NDK MediaCodec/MediaExtractor, EGL/GLES, dan JNI. Surface engine mempunyai EGL window surface sendiri; Surface milik ExoPlayer dan engine tidak boleh dipakai bersamaan sebagai output preview yang sama.
