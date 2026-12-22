# RPF7 Explorer v1.1 (Android APK Project)

Aplikasi Android (Kotlin + Material 3) untuk membaca, mengekstrak, me-*replace* file biner/resource `RSC7`, dan memasang mod grafik/mobil langsung dari `.zip`/`.oiv` pada arsip **RPF7** (GTA V) tanpa PC.

## Yang Baru di v1.1
- **Install Mod `.ZIP` / `.OIV` Langsung**: otomatis mencocokkan & me-*replace* file mod grafik/data (`.xml`, `.meta`, `.dat`) dan model/tekstur (`.yft`, `.ytd`, `.ydr`) ke arsip `.rpf` yang sedang terbuka.
- **Auto-Register Add-on Mobil `dlc.rpf`**: mendeteksi `dlc.rpf` di dalam `.zip`, menyalin ke `dlcpacks/<nama>/`, dan otomatis mendaftarkan `<Item>dlcpacks:/<nama>/</Item>` ke `dlclist.xml`.
- **Replace Resource `RSC7`**: mendukung ganti file `.yft`, `.ytd`, `.ydr`, `.ydd` langsung dengan membaca ulang `systemFlags` & `graphicsFlags`.
- **Buka Nested `.RPF` di Dalam Aplikasi**: buka `vehicles.rpf`/`dlc.rpf` di dalam arsip induk, edit, lalu ketuk **Simpan ke Induk**.
- **Kelola `dlclist.xml`**: tambah atau hapus entri DLC pack langsung dari tombol `dlclist.xml`.

## Cara Build APK via GitHub Actions (Tanpa PC)
1. Upload `GTAVRpfEditor-v1.1-Android-Project.zip` ke repo GitHub kamu (`otwo95j-beep/rpf7-explorer`).
2. Buka **Codespaces**, jalankan:
   `unzip -o GTAVRpfEditor-v1.1-Android-Project.zip && rm GTAVRpfEditor-v1.1-Android-Project.zip && git add . && git commit -m "upgrade v1.1" && git push`
3. Tunggu **Actions → Build RPF7 Explorer APK** selesai, lalu download `RPF7-Explorer-debug-apk`.
