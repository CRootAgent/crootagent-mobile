package com.crootagent.mobile.ui.adapter

import android.content.Context
import android.view.LayoutInflater
import android.view.Menu
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.widget.PopupMenu
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.crootagent.mobile.R
import com.crootagent.mobile.data.i18n.LontarI18n
import com.crootagent.mobile.data.model.ChatSession
import com.crootagent.mobile.databinding.ItemSessionRowBinding

class SessionAdapter(
    private val onSelect: (ChatSession) -> Unit,
    private val onTogglePin: (ChatSession) -> Unit,
    private val onRename: (ChatSession) -> Unit,
    private val onDelete: (ChatSession) -> Unit
) : ListAdapter<ChatSession, SessionAdapter.SessionViewHolder>(DiffCallback) {

    private var activeId: String = ""
    private var themedCtx: Context? = null

    fun applyPalette(context: Context) {
        themedCtx = context
        if (itemCount > 0) notifyItemRangeChanged(0, itemCount)
    }

    fun setActiveSessionId(id: String) {
        if (activeId == id) return
        activeId = id
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): SessionViewHolder {
        val binding = ItemSessionRowBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return SessionViewHolder(binding)
    }

    override fun onBindViewHolder(holder: SessionViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class SessionViewHolder(private val binding: ItemSessionRowBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(session: ChatSession) {
            val isActive = session.id == activeId
            val ctx = themedCtx ?: binding.root.context
            binding.sessionRowRoot.background = ContextCompat.getDrawable(
                ctx,
                if (isActive) R.drawable.bg_m3_tonal_card else R.drawable.bg_m3_card
            )
            binding.sessionActiveDot.visibility = if (isActive) View.VISIBLE else View.GONE
            binding.tvSessionPinBadge.visibility = if (session.isPinned) View.VISIBLE else View.GONE
            binding.tvSessionPinBadge.setTextColor(ContextCompat.getColor(ctx, R.color.primary))
            binding.tvSessionTitle.text = session.title
            binding.tvSessionTitle.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    if (isActive) R.color.on_primary_container else R.color.text_primary
                )
            )
            val metaColor = ContextCompat.getColor(ctx, R.color.text_secondary)
            binding.tvSessionMeta.setTextColor(metaColor)
            val realMsgCount = session.messages.count { !it.isUiNotice }
            val prov = session.providerId.ifBlank { "lontar" }
            binding.tvSessionMeta.text = "$realMsgCount pesan · $prov"

            val langCode = LontarI18n.resolveSystemLanguage(ctx.resources.configuration)
            binding.btnSessionMore.imageTintList = android.content.res.ColorStateList.valueOf(metaColor)
            binding.btnSessionMore.contentDescription = LontarI18n.tr(langCode, "session_options")
            binding.sessionRowRoot.setOnClickListener { onSelect(session) }
            val openMenu: (View) -> Unit = { anchor ->
                val popup = PopupMenu(ctx, anchor)
                popup.menu.add(
                    Menu.NONE,
                    MENU_PIN,
                    0,
                    LontarI18n.tr(langCode, if (session.isPinned) "menu_unpin" else "menu_pin")
                )
                popup.menu.add(Menu.NONE, MENU_RENAME, 1, LontarI18n.tr(langCode, "menu_rename"))
                if (itemCount > 1) {
                    popup.menu.add(Menu.NONE, MENU_DELETE, 2, LontarI18n.tr(langCode, "menu_delete"))
                }
                popup.setOnMenuItemClickListener { item ->
                    when (item.itemId) {
                        MENU_PIN -> {
                            onTogglePin(session)
                            true
                        }
                        MENU_RENAME -> {
                            onRename(session)
                            true
                        }
                        MENU_DELETE -> {
                            onDelete(session)
                            true
                        }
                        else -> false
                    }
                }
                popup.show()
            }
            binding.btnSessionMore.setOnClickListener(openMenu)
            binding.sessionRowRoot.setOnLongClickListener {
                openMenu(binding.btnSessionMore)
                true
            }
        }
    }

    companion object {
        private const val MENU_PIN = 1
        private const val MENU_RENAME = 2
        private const val MENU_DELETE = 3

        private val DiffCallback = object : DiffUtil.ItemCallback<ChatSession>() {
            override fun areItemsTheSame(oldItem: ChatSession, newItem: ChatSession): Boolean {
                return oldItem.id == newItem.id
            }

            override fun areContentsTheSame(oldItem: ChatSession, newItem: ChatSession): Boolean {
                return oldItem == newItem
            }
        }
    }
}
