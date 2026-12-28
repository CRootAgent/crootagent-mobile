package com.crootagent.mobile.ui.adapter

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.method.LinkMovementMethod
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TableLayout
import android.widget.TableRow
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.crootagent.mobile.R
import com.crootagent.mobile.data.i18n.LontarI18n
import com.crootagent.mobile.data.model.ChatMessage
import com.crootagent.mobile.databinding.ItemChatMessageBinding
import com.crootagent.mobile.ui.markdown.MarkdownBlock
import com.crootagent.mobile.ui.markdown.MarkdownBlockParser
import com.crootagent.mobile.ui.markdown.MarkdownSpannableFormatter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ChatAdapter(
    private val onCopyMessage: (ChatMessage) -> Unit = {},
    private val onCopyCodeBlock: (String, String) -> Unit = { _, _ -> },
    private val onEditMessage: (ChatMessage) -> Unit = {},
    private val onRegenerateMessage: (ChatMessage) -> Unit = {},
    private val onDeleteMessage: (ChatMessage) -> Unit = {},
    private val onSpeakMessage: (ChatMessage) -> Unit = {}
) : ListAdapter<ChatMessage, ChatAdapter.ChatViewHolder>(DiffCallback) {

    fun resetAnimationState() {
        lastAnimatedPosition = -1
    }

    private val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
    private var languageCode: String = "id"
    private val expandedThinkingIds = mutableSetOf<String>()
    private var speakingMessageId: String? = null

    fun setSpeakingMessageId(id: String?) {
        if (speakingMessageId == id) return
        speakingMessageId = id
        if (itemCount > 0) notifyItemRangeChanged(0, itemCount, PAYLOAD_STREAM)
    }

    private var cachedIsNight: Boolean = false
    private var cachedUserMaxWidthPx: Int = 0
    private var cachedAssistantWidthPx: Int = 0
    private var cachedPrimary: Int = 0
    private var cachedTextPrimary: Int = 0
    private var cachedTextSecondary: Int = 0
    private var cachedControlBorder: Int = 0
    private var cachedAccentRust: Int = 0
    private var cachedDisplayTypeface: Typeface? = null
    private var cachedBodyTypeface: Typeface? = null
    private var cachedMonoTypeface: Typeface? = null
    private var hasPalette: Boolean = false
    private var lastAnimatedPosition: Int = -1
    private val calmInterpolator = android.view.animation.PathInterpolator(0.23f, 1f, 0.32f, 1f)

    fun applyPalette(themedContext: Context, isNightMode: Boolean) {
        cachedIsNight = isNightMode
        val screenWidth = themedContext.resources.displayMetrics.widthPixels
        cachedUserMaxWidthPx = (screenWidth * 0.84f).toInt()
        cachedAssistantWidthPx = (screenWidth * 0.92f).toInt()
        cachedPrimary = ContextCompat.getColor(themedContext, R.color.primary)
        cachedTextPrimary = ContextCompat.getColor(themedContext, R.color.text_primary)
        cachedTextSecondary = ContextCompat.getColor(themedContext, R.color.text_secondary)
        cachedControlBorder = ContextCompat.getColor(themedContext, R.color.slate_700)
        cachedAccentRust = ContextCompat.getColor(themedContext, R.color.accent_rust)
        cachedDisplayTypeface = runCatching { ResourcesCompat.getFont(themedContext, R.font.lontar_display) }.getOrNull()
        cachedBodyTypeface = runCatching { ResourcesCompat.getFont(themedContext, R.font.lontar_body) }.getOrNull()
        cachedMonoTypeface = runCatching { ResourcesCompat.getFont(themedContext, R.font.lontar_mono) }.getOrNull()
        hasPalette = true
        if (itemCount > 0) notifyItemRangeChanged(0, itemCount)
    }

    fun setLanguageCode(code: String) {
        languageCode = LontarI18n.normalizeCode(code)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ChatViewHolder {
        val binding = ItemChatMessageBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ChatViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ChatViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    override fun onBindViewHolder(
        holder: ChatViewHolder,
        position: Int,
        payloads: MutableList<Any>
    ) {
        if (payloads.contains(PAYLOAD_STREAM)) {
            holder.bindStreamUpdate(getItem(position))
        } else {
            holder.bind(getItem(position))
        }
    }

    inner class ChatViewHolder(private val binding: ItemChatMessageBinding) :
        RecyclerView.ViewHolder(binding.root) {

        private var boundIsUser: Boolean? = null
        private var boundPaletteNight: Boolean? = null
        private var boundRichBlocksKey: String? = null

        private fun dp(ctx: Context, value: Float): Int {
            return TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                value,
                ctx.resources.displayMetrics
            ).toInt()
        }

        private fun makeSlabBg(fillColor: Int, strokeColor: Int, radiusPx: Float): GradientDrawable {
            return GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = radiusPx
                setColor(fillColor)
                setStroke(1, strokeColor)
            }
        }

        private fun renderRichBlocks(message: ChatMessage) {
            val renderKey = "${cachedIsNight}:${languageCode}:${message.content.hashCode()}:${message.content.length}"
            if (boundRichBlocksKey == renderKey && binding.llMessageBlocks.childCount > 0) {
                return
            }
            boundRichBlocksKey = renderKey
            val container = binding.llMessageBlocks
            val ctx = container.context
            container.removeAllViews()

            // Synced with Naskah Lontar Siang & Jelaga Kemiri
            val codeBg = if (cachedIsNight) 0xFF100C08.toInt() else 0xFFEFE4CE.toInt()
            val headerBg = if (cachedIsNight) 0xFF1E1710.toInt() else 0xFFE7D9BE.toInt()
            val altRowBg = if (cachedIsNight) 0xFF281F16.toInt() else 0xFFFAF4E8.toInt()
            val radiusPx = dp(ctx, 4f).toFloat()
            val gapPx = dp(ctx, 10f)
            val monoTf = cachedMonoTypeface ?: Typeface.MONOSPACE
            val bodyTf = cachedBodyTypeface
            val blocks = MarkdownBlockParser.parse(message.content)

            blocks.forEachIndexed { idx, block ->
                val topMargin = if (idx == 0) 0 else gapPx
                when (block) {
                    is MarkdownBlock.ProseBlock -> {
                        val tv = TextView(ctx).apply {
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            ).apply { this.topMargin = topMargin }
                            if (bodyTf != null) typeface = bodyTf
                            setTextColor(cachedTextPrimary)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                            setLineSpacing(dp(ctx, 4f).toFloat(), 1f)
                            setTextIsSelectable(true)
                            linksClickable = true
                            movementMethod = LinkMovementMethod.getInstance()
                            text = MarkdownSpannableFormatter.format(block.text, false, cachedIsNight)
                        }
                        container.addView(tv)
                    }

                    is MarkdownBlock.CodeBlock -> {
                        val card = LinearLayout(ctx).apply {
                            orientation = LinearLayout.VERTICAL
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            ).apply { this.topMargin = topMargin }
                            background = makeSlabBg(codeBg, cachedControlBorder, radiusPx)
                            clipToOutline = true
                        }

                        val header = LinearLayout(ctx).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setBackgroundColor(headerBg)
                            setPadding(dp(ctx, 10f), dp(ctx, 6f), dp(ctx, 10f), dp(ctx, 6f))
                        }

                        val tvLang = TextView(ctx).apply {
                            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                            text = block.lang.lowercase(Locale.US)
                            typeface = monoTf
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                            setTextColor(cachedTextSecondary)
                        }

                        val btnCopy = TextView(ctx).apply {
                            text = LontarI18n.tr(languageCode, "btn_copy")
                            typeface = Typeface.create(monoTf, Typeface.BOLD)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                            setTextColor(cachedPrimary)
                            minHeight = dp(ctx, 36f)
                            gravity = Gravity.CENTER
                            setPadding(dp(ctx, 10f), dp(ctx, 4f), dp(ctx, 10f), dp(ctx, 4f))
                            setOnClickListener { onCopyCodeBlock(block.lang, block.code) }
                        }

                        header.addView(tvLang)
                        header.addView(btnCopy)
                        card.addView(header)

                        val hScroll = HorizontalScrollView(ctx).apply {
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            )
                            isHorizontalScrollBarEnabled = true
                        }

                        val tvCode = TextView(ctx).apply {
                            setPadding(dp(ctx, 12f), dp(ctx, 10f), dp(ctx, 12f), dp(ctx, 12f))
                            typeface = monoTf
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                            setLineSpacing(dp(ctx, 3f).toFloat(), 1f)
                            setHorizontallyScrolling(true)
                            setTextIsSelectable(true)
                            text = MarkdownSpannableFormatter.formatCode(block.code, block.lang, cachedIsNight)
                        }
                        hScroll.addView(tvCode)
                        card.addView(hScroll)
                        container.addView(card)
                    }

                    is MarkdownBlock.TableBlock -> {
                        val card = LinearLayout(ctx).apply {
                            orientation = LinearLayout.VERTICAL
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            ).apply { this.topMargin = topMargin }
                            background = makeSlabBg(codeBg, cachedControlBorder, radiusPx)
                            clipToOutline = true
                        }

                        val hScroll = HorizontalScrollView(ctx).apply {
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            )
                            isHorizontalScrollBarEnabled = true
                        }

                        val table = TableLayout(ctx).apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT
                            )
                        }

                        val cellPadH = dp(ctx, 10f)
                        val cellPadV = dp(ctx, 7f)
                        val colCount = maxOf(
                            block.headers.size,
                            block.rows.maxOfOrNull { it.size } ?: 0
                        ).coerceAtLeast(1)

                        val headerRow = TableRow(ctx).apply {
                            setBackgroundColor(headerBg)
                        }
                        for (c in 0 until colCount) {
                            val cellText = block.headers.getOrElse(c) { "" }
                            val tv = TextView(ctx).apply {
                                setPadding(cellPadH, cellPadV, cellPadH, cellPadV)
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                                setTypeface(bodyTf, Typeface.BOLD)
                                setTextColor(cachedPrimary)
                                setTextIsSelectable(true)
                                text = MarkdownSpannableFormatter.format(cellText, false, cachedIsNight)
                            }
                            headerRow.addView(tv)
                        }
                        table.addView(headerRow)

                        block.rows.forEachIndexed { rIdx, rowCells ->
                            val tr = TableRow(ctx).apply {
                                if (rIdx % 2 == 1) setBackgroundColor(altRowBg)
                            }
                            for (c in 0 until colCount) {
                                val cellText = rowCells.getOrElse(c) { "" }
                                val tv = TextView(ctx).apply {
                                    setPadding(cellPadH, cellPadV, cellPadH, cellPadV)
                                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                                    if (bodyTf != null) typeface = bodyTf
                                    setTextColor(cachedTextPrimary)
                                    setTextIsSelectable(true)
                                    linksClickable = true
                                    movementMethod = LinkMovementMethod.getInstance()
                                    text = MarkdownSpannableFormatter.format(cellText, false, cachedIsNight)
                                }
                                tr.addView(tv)
                            }
                            table.addView(tr)
                        }

                        hScroll.addView(table)
                        card.addView(hScroll)
                        container.addView(card)
                    }
                }
            }
        }

        fun bind(message: ChatMessage) {
            val ctx = binding.root.context
            if (!hasPalette) {
                val isNight = (ctx.resources.configuration.uiMode and
                    android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                    android.content.res.Configuration.UI_MODE_NIGHT_YES
                applyPalette(ctx, isNight)
            }

            val pos = adapterPosition
            if (pos != RecyclerView.NO_POSITION && pos > lastAnimatedPosition) {
                lastAnimatedPosition = pos
                binding.root.alpha = 0f
                binding.root.translationY = 12f
                binding.root.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(220L)
                    .setInterpolator(calmInterpolator)
                    .start()
            } else {
                binding.root.alpha = 1f
                binding.root.translationY = 0f
            }

            binding.tvMessageContent.movementMethod = LinkMovementMethod.getInstance()

            val isUser = message.role.equals("user", ignoreCase = true)
            if (boundIsUser != isUser || boundPaletteNight != cachedIsNight) {
                boundIsUser = isUser
                boundPaletteNight = cachedIsNight
                boundRichBlocksKey = null
                val parentLayout = binding.root as? LinearLayout
                val lp = binding.bubbleContainer.layoutParams as? LinearLayout.LayoutParams
                if (isUser) {
                    // User message: right-aligned framed bilah lontar plate
                    parentLayout?.gravity = Gravity.END
                    lp?.width = LinearLayout.LayoutParams.WRAP_CONTENT
                    lp?.topMargin = dp(ctx, 6f)
                    lp?.bottomMargin = dp(ctx, 2f)
                    binding.bubbleContainer.layoutParams = lp
                    binding.bubbleContainer.setPadding(dp(ctx, 14f), dp(ctx, 10f), dp(ctx, 14f), dp(ctx, 8f))
                    binding.bubbleContainer.background = ContextCompat.getDrawable(ctx, R.drawable.bg_chat_user)
                    binding.bubbleContainer.backgroundTintList = null
                    binding.viewMsgCordDot.background = ContextCompat.getDrawable(ctx, R.drawable.bg_cord_hole)
                    binding.tvRole.text = LontarI18n.tr(languageCode, "role_you")
                    binding.tvRole.setTypeface(cachedBodyTypeface, Typeface.BOLD)
                    binding.tvRole.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    binding.tvRole.setTextColor(cachedTextPrimary)
                    binding.tvModel.visibility = View.GONE
                    binding.tvFailoverBadge.visibility = View.GONE
                    binding.tvMessageContent.maxWidth = cachedUserMaxWidthPx
                    binding.tvMessageContent.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    binding.tvMessageContent.setTextColor(cachedTextPrimary)
                    binding.tvTokenUsage.setTextColor(cachedTextSecondary)
                    binding.tvTimestamp.setTextColor(cachedTextSecondary)
                    binding.btnCopyMessage.setTextColor(cachedPrimary)
                } else {
                    // Assistant message: full-width editorial manuscript sheet directly on canvas
                    parentLayout?.gravity = Gravity.START
                    lp?.width = LinearLayout.LayoutParams.MATCH_PARENT
                    lp?.topMargin = dp(ctx, 2f)
                    lp?.bottomMargin = dp(ctx, 4f)
                    binding.bubbleContainer.layoutParams = lp
                    binding.bubbleContainer.setPadding(dp(ctx, 4f), dp(ctx, 10f), dp(ctx, 4f), dp(ctx, 14f))
                    binding.bubbleContainer.background = ContextCompat.getDrawable(ctx, R.drawable.bg_chat_assistant)
                    binding.bubbleContainer.backgroundTintList = null
                    binding.viewMsgCordDot.background = ContextCompat.getDrawable(ctx, R.drawable.bg_citation_circle)
                    binding.tvRole.text = "Lontar"
                    binding.tvRole.setTypeface(cachedDisplayTypeface, Typeface.BOLD)
                    binding.tvRole.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    binding.tvRole.setTextColor(cachedPrimary)
                    binding.tvModel.setTextColor(cachedTextSecondary)
                    binding.tvFailoverBadge.background = ContextCompat.getDrawable(ctx, R.drawable.bg_citation_badge)
                    binding.tvFailoverBadge.setTextColor(cachedAccentRust)
                    binding.btnToggleThinking.background = ContextCompat.getDrawable(ctx, R.drawable.bg_search_bar)
                    binding.btnToggleThinking.setTextColor(cachedTextSecondary)
                    binding.tvThinkingBody.background = ContextCompat.getDrawable(ctx, R.drawable.bg_m3_card)
                    binding.tvThinkingBody.setTextColor(cachedTextSecondary)
                    binding.tvMessageContent.maxWidth = cachedAssistantWidthPx
                    binding.tvThinkingBody.maxWidth = cachedAssistantWidthPx
                    binding.tvMessageContent.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    binding.tvMessageContent.setTextColor(cachedTextPrimary)
                    binding.tvTokenUsage.setTextColor(cachedTextSecondary)
                    binding.tvTimestamp.setTextColor(cachedTextSecondary)
                    binding.btnCopyMessage.setTextColor(cachedPrimary)
                }
            }

            binding.tvTimestamp.text = timeFormat.format(Date(message.timestamp))
            binding.btnCopyMessage.text = LontarI18n.tr(languageCode, "btn_copy")
            binding.btnPrimaryMessageAction.setTextColor(cachedTextSecondary)
            binding.btnDeleteMessage.setTextColor(cachedTextSecondary)
            bindStreamUpdate(message)
        }

        fun bindStreamUpdate(message: ChatMessage) {
            val isUser = message.role.equals("user", ignoreCase = true)

            if (!isUser) {
                binding.tvModel.visibility = if (!message.model.isNullOrEmpty()) View.VISIBLE else View.GONE
                binding.tvModel.text = message.model?.let { "[$it]" } ?: ""
                if (!message.failedOverFrom.isNullOrBlank()) {
                    binding.tvFailoverBadge.visibility = View.VISIBLE
                    binding.tvFailoverBadge.text = "failover dari ${message.failedOverFrom}"
                } else {
                    binding.tvFailoverBadge.visibility = View.GONE
                }
                val durPart = if (message.durationMs > 0L) {
                    val secs = message.durationMs / 1000.0
                    String.format(Locale.US, "%.1fs", secs)
                } else {
                    ""
                }
                if (message.totalTokens > 0) {
                    val estPrefix = if (message.isTokenEstimated) "~" else ""
                    val tokStr = "${estPrefix}${message.totalTokens} tok (↑${message.promptTokens} ↓${message.completionTokens})"
                    binding.tvTokenUsage.visibility = View.VISIBLE
                    binding.tvTokenUsage.text = if (durPart.isNotEmpty()) "$tokStr · $durPart" else tokStr
                } else if (durPart.isNotEmpty()) {
                    binding.tvTokenUsage.visibility = View.VISIBLE
                    binding.tvTokenUsage.text = durPart
                } else {
                    binding.tvTokenUsage.visibility = View.GONE
                }
            } else {
                binding.tvTokenUsage.visibility = View.GONE
            }

            if (!isUser && message.thinking.isNotBlank()) {
                val isExpanded = expandedThinkingIds.contains(message.id) || message.content.isBlank()
                binding.btnToggleThinking.visibility = View.VISIBLE
                binding.btnToggleThinking.text =
                    "${LontarI18n.tr(languageCode, "thinking_label")} (${if (isExpanded) "▾" else "▸"})"
                binding.tvThinkingBody.visibility = if (isExpanded) View.VISIBLE else View.GONE
                binding.tvThinkingBody.text = message.thinking
                binding.btnToggleThinking.setOnClickListener {
                    if (expandedThinkingIds.contains(message.id)) {
                        expandedThinkingIds.remove(message.id)
                    } else {
                        expandedThinkingIds.add(message.id)
                    }
                    val nowExpanded = expandedThinkingIds.contains(message.id)
                    binding.btnToggleThinking.text =
                        "${LontarI18n.tr(languageCode, "thinking_label")} (${if (nowExpanded) "▾" else "▸"})"
                    binding.tvThinkingBody.visibility = if (nowExpanded) View.VISIBLE else View.GONE
                }
            } else {
                binding.btnToggleThinking.visibility = View.GONE
                binding.tvThinkingBody.visibility = View.GONE
            }

            val useRichBlocks = !isUser &&
                !message.isStreaming &&
                message.content.isNotBlank() &&
                MarkdownBlockParser.hasStructuredBlocks(message.content)

            if (useRichBlocks) {
                binding.tvMessageContent.visibility = View.GONE
                binding.llMessageBlocks.visibility = View.VISIBLE
                renderRichBlocks(message)
            } else {
                binding.llMessageBlocks.visibility = View.GONE
                binding.tvMessageContent.visibility = View.VISIBLE
                binding.tvMessageContent.text = when {
                    message.content.isBlank() && !isUser -> "Menyiapkan jawaban..."
                    isUser || message.isStreaming -> message.content
                    else -> MarkdownSpannableFormatter.format(message.content, false, cachedIsNight)
                }
            }

            binding.bubbleContainer.setOnLongClickListener {
                onCopyMessage(message)
                true
            }
            binding.btnCopyMessage.setOnClickListener { onCopyMessage(message) }
            if (message.isStreaming || message.model == "lontar-locked") {
                binding.btnPrimaryMessageAction.visibility = View.GONE
                binding.btnSpeakMessage.visibility = View.GONE
                binding.btnDeleteMessage.visibility = View.GONE
            } else {
                binding.btnPrimaryMessageAction.visibility = View.VISIBLE
                binding.btnPrimaryMessageAction.text = if (isUser) {
                    LontarI18n.tr(languageCode, "btn_edit")
                } else {
                    LontarI18n.tr(languageCode, "btn_regenerate")
                }
                binding.btnPrimaryMessageAction.setOnClickListener {
                    if (isUser) onEditMessage(message) else onRegenerateMessage(message)
                }
                if (!isUser && message.content.isNotBlank()) {
                    val isSpeaking = speakingMessageId == message.id
                    binding.btnSpeakMessage.visibility = View.VISIBLE
                    binding.btnSpeakMessage.text = if (isSpeaking) "Henti" else "Baca"
                    binding.btnSpeakMessage.setTextColor(if (isSpeaking) cachedPrimary else cachedTextSecondary)
                    binding.btnSpeakMessage.setOnClickListener { onSpeakMessage(message) }
                } else {
                    binding.btnSpeakMessage.visibility = View.GONE
                }
                binding.btnDeleteMessage.visibility = View.VISIBLE
                binding.btnDeleteMessage.setOnClickListener { onDeleteMessage(message) }
            }
        }
    }

    companion object {
        private const val PAYLOAD_STREAM = "stream_delta"

        private val DiffCallback = object : DiffUtil.ItemCallback<ChatMessage>() {
            override fun areItemsTheSame(oldItem: ChatMessage, newItem: ChatMessage): Boolean {
                return oldItem.id == newItem.id
            }

            override fun areContentsTheSame(oldItem: ChatMessage, newItem: ChatMessage): Boolean {
                return oldItem == newItem
            }

            override fun getChangePayload(oldItem: ChatMessage, newItem: ChatMessage): Any? {
                return if (oldItem.role == newItem.role && oldItem.timestamp == newItem.timestamp) {
                    PAYLOAD_STREAM
                } else {
                    null
                }
            }
        }
    }
}
