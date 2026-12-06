package com.crootagent.mobile.ui.adapter

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.crootagent.mobile.R
import com.crootagent.mobile.databinding.ItemModelChoiceBinding

data class ModelChoiceUi(
    val group: String,
    val providerId: String,
    val modelId: String,
    val isActive: Boolean
)

class ModelChoiceAdapter(
    private val onPick: (ModelChoiceUi) -> Unit
) : RecyclerView.Adapter<ModelChoiceAdapter.ModelViewHolder>() {

    private var items: List<ModelChoiceUi> = emptyList()

    fun submitChoices(list: List<ModelChoiceUi>) {
        items = list
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ModelViewHolder {
        val binding = ItemModelChoiceBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ModelViewHolder(binding)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: ModelViewHolder, position: Int) {
        holder.bind(items[position])
    }

    inner class ModelViewHolder(private val binding: ItemModelChoiceBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(item: ModelChoiceUi) {
            val ctx = binding.root.context
            binding.modelItemRoot.setBackgroundResource(
                if (item.isActive) R.drawable.bg_m3_tonal_card else R.drawable.bg_m3_card
            )
            binding.tvModelName.text = item.modelId
            binding.tvModelName.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    if (item.isActive) R.color.on_primary_container else R.color.text_primary
                )
            )
            binding.tvModelMeta.text = "${item.providerId} · ${item.group}"
            binding.ivModelActiveCheck.visibility = if (item.isActive) View.VISIBLE else View.GONE
            binding.modelItemRoot.setOnClickListener { onPick(item) }
        }
    }
}
