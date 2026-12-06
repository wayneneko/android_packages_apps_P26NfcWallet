//
// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0
//

package org.p26.nfcwallet.ui

import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import org.p26.nfcwallet.R
import org.p26.nfcwallet.model.DoorCard
import org.p26.nfcwallet.util.HexUtils

/**
 * Horizontal metallic mini-card switcher rolodex for the lower 1:1 square dock,
 * including a trailing `[＋ 贴卡新录]` enrollment tile.
 */
class CardDockAdapter(
    private val onCardClicked: (DoorCard) -> Unit,
    private val onCardLongClicked: (DoorCard) -> Unit,
    private val onAddTileClicked: () -> Unit,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    companion object {
        private const val VIEW_TYPE_CARD = 0
        private const val VIEW_TYPE_ADD = 1
    }

    private var cards: List<DoorCard> = emptyList()
    private var activeCardId: Long? = null
    private var isPaused: Boolean = false

    fun submitState(newCards: List<DoorCard>, newActiveCardId: Long?, paused: Boolean) {
        cards = newCards
        activeCardId = newActiveCardId
        isPaused = paused
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = cards.size + 1

    override fun getItemViewType(position: Int): Int =
        if (position < cards.size) VIEW_TYPE_CARD else VIEW_TYPE_ADD

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == VIEW_TYPE_CARD) {
            val view = inflater.inflate(R.layout.item_card_dock, parent, false)
            CardViewHolder(view)
        } else {
            val view = inflater.inflate(R.layout.item_card_dock_add, parent, false)
            AddTileViewHolder(view)
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        if (holder is CardViewHolder && position < cards.size) {
            holder.bind(cards[position])
        } else if (holder is AddTileViewHolder) {
            holder.bind()
        }
    }

    inner class CardViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val tvSlot: TextView = itemView.findViewById(R.id.tvMiniSlot)
        private val viewDot: View = itemView.findViewById(R.id.viewMiniActiveDot)
        private val tvName: TextView = itemView.findViewById(R.id.tvMiniName)
        private val tvUid: TextView = itemView.findViewById(R.id.tvMiniUid)

        fun bind(card: DoorCard) {
            val context = itemView.context
            val density = context.resources.displayMetrics.density
            val isSelected = card.id == activeCardId
            val spec = CardUiPalette.specFor(card.skin)

            tvSlot.text = "${CardUiPalette.slotBadgeText(card.slotNumber, includeAltPrefix = false)} ${card.category.badgeEmoji}"
            tvSlot.setTextColor(spec.foilPrimaryColor)
            tvName.text = card.name

            val formattedUid = try {
                HexUtils.formatColonHex(card.uidHex, spaced = false)
            } catch (_: IllegalArgumentException) {
                card.uidHex
            }
            tvUid.text = formattedUid

            if (isSelected) {
                viewDot.visibility = View.VISIBLE
                viewDot.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(if (isPaused) 0xFFFBBF24.toInt() else 0xFF34D399.toInt())
                }
                itemView.translationY = if (isPaused) 0f else (-2f * density)
                itemView.alpha = if (isPaused) 0.85f else 1.0f
            } else {
                viewDot.visibility = View.GONE
                itemView.translationY = 0f
                itemView.alpha = 0.80f
            }

            fun refreshBackground(hasFocus: Boolean) {
                itemView.background = CardUiPalette.createMetallicDrawable(
                    context = context,
                    skin = card.skin,
                    cornerDp = 9f,
                    isSelected = isSelected,
                    isFocused = hasFocus,
                    isPaused = isPaused,
                )
            }
            refreshBackground(itemView.hasFocus())

            itemView.setOnFocusChangeListener { _, hasFocus ->
                refreshBackground(hasFocus)
                itemView.alpha = if (hasFocus || isSelected) 1.0f else 0.80f
            }
            itemView.setOnClickListener { onCardClicked(card) }
            itemView.setOnLongClickListener {
                onCardLongClicked(card)
                true
            }
        }
    }

    inner class AddTileViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        fun bind() {
            itemView.setOnClickListener { onAddTileClicked() }
        }
    }
}
