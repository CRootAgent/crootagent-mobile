# Lontar Mobile

Klien Android native (Kotlin MVVM) untuk ekosistem **Lontar** (`crootagent-mobile`).

## Fitur Utama

- **Import-Only Sync (`lontar1.` / `lontar1z.` / QR Portrait):** Android sengaja tidak menyediakan pengaturan API key/endpoint manual, ekspor kunci, maupun mode kerja CLI/Web. Pengguna cukup memindai QR Code (portrait) atau mengimpor teks/berkas `.lontar` terenkripsi (`PBKDF2-HMAC-SHA256` + `AES-256-GCM`) dari Lontar CLI maupun Lontar Web.
- **Penyimpanan Terenkripsi & Kunci Biometrik (`EncryptedSharedPreferences` + `BiometricPrompt`):** Konfigurasi disimpan terenkripsi dengan AndroidX `MasterKey` AES256-GCM serta opsi kunci biometrik/PIN perangkat setiap membuka atau kembali ke aplikasi.
- **Multi-Provider Native Streaming, Suara & Token Usage:** Memanggil langsung Google Gemini (`x-goog-api-key` header), Anthropic Claude, Groq, OpenRouter, DeepSeek, GitHub Models, SambaNova, Mistral, OpenAI, Ollama, serta endpoint OpenAI-compatible kustom lewat OkHttp streaming SSE, pemisahan `<think>`, input dikte suara (Mic), Read Aloud (`TextToSpeech`), custom system prompt & temperature, pencarian sesi, banner offline, backup/restore JSON, cek pembaruan GitHub Releases, info endpoint & token usage, serta failover otomatis ke model pengganti.
- **Lampiran Multimedia, Share Target, Pin Sesi & Bahasa Sistem:** Mendukung lampiran `.docx` native (`ZipInputStream`), berkas teks/kode, foto, video (`mp4`/`mov`/`webm`), audio (`mp3`/`wav`/`m4a`/`ogg`), serta PDF visual (`PdfRenderer` hingga 4 halaman), terima berbagi file/teks langsung dari aplikasi lain (`ACTION_SEND`), ekspor `.md` via Share Sheet, kartu blok kode + tabel horizontal, pin sesi, `/compact`, dan sinkronisasi bahasa otomatis ke sistem Android.

## Pengujian & Build Lokal

```bash
./gradlew test assembleDebug
# Menghasilkan app/build/outputs/apk/debug/lontar-v4.1.apk
```

Dilisensikan di bawah **GNU General Public License v3.0 (GPL-3.0)**, **Ahmad Zakky Nurfauzan** (NPM: **714250028**) & **Izat Ibrahimovic Irawan** (NPM: **714250024**), D4TI ULBI Bandung.
