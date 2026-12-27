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

## Tahap 7 — review rancangan pemasangan ke MainActivity (selesai; belum ada perubahan runtime)

Review dilakukan pada branch integrasi setelah persetujuan untuk memeriksa rancangan saja. File runtime tidak diubah.

### Temuan dari source CAPCAKE saat ini

- Preview dibangun langsung di MainActivity: previewFrameContainer adalah FrameLayout, sedangkan PlayerView menjadi child pertama.
- preview_player_view.xml memakai surface_type="texture_view". Output ExoPlayer sudah memakai TextureView; Surface engine harus tetap Surface terpisah dan tidak boleh mengambil alih Surface milik PlayerView.
- Overlay preview (rasio, seleksi, teks, dan efek) ditambahkan sebagai sibling di atas PlayerView. Host engine nantinya harus ditempatkan di atas PlayerView, tetapi di bawah overlay yang harus tetap terlihat.
- Transform preview seperti zoom/rotasi/geser saat ini diterapkan pada jalur preview yang ada. Engine perlu menerima transformasi visual yang setara; mengganti renderer tanpa menyamakan transform akan mengubah tampilan hasil edit.
- Callback timeline onChange saat ini langsung mengaktifkan Media3 Scrubbing Mode, melakukan pause bila perlu, lalu memanggil seekTimelinePosition(). Setelah jeda 140 ms, scrub diselesaikan dengan seek presisi. Pemasangan engine tidak boleh sekadar menambahkan pemanggilan adapter di samping jalur lama: kedua renderer dapat berebut target dan decode.
- CupcakeScrubEngineAdapter.resolveTimelinePosition() sudah memetakan klip, trim, speed, dan split melalui CupcakeTimelineMapper. Posisi di area kosong/bukan klip menghasilkan null; perilaku preview untuk area kosong harus ditentukan sebelum switching runtime.
- MainActivity.onPause() sudah ada, tetapi belum ditemukan override onResume() pada source yang diperiksa. Tahap pemasangan harus menambahkan sinkronisasi lifecycle Activity yang berpasangan.
- showHome() mengubah editorOpen menjadi false. Perubahan layar Home/Editor harus menjadi sumber event setEditorVisible, dan status playback harus mengikuti event Player, bukan hanya diperiksa sekali saat bridge dibuat.

### Rancangan urutan pemasangan yang direkomendasikan

1. Tambahkan host TextureView engine sebagai sibling PlayerView di dalam previewFrameContainer, dengan urutan layer yang menjaga seluruh overlay tetap di atas kedua renderer.
2. Implementasikan RendererVisibility di MainActivity. Fungsi ini hanya mengatur visibilitas PlayerView dan host; tidak boleh melakukan attach/detach native secara langsung.
3. Buat adapter, controller, dan bridge dalam satu pemilik lifecycle yang jelas. Feature flag harus default OFF, sehingga ExoPlayer tetap satu-satunya renderer sampai pengujian eksplisit diaktifkan.
4. Hubungkan event editor visible/hidden, Activity resumed/paused, playback active/inactive, dan scrub gesture start/end ke bridge. Event scrub start/end perlu berasal dari batas gesture sebenarnya; callback onChange saja tidak cukup untuk membedakan awal, gerakan berulang, dan akhir gesture secara andal.
5. Selama gesture engine aktif, satu jalur request saja yang menjadi pemilik preview. Jangan menjalankan seek ExoPlayer dan scrub native untuk target yang sama. Jika adapter tidak dapat memetakan posisi (misalnya area kosong) atau request gagal, pertahankan/fallback ke perilaku ExoPlayer yang telah ditentukan tanpa menampilkan frame engine lama sebagai frame baru.
6. Hanya callback frame sukses untuk Surface generation aktif yang boleh menampilkan engine. Saat gesture selesai atau playback dimulai, tunggu native detach selesai sebelum menampilkan kembali ExoPlayer.
7. Pada Activity pause/destroy dan saat kembali ke Home, tutup bridge dengan urutan aman sebelum Surface/adapter dilepas. Pastikan callback attach yang terlambat tetap diselesaikan dengan detach.
8. Samakan transformasi preview engine dengan PlayerView dan pertahankan overlay/selection layer. Verifikasi juga resize, rotasi perangkat, Surface destroy/recreate, dan pergantian project.

### Batas tahap ini

- Pemasangan pasif MainActivity dan lifecycle bridge sudah dilakukan; feature flag tetap OFF dan renderer engine belum ditampilkan.
- Perubahan geometri host hanya menyamakan bounds/pivot/transform host terhadap area konten Media3. Tidak mengubah jalur preview ExoPlayer.
- Aktivasi renderer dan uji runtime native tetap tahap terpisah yang memerlukan persetujuan eksplisit.


## Tahap 8 — pemasangan pasif ke MainActivity (selesai; renderer OFF)

- MainActivity membuat CupcakeScrubEngineTextureHost sebagai sibling PlayerView di dalam previewFrameContainer. Host berada tepat di atas PlayerView; overlay yang ditambahkan setelahnya tetap di atas host.
- Host dipasang dengan visibility VISIBLE dan alpha 0 agar TextureView dapat menyediakan Surface tanpa menutupi preview ExoPlayer. Surface callback hanya menyimpan lease dan meneruskan event ke bridge; tidak melakukan native attach saat feature OFF.
- CupcakePreviewRendererLifecycleBridge dibuat dengan RendererVisibility yang hanya mengatur visibilitas PlayerView dan host engine.
- Lifecycle editor visible/hidden, Activity resumed/paused, status playback, serta awal/akhir gesture scrub diteruskan ke bridge.
- Feature flag scrubEngineFeatureEnabled bernilai false. ExoPlayer tetap menjadi renderer tunggal; tidak ada adapter.scrub atau stepFrame call dari MainActivity.
- applyPreviewTransform() meneruskan scale, rotation, dan translation dari exo_content_frame ke TextureHost. Kesetaraan batas/ukuran konten dan hasil visual tetap perlu diverifikasi pada perangkat sebelum hand-off runtime.
- Saat editor ditutup atau Activity dihancurkan, bridge ditutup dan adapter dilepas melalui callback close setelah operasi native yang tertunda selesai.
- Build validasi pemasangan pasif: cupcake asli build #2111/#2112 SUCCESS. Build #2120 juga memastikan penerusan transform ke host.
- Build dan tes JVM memvalidasi source; belum membuktikan perilaku Surface TextureView pada perangkat Android.

### Batas validasi Tahap 8

- Renderer engine belum pernah di-attach dan belum menerima request scrub; ExoPlayer tetap satu-satunya pemilik preview.
- Surface VISIBLE + alpha 0 sudah menjadi mekanisme provisioning pasif di source, tetapi ketersediaan Surface, konsumsi GPU, dan tidak adanya flicker/blank frame masih perlu diuji pada perangkat.
- Audio, timeline seek, efek, export, dan jalur playback lama tidak diubah selain penerusan event lifecycle.
- Aktivasi feature flag dan uji runtime renderer memerlukan tahap serta persetujuan terpisah.

## Tahap 9 — preflight lifecycle dan kesiapan Surface (source-ready; renderer tetap OFF)

- Bridge menyediakan callback penyelesaian close(onClosed). Adapter hanya dilepas setelah attach/detach native yang sedang berjalan selesai dan controller tidak lagi mencatat native Surface terpasang.
- Callback attach yang selesai setelah bridge ditutup diselesaikan melalui controller; jika attach sukses, controller mengeluarkan satu effect detach sebelum adapter boleh dilepas.
- Callback detach selalu menyelesaikan status detachPending controller, termasuk jika close() diminta saat detach sedang berlangsung. Ini mencegah close callback tertahan selamanya.
- Listener TextureView tetap terpasang selama close masih menunggu native attach/detach. Listener baru dilepas setelah controller memastikan tidak ada native Surface yang attached atau pending; ini mencegah SurfaceTexture dirilis terlalu dini ketika Activity/TextureView dihancurkan.
- MainActivity melepas adapter hanya dari callback close. Pemanggilan release langsung saat native operation masih in-flight dihindari.
- Tes lifecycle mencakup Activity pause saat attach pending, Surface destroy dengan attach gagal terlambat, editor hidden saat attach pending, dan editor close saat detach pending.
- cupcake asli build #2122 SUCCESS pada commit 07bd6953d98d5d57b49295693c0b18aca42b3018. Pekerjaan preflight lanjutan diuji pada build Actions setelah commit terbaru.

### Pekerjaan preflight yang masih tersisa sebelum aktivasi renderer

1. Validasi pada perangkat bahwa TextureView host benar-benar memperoleh Surface saat VISIBLE + alpha 0, tanpa menutupi/mengganggu PlayerView.
2. Geometri host diperbaiki pada commit `d256f00e12fafa57cac75d5be020bd445513a467`: ukuran dan posisi host kini mengikuti bounds aktual `exo_content_frame` (bukan seluruh PlayerView), termasuk perubahan layout/aspect ratio; pivot, scale, rotation, dan translation disamakan. Verifikasi runtime clipping, resize, portrait/landscape, dan rotasi pada perangkat tetap diperlukan sebelum hand-off diaktifkan.
3. Policy renderer memiliki tes terpisah: native hanya eligible jika feature ON, playback berhenti, gesture scrub aktif, Surface attached, dan frame pertama siap. Target timeline yang tidak terpetakan/area kosong harus menonaktifkan jalur native. Feature OFF tetap mempertahankan ExoPlayer sebagai satu-satunya pemilik seek/preview dan MainActivity tidak memanggil `adapter.scrub` atau `stepFrame`.
4. Pemilik request tunggal belum dihubungkan ke MainActivity. Jangan mengirim native scrub bersamaan dengan ExoPlayer seek. Sebelum aktivasi perlu coordinator yang menserialkan/coalesce request, menolak target null, menjaga generation, dan memastikan request native selesai atau timeout/detach sebelum ExoPlayer mengambil alih. Fallback request failure, pergantian clip/URI, dan frame timeout belum dipasang karena request owner belum ada.
5. Tambahkan validasi Surface resize/rotation, destroy/recreate, close berulang, dan perubahan project. CI JVM bukan pengganti pengujian Surface/EGL di perangkat.

### Batas aman

- scrubEngineFeatureEnabled tetap false; tidak ada native scrub/step request dari MainActivity.
- Audio clock, decoder/audio sync, seek Media3, timeline, efek, export, dan playback lama tidak disentuh.
- PR #12 tetap Draft/open/unmerged.
- Aktivasi feature flag, native renderer runtime, dan pengujian perangkat setelah aktivasi memerlukan persetujuan eksplisit terpisah.

## Tahap 10 — coordinator request dan aktivasi renderer pertama

Status implementasi source saat ini:
- `CupcakeScrubRequestCoordinator` menjadi satu-satunya pemilik request scrub native dari callback timeline.
- Maksimal satu request native aktif pada satu waktu; target baru menggantikan target pending sebelumnya.
- Callback dikaitkan dengan generation request dan Surface generation asal. Callback lama/stale diabaikan.
- Target timeline yang tidak dapat dipetakan, request yang ditolak, hasil frame gagal, dan timeout 1.8 detik memicu fallback.
- Fallback menonaktifkan gesture native dan menunggu attach/detach native selesai sebelum menjalankan seek ExoPlayer.
- Setelah native gagal dalam satu gesture, sisa gerakan gesture memakai ExoPlayer sampai gesture berikutnya.
- ExoPlayer tetap terlihat saat Surface native sedang attach. Handoff baru terjadi setelah frame native pertama yang valid.
- Akhir gesture melakukan detach native terlebih dahulu, lalu seek presisi ExoPlayer pada posisi akhir.
- Feature flag `scrubEngineFeatureEnabled` sekarang ON pada branch integrasi. Ini hanya mengaktifkan jalur scrub native saat gesture timeline; playback biasa tetap dimiliki ExoPlayer.
- Audio engine tidak dihubungkan. Audio, export, efek, dan jalur playback normal tetap memakai implementasi CUPCAKE yang ada.

### Validasi yang wajib sebelum dinyatakan siap uji perangkat

1. GitHub Actions harus lulus JVM tests dan Debug APK pada head branch terbaru.
2. Pastikan APK berasal dari repository CAPCAKE, bukan repository scrub-engine.
3. Pengujian perangkat pertama dilakukan pada INFINIX X6873 / Android 16 / arm64-v8a.
4. Uji pertama dibatasi pada satu klip video: masuk editor, scrub maju/mundur, berhenti scrub, lalu Play/Pause.
5. Jika preview native gagal, pastikan ExoPlayer kembali mengambil alih dan aplikasi tidak crash/blank.
6. Setelah uji dasar stabil, lanjutkan split, trim, speed, pergantian klip/URI, area kosong, rotasi, dan lifecycle Activity.

PR #12 tetap Draft/Open dan belum di-merge. Aktivasi runtime di branch ini telah disetujui pengguna; merge ke branch utama tetap tindakan terpisah.

## Tahap 11 — penyelesaian gesture menunggu frame native

- Jeda 140 ms pada MainActivity diperlakukan sebagai debounce akhir gerakan, bukan pembatalan request native.
- Coordinator menahan request aktif dan target pending terbaru sampai callback frame native selesai. Target lama tidak boleh mengaktifkan renderer ketika target yang lebih baru masih menunggu.
- Setelah callback native sukses, bridge menerima frame untuk Surface generation yang sama; frame native diberi jeda singkat sebelum handoff final ke ExoPlayer.
- Jika tidak ada frame native, request ditolak/gagal, Surface/lifecycle tidak valid, atau timeout 1,8 detik tercapai, fallback tetap menunggu native detach sebelum ExoPlayer melakukan seek.
- Log coordinator membedakan request submission/accepted dari hasil frame native dan handoff ExoPlayer. Status accepted bukan bukti frame sudah tampil.
- Callback gagal dari request yang sudah tersupersede oleh target pending terbaru tidak langsung memicu fallback; coordinator melanjutkan request terbaru.
- Playback normal, audio, export, efek, dan engine scrub baseline tidak diubah.


## Tahap 12 — kontrak playback native diekspos melalui adapter (selesai; belum diaktifkan)

- Kontrak `CupcakeScrubEngine` sekarang menyediakan `playFrameInClip()` dan `cancelInFlightFrame()`.
- `NativeScrubEngine` meneruskan `playFrameInClip()` ke jalur playback #450 yang sudah ada (direction 3); tidak membuat decoder atau algoritma playback baru.
- `CupcakeScrubEngineAdapter.playFrame()` memetakan posisi timeline ke source URI/PTS sebelum meminta satu frame native.
- `cancelPlayback()` membatalkan request/serial yang tertunda agar sesi native berikutnya mendapat serial baru dan melakukan anchor ulang.
- Pemanggil nantinya wajib menjaga cadence dan hanya mengirim satu request playback aktif. Callback worker dipakai untuk melepas scheduler; callback utama untuk pembaruan UI/diagnostik.
- Tahap ini hanya membuka API. MainActivity belum memanggil `playFrame()`; ExoPlayer tetap satu-satunya pemilik playback dan audio. Tidak ada perubahan pada audio clock, seek, playback normal, atau renderer visibility.
- Berikutnya: buat scheduler native yang mengikuti clock playback yang dipilih, uji serial/cancel/clip-boundary, lalu lakukan pilot video-only secara feature-flagged. Jangan alihkan playback produksi sebelum sinkronisasi A/V dan fallback diuji di perangkat.


## Tahap 13 — native playback scheduler terisolasi (belum diaktifkan)

- Scheduler video-only dibuat terpisah dari MainActivity dan ExoPlayer.
- Hanya satu native frame request boleh aktif. Request berikutnya baru dijadwalkan setelah callback worker menyelesaikan request sebelumnya.
- Cadence mengikuti interval frame sumber, batas maksimum 30fps yang digunakan engine #450, kecepatan klip, dan playback rate.
- Posisi timeline diperbarui dari PTS frame yang benar-benar dipresentasikan, bukan dari timer yang berjalan sendiri.
- Generation membatalkan callback terlambat setelah pause/stop/restart. Request ditolak, frame gagal, dan target timeline yang tidak valid menghentikan scheduler dengan alasan terdiagnosis.
- Pergantian klip mengikuti hasil timeline mapper; kecepatan dan interval frame disegarkan untuk klip baru. PTS dikembalikan ke split segment yang mengeluarkan request, bukan sekadar klip pertama dari file yang sama.
- Tes JVM mencakup larangan request tumpang tindih, cadence speed 2x, callback stale setelah cancel, batas klip, dan kegagalan frame.
- Scheduler belum dipanggil MainActivity. ExoPlayer tetap satu-satunya pemilik playback dan audio; tidak ada perubahan audio clock, seek, efek, export, atau renderer.
- Langkah berikutnya adalah menghubungkan scheduler pada pilot video-only ber-feature-flag, dengan ExoPlayer audio clock/fallback tetap aktif dan tanpa mengubah jalur playback normal sebelum uji perangkat.

- CI gate untuk tahap ini: seluruh tes JVM dan `assembleDebug` harus lulus pada head PR terbaru; APK belum untuk instalasi karena scheduler belum diaktifkan runtime.
- Scheduler tidak membatalkan sesi native pada start pertama; pembatalan hanya dilakukan saat benar-benar mengganti sesi yang masih aktif.
- Jika URI sudah dibuka oleh scrub/step sebelum scheduler dimulai, engine mengirim ulang metadata FPS/frame interval yang tersimpan agar cadence tetap sesuai sumber.
- Metadata frame interval diterapkan secara tersinkron sebelum callback worker memulai cadence berikutnya, dan metadata dari URI lama diabaikan setelah batas klip.


## Tahap 14 — lifecycle gate untuk pilot native playback

- Lifecycle controller kini memiliki gate terpisah `playbackPilotEnabled`; gate scrub yang sudah aktif tidak diubah.
- Saat gate playback OFF, perilaku lama tetap sama: playback ExoPlayer membuat renderer native scrub detach sebelum ExoPlayer ditampilkan.
- Saat gate playback ON, controller dapat mempertahankan/attach Surface native selama playback; ExoPlayer tetap terlihat sampai native melaporkan frame pertama yang valid.
- Pause Activity atau Surface hilang tetap memaksa detach native sebelum resource Surface dilepas.
- MainActivity menetapkan `nativePlaybackPilotEnabled = false`. Jadi build ini hanya menguji fondasi lifecycle dan tidak mengubah jalur playback runtime.
- Scheduler belum diaktifkan pada tombol Play. Sebelum gate diubah menjadi ON, tahap berikutnya harus menambahkan sinkronisasi PTS native terhadap posisi audio ExoPlayer, penanganan drift, dan fallback otomatis.
- Tes JVM menambahkan verifikasi bahwa gate OFF mempertahankan handoff lama dan gate ON menunggu frame native pertama sebelum menyembunyikan ExoPlayer.


## Tahap 15 — ExoPlayer master clock dan native video drift guard (selesai; belum diaktifkan)

- ExoPlayer ditetapkan sebagai master clock; posisi audio/player tidak pernah dikoreksi oleh native video.
- CupcakePlaybackClockSynchronizer membandingkan posisi timeline audio ExoPlayer dengan PTS native yang sudah dipresentasikan.
- Drift sampai 50 ms diterima tanpa koreksi.
- Drift menengah meminta re-anchor native ke posisi audio terkini. Scheduler membatalkan serial frame lama, lalu memulai sesi native baru pada posisi master tersebut; jalur ini memakai mekanisme resync #450 yang sudah ada.
- Drift keras (>=120 ms) yang berulang dua kali, drift ekstrem (>=250 ms), atau audio clock yang tidak tersedia menghentikan pilot native agar host dapat kembali ke ExoPlayer.
- Diagnostic sample memuat posisi audio, posisi native, drift, keputusan, jumlah drift keras beruntun, dan alasan.
- Tes JVM mencakup drift kecil, re-anchor, drift keras berulang, fallback ekstrem, audio clock hilang, reset counter, serta integrasi scheduler.
- Perubahan ini hanya menyiapkan kebijakan dan integrasi scheduler. nativePlaybackPilotEnabled tetap OFF; scheduler belum dihubungkan ke tombol Play. ExoPlayer tetap pemilik playback dan audio.
- Audio clock #414, pause/resume #417, native playback #450, efek, export, dan jalur playback normal tidak diubah.
- Build wajib menjalankan seluruh JVM tests dan assembleDebug sebelum APK dipertimbangkan. Aktivasi pilot tetap menunggu tahap wiring/fallback UI dan persetujuan pengujian perangkat.


## Tahap 16 — Hubungkan scheduler ke clock aktual ExoPlayer (selesai; pilot tetap OFF)

- MainActivity kini membuat `CupcakeExoPlayerMasterClock` sebagai sumber posisi master read-only untuk scheduler.
- Clock hanya mengembalikan posisi ketika ExoPlayer sedang `isPlaying` dan `STATE_READY`; ketika pause, buffering, player dilepas, atau posisi tidak valid, clock mengembalikan unavailable sehingga pilot akan fallback dengan aman.
- Posisi yang dibaca menggunakan `currentTimelinePosition()`, bukan `player.currentPosition` mentah. Dengan begitu mapping timeline CAPCAKE tetap memperhitungkan playback group, trim, split, proxy, dan speed klip.
- Scheduler dipasangkan dengan adapter native: resolve target, pemetaan PTS kembali ke timeline, request `playFrame`, cancel serial, diagnostic drift, dan callback stop.
- Lifecycle cleanup hanya menghentikan scheduler jika benar-benar sedang berjalan; scheduler dormant tidak boleh membatalkan request scrub yang masih dimiliki coordinator.
- Tes JVM clock mencakup posisi timeline saat playing/ready, unavailable saat pause/buffering/invalid position, serta exception ketika player sudah dilepas.
- Batas aman: `nativePlaybackPilotEnabled=false`; scheduler hanya dibuat dan belum dimulai dari tombol Play. ExoPlayer tetap satu-satunya pemilik playback dan audio. Belum ada perubahan runtime pada audio, seek, efek, export, atau jalur playback lama.
- Langkah berikutnya adalah membuat pilot start/stop gate yang menunggu Surface native siap dan fallback yang mengembalikan renderer ExoPlayer setelah detach. Jangan mengaktifkan pilot sebelum seluruh gate lifecycle dan pengujian perangkat siap.


## Tahap 17 — fail-closed native playback pilot gate (fondasi siap; runtime tetap OFF)

- Menambahkan `CupcakeNativePlaybackPilotGate` sebagai state machine JVM murni untuk urutan pilot: menunggu Surface native terpasang, baru memulai scheduler, lalu menunggu frame native pertama yang sukses sebelum renderer native boleh ditampilkan.
- ExoPlayer harus tetap terlihat selama menunggu Surface dan frame pertama.
- Gate memiliki timeout terpisah untuk Surface attach (1.500 ms) dan frame pertama (1.800 ms). Kegagalan attach, timeout, scheduler berhenti, audio clock/drift fallback, Activity pause, Surface hilang, atau stop sesi mengembalikan kepemilikan ke ExoPlayer.
- Generation token menolak callback attach/frame/timeout dari sesi lama. Stop/fallback dibuat idempotent untuk menghadapi callback lifecycle yang beradu.
- Kontrak host mewajibkan `restoreToExoPlayer(reason)` menunggu native Surface detach selesai sebelum menampilkan ExoPlayer. Gate tidak mengakses Android View/JNI langsung agar alur ini mudah diuji.
- Tes JVM mencakup attach sukses, frame pertama, attach gagal, timeout Surface, timeout frame pertama, scheduler/lifecycle fallback, dan callback stale.
- **Batas aman:** gate baru berupa fondasi teruji dan belum dihubungkan ke tombol Play/lifecycle MainActivity. `nativePlaybackPilotEnabled=false` tetap dipertahankan. ExoPlayer tetap pemilik playback/audio; belum ada perubahan perilaku runtime.
- Tahap berikutnya adalah wiring host bridge ke gate, kemudian build CI dan review log. Pilot tetap tidak boleh diaktifkan untuk pengujian perangkat tanpa persetujuan eksplisit.

## Tahap 19 — pilot playback native khusus Debug (uji perangkat; Release tetap aman)

- Setelah lifecycle gate, callback Surface attach/lost, timeout, frame pertama, dan fallback terhubung serta CI #2206 sukses, pilot diaktifkan hanya untuk Debug APK melalui `BuildConfig.DEBUG`.
- Release APK tetap memakai ExoPlayer untuk playback normal. Tidak ada perubahan ke jalur export, efek, scrub, frame-step, atau fitur editor lainnya.
- Arsitektur pilot saat ini adalah **video native C++ + audio ExoPlayer**. ExoPlayer tetap master clock; native scheduler hanya mengirim frame video dan melakukan drift guard. Jika audio clock tidak tersedia atau drift melewati batas, pilot berhenti dan renderer kembali ke ExoPlayer setelah Surface native dilepas.
- Audit source native: `scrub_engine.cpp` memakai `AMediaExtractor`/`AMediaCodec` untuk jalur video dan OpenGL ES untuk render. Tidak ditemukan implementasi output audio seperti AAudio, OpenSL ES, Oboe, atau native AudioTrack. Karena itu, jangan menyebut build integrasi ini sebagai playback audio-video native penuh.
- Urutan uji Debug: mulai playback, pastikan frame native pertama sukses sebelum ExoPlayer disembunyikan; pantau `NATIVE_AV_CLOCK`, drift, fallback, dan lifecycle Surface; uji pause/resume, scrub lalu Play, step lalu Play, pindah klip, dan Activity pause/resume.
- **Jangan merge PR #12.** Pilot Debug ini untuk pengujian terkontrol saja. Release tetap aman sampai hasil sinkronisasi audio-video dan stabilitas perangkat disetujui.
