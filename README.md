# Lontar Mobile

Klien Android native (Kotlin MVVM) untuk ekosistem **Lontar** (`crootagent-mobile`).

## Fitur Utama

- **Import-Only Sync (`lontar1.` / `.lontar`):** Android sengaja tidak menyediakan input API key manual. Pengguna mengimpor teks atau berkas `.lontar` yang diekspor dari Lontar CLI maupun Lontar Web menggunakan PIN dekripsi (`PBKDF2-HMAC-SHA256` + `AES-256-GCM`).
- **Penyimpanan Terenkripsi (`EncryptedSharedPreferences`):** Konfigurasi terimpor disimpan terenkripsi dengan AndroidX `MasterKey` AES256-GCM dan membersihkan penyimpanan plaintext lama secara otomatis.
- **Multi-Provider Native Streaming & Auto-Failover:** Memanggil langsung Google Gemini (`x-goog-api-key` header), Anthropic Claude, Groq, OpenRouter, DeepSeek, GitHub Models, SambaNova, Mistral, OpenAI, Ollama, serta endpoint OpenAI-compatible kustom lewat OkHttp streaming SSE, pemisahan `<think>`, tombol Hentikan, muat model live (`/models`), dan failover otomatis.
- **Lampiran Berkas, Multi-Sesi & 12 Bahasa:** Mendukung lampiran `.docx` native (`ZipInputStream`), berkas teks/kode, gambar, serta PDF visual (`PdfRenderer` hingga 4 halaman) dengan dialog konfirmasi konteks `> 16.000` karakter, mode `Build`/`Plan`/`Study`, penyimpanan multi-sesi lokal + `/compact`, format Markdown + tombol salin, dan pilihan 12 bahasa.

## Pengujian & Build Lokal

```bash
./gradlew test assembleDebug
# Menghasilkan app/build/outputs/apk/debug/lontar-v1.3.apk
```

Dilisensikan di bawah **GNU General Public License v3.0 (GPL-3.0)**, **Ahmad Zakky Nurfauzan** (NPM: **714250028**) & **Izat Ibrahimovic Irawan** (NPM: **714250024**), D4TI ULBI Bandung.
