//
// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0
//

package org.p26.nfcwallet.ui

import android.app.Dialog
import android.content.DialogInterface
import android.nfc.NfcAdapter
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.p26.nfcwallet.R
import org.p26.nfcwallet.data.CardRepository
import org.p26.nfcwallet.model.CardCategory
import org.p26.nfcwallet.model.CardSkin
import org.p26.nfcwallet.model.DoorCard
import org.p26.nfcwallet.model.EncryptionVerdict
import org.p26.nfcwallet.model.SakCompatMode
import org.p26.nfcwallet.model.ScanDiagnosisResult
import org.p26.nfcwallet.nfc.NfcEmulationController
import org.p26.nfcwallet.nfc.TagDiagnosticEngine
import org.p26.nfcwallet.util.HexUtils
import java.security.SecureRandom
import java.util.Locale

/**
 * Clean Material 3 NFC Tag Scanner, M1 Crypto-1 Sector Diagnostic Inspector,
 * and Manual UID / Custom HCE Card Enrollment Dialog.
 */
class ScanCardDialogFragment : DialogFragment() {

    companion object {
        const val TAG = "ScanCardDialog"
        private const val ARG_DIAGNOSTIC_ONLY = "diagnostic_only"
        private const val STATE_MANUAL_MODE = "state_manual_mode"

        fun newInstance(diagnosticOnly: Boolean = false): ScanCardDialogFragment =
            ScanCardDialogFragment().apply {
                arguments = Bundle().apply {
                    putBoolean(ARG_DIAGNOSTIC_ONLY, diagnosticOnly)
                }
            }
    }

    private var nfcAdapter: NfcAdapter? = null
    private lateinit var repository: CardRepository
    private lateinit var controller: NfcEmulationController

    private lateinit var dialogRoot: CardUiPalette.BoundedDialogLinearLayout
    private lateinit var tvTitle: TextView
    private lateinit var btnToggleManual: TextView
    private lateinit var btnClose: TextView

    private lateinit var layoutWaiting: View
    private lateinit var tvWaitingPrompt: TextView
    private lateinit var layoutResult: View
    private lateinit var tvVerdictBanner: TextView
    private lateinit var tvReadoutUid: TextView
    private lateinit var tvReadoutAtqa: TextView
    private lateinit var tvReadoutSak: TextView
    private lateinit var tvReadoutTech: TextView
    private lateinit var tvVerdictDetail: TextView

    private lateinit var layoutManualEntry: View
    private lateinit var etManualUid: EditText
    private lateinit var btnGenerateRandomUid: TextView
    private lateinit var etManualAtqa: EditText
    private lateinit var etManualSak: EditText
    private lateinit var etManualAid: EditText
    private lateinit var etManualResp: EditText

    private lateinit var layoutEnrollForm: View
    private lateinit var etCardName: EditText
    private lateinit var categoryContainer: LinearLayout
    private lateinit var tvFormError: TextView

    private lateinit var tvAssignedSlot: TextView
    private lateinit var btnSaveCard: TextView

    private var isDiagnosticOnlyMode = false
    private var isManualMode = false
    private var readerModeEnabled = false
    private var latestScanResult: ScanDiagnosisResult? = null
    private var assignedSlot: Int = 1
    private var selectedCategory: CardCategory = CardCategory.OFFICE

    private val categoryButtons = mutableMapOf<CardCategory, TextView>()

    private val readerCallback = NfcAdapter.ReaderCallback { tag ->
        lifecycleScope.launch(Dispatchers.IO) {
            val result = TagDiagnosticEngine.diagnose(tag)
            val slot = (repository.nextAvailableSlot() as Int?) ?: 1
            withContext(Dispatchers.Main) {
                if (!isAdded) return@withContext
                assignedSlot = slot.coerceIn(1, 9)
                onTagDiagnosed(result)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setStyle(STYLE_NO_TITLE, R.style.ThemeOverlay_P26NfcWallet_Dialog)
        isDiagnosticOnlyMode = arguments?.getBoolean(ARG_DIAGNOSTIC_ONLY, false) ?: false
        val appContext = requireContext().applicationContext
        nfcAdapter = NfcAdapter.getDefaultAdapter(appContext)
        isManualMode = when {
            savedInstanceState != null -> savedInstanceState.getBoolean(STATE_MANUAL_MODE, false)
            !isDiagnosticOnlyMode && nfcAdapter == null -> true
            else -> false
        }
        repository = CardRepository.getInstance(appContext)
        controller = NfcEmulationController.getInstance(appContext)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_MANUAL_MODE, isManualMode)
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
        val root = inflater.inflate(R.layout.dialog_scan_card, container, false)
        bindViews(root)
        buildCategoryControls()
        setupActions()

        if (isManualMode) {
            if (etManualUid.text.isNullOrBlank()) {
                etManualUid.setText(generateCompliant4ByteUid())
            }
            if (etCardName.text.isNullOrBlank()) {
                etCardName.setText(getString(R.string.default_scanned_card_name_fmt, assignedSlot))
            }
        }

        lifecycleScope.launch {
            val initialDefaultName = getString(R.string.default_scanned_card_name_fmt, assignedSlot)
            val slot = withContext(Dispatchers.IO) {
                (repository.nextAvailableSlot() as Int?) ?: 1
            }
            if (!isAdded) return@launch
            assignedSlot = slot.coerceIn(1, 9)
            val currentName = etCardName.text?.toString().orEmpty()
            if (isManualMode && (currentName.isBlank() || currentName == initialDefaultName)) {
                etCardName.setText(getString(R.string.default_scanned_card_name_fmt, assignedSlot))
            }
            updateSlotFooterLabel()
        }

        refreshModeVisibility()
        return root
    }

    override fun onStart() {
        super.onStart()
        CardUiPalette.configureSquareDialogWindow(this, dialogRoot)
    }

    override fun onResume() {
        super.onResume()
        val adapter = nfcAdapter
        when {
            adapter == null -> {
                tvWaitingPrompt.text = getString(R.string.scan_no_nfc_hardware_warning)
                tvWaitingPrompt.setTextColor(
                    CardUiPalette.themeColor(tvWaitingPrompt, com.google.android.material.R.attr.colorOnSurfaceVariant)
                )
            }
            !adapter.isEnabled -> {
                tvWaitingPrompt.text = getString(R.string.scan_nfc_off_warning)
                tvWaitingPrompt.setTextColor(
                    CardUiPalette.themeColor(tvWaitingPrompt, androidx.appcompat.R.attr.colorError)
                )
            }
            else -> {
                tvWaitingPrompt.text = getString(R.string.scan_waiting_prompt)
                tvWaitingPrompt.setTextColor(
                    CardUiPalette.themeColor(tvWaitingPrompt, com.google.android.material.R.attr.colorOnSurface)
                )
            }
        }

        val flags = NfcAdapter.FLAG_READER_NFC_A or
            NfcAdapter.FLAG_READER_NFC_B or
            NfcAdapter.FLAG_READER_NFC_F or
            NfcAdapter.FLAG_READER_NFC_V or
            NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK
        val extras = Bundle().apply {
            putInt(NfcAdapter.EXTRA_READER_PRESENCE_CHECK_DELAY, 250)
        }
        if (adapter != null && adapter.isEnabled) {
            adapter.enableReaderMode(requireActivity(), readerCallback, flags, extras)
            readerModeEnabled = true
        }
    }

    override fun onPause() {
        disableReaderModeNow()
        super.onPause()
    }

    private fun disableReaderModeNow() {
        if (!readerModeEnabled) return
        readerModeEnabled = false
        activity?.let { act ->
            runCatching { nfcAdapter?.disableReaderMode(act) }
        }
    }

    override fun onDismiss(dialog: DialogInterface) {
        disableReaderModeNow()
        super.onDismiss(dialog)
        val appController = controller
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            kotlinx.coroutines.delay(160L)
            runCatching { appController.syncFromRepository(force = true) }
        }
    }

    private fun bindViews(root: View) {
        dialogRoot = root.findViewById(R.id.scanDialogRoot)
        tvTitle = root.findViewById(R.id.tvScanDialogTitle)
        btnToggleManual = root.findViewById(R.id.btnToggleManualMode)
        btnClose = root.findViewById(R.id.btnScanClose)

        layoutWaiting = root.findViewById(R.id.layoutScanWaiting)
        tvWaitingPrompt = root.findViewById(R.id.tvScanWaitingPrompt)
        layoutResult = root.findViewById(R.id.layoutScanResult)
        tvVerdictBanner = root.findViewById(R.id.tvVerdictBanner)
        tvReadoutUid = root.findViewById(R.id.tvReadoutUid)
        tvReadoutAtqa = root.findViewById(R.id.tvReadoutAtqa)
        tvReadoutSak = root.findViewById(R.id.tvReadoutSak)
        tvReadoutTech = root.findViewById(R.id.tvReadoutTech)
        tvVerdictDetail = root.findViewById(R.id.tvVerdictDetail)

        layoutManualEntry = root.findViewById(R.id.layoutManualEntry)
        etManualUid = root.findViewById(R.id.etManualUid)
        btnGenerateRandomUid = root.findViewById(R.id.btnGenerateRandomUid)
        etManualAtqa = root.findViewById(R.id.etManualAtqa)
        etManualSak = root.findViewById(R.id.etManualSak)
        etManualAid = root.findViewById(R.id.etManualAid)
        etManualResp = root.findViewById(R.id.etManualResp)

        layoutEnrollForm = root.findViewById(R.id.layoutEnrollForm)
        etCardName = root.findViewById(R.id.etScanCardName)
        categoryContainer = root.findViewById(R.id.scanCategoryContainer)
        tvFormError = root.findViewById(R.id.tvScanFormError)

        tvAssignedSlot = root.findViewById(R.id.tvScanAssignedSlot)
        btnSaveCard = root.findViewById(R.id.btnSaveScannedCard)

        tvTitle.text = getString(
            if (isDiagnosticOnlyMode) R.string.scan_title_diagnose else R.string.scan_title_enroll
        )
    }

    private fun buildCategoryControls() {
        val ctx = requireContext()
        val density = resources.displayMetrics.density

        categoryContainer.removeAllViews()
        categoryButtons.clear()
        CardCategory.entries.forEachIndexed { idx, cat ->
            val btn = TextView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (idx > 0) marginStart = (6f * density).toInt()
                }
                gravity = Gravity.CENTER
                isSingleLine = true
                textSize = 12f
                text = CardUiPalette.categoryShortLabel(ctx, cat)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    selectedCategory = cat
                    refreshCategorySelection()
                }
            }
            categoryButtons[cat] = btn
            categoryContainer.addView(btn)
        }

        refreshCategorySelection()
    }

    private fun refreshCategorySelection() {
        categoryButtons.forEach { (cat, btn) ->
            CardUiPalette.styleSelectablePill(btn, selected = (cat == selectedCategory), cornerDp = 10f)
        }
    }

    private fun setupActions() {
        btnClose.setOnClickListener { dismissAllowingStateLoss() }

        btnToggleManual.setOnClickListener {
            if (!isDiagnosticOnlyMode && nfcAdapter == null) {
                return@setOnClickListener
            }
            isManualMode = !isManualMode
            tvFormError.visibility = View.GONE
            if (isManualMode && etCardName.text.isNullOrBlank()) {
                etCardName.setText(getString(R.string.default_scanned_card_name_fmt, assignedSlot))
            }
            if (isManualMode && etManualUid.text.isNullOrBlank()) {
                etManualUid.setText(generateCompliant4ByteUid())
            }
            refreshModeVisibility()
        }

        btnGenerateRandomUid.setOnClickListener {
            etManualUid.setText(generateCompliant4ByteUid())
        }

        btnSaveCard.setOnClickListener {
            saveAndActivateCard()
        }
    }

    private fun refreshModeVisibility() {
        val noNfcEnrollOnly = !isDiagnosticOnlyMode && nfcAdapter == null
        btnToggleManual.visibility = if (isDiagnosticOnlyMode) View.GONE else View.VISIBLE
        btnToggleManual.isClickable = !noNfcEnrollOnly
        btnToggleManual.isFocusable = !noNfcEnrollOnly

        if (isManualMode) {
            btnToggleManual.text = getString(
                if (nfcAdapter == null) {
                    R.string.scan_no_nfc_manual_badge
                } else {
                    R.string.scan_toggle_back_to_nfc
                }
            )
            layoutWaiting.visibility = View.GONE
            layoutResult.visibility = View.GONE
            layoutManualEntry.visibility = View.VISIBLE
            layoutEnrollForm.visibility = View.VISIBLE
            setSaveEnabled(true)
        } else {
            btnToggleManual.text = getString(R.string.scan_toggle_manual_enter)
            layoutManualEntry.visibility = View.GONE
            val result = latestScanResult
            if (result == null) {
                layoutWaiting.visibility = View.VISIBLE
                layoutResult.visibility = View.GONE
                layoutEnrollForm.visibility = View.GONE
                setSaveEnabled(false)
            } else {
                layoutWaiting.visibility = View.GONE
                layoutResult.visibility = View.VISIBLE
                layoutEnrollForm.visibility = if (isDiagnosticOnlyMode) View.GONE else View.VISIBLE
                setSaveEnabled(
                    !isDiagnosticOnlyMode &&
                        !result.isRandomRid08Conflict &&
                        result.verdict != EncryptionVerdict.UNSUPPORTED_RANDOM_RID_08
                )
            }
        }
        updateSlotFooterLabel()
    }

    private fun updateSlotFooterLabel() {
        if (isDiagnosticOnlyMode) {
            tvAssignedSlot.text = ""
            btnSaveCard.visibility = View.GONE
            return
        }
        btnSaveCard.visibility = View.VISIBLE
        val ctx = requireContext()
        val letter = CardUiPalette.p26LetterForSlot(assignedSlot)
        tvAssignedSlot.text = if (CardUiPalette.hasPhysicalQwertyKeyboard(ctx) && letter.isNotEmpty()) {
            getString(R.string.label_slot_assign_fmt, assignedSlot, "Alt+$letter")
        } else {
            getString(R.string.label_slot_assign_plain_fmt, assignedSlot)
        }
    }

    private fun setSaveEnabled(enabled: Boolean) {
        btnSaveCard.isEnabled = enabled
    }

    private fun onTagDiagnosed(result: ScanDiagnosisResult) {
        triggerReadVibration()
        isManualMode = false
        latestScanResult = result
        tvFormError.visibility = View.GONE

        val formattedUid = try {
            HexUtils.formatColonHex(result.uidHex, spaced = false)
        } catch (_: IllegalArgumentException) {
            result.uidHex
        }
        val cleanAtqa = try {
            HexUtils.normalizeHex(result.atqaHex).chunked(2).joinToString(" ")
        } catch (_: IllegalArgumentException) {
            result.atqaHex
        }
        val shortTechs = result.techNames
            .map { it.substringAfterLast('.') }
            .joinToString(" / ")
            .ifEmpty { "NfcA" }

        tvReadoutUid.text = formattedUid.ifEmpty { "--" }
        tvReadoutAtqa.text = cleanAtqa.ifEmpty { "04 00" }
        tvReadoutSak.text = String.format(Locale.US, "0x%02X", result.sakByte and 0xFF)
        tvReadoutTech.text = shortTechs

        val ctx = requireContext()
        val bannerBgColor: Int
        val bannerTextColor: Int

        when (result.verdict) {
            EncryptionVerdict.PLAIN_UID_READY -> {
                bannerBgColor = ctx.getColor(R.color.verdict_ok_bg)
                bannerTextColor = ctx.getColor(R.color.verdict_ok_fg)
                tvVerdictBanner.text = getString(R.string.verdict_plain_banner)
                tvVerdictDetail.text = if (result.totalSectors > 0) {
                    getString(R.string.verdict_plain_detail, result.totalSectors)
                } else {
                    getString(R.string.verdict_plain_ultralight_detail, formattedUid)
                }
            }

            EncryptionVerdict.M1_SECTOR_ENCRYPTED_UID_ONLY -> {
                bannerBgColor = ctx.getColor(R.color.verdict_warn_bg)
                bannerTextColor = ctx.getColor(R.color.verdict_warn_fg)
                val sectorsLabel = result.encryptedSectors.joinToString(",").ifEmpty { "1+" }
                tvVerdictBanner.text = getString(R.string.verdict_m1_enc_banner_fmt, sectorsLabel)
                tvVerdictDetail.text = getString(
                    R.string.verdict_m1_enc_detail_fmt,
                    sectorsLabel,
                    result.totalSectors.coerceAtLeast(16),
                    formattedUid,
                )
                selectedCategory = CardCategory.COMMUNITY
            }

            EncryptionVerdict.ISO_DEP_CPU_CARD -> {
                bannerBgColor = ctx.getColor(R.color.verdict_info_bg)
                bannerTextColor = ctx.getColor(R.color.verdict_info_fg)
                tvVerdictBanner.text = getString(R.string.verdict_cpu_banner)
                tvVerdictDetail.text = getString(R.string.verdict_cpu_detail)
                selectedCategory = CardCategory.CUSTOM_CPU
            }

            EncryptionVerdict.UNSUPPORTED_RANDOM_RID_08 -> {
                bannerBgColor = ctx.getColor(R.color.verdict_err_bg)
                bannerTextColor = ctx.getColor(R.color.verdict_err_fg)
                tvVerdictBanner.text = getString(R.string.verdict_rid08_banner)
                tvVerdictDetail.text = getString(R.string.verdict_rid08_detail)
            }

            EncryptionVerdict.OTHER_TAG -> {
                bannerBgColor = ctx.getColor(R.color.verdict_info_bg)
                bannerTextColor = ctx.getColor(R.color.verdict_info_fg)
                tvVerdictBanner.text = getString(R.string.verdict_other_banner)
                tvVerdictDetail.text = getString(R.string.verdict_other_detail)
            }
        }

        CardUiPalette.styleRoundedBadge(tvVerdictBanner, bannerBgColor, bannerTextColor, cornerDp = 8f)

        if (etCardName.text.isNullOrBlank()) {
            etCardName.setText(getString(R.string.default_scanned_card_name_fmt, assignedSlot))
        }

        refreshCategorySelection()
        refreshModeVisibility()
    }

    private fun saveAndActivateCard() {
        tvFormError.visibility = View.GONE
        val name = etCardName.text?.toString()?.trim().orEmpty()
        if (name.isEmpty()) {
            showFormError(getString(R.string.err_name_empty))
            return
        }

        val cardToSave: DoorCard = if (isManualMode) {
            val rawUid = etManualUid.text?.toString().orEmpty()
            if (!HexUtils.isValidUidHex(rawUid)) {
                showFormError(getString(R.string.err_uid_invalid))
                return
            }
            val cleanUid = HexUtils.normalizeHex(rawUid)
            val uidBytes = HexUtils.hexToBytes(cleanUid)
            if (uidBytes.size == 4 && (uidBytes[0].toInt() and 0xFF) == 0x08) {
                showFormError(getString(R.string.err_uid_rid08))
                return
            }

            val cleanAtqa = try {
                HexUtils.normalizeHex(etManualAtqa.text?.toString().orEmpty().ifBlank { "0400" })
            } catch (_: IllegalArgumentException) {
                ""
            }
            if (cleanAtqa.length != 4) {
                showFormError(getString(R.string.err_atqa_invalid))
                return
            }

            val cleanSak = try {
                HexUtils.normalizeHex(etManualSak.text?.toString().orEmpty().ifBlank { "08" })
            } catch (_: IllegalArgumentException) {
                ""
            }
            if (cleanSak.length != 2) {
                showFormError(getString(R.string.err_sak_invalid))
                return
            }
            val sakInt = cleanSak.toInt(16)

            val rawAid = etManualAid.text?.toString()?.trim().orEmpty()
            val rawResp = etManualResp.text?.toString()?.trim().orEmpty()
            if (!HexUtils.isValidAidHex(rawAid)) {
                showFormError(getString(R.string.err_aid_invalid))
                return
            }
            val cleanAid = if (rawAid.isBlank()) "" else HexUtils.normalizeHex(rawAid)
            val cleanResp = if (rawResp.isBlank()) {
                ""
            } else {
                try {
                    HexUtils.normalizeHex(rawResp)
                } catch (_: IllegalArgumentException) {
                    showFormError(getString(R.string.err_apdu_resp_invalid))
                    return
                }
            }
            if (cleanResp.isNotEmpty() && cleanAid.isEmpty()) {
                showFormError(getString(R.string.err_aid_invalid))
                return
            }

            val hasCustomHce = cleanAid.isNotEmpty() && cleanResp.isNotEmpty()
            DoorCard(
                id = 0L,
                slotNumber = assignedSlot,
                name = name,
                category = selectedCategory,
                skin = CardSkin.OBSIDIAN_GOLD,
                uidHex = cleanUid,
                atqaHex = cleanAtqa,
                sakByte = sakInt,
                sakCompatMode = if (hasCustomHce) SakCompatMode.ISO_DEP_20 else SakCompatMode.AUTO,
                customAidHex = cleanAid,
                customApduResponseHex = cleanResp,
                verdict = if (hasCustomHce || sakInt == 0x20) {
                    EncryptionVerdict.ISO_DEP_CPU_CARD
                } else {
                    EncryptionVerdict.PLAIN_UID_READY
                },
            )
        } else {
            val scan = latestScanResult ?: return
            if (!HexUtils.isValidUidHex(scan.uidHex)) {
                showFormError(getString(R.string.err_uid_invalid))
                return
            }
            if (scan.isRandomRid08Conflict || scan.verdict == EncryptionVerdict.UNSUPPORTED_RANDOM_RID_08) {
                showFormError(getString(R.string.err_uid_rid08))
                return
            }
            val cleanUid = HexUtils.normalizeHex(scan.uidHex)
            val cleanAtqa = try {
                HexUtils.normalizeHex(scan.atqaHex).let { if (it.length == 4) it else "0400" }
            } catch (_: IllegalArgumentException) {
                "0400"
            }
            val cleanHist = try {
                HexUtils.normalizeHex(scan.histBytesHex)
            } catch (_: IllegalArgumentException) {
                ""
            }
            DoorCard(
                id = 0L,
                slotNumber = assignedSlot,
                name = name,
                category = selectedCategory,
                skin = CardSkin.OBSIDIAN_GOLD,
                uidHex = cleanUid,
                atqaHex = cleanAtqa,
                sakByte = scan.sakByte and 0xFF,
                sakCompatMode = SakCompatMode.AUTO,
                histBytesHex = cleanHist,
                verdict = scan.verdict,
                encryptedSectorsCsv = scan.encryptedSectors.joinToString(","),
            )
        }

        btnSaveCard.isEnabled = false
        disableReaderModeNow()
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                kotlinx.coroutines.delay(160L)
                repository.insertOrUpdateCard(cardToSave, true)
                controller.syncFromRepository(force = true).join()
            }
            if (isAdded) {
                dismissAllowingStateLoss()
            }
        }
    }

    private fun showFormError(msg: String) {
        tvFormError.text = msg
        tvFormError.visibility = View.VISIBLE
    }

    private fun generateCompliant4ByteUid(): String {
        val rng = SecureRandom()
        val bytes = ByteArray(4)
        rng.nextBytes(bytes)
        var b0 = bytes[0].toInt() and 0xFF
        if (b0 == 0x08 || b0 == 0x88 || b0 == 0x00) {
            b0 = 0x52
        }
        bytes[0] = b0.toByte()
        return HexUtils.formatColonHex(HexUtils.bytesToHex(bytes), spaced = false)
    }

    private fun triggerReadVibration() {
        runCatching {
            val ctx = requireContext()
            val vm = ctx.getSystemService(VibratorManager::class.java)
            val vibrator: Vibrator? = vm?.defaultVibrator ?: ctx.getSystemService(Vibrator::class.java)
            vibrator?.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))
        }
    }
}
