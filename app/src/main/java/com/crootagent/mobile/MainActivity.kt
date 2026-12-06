package com.crootagent.mobile

import android.Manifest
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.GravityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import com.crootagent.mobile.data.attachments.AndroidAttachmentReader
import com.crootagent.mobile.data.attachments.AttachmentExtractor
import com.crootagent.mobile.data.i18n.LontarI18n
import com.crootagent.mobile.data.model.ChatAttachment
import com.crootagent.mobile.data.model.ChatSession
import com.crootagent.mobile.data.model.StoredLontarConfig
import com.crootagent.mobile.databinding.ActivityMainBinding
import com.crootagent.mobile.ui.adapter.ChatAdapter
import com.crootagent.mobile.ui.adapter.LanguageAdapter
import com.crootagent.mobile.ui.adapter.ModelChoiceAdapter
import com.crootagent.mobile.ui.adapter.ModelChoiceUi
import com.crootagent.mobile.ui.adapter.SessionAdapter
import com.crootagent.mobile.ui.viewmodel.AgentViewModel
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.materialswitch.MaterialSwitch
import java.io.File
import kotlin.math.max

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val viewModel: AgentViewModel by viewModels {
        val app = application as LontarApp
        AgentViewModel.Factory(
            app.agentRepository,
            app.secureConfigStore,
            app.localSessionStore,
            asyncInit = true
        )
    }

    private lateinit var chatAdapter: ChatAdapter
    private lateinit var sessionAdapter: SessionAdapter
    private var activeImportEditBox: EditText? = null
    private var pendingCameraUri: Uri? = null
    private var pendingPermissionAction: (() -> Unit)? = null
    private var lastMessageCount: Int = 0
    private var currentThemedContext: Context? = null

    private val uiPrefs by lazy { getSharedPreferences(PREFS_UI, Context.MODE_PRIVATE) }

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted: Boolean ->
        val action = pendingPermissionAction
        pendingPermissionAction = null
        if (granted) {
            action?.invoke()
        } else {
            Toast.makeText(
                this,
                "Izin ditolak. Aktifkan izin di Pengaturan Aplikasi bila diperlukan.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private val openBundleDocument = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        try {
            val bytes = contentResolver.openInputStream(uri)?.use { stream ->
                AttachmentExtractor.readBoundedBytes(stream, 1_048_576, "paket.lontar")
            } ?: ByteArray(0)
            val text = bytes.toString(Charsets.UTF_8).trim()
            if (text.isEmpty()) {
                Toast.makeText(this, "Berkas kosong.", Toast.LENGTH_SHORT).show()
                return@registerForActivityResult
            }
            activeImportEditBox?.setText(text)
            Toast.makeText(this, "Berkas dimuat. Masukkan PIN lalu konfirmasi.", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Gagal membaca berkas: ${e.localizedMessage}", Toast.LENGTH_SHORT).show()
        }
    }

    private val openAttachmentDocument = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        handlePickedUris(uris)
    }

    private val pickGalleryMedia = registerForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(5)
    ) { uris: List<Uri> ->
        handlePickedUris(uris)
    }

    private val takeCameraPhoto = registerForActivityResult(
        ActivityResultContracts.TakePicture()
    ) { success: Boolean ->
        val uri = pendingCameraUri
        pendingCameraUri = null
        if (success && uri != null) {
            handlePickedUris(listOf(uri))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupWindowInsetsForIme()
        setupAdaptersAndRecyclerViews()
        applyThemeResources(this, resources.configuration)
        setupListeners()
        setupObservers()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Re-apply Light/Night tokens directly in place so device theme switch shows 0ms blank screen (#2)
        val themedCtx = createConfigurationContext(newConfig)
        applyThemeResources(themedCtx, newConfig)
    }

    private fun isNightConfig(config: Configuration): Boolean {
        return (config.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    }

    private fun applyThemeResources(themedCtx: Context, config: Configuration) {
        currentThemedContext = themedCtx
        val isNight = isNightConfig(config)
        val bgDark = ContextCompat.getColor(themedCtx, R.color.bg_dark)
        val bgCard = ContextCompat.getColor(themedCtx, R.color.bg_card)
        val primary = ContextCompat.getColor(themedCtx, R.color.primary)
        val onPrimaryInk = ContextCompat.getColor(themedCtx, R.color.on_primary_ink)
        val primaryContainer = ContextCompat.getColor(themedCtx, R.color.primary_container)
        val onPrimaryContainer = ContextCompat.getColor(themedCtx, R.color.on_primary_container)
        val textPrimary = ContextCompat.getColor(themedCtx, R.color.text_primary)
        val textSecondary = ContextCompat.getColor(themedCtx, R.color.text_secondary)

        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.navigationBarColor = bgDark
        WindowCompat.getInsetsController(window, window.decorView)?.apply {
            isAppearanceLightStatusBars = !isNight
            isAppearanceLightNavigationBars = !isNight
        }

        binding.rootContainer.setBackgroundColor(bgDark)
        binding.chatWorkspaceRoot.setBackgroundColor(bgDark)
        binding.topBar.background = ContextCompat.getDrawable(themedCtx, R.drawable.bg_topbar_translucent)
        binding.btnOpenSidebar.background = ContextCompat.getDrawable(themedCtx, R.drawable.bg_model_pill)
        binding.btnOpenSidebar.imageTintList = ColorStateList.valueOf(textPrimary)
        binding.btnTopModelSelector.background = ContextCompat.getDrawable(themedCtx, R.drawable.bg_model_pill)
        binding.tvTopActiveModel.setTextColor(textPrimary)

        binding.btnCompactChat.backgroundTintList = ColorStateList.valueOf(primaryContainer)
        binding.btnCompactChat.setTextColor(onPrimaryContainer)

        binding.tvWelcomeGreeting.setTextColor(textPrimary)
        binding.tvWelcomeSub.setTextColor(textSecondary)
        binding.ivWelcomeLogo.setImageDrawable(ContextCompat.getDrawable(themedCtx, R.drawable.ic_lontar_mark))
        binding.viewWelcomeGradient.background = ContextCompat.getDrawable(themedCtx, R.drawable.bg_welcome_gradient)

        binding.inputBar.background = ContextCompat.getDrawable(themedCtx, R.drawable.bg_composer_pill)
        binding.etPrompt.setTextColor(textPrimary)
        binding.etPrompt.setHintTextColor(textSecondary)
        binding.btnAttachFile.imageTintList = ColorStateList.valueOf(primary)

        val loading = viewModel.isLoading.value == true
        val accentRust = ContextCompat.getColor(themedCtx, R.color.accent_rust)
        binding.btnSend.backgroundTintList = ColorStateList.valueOf(if (loading) accentRust else primary)
        binding.btnSend.iconTint = ColorStateList.valueOf(onPrimaryInk)

        binding.sidebarDrawer.setBackgroundColor(bgCard)
        binding.btnNewSession.backgroundTintList = ColorStateList.valueOf(primary)
        binding.btnNewSession.setTextColor(onPrimaryInk)
        binding.btnSidebarImport.backgroundTintList = ColorStateList.valueOf(primaryContainer)
        binding.btnSidebarImport.setTextColor(onPrimaryContainer)
        binding.btnSidebarLanguage.setTextColor(textPrimary)
        binding.btnSidebarSettings.setTextColor(textPrimary)

        binding.setupOnboardingScroll.setBackgroundColor(bgDark)
        binding.tvSetupHeadline.setTextColor(textPrimary)
        binding.tvSetupSubtitle.setTextColor(textSecondary)
        binding.tvSetupPrivacyNote.setTextColor(textSecondary)
        binding.btnSetupLanguage.backgroundTintList = ColorStateList.valueOf(primaryContainer)
        binding.btnSetupLanguage.setTextColor(onPrimaryContainer)
        binding.btnSetupPickFile.backgroundTintList = ColorStateList.valueOf(primaryContainer)
        binding.btnSetupPickFile.setTextColor(onPrimaryContainer)
        binding.btnSetupActivate.backgroundTintList = ColorStateList.valueOf(primary)
        binding.btnSetupActivate.setTextColor(onPrimaryInk)
        binding.etSetupBundle.background = ContextCompat.getDrawable(themedCtx, R.drawable.bg_search_bar)
        binding.etSetupBundle.setTextColor(textPrimary)
        binding.etSetupBundle.setHintTextColor(textSecondary)
        binding.etSetupPin.background = ContextCompat.getDrawable(themedCtx, R.drawable.bg_search_bar)
        binding.etSetupPin.setTextColor(textPrimary)
        binding.etSetupPin.setHintTextColor(textSecondary)
        binding.cbSetupReplace.setTextColor(textSecondary)

        chatAdapter.applyPalette(themedCtx, isNight)
        sessionAdapter.applyPalette(themedCtx)
    }

    private fun setupWindowInsetsForIme() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { view, windowInsets ->
            val sysBars = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = windowInsets.getInsets(WindowInsetsCompat.Type.ime())
            val bottomInset = max(sysBars.bottom, ime.bottom)
            view.setPadding(sysBars.left, sysBars.top, sysBars.right, bottomInset)
            if (ime.bottom > 0) {
                binding.rvMessages.post { scrollToLatestMessage() }
            }
            WindowInsetsCompat.CONSUMED
        }
    }

    private fun setupAdaptersAndRecyclerViews() {
        chatAdapter = ChatAdapter { msg ->
            copyToClipboard("Lontar Message", msg.content)
            val lang = viewModel.language.value ?: "id"
            Toast.makeText(this, LontarI18n.tr(lang, "copied"), Toast.LENGTH_SHORT).show()
        }

        val layoutManager = LinearLayoutManager(this).apply {
            stackFromEnd = true
        }
        binding.rvMessages.layoutManager = layoutManager
        binding.rvMessages.adapter = chatAdapter
        binding.rvMessages.setItemViewCacheSize(20)
        (binding.rvMessages.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false

        var previousHeight = 0
        binding.rvMessages.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            val newH = bottom - top
            if (previousHeight > 0 && newH < previousHeight - 120 && chatAdapter.itemCount > 0) {
                binding.rvMessages.post { scrollToLatestMessage() }
            }
            previousHeight = newH
        }

        sessionAdapter = SessionAdapter(
            onSelect = { session ->
                viewModel.switchSession(session.id)
                binding.drawerLayout.closeDrawer(GravityCompat.START)
            },
            onRename = { session ->
                showRenameSessionDialog(session)
            },
            onDelete = { session ->
                viewModel.deleteSession(session.id)
            }
        )
        binding.rvSessions.layoutManager = LinearLayoutManager(this)
        binding.rvSessions.adapter = sessionAdapter
    }

    private fun scrollToLatestMessage() {
        val count = chatAdapter.itemCount
        if (count <= 0) return
        binding.rvMessages.scrollToPosition(count - 1)
    }

    private fun setupListeners() {
        binding.btnSetupLanguage.setOnClickListener { showLanguagePickerSheet() }
        binding.btnSetupPickFile.setOnClickListener {
            activeImportEditBox = binding.etSetupBundle
            launchFilePickerWithPermission {
                openBundleDocument.launch(arrayOf("*/*"))
            }
        }
        binding.btnSetupActivate.setOnClickListener {
            val bundle = binding.etSetupBundle.text?.toString().orEmpty()
            val pin = binding.etSetupPin.text?.toString().orEmpty()
            val replace = binding.cbSetupReplace.isChecked
            viewModel.importBundle(bundle, pin, replace)
                .onSuccess {
                    binding.etSetupPin.text?.clear()
                }
                .onFailure { err ->
                    Toast.makeText(this, err.message ?: "Gagal impor paket.", Toast.LENGTH_LONG).show()
                }
        }

        binding.btnOpenSidebar.setOnClickListener {
            binding.drawerLayout.openDrawer(GravityCompat.START)
        }
        binding.btnTopModelSelector.setOnClickListener { showModelSwitcherTopSheet() }
        binding.btnCompactChat.setOnClickListener { viewModel.compactCurrentSession() }

        binding.btnCloseSidebar.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
        }
        binding.btnNewSession.setOnClickListener {
            viewModel.createNewSession()
            binding.drawerLayout.closeDrawer(GravityCompat.START)
        }
        binding.btnSidebarImport.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            showImportBundleSheet()
        }
        binding.btnSidebarLanguage.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            showLanguagePickerSheet()
        }
        binding.btnSidebarSettings.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            showSettingsSheet()
        }

        binding.btnAttachFile.setOnClickListener {
            if (viewModel.isConfigured.value != true) {
                showImportBundleSheet()
            } else {
                showAttachSourceSheet()
            }
        }
        binding.btnSend.setOnClickListener {
            if (viewModel.isLoading.value == true) {
                viewModel.stopGeneration()
            } else {
                submitMessage()
            }
        }
        binding.btnStopBanner.setOnClickListener {
            viewModel.stopGeneration()
        }
    }

    private fun setupObservers() {
        viewModel.messages.observe(this) { messages ->
            val realOrNotice = messages.filterNot { it.model == "lontar-locked" }
            val isEmpty = realOrNotice.isEmpty()

            binding.welcomeEmptyState.visibility = if (isEmpty) View.VISIBLE else View.GONE
            binding.viewWelcomeGradient.visibility = if (isEmpty) View.VISIBLE else View.GONE
            binding.rvMessages.visibility = if (isEmpty) View.GONE else View.VISIBLE

            val grew = messages.size > lastMessageCount
            val atBottom = !binding.rvMessages.canScrollVertically(1)
            lastMessageCount = messages.size
            chatAdapter.submitList(messages) {
                if (messages.isNotEmpty() && (grew || atBottom)) {
                    scrollToLatestMessage()
                }
            }
        }

        viewModel.sessions.observe(this) { sessions ->
            sessionAdapter.submitList(sessions)
        }

        viewModel.activeSessionId.observe(this) { sid ->
            sessionAdapter.setActiveSessionId(sid)
            updateWelcomeGreeting()
        }

        viewModel.activeModel.observe(this) { updateTopbarModelPill() }
        viewModel.provider.observe(this) { updateTopbarModelPill() }

        viewModel.language.observe(this) { langCode ->
            val code = LontarI18n.normalizeCode(langCode)
            chatAdapter.setLanguageCode(code)
            binding.btnSetupLanguage.text = "Bahasa: ${code.uppercase()}"
            binding.btnSidebarLanguage.text = "Bahasa: ${code.uppercase()}"
            updateWelcomeGreeting()
            applyLocalizedChrome(code, viewModel.isConfigured.value == true, viewModel.isLoading.value == true)
        }

        viewModel.attachments.observe(this) { list ->
            renderAttachmentStrip(list)
        }

        viewModel.isConfigured.observe(this) { ready ->
            binding.setupOnboardingScroll.visibility = if (ready) View.GONE else View.VISIBLE
            binding.drawerLayout.visibility = if (ready) View.VISIBLE else View.GONE
            binding.etPrompt.isEnabled = ready
            binding.btnAttachFile.isEnabled = ready
            val lang = viewModel.language.value ?: "id"
            applyLocalizedChrome(lang, ready, viewModel.isLoading.value == true)
        }

        viewModel.isLoading.observe(this) { isLoading ->
            val ready = viewModel.isConfigured.value == true
            val lang = viewModel.language.value ?: "id"
            binding.statusBanner.visibility = if (isLoading) View.VISIBLE else View.GONE
            applyLocalizedChrome(lang, ready, isLoading)
        }

        viewModel.statusText.observe(this) { status ->
            binding.tvLiveStatus.text = status
        }
    }

    private fun updateWelcomeGreeting() {
        val lang = viewModel.language.value ?: "id"
        val sid = viewModel.activeSessionId.value.orEmpty()
        binding.tvWelcomeGreeting.text = LontarI18n.welcomeGreeting(lang, sid)
    }

    private fun applyLocalizedChrome(lang: String, ready: Boolean, loading: Boolean) {
        val ctx = currentThemedContext ?: this
        binding.etPrompt.hint = LontarI18n.tr(lang, if (ready) "hint_prompt" else "hint_locked")
        binding.btnSend.isEnabled = ready || loading
        binding.btnSend.setIconResource(if (loading) R.drawable.ic_stop_square else R.drawable.ic_arrow_up)
        val primary = ContextCompat.getColor(ctx, R.color.primary)
        val accentRust = ContextCompat.getColor(ctx, R.color.accent_rust)
        val onPrimaryInk = ContextCompat.getColor(ctx, R.color.on_primary_ink)
        binding.btnSend.backgroundTintList = ColorStateList.valueOf(if (loading) accentRust else primary)
        binding.btnSend.iconTint = ColorStateList.valueOf(onPrimaryInk)
        binding.btnSend.contentDescription = LontarI18n.tr(lang, if (loading) "btn_stop" else "btn_send")
    }

    private fun updateTopbarModelPill() {
        val model = viewModel.activeModel.value.orEmpty()
        val prov = viewModel.provider.value.orEmpty()
        binding.tvTopActiveModel.text = if (prov.isNotBlank()) "$model · $prov" else model
    }

    private fun handlePickedUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val parsed = mutableListOf<ChatAttachment>()
        for (uri in uris) {
            try {
                parsed.addAll(AndroidAttachmentReader.readUriAsAttachments(contentResolver, uri))
            } catch (e: Exception) {
                Toast.makeText(this, e.message ?: "Gagal membaca lampiran.", Toast.LENGTH_LONG).show()
            }
        }
        if (parsed.isNotEmpty()) {
            viewModel.addAttachments(parsed)
        }
    }

    private fun renderAttachmentStrip(items: List<ChatAttachment>) {
        val ctx = currentThemedContext ?: this
        binding.attachmentChipContainer.removeAllViews()
        binding.attachmentScroll.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
        items.forEach { att ->
            val chip = TextView(this).apply {
                background = ContextCompat.getDrawable(ctx, R.drawable.bg_model_pill)
                setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
                textSize = 11f
                setPadding(24, 12, 24, 12)
                val info = if (att.kind == "image") "IMG" else "~${att.estimatedTokens()} tok"
                text = "[${att.kind.uppercase()}] ${att.name} ($info)  ×"
                setOnClickListener { viewModel.removeAttachment(att.id) }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = 12 }
            binding.attachmentChipContainer.addView(chip, lp)
        }
    }

    private fun submitMessage() {
        val prompt = binding.etPrompt.text?.toString().orEmpty()
        val hasAtt = viewModel.attachments.value.orEmpty().isNotEmpty()
        if (prompt.isBlank() && !hasAtt) return

        if (viewModel.shouldConfirmAttachments(prompt)) {
            val (chars, tokens) = viewModel.estimateAttachmentStats(prompt)
            AlertDialog.Builder(this)
                .setTitle("Konfirmasi Pemakaian Token Lampiran")
                .setMessage(
                    "Lampiran + prompt berjumlah $chars karakter (~$tokens token). Pengiriman konteks besar memakan kuota API lebih cepat. Lanjutkan?"
                )
                .setPositiveButton("Tetap Kirim") { _, _ ->
                    viewModel.sendMessage(prompt)
                    binding.etPrompt.text?.clear()
                }
                .setNegativeButton("Batal", null)
                .show()
            return
        }

        viewModel.sendMessage(prompt)
        binding.etPrompt.text?.clear()
    }

    private fun showRenameSessionDialog(session: ChatSession) {
        val ctx = currentThemedContext ?: this
        val input = EditText(this).apply {
            setText(session.title)
            setSelection(session.title.length)
            background = ContextCompat.getDrawable(ctx, R.drawable.bg_search_bar)
            setPadding(36, 28, 36, 28)
            setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
        }
        val wrap = LinearLayout(this).apply {
            setPadding(48, 24, 48, 8)
            addView(input, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ))
        }
        AlertDialog.Builder(this)
            .setTitle("Ubah Nama Sesi")
            .setView(wrap)
            .setPositiveButton("Simpan") { _, _ ->
                viewModel.renameSession(session.id, input.text?.toString().orEmpty())
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun runWithRuntimePermission(
        permission: String,
        rationaleTitle: String,
        rationaleMessage: String,
        onGranted: () -> Unit
    ) {
        if (ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED) {
            onGranted()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(rationaleTitle)
            .setMessage(rationaleMessage)
            .setPositiveButton("Izinkan") { _, _ ->
                pendingPermissionAction = onGranted
                requestPermissionLauncher.launch(permission)
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun launchFilePickerWithPermission(onProceed: () -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            runWithRuntimePermission(
                Manifest.permission.READ_EXTERNAL_STORAGE,
                "Izin Akses File",
                "Diperlukan izin membaca penyimpanan agar Anda dapat memilih dokumen (.docx, PDF, kode) dari perangkat.",
                onProceed
            )
            return
        }
        if (uiPrefs.getBoolean(KEY_FILE_PERM_ACK, false)) {
            onProceed()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Izin Akses File Dokumen")
            .setMessage("Lontar hanya mengakses dokumen yang Anda pilih sendiri melalui pemilih berkas Android.")
            .setPositiveButton("Izinkan Pilih File") { _, _ ->
                uiPrefs.edit().putBoolean(KEY_FILE_PERM_ACK, true).apply()
                onProceed()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun showAttachSourceSheet() {
        val themedCtx = currentThemedContext ?: this
        val sheet = BottomSheetDialog(themedCtx)
        val view = LayoutInflater.from(themedCtx).inflate(R.layout.sheet_attach_source, null)
        sheet.setContentView(view)

        view.findViewById<View>(R.id.optionCamera).setOnClickListener {
            sheet.dismiss()
            runWithRuntimePermission(
                Manifest.permission.CAMERA,
                "Izin Akses Kamera",
                "Kamera hanya diaktifkan saat Anda mengambil gambar untuk dianalisis oleh AI."
            ) {
                launchCameraCapture()
            }
        }
        view.findViewById<View>(R.id.optionGallery).setOnClickListener {
            sheet.dismiss()
            val galleryPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Manifest.permission.READ_MEDIA_IMAGES
            } else {
                Manifest.permission.READ_EXTERNAL_STORAGE
            }
            runWithRuntimePermission(
                galleryPerm,
                "Izin Akses Galeri Foto",
                "Diperlukan izin membaca media agar Lontar dapat membuka foto yang Anda pilih dari galeri."
            ) {
                pickGalleryMedia.launch(
                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                )
            }
        }
        view.findViewById<View>(R.id.optionFile).setOnClickListener {
            sheet.dismiss()
            launchFilePickerWithPermission {
                openAttachmentDocument.launch(arrayOf("*/*"))
            }
        }

        sheet.show()
    }

    private fun launchCameraCapture() {
        try {
            val dir = File(cacheDir, "camera").apply { mkdirs() }
            val file = File(dir, "lontar_cam_${System.currentTimeMillis()}.jpg")
            val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
            pendingCameraUri = uri
            takeCameraPhoto.launch(uri)
        } catch (e: Exception) {
            Toast.makeText(this, "Gagal membuka kamera: ${e.localizedMessage}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showSettingsSheet() {
        val themedCtx = currentThemedContext ?: this
        val sheet = BottomSheetDialog(themedCtx)
        sheet.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        val view = LayoutInflater.from(themedCtx).inflate(R.layout.sheet_settings, null)
        sheet.setContentView(view)

        val tvSummary = view.findViewById<TextView>(R.id.tvConfigSummary)
        val tvModelSub = view.findViewById<TextView>(R.id.tvSettingsActiveModelSub)
        val tvLangSub = view.findViewById<TextView>(R.id.tvSettingsLangSub)
        val swFailover = view.findViewById<MaterialSwitch>(R.id.swAutoFailover)

        val cfg = viewModel.storedConfig.value
        val langMeta = LontarI18n.languageFor(viewModel.language.value)
        tvLangSub.text = "${langMeta.nativeName} · ${langMeta.menuLabel}"

        if (cfg != null && cfg.hasAnyConfiguredProvider()) {
            val activeCount = cfg.providers.count { !it.value.apiKey.isNullOrBlank() } + cfg.customProviders.size
            tvSummary.text = "Provider aktif: ${cfg.defaultProvider} (${cfg.activeModelId()}) · $activeCount provider terimpor"
            tvModelSub.text = "${cfg.activeModelId()} · ${cfg.defaultProvider}"
        } else {
            tvSummary.text = "Belum ada kredensial terimpor."
            tvModelSub.text = "Ketuk untuk impor atau pilih model"
        }

        swFailover.isChecked = cfg?.autoFailover ?: true
        swFailover.setOnCheckedChangeListener { _, checked -> viewModel.setAutoFailover(checked) }

        view.findViewById<View>(R.id.rowSettingsImport).setOnClickListener {
            sheet.dismiss()
            showImportBundleSheet()
        }
        view.findViewById<View>(R.id.rowSettingsModels).setOnClickListener {
            sheet.dismiss()
            showModelSwitcherTopSheet()
        }
        view.findViewById<View>(R.id.rowSettingsLanguage).setOnClickListener {
            sheet.dismiss()
            showLanguagePickerSheet()
        }
        view.findViewById<View>(R.id.rowSettingsExportMd).setOnClickListener {
            copyToClipboard("Lontar Session Markdown", viewModel.exportCurrentSessionMarkdown())
            Toast.makeText(this, "Sesi disalin dalam format Markdown.", Toast.LENGTH_SHORT).show()
            sheet.dismiss()
        }
        view.findViewById<View>(R.id.rowSettingsLegal).setOnClickListener {
            sheet.dismiss()
            showPrivacyAndLegalDialog()
        }
        view.findViewById<View>(R.id.rowSettingsResetChat).setOnClickListener {
            viewModel.clearMessages()
            sheet.dismiss()
        }
        view.findViewById<View>(R.id.rowSettingsWipeKeys).setOnClickListener {
            sheet.dismiss()
            confirmWipeCredentials()
        }
        view.findViewById<View>(R.id.rowSettingsWipeAll).setOnClickListener {
            sheet.dismiss()
            confirmWipeAllLocalData()
        }

        sheet.show()
    }

    private fun showLanguagePickerSheet() {
        val themedCtx = currentThemedContext ?: this
        val sheet = BottomSheetDialog(themedCtx)
        val view = LayoutInflater.from(themedCtx).inflate(R.layout.sheet_language_picker, null)
        sheet.setContentView(view)

        val currentCode = LontarI18n.normalizeCode(viewModel.language.value)
        val rv = view.findViewById<RecyclerView>(R.id.rvLanguages)
        rv.layoutManager = LinearLayoutManager(themedCtx)
        rv.adapter = LanguageAdapter(LontarI18n.LANGUAGES, currentCode) { chosen ->
            viewModel.selectLanguage(chosen.code)
            Toast.makeText(this, "Bahasa: ${chosen.nativeName}", Toast.LENGTH_SHORT).show()
            sheet.dismiss()
        }

        sheet.show()
    }

    private fun showImportBundleSheet() {
        val themedCtx = currentThemedContext ?: this
        val sheet = BottomSheetDialog(themedCtx)
        sheet.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        val view = LayoutInflater.from(themedCtx).inflate(R.layout.dialog_import_bundle, null)
        sheet.setContentView(view)

        val tvStatus = view.findViewById<TextView>(R.id.tvSyncStatus)
        val btnPick = view.findViewById<MaterialButton>(R.id.btnPickLontarFile)
        val etBundle = view.findViewById<EditText>(R.id.etBundleText)
        val etPin = view.findViewById<EditText>(R.id.etSyncPin)
        val cbReplace = view.findViewById<CheckBox>(R.id.cbReplaceExisting)
        val btnConfirm = view.findViewById<MaterialButton>(R.id.btnConfirmImport)

        activeImportEditBox = etBundle
        val currentCfg = viewModel.storedConfig.value
        if (currentCfg != null && currentCfg.hasAnyConfiguredProvider()) {
            val activeCount = currentCfg.providers.count { !it.value.apiKey.isNullOrBlank() } +
                currentCfg.customProviders.size
            tvStatus.text = "Aktif: ${currentCfg.defaultProvider} (${currentCfg.activeModelId()}) · Total $activeCount provider terimpor."
        }

        btnPick.setOnClickListener {
            launchFilePickerWithPermission {
                openBundleDocument.launch(arrayOf("*/*"))
            }
        }
        btnConfirm.setOnClickListener {
            val bundle = etBundle.text?.toString().orEmpty()
            val pin = etPin.text?.toString().orEmpty()
            val replace = cbReplace.isChecked
            viewModel.importBundle(bundle, pin, replace)
                .onSuccess {
                    Toast.makeText(this, "Paket kunci aktif.", Toast.LENGTH_SHORT).show()
                    sheet.dismiss()
                }
                .onFailure { err ->
                    Toast.makeText(this, err.message ?: "Gagal impor paket.", Toast.LENGTH_LONG).show()
                }
        }
        sheet.setOnDismissListener { activeImportEditBox = null }
        sheet.show()
    }

    private fun showModelSwitcherTopSheet() {
        val cfg = viewModel.storedConfig.value
        if (cfg == null || !cfg.hasAnyConfiguredProvider()) {
            showImportBundleSheet()
            return
        }

        val allChoices = buildModelChoices(cfg)
        if (allChoices.isEmpty()) {
            showImportBundleSheet()
            return
        }

        val themedCtx = currentThemedContext ?: this
        val dialog = Dialog(themedCtx, R.style.ThemeOverlay_Lontar_TopSheet)
        val view = LayoutInflater.from(themedCtx).inflate(R.layout.sheet_model_picker, null)
        dialog.setContentView(view)
        dialog.setCanceledOnTouchOutside(true)

        dialog.window?.apply {
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.TOP or Gravity.FILL_HORIZONTAL)
            @Suppress("DEPRECATION")
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }

        val btnRefresh = view.findViewById<MaterialButton>(R.id.btnSheetLoadModels)
        val etSearch = view.findViewById<EditText>(R.id.etSearchModel)
        val chipGroup = view.findViewById<ChipGroup>(R.id.chipGroupProviders)
        val rv = view.findViewById<RecyclerView>(R.id.rvModelChoices)

        var selectedFilter = "Semua"
        var currentQuery = ""
        val adapter = ModelChoiceAdapter { choice ->
            viewModel.selectProviderModel(choice.providerId, choice.modelId)
            Toast.makeText(this, "Aktif: ${choice.modelId} (${choice.providerId})", Toast.LENGTH_SHORT).show()
            dialog.dismiss()
        }
        rv.layoutManager = LinearLayoutManager(themedCtx)
        rv.adapter = adapter

        fun applyFilter() {
            val q = currentQuery.trim().lowercase()
            val filtered = allChoices.filter { item ->
                val matchesChip = when (selectedFilter) {
                    "Semua" -> true
                    "Recent" -> item.group == "Recent"
                    else -> item.providerId.equals(selectedFilter, ignoreCase = true)
                }
                val matchesQuery = q.isEmpty() ||
                    item.modelId.lowercase().contains(q) ||
                    item.providerId.lowercase().contains(q)
                matchesChip && matchesQuery
            }
            adapter.submitChoices(filtered)
        }

        val filterLabels = listOf("Semua", "Recent") + allChoices.map { it.providerId }.distinct()
        filterLabels.forEachIndexed { idx, label ->
            val chip = Chip(themedCtx).apply {
                text = label
                isCheckable = true
                isChecked = idx == 0
                setOnClickListener {
                    selectedFilter = label
                    applyFilter()
                }
            }
            chipGroup.addView(chip)
        }

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                currentQuery = s?.toString().orEmpty()
                applyFilter()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        btnRefresh.setOnClickListener {
            btnRefresh.isEnabled = false
            btnRefresh.text = "Memuat..."
            viewModel.refreshModels(cfg.defaultProvider) { res ->
                btnRefresh.isEnabled = true
                btnRefresh.text = "Muat /models"
                res.onSuccess { list ->
                    Toast.makeText(this, "${list.size} model dimuat dari ${cfg.defaultProvider}.", Toast.LENGTH_SHORT).show()
                    dialog.dismiss()
                    showModelSwitcherTopSheet()
                }.onFailure { err ->
                    Toast.makeText(this, "Gagal muat /models: ${err.message}", Toast.LENGTH_LONG).show()
                }
            }
        }

        applyFilter()
        dialog.show()
    }

    private fun buildModelChoices(cfg: StoredLontarConfig): List<ModelChoiceUi> {
        val activeProv = cfg.defaultProvider
        val activeModel = cfg.activeModelId()
        val list = mutableListOf<ModelChoiceUi>()
        val seen = mutableSetOf<String>()

        fun addEntry(group: String, prov: String, model: String) {
            val key = "$prov::${model.lowercase()}"
            if (seen.add(key)) {
                val isCur = prov.equals(activeProv, true) && model.equals(activeModel, true)
                list.add(ModelChoiceUi(group, prov, model, isCur))
            }
        }

        cfg.recentModels.forEach { recent ->
            if (cfg.resolveCredentials(recent.providerId) != null) {
                addEntry("Recent", recent.providerId, recent.modelId)
            }
        }

        cfg.providers.forEach { (id, entry) ->
            if (cfg.resolveCredentials(id) != null) {
                val m = entry.model?.takeIf { it.isNotBlank() }
                    ?: StoredLontarConfig.DEFAULT_MODELS[id]
                    ?: "default-model"
                addEntry("Provider", id, m)
            }
        }

        cfg.syncedModels.forEach { (id, models) ->
            if (cfg.resolveCredentials(id) != null) {
                models.forEach { m -> addEntry("Synced", id, m) }
            }
        }

        cfg.customProviders.forEach { (id, cp) ->
            addEntry("Custom", id, cp.model)
        }

        return list
    }

    private fun confirmWipeCredentials() {
        AlertDialog.Builder(this)
            .setTitle("Hapus Kredensial Lokal?")
            .setMessage("Semua API key dan endpoint terimpor akan dihapus dari perangkat ini sampai Anda mengimpor ulang paket lontar1.")
            .setPositiveButton("Hapus") { _, _ ->
                viewModel.clearCredentials()
                Toast.makeText(this, "Kredensial dihapus.", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun confirmWipeAllLocalData() {
        AlertDialog.Builder(this)
            .setTitle("Hapus Semua Data Lokal?")
            .setMessage("Semua API key terenkripsi dan seluruh riwayat sesi percakapan akan dihapus permanen dari perangkat ini.")
            .setPositiveButton("Hapus Total") { _, _ ->
                viewModel.clearAllLocalData()
                Toast.makeText(this, "Seluruh kunci dan sesi dihapus.", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun showPrivacyAndLegalDialog() {
        AlertDialog.Builder(this)
            .setTitle("Privasi, Ketentuan & Pengembang")
            .setMessage(
                "Privasi:\n" +
                    "- Lontar Mobile tidak memiliki server akun, analitik, atau iklan.\n" +
                    "- Kunci API hanya diimpor lewat lontar1. dan disimpan di EncryptedSharedPreferences.\n" +
                    "- Prompt dan lampiran dikirim langsung dari perangkat via HTTPS/OkHttp ke provider pilihan Anda.\n\n" +
                    "Ketentuan & Pengembang:\n" +
                    "- Lisensi open-source GNU GPL-3.0, gratis tanpa biaya tersembunyi.\n" +
                    "- Penggunaan kuota API tunduk pada syarat usia & biaya provider masing-masing.\n" +
                    "- Proyek 2 D4TI ULBI Bandung 2026 (Ahmad Zakky Nurfauzan, NIM 714250028 & Izat Ibrahimovic Irawan, NIM 714250024)."
            )
            .setPositiveButton("Tutup", null)
            .show()
    }

    private fun copyToClipboard(label: String, text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    companion object {
        private const val PREFS_UI = "lontar_ui_prefs"
        private const val KEY_FILE_PERM_ACK = "file_perm_acknowledged"
    }
}
