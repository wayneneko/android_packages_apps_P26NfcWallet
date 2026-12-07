//
// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0
//

package org.p26.nfcwallet.ui

import android.app.Dialog
import android.graphics.Typeface
import android.os.Bundle
import android.text.format.DateFormat
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.p26.nfcwallet.R
import org.p26.nfcwallet.data.CardRepository
import org.p26.nfcwallet.model.DoorCard
import org.p26.nfcwallet.model.EncryptionVerdict
import org.p26.nfcwallet.model.TapLogEntry
import org.p26.nfcwallet.util.HexUtils
import java.util.Date

/**
 * Clean Material 3 inspector displaying ST21NFC NCI register bytes, tag diagnosis summary,
 * and recent [TapLogEntry] timestamps.
 */
class CardDetailLogsDialogFragment : DialogFragment() {

    companion object {
        const val TAG = "CardDetailLogsDialog"
        private const val ARG_CARD_ID = "card_id"
        private const val MAX_LOG_ITEMS = 25

        fun newInstance(cardId: Long): CardDetailLogsDialogFragment =
            CardDetailLogsDialogFragment().apply {
                arguments = Bundle().apply {
                    putLong(ARG_CARD_ID, cardId)
                }
            }
    }

    private lateinit var repository: CardRepository

    private lateinit var dialogRoot: CardUiPalette.BoundedDialogLinearLayout
    private lateinit var tvTitle: TextView
    private lateinit var btnEdit: TextView
    private lateinit var btnClose: TextView
    private lateinit var tvNciBytes: TextView
    private lateinit var tvDiagHeadline: TextView
    private lateinit var tvDiagSummary: TextView
    private lateinit var tvLogsHeader: TextView
    private lateinit var logsContainer: LinearLayout

    private var cardId: Long = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setStyle(STYLE_NO_TITLE, R.style.ThemeOverlay_P26NfcWallet_Dialog)
        cardId = arguments?.getLong(ARG_CARD_ID, 0L) ?: 0L
        repository = CardRepository.getInstance(requireContext().applicationContext)
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        return super.onCreateDialog(savedInstanceState).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            @Suppress("DEPRECATION")
            window?.setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN or
                    WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            )
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val root = inflater.inflate(R.layout.dialog_card_detail_logs, container, false)
        dialogRoot = root.findViewById(R.id.detailDialogRoot)
        tvTitle = root.findViewById(R.id.tvDetailTitle)
        btnEdit = root.findViewById(R.id.btnDetailEdit)
        btnClose = root.findViewById(R.id.btnDetailClose)
        tvNciBytes = root.findViewById(R.id.tvDetailNciBytes)
        tvDiagHeadline = root.findViewById(R.id.tvDetailDiagHeadline)
        tvDiagSummary = root.findViewById(R.id.tvDetailDiagSummary)
        tvLogsHeader = root.findViewById(R.id.tvDetailLogsHeader)
        logsContainer = root.findViewById(R.id.detailLogsContainer)

        btnClose.setOnClickListener { dismissAllowingStateLoss() }
        btnEdit.setOnClickListener {
            val act = activity as? WalletMainActivity
            dismissAllowingStateLoss()
            act?.openEditorDialog(cardId)
        }

        loadCardAndLogs()
        return root
    }

    override fun onStart() {
        super.onStart()
        CardUiPalette.configureSquareDialogWindow(this, dialogRoot)
    }

    private fun loadCardAndLogs() {
        lifecycleScope.launch {
            val payload = withContext(Dispatchers.IO) {
                val card = repository.getCardById(cardId)
                val paused = repository.isPausedForPayment()
                val logs = repository.getTapLogsForCard(cardId, MAX_LOG_ITEMS)
                Triple(card, paused, logs)
            }
            if (!isAdded) return@launch

            val (card, paused, logs) = payload
            if (card == null) {
                dismissAllowingStateLoss()
                return@launch
            }
            renderCardInspector(card, paused, logs)
        }
    }

    private fun renderCardInspector(
        card: DoorCard,
        isPaused: Boolean,
        logs: List<TapLogEntry>,
    ) {
        val ctx = requireContext()
        tvTitle.text = "${CardUiPalette.slotBadgeText(ctx, card.slotNumber, includeAltPrefix = false)} ${card.name}"
        tvNciBytes.text = CardUiPalette.buildNciInspectorText(card, isPaused)

        val formattedUid = try {
            HexUtils.formatColonHex(card.uidHex, spaced = false)
        } catch (_: IllegalArgumentException) {
            card.uidHex
        }

        when (card.verdict) {
            EncryptionVerdict.PLAIN_UID_READY -> {
                tvDiagHeadline.text = getString(R.string.verdict_plain_banner)
                tvDiagHeadline.setTextColor(ctx.getColor(R.color.verdict_ok_fg))
                tvDiagSummary.text = getString(R.string.verdict_plain_ultralight_detail, formattedUid)
            }

            EncryptionVerdict.M1_SECTOR_ENCRYPTED_UID_ONLY -> {
                val sectors = card.encryptedSectors.joinToString(",").ifEmpty { "1+" }
                tvDiagHeadline.text = getString(R.string.verdict_m1_enc_banner_fmt, sectors)
                tvDiagHeadline.setTextColor(ctx.getColor(R.color.verdict_warn_fg))
                tvDiagSummary.text = getString(R.string.verdict_m1_enc_detail_fmt, sectors, 16, formattedUid)
            }

            EncryptionVerdict.ISO_DEP_CPU_CARD -> {
                tvDiagHeadline.text = getString(R.string.verdict_cpu_banner)
                tvDiagHeadline.setTextColor(ctx.getColor(R.color.verdict_info_fg))
                tvDiagSummary.text = getString(R.string.verdict_cpu_detail)
            }

            EncryptionVerdict.UNSUPPORTED_RANDOM_RID_08 -> {
                tvDiagHeadline.text = getString(R.string.verdict_rid08_banner)
                tvDiagHeadline.setTextColor(ctx.getColor(R.color.verdict_err_fg))
                tvDiagSummary.text = getString(R.string.verdict_rid08_detail)
            }

            EncryptionVerdict.OTHER_TAG -> {
                tvDiagHeadline.text = getString(R.string.verdict_other_banner)
                tvDiagHeadline.setTextColor(ctx.getColor(R.color.verdict_info_fg))
                tvDiagSummary.text = getString(R.string.verdict_other_detail)
            }
        }

        val totalTaps = maxOf(card.tapCount, logs.size)
        tvLogsHeader.text = getString(R.string.detail_section_logs_fmt, totalTaps)

        logsContainer.removeAllViews()
        val density = resources.displayMetrics.density
        val secondaryTextColor = CardUiPalette.themeColor(
            logsContainer,
            com.google.android.material.R.attr.colorOnSurfaceVariant,
        )
        if (logs.isEmpty()) {
            val emptyTv = TextView(ctx).apply {
                text = getString(R.string.detail_logs_empty)
                setTextColor(secondaryTextColor)
                textSize = 11.8f
            }
            logsContainer.addView(emptyTv)
        } else {
            logs.forEachIndexed { idx, entry ->
                val ts = DateFormat.format("yyyy-MM-dd HH:mm:ss", Date(entry.timestampMs)).toString()
                val row = TextView(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        if (idx > 0) topMargin = (5f * density).toInt()
                    }
                    typeface = Typeface.MONOSPACE
                    textSize = 11f
                    setTextColor(secondaryTextColor)
                    text = "$ts  ·  ${entry.modeLabel}"
                }
                logsContainer.addView(row)
            }
        }
    }
}
