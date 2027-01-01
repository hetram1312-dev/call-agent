package com.janseva.aicaller

import android.content.res.ColorStateList
import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.janseva.aicaller.databinding.ItemContactBinding

class ContactAdapter(
    items: List<ContactItem>,
    private val onCallNow: (ContactItem) -> Unit,
    private val onFollowUp: (ContactItem) -> Unit,
    private val onToggleSkip: (ContactItem) -> Unit,
    private val onToggleDnd: (ContactItem) -> Unit,
    private val onPreviewGemini: (ContactItem) -> Unit,
    private val onDelete: (ContactItem) -> Unit
) : RecyclerView.Adapter<ContactAdapter.VH>() {

    private val displayed = items.toMutableList()

    fun submitList(newItems: List<ContactItem>) {
        displayed.clear()
        displayed.addAll(newItems)
        notifyDataSetChanged()
    }

    inner class VH(val binding: ItemContactBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemContactBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(binding)
    }

    override fun getItemCount(): Int = displayed.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = displayed[position]
        with(holder.binding) {
            tvAvatar.text = item.name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "C"
            tvName.text = item.name
            tvPhone.text = item.phone
            if (item.notes.isNotBlank()) {
                tvNotes.text = item.notes
                tvNotes.visibility = View.VISIBLE
            } else {
                tvNotes.visibility = View.GONE
            }

            tvStatus.text = item.status.name
            val badgeColor = when (item.status) {
                CallStatus.PENDING -> Color.parseColor("#334155")
                CallStatus.CALLING -> Color.parseColor("#0284C7")
                CallStatus.DONE -> Color.parseColor("#16A34A")
                CallStatus.SKIPPED -> Color.parseColor("#CA8A04")
                CallStatus.DND -> Color.parseColor("#DC2626")
                CallStatus.FAILED -> Color.parseColor("#B91C1C")
            }
            tvStatus.backgroundTintList = ColorStateList.valueOf(badgeColor)

            // Follow-Up / Interest badge
            if (item.interest != InterestStatus.UNKNOWN || item.visitDate.isNotBlank()) {
                val label = when (item.interest) {
                    InterestStatus.INTERESTED -> "INTERESTED"
                    InterestStatus.CALLBACK -> "CALLBACK"
                    InterestStatus.NOT_INTERESTED -> "NOT INT."
                    InterestStatus.UNKNOWN -> "FOLLOW-UP"
                }
                val datePart = if (item.visitDate.isNotBlank()) " • ${item.visitDate}" else ""
                tvInterestBadge.text = "$label$datePart"
                val intColor = when (item.interest) {
                    InterestStatus.INTERESTED -> Color.parseColor("#15803D")
                    InterestStatus.CALLBACK -> Color.parseColor("#B45309")
                    InterestStatus.NOT_INTERESTED -> Color.parseColor("#B91C1C")
                    InterestStatus.UNKNOWN -> Color.parseColor("#334155")
                }
                tvInterestBadge.backgroundTintList = ColorStateList.valueOf(intColor)
                tvInterestBadge.visibility = View.VISIBLE
            } else {
                tvInterestBadge.visibility = View.GONE
            }

            val detailLine = when {
                item.followUpNote.isNotBlank() -> "Note: ${item.followUpNote}"
                item.lastReply.isNotBlank() -> "Reply: ${item.lastReply}"
                else -> ""
            }
            if (detailLine.isNotBlank()) {
                tvFollowUpNote.text = detailLine
                tvFollowUpNote.visibility = View.VISIBLE
            } else {
                tvFollowUpNote.visibility = View.GONE
            }

            if (item.aiScript.isNotBlank()) {
                tvScript.text = item.aiScript
                tvScript.visibility = View.VISIBLE
            } else if (item.lastError.isNotBlank()) {
                tvScript.text = "Error: ${item.lastError}"
                tvScript.visibility = View.VISIBLE
            } else {
                tvScript.text = ""
                tvScript.visibility = View.GONE
            }

            btnCallItem.setOnClickListener { onCallNow(item) }
            btnFollowUpItem.setOnClickListener { onFollowUp(item) }
            btnGeminiItem.setOnClickListener { onPreviewGemini(item) }
            btnSkipItem.text = if (item.status == CallStatus.SKIPPED) "Undo" else "Skip"
            btnSkipItem.setOnClickListener { onToggleSkip(item) }
            btnDndItem.text = if (item.status == CallStatus.DND) "Un-DND" else "DND"
            btnDndItem.setOnClickListener { onToggleDnd(item) }
            btnDeleteItem.setOnClickListener { onDelete(item) }
        }
    }
}
