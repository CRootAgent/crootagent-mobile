# Changelog Lontar Mobile (Android)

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
