# czPlayer

Pemutar video Android berbasis Kotlin & `libmpv` dengan pengalaman sentuh ala MX Player dan fitur **Auto-Skip / Sensor Segmen** berbasis file bookmark **PotPlayer (`.pbf`)**.

## Fitur Utama

* **Multi-Decoder (`HW`, `HW+`, `SW`):** Berbasis `dev.jdtech.mpv:libmpv` (`FFmpeg` + `libass` + `OpenGL ES`) dengan fallback otomatis (`mediacodec` → `mediacodec-copy` → `SW`).
* **Auto-Skip & Sensor `.pbf`:**
  * Mendukung format native PotPlayer `[PlaySkip]` (`index=enabled*startMs*durationMs`) dan `[Bookmark]` (`Start -> End`, durasi eksplisit `+45s`/`[90s]`, dan *Range Mode*).
  * Mendukung pembacaan UTF-16LE/BE/UTF-8 (dengan atau tanpa BOM) dan penulisan non-destruktif UTF-16LE BOM + CRLF.
  * Tiga aksi per segmen: **`SKIP`** (lompat dengan *Blackout Curtain* anti-frame-flash), **`MUTE`** (bisukan suara & sembunyikan subtitle), dan **`BLUR`** (blur video live via `RenderEffect` pada Android 12+ / veil pada Android 8–11).
  * **Strict Mode (PIN / Biometrik)** vs **Convenience Mode** (*marker seekbar*, *Prompt*, *Undo 3d*, *Manual Seek Bypass*), serta **Rewind Guard** (`-10s`).
  * **Editor `.pbf` Bawaan:** Tandai awal/akhir langsung saat memutar video, geser halus `±0.5s` & `±1f`, *Global Offset Shift*, *Preview Transition*, simpan langsung atau ekspor `.pbf`.
* **Gestur & Pengalaman Putar:** Brightness (seed kecerahan sistem), Volume + **Audio Boost hingga 200%**, horizontal seek, pinch-to-zoom `400%`, **Equalizer 10-Band**, **A-B Repeat**, **Sleep Timer**, **Picture-in-Picture (PiP)**, **Background Play** (`MediaSessionService`), Standard Lock & Kid Lock 4-sudut, serta deteksi **Auto-Rotate**.
* **Subtitle Engine (`libass`):** Dukungan font tersemat MKV, font bawaan anti-tema (`Droid Sans` & `Inter`), deteksi encoding otomatis (`juniversalchardet`), slider ukuran/posisi/outline yang tersimpan, serta penyembunyian teks selama zona sensor aktif.

## Build & Pengujian

```bash
# Jalankan unit test
./gradlew :app:testDebugUnitTest

# Build APK debug per-ABI & universal
./gradlew :app:assembleDebug
```

APK hasil build tersedia di `app/build/outputs/apk/debug/`.

## Arsitektur & Catatan

Lihat dokumen rencana di [Plan.md](Plan.md) untuk rincian arsitektur modul dan roadmap pengembangan.
