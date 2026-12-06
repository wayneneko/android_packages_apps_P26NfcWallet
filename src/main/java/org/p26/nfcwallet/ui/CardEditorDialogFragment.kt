//
// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0
//

package org.p26.nfcwallet.ui

import android.app.Dialog
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.p26.nfcwallet.R
import org.p26.nfcwallet.data.CardRepository
import org.p26.nfcwallet.model.CardCategory
import org.p26.nfcwallet.model.CardSkin
import org.p26.nfcwallet.model.DoorCard
import org.p26.nfcwallet.model.EncryptionVerdict
import org.p26.nfcwallet.model.SakCompatMode
import org.p26.nfcwallet.nfc.NfcEmulationController
import org.p26.nfcwallet.util.HexUtils
import java.security.SecureRandom
import java.util.Locale

/**
 * Compact 1:1 square-friendly editor for existing or manually created [DoorCard] profiles:
 * Name, Slot `1..9`, Category, 5 [CardSkin] swatches, `UID`, `ATQA`, `SAK`,
 * [SakCompatMode] (`Auto 0x00` / `ISO-DEP 0x20` / `Raw SAK`), and Custom HCE `AID` / `APDU`.
 */
class CardEditorDialogFragment : DialogFragment() {

    companion object {
        const val TAG = "CardEditorDialog"
        private const val ARG_CARD_ID = "card_id"

        fun newInstance(cardId: Long = 0L): CardEditorDialogFragment =
            CardEditorDialogFragment().apply {
                arguments = Bundle().apply {
                    putLong(ARG_CARD_ID, cardId)
                }
            }
    }

    private lateinit var repository: CardRepository
    private lateinit var controller: NfcEmulationController

    private lateinit var dialogRoot: CardUiPalette.BoundedDialogLinearLayout
    private lateinit var tvTitle: TextView
    private lateinit var tvSlotHint: TextView
    private lateinit var etName: EditText
    private lateinit var slotContainer: LinearLayout
    private lateinit var categoryContainer: LinearLayout
    private lateinit var skinContainer: LinearLayout
    private lateinit var etUid: EditText
    private lateinit var etAtqa: EditText
    private lateinit var etSak: EditText
    private lateinit var sakModeContainer: LinearLayout
    private lateinit var etCustomAid: EditText
    private lateinit var etCustomResp: EditText
    private lateinit var tvError: TextView
    private lateinit var btnDelete: TextView
    private lateinit var btnCancel: TextView
    private lateinit var btnSave: TextView

    private var targetCardId: Long = 0L
    private var existingCard: DoorCard? = null
    private var wasActiveCard: Boolean = true

    private var selectedSlot: Int = 1
    private var selectedCategory: CardCategory = CardCategory.OFFICE
    private var selectedSkin: CardSkin = CardSkin.OBSIDIAN_GOLD
    private var selectedSakMode: SakCompatMode = SakCompatMode.AUTO

    private val slotButtons = mutableMapOf<Int, TextView>()
    private val categoryButtons = mutableMapOf<CardCategory, TextView>()
    private val skinButtons = mutableMapOf<CardSkin, TextView>()
    private val sakModeButtons = mutableMapOf<SakCompatMode, TextView>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setStyle(STYLE_NO_TITLE, R.style.ThemeOverlay_P26NfcWallet_Dialog)
        targetCardId = arguments?.getLong(ARG_CARD_ID, 0L) ?: 0L
        val appContext = requireContext().applicationContext
        repository = CardRepository.getInstance(appContext)
        controller = NfcEmulationController.getInstance(appContext)
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        return super.onCreateDialog(savedInstanceState).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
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
        val root = inflater.inflate(R.layout.dialog_card_editor, container, false)
        bindViews(root)
        buildInteractivePickers()
        setupListeners()
        loadInitialData()
        return root
    }

    override fun onStart() {
        super.onStart()
        CardUiPalette.configureSquareDialogWindow(this, dialogRoot)
    }

    private fun bindViews(root: View) {
        dialogRoot = root.findViewById(R.id.editorDialogRoot)
        tvTitle = root.findViewById(R.id.tvEditorTitle)
        tvSlotHint = root.findViewById(R.id.tvEditorSlotHint)
        etName = root.findViewById(R.id.etEditorName)
        slotContainer = root.findViewById(R.id.editorSlotContainer)
        categoryContainer = root.findViewById(R.id.editorCategoryContainer)
        skinContainer = root.findViewById(R.id.editorSkinContainer)
        etUid = root.findViewById(R.id.etEditorUid)
        etAtqa = root.findViewById(R.id.etEditorAtqa)
        etSak = root.findViewById(R.id.etEditorSak)
        sakModeContainer = root.findViewById(R.id.editorSakModeContainer)
        etCustomAid = root.findViewById(R.id.etEditorCustomAid)
        etCustomResp = root.findViewById(R.id.etEditorCustomResp)
        tvError = root.findViewById(R.id.tvEditorError)
        btnDelete = root.findViewById(R.id.btnEditorDelete)
        btnCancel = root.findViewById(R.id.btnEditorCancel)
        btnSave = root.findViewById(R.id.btnEditorSave)
    }

    private fun buildInteractivePickers() {
        val ctx = requireContext()
        val density = resources.displayMetrics.density

        // 1..9 Slot Keycaps
        slotContainer.removeAllViews()
        slotButtons.clear()
        for (slot in 1..9) {
            val btn = TextView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (slot > 1) marginStart = (3.5f * density).toInt()
                }
                gravity = Gravity.CENTER
                isSingleLine = true
                textSize = 10.5f
                typeface = android.graphics.Typeface.MONOSPACE
                text = "$slot"
                background = ctx.getDrawable(R.drawable.bg_bb10_bevel_btn)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    selectedSlot = slot
                    refreshAllSelections()
                }
            }
            slotButtons[slot] = btn
            slotContainer.addView(btn)
        }

        // 4 Categories
        categoryContainer.removeAllViews()
        categoryButtons.clear()
        CardCategory.entries.forEachIndexed { idx, cat ->
            val btn = TextView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (idx > 0) marginStart = (5f * density).toInt()
                }
                gravity = Gravity.CENTER
                isSingleLine = true
                textSize = 10.5f
                text = CardUiPalette.categoryShortLabel(ctx, cat)
                background = ctx.getDrawable(R.drawable.bg_bb10_bevel_btn)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    selectedCategory = cat
                    refreshAllSelections()
                }
            }
            categoryButtons[cat] = btn
            categoryContainer.addView(btn)
        }

        // 5 Metallic Skins
        skinContainer.removeAllViews()
        skinButtons.clear()
        CardSkin.entries.forEachIndexed { idx, skin ->
            val spec = CardUiPalette.specFor(skin)
            val btn = TextView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (idx > 0) marginStart = (5f * density).toInt()
                }
                gravity = Gravity.CENTER
                isSingleLine = true
                textSize = 10.2f
                text = CardUiPalette.skinName(ctx, skin)
                setTextColor(spec.swatchTextColor)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    selectedSkin = skin
                    refreshAllSelections()
                }
            }
            skinButtons[skin] = btn
            skinContainer.addView(btn)
        }

        // 3 SakCompatMode options
        sakModeContainer.removeAllViews()
        sakModeButtons.clear()
        val modes = listOf(
            SakCompatMode.AUTO to getString(R.string.sak_mode_auto),
            SakCompatMode.ISO_DEP_20 to getString(R.string.sak_mode_isodep),
            SakCompatMode.RAW_SAK to getString(R.string.sak_mode_raw),
        )
        modes.forEachIndexed { idx, (mode, label) ->
            val btn = TextView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (idx > 0) marginStart = (5f * density).toInt()
                }
                gravity = Gravity.CENTER
                isSingleLine = true
                textSize = 10.2f
                typeface = android.graphics.Typeface.MONOSPACE
                text = label
                background = ctx.getDrawable(R.drawable.bg_bb10_bevel_btn)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    selectedSakMode = mode
                    refreshAllSelections()
                }
            }
            sakModeButtons[mode] = btn
            sakModeContainer.addView(btn)
        }

        refreshAllSelections()
    }

    private fun refreshAllSelections() {
        val ctx = requireContext()

        slotButtons.forEach { (slot, btn) ->
            val active = slot == selectedSlot
            btn.isSelected = active
            btn.setTextColor(
                ctx.getColor(if (active) R.color.accent_gold_bright else R.color.text_secondary)
            )
        }
        tvSlotHint.text = CardUiPalette.slotBadgeText(selectedSlot, includeAltPrefix = true)

        categoryButtons.forEach { (cat, btn) ->
            val active = cat == selectedCategory
            btn.isSelected = active
            btn.setTextColor(
                ctx.getColor(if (active) R.color.accent_emerald_soft else R.color.text_secondary)
            )
        }

        skinButtons.forEach { (skin, btn) ->
            val active = skin == selectedSkin
            btn.background = CardUiPalette.createMetallicDrawable(
                context = ctx,
                skin = skin,
                cornerDp = 7f,
                isSelected = active,
            )
            btn.alpha = if (active) 1f else 0.78f
        }

        sakModeButtons.forEach { (mode, btn) ->
            val active = mode == selectedSakMode
            btn.isSelected = active
            btn.setTextColor(
                ctx.getColor(if (active) R.color.accent_emerald_soft else R.color.text_secondary)
            )
        }
    }

    private fun loadInitialData() {
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                val card = if (targetCardId > 0L) repository.getCardById(targetCardId) else null
                val activeCard = repository.getActiveCard()
                val nextSlot = (repository.nextAvailableSlot() as Int?) ?: 1
                Triple(card, activeCard, nextSlot)
            }
            if (!isAdded) return@launch

            val (card, activeCard, nextSlot) = loaded
            existingCard = card
            if (card != null) {
                wasActiveCard = (activeCard == null || activeCard.id == card.id)
                tvTitle.text = getString(R.string.editor_title_edit)
                btnDelete.visibility = View.VISIBLE

                etName.setText(card.name)
                selectedSlot = card.slotNumber.coerceIn(1, 9)
                selectedCategory = card.category
                selectedSkin = card.skin
                selectedSakMode = card.sakCompatMode

                val displayUid = try {
                    HexUtils.formatColonHex(card.uidHex, spaced = false)
                } catch (_: IllegalArgumentException) {
                    card.uidHex
                }
                etUid.setText(displayUid)
                etAtqa.setText(card.atqaHex)
                etSak.setText(String.format(Locale.US, "%02X", card.sakByte and 0xFF))
                etCustomAid.setText(card.customAidHex)
                etCustomResp.setText(card.customApduResponseHex)
            } else {
                wasActiveCard = true
                tvTitle.text = getString(R.string.editor_title_new)
                btnDelete.visibility = View.GONE

                selectedSlot = nextSlot.coerceIn(1, 9)
                etName.setText(getString(R.string.default_scanned_card_name_fmt, selectedSlot))
                etUid.setText(generateCompliantUid())
                etAtqa.setText("0400")
                etSak.setText("08")
            }
            refreshAllSelections()
        }
    }

    private fun setupListeners() {
        btnCancel.setOnClickListener { dismissAllowingStateLoss() }

        btnDelete.setOnClickListener {
            val card = existingCard ?: return@setOnClickListener
            MaterialAlertDialogBuilder(requireContext(), R.style.ThemeOverlay_P26NfcWallet_Dialog)
                .setTitle(R.string.delete_confirm_title)
                .setMessage(getString(R.string.delete_confirm_msg_fmt, card.slotNumber, card.name))
                .setNegativeButton(R.string.btn_cancel, null)
                .setPositiveButton(R.string.delete_confirm_yes) { _, _ ->
                    lifecycleScope.launch {
                        withContext(Dispatchers.IO) {
                            repository.deleteCard(card.id)
                            controller.syncFromRepository()
                        }
                        if (isAdded) {
                            dismissAllowingStateLoss()
                        }
                    }
                }
                .show()
        }

        btnSave.setOnClickListener {
            saveEditedCard()
        }
    }

    private fun saveEditedCard() {
        tvError.visibility = View.GONE

        val name = etName.text?.toString()?.trim().orEmpty()
        if (name.isEmpty()) {
            showError(getString(R.string.err_name_empty))
            return
        }

        val rawUid = etUid.text?.toString().orEmpty()
        if (!HexUtils.isValidUidHex(rawUid)) {
            showError(getString(R.string.err_uid_invalid))
            return
        }
        val cleanUid = HexUtils.normalizeHex(rawUid)
        val uidBytes = HexUtils.hexToBytes(cleanUid)
        if (uidBytes.size == 4 && (uidBytes[0].toInt() and 0xFF) == 0x08) {
            showError(getString(R.string.err_uid_rid08))
            return
        }

        val cleanAtqa = try {
            HexUtils.normalizeHex(etAtqa.text?.toString().orEmpty().ifBlank { "0400" })
        } catch (_: IllegalArgumentException) {
            ""
        }
        if (cleanAtqa.length != 4) {
            showError(getString(R.string.err_atqa_invalid))
            return
        }

        val cleanSak = try {
            HexUtils.normalizeHex(etSak.text?.toString().orEmpty().ifBlank { "08" })
        } catch (_: IllegalArgumentException) {
            ""
        }
        if (cleanSak.length != 2) {
            showError(getString(R.string.err_sak_invalid))
            return
        }
        val sakByte = cleanSak.toInt(16)

        val rawAid = etCustomAid.text?.toString()?.trim().orEmpty()
        val rawResp = etCustomResp.text?.toString()?.trim().orEmpty()
        if (!HexUtils.isValidAidHex(rawAid)) {
            showError(getString(R.string.err_aid_invalid))
            return
        }
        val cleanAid = if (rawAid.isBlank()) "" else HexUtils.normalizeHex(rawAid)
        val cleanResp = if (rawResp.isBlank()) {
            ""
        } else {
            try {
                HexUtils.normalizeHex(rawResp)
            } catch (_: IllegalArgumentException) {
                showError(getString(R.string.err_apdu_resp_invalid))
                return
            }
        }
        if (cleanResp.isNotEmpty() && cleanAid.isEmpty()) {
            showError(getString(R.string.err_aid_invalid))
            return
        }

        val base = existingCard
        val updatedVerdict = when {
            base != null && base.uidHex.equals(cleanUid, ignoreCase = true) -> base.verdict
            cleanAid.isNotEmpty() || sakByte == 0x20 -> EncryptionVerdict.ISO_DEP_CPU_CARD
            else -> EncryptionVerdict.PLAIN_UID_READY
        }

        val updatedCard = if (base != null) {
            base.copy(
                slotNumber = selectedSlot,
                name = name,
                category = selectedCategory,
                skin = selectedSkin,
                uidHex = cleanUid,
                atqaHex = cleanAtqa,
                sakByte = sakByte,
                sakCompatMode = selectedSakMode,
                customAidHex = cleanAid,
                customApduResponseHex = cleanResp,
                verdict = updatedVerdict,
            )
        } else {
            DoorCard(
                id = 0L,
                slotNumber = selectedSlot,
                name = name,
                category = selectedCategory,
                skin = selectedSkin,
                uidHex = cleanUid,
                atqaHex = cleanAtqa,
                sakByte = sakByte,
                sakCompatMode = selectedSakMode,
                customAidHex = cleanAid,
                customApduResponseHex = cleanResp,
                verdict = updatedVerdict,
            )
        }

        btnSave.isEnabled = false
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                repository.insertOrUpdateCard(updatedCard, wasActiveCard)
                controller.syncFromRepository()
            }
            if (isAdded) {
                dismissAllowingStateLoss()
            }
        }
    }

    private fun showError(msg: String) {
        tvError.text = msg
        tvError.visibility = View.VISIBLE
    }

    private fun generateCompliantUid(): String {
        val rng = SecureRandom()
        val bytes = ByteArray(4)
        rng.nextBytes(bytes)
        var b0 = bytes[0].toInt() and 0xFF
        if (b0 == 0x08 || b0 == 0x88 || b0 == 0x00) {
            b0 = 0xA4
        }
        bytes[0] = b0.toByte()
        return HexUtils.formatColonHex(HexUtils.bytesToHex(bytes), spaced = false)
    }
}
