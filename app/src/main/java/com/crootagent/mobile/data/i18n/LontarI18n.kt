package com.crootagent.mobile.data.i18n

data class LontarLanguage(
    val code: String,
    val menuLabel: String,
    val nativeName: String,
    val aiDirective: String
)

object LontarI18n {
    val LANGUAGES = listOf(
        LontarLanguage(
            code = "id",
            menuLabel = "Bahasa Indonesia",
            nativeName = "Bahasa Indonesia",
            aiDirective = "Bahasa antarmuka pengguna: Bahasa Indonesia. Jawab dalam Bahasa Indonesia kecuali pengguna meminta bahasa lain."
        ),
        LontarLanguage(
            code = "en",
            menuLabel = "English",
            nativeName = "English",
            aiDirective = "User interface language: English. Reply in English unless the user explicitly writes in or requests another language."
        ),
        LontarLanguage(
            code = "zh",
            menuLabel = "Chinese (中文)",
            nativeName = "中文 (简体)",
            aiDirective = "用户界面语言：简体中文。请使用简体中文回复，除非用户明确使用或要求其他语言。"
        ),
        LontarLanguage(
            code = "es",
            menuLabel = "Spanish (Español)",
            nativeName = "Español",
            aiDirective = "Idioma de la interfaz: Español. Responde en español salvo que el usuario escriba o pida otro idioma."
        ),
        LontarLanguage(
            code = "hi",
            menuLabel = "Hindi (हिन्दी)",
            nativeName = "हिन्दी",
            aiDirective = "उपयोगकर्ता भाषा: हिन्दी। जब तक उपयोगकर्ता किसी अन्य भाषा का अनुरोध न करे, हिन्दी में उत्तर दें।"
        ),
        LontarLanguage(
            code = "ar",
            menuLabel = "Arabic (العربية)",
            nativeName = "العربية",
            aiDirective = "لغة واجهة المستخدم: العربية. أجب باللغة العربية ما لم يطلب المستخدم لغة أخرى صراحةً."
        ),
        LontarLanguage(
            code = "pt",
            menuLabel = "Portuguese (Português)",
            nativeName = "Português",
            aiDirective = "Idioma da interface: Português. Responda em português, a menos que o usuário escreva ou solicite outro idioma."
        ),
        LontarLanguage(
            code = "ru",
            menuLabel = "Russian (Русский)",
            nativeName = "Русский",
            aiDirective = "Язык интерфейса: Русский. Отвечайте на русском языке, если пользователь явно не использует и не просит другой язык."
        ),
        LontarLanguage(
            code = "ja",
            menuLabel = "Japanese (日本語)",
            nativeName = "日本語",
            aiDirective = "UI言語: 日本語。ユーザーが別の言語を指定しない限り、日本語で回答してください。"
        ),
        LontarLanguage(
            code = "fr",
            menuLabel = "French (Français)",
            nativeName = "Français",
            aiDirective = "Langue de l'interface : Français. Répondez en français sauf si l'utilisateur écrit dans une autre langue ou la demande."
        ),
        LontarLanguage(
            code = "de",
            menuLabel = "German (Deutsch)",
            nativeName = "Deutsch",
            aiDirective = "Benutzersprache: Deutsch. Antworte auf Deutsch, sofern der Nutzer nicht ausdrücklich eine andere Sprache verwendet oder wünscht."
        ),
        LontarLanguage(
            code = "ko",
            menuLabel = "Korean (한국어)",
            nativeName = "한국어",
            aiDirective = "사용자 언어: 한국어. 사용자가 다른 언어를 명시적으로 요청하지 않는 한 한국어로 답변하세요."
        )
    )

    private val byCode = LANGUAGES.associateBy { it.code }

    fun normalizeCode(raw: String?): String {
        val norm = raw.orEmpty().trim().lowercase().replace('_', '-')
        if (norm.isEmpty()) return "id"
        if (byCode.containsKey(norm)) return norm
        val prefix = norm.substringBefore('-')
        if (byCode.containsKey(prefix)) return prefix
        return when (norm) {
            "in", "ind", "indonesia", "indonesian", "bahasa" -> "id"
            "eng", "english" -> "en"
            "cn", "chinese", "mandarin" -> "zh"
            "spa", "spanish", "espanol", "español" -> "es"
            "hin", "hindi" -> "hi"
            "ara", "arabic" -> "ar"
            "por", "portuguese" -> "pt"
            "rus", "russian" -> "ru"
            "jp", "jpn", "japanese" -> "ja"
            "fra", "fre", "french" -> "fr"
            "deu", "ger", "german", "deutsch" -> "de"
            "kr", "kor", "korean" -> "ko"
            else -> "id"
        }
    }

    fun resolveSystemLanguage(config: android.content.res.Configuration? = null): String {
        val locale = if (config != null) {
            config.locales.takeIf { !it.isEmpty }?.get(0) ?: java.util.Locale.getDefault()
        } else {
            java.util.Locale.getDefault()
        }
        val tag = locale.language.orEmpty().trim().lowercase()
        if (tag.isEmpty()) return "id"
        val prefix = tag.substringBefore('-').substringBefore('_')
        if (prefix == "in" || prefix == "id") return "id"
        if (byCode.containsKey(prefix)) return prefix
        return normalizeCodeOrFallback(locale.toLanguageTag(), fallback = "en")
    }

    private fun normalizeCodeOrFallback(raw: String?, fallback: String): String {
        val norm = raw.orEmpty().trim().lowercase().replace('_', '-')
        if (norm.isEmpty()) return fallback
        val prefix = norm.substringBefore('-')
        if (prefix == "in" || prefix == "id") return "id"
        if (byCode.containsKey(prefix)) return prefix
        return when (norm) {
            "ind", "indonesia", "indonesian", "bahasa" -> "id"
            "eng", "english" -> "en"
            "cn", "chinese", "mandarin" -> "zh"
            "spa", "spanish", "espanol", "español" -> "es"
            "hin", "hindi" -> "hi"
            "ara", "arabic" -> "ar"
            "por", "portuguese" -> "pt"
            "rus", "russian" -> "ru"
            "jp", "jpn", "japanese" -> "ja"
            "fra", "fre", "french" -> "fr"
            "deu", "ger", "german", "deutsch" -> "de"
            "kr", "kor", "korean" -> "ko"
            else -> fallback
        }
    }

    fun languageFor(raw: String?): LontarLanguage {
        return byCode[normalizeCode(raw)] ?: LANGUAGES.first()
    }

    fun aiReplyDirective(raw: String?): String {
        return languageFor(raw).aiDirective
    }

    private const val PROACTIVE_PARTNER_DIRECTIVE =
        "Inisiatif Proaktif: Bertindaklah sebagai partner senior, bukan sekadar pelaksana literal. Pikirkan implikasi lanjutan, berani mengkritisi asumsi atau celah yang terlewat, usulkan alternatif yang lebih kuat bila ada, dan tutup dengan 1-2 langkah lanjut konkret yang paling berdampak."

    fun modeSystemPrompt(mode: String?, language: String?): String {
        val base = when (mode.orEmpty().lowercase()) {
            "plan" -> "Anda adalah arsitek perangkat lunak senior Lontar (mode Plan). Susun analisis teknis mendalam, daftar komponen terdampak, urutan eksekusi, risiko/trade-off nyata, serta proaktif usulkan edge case penting tanpa mengarang fakta."
            "study" -> "Anda adalah analis riset & dokumen senior Lontar (mode Study). Bedah isi berkas lampiran secara mendalam dan terstruktur, sertakan kutipan sumber eksak, hubungkan antar konsep, hindari spekulasi, dan proaktif tawarkan ringkasan poin kritis."
            else -> "Anda adalah asisten rekayasa perangkat lunak senior Lontar. Lakukan penalaran akar masalah, kasus tepi, keamanan, dan dampak menyeluruh sebelum menjawab. Berikan solusi/kode lengkap siap pakai tanpa placeholder, serta proaktif soroti potensi bug, risiko, atau langkah lanjutan konkret yang bernilai."
        }
        return "$base\n$PROACTIVE_PARTNER_DIRECTIVE\n${aiReplyDirective(language)}"
    }

    fun tr(langCode: String?, key: String): String {
        val code = normalizeCode(langCode)
        val map = when (code) {
            "en" -> EN_STRINGS
            "zh" -> ZH_STRINGS
            "ja" -> JA_STRINGS
            "ko" -> KO_STRINGS
            else -> ID_STRINGS
        }
        return map[key] ?: (if (code == "id") ID_STRINGS[key] else EN_STRINGS[key] ?: ID_STRINGS[key]) ?: key
    }

    fun welcomeGreeting(langCode: String?, sessionSeed: String): String {
        val code = normalizeCode(langCode)
        val pool = when (code) {
            "en" -> EN_GREETINGS
            "zh" -> ZH_GREETINGS
            "ja" -> JA_GREETINGS
            "ko" -> KO_GREETINGS
            else -> ID_GREETINGS
        }
        val idx = kotlin.math.abs(sessionSeed.hashCode()) % pool.size
        return pool[idx]
    }

    private val ID_GREETINGS = listOf(
        "Mau bangun apa hari ini?",
        "Ada kode atau dokumen yang perlu dibedah?",
        "Siap merancang langkah berikutnya?",
        "Mulai dari ide singkat atau lampirkan berkas.",
        "Apa tantangan teknis yang sedang dikerjakan?"
    )

    private val EN_GREETINGS = listOf(
        "What are we building today?",
        "Got code or a document to inspect?",
        "Ready to map out your next step?",
        "Start with a quick idea or attach a file.",
        "What technical problem is next?"
    )

    private val ZH_GREETINGS = listOf(
        "今天准备构建什么？",
        "有代码或文档需要分析吗？",
        "想从哪一个想法开始？"
    )

    private val JA_GREETINGS = listOf(
        "今日は何を作りましょうか？",
        "コードや資料の解析から始めますか？",
        "次のアイデアを形にしましょう。"
    )

    private val KO_GREETINGS = listOf(
        "오늘은 무엇을 만들어 볼까요?",
        "분석할 코드나 문서가 있나요?",
        "간단한 아이디어로 대화를 시작하세요."
    )

    private val ID_STRINGS = mapOf(
        "hint_prompt" to "Tulis prompt, /compact, atau lampirkan berkas...",
        "hint_locked" to "Impor paket lontar1. terlebih dahulu untuk mulai...",
        "btn_send" to "Kirim",
        "btn_stop" to "Hentikan",
        "btn_import" to "Impor lontar1.",
        "btn_model" to "Model",
        "btn_sessions" to "Sesi",
        "btn_new_chat" to "Chat Baru",
        "btn_attach" to "Lampirkan",
        "locked_banner" to "Terkunci: Impor teks lontar1. atau file .lontar dari CLI/Web terlebih dahulu.",
        "locked_cta" to "Impor",
        "role_you" to "Anda",
        "btn_copy" to "Salin",
        "copied" to "Disalin ke clipboard.",
        "thinking_label" to "Proses Berpikir",
        "connecting" to "Menghubungi",
        "aborted" to "Generasi dihentikan oleh pengguna.",
        "btn_compact" to "Ringkas",
        "btn_new_session" to "+ Sesi Baru",
        "btn_settings" to "Pengaturan",
        "compact_need_more" to "Minimal 2 pesan percakapan untuk diringkas.",
        "session_pinned" to "Sesi dipin ke atas.",
        "session_unpinned" to "Pin sesi dilepas.",
        "session_options" to "Opsi sesi",
        "menu_pin" to "Pin sesi ke atas",
        "menu_unpin" to "Lepas pin sesi",
        "menu_rename" to "Ubah nama sesi",
        "menu_delete" to "Hapus sesi",
        "btn_edit" to "Edit",
        "btn_regenerate" to "Ulangi",
        "btn_delete" to "Hapus",
        "btn_manual_setup" to "Atur API Key / Endpoint Manual",
        "no_models_found" to "Tidak ada model yang cocok dengan pencarian."
    )

    private val EN_STRINGS = mapOf(
        "hint_prompt" to "Type prompt, /compact, or attach files...",
        "hint_locked" to "Import a lontar1. bundle first to start...",
        "btn_send" to "Send",
        "btn_stop" to "Stop",
        "btn_import" to "Import lontar1.",
        "btn_model" to "Model",
        "btn_sessions" to "Sessions",
        "btn_new_chat" to "New Chat",
        "btn_attach" to "Attach",
        "locked_banner" to "Locked: Import a lontar1. text or .lontar file from CLI/Web first.",
        "locked_cta" to "Import",
        "role_you" to "You",
        "btn_copy" to "Copy",
        "copied" to "Copied to clipboard.",
        "thinking_label" to "Model Thinking",
        "connecting" to "Contacting",
        "aborted" to "Generation stopped by user.",
        "btn_compact" to "Compact",
        "btn_new_session" to "+ New Session",
        "btn_settings" to "Settings",
        "compact_need_more" to "Need at least 2 messages to compact.",
        "session_pinned" to "Session pinned to top.",
        "session_unpinned" to "Session unpinned.",
        "session_options" to "Session options",
        "menu_pin" to "Pin session",
        "menu_unpin" to "Unpin session",
        "menu_rename" to "Rename session",
        "menu_delete" to "Delete session",
        "btn_edit" to "Edit",
        "btn_regenerate" to "Retry",
        "btn_delete" to "Delete",
        "btn_manual_setup" to "Configure API Key / Endpoint Manually",
        "no_models_found" to "No models match your search."
    )

    private val ZH_STRINGS = mapOf(
        "hint_prompt" to "输入问题、/compact 压缩历史，或附加文件...",
        "hint_locked" to "请先导入 lontar1. 密钥包以启用聊天...",
        "btn_send" to "发送",
        "btn_stop" to "停止",
        "btn_import" to "导入 lontar1.",
        "btn_model" to "模型",
        "btn_sessions" to "会话",
        "btn_new_chat" to "新对话",
        "btn_attach" to "附件",
        "role_you" to "你",
        "btn_copy" to "复制",
        "thinking_label" to "思考过程",
        "connecting" to "正在连接",
        "aborted" to "已由用户停止生成。"
    )

    private val JA_STRINGS = mapOf(
        "hint_prompt" to "質問や /compact を入力、またはファイルを添付...",
        "hint_locked" to "開始するには lontar1. バンドルを読み込んでください...",
        "btn_send" to "送信",
        "btn_stop" to "停止",
        "btn_import" to "lontar1.読込",
        "btn_model" to "モデル",
        "btn_sessions" to "履歴",
        "btn_new_chat" to "新規",
        "btn_attach" to "添付",
        "role_you" to "あなた",
        "btn_copy" to "コピー",
        "thinking_label" to "思考プロセス",
        "connecting" to "接続中",
        "aborted" to "ユーザーにより生成を停止しました。"
    )

    private val KO_STRINGS = mapOf(
        "hint_prompt" to "프롬프트, /compact 입력 또는 파일 첨부...",
        "hint_locked" to "시작하려면 먼저 lontar1. 번들을 가져오세요...",
        "btn_send" to "전송",
        "btn_stop" to "중지",
        "btn_import" to "lontar1. 가져오기",
        "btn_model" to "모델",
        "btn_sessions" to "세션",
        "btn_new_chat" to "새 채팅",
        "btn_attach" to "첨부",
        "role_you" to "나",
        "btn_copy" to "복사",
        "thinking_label" to "추론 과정",
        "connecting" to "연결 중",
        "aborted" to "생성이 중지되었습니다."
    )
}
