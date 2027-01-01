package com.janseva.aicaller

import android.graphics.Color
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.janseva.aicaller.databinding.ItemContactBinding

class ContactAdapter(
    private val items: MutableList<ContactItem>,
    private val onCallNow: (ContactItem) -> Unit,
    private val onToggleSkip: (ContactItem) -> Unit,
    private val onToggleDnd: (ContactItem) -> Unit,
    private val onPreviewGemini: (ContactItem) -> Unit
) : RecyclerView.Adapter<ContactAdapter.VH>() {

    inner class VH(val binding: ItemContactBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemContactBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(binding)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        with(holder.binding) {
            tvName.text = item.name
            tvPhone.text = item.phone
            tvNotes.text = item.notes.ifBlank { "No notes" }
            tvStatus.text = item.status.name

            val badgeColor = when (item.status) {
                CallStatus.PENDING -> Color.parseColor("#334155")
                CallStatus.CALLING -> Color.parseColor("#0284C7")
                CallStatus.DONE -> Color.parseColor("#16A34A")
                CallStatus.SKIPPED -> Color.parseColor("#CA8A04")
                CallStatus.DND -> Color.parseColor("#DC2626")
                CallStatus.FAILED -> Color.parseColor("#B91C1C")
            }
            tvStatus.setBackgroundColor(badgeColor)

            if (item.aiScript.isNotBlank()) {
                tvScript.text = item.aiScript
            } else if (item.lastError.isNotBlank()) {
                tvScript.text = "Error: ${item.lastError}"
            } else {
                tvScript.text = ""
            }

            btnCallItem.setOnClickListener { onCallNow(item) }
            btnGeminiItem.setOnClickListener { onPreviewGemini(item) }
            btnSkipItem.text = if (item.status == CallStatus.SKIPPED) "Undo" else "Skip"
            btnSkipItem.setOnClickListener { onToggleSkip(item) }
            btnDndItem.text = if (item.status == CallStatus.DND) "Un-DND" else "DND"
            btnDndItem.setOnClickListener { onToggleDnd(item) }
        }
    }
}
