//
// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0
//

package org.p26.nfcwallet.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.card.MaterialCardView
import org.p26.nfcwallet.R
import org.p26.nfcwallet.model.DoorCard
import org.p26.nfcwallet.util.HexUtils

/**
 * Clean Material 3 vertical list adapter for access cards on P26's 1:1 square display.
 */
class DoorCardListAdapter(
    private val onCardClicked: (DoorCard) -> Unit,
    private val onCardLongClicked: (DoorCard) -> Unit,
    private val onLogsClicked: (DoorCard) -> Unit,
    private val onEditClicked: (DoorCard) -> Unit,
) : RecyclerView.Adapter<DoorCardListAdapter.CardViewHolder>() {

    private var cards: List<DoorCard> = emptyList()
    private var activeCardId: Long? = null
    private var isPaused: Boolean = false

    init {
        setHasStableIds(true)
    }

    fun submitState(
        newCards: List<DoorCard>,
        newActiveId: Long?,
        paused: Boolean,
    ) {
        cards = newCards
        activeCardId = newActiveId
        isPaused = paused
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = cards.size

    override fun getItemId(position: Int): Long = cards[position].id

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CardViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_door_card, parent, false)
        return CardViewHolder(view)
    }

    override fun onBindViewHolder(holder: CardViewHolder, position: Int) {
        val card = cards[position]
        val isActive = card.id == activeCardId
        holder.bind(card, isActive = isActive, isPaused = isPaused)
    }

    inner class CardViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val cardRoot: MaterialCardView = itemView.findViewById(R.id.cardItemRoot)
        private val tvSlot: TextView = itemView.findViewById(R.id.tvItemSlot)
        private val tvName: TextView = itemView.findViewById(R.id.tvItemName)
        private val tvStatusBadge: TextView = itemView.findViewById(R.id.tvItemStatusBadge)
        private val tvMeta: TextView = itemView.findViewById(R.id.tvItemMeta)
        private val btnLogs: ImageButton = itemView.findViewById(R.id.btnItemLogs)
        private val btnEdit: ImageButton = itemView.findViewById(R.id.btnItemEdit)

        fun bind(card: DoorCard, isActive: Boolean, isPaused: Boolean) {
            val ctx = itemView.context
            val density = itemView.resources.displayMetrics.density

            val activeUnpaused = isActive && !isPaused
            val primaryColor = CardUiPalette.themeColor(cardRoot, androidx.appcompat.R.attr.colorPrimary)
            val onPrimaryColor = CardUiPalette.themeColor(cardRoot, com.google.android.material.R.attr.colorOnPrimary)
            val primaryContainer = CardUiPalette.themeColor(cardRoot, com.google.android.material.R.attr.colorPrimaryContainer)
            val onPrimaryContainer = CardUiPalette.themeColor(cardRoot, com.google.android.material.R.attr.colorOnPrimaryContainer)
            val surfaceContainer = CardUiPalette.themeColor(cardRoot, com.google.android.material.R.attr.colorSurfaceContainer)
            val surfaceContainerLow = CardUiPalette.themeColor(cardRoot, com.google.android.material.R.attr.colorSurfaceContainerLow)
            val surfaceHighest = CardUiPalette.themeColor(cardRoot, com.google.android.material.R.attr.colorSurfaceContainerHighest)
            val onSurfaceVariant = CardUiPalette.themeColor(cardRoot, com.google.android.material.R.attr.colorOnSurfaceVariant)
            val outlineVariant = CardUiPalette.themeColor(cardRoot, com.google.android.material.R.attr.colorOutlineVariant)

            // Card container border & background
            if (activeUnpaused) {
                cardRoot.setCardBackgroundColor(surfaceContainer)
                cardRoot.strokeColor = primaryColor
                cardRoot.strokeWidth = (1.5f * density).toInt().coerceAtLeast(2)
            } else {
                cardRoot.setCardBackgroundColor(surfaceContainerLow)
                cardRoot.strokeColor = outlineVariant
                cardRoot.strokeWidth = (1.0f * density).toInt().coerceAtLeast(1)
            }

            // Left slot badge (1..9)
            tvSlot.text = "${card.slotNumber}"
            if (activeUnpaused) {
                CardUiPalette.styleRoundedBadge(tvSlot, primaryColor, onPrimaryColor, cornerDp = 11f)
            } else {
                CardUiPalette.styleRoundedBadge(tvSlot, surfaceHighest, onSurfaceVariant, cornerDp = 11f)
            }

            // Title & status tag
            tvName.text = card.name
            when {
                activeUnpaused -> {
                    tvStatusBadge.visibility = View.VISIBLE
                    tvStatusBadge.text = ctx.getString(R.string.badge_active)
                    CardUiPalette.styleRoundedBadge(tvStatusBadge, primaryContainer, onPrimaryContainer, cornerDp = 6f)
                }
                isActive && isPaused -> {
                    tvStatusBadge.visibility = View.VISIBLE
                    tvStatusBadge.text = ctx.getString(R.string.badge_paused)
                    CardUiPalette.styleRoundedBadge(tvStatusBadge, surfaceHighest, onSurfaceVariant, cornerDp = 6f)
                }
                else -> {
                    tvStatusBadge.visibility = View.GONE
                }
            }

            // Clean metadata subtitle
            val formattedUid = try {
                HexUtils.formatColonHex(card.uidHex, spaced = false)
            } catch (_: IllegalArgumentException) {
                card.uidHex
            }
            val category = CardUiPalette.categoryShortLabel(ctx, card.category)
            val protocol = CardUiPalette.protocolChipLabel(ctx, card)
            val baseMeta = "$category · $formattedUid · $protocol"
            tvMeta.text = if (card.lastTapAtMs > 0L) {
                "$baseMeta · ${CardUiPalette.formatRelativeTapTime(ctx, card.lastTapAtMs)}"
            } else {
                baseMeta
            }

            cardRoot.setOnClickListener { onCardClicked(card) }
            cardRoot.setOnLongClickListener {
                onCardLongClicked(card)
                true
            }
            btnLogs.setOnClickListener { onLogsClicked(card) }
            btnEdit.setOnClickListener { onEditClicked(card) }
        }
    }
}
