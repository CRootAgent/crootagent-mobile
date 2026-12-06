package com.crootagent.mobile.ui.adapter

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.crootagent.mobile.R
import com.crootagent.mobile.data.i18n.LontarLanguage
import com.crootagent.mobile.databinding.ItemLanguageRowBinding

class LanguageAdapter(
    private val languages: List<LontarLanguage>,
    private val activeCode: String,
    private val onPick: (LontarLanguage) -> Unit
) : RecyclerView.Adapter<LanguageAdapter.LangViewHolder>() {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): LangViewHolder {
        val binding = ItemLanguageRowBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return LangViewHolder(binding)
    }

    override fun getItemCount(): Int = languages.size

    override fun onBindViewHolder(holder: LangViewHolder, position: Int) {
        holder.bind(languages[position])
    }

    inner class LangViewHolder(private val binding: ItemLanguageRowBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(lang: LontarLanguage) {
            val selected = lang.code == activeCode
            val ctx = binding.root.context
            binding.langRowRoot.setBackgroundResource(
                if (selected) R.drawable.bg_m3_tonal_card else R.drawable.bg_m3_card
            )
            binding.tvLangCodePill.text = lang.code.uppercase()
            binding.tvLangNative.text = lang.nativeName
            binding.tvLangNative.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    if (selected) R.color.on_primary_container else R.color.text_primary
                )
            )
            binding.tvLangEnglish.text = lang.menuLabel
            binding.ivLangCheck.visibility = if (selected) View.VISIBLE else View.GONE
            binding.langRowRoot.setOnClickListener { onPick(lang) }
        }
    }
}
