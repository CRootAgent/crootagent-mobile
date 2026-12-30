package com.crootagent.mobile

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.AudioAttributes
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.GravityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.crootagent.mobile.data.attachments.AndroidAttachmentReader
import com.crootagent.mobile.data.attachments.AttachmentExtractor
import com.crootagent.mobile.data.i18n.LontarI18n
import com.crootagent.mobile.data.model.ChatAttachment
import com.crootagent.mobile.data.model.ChatMessage
import com.crootagent.mobile.data.model.ChatSession
import com.crootagent.mobile.data.model.StoredLontarConfig
import com.crootagent.mobile.data.storage.SessionBackupCodec
import com.crootagent.mobile.databinding.ActivityMainBinding
import com.crootagent.mobile.ui.adapter.ChatAdapter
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
import com.google.gson.JsonParser
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit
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
    private var lastConfiguredState: Boolean? = null
    private var lastWelcomeEmptyState: Boolean? = null
    private var pendingCameraFile: File? = null
    private var isRestoringDraft: Boolean = false
    private val calmInterpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)
    private var hideNoticeRunnable: Runnable? = null
    private var sessionSearchQuery: String = ""
    private var allSessionsCache: List<ChatSession> = emptyList()
    private var tts: TextToSpeech? = null
    private var ttsReady: Boolean = false
    private var pendingTtsMessage: ChatMessage? = null
    private var speakingMessageId: String? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var biometricUnlocked: Boolean = false
    private var biometricPromptShowing: Boolean = false
    private var launchingExternalIntent: Boolean = false
    private var pendingCredentialOnSuccess: (() -> Unit)? = null
    private var pendingCredentialOnCancel: (() -> Unit)? = null

    private val uiPrefs by lazy { getSharedPreferences(PREFS_UI, Context.MODE_PRIVATE) }

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted: Boolean ->
        val action = pendingPermissionAction
        pendingPermissionAction = null
        if (granted) {
            action?.invoke()
        } else {
            showFloatingNotice(
                "Izin ditolak. Aktifkan izin di Pengaturan Aplikasi bila diperlukan.",
                isError = true
            )
        }
    }

    private val requestMultiPermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val action = pendingPermissionAction
        pendingPermissionAction = null
        if (results.values.any { it }) {
            action?.invoke()
        } else {
            showFloatingNotice(
                "Izin ditolak. Aktifkan izin di Pengaturan Aplikasi bila diperlukan.",
                isError = true
            )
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
                showFloatingNotice("Berkas kosong.", isError = true)
                return@registerForActivityResult
            }
            activeImportEditBox?.setText(text)
            showFloatingNotice("Berkas dimuat. Masukkan PIN lalu konfirmasi.")
        } catch (e: Exception) {
            showFloatingNotice("Gagal membaca berkas: ${e.localizedMessage}", isError = true)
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
        val fileToClean = pendingCameraFile
        pendingCameraUri = null
        pendingCameraFile = null
        if (success && uri != null) {
            handlePickedUris(listOf(uri), cleanupFile = fileToClean)
        } else {
            runCatching { fileToClean?.delete() }
        }
    }

    private val qrScannerLauncher = registerForActivityResult(ScanContract()) { result ->
        val scanned = result.contents?.trim().orEmpty()
        if (scanned.isEmpty()) return@registerForActivityResult
        activeImportEditBox?.setText(scanned)
        if (scanned.startsWith("lontar1.") || scanned.startsWith("lontar1z.")) {
            showFloatingNotice("QR Lontar dipindai. Masukkan PIN lalu konfirmasi.")
        } else {
            showFloatingNotice("QR dipindai, tetapi bukan paket lontar1. / lontar1z.", isError = true)
        }
    }

    private val deviceCredentialLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        biometricPromptShowing = false
        val onOk = pendingCredentialOnSuccess
        val onCancel = pendingCredentialOnCancel
        pendingCredentialOnSuccess = null
        pendingCredentialOnCancel = null
        if (result.resultCode == Activity.RESULT_OK) {
            onOk?.invoke()
        } else {
            onCancel?.invoke()
        }
    }

    private val voiceInputLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode != Activity.RESULT_OK) return@registerForActivityResult
        val matches = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
        val spoken = matches?.firstOrNull()?.trim().orEmpty()
        if (spoken.isEmpty()) return@registerForActivityResult
        val existing = binding.etPrompt.text?.toString()?.trim().orEmpty()
        val merged = if (existing.isEmpty()) spoken else "$existing $spoken"
        binding.etPrompt.setText(merged)
        binding.etPrompt.setSelection(merged.length)
        binding.etPrompt.requestFocus()
    }

    private val openBackupJsonDocument = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            val readResult = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = contentResolver.openInputStream(uri)?.use { stream ->
                        AttachmentExtractor.readBoundedBytes(stream, 10 * 1024 * 1024, "cadangan-sesi.json")
                    } ?: ByteArray(0)
                    bytes.toString(Charsets.UTF_8)
                }
            }
            readResult.onSuccess { raw ->
                viewModel.restoreSessionsBackupJson(raw).onSuccess { count ->
                    showFloatingNotice("$count sesi berhasil dipulihkan dari cadangan.")
                }.onFailure { err ->
                    showFloatingNotice(err.message ?: "Gagal memulihkan cadangan sesi.", isError = true)
                }
            }.onFailure { err ->
                showFloatingNotice("Gagal membaca berkas: ${err.localizedMessage}", isError = true)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (binding.drawerLayout.isDrawerOpen(GravityCompat.START)) {
                    binding.drawerLayout.closeDrawer(GravityCompat.START)
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            }
        })

        viewModel.syncSystemLanguage(LontarI18n.resolveSystemLanguage(resources.configuration))
        setupWindowInsetsForIme()
        setupAdaptersAndRecyclerViews()
        applyThemeResources(this, resources.configuration)
        setupListeners()
        setupObservers()
        setupNetworkMonitor()
        checkBiometricGateOnLaunch()
        handleIncomingShareIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        launchingExternalIntent = false
        if (uiPrefs.getBoolean(KEY_BIOMETRIC_LOCK, false) && !biometricUnlocked) {
            binding.biometricLockOverlay.visibility = View.VISIBLE
            binding.biometricLockOverlay.postDelayed({
                if (!isFinishing && hasWindowFocus() && !biometricUnlocked && !biometricPromptShowing) {
                    promptBiometricUnlock()
                }
            }, 180L)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && uiPrefs.getBoolean(KEY_BIOMETRIC_LOCK, false) && !biometricUnlocked && !biometricPromptShowing) {
            binding.biometricLockOverlay.visibility = View.VISIBLE
            promptBiometricUnlock()
        }
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations && !launchingExternalIntent && uiPrefs.getBoolean(KEY_BIOMETRIC_LOCK, false)) {
            biometricUnlocked = false
            binding.biometricLockOverlay.visibility = View.VISIBLE
        }
    }

    override fun onDestroy() {
        networkCallback?.let { cb ->
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            runCatching { cm?.unregisterNetworkCallback(cb) }
        }
        networkCallback = null
        runCatching {
            tts?.stop()
            tts?.shutdown()
        }
        tts = null
        ttsReady = false
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingShareIntent(intent)
    }

    @Suppress("DEPRECATION")
    private fun handleIncomingShareIntent(shareIntent: Intent?) {
        val intent = shareIntent ?: return
        val action = intent.action ?: return
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return

        val sharedSubject = intent.getStringExtra(Intent.EXTRA_SUBJECT)?.trim().orEmpty()
        val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
        val combinedText = listOf(sharedSubject, sharedText).filter { it.isNotEmpty() }.joinToString("\n")
        if (combinedText.isNotEmpty()) {
            val existing = binding.etPrompt.text?.toString()?.trim().orEmpty()
            val merged = if (existing.isEmpty()) combinedText else "$existing\n$combinedText"
            binding.etPrompt.setText(merged)
            binding.etPrompt.setSelection(merged.length)
            showFloatingNotice("Teks kiriman dimuat ke kotak prompt.")
        }

        val uris = mutableListOf<Uri>()
        if (action == Intent.ACTION_SEND) {
            val singleUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                intent.getParcelableExtra(Intent.EXTRA_STREAM)
            }
            if (singleUri != null) uris.add(singleUri)
        } else {
            val multiUris = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
            }
            if (!multiUris.isNullOrEmpty()) uris.addAll(multiUris)
        }
        if (uris.isNotEmpty()) {
            handlePickedUris(uris)
        }
        intent.action = Intent.ACTION_MAIN
    }

    private fun shareCurrentSessionMarkdown() {
        val md = viewModel.exportCurrentSessionMarkdown()
        try {
            val exportDir = File(cacheDir, "exports").apply { mkdirs() }
            val activeId = viewModel.activeSessionId.value
            val activeName = viewModel.sessions.value?.firstOrNull { it.id == activeId }?.title
            val sessionTitle = (activeName ?: "sesi")
                .lowercase()
                .replace(Regex("[^a-z0-9]+"), "-")
                .trim('-')
                .ifBlank { "sesi" }
                .take(32)
            val mdFile = File(exportDir, "lontar-$sessionTitle.md")
            mdFile.writeText(md, Charsets.UTF_8)
            val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", mdFile)
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/markdown"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "Lontar Session: $sessionTitle")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            launchingExternalIntent = true
            startActivity(Intent.createChooser(shareIntent, "Bagikan sesi Markdown (.md)"))
        } catch (_: Exception) {
            copyToClipboard("Lontar Session Markdown", md)
            showFloatingNotice("Sesi disalin dalam format Markdown.")
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val themedCtx = createConfigurationContext(newConfig)
        viewModel.syncSystemLanguage(LontarI18n.resolveSystemLanguage(newConfig))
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
        WindowCompat.getInsetsController(window, window.decorView).apply {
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

        binding.statusBanner.setBackgroundColor(primaryContainer)
        binding.tvLiveStatus.setTextColor(onPrimaryContainer)
        binding.btnStopBanner.setTextColor(ContextCompat.getColor(themedCtx, R.color.accent_rust))

        binding.inputBar.background = ContextCompat.getDrawable(themedCtx, R.drawable.bg_composer_pill)
        binding.etPrompt.setTextColor(textPrimary)
        binding.etPrompt.setHintTextColor(textSecondary)
        binding.btnAttachFile.imageTintList = ColorStateList.valueOf(primary)
        binding.btnVoiceInput.imageTintList = ColorStateList.valueOf(textSecondary)

        val loading = viewModel.isLoading.value == true
        val accentRust = ContextCompat.getColor(themedCtx, R.color.accent_rust)
        binding.btnSend.backgroundTintList = ColorStateList.valueOf(if (loading) accentRust else primary)
        binding.btnSend.iconTint = ColorStateList.valueOf(onPrimaryInk)

        binding.sidebarDrawer.setBackgroundColor(bgCard)
        binding.btnCloseSidebar.imageTintList = ColorStateList.valueOf(textPrimary)
        binding.btnNewSession.backgroundTintList = ColorStateList.valueOf(primary)
        binding.btnNewSession.setTextColor(onPrimaryInk)
        binding.etSearchSessions.background = ContextCompat.getDrawable(themedCtx, R.drawable.bg_search_bar)
        binding.etSearchSessions.setTextColor(textPrimary)
        binding.etSearchSessions.setHintTextColor(textSecondary)
        binding.btnSidebarImport.backgroundTintList = ColorStateList.valueOf(primaryContainer)
        binding.btnSidebarImport.setTextColor(onPrimaryContainer)
        binding.btnSidebarSettings.setTextColor(textPrimary)
        binding.tvComposerTelemetry.setTextColor(textSecondary)
        binding.fabScrollBottom.background = ContextCompat.getDrawable(themedCtx, R.drawable.bg_model_pill)
        binding.fabScrollBottom.imageTintList = ColorStateList.valueOf(primary)

        binding.setupOnboardingScroll.setBackgroundColor(bgDark)
        binding.tvSetupHeadline.setTextColor(textPrimary)
        binding.tvSetupSubtitle.setTextColor(textSecondary)
        binding.tvSetupPrivacyNote.setTextColor(textSecondary)
        binding.btnSetupPickFile.backgroundTintList = ColorStateList.valueOf(primaryContainer)
        binding.btnSetupPickFile.setTextColor(onPrimaryContainer)
        binding.btnSetupScanQr.setTextColor(primary)
        binding.btnSetupActivate.backgroundTintList = ColorStateList.valueOf(primary)
        binding.btnSetupActivate.setTextColor(onPrimaryInk)
        binding.biometricLockOverlay.setBackgroundColor(bgDark)
        binding.tvBiometricTitle.setTextColor(textPrimary)
        binding.tvBiometricSub.setTextColor(textSecondary)
        binding.btnUnlockBiometric.backgroundTintList = ColorStateList.valueOf(primary)
        binding.btnUnlockBiometric.setTextColor(onPrimaryInk)
        binding.etSetupBundle.background = ContextCompat.getDrawable(themedCtx, R.drawable.bg_search_bar)
        binding.etSetupBundle.setTextColor(textPrimary)
        binding.etSetupBundle.setHintTextColor(textSecondary)
        binding.etSetupPin.background = ContextCompat.getDrawable(themedCtx, R.drawable.bg_search_bar)
        binding.etSetupPin.setTextColor(textPrimary)
        binding.etSetupPin.setHintTextColor(textSecondary)
        binding.cbSetupReplace.setTextColor(textSecondary)
        binding.cbSetupReplace.buttonTintList = ColorStateList.valueOf(primary)

        binding.tvFloatingNotice.background = ContextCompat.getDrawable(themedCtx, R.drawable.bg_floating_pill)
        binding.tvFloatingNotice.setTextColor(textPrimary)

        chatAdapter.applyPalette(themedCtx, isNight)
        sessionAdapter.applyPalette(themedCtx)
        viewModel.attachments.value?.let { if (it.isNotEmpty()) renderAttachmentStrip(it) }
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
        chatAdapter = ChatAdapter(
            onCopyMessage = { msg ->
                binding.rvMessages.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                copyToClipboard("Lontar Message", msg.content)
                val lang = viewModel.language.value ?: "id"
                showFloatingNotice(LontarI18n.tr(lang, "copied"))
            },
            onCopyCodeBlock = { codeLang, codeBody ->
                binding.rvMessages.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                copyToClipboard("Lontar Code ($codeLang)", codeBody)
                showFloatingNotice("Blok kode ($codeLang) disalin.")
            },
            onEditMessage = { msg ->
                binding.rvMessages.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                val restored = viewModel.prepareEditUserMessage(msg.id)
                if (restored != null) {
                    isRestoringDraft = true
                    binding.etPrompt.setText(restored)
                    binding.etPrompt.setSelection(restored.length)
                    isRestoringDraft = false
                    binding.etPrompt.requestFocus()
                }
            },
            onRegenerateMessage = { msg ->
                binding.rvMessages.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                viewModel.regenerateAssistantMessage(msg.id)
            },
            onDeleteMessage = { msg ->
                binding.rvMessages.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                viewModel.deleteMessage(msg.id)
            },
            onSpeakMessage = { msg ->
                binding.rvMessages.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                toggleSpeakMessage(msg)
            }
        )

        val layoutManager = LinearLayoutManager(this).apply {
            stackFromEnd = true
        }
        binding.rvMessages.layoutManager = layoutManager
        binding.rvMessages.adapter = chatAdapter
        binding.rvMessages.setItemViewCacheSize(20)
        (binding.rvMessages.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        binding.rvMessages.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                val atBottom = !recyclerView.canScrollVertically(1)
                val hasItems = chatAdapter.itemCount > 0
                binding.fabScrollBottom.visibility = if (!atBottom && hasItems) View.VISIBLE else View.GONE
            }
        })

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
                binding.rvMessages.alpha = 0.45f
                binding.rvMessages.animate()
                    .alpha(1f)
                    .setDuration(260L)
                    .setInterpolator(calmInterpolator)
                    .start()
            },
            onTogglePin = { session ->
                viewModel.togglePinSession(session.id)
            },
            onRename = { session ->
                showRenameSessionSheet(session)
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

    @SuppressLint("ClickableViewAccessibility")
    private fun bindCalmPress(vararg views: View) {
        views.forEach { target ->
            target.setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        if (v.isEnabled) {
                            v.animate()
                                .scaleX(0.965f)
                                .scaleY(0.965f)
                                .setDuration(120L)
                                .setInterpolator(calmInterpolator)
                                .start()
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.animate()
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(220L)
                            .setInterpolator(calmInterpolator)
                            .start()
                    }
                }
                false
            }
        }
    }

    private fun dpToPx(dp: Float): Float = dp * resources.displayMetrics.density

    private fun hideKeyboard(target: View) {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        imm.hideSoftInputFromWindow(target.windowToken, 0)
    }

    private fun showFloatingNotice(message: String, isError: Boolean = false) {
        val ctx = currentThemedContext ?: this
        val view = binding.tvFloatingNotice
        hideNoticeRunnable?.let { view.removeCallbacks(it) }
        view.animate().cancel()

        view.background = ContextCompat.getDrawable(ctx, R.drawable.bg_floating_pill)
        view.setTextColor(
            ContextCompat.getColor(
                ctx,
                if (isError) R.color.danger else R.color.text_primary
            )
        )
        view.text = message
        if (isError && uiPrefs.getBoolean(KEY_NOTIFY_ON_COMPLETE, true)) {
            com.crootagent.mobile.ui.LontarNotifier.notifyError(this, binding.root, message)
        }

        if (view.visibility != View.VISIBLE) {
            view.alpha = 0f
            view.translationY = -dpToPx(14f)
            view.visibility = View.VISIBLE
        }
        view.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(280L)
            .setInterpolator(calmInterpolator)
            .start()

        val hideTask = Runnable {
            view.animate()
                .alpha(0f)
                .translationY(-dpToPx(10f))
                .setDuration(260L)
                .setInterpolator(calmInterpolator)
                .withEndAction {
                    view.visibility = View.GONE
                    view.translationY = 0f
                }
                .start()
        }
        hideNoticeRunnable = hideTask
        view.postDelayed(hideTask, 2600L)
    }

    private fun setupListeners() {
        bindCalmPress(
            binding.btnSetupPickFile,
            binding.btnSetupScanQr,
            binding.btnSetupActivate,
            binding.btnOpenSidebar,
            binding.btnTopModelSelector,
            binding.btnCompactChat,
            binding.btnAttachFile,
            binding.btnVoiceInput,
            binding.btnSend,
            binding.btnNewSession,
            binding.btnSidebarImport,
            binding.btnSidebarSettings
        )

        binding.btnSetupPickFile.setOnClickListener {
            activeImportEditBox = binding.etSetupBundle
            launchingExternalIntent = true
            openBundleDocument.launch(arrayOf("*/*"))
        }
        binding.btnSetupScanQr.setOnClickListener {
            activeImportEditBox = binding.etSetupBundle
            launchQrScanner()
        }
        binding.btnUnlockBiometric.setOnClickListener {
            promptBiometricUnlock()
        }
        binding.btnSetupActivate.setOnClickListener {
            val bundle = binding.etSetupBundle.text?.toString().orEmpty()
            val pin = binding.etSetupPin.text?.toString().orEmpty()
            val replace = binding.cbSetupReplace.isChecked
            binding.btnSetupActivate.isEnabled = false
            binding.btnSetupActivate.text = "Mendekripsi..."
            viewModel.importBundleAsync(bundle, pin, replace) { res ->
                binding.btnSetupActivate.isEnabled = true
                binding.btnSetupActivate.text = "Aktifkan & Buka Chat"
                res.onSuccess {
                    binding.etSetupPin.text?.clear()
                    hideKeyboard(binding.etSetupPin)
                    binding.btnSetupActivate.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    showFloatingNotice("Paket kunci berhasil diaktifkan.")
                }.onFailure { err ->
                    showFloatingNotice(err.message ?: "Gagal impor paket.", isError = true)
                }
            }
        }
        binding.fabScrollBottom.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            scrollToLatestMessage()
            binding.fabScrollBottom.visibility = View.GONE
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
        binding.btnSidebarSettings.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            showSettingsSheet()
        }
        binding.etSearchSessions.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                sessionSearchQuery = s?.toString().orEmpty()
                applySessionListFilter()
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        binding.btnVoiceInput.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            launchVoiceInput()
        }

        binding.etPrompt.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                updateComposerTelemetry()
                if (!isRestoringDraft) {
                    val sid = viewModel.activeSessionId.value.orEmpty()
                    if (sid.isNotBlank()) {
                        viewModel.updateSessionDraft(sid, s?.toString().orEmpty())
                    }
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        binding.btnAttachFile.setOnClickListener {
            if (viewModel.isConfigured.value != true) {
                showImportBundleSheet()
            } else {
                showAttachSourceSheet()
            }
        }
        binding.btnSend.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            val hasPendingInput =
                binding.etPrompt.text?.isNotBlank() == true ||
                    viewModel.attachments.value.orEmpty().isNotEmpty()
            if (viewModel.isLoading.value == true && !hasPendingInput) {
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

            animateWelcomePresence(isEmpty)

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
            allSessionsCache = sessions
            applySessionListFilter()
        }

        viewModel.activeSessionId.observe(this) { sid ->
            lastMessageCount = 0
            chatAdapter.resetAnimationState()
            sessionAdapter.setActiveSessionId(sid)
            updateWelcomeGreeting()
            val savedDraft = viewModel.currentSessionDraft()
            if (binding.etPrompt.text?.toString().orEmpty() != savedDraft) {
                isRestoringDraft = true
                binding.etPrompt.setText(savedDraft)
                binding.etPrompt.setSelection(savedDraft.length)
                isRestoringDraft = false
            }
            binding.fabScrollBottom.visibility = View.GONE
        }

        viewModel.activeModel.observe(this) { updateTopbarModelPill() }
        viewModel.provider.observe(this) { updateTopbarModelPill() }
        viewModel.activeEndpoint.observe(this) { updateComposerTelemetry() }
        viewModel.sessionTokenTotals.observe(this) { updateComposerTelemetry() }

        viewModel.noticeEvent.observe(this) { event ->
            if (event != null) {
                showFloatingNotice(event.first, isError = event.second)
                viewModel.consumeNoticeEvent()
            }
        }

        viewModel.language.observe(this) { langCode ->
            val code = LontarI18n.normalizeCode(langCode)
            chatAdapter.setLanguageCode(code)
            updateWelcomeGreeting()
            applyLocalizedChrome(code, viewModel.isConfigured.value == true, viewModel.isLoading.value == true)
        }

        viewModel.attachments.observe(this) { list ->
            renderAttachmentStrip(list)
            updateComposerTelemetry()
        }

        viewModel.promptQueue.observe(this) { queue ->
            renderPromptQueueStrip(queue)
        }

        viewModel.isInitialized.observe(this) { initialized ->
            if (initialized == true) {
                val ready = viewModel.isConfigured.value == true
                animateConfiguredTransition(ready)
            }
        }

        viewModel.isConfigured.observe(this) { ready ->
            if (viewModel.isInitialized.value == true) {
                animateConfiguredTransition(ready)
            }
            binding.etPrompt.isEnabled = ready
            binding.btnAttachFile.isEnabled = ready
            binding.btnVoiceInput.isEnabled = ready
            val lang = viewModel.language.value ?: "id"
            applyLocalizedChrome(lang, ready, viewModel.isLoading.value == true)
        }

        var wasGenerating = false
        var lastFailoverBannerKey = ""
        viewModel.isLoading.observe(this) { isLoading ->
            val ready = viewModel.isConfigured.value == true
            val lang = viewModel.language.value ?: "id"
            animateStatusBanner(isLoading)
            applyLocalizedChrome(lang, ready, isLoading)
            if (isLoading && !wasGenerating) {
                lastFailoverBannerKey = ""
            }
            if (wasGenerating && !isLoading && uiPrefs.getBoolean(KEY_NOTIFY_ON_COMPLETE, true)) {
                val lastMsg = viewModel.messages.value?.lastOrNull()
                val endedWithError = lastMsg != null && lastMsg.isUiNotice && (
                    lastMsg.content.startsWith("Gagal", ignoreCase = true) ||
                        lastMsg.content.startsWith("Error", ignoreCase = true) ||
                        lastMsg.content.startsWith("Galat", ignoreCase = true)
                    )
                if (endedWithError) {
                    com.crootagent.mobile.ui.LontarNotifier.notifyError(
                        this,
                        binding.root,
                        lastMsg!!.content
                    )
                } else {
                    sendGenerationDoneNotification()
                }
            }
            wasGenerating = isLoading
        }

        viewModel.statusText.observe(this) { status ->
            binding.tvLiveStatus.text = status
            if (status.startsWith("Failover:") && uiPrefs.getBoolean(KEY_NOTIFY_ON_COMPLETE, true)) {
                val key = status.substringBefore(" · ").trim()
                if (key.isNotEmpty() && key != lastFailoverBannerKey) {
                    lastFailoverBannerKey = key
                    com.crootagent.mobile.ui.LontarNotifier.notifyFailover(this, binding.root, key)
                }
            }
        }
    }

    private fun animateConfiguredTransition(ready: Boolean) {
        val prev = lastConfiguredState
        lastConfiguredState = ready
        binding.setupOnboardingScroll.animate().cancel()
        binding.drawerLayout.animate().cancel()

        if (prev == null) {
            binding.setupOnboardingScroll.visibility = if (ready) View.GONE else View.VISIBLE
            binding.drawerLayout.visibility = if (ready) View.VISIBLE else View.GONE
            val activeView = if (ready) binding.drawerLayout else binding.setupOnboardingScroll
            activeView.alpha = 0f
            activeView.animate()
                .alpha(1f)
                .setDuration(300L)
                .setInterpolator(calmInterpolator)
                .start()
            return
        }
        if (prev == ready) return

        if (ready) {
            // Setup -> Chat choreographed crossfade & relaxed glide
            binding.drawerLayout.alpha = 0f
            binding.drawerLayout.translationY = dpToPx(22f)
            binding.drawerLayout.visibility = View.VISIBLE

            binding.topBar.alpha = 0f
            binding.topBar.translationY = -dpToPx(14f)
            binding.inputBarWrapper.alpha = 0f
            binding.inputBarWrapper.translationY = dpToPx(20f)
            binding.welcomeEmptyState.alpha = 0f
            binding.welcomeEmptyState.translationY = dpToPx(18f)
            binding.viewWelcomeGradient.alpha = 0f

            binding.setupOnboardingScroll.animate()
                .alpha(0f)
                .translationY(-dpToPx(18f))
                .scaleX(0.985f)
                .scaleY(0.985f)
                .setDuration(260L)
                .setInterpolator(calmInterpolator)
                .withEndAction {
                    binding.setupOnboardingScroll.visibility = View.GONE
                    binding.setupOnboardingScroll.alpha = 1f
                    binding.setupOnboardingScroll.translationY = 0f
                    binding.setupOnboardingScroll.scaleX = 1f
                    binding.setupOnboardingScroll.scaleY = 1f
                }
                .start()

            binding.drawerLayout.animate()
                .alpha(1f)
                .translationY(0f)
                .setStartDelay(100L)
                .setDuration(440L)
                .setInterpolator(calmInterpolator)
                .start()

            binding.topBar.animate()
                .alpha(1f)
                .translationY(0f)
                .setStartDelay(140L)
                .setDuration(420L)
                .setInterpolator(calmInterpolator)
                .start()

            binding.inputBarWrapper.animate()
                .alpha(1f)
                .translationY(0f)
                .setStartDelay(180L)
                .setDuration(460L)
                .setInterpolator(calmInterpolator)
                .start()

            binding.welcomeEmptyState.animate()
                .alpha(1f)
                .translationY(0f)
                .setStartDelay(210L)
                .setDuration(520L)
                .setInterpolator(calmInterpolator)
                .start()

            binding.viewWelcomeGradient.animate()
                .alpha(1f)
                .setStartDelay(180L)
                .setDuration(560L)
                .setInterpolator(calmInterpolator)
                .start()
        } else {
            // Chat -> Setup calm transition (after wiping credentials)
            binding.setupOnboardingScroll.alpha = 0f
            binding.setupOnboardingScroll.translationY = dpToPx(16f)
            binding.setupOnboardingScroll.visibility = View.VISIBLE

            binding.drawerLayout.animate()
                .alpha(0f)
                .setDuration(240L)
                .setInterpolator(calmInterpolator)
                .withEndAction {
                    binding.drawerLayout.visibility = View.GONE
                    binding.drawerLayout.alpha = 1f
                }
                .start()

            binding.setupOnboardingScroll.animate()
                .alpha(1f)
                .translationY(0f)
                .setStartDelay(90L)
                .setDuration(400L)
                .setInterpolator(calmInterpolator)
                .start()
        }
    }

    private fun animateWelcomePresence(isEmpty: Boolean) {
        val prev = lastWelcomeEmptyState
        lastWelcomeEmptyState = isEmpty

        if (prev == null) {
            binding.welcomeEmptyState.visibility = if (isEmpty) View.VISIBLE else View.GONE
            binding.viewWelcomeGradient.visibility = if (isEmpty) View.VISIBLE else View.GONE
            binding.rvMessages.visibility = if (isEmpty) View.GONE else View.VISIBLE
            return
        }
        if (prev == isEmpty) return

        binding.welcomeEmptyState.animate().cancel()
        binding.viewWelcomeGradient.animate().cancel()
        binding.rvMessages.animate().cancel()

        if (isEmpty) {
            binding.rvMessages.visibility = View.GONE
            binding.welcomeEmptyState.alpha = 0f
            binding.welcomeEmptyState.translationY = dpToPx(10f)
            binding.welcomeEmptyState.visibility = View.VISIBLE
            binding.viewWelcomeGradient.alpha = 0f
            binding.viewWelcomeGradient.visibility = View.VISIBLE

            binding.welcomeEmptyState.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(380L)
                .setInterpolator(calmInterpolator)
                .start()
            binding.viewWelcomeGradient.animate()
                .alpha(1f)
                .setDuration(440L)
                .setInterpolator(calmInterpolator)
                .start()
        } else {
            binding.rvMessages.alpha = 0f
            binding.rvMessages.visibility = View.VISIBLE
            binding.rvMessages.animate()
                .alpha(1f)
                .setDuration(300L)
                .setInterpolator(calmInterpolator)
                .start()

            binding.welcomeEmptyState.animate()
                .alpha(0f)
                .translationY(-dpToPx(8f))
                .setDuration(240L)
                .setInterpolator(calmInterpolator)
                .withEndAction {
                    binding.welcomeEmptyState.visibility = View.GONE
                    binding.welcomeEmptyState.alpha = 1f
                    binding.welcomeEmptyState.translationY = 0f
                }
                .start()
            binding.viewWelcomeGradient.animate()
                .alpha(0f)
                .setDuration(240L)
                .setInterpolator(calmInterpolator)
                .withEndAction {
                    binding.viewWelcomeGradient.visibility = View.GONE
                    binding.viewWelcomeGradient.alpha = 1f
                }
                .start()
        }
    }

    private fun animateStatusBanner(isLoading: Boolean) {
        val banner = binding.statusBanner
        banner.animate().cancel()
        if (isLoading) {
            if (banner.visibility != View.VISIBLE) {
                banner.alpha = 0f
                banner.translationY = -dpToPx(8f)
                banner.visibility = View.VISIBLE
            }
            banner.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(260L)
                .setInterpolator(calmInterpolator)
                .start()
        } else if (banner.visibility == View.VISIBLE) {
            banner.animate()
                .alpha(0f)
                .setDuration(200L)
                .setInterpolator(calmInterpolator)
                .withEndAction {
                    banner.visibility = View.GONE
                    banner.alpha = 1f
                    banner.translationY = 0f
                }
                .start()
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
        binding.btnCompactChat.text = LontarI18n.tr(lang, "btn_compact")
        binding.btnNewSession.text = LontarI18n.tr(lang, "btn_new_session")
        binding.btnSidebarSettings.text = LontarI18n.tr(lang, "btn_settings")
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

    private fun updateComposerTelemetry() {
        val endpoint = viewModel.activeEndpoint.value.orEmpty()
            .removePrefix("https://")
            .removePrefix("http://")
            .trimEnd('/')
        val usage = viewModel.sessionTokenTotals.value
        val promptStr = binding.etPrompt.text?.toString().orEmpty()
        val (chars, draftTokens) = viewModel.estimateAttachmentStats(promptStr)

        val parts = mutableListOf<String>()
        if (endpoint.isNotEmpty()) parts.add(endpoint.take(30))
        if (usage != null && usage.totalTokens > 0) {
            parts.add("Sesi ${usage.totalTokens} tok (↑${usage.promptTokens} ↓${usage.completionTokens})")
        }
        parts.add("$chars kar (~$draftTokens tok)")
        binding.tvComposerTelemetry.text = parts.joinToString(" · ")
    }

    private fun handlePickedUris(uris: List<Uri>, cleanupFile: File? = null) {
        if (uris.isEmpty()) return
        lifecycleScope.launch {
            val errors = mutableListOf<String>()
            val parsed = withContext(Dispatchers.IO) {
                val list = mutableListOf<ChatAttachment>()
                try {
                    for (uri in uris) {
                        try {
                            list.addAll(AndroidAttachmentReader.readUriAsAttachments(contentResolver, uri))
                        } catch (e: Exception) {
                            errors.add(e.message ?: "Gagal membaca lampiran.")
                        }
                    }
                } finally {
                    runCatching { cleanupFile?.delete() }
                }
                list
            }
            errors.forEach { msg -> showFloatingNotice(msg, isError = true) }
            if (parsed.isNotEmpty()) {
                viewModel.addAttachments(parsed)
            }
        }
    }

    private fun renderPromptQueueStrip(items: List<com.crootagent.mobile.ui.viewmodel.QueuedPrompt>) {
        val ctx = currentThemedContext ?: this
        binding.queueStripContainer.removeAllViews()
        binding.queueStripContainer.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
        if (items.isEmpty()) return

        val textPrimary = ContextCompat.getColor(ctx, R.color.text_primary)
        val textSecondary = ContextCompat.getColor(ctx, R.color.text_secondary)
        val primary = ContextCompat.getColor(ctx, R.color.primary)
        val padH = dpToPx(10f).toInt()
        val padV = dpToPx(6f).toInt()

        items.forEachIndexed { idx, item ->
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                background = ContextCompat.getDrawable(ctx, R.drawable.bg_m3_tonal_card)
                setPadding(padH, padV, padH, padV)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dpToPx(4f).toInt()
                }
            }
            val tvLabel = TextView(ctx).apply {
                text = "#${idx + 1} ${item.prompt}" + if (item.attachments.isNotEmpty()) " [+${item.attachments.size}]" else ""
                setTextColor(textPrimary)
                textSize = 12f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val btnEdit = TextView(ctx).apply {
                text = "Edit"
                setTextColor(primary)
                textSize = 12f
                minHeight = dpToPx(40f).toInt()
                gravity = android.view.Gravity.CENTER
                setPadding(dpToPx(10f).toInt(), dpToPx(4f).toInt(), dpToPx(10f).toInt(), dpToPx(4f).toInt())
                setOnClickListener {
                    val popped = viewModel.popQueuedForEdit(item.id)
                    if (popped != null) {
                        binding.etPrompt.setText(popped)
                        binding.etPrompt.setSelection(popped.length)
                        binding.etPrompt.requestFocus()
                    }
                }
            }
            val btnDel = TextView(ctx).apply {
                text = "×"
                setTextColor(textSecondary)
                textSize = 15f
                minHeight = dpToPx(40f).toInt()
                minWidth = dpToPx(40f).toInt()
                gravity = android.view.Gravity.CENTER
                setPadding(dpToPx(6f).toInt(), dpToPx(4f).toInt(), dpToPx(6f).toInt(), dpToPx(4f).toInt())
                setOnClickListener {
                    viewModel.removeQueuedPrompt(item.id)
                }
            }
            row.addView(tvLabel)
            row.addView(btnEdit)
            row.addView(btnDel)
            binding.queueStripContainer.addView(row)
        }
    }

    private fun renderAttachmentStrip(items: List<ChatAttachment>) {
        val ctx = currentThemedContext ?: this
        binding.attachmentChipContainer.removeAllViews()
        binding.attachmentScroll.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE

        val bgCard = ContextCompat.getDrawable(ctx, R.drawable.bg_m3_tonal_card)
        val textPrimary = ContextCompat.getColor(ctx, R.color.text_primary)
        val textSecondary = ContextCompat.getColor(ctx, R.color.text_secondary)
        val primary = ContextCompat.getColor(ctx, R.color.primary)
        val accentRust = ContextCompat.getColor(ctx, R.color.accent_rust)
        val padH = dpToPx(10f).toInt()
        val padV = dpToPx(8f).toInt()
        val thumbSize = dpToPx(42f).toInt()
        val closeSize = dpToPx(36f).toInt()

        items.forEach { att ->
            val card = LinearLayout(this).apply {
                background = bgCard?.constantState?.newDrawable()?.mutate()
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dpToPx(58f).toInt()
                setPadding(padH, padV, dpToPx(6f).toInt(), padV)
            }

            val thumbView = ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(thumbSize, thumbSize).apply {
                    marginEnd = dpToPx(10f).toInt()
                }
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = ContextCompat.getDrawable(ctx, R.drawable.bg_model_pill)
                when {
                    att.kind == "image" && !att.base64Data.isNullOrBlank() -> {
                        val bmp = runCatching {
                            val bytes = java.util.Base64.getDecoder().decode(att.base64Data)
                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        }.getOrNull()
                        if (bmp != null) {
                            setImageBitmap(bmp)
                        } else {
                            setPadding(dpToPx(9f).toInt(), dpToPx(9f).toInt(), dpToPx(9f).toInt(), dpToPx(9f).toInt())
                            setImageResource(R.drawable.ic_gallery)
                            imageTintList = ColorStateList.valueOf(primary)
                        }
                    }
                    att.kind == "video" -> {
                        setPadding(dpToPx(9f).toInt(), dpToPx(9f).toInt(), dpToPx(9f).toInt(), dpToPx(9f).toInt())
                        setImageResource(R.drawable.ic_video)
                        imageTintList = ColorStateList.valueOf(primary)
                    }
                    att.kind == "audio" -> {
                        setPadding(dpToPx(9f).toInt(), dpToPx(9f).toInt(), dpToPx(9f).toInt(), dpToPx(9f).toInt())
                        setImageResource(R.drawable.ic_headphones)
                        imageTintList = ColorStateList.valueOf(accentRust)
                    }
                    else -> {
                        setPadding(dpToPx(9f).toInt(), dpToPx(9f).toInt(), dpToPx(9f).toInt(), dpToPx(9f).toInt())
                        setImageResource(R.drawable.ic_file_doc)
                        imageTintList = ColorStateList.valueOf(accentRust)
                    }
                }
            }

            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dpToPx(6f).toInt() }
            }

            val tvName = TextView(this).apply {
                text = att.name
                setTextColor(textPrimary)
                textSize = 13f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                maxWidth = dpToPx(172f).toInt()
            }

            val dur = AttachmentExtractor.formatDurationMs(att.durationMs)
            val detailStr = when (att.kind) {
                "image" -> "GAMBAR · ${AttachmentExtractor.formatByteSize(att.sizeBytes)}"
                "video" -> listOfNotNull("VIDEO", dur.takeIf { it.isNotEmpty() }, AttachmentExtractor.formatByteSize(att.sizeBytes)).joinToString(" · ")
                "audio" -> listOfNotNull("AUDIO", dur.takeIf { it.isNotEmpty() }, AttachmentExtractor.formatByteSize(att.sizeBytes)).joinToString(" · ")
                else -> "${att.kind.uppercase()} · ~${att.estimatedTokens()} tok"
            }

            val tvMeta = TextView(this).apply {
                text = detailStr
                setTextColor(textSecondary)
                textSize = 11f
                maxLines = 1
            }

            textCol.addView(tvName)
            textCol.addView(tvMeta)

            val btnRemove = android.widget.ImageButton(this).apply {
                layoutParams = LinearLayout.LayoutParams(closeSize, closeSize)
                setImageResource(R.drawable.ic_close)
                imageTintList = ColorStateList.valueOf(textPrimary)
                setPadding(dpToPx(8f).toInt(), dpToPx(8f).toInt(), dpToPx(8f).toInt(), dpToPx(8f).toInt())
                background = ContextCompat.getDrawable(ctx, R.drawable.bg_model_pill)
                contentDescription = "Hapus lampiran ${att.name}"
                setOnClickListener { viewModel.removeAttachment(att.id) }
            }

            card.addView(thumbView)
            card.addView(textCol)
            card.addView(btnRemove)

            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dpToPx(10f).toInt() }
            binding.attachmentChipContainer.addView(card, lp)
        }
    }

    private fun createLontarBottomSheet(layoutRes: Int, expanded: Boolean = false): Pair<BottomSheetDialog, View> {
        val themedCtx = currentThemedContext ?: this
        val sheet = BottomSheetDialog(themedCtx, R.style.ThemeOverlay_Lontar_BottomSheet)
        if (expanded) {
            sheet.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        }
        sheet.behavior.skipCollapsed = true
        val view = LayoutInflater.from(themedCtx).inflate(layoutRes, null)
        sheet.setContentView(view)

        sheet.window?.apply {
            val isNight = isNightConfig(themedCtx.resources.configuration)
            addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            statusBarColor = android.graphics.Color.TRANSPARENT
            navigationBarColor = ContextCompat.getColor(themedCtx, R.color.bg_card)
            WindowCompat.getInsetsController(this, decorView).apply {
                isAppearanceLightStatusBars = !isNight
                isAppearanceLightNavigationBars = !isNight
            }
        }
        return sheet to view
    }

    private fun showConfirmSheet(
        iconRes: Int,
        title: String,
        message: String,
        confirmLabel: String,
        destructive: Boolean = false,
        cancelLabel: String = "Batal",
        onConfirm: () -> Unit
    ) {
        val themedCtx = currentThemedContext ?: this
        val (sheet, view) = createLontarBottomSheet(R.layout.sheet_confirm_dialog)

        val ivIcon = view.findViewById<ImageView>(R.id.ivConfirmIcon)
        val tvTitle = view.findViewById<TextView>(R.id.tvConfirmTitle)
        val tvMessage = view.findViewById<TextView>(R.id.tvConfirmMessage)
        val btnCancel = view.findViewById<MaterialButton>(R.id.btnConfirmCancel)
        val btnAction = view.findViewById<MaterialButton>(R.id.btnConfirmAction)
        val iconBox = view.findViewById<View>(R.id.confirmIconContainer)

        ivIcon.setImageResource(iconRes)
        if (destructive) {
            iconBox.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(themedCtx, R.color.danger_container))
            ivIcon.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(themedCtx, R.color.danger))
            btnAction.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(themedCtx, R.color.danger))
            btnAction.setTextColor(ContextCompat.getColor(themedCtx, R.color.on_primary_ink))
        } else {
            btnAction.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(themedCtx, R.color.primary))
            btnAction.setTextColor(ContextCompat.getColor(themedCtx, R.color.on_primary_ink))
        }

        tvTitle.text = title
        tvMessage.text = message
        btnCancel.text = cancelLabel
        btnAction.text = confirmLabel

        btnCancel.setOnClickListener { sheet.dismiss() }
        btnAction.setOnClickListener {
            sheet.dismiss()
            onConfirm()
        }
        sheet.show()
    }

    private fun submitMessage() {
        val prompt = binding.etPrompt.text?.toString().orEmpty()
        val hasAtt = viewModel.attachments.value.orEmpty().isNotEmpty()
        if (prompt.isBlank() && !hasAtt) return

        if (viewModel.shouldConfirmAttachments(prompt)) {
            val (chars, tokens) = viewModel.estimateAttachmentStats(prompt)
            showConfirmSheet(
                iconRes = R.drawable.ic_file_doc,
                title = "Konfirmasi Pemakaian Token Lampiran",
                message = "Lampiran + prompt berjumlah $chars karakter (~$tokens token). Pengiriman konteks besar memakan kuota API lebih cepat. Lanjutkan?",
                confirmLabel = "Tetap Kirim",
                destructive = false
            ) {
                viewModel.sendMessage(prompt)
                binding.etPrompt.text?.clear()
            }
            return
        }

        viewModel.sendMessage(prompt)
        binding.etPrompt.text?.clear()
    }

    private fun showRenameSessionSheet(session: ChatSession) {
        val (sheet, view) = createLontarBottomSheet(R.layout.sheet_rename_session, expanded = true)
        val input = view.findViewById<EditText>(R.id.etRenameSessionTitle)
        val btnCancel = view.findViewById<MaterialButton>(R.id.btnRenameCancel)
        val btnSave = view.findViewById<MaterialButton>(R.id.btnRenameSave)

        input.setText(session.title)
        input.setSelection(session.title.length)

        fun commitRename() {
            viewModel.renameSession(session.id, input.text?.toString().orEmpty())
            hideKeyboard(input)
            sheet.dismiss()
            showFloatingNotice("Nama sesi diperbarui.")
        }

        btnCancel.setOnClickListener {
            hideKeyboard(input)
            sheet.dismiss()
        }
        btnSave.setOnClickListener { commitRename() }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                commitRename()
                true
            } else {
                false
            }
        }
        sheet.show()
    }

    private fun runWithMultiplePermissions(
        permissions: Array<String>,
        rationaleTitle: String,
        rationaleMessage: String,
        onGranted: () -> Unit
    ) {
        val anyGranted = permissions.any {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
        if (anyGranted) {
            onGranted()
            return
        }
        showConfirmSheet(
            iconRes = R.drawable.ic_shield,
            title = rationaleTitle,
            message = rationaleMessage,
            confirmLabel = "Izinkan",
            destructive = false
        ) {
            pendingPermissionAction = onGranted
            requestMultiPermissionsLauncher.launch(permissions)
        }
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
        showConfirmSheet(
            iconRes = R.drawable.ic_shield,
            title = rationaleTitle,
            message = rationaleMessage,
            confirmLabel = "Izinkan",
            destructive = false
        ) {
            pendingPermissionAction = onGranted
            requestPermissionLauncher.launch(permission)
        }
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
        showConfirmSheet(
            iconRes = R.drawable.ic_folder,
            title = "Izin Akses File Dokumen",
            message = "Lontar hanya mengakses dokumen yang Anda pilih sendiri melalui pemilih berkas Android.",
            confirmLabel = "Izinkan Pilih File",
            destructive = false
        ) {
            uiPrefs.edit().putBoolean(KEY_FILE_PERM_ACK, true).apply()
            onProceed()
        }
    }

    private fun showAttachSourceSheet() {
        val (sheet, view) = createLontarBottomSheet(R.layout.sheet_attach_source)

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
            launchingExternalIntent = true
            pickGalleryMedia.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
            )
        }
        view.findViewById<View>(R.id.optionAudio).setOnClickListener {
            sheet.dismiss()
            launchingExternalIntent = true
            openAttachmentDocument.launch(arrayOf("audio/*"))
        }
        view.findViewById<View>(R.id.optionFile).setOnClickListener {
            sheet.dismiss()
            launchingExternalIntent = true
            openAttachmentDocument.launch(arrayOf("*/*"))
        }

        sheet.show()
    }

    private fun launchCameraCapture() {
        try {
            val dir = File(cacheDir, "camera").apply { mkdirs() }
            val file = File(dir, "lontar_cam_${System.currentTimeMillis()}.jpg")
            val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
            pendingCameraFile = file
            pendingCameraUri = uri
            launchingExternalIntent = true
            takeCameraPhoto.launch(uri)
        } catch (e: Exception) {
            launchingExternalIntent = false
            showFloatingNotice("Gagal membuka kamera: ${e.localizedMessage}", isError = true)
        }
    }

    private fun showSettingsSheet() {
        val (sheet, view) = createLontarBottomSheet(R.layout.sheet_settings, expanded = true)

        val tvSummary = view.findViewById<TextView>(R.id.tvConfigSummary)
        val tvPromptPrefsSub = view.findViewById<TextView>(R.id.tvSettingsPromptPrefsSub)
        val tvModelSub = view.findViewById<TextView>(R.id.tvSettingsActiveModelSub)
        val tvLangSub = view.findViewById<TextView>(R.id.tvSettingsLangSub)
        val swFailover = view.findViewById<MaterialSwitch>(R.id.swAutoFailover)
        val swBiometric = view.findViewById<MaterialSwitch>(R.id.swBiometricLock)

        val cfg = viewModel.storedConfig.value
        val usage = viewModel.sessionTokenTotals.value
        val langMeta = LontarI18n.languageFor(viewModel.language.value)
        tvLangSub.text = "Sistem Android: ${langMeta.nativeName}"

        val tempLabel = cfg?.temperature?.let { "Temp $it" } ?: "Temp default"
        val reasonLabel = "Reasoning ${cfg?.effectiveReasoningEffort() ?: "high"}"
        val orchLabel = if (cfg?.orchestratorEnabled == true) " · Orchestrator" else ""
        val sysLabel = if (!cfg?.systemPrompt.isNullOrBlank()) " · Prompt kustom" else ""
        tvPromptPrefsSub.text = "$reasonLabel · $tempLabel$orchLabel$sysLabel"

        if (cfg != null && cfg.hasAnyConfiguredProvider()) {
            val activeCount = cfg.providers.count { !it.value.apiKey.isNullOrBlank() } + cfg.customProviders.size
            val tokTxt = if (usage != null && usage.totalTokens > 0) " · Sesi: ${usage.totalTokens} tok" else ""
            tvSummary.text = "Provider aktif: ${cfg.defaultProvider} (${cfg.activeModelId()}) · $activeCount provider$tokTxt\nEndpoint: ${cfg.activeEndpointUrl()}"
            tvModelSub.text = "${cfg.activeModelId()} · ${cfg.defaultProvider}"
        } else {
            tvSummary.text = "Belum ada kredensial terimpor."
            tvModelSub.text = "Ketuk untuk impor atau pilih model"
        }

        val swNotify = view.findViewById<MaterialSwitch>(R.id.swNotifyOnComplete)
        val swOrchestrator = view.findViewById<MaterialSwitch>(R.id.swOrchestratorMode)
        swFailover.isChecked = cfg?.autoFailover ?: true
        swFailover.setOnCheckedChangeListener { _, checked -> viewModel.setAutoFailover(checked) }

        swOrchestrator.isChecked = cfg?.orchestratorEnabled ?: false
        swOrchestrator.setOnCheckedChangeListener { _, checked -> viewModel.setOrchestratorEnabled(checked) }

        swNotify.isChecked = uiPrefs.getBoolean(KEY_NOTIFY_ON_COMPLETE, true)
        swNotify.setOnCheckedChangeListener { _, checked ->
            uiPrefs.edit().putBoolean(KEY_NOTIFY_ON_COMPLETE, checked).apply()
            if (checked && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1042)
                }
            }
            showFloatingNotice(if (checked) "Notifikasi selesai generate aktif." else "Notifikasi selesai generate dimatikan.")
        }

        var ignoreBiometricSwitch = false
        swBiometric.isChecked = uiPrefs.getBoolean(KEY_BIOMETRIC_LOCK, false)
        swBiometric.setOnCheckedChangeListener { _, checked ->
            if (ignoreBiometricSwitch) return@setOnCheckedChangeListener
            if (!checked) {
                uiPrefs.edit().putBoolean(KEY_BIOMETRIC_LOCK, false).apply()
                biometricUnlocked = true
                binding.biometricLockOverlay.visibility = View.GONE
                showFloatingNotice("Kunci biometrik dimatikan.")
                return@setOnCheckedChangeListener
            }
            if (!canUseDeviceBiometric()) {
                ignoreBiometricSwitch = true
                swBiometric.isChecked = false
                ignoreBiometricSwitch = false
                showFloatingNotice("Aktifkan sidik jari, wajah, atau PIN layar di Pengaturan HP terlebih dahulu.", isError = true)
                return@setOnCheckedChangeListener
            }
            authenticateBiometric(
                title = "Aktifkan Kunci Biometrik",
                subtitle = "Verifikasi sidik jari, wajah, atau PIN perangkat Anda",
                onSuccess = {
                    uiPrefs.edit().putBoolean(KEY_BIOMETRIC_LOCK, true).apply()
                    biometricUnlocked = true
                    showFloatingNotice("Kunci biometrik aktif. Lontar terkunci saat Anda keluar aplikasi.")
                },
                onCancelOrError = { msg ->
                    ignoreBiometricSwitch = true
                    swBiometric.isChecked = false
                    ignoreBiometricSwitch = false
                    if (!msg.isNullOrBlank()) {
                        showFloatingNotice(msg, isError = true)
                    }
                }
            )
        }

        view.findViewById<View>(R.id.rowSettingsImport).setOnClickListener {
            sheet.dismiss()
            showImportBundleSheet()
        }
        view.findViewById<View>(R.id.rowSettingsPromptPrefs).setOnClickListener {
            sheet.dismiss()
            showPromptPrefsSheet()
        }
        view.findViewById<View>(R.id.rowSettingsModels).setOnClickListener {
            sheet.dismiss()
            showModelSwitcherTopSheet()
        }
        view.findViewById<View>(R.id.rowSettingsExportMd).setOnClickListener {
            sheet.dismiss()
            shareCurrentSessionMarkdown()
        }
        view.findViewById<View>(R.id.rowSettingsBackupJson).setOnClickListener {
            sheet.dismiss()
            shareSessionsBackupJson()
        }
        view.findViewById<View>(R.id.rowSettingsRestoreJson).setOnClickListener {
            sheet.dismiss()
            launchingExternalIntent = true
            openBackupJsonDocument.launch(arrayOf("application/json", "text/*", "*/*"))
        }
        view.findViewById<View>(R.id.rowSettingsCheckUpdate).setOnClickListener {
            sheet.dismiss()
            checkAppUpdateFromGitHub()
        }
        view.findViewById<View>(R.id.rowSettingsLegal).setOnClickListener {
            sheet.dismiss()
            showPrivacyAndLegalSheet()
        }
        view.findViewById<View>(R.id.rowSettingsResetChat).setOnClickListener {
            viewModel.clearMessages()
            sheet.dismiss()
            showFloatingNotice("Percakapan aktif dikosongkan.")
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

    private fun showImportBundleSheet() {
        val (sheet, view) = createLontarBottomSheet(R.layout.dialog_import_bundle, expanded = true)

        val tvStatus = view.findViewById<TextView>(R.id.tvSyncStatus)
        val btnPick = view.findViewById<MaterialButton>(R.id.btnPickLontarFile)
        val btnScanQr = view.findViewById<MaterialButton>(R.id.btnScanQrBundle)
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
            launchingExternalIntent = true
            openBundleDocument.launch(arrayOf("*/*"))
        }
        btnScanQr.setOnClickListener {
            activeImportEditBox = etBundle
            launchQrScanner()
        }
        btnConfirm.setOnClickListener {
            val bundle = etBundle.text?.toString().orEmpty()
            val pin = etPin.text?.toString().orEmpty()
            val replace = cbReplace.isChecked
            btnConfirm.isEnabled = false
            btnConfirm.text = "Mendekripsi..."
            viewModel.importBundleAsync(bundle, pin, replace) { res ->
                btnConfirm.isEnabled = true
                btnConfirm.text = "Dekripsi & Simpan"
                res.onSuccess {
                    hideKeyboard(etPin)
                    sheet.dismiss()
                    showFloatingNotice("Paket kunci aktif.")
                }.onFailure { err ->
                    showFloatingNotice(err.message ?: "Gagal impor paket.", isError = true)
                }
            }
        }
        sheet.setOnDismissListener { activeImportEditBox = null }
        sheet.show()
    }

    private fun showModelSwitcherTopSheet() {
        val initialCfg = viewModel.storedConfig.value
        if (initialCfg == null || !initialCfg.hasAnyConfiguredProvider()) {
            showImportBundleSheet()
            return
        }

        var currentChoices = buildModelChoices(initialCfg)
        if (currentChoices.isEmpty()) {
            showImportBundleSheet()
            return
        }

        val themedCtx = currentThemedContext ?: this
        val isNight = isNightConfig(themedCtx.resources.configuration)
        val dialog = Dialog(themedCtx, R.style.ThemeOverlay_Lontar_TopSheet)
        val view = LayoutInflater.from(themedCtx).inflate(R.layout.sheet_model_picker, null)
        dialog.setContentView(view)
        dialog.setCanceledOnTouchOutside(true)

        val bgCard = ContextCompat.getColor(themedCtx, R.color.bg_card)
        val bgDark = ContextCompat.getColor(themedCtx, R.color.bg_dark)

        dialog.window?.apply {
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.TOP or Gravity.FILL_HORIZONTAL)
            @Suppress("DEPRECATION")
            clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS)
            addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            statusBarColor = bgCard
            navigationBarColor = bgDark
            WindowCompat.setDecorFitsSystemWindows(this, false)
            WindowCompat.getInsetsController(this, decorView).apply {
                isAppearanceLightStatusBars = !isNight
                isAppearanceLightNavigationBars = !isNight
            }
            @Suppress("DEPRECATION")
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }

        val sheetRoot = view.findViewById<View>(R.id.sheetModelRoot)
        val basePadH = sheetRoot.paddingLeft
        val basePadBottom = sheetRoot.paddingBottom
        val extraTop = dpToPx(14f).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(sheetRoot) { v, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(basePadH, sysBars.top + extraTop, basePadH, basePadBottom)
            insets
        }

        val btnRefresh = view.findViewById<MaterialButton>(R.id.btnSheetLoadModels)
        val etSearch = view.findViewById<EditText>(R.id.etSearchModel)
        val chipGroup = view.findViewById<ChipGroup>(R.id.chipGroupProviders)
        val rv = view.findViewById<RecyclerView>(R.id.rvModelChoices)
        val tvNoModelMatch = view.findViewById<TextView>(R.id.tvNoModelMatch)
        val activeLangCode = viewModel.language.value ?: "id"
        tvNoModelMatch.text = LontarI18n.tr(activeLangCode, "no_models_found")

        val chipStates = arrayOf(
            intArrayOf(android.R.attr.state_checked),
            intArrayOf()
        )
        val chipBgColors = ColorStateList(
            chipStates,
            intArrayOf(
                ContextCompat.getColor(themedCtx, R.color.primary_container),
                ContextCompat.getColor(themedCtx, R.color.bg_card_tonal)
            )
        )
        val chipStrokeColors = ColorStateList(
            chipStates,
            intArrayOf(
                ContextCompat.getColor(themedCtx, R.color.primary),
                ContextCompat.getColor(themedCtx, R.color.border)
            )
        )
        val chipTextColors = ColorStateList(
            chipStates,
            intArrayOf(
                ContextCompat.getColor(themedCtx, R.color.on_primary_container),
                ContextCompat.getColor(themedCtx, R.color.text_primary)
            )
        )

        var selectedFilter = "Semua"
        var currentQuery = ""
        val adapter = ModelChoiceAdapter { choice ->
            viewModel.selectProviderModel(choice.providerId, choice.modelId)
            showFloatingNotice("Aktif: ${choice.modelId} (${choice.providerId})")
            dialog.dismiss()
        }
        rv.layoutManager = LinearLayoutManager(themedCtx)
        rv.adapter = adapter

        fun applyFilter() {
            val q = currentQuery.trim().lowercase()
            val filtered = currentChoices.filter { item ->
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
            val empty = filtered.isEmpty()
            rv.visibility = if (empty) View.GONE else View.VISIBLE
            tvNoModelMatch.visibility = if (empty) View.VISIBLE else View.GONE
        }

        fun rebuildChips() {
            chipGroup.removeAllViews()
            val filterLabels = listOf("Semua", "Recent") + currentChoices.map { it.providerId }.distinct()
            if (!filterLabels.contains(selectedFilter)) {
                selectedFilter = "Semua"
            }
            filterLabels.forEach { label ->
                val chip = Chip(themedCtx).apply {
                    text = label
                    isCheckable = true
                    isCheckedIconVisible = false
                    isChecked = label == selectedFilter
                    chipBackgroundColor = chipBgColors
                    chipStrokeColor = chipStrokeColors
                    chipStrokeWidth = dpToPx(1f)
                    setTextColor(chipTextColors)
                    setOnClickListener {
                        selectedFilter = label
                        applyFilter()
                    }
                }
                chipGroup.addView(chip)
            }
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
            val latestCfg = viewModel.storedConfig.value ?: initialCfg
            val targetProvider = if (selectedFilter != "Semua" && selectedFilter != "Recent") {
                selectedFilter
            } else {
                latestCfg.defaultProvider
            }
            btnRefresh.isEnabled = false
            btnRefresh.text = "Memuat..."
            viewModel.refreshModels(targetProvider) { res ->
                btnRefresh.isEnabled = true
                btnRefresh.text = "Muat /models"
                res.onSuccess { list ->
                    val refreshedCfg = viewModel.storedConfig.value ?: latestCfg
                    currentChoices = buildModelChoices(refreshedCfg)
                    rebuildChips()
                    applyFilter()
                    showFloatingNotice("${list.size} model dimuat dari $targetProvider.")
                }.onFailure { err ->
                    showFloatingNotice("Gagal muat /models: ${err.message}", isError = true)
                }
            }
        }

        rebuildChips()
        applyFilter()
        dialog.show()
    }

    private fun buildModelChoices(cfg: StoredLontarConfig): List<ModelChoiceUi> {
        val activeProv = cfg.defaultProvider
        val activeModel = cfg.activeModelId()
        val list = mutableListOf<ModelChoiceUi>()
        val seen = mutableSetOf<String>()
        val hiddenSet = cfg.hiddenModels.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()

        fun isHidden(prov: String, model: String): Boolean {
            if (prov.equals(activeProv, true) && model.equals(activeModel, true)) return false
            val p = prov.lowercase()
            val m = model.lowercase()
            return hiddenSet.contains("$p::$m") || hiddenSet.contains("$p:$m") || hiddenSet.contains(m)
        }

        fun addEntry(group: String, prov: String, model: String) {
            if (isHidden(prov, model)) return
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
        showConfirmSheet(
            iconRes = R.drawable.ic_shield,
            title = "Hapus Kredensial Lokal?",
            message = "Semua API key dan endpoint terimpor akan dihapus dari perangkat ini sampai Anda mengimpor ulang paket lontar1.",
            confirmLabel = "Hapus Kunci",
            destructive = true
        ) {
            viewModel.clearCredentials()
            showFloatingNotice("Kredensial dihapus.")
        }
    }

    private fun confirmWipeAllLocalData() {
        showConfirmSheet(
            iconRes = R.drawable.ic_close,
            title = "Hapus Semua Data Lokal?",
            message = "Semua API key terenkripsi dan seluruh riwayat sesi percakapan akan dihapus permanen dari perangkat ini.",
            confirmLabel = "Hapus Total",
            destructive = true
        ) {
            viewModel.clearAllLocalData()
            showFloatingNotice("Seluruh kunci dan sesi dihapus.")
        }
    }

    private fun showPrivacyAndLegalSheet() {
        val (sheet, view) = createLontarBottomSheet(R.layout.sheet_legal, expanded = true)
        view.findViewById<MaterialButton>(R.id.btnLegalClose).setOnClickListener {
            sheet.dismiss()
        }
        sheet.show()
    }

    private fun applySessionListFilter() {
        val q = sessionSearchQuery.trim().lowercase()
        val filtered = if (q.isEmpty()) {
            allSessionsCache
        } else {
            allSessionsCache.filter { sess ->
                sess.title.lowercase().contains(q) ||
                    sess.messages.any { it.content.lowercase().contains(q) }
            }
        }
        sessionAdapter.submitList(filtered)
    }

    private fun launchQrScanner() {
        runWithRuntimePermission(
            Manifest.permission.CAMERA,
            "Izin Kamera untuk Pindai QR",
            "Kamera digunakan untuk memindai QR code paket lontar1. / lontar1z. dari Lontar CLI atau Web."
        ) {
            val opts = ScanOptions().apply {
                setCaptureActivity(PortraitCaptureActivity::class.java)
                setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                setPrompt("Arahkan kamera (portrait) ke QR Lontar")
                setBeepEnabled(false)
                setOrientationLocked(true)
            }
            launchingExternalIntent = true
            qrScannerLauncher.launch(opts)
        }
    }

    private fun ttsLocaleForCode(code: String?): Locale {
        return when (LontarI18n.normalizeCode(code)) {
            "en" -> Locale.US
            "ja" -> Locale.JAPAN
            "zh" -> Locale.SIMPLIFIED_CHINESE
            "ko" -> Locale.KOREA
            "ar" -> Locale("ar", "SA")
            "es" -> Locale("es", "ES")
            "fr" -> Locale.FRANCE
            "de" -> Locale.GERMANY
            "pt" -> Locale("pt", "BR")
            "ru" -> Locale("ru", "RU")
            "hi" -> Locale("hi", "IN")
            else -> Locale("id", "ID")
        }
    }

    private fun launchVoiceInput() {
        val locale = ttsLocaleForCode(viewModel.language.value)
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, locale.toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Ucapkan prompt untuk Lontar...")
        }
        try {
            launchingExternalIntent = true
            voiceInputLauncher.launch(intent)
        } catch (_: ActivityNotFoundException) {
            launchingExternalIntent = false
            showFloatingNotice("Layanan pengenalan suara belum tersedia di perangkat ini.", isError = true)
        }
    }

    private fun stripMarkdownForTts(raw: String): String {
        return raw
            .replace(Regex("```[\\s\\S]*?```"), " blok kode ")
            .replace(Regex("\\[([^\\]]+)\\]\\([^)]+\\)"), "$1")
            .replace(Regex("[`*_~#>]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(3800)
    }

    private fun toggleSpeakMessage(msg: ChatMessage) {
        if (speakingMessageId == msg.id) {
            tts?.stop()
            speakingMessageId = null
            chatAdapter.setSpeakingMessageId(null)
            return
        }
        if (tts == null) {
            pendingTtsMessage = msg
            tts = TextToSpeech(this) { status ->
                ttsReady = status == TextToSpeech.SUCCESS
                if (ttsReady) {
                    tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {}
                        override fun onDone(utteranceId: String?) {
                            runOnUiThread {
                                if (speakingMessageId == utteranceId) {
                                    speakingMessageId = null
                                    chatAdapter.setSpeakingMessageId(null)
                                }
                            }
                        }

                        @Deprecated("Deprecated in Android API")
                        override fun onError(utteranceId: String?) {
                            runOnUiThread {
                                if (speakingMessageId == utteranceId) {
                                    speakingMessageId = null
                                    chatAdapter.setSpeakingMessageId(null)
                                }
                            }
                        }
                    })
                    val queued = pendingTtsMessage
                    pendingTtsMessage = null
                    if (queued != null) {
                        runOnUiThread { speakReadyMessage(queued) }
                    }
                } else {
                    pendingTtsMessage = null
                    runOnUiThread {
                        showFloatingNotice("Mesin Text-to-Speech tidak tersedia.", isError = true)
                    }
                }
            }
            return
        }
        if (!ttsReady) {
            pendingTtsMessage = msg
            return
        }
        speakReadyMessage(msg)
    }

    private fun speakReadyMessage(msg: ChatMessage) {
        val clean = stripMarkdownForTts(msg.content)
        if (clean.isEmpty()) return
        tts?.language = ttsLocaleForCode(viewModel.language.value)
        speakingMessageId = msg.id
        chatAdapter.setSpeakingMessageId(msg.id)
        tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, null, msg.id)
    }

    private fun setupNetworkMonitor() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val checkCurrent: () -> Boolean = {
            val active = cm.activeNetwork
            val caps = active?.let { cm.getNetworkCapabilities(it) }
            caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        }
        updateOfflineBanner(checkCurrent())

        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                runOnUiThread { updateOfflineBanner(true) }
            }

            override fun onLost(network: Network) {
                runOnUiThread { updateOfflineBanner(checkCurrent()) }
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val hasNet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                runOnUiThread { updateOfflineBanner(hasNet) }
            }
        }
        networkCallback = cb
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        runCatching { cm.registerNetworkCallback(req, cb) }
    }

    private fun updateOfflineBanner(isOnline: Boolean) {
        binding.offlineBanner.visibility = if (isOnline) View.GONE else View.VISIBLE
    }

    private fun canUseDeviceBiometric(): Boolean {
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (km?.isDeviceSecure == true) return true
        val bm = BiometricManager.from(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val all = BiometricManager.Authenticators.BIOMETRIC_STRONG or
                BiometricManager.Authenticators.BIOMETRIC_WEAK or
                BiometricManager.Authenticators.DEVICE_CREDENTIAL
            if (bm.canAuthenticate(all) == BiometricManager.BIOMETRIC_SUCCESS) return true
        }
        return bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK) == BiometricManager.BIOMETRIC_SUCCESS ||
            bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) == BiometricManager.BIOMETRIC_SUCCESS
    }

    private fun checkBiometricGateOnLaunch() {
        val enabled = uiPrefs.getBoolean(KEY_BIOMETRIC_LOCK, false)
        if (!enabled || biometricUnlocked || !canUseDeviceBiometric()) {
            binding.biometricLockOverlay.visibility = View.GONE
            return
        }
        biometricUnlocked = false
        binding.biometricLockOverlay.visibility = View.VISIBLE
    }

    private fun promptBiometricUnlock() {
        if (biometricPromptShowing || biometricUnlocked) return
        authenticateBiometric(
            title = "Buka Kunci Lontar",
            subtitle = "Lindungi sesi dan API key lokal di perangkat Anda",
            onSuccess = {
                biometricUnlocked = true
                binding.biometricLockOverlay.visibility = View.GONE
            },
            onCancelOrError = { msg ->
                if (!msg.isNullOrBlank()) {
                    showFloatingNotice(msg, isError = true)
                }
            }
        )
    }

    private fun authenticateBiometric(
        title: String,
        subtitle: String,
        onSuccess: () -> Unit,
        onCancelOrError: (String?) -> Unit
    ) {
        if (biometricPromptShowing) return
        biometricPromptShowing = true
        val executor = ContextCompat.getMainExecutor(this)
        val prompt = BiometricPrompt(
            this,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    biometricPromptShowing = false
                    onSuccess()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    biometricPromptShowing = false
                    val isUserCancel = errorCode == BiometricPrompt.ERROR_USER_CANCELED ||
                        errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON ||
                        errorCode == BiometricPrompt.ERROR_CANCELED
                    onCancelOrError(if (isUserCancel) null else "Autentikasi gagal: $errString")
                }

                override fun onAuthenticationFailed() {
                    // System dialog stays open for retry.
                }
            }
        )

        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val bm = BiometricManager.from(this)
        val builder = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setSubtitle(subtitle)

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val combined = BiometricManager.Authenticators.BIOMETRIC_WEAK or
                    BiometricManager.Authenticators.DEVICE_CREDENTIAL
                val strongCombined = BiometricManager.Authenticators.BIOMETRIC_STRONG or
                    BiometricManager.Authenticators.DEVICE_CREDENTIAL
                when {
                    bm.canAuthenticate(combined) == BiometricManager.BIOMETRIC_SUCCESS -> {
                        builder.setAllowedAuthenticators(combined)
                    }
                    bm.canAuthenticate(strongCombined) == BiometricManager.BIOMETRIC_SUCCESS -> {
                        builder.setAllowedAuthenticators(strongCombined)
                    }
                    bm.canAuthenticate(BiometricManager.Authenticators.DEVICE_CREDENTIAL) == BiometricManager.BIOMETRIC_SUCCESS -> {
                        builder.setAllowedAuthenticators(BiometricManager.Authenticators.DEVICE_CREDENTIAL)
                    }
                    else -> {
                        builder.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK)
                        builder.setNegativeButtonText("Batal")
                    }
                }
            } else {
                if (km?.isDeviceSecure == true) {
                    @Suppress("DEPRECATION")
                    builder.setDeviceCredentialAllowed(true)
                } else {
                    builder.setNegativeButtonText("Batal")
                }
            }
            prompt.authenticate(builder.build())
        } catch (e: Exception) {
            @Suppress("DEPRECATION")
            val fallbackIntent = km?.createConfirmDeviceCredentialIntent(title, subtitle)
            if (fallbackIntent != null) {
                pendingCredentialOnSuccess = onSuccess
                pendingCredentialOnCancel = { onCancelOrError(null) }
                launchingExternalIntent = true
                deviceCredentialLauncher.launch(fallbackIntent)
            } else {
                biometricPromptShowing = false
                onCancelOrError("Biometrik tidak tersedia: ${e.localizedMessage}")
            }
        }
    }

    private fun showPromptPrefsSheet() {
        val (sheet, view) = createLontarBottomSheet(R.layout.sheet_prompt_prefs, expanded = true)
        val etSystemPrompt = view.findViewById<EditText>(R.id.etCustomSystemPrompt)
        val cgReasoning = view.findViewById<com.google.android.material.chip.ChipGroup>(R.id.cgReasoningEffort)
        val etTemp = view.findViewById<EditText>(R.id.etCustomTemperature)
        val btnSave = view.findViewById<MaterialButton>(R.id.btnSavePromptPrefs)

        val cfg = viewModel.storedConfig.value
        etSystemPrompt.setText(cfg?.systemPrompt.orEmpty())
        etTemp.setText(cfg?.temperature?.toString().orEmpty())
        val initialChip = when (cfg?.effectiveReasoningEffort() ?: "high") {
            "off" -> R.id.chipReasonOff
            "low" -> R.id.chipReasonLow
            "medium" -> R.id.chipReasonMedium
            "xhigh" -> R.id.chipReasonXhigh
            else -> R.id.chipReasonHigh
        }
        cgReasoning.check(initialChip)

        btnSave.setOnClickListener {
            val rawTemp = etTemp.text?.toString()?.trim().orEmpty()
            val parsedTemp = if (rawTemp.isEmpty()) {
                null
            } else {
                val n = rawTemp.toDoubleOrNull()
                if (n == null || n !in 0.0..2.0) {
                    showFloatingNotice("Temperature harus antara 0.0 sampai 2.0.", isError = true)
                    return@setOnClickListener
                }
                n
            }
            val selectedEffort = when (cgReasoning.checkedChipId) {
                R.id.chipReasonOff -> "off"
                R.id.chipReasonLow -> "low"
                R.id.chipReasonMedium -> "medium"
                R.id.chipReasonXhigh -> "xhigh"
                else -> "high"
            }
            viewModel.updatePromptPreferences(
                mode = cfg?.mode ?: "build",
                systemPrompt = etSystemPrompt.text?.toString().orEmpty(),
                temperature = parsedTemp,
                reasoningEffort = selectedEffort
            )
            hideKeyboard(etTemp)
            sheet.dismiss()
        }
        sheet.show()
    }

    private fun shareSessionsBackupJson() {
        val json = viewModel.exportSessionsBackupJson()
        try {
            val exportDir = File(cacheDir, "exports").apply { mkdirs() }
            val outFile = File(exportDir, "lontar-sessions.json")
            outFile.writeText(json, Charsets.UTF_8)
            val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", outFile)
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "application/json"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "Cadangan Sesi Lontar (.json)")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            launchingExternalIntent = true
            startActivity(Intent.createChooser(shareIntent, "Simpan atau bagikan cadangan sesi (.json)"))
        } catch (_: Exception) {
            launchingExternalIntent = false
            copyToClipboard("Lontar Sessions JSON", json)
            showFloatingNotice("JSON cadangan sesi disalin ke clipboard.")
        }
    }

    private fun currentInstalledVersionName(): String {
        return runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: "5.0"
    }

    private fun checkAppUpdateFromGitHub() {
        val currentVersion = currentInstalledVersionName()
        showFloatingNotice("Memeriksa rilis terbaru di GitHub...")
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val ua = "Lontar-Android/$currentVersion"
                    val noRedirectClient = OkHttpClient.Builder()
                        .connectTimeout(12, TimeUnit.SECONDS)
                        .readTimeout(15, TimeUnit.SECONDS)
                        .followRedirects(false)
                        .followSslRedirects(false)
                        .build()
                    val stdClient = OkHttpClient.Builder()
                        .connectTimeout(12, TimeUnit.SECONDS)
                        .readTimeout(15, TimeUnit.SECONDS)
                        .build()

                    // 1. Check public GitHub release redirect first (zero API rate-limit, immune to HTTP 403).
                    var tag = ""
                    val headReq = Request.Builder()
                        .url("https://github.com/CRootAgent/crootagent-mobile/releases/latest")
                        .head()
                        .header("User-Agent", ua)
                        .build()
                    runCatching {
                        noRedirectClient.newCall(headReq).execute().use { resp ->
                            val loc = resp.header("Location")
                            tag = SessionBackupCodec.extractTagFromReleaseUrl(loc).orEmpty()
                        }
                    }

                    // Fallback: follow web redirect if Location was stripped by a proxy.
                    if (tag.isBlank()) {
                        runCatching {
                            stdClient.newCall(headReq).execute().use { resp ->
                                tag = SessionBackupCodec.extractTagFromReleaseUrl(resp.request.url.toString()).orEmpty()
                            }
                        }
                    }

                    var apkUrl = if (tag.isNotBlank()) {
                        "https://github.com/CRootAgent/crootagent-mobile/releases/download/$tag/lontar-$tag.apk"
                    } else {
                        "https://github.com/CRootAgent/crootagent-mobile/releases/latest"
                    }
                    var notes = ""

                    // 2. Best-effort GitHub API fetch ONLY when a newer version exists (or as last resort).
                    val shouldQueryApi = tag.isBlank() || SessionBackupCodec.isNewerVersion(tag, currentVersion)
                    if (shouldQueryApi) {
                        val apiUrl = if (tag.isNotBlank()) {
                            "https://api.github.com/repos/CRootAgent/crootagent-mobile/releases/tags/$tag"
                        } else {
                            "https://api.github.com/repos/CRootAgent/crootagent-mobile/releases/latest"
                        }
                        val apiReq = Request.Builder()
                            .url(apiUrl)
                            .header("Accept", "application/vnd.github+json")
                            .header("User-Agent", ua)
                            .build()
                        val apiOutcome = runCatching {
                            stdClient.newCall(apiReq).execute().use { resp ->
                                if (!resp.isSuccessful) {
                                    throw IllegalStateException("HTTP ${resp.code}")
                                }
                                val body = resp.body?.string().orEmpty()
                                val obj = JsonParser.parseString(body).asJsonObject
                                val apiTag = obj.get("tag_name")?.asString.orEmpty()
                                val htmlUrl = obj.get("html_url")?.asString.orEmpty()
                                val apiNotes = obj.get("body")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
                                var matchedApk = ""
                                val assets = obj.get("assets")?.takeIf { it.isJsonArray }?.asJsonArray
                                assets?.forEach { aEl ->
                                    val aObj = aEl.asJsonObject
                                    val name = aObj.get("name")?.asString.orEmpty()
                                    val dl = aObj.get("browser_download_url")?.asString.orEmpty()
                                    if (name.endsWith(".apk") && !name.contains("unsigned") && dl.isNotEmpty()) {
                                        matchedApk = dl
                                    }
                                }
                                Triple(apiTag, matchedApk.ifBlank { htmlUrl }, apiNotes)
                            }
                        }
                        apiOutcome.onSuccess { (apiTag, apiApk, apiNotes) ->
                            if (tag.isBlank() && apiTag.isNotBlank()) tag = apiTag
                            if (apiApk.isNotBlank()) apkUrl = apiApk
                            if (apiNotes.isNotBlank()) notes = apiNotes
                        }.onFailure { err ->
                            // If redirect already gave us the exact tag, ignore API 403/rate-limit gracefully!
                            if (tag.isBlank()) throw err
                        }
                    }

                    if (tag.isBlank()) {
                        throw IllegalStateException("Tidak dapat terhubung ke GitHub Releases.")
                    }
                    Triple(tag, apkUrl, notes)
                }
            }
            result.onSuccess { (latestTag, downloadUrl, notes) ->
                if (SessionBackupCodec.isNewerVersion(latestTag, currentVersion)) {
                    val previewNotes = notes.lines().filter { it.isNotBlank() }.take(5).joinToString("\n")
                    val msg = buildString {
                        append("Versi terbaru $latestTag tersedia (terpasang v$currentVersion).")
                        if (previewNotes.isNotBlank()) {
                            append("\n\n")
                            append(previewNotes.take(420))
                        }
                    }
                    showConfirmSheet(
                        iconRes = R.drawable.ic_lontar_mark,
                        title = "Pembaruan Lontar $latestTag",
                        message = msg,
                        confirmLabel = "Unduh APK",
                        destructive = false
                    ) {
                        launchingExternalIntent = true
                        runCatching {
                            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(downloadUrl)))
                        }
                    }
                } else {
                    showFloatingNotice("Lontar sudah versi terbaru (v$currentVersion).")
                }
            }.onFailure { err ->
                showFloatingNotice("Gagal cek pembaruan: ${err.localizedMessage}", isError = true)
            }
        }
    }

    private fun copyToClipboard(label: String, text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    private fun sendGenerationDoneNotification() {
        val modelLabel = viewModel.storedConfig.value?.activeModelId() ?: "Lontar"
        com.crootagent.mobile.ui.LontarNotifier.notifyGenerationDone(this, binding.root, modelLabel)
    }

    companion object {
        private const val PREFS_UI = "lontar_ui_prefs"
        private const val KEY_FILE_PERM_ACK = "file_perm_acknowledged"
        private const val KEY_BIOMETRIC_LOCK = "biometric_lock_enabled"
        private const val KEY_NOTIFY_ON_COMPLETE = "notify_on_complete"
    }
}
