package com.crootagent.mobile.ui.adapter

import android.content.Context
import android.content.res.ColorStateList
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.crootagent.mobile.R
import com.crootagent.mobile.data.i18n.LontarI18n
import com.crootagent.mobile.data.model.ChatMessage
import com.crootagent.mobile.databinding.ItemChatMessageBinding
import com.crootagent.mobile.ui.markdown.MarkdownSpannableFormatter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ChatAdapter(
    private val onCopyMessage: (ChatMessage) -> Unit = {},
    private val onEditMessage: (ChatMessage) -> Unit = {},
    private val onRegenerateMessage: (ChatMessage) -> Unit = {},
    private val onDeleteMessage: (ChatMessage) -> Unit = {}
) : ListAdapter<ChatMessage, ChatAdapter.ChatViewHolder>(DiffCallback) {

    fun resetAnimationState() {
        lastAnimatedPosition = -1
    }

    private val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
    private var languageCode: String = "id"
    private val expandedThinkingIds = mutableSetOf<String>()

    private var cachedIsNight: Boolean = true
    private var cachedMaxWidthPx: Int = 0
    private var cachedPrimary: Int = 0
    private var cachedOnPrimaryInk: Int = 0
    private var cachedTextPrimary: Int = 0
    private var cachedTextSecondary: Int = 0
    private var cachedCardBg: Int = 0
    private var cachedCardBorder: Int = 0
    private var cachedInputBg: Int = 0
    private var cachedAccentRust: Int = 0
    private var hasPalette: Boolean = false
    private var lastAnimatedPosition: Int = -1
    private val calmInterpolator = android.view.animation.PathInterpolator(0.22f, 1f, 0.36f, 1f)

    fun applyPalette(themedContext: Context, isNightMode: Boolean) {
        cachedIsNight = isNightMode
        cachedMaxWidthPx = (themedContext.resources.displayMetrics.widthPixels * 0.82f).toInt()
        cachedPrimary = ContextCompat.getColor(themedContext, R.color.primary)
        cachedOnPrimaryInk = ContextCompat.getColor(themedContext, R.color.on_primary_ink)
        cachedTextPrimary = ContextCompat.getColor(themedContext, R.color.text_primary)
        cachedTextSecondary = ContextCompat.getColor(themedContext, R.color.text_secondary)
        cachedCardBg = ContextCompat.getColor(themedContext, R.color.bg_card)
        cachedCardBorder = ContextCompat.getColor(themedContext, R.color.border)
        cachedInputBg = ContextCompat.getColor(themedContext, R.color.bg_input)
        cachedAccentRust = ContextCompat.getColor(themedContext, R.color.accent_rust)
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

        fun bind(message: ChatMessage) {
            if (!hasPalette) {
                val ctx = binding.root.context
                val isNight = (ctx.resources.configuration.uiMode and
                    android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                    android.content.res.Configuration.UI_MODE_NIGHT_YES
                applyPalette(ctx, isNight)
            }

            val pos = adapterPosition
            if (pos != RecyclerView.NO_POSITION && pos > lastAnimatedPosition) {
                lastAnimatedPosition = pos
                binding.root.alpha = 0f
                binding.root.translationY = 18f
                binding.root.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(300L)
                    .setInterpolator(calmInterpolator)
                    .start()
            } else {
                binding.root.alpha = 1f
                binding.root.translationY = 0f
            }

            if (binding.tvMessageContent.maxWidth != cachedMaxWidthPx) {
                binding.tvMessageContent.maxWidth = cachedMaxWidthPx
                binding.tvThinkingBody.maxWidth = cachedMaxWidthPx
            }

            val isUser = message.role.equals("user", ignoreCase = true)
            if (boundIsUser != isUser || boundPaletteNight != cachedIsNight) {
                boundIsUser = isUser
                boundPaletteNight = cachedIsNight
                val parentLayout = binding.root as? LinearLayout
                if (isUser) {
                    parentLayout?.gravity = Gravity.END
                    binding.bubbleContainer.setBackgroundResource(R.drawable.bg_chat_user)
                    binding.bubbleContainer.backgroundTintList = ColorStateList.valueOf(cachedPrimary)
                    binding.tvRole.text = LontarI18n.tr(languageCode, "role_you")
                    binding.tvRole.setTextColor(cachedOnPrimaryInk)
                    binding.tvModel.visibility = View.GONE
                    binding.tvFailoverBadge.visibility = View.GONE
                    binding.tvTokenUsage.setTextColor(cachedOnPrimaryInk)
                    binding.tvMessageContent.setTextColor(cachedOnPrimaryInk)
                    binding.tvTimestamp.setTextColor(cachedOnPrimaryInk)
                    binding.btnCopyMessage.setTextColor(cachedOnPrimaryInk)
                } else {
                    parentLayout?.gravity = Gravity.START
                    binding.bubbleContainer.setBackgroundResource(R.drawable.bg_chat_assistant)
                    binding.bubbleContainer.backgroundTintList = ColorStateList.valueOf(cachedCardBg)
                    binding.tvRole.text = "Lontar"
                    binding.tvRole.setTextColor(cachedPrimary)
                    binding.tvModel.setTextColor(cachedTextSecondary)
                    binding.tvFailoverBadge.setBackgroundColor(cachedInputBg)
                    binding.tvFailoverBadge.setTextColor(cachedAccentRust)
                    binding.btnToggleThinking.setBackgroundColor(cachedInputBg)
                    binding.btnToggleThinking.setTextColor(cachedTextSecondary)
                    binding.tvThinkingBody.setBackgroundColor(cachedInputBg)
                    binding.tvThinkingBody.setTextColor(cachedTextSecondary)
                    binding.tvTokenUsage.setTextColor(cachedTextSecondary)
                    binding.tvMessageContent.setTextColor(cachedTextPrimary)
                    binding.tvTimestamp.setTextColor(cachedTextSecondary)
                    binding.btnCopyMessage.setTextColor(cachedPrimary)
                }
            }

            binding.tvTimestamp.text = timeFormat.format(Date(message.timestamp))
            binding.btnCopyMessage.text = LontarI18n.tr(languageCode, "btn_copy")
            binding.btnPrimaryMessageAction.setTextColor(
                if (isUser) cachedOnPrimaryInk else cachedTextSecondary
            )
            binding.btnDeleteMessage.setTextColor(
                if (isUser) cachedOnPrimaryInk else cachedTextSecondary
            )
            bindStreamUpdate(message)
        }

        fun bindStreamUpdate(message: ChatMessage) {
            val isUser = message.role.equals("user", ignoreCase = true)

            if (!isUser) {
                binding.tvModel.visibility = if (!message.model.isNullOrEmpty()) View.VISIBLE else View.GONE
                binding.tvModel.text = message.model?.let { "($it)" } ?: ""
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

            binding.tvMessageContent.text = when {
                message.content.isBlank() && !isUser -> "Menyiapkan jawaban..."
                isUser || message.isStreaming -> message.content
                else -> MarkdownSpannableFormatter.format(message.content, false, cachedIsNight)
            }
            binding.bubbleContainer.setOnLongClickListener {
                onCopyMessage(message)
                true
            }
            binding.btnCopyMessage.setOnClickListener { onCopyMessage(message) }
            if (message.isStreaming || message.model == "lontar-locked") {
                binding.btnPrimaryMessageAction.visibility = View.GONE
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
