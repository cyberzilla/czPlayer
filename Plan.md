# Project Plan: czPlayer — Video Player ala MX Player dengan Auto-Skip Adegan Kurang Pantas (`.pbf`)

## 1. Ringkasan Proyek & Arsitektur Teknis

Membangun pemutar video Android yang menggabungkan kenyamanan sentuh ala **MX Player** dengan mesin sensor & **Auto-Skip adegan kurang pantas** berbasis file bookmark **PotPlayer (`.pbf`)** serta editor `.pbf` bawaan. Distribusi tahap awal difokuskan melalui **GitHub Releases (APK sideload)** sehingga bebas memanfaatkan akses berkas penuh (*All Files Access*) tanpa pembatasan kebijakan Play Store.

> **Catatan Keputusan Arsitektur (ADR):**
> Modul resmi `media3-decoder-ffmpeg` di AndroidX Media3 hanya mendukung decoding **audio** (tidak menyediakan demuxer `libavformat` untuk mode HW+, decoder video `libavcodec` untuk Hi10P/WMV/FLV, maupun ekstraktor font attachment MKV untuk `libass`). Oleh karena itu, engine playback utama menggunakan **`libmpv` (`FFmpeg` + `libass` + `OpenGL ES`)** via JNI di balik antarmuka `PlayerEngine`, yang diintegrasikan ke **`androidx.media3:media3-session` (`MediaSessionService`)** agar tetap kompatibel penuh dengan kontrol media sistem Android, Background Play, dan PiP.

### Spesifikasi Target & Stack Teknologi
* **Target Platform:** Android Kotlin (`minSdk 26` / Android 8.0, `targetSdk 35` / Android 15), ABI `arm64-v8a` & `armeabi-v7a` (opsional `x86_64` untuk emulator).
* **Bahasa Pemrograman:** Kotlin (Coroutines, `StateFlow`) & C/C++ (JNI/NDK untuk jembatan `libmpv` dan pemrosesan frame/audio tingkat rendah).
* **Media & Subtitle Engine:**
  * `libmpv` (menggabungkan `FFmpeg` `libavformat`/`libavcodec`/`libavfilter` + `libass` + rendering `OpenGL ES` GPU) untuk mode dekoder **HW**, **HW+**, dan **SW**, serta dukungan native EAC3, DTS, TrueHD, Hi10P, WMV, FLV, dan attachment font MKV.
  * `androidx.media3:media3-session` (`MediaSessionService` + `SimpleBasePlayer` adapter) untuk manajemen playback latar belakang, Audio Focus, tombol headset/Bluetooth, dan notifikasi media.
* **UI & Gesture Layer:** Custom `FrameLayout` / `SurfaceView` (atau `TextureView` fallback) dengan **Blackout Transition Curtain** untuk mencegah kebocoran frame saat skip, serta Material 3 (Edge-to-Edge + Display Cutout support) untuk browser file, editor, dan pengaturan.
* **Penyimpanan & Database:**
  * `Room` (`SQLite`): Riwayat pemutaran, posisi terakhir (`lastPositionMs`), konfigurasi dekoder per video, preferensi folder, konfigurasi keamanan/PIN, serta **Internal `.pbf` Sidecar Cache** (cadangan untuk URI `content://` atau media read-only).
  * **Akses Berkas:** `MANAGE_EXTERNAL_STORAGE` (*All Files Access* sebagai jalur utama via `java.io.File` agar pemindaian & penulisan `.pbf`/`.srt`/`.ass` cepat) + fallback **SAF (`ACTION_OPEN_DOCUMENT` / `ACTION_OPEN_DOCUMENT_TREE`)** untuk SD Card terkunci atau file dari aplikasi eksternal (`content://`).
* **Dependency Injection:** **Hilt** untuk menyatukan siklus hidup `MediaSessionService`, `Room`, `AutoSkipController`, dan `PlayerActivity`.

### Struktur Modul & Paket
```text
com.czplayer/
├── core/
│   ├── engine/           # Abstraksi PlayerEngine, JNI libmpv bridge, & kontrol HW/HW+/SW
│   ├── subtitle/         # Kontrol libass (font, charset, delay, sync) & Subtitle Suppressor
│   ├── autoskip/         # PbfParser, PbfWriter (UTF-16LE), SkipZone, AutoSkipController
│   └── security/         # PinManager, BiometricGuard, StrictModePolicy, SafeThumbnailHelper
├── service/
│   └── PlayerService     # MediaSessionService pemilik siklus hidup engine (Background Play & PiP)
├── data/
│   ├── local/            # Room DB (VideoHistoryEntity, FolderConfigEntity, SidecarPbfEntity)
│   └── repository/       # Pemindai direktori, resolver .pbf/.srt, SAF & content:// fallback
├── ui/
│   ├── browser/          # Daftar folder/video, badge NEW, safe thumbnail, & metadata
│   ├── player/           # PlayerActivity, HUD, Blackout Curtain, PiP, Equalizer, Sleep Timer
│   ├── gesture/          # MxGestureOverlayView (Brightness, Volume+Boost, Seek, Zoom, Kid Lock)
│   └── editor/           # Editor .pbf bawaan (Mark Start/End, Nudge, Global Shift, Preview)
└── di/                   # Hilt Modules (AppModule, DatabaseModule, PlayerModule)
```

---

## 2. Roadmap Pengembangan Bertahap

### Fase 1: Fondasi Media Engine, Service & Multi-Decoder (HW, HW+, SW)
* **Kompilasi Native & Bridge `libmpv` + `MediaSessionService`:**
  * Build skrip NDK (`libmpv`, `FFmpeg`, `libass`, `fribidi`, `harfbuzz`, `freetype`) dengan profil lisensi konsisten untuk distribusi GitHub.
  * Bangun `PlayerService` berbasis `MediaSessionService` sebagai pemilik tunggal instance `PlayerEngine`, sehingga `PlayerActivity` dapat menempel/melepas `Surface` tanpa memutus playback saat rotasi, PiP, atau Background Play.
* **Implementasi 3 Mode Dekoder:**
  * **HW (Hardware):** `hwdec=mediacodec` (zero-copy langsung ke `MediaCodec` surface) untuk efisiensi baterai pada 4K/HDR.
  * **HW+ (Hardware Plus):** `hwdec=mediacodec-copy` — demuxer `FFmpeg` (`libavformat`) menangani kontainer kompleks & filter audio, dekoding video lewat hardware `MediaCodec`, lalu frame diteruskan ke GPU shader untuk fleksibilitas rendering/crop/zoom.
  * **SW (Software):** `hwdec=no` (`libavcodec` full CPU) dengan mekanisme **fallback otomatis** jika mode HW/HW+ gagal memutar codec tertentu (misal Hi10P, WMV, FLV lama).
* **Kontrol Pemutaran, Audio & Equalizer:**
  * Switcher trek audio & subtitle secara real-time tanpa menghentikan video.
  * Kecepatan pemutaran (`0.25x` – `4.0x`) dengan `audio-pitch-correction=yes`.
  * **Equalizer 10-Band & Audio Boost (`101%` – `200%`):** Diimplementasikan langsung di pipeline filter audio `libavfilter` (`equalizer` + `volume` + `acompressor`/`alimiter`) agar bebas *clipping* dan tetap bekerja di semua perangkat (termasuk trek EAC3/DTS yang didecode ke PCM), tanpa bergantung pada `LoudnessEnhancer` yang rawan gagal di beberapa OEM.
  * Fitur *A-B Repeat*, *Sleep Timer*, dan *Background Play* dengan notifikasi media kontrol.

---

### Fase 2: Replikasi UI/UX, Edge-to-Edge & Sistem Gestur Khas MX Player
* **Browser Folder & File Video:**
  * Pengelompokan video berdasarkan folder penyimpanan.
  * Indikator status video: label **NEW** untuk video yang belum pernah diputar, progres bar mini pada thumbnail, serta dialog/tombol *Resume*.
  * **Safe Thumbnail Generator:** Ekstraksi thumbnail folder/video secara otomatis menghindari timestamp yang jatuh di dalam `SkipZone` aktif agar thumbnail browser tidak menampilkan frame adegan kurang pantas.
  * Tampilan metadata teknis (resolusi, durasi, ukuran file, indikator adanya file `.pbf` / subtitle eksternal).
* **Dukungan Layar Modern (Android 15+):**
  * Manajemen *Edge-to-Edge*, *Immersive Sticky Mode*, serta opsi tampil di area *Notch / Display Cutout*.
  * Tombol **Orientation Lock** (Auto mengikuti rasio aspek video Portrait/Landscape, atau Lock manual).
* **Custom Touch Gesture Layer (`MxGestureOverlayView`):**
  * **Swipe Vertikal Sisi Kiri:** Mengatur kecerahan lokal (`window.attributes.screenBrightness`). Pada sentuhan pertama saat nilai masih `-1.0f`, sistem membaca nilai kecerahan sistem aktual (`Settings.System.SCREEN_BRIGHTNESS`) sebagai titik awal agar layar tidak melompat gelap/terang secara mendadak.
  * **Swipe Vertikal Sisi Kanan:** Mengatur volume media (`AudioManager`) `0%`–`100%` menggunakan akumulator delta float (agar tidak tersangkut pada step integer sistem), lalu berlanjut ke **Audio Boost (`101%`–`200%`)**.
  * **Swipe Horizontal:** *Fine-grained scrubbing* dengan waktu target (`00:14:22`) dan selisih (`+00:18`). Di **Strict Mode**, pratinjau frame scrubbing dinonaktifkan/disensor jika pointer berada di dalam `SkipZone`.
  * **Pinch-to-Zoom & Pan:** Memperbesar tampilan video hingga `400%` dan menggeser frame.
  * **Mode Aspek Rasio:** Beralih cepat antara *Fit to Screen*, *Stretch*, *Crop*, dan *100% Original*.
  * **Double Tap:** Ketuk ganda kiri (`-10s`), kanan (`+10s`), dan tengah (`Play/Pause`) dengan resolusi konflik *single-tap* HUD yang responsif.
* **Sistem Kunci Layar, Kid Lock & Picture-in-Picture (PiP):**
  * **Standard Lock & Kid Lock:** Memblokir gestur sistem saat Kid Lock aktif dengan efek visual sentuhan interaktif; hanya terbuka dengan ketukan 4 sudut layar searah jarum jam (opsi tambahan: wajib PIN jika dalam *Strict Mode*).
  * **Picture-in-Picture (PiP):** Dukungan jendela mengambang saat pengguna menekan Home, lengkap dengan aksi Play/Pause/Seek serta tetap menjalankan mesin Auto-Skip.

---

### Fase 3: Mesin Subtitle Lanjutan (`libass`) & Proteksi Bocor Teks
* **Rendering Presisi Tinggi & Font MKV:**
  * Rendering penuh `.ass`/`.ssa` via `libass` (karakteristik warna, posisi animasi, karaoke, dan ekstraksi otomatis font attachment `.ttf`/`.otf` di dalam kontainer MKV).
  * Dukungan `.srt`, `.vtt`, `.sub`, serta deteksi otomatis encoding karakter lama (UTF-8, Shift-JIS, Windows-1252, Arabic CP1256) + opsi pilih charset manual.
  * Transformasi subtitle mengikuti mode zoom/pan & rasio aspek untuk typesetting yang terikat pada objek video.
* **Gestur & Panel Kustomisasi Subtitle:**
  * Geser vertikal pada area subtitle (`sub-pos`) dan pinch pada teks (`sub-scale`).
  * Penyesuaian sinkronisasi waktu cepat (`-0.1s` / `+0.1s`) di HUD, pemilihan font eksternal (`.ttf`/`.otf`), warna, *outline*, bayangan, dan kotak latar belakang.
* **Subtitle Suppression pada Zona Skip:**
  * Dialog/subtitle yang timestamp efektifnya (setelah memperhitungkan *subtitle delay*) masuk ke dalam `SkipZone` otomatis disembunyikan dan dibersihkan dari render buffer saat terjadi skip/mute/blur agar kalimat tidak pantas tidak bocor di layar.

---

### Fase 4: Mesin Sensor & Auto-Skip File `.pbf` (PotPlayer Bookmark File)
* **Penemuan Otomatis & Fallback Penyimpanan `.pbf`:**
  * Saat `NamaVideo.mkv` dibuka, sistem mencari `NamaVideo.pbf` (maupun variasi `NamaVideo.mkv.pbf`, *case-insensitive*) di direktori yang sama melalui jalur `File` (`MANAGE_EXTERNAL_STORAGE`) atau `DocumentFile` SAF.
  * Untuk video yang dibuka lewat Intent eksternal (`content://` dari Telegram/WhatsApp/File Manager) atau media *read-only*, tersedia tombol **"Load / Attach `.pbf` Manual"** dan penyimpanan otomatis di **Internal `.pbf` Sidecar Cache** (terikat pada `fileName + fileSize + partialHash`).
* **Parser & Writer `.pbf` Non-Destruktif (`PbfParser` & `PbfWriter`):**
  * **Deteksi Encoding:** Membaca BOM **UTF-16LE**, **UTF-16BE**, **UTF-8**, ditambah heuristik pola byte null (`0x00`) jika file `.pbf` dibuat tanpa BOM.
  * **Parsing Aman:** Memproses section `[Bookmark]` dengan format `index=timestamp_ms*judul*hex_data` menggunakan pemisahan `*` pertama dan `*` terakhir (aman bila judul mengandung `*`), serta streaming/skip aman bila `hex_data` berisi thumbnail berukuran besar.
  * **Penulisan Non-Destruktif (`PbfWriter`):** Menyimpan kembali hasil edit dalam **UTF-16LE dengan BOM (`FF FE`)** dan *line ending* **CRLF (`\r\n`)** agar 100% kompatibel dengan PotPlayer desktop, **sambil mempertahankan section lain (`[PlayInfo]`, dll.) serta bookmark biasa (non-skip)** yang sudah ada di file.
* **Model Zona (`SkipZone`) & Variasi Aksi Sensor:**
  * **Aturan Konversi & Normalisasi:**
    1. Seluruh entri diurutkan (*ascending* berdasarkan `timestampMs`), zona yang tumpang-tindih (*overlapping*) atau berdempetan digabung, dan konflik tag yatim (`Start` tanpa `End`) diselesaikan secara deterministik.
    2. **Pasangan Kata Kunci (`Start` -> `End`):** Menyatukan penanda awal (`Skip Start`, `Sensor`, `OP`, `[skip]`, `[mute]`, `[blur]`) dengan penanda akhir berikutnya (`End`, `Skip End`, `Resume`, `[/skip]`).
    3. **Durasi Eksplisit:** Mendukung format durasi pada judul seperti `Sensor +45s`, `Mute [8s]`, atau `Intro [90s]`.
    4. **Range Mode:** Opsi sakelar agar setiap pasangan berurutan (`0->1`, `2->3`, dst.) otomatis menjadi rentang aksi.
  * **Tipe Aksi per Zona:**
    * **`SKIP` (Default):** Melompati seluruh adegan dari `startMs` ke `endMs`.
    * **`MUTE`:** Membisukan audio dan menyembunyikan subtitle selama `[startMs, endMs]` tanpa memotong gambar (ideal untuk kata kasar/desahan di tengah dialog penting).
    * **`BLUR` / `BLACKOUT`:** Menutup/memburamkan layar selama `[startMs, endMs]` (dengan opsi ikut mute audio) jika tidak ingin memutus alur musik/audio.
  * **Tag Kategori:** Mendukung pengelompokan kategori pada judul (misal `Nudity`, `Violence`, `Gore`, `Profanity`, `Kissing`, `Intro/OP`, `Spoiler`) sehingga pengguna dapat mengaktifkan/menonaktifkan filter per kategori.
* **Eksekusi Presisi Anti-Bocor (`AutoSkipController`):**
  * **Anti-Frame-Flash & Anti-Audio-Bleed:** Menggunakan observer berpresisi tinggi + *lookahead window* (`~100–150ms` sebelum `startMs` terskala `playbackSpeed`). Sesaat sebelum seek, sistem mengaktifkan **Blackout Curtain** di atas video dan membisukan audio sesaat hingga `hr-seek=yes` selesai dan frame pertama di `endMs` ter-render.
  * **Penanganan Batas & Anti-Loop:**
    * Zona mulai di `0ms`: Player langsung memulai di `endMs` sebelum frame pertama ditampilkan.
    * Zona berakhir di `>= durationMs`: Langsung selesaikan video / lanjut ke file berikutnya.
    * Guard anti-loop apabila keyframe decoder bergeser beberapa milidetik dari `endMs`.
  * **Rewind Guard (`-10s` / Swipe Mundur):** Jika pengguna melakukan rewind dari posisi setelah `endMs` dan target mendarat di dalam `[startMs, endMs]`, posisi otomatis diarahkan mundur ke **sebelum `startMs`** (bukan terjebak masuk ke adegan yang disensor atau terlempar maju lagi).
  * **Interaksi `A-B Repeat`:** Zona skip di dalam rentang `A-B` tetap dieksekusi saat melintasi rentang pengulangan, dan titik `A`/`B` ditolak/digeser jika jatuh di tengah zona skip aktif.
* **Dua Profil Mode Eksekusi:**
  1. **Strict / Safe Mode *(Rekomendasi Default untuk Adegan Kurang Pantas)*:**
     * Menyembunyikan marker warna di seekbar (tidak membocorkan lokasi adegan).
     * Menonaktifkan tombol *Undo*, *Prompt Mode*, *Manual Seek Bypass*, dan preview scrubbing di atas zona skip.
     * Dilindungi **PIN / Biometrik** untuk mengubah mode, menonaktifkan Auto-Skip, atau membuka Editor `.pbf`.
  2. **Convenience Mode *(Untuk Intro / Sponsor / Review)*:**
     * Menampilkan marker berwarna pada seekbar.
     * Mendukung pilihan *Instant Auto-Skip* (dengan tombol *Undo* 3 detik), *Prompt Button Mode* (*"Skip Segment"*), dan *Smart Manual Seek Bypass*.
* **Built-in `.pbf` Editor (Baca & Tulis):**
  * Tombol cepat *"Mark Start"* & *"Mark End"* disertai pemilih aksi (`Skip` / `Mute` / `Blur`) dan kategori.
  * **Fine-Tuning Nudge:** Tombol geser halus (`-1s`, `-0.5s`, `+0.5s`, `+1s`, `±1 frame`) pada `startMs` & `endMs`.
  * **Global Offset Shift (`±X detik`):** Menggeser seluruh timestamp `.pbf` sekaligus jika versi video memiliki perbedaan durasi logo pembuka/cut, lengkap dengan peringatan jika ada `endMs > durationMs`.
  * **Preview Transition:** Menguji lompatan mulai `startMs - 2s` untuk memastikan transisi mulus tanpa satu frame pun yang bocor.

---

### Fase 5: Pengujian, Optimasi & Rilis GitHub
* **Pengujian Kompatibilitas Codec & Performa:**
  * Uji pemutaran 1080p dan 4K HEVC (8-bit & 10-bit/Hi10P), EAC3/DTS/TrueHD, dan typesetting `.ass` berat pada mode **HW**, **HW+**, dan **SW**.
  * Verifikasi konsumsi baterai, RAM, dan kestabilan transisi `PlayerService` antara Activity, PiP, dan Background Play.
* **Pengujian Ketat Anti-Bocor & Edge-Case `.pbf`:**
  * Uji *frame-by-frame* (rekam layar 60fps/120fps) pada transisi skip untuk memastikan **nol frame bocor** di kecepatan `0.5x`, `1.0x`, hingga `2.0x`.
  * Uji skenario **Rewind `-10s`** tepat setelah zona skip, zona di `0ms`, zona di akhir video, zona tumpang-tindih, dan interaksi dengan `A-B Repeat`.
  * Uji keamanan **Strict Mode** (PIN lock, hidden marker, safe thumbnail, subtitle suppression saat subtitle delay digeser).
  * Validasi file `.pbf` kosong, tanpa BOM, judul berkarakter `*` atau Unicode (Jepang/Arab), baris ber-thumbnail hex besar, preservasi `[PlayInfo]`, serta verifikasi membuka hasil `.pbf` di PotPlayer Windows.
* **Rilis GitHub:**
  * Konfigurasi GitHub Actions CI untuk build APK debug/release terpisah per ABI (`arm64-v8a`, `armeabi-v7a`, universal) dan verifikasi unit test `PbfParser`/`SkipZone`/`AutoSkipController`.

---

## 3. Checklist Implementasi Teknis

- [x] **Setup Proyek:** Inisialisasi proyek Android Kotlin (`minSdk 26`, `targetSdk 35`), Hilt DI, konfigurasi NDK/build `libmpv` (`FFmpeg` + `libass`), dan `androidx.media3:media3-session`.
- [x] **Core Engine & Service:** Implementasi `PlayerService` (`MediaSessionService`), abstraksi `PlayerEngine` (`libmpv` JNI), switch mode `HW` / `HW+` / `SW` dengan fallback otomatis, Equalizer & Audio Boost `200%` anti-clipping.
- [x] **File Browser & Storage:** Pemindai folder via `MANAGE_EXTERNAL_STORAGE` + SAF/`content://` fallback, Room DB untuk resume playback + Sidecar Cache, badge `NEW`, dan **Safe Thumbnail**.
- [x] **Gesture Overlay & Layar:** Implementasi kontrol sentuh brightness (dengan seed sistem), volume + boost, horizontal seek, pinch-to-zoom `400%`, Kid Lock 4-sudut, Edge-to-Edge/Cutout, dan Orientation Lock.
- [x] **Subtitle Engine:** Kontrol `libass` (termasuk MKV embedded font & deteksi charset), gestur posisi/ukuran subtitle, dialog sinkronisasi waktu, dan **Subtitle Suppressor** di dalam `SkipZone`.
- [x] **PBF Auto-Skip & Security Engine:** Implementasi `PbfParser`/`PbfWriter` non-destruktif (UTF-16LE BOM + CRLF), aksi `Skip`/`Mute`/`Blur`, **Lookahead + Blackout Curtain** anti-frame-flash, **Rewind Guard**, **Strict Mode (+ PIN)** vs **Convenience Mode**, marker seekbar kondisional, dan editor `.pbf` (Nudge, Global Offset Shift, Preview).
- [ ] **Finishing & Rilis:** Dukungan PiP, Background Audio, interaksi `A-B Repeat` & Sleep Timer, pengujian anti-bocor lintas mode dekoder, dan setup CI/CD GitHub Releases *(kode & GitHub Actions CI sudah siap; pengujian perangkat fisik / rekaman layar 60fps & rilis tag GitHub belum dijalankan)*.
