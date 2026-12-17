# RPF7 Explorer (Android APK Project)

Aplikasi Android (Kotlin + Material 3) untuk membaca, mengekstrak, dan me-*replace* isi arsip **RPF7** (GTA V) langsung dari HP tanpa PC.

## Fitur Utama
- **Streaming Reader (`RandomAccessFile`)**: aman membuka file `.rpf` berukuran besar tanpa memenuhi RAM.
- **Parser RPF7 Lengkap**: deteksi header (`OPEN`, `NONE`, `AES`, `NG`), direktori bertingkat, file biner, dan resource `RSC7`.
- **Pencarian Global**: cari nama file/folder di seluruh isi arsip.
- **Ekstrak File**: otomatis decompress `ZLIB / raw Deflate` untuk file biner terkompresi.
- **Replace File (Arsip `OPEN` / `NONE`)**: mendukung mode **RAW (uncompressed)** dan **ZLIB Deflate** — otomatis menulis *in-place* jika muat di slot 512-byte lama atau *append* ke akhir arsip bila ukuran lebih besar.
- **Hook AES Key Pribadi**: tombol *Import AES Key (.bin)* untuk membaca arsip AES dengan key 32-byte milikmu sendiri (tanpa key bawaan Rockstar di kode).

## Cara Build Jadi APK via GitHub Actions (Tanpa PC)
1. Buat repository baru di GitHub lewat browser/aplikasi HP.
2. Upload seluruh isi folder proyek ini (termasuk folder `.github/workflows/build-apk.yml`).
3. Buka tab **Actions** → pilih workflow **Build RPF7 Explorer APK** → tekan **Run workflow** (otomatis jalan juga tiap kali `push` ke `main`).
4. Setelah hijau (sekitar 2–4 menit), buka hasil run → download **RPF7-Explorer-debug-apk**.
5. Ekstrak `.zip` artifact tersebut, lalu install `app-debug.apk`.

## Catatan Penting
- **Selalu backup** file `.rpf` asli sebelum melakukan *replace*.
- Berikan izin **Akses semua file** (`MANAGE_EXTERNAL_STORAGE`) saat membuka arsip agar aplikasi mengedit langsung file asli (*Direct R/W*), bukan menyalin ke cache.
- Arsip retail berenkripsi **NG (`0x0FEFFFFF`)** saat ini hanya terdeteksi headernya; fitur browse/extract/replace langsung ditujukan untuk arsip `OPEN`/`NONE` (atau baca AES dengan key pribadi).
