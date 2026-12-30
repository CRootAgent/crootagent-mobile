# Changelog Lontar Mobile (Android)

## v5.1

### Fitur Baru & Peningkatan
- **Kontrol `reasoning_effort` (`off`–`xhigh` 16k) & Mode Orchestrator:** Menambahkan pilihan tingkat penalaran (`xhigh` 16k) pada dialog Prompt & Preferensi serta sakelar Mode Orchestrator di lembar Pengaturan, lengkap dengan preservasi konfigurasi saat merge impor QR (`SyncBundleCodec`) dan keamanan null Gson (`effectiveReasoningEffort()`).
- **Inisiatif Proaktif & Sinkronisasi Simulator Web:** Menyelaraskan direktif partner senior proaktif di `LontarI18n.kt` dan memperbarui simulator web `preview/index.html` dengan tampilan pengaturan v5.1.
- **Pengujian:** Seluruh `43/43` pengujian unit JUnit lulus (`versionCode = 51`, `versionName = "5.1"`).

## v5.0

### Fitur Baru & Peningkatan Besar
- **Sistem Desain Naskah Lontar Siang & Jelaga Kemiri:** Antarmuka dirombak penuh lengkap dengan bundel font OFL, 16 drawable baru, dan rasio kontras WCAG 2.2 AA (`42/42` pasangan warna lulus), disertai simulator web interaktif (`preview/index.html`).
- **Basis Data Room v2 & Ekstraksi Dokumen Aman:** Migrasi penyimpanan sesi ke Room v2 (`LontarRoomDb`), pelestarian konteks lampiran (`attachmentContext`), serta dukungan arsip aman `.pptx`, `.xlsx`, `.epub`, dan `.zip` (`SafeArchiveExtractor`).
- **Ketangguhan Streaming, Konteks `32k` & Failover Presisi:** Timeout OkHttp (`connect 15s` / `read 90s` / `call 240s`), penjaga idle SSE progres token nyata (`75s`), percobaan ulang 1x pada galat `429`/`5xx` sementara berjeda `Retry-After`, *cooldown* kandidat, serta perbaikan bug *substring* HTTP `400` (`generateContent` tidak lagi salah terbaca sebagai rate limit).
- **Antrean Prompt & Notifikasi Audio 3-Nada:** Dukungan mengedit/menghapus antrean prompt, serta 3 channel, pola getar, haptic, dan aset WAV bundel terpisah: Selesai (`lontar_chime.wav`), Failover (`lontar_failover.wav`), dan Error (`lontar_error.wav`).
- **Pengujian:** Seluruh `42/42` pengujian unit JUnit lulus; APK debug `lontar-v5.0.apk` siap pasang.

## v4.2

### Perbaikan
- **Perbaikan `Cek Pembaruan Rilis` Bebas Error `403`:** Pemeriksaan versi terbaru kini memakai redirect publik `github.com/CRootAgent/crootagent-mobile/releases/latest` (tanpa terkena batas 60 request/jam GitHub REST API pada jaringan Wi-Fi/seluler bersama), lalu hanya mengambil catatan rilis secara opsional saat ada versi baru.

## v4.1

### Perbaikan & Penyederhanaan Fokus Mobile
- **Kamera Pindai QR Mode Portrait:** Subclass `PortraitCaptureActivity` kini mengunci kamera QR dalam orientasi tegak (portrait), bukan landscape bawaan ZXing.
- **Dukungan Paket QR Kompresi `lontar1z.`:** Pemindai QR dan dialog impor kini mendukung paket ringkas terkompresi `lontar1z.` (deflate-raw + AES-256-GCM) dari Lontar CLI & Web v4.1 sambil tetap kompatibel penuh dengan `lontar1.`.
- **Perbaikan Kunci Biometrik / PIN Perangkat:** Switch biometrik kini langsung menguji autentikasi saat diaktifkan, mengunci otomatis ketika aplikasi keluar ke background (`onStop`), dan menunggu jendela aktif (`onWindowFocusChanged`) agar dialog biometrik/PIN tidak tertutup diam-diam di Android 11-14 (tidak ikut terkunci saat kembali dari kamera QR, galeri, atau pemilih berkas).
- **Android Kembali Fokus Import-Only:** Menghapus menu input API key/endpoint manual, ekspor paket/QR, dan pilihan mode kerja (Build/Plan/Study) dari Android karena pengaturan tersebut dikhususkan untuk Lontar CLI dan Web. Tampilan info endpoint aktif dan token usage tetap tampil secara read-only.

## v4.0

### Fitur Baru (Wave 3: Ekosistem, Suara, Keamanan & Cadangan)
- **QR Code Sync Dua Arah (`Pindai QR` & `Ekspor Paket & QR lontar1.`):** Kini bisa memindai QR `lontar1.` langsung lewat kamera dari layar Onboarding maupun dialog Impor, serta mengekspor kredensial Android kembali menjadi string, QR code, atau file `.lontar` terenkripsi untuk dipindahkan ke CLI/Web.
- **Voice Input (Mic) & Read Aloud (TTS):** Tombol mikrofon di sebelah tombol kirim mengaktifkan dikte suara Android native (`RecognizerIntent`), dan tombol `Baca`/`Henti` pada setiap balasan AI membacakan respons dengan `TextToSpeech` (Markdown dibersihkan otomatis).
- **Kunci Biometrik / PIN Perangkat:** Opsi di Pengaturan untuk melindungi akses aplikasi memakai sidik jari, wajah, atau PIN/pola kunci layar HP (`BiometricPrompt`).
- **Mode Kerja, System Prompt Kustom & Temperature:** Panel baru di Pengaturan untuk memilih mode (`Build` / `Plan` / `Study`), menulis instruksi sistem tambahan, dan mengatur nilai `temperature` (`0.0` - `2.0`) lintas Gemini, Anthropic, dan OpenAI-compatible.
- **Pencarian Sesi di Sidebar Drawer & Banner Offline:** Kolom pencarian cepat di sidebar memfilter daftar sesi berdasarkan judul maupun isi pesan, sementara banner offline otomatis muncul saat koneksi internet terputus.
- **Backup & Restore Sesi JSON + Cek Pembaruan Rilis:** Cadangkan seluruh sesi ke berkas `.json` lewat Share Sheet, pulihkan kembali tanpa menimpa sesi yang ada, dan cek versi APK terbaru langsung dari GitHub Releases.

## v3.3

### Fitur Baru (Wave 2: Kualitas Baca & Integrasi Native Android)
- **Teks bisa diseleksi & link bisa diketuk:** Seluruh teks obrolan kini mendukung seleksi sebagian (`textIsSelectable`) serta tautan Markdown dan URL `https://` yang bisa langsung diketuk (`URLSpan`).
- **Kartu Blok Kode + Syntax Highlighting + Tombol Salin per Blok:** Blok kode di balasan AI tampil sebagai kartu terpisah dengan pewarnaan sintaks multi-bahasa (tema terang & gelap), scroll horizontal, dan tombol `Salin` khusus per blok kode.
- **Tabel Markdown Scroll Horizontal & Simbol Matematika:** Tabel Markdown tidak lagi terpotong di 24 karakter, melainkan dirender sebagai `TableLayout` dengan scroll horizontal yang bisa diseleksi; rumus LaTeX umum (`$...$`/`$$...$$`) ikut diformat ke simbol matematika Unicode.
- **Android Share Target (`ACTION_SEND` / `ACTION_SEND_MULTIPLE`):** Kini bisa langsung membagikan teks, URL, foto, video, audio, PDF, atau DOCX dari aplikasi lain (WhatsApp, Chrome, Galeri, Files) ke Lontar Android.
- **Share Sheet Native pada Ekspor `.md`:** Ekspor sesi Markdown kini menghasilkan berkas `.md` lewat `FileProvider` dan membuka dialog bagikan Android (simpan ke Files, kirim ke WhatsApp/Drive, dll.).

### Perbaikan Bug
- **Pembersihan Model Sisa Endpoint Kustom:** Menghapus custom provider sekarang ikut menghapus `syncedModels`, `recentModels`, dan `hiddenModels` milik endpoint tersebut agar tidak meninggalkan model sisa di pemilih model.

## v3.2

### Fitur Baru & Peningkatan Kenyamanan
- **Edit, Ulangi (Regenerate), & Hapus Pesan:** Ketuk `Edit` pada pesan Anda untuk menyunting dan mengirim ulang, ketuk `Ulangi` pada balasan AI untuk generate ulang, atau `×` untuk menghapus pesan tunggal.
- **Draft per Sesi & Tombol Ke Bawah:** Ketikan prompt tersimpan terpisah per sesi saat berpindah obrolan. Tombol panah melayang muncul otomatis bila Anda menggulir ke atas selama streaming.
- **Setup Manual Langsung dari Onboarding:** Pengguna baru Android kini dapat langsung mengatur API key dan endpoint manual tanpa wajib mengimpor paket `lontar1.` terlebih dahulu.
- **Haptic Feedback & Durasi Respons:** Umpan balik getaran mikro saat kirim/salin/aksi pesan, serta tampilan durasi balasan (`detik`) bersama statistik token.
- **Dukungan `hidden_models` & Empty State Pemilih Model:** Daftar model kini menyembunyikan model yang disaring dan menampilkan keterangan saat pencarian kosong; tombol `Muat /models` kini menyegarkan provider sesuai chip yang aktif.

### Perbaikan Bug
- **Keamanan API Key Custom Provider:** Mengedit URL atau model custom provider tanpa mengisi ulang kolom API key kini mempertahankan kunci lama yang tersimpan.
- **Tombol Stop Responsif:** Membatalkan streaming langsung memutus panggilan OkHttp (`call.cancel()`) tanpa menunggu timeout 90 detik.
- **Performa UI Bebas Freeze/ANR:** Dekripsi paket `lontar1.` (210.000 iterasi PBKDF2) dipindah ke `Dispatchers.Default`, sedangkan pembacaan lampiran media/PDF dipindah ke `Dispatchers.IO` dengan batas ukuran PDF dan pembersihan otomatis cache kamera.
- **Navigasi & Stabilitas Sesi:** Tombol Back HP menutup sidebar drawer terlebih dahulu, eliminasi kedipan layar onboarding saat cold start, perbaiki race condition saat `/compact` sembari pindah sesi, perbarui long-press salin & token usage pada `PAYLOAD_STREAM`, aktifkan `stream_options.include_usage` pada provider OpenAI-compatible, filter blok `thought` Gemini non-SSE, serta hilangkan permintaan izin storage berlebih saat memakai Photo Picker/SAF.

## v3.1
- Kartu lampiran besar dengan preview thumbnail, dukungan video & audio, tampilan endpoint & token usage, perbaikan Ringkas, auto-switch model saat failover, bahasa otomatis mengikuti sistem Android, fitur Pin sesi, dan menu titik tiga (`⋮`) sesi.
