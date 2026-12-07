//
// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0
//

package org.p26.nfcwallet.ui

import android.content.Intent
import android.content.res.Configuration
import android.nfc.NfcAdapter
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.p26.nfcwallet.R
import org.p26.nfcwallet.data.CardRepository
import org.p26.nfcwallet.model.DoorCard
import org.p26.nfcwallet.model.EmulationStatus
import org.p26.nfcwallet.nfc.NfcEmulationController

/**
 * Clean native Material 3 / LineageOS-style Access Card Wallet Activity for Zinwa P26's
 * `498dp x 498dp` 1:1 square display, with invisible P26 30-key physical keyboard shortcuts.
 */
class WalletMainActivity : AppCompatActivity() {

    companion object {
        private const val STICKY_ALT_DURATION_MS = 2500L
        private const val TAP_FEEDBACK_VISIBLE_MS = 2200L
    }

    private lateinit var repository: CardRepository
    private lateinit var controller: NfcEmulationController

    private lateinit var systemRoot: View
    private lateinit var btnHeaderDiagnose: MaterialButton
    private lateinit var btnHeaderScan: MaterialButton

    private lateinit var cardMasterSwitch: MaterialCardView
    private lateinit var tvMasterTitle: TextView
    private lateinit var tvMasterSubtitle: TextView
    private lateinit var switchMasterEmulation: MaterialSwitch

    private lateinit var tvSectionHeader: TextView
    private lateinit var rvCardList: RecyclerView
    private lateinit var layoutEmptyState: View
    private lateinit var btnEmptyAddCard: MaterialButton
    private lateinit var cardAdapter: DoorCardListAdapter

    // Live UI state snapshot
    private var currentCards: List<DoorCard> = emptyList()
    private var currentActiveCardId: Long? = null
    private var currentIsPaused: Boolean = false
    private var currentEmulationStatus: EmulationStatus? = null
    private var transientSubtitleMessage: String? = null

    // P26 Passport Sticky-Alt & Keyboard Engine State
    private val mainHandler = Handler(Looper.getMainLooper())
    private var stickyAltUntilMs: Long = 0L
    private var altChordUsed: Boolean = false
    private var consumedDownKeyCode: Int = KeyEvent.KEYCODE_UNKNOWN
    private var activeDeleteAlertDialog: AlertDialog? = null

    private val clearStickyAltRunnable = Runnable {
        stickyAltUntilMs = 0L
        renderWalletState()
    }

    private val hideFeedbackRunnable = Runnable {
        transientSubtitleMessage = null
        renderWalletState()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_wallet_main)

        repository = CardRepository.getInstance(applicationContext)
        controller = NfcEmulationController.getInstance(applicationContext)

        bindViews()
        setupEdgeToEdgeInsets()
        setupListeners()
        observeWalletFlows()

        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                controller.syncFromRepository()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        controller.setUiForegroundActive(true)
        if (!hasOpenDialog()) {
            lifecycleScope.launch {
                withContext(Dispatchers.IO) {
                    controller.syncFromRepository()
                }
            }
        }
    }

    override fun onPause() {
        // Unregister OEM callback synchronously before leaving foreground so swiping/killing
        // the app from Recents / Active Frames never triggers NfcService.restartStack().
        controller.setUiForegroundActive(false)
        super.onPause()
    }

    override fun onStop() {
        controller.setUiForegroundActive(false)
        super.onStop()
    }

    override fun onDestroy() {
        controller.setUiForegroundActive(false)
        mainHandler.removeCallbacks(clearStickyAltRunnable)
        mainHandler.removeCallbacks(hideFeedbackRunnable)
        activeDeleteAlertDialog?.dismiss()
        activeDeleteAlertDialog = null
        super.onDestroy()
    }

    private fun bindViews() {
        systemRoot = findViewById(R.id.walletSystemRoot)
        btnHeaderDiagnose = findViewById(R.id.btnHeaderDiagnose)
        btnHeaderScan = findViewById(R.id.btnHeaderScan)

        cardMasterSwitch = findViewById(R.id.cardMasterSwitch)
        tvMasterTitle = findViewById(R.id.tvMasterTitle)
        tvMasterSubtitle = findViewById(R.id.tvMasterSubtitle)
        switchMasterEmulation = findViewById(R.id.switchMasterEmulation)

        tvSectionHeader = findViewById(R.id.tvSectionHeader)
        rvCardList = findViewById(R.id.rvCardList)
        layoutEmptyState = findViewById(R.id.layoutEmptyState)
        btnEmptyAddCard = findViewById(R.id.btnEmptyAddCard)

        cardAdapter = DoorCardListAdapter(
            onCardClicked = { card -> activateCardProfile(card, showFeedback = true) },
            onCardLongClicked = { card -> openEditorDialog(card.id) },
            onLogsClicked = { card -> openDetailLogsDialog(card.id) },
            onEditClicked = { card -> openEditorDialog(card.id) },
        )
        rvCardList.layoutManager = LinearLayoutManager(this, RecyclerView.VERTICAL, false)
        rvCardList.adapter = cardAdapter
        rvCardList.itemAnimator = null
    }

    private fun setupEdgeToEdgeInsets() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val isNightMode = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !isNightMode
            isAppearanceLightNavigationBars = !isNightMode
        }
        ViewCompat.setOnApplyWindowInsetsListener(systemRoot) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(insets.left, insets.top, insets.right, insets.bottom)
            WindowInsetsCompat.CONSUMED
        }
    }

    private fun setupListeners() {
        btnHeaderDiagnose.setOnClickListener {
            openScanDialog(diagnosticOnly = true)
        }

        btnHeaderScan.setOnClickListener {
            openScanDialog(diagnosticOnly = false)
        }

        btnEmptyAddCard.setOnClickListener {
            openScanDialog(diagnosticOnly = false)
        }

        cardMasterSwitch.setOnClickListener {
            val hasNfcHardware = NfcAdapter.getDefaultAdapter(applicationContext) != null
            val status = currentEmulationStatus
            if (hasNfcHardware && status != null && !status.isNfcEnabled) {
                runCatching {
                    startActivity(Intent(Settings.ACTION_NFC_SETTINGS))
                }
                return@setOnClickListener
            }
            if (currentCards.isEmpty()) {
                openScanDialog(diagnosticOnly = false)
                return@setOnClickListener
            }
            togglePauseForPayment()
        }
    }

    private fun observeWalletFlows() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    repository.cardsFlow.collect { cards ->
                        currentCards = cards
                        renderWalletState()
                    }
                }
                launch {
                    repository.activeCardIdFlow.collect { activeId ->
                        currentActiveCardId = activeId
                        renderWalletState()
                    }
                }
                launch {
                    repository.isPausedFlow.collect { paused ->
                        currentIsPaused = paused
                        renderWalletState()
                    }
                }
                launch {
                    controller.statusFlow.collect { status ->
                        currentEmulationStatus = status
                        renderWalletState()
                    }
                }
                launch {
                    controller.rfPulseEvents.collect {
                        showInlineFeedback(getString(R.string.feedback_rf_tap))
                    }
                }
            }
        }
    }

    private fun resolveActiveCard(): DoorCard? {
        val id = currentActiveCardId
        if (id != null) {
            currentCards.firstOrNull { it.id == id }?.let { return it }
        }
        return currentCards.firstOrNull()
    }

    private fun renderWalletState() {
        val activeCard = resolveActiveCard()
        val effectiveActiveId = activeCard?.id
        val status = currentEmulationStatus
        val hasNfcHardware = NfcAdapter.getDefaultAdapter(applicationContext) != null
        val nfcEnabled = hasNfcHardware && (status?.isNfcEnabled ?: true)
        val paused = currentIsPaused || (status?.isPausedForPayment == true)

        // List vs Empty state
        if (currentCards.isEmpty()) {
            tvSectionHeader.visibility = View.GONE
            rvCardList.visibility = View.GONE
            layoutEmptyState.visibility = View.VISIBLE
        } else {
            tvSectionHeader.visibility = View.VISIBLE
            tvSectionHeader.text = getString(R.string.section_cards_count_fmt, currentCards.size)
            rvCardList.visibility = View.VISIBLE
            layoutEmptyState.visibility = View.GONE
        }
        cardAdapter.submitState(currentCards, effectiveActiveId, paused)

        // Master Switch Banner state & theme colors
        val primaryContainer = CardUiPalette.themeColor(
            cardMasterSwitch,
            com.google.android.material.R.attr.colorPrimaryContainer,
        )
        val onPrimaryContainer = CardUiPalette.themeColor(
            cardMasterSwitch,
            com.google.android.material.R.attr.colorOnPrimaryContainer,
        )
        val surfaceContainerHigh = CardUiPalette.themeColor(
            cardMasterSwitch,
            com.google.android.material.R.attr.colorSurfaceContainerHigh,
        )
        val onSurface = CardUiPalette.themeColor(
            cardMasterSwitch,
            com.google.android.material.R.attr.colorOnSurface,
        )
        val onSurfaceVariant = CardUiPalette.themeColor(
            cardMasterSwitch,
            com.google.android.material.R.attr.colorOnSurfaceVariant,
        )
        val errorContainer = CardUiPalette.themeColor(
            cardMasterSwitch,
            com.google.android.material.R.attr.colorErrorContainer,
        )
        val onErrorContainer = CardUiPalette.themeColor(
            cardMasterSwitch,
            com.google.android.material.R.attr.colorOnErrorContainer,
        )

        val bgColor: Int
        val titleColor: Int
        val subColor: Int
        val titleText: String
        val defaultSubtitle: String
        val switchChecked: Boolean
        val switchEnabled: Boolean

        when {
            !hasNfcHardware -> {
                bgColor = surfaceContainerHigh
                titleColor = onSurface
                subColor = onSurfaceVariant
                titleText = if (paused) {
                    getString(R.string.master_title_paused)
                } else {
                    getString(R.string.master_title_no_hw)
                }
                defaultSubtitle = if (paused) {
                    getString(R.string.master_sub_paused)
                } else {
                    getString(R.string.master_sub_no_hw)
                }
                switchChecked = !paused && activeCard != null
                switchEnabled = activeCard != null
            }
            !nfcEnabled -> {
                bgColor = errorContainer
                titleColor = onErrorContainer
                subColor = onErrorContainer
                titleText = getString(R.string.master_title_nfc_off)
                defaultSubtitle = getString(R.string.master_sub_nfc_off)
                switchChecked = false
                switchEnabled = false
            }
            activeCard == null -> {
                bgColor = surfaceContainerHigh
                titleColor = onSurface
                subColor = onSurfaceVariant
                titleText = getString(R.string.master_title_empty)
                defaultSubtitle = getString(R.string.master_sub_empty)
                switchChecked = false
                switchEnabled = false
            }
            paused -> {
                bgColor = surfaceContainerHigh
                titleColor = onSurface
                subColor = onSurfaceVariant
                titleText = getString(R.string.master_title_paused)
                defaultSubtitle = getString(R.string.master_sub_paused)
                switchChecked = false
                switchEnabled = true
            }
            status != null && !status.lastAppliedOk && status.statusMessage.isNotBlank() -> {
                bgColor = errorContainer
                titleColor = onErrorContainer
                subColor = onErrorContainer
                titleText = getString(R.string.master_title_empty)
                defaultSubtitle = status.statusMessage
                switchChecked = false
                switchEnabled = true
            }
            else -> {
                bgColor = primaryContainer
                titleColor = onPrimaryContainer
                subColor = onPrimaryContainer
                titleText = getString(R.string.master_title_active)
                defaultSubtitle = getString(R.string.master_sub_active_fmt, activeCard.name)
                switchChecked = true
                switchEnabled = true
            }
        }

        val activeStickyAlt = SystemClock.uptimeMillis() < stickyAltUntilMs
        val effectiveSubtitle = when {
            activeStickyAlt -> getString(R.string.dock_sticky_alt_active)
            !transientSubtitleMessage.isNullOrBlank() -> transientSubtitleMessage!!
            else -> defaultSubtitle
        }

        cardMasterSwitch.setCardBackgroundColor(bgColor)
        tvMasterTitle.text = titleText
        tvMasterTitle.setTextColor(titleColor)
        tvMasterSubtitle.text = effectiveSubtitle
        tvMasterSubtitle.setTextColor(subColor)
        switchMasterEmulation.isEnabled = switchEnabled
        switchMasterEmulation.isChecked = switchChecked
    }

    // =========================================================================
    // Zinwa P26 30-Key Passport Physical Keyboard Shortcuts (Kept Invisibly)
    // =========================================================================

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (hasOpenDialog() || currentFocus is EditText) {
            return super.dispatchKeyEvent(event)
        }

        val keyCode = event.keyCode

        if (event.action == KeyEvent.ACTION_UP && keyCode == consumedDownKeyCode) {
            consumedDownKeyCode = KeyEvent.KEYCODE_UNKNOWN
            return true
        }

        // Track physical ALT_LEFT (scancode 222 on P26 aw95016) & ALT_RIGHT for 2.5s Sticky-Alt
        if (keyCode == KeyEvent.KEYCODE_ALT_LEFT || keyCode == KeyEvent.KEYCODE_ALT_RIGHT) {
            when (event.action) {
                KeyEvent.ACTION_DOWN -> {
                    if (event.repeatCount == 0) {
                        altChordUsed = false
                    }
                }
                KeyEvent.ACTION_UP -> {
                    if (!altChordUsed) {
                        val now = SystemClock.uptimeMillis()
                        if (now < stickyAltUntilMs) {
                            clearStickyAlt()
                        } else {
                            activateStickyAlt()
                        }
                    }
                }
            }
            return super.dispatchKeyEvent(event)
        }

        if (event.action != KeyEvent.ACTION_DOWN) {
            return super.dispatchKeyEvent(event)
        }

        val now = SystemClock.uptimeMillis()
        val wasStickyAlt = now < stickyAltUntilMs
        val isAltActive = event.isAltPressed || wasStickyAlt

        if (event.isAltPressed) {
            altChordUsed = true
        }
        if (wasStickyAlt) {
            clearStickyAlt()
        }

        // 1. Direct KEYCODE_1..KEYCODE_9 or Numpad 1..9
        if (keyCode in KeyEvent.KEYCODE_1..KeyEvent.KEYCODE_9) {
            if (event.repeatCount == 0) {
                selectAndActivateSlot(keyCode - KeyEvent.KEYCODE_1 + 1)
            }
            consumedDownKeyCode = keyCode
            return true
        }
        if (keyCode in KeyEvent.KEYCODE_NUMPAD_1..KeyEvent.KEYCODE_NUMPAD_9) {
            if (event.repeatCount == 0) {
                selectAndActivateSlot(keyCode - KeyEvent.KEYCODE_NUMPAD_1 + 1)
            }
            consumedDownKeyCode = keyCode
            return true
        }

        // 2. Chorded or Sticky Alt + P26 Passport Numpad Block (W/E/R/S/D/F/Z/X/C -> 1..9)
        if (isAltActive) {
            val mappedSlot = CardUiPalette.P26_ALT_KEYCODE_TO_SLOT[keyCode]
            if (mappedSlot != null) {
                if (event.repeatCount == 0) {
                    selectAndActivateSlot(mappedSlot)
                }
                consumedDownKeyCode = keyCode
                return true
            }
        }

        val uniChar = event.unicodeChar
        if (uniChar in '1'.code..'9'.code) {
            if (event.repeatCount == 0) {
                selectAndActivateSlot(uniChar - '0'.code)
            }
            consumedDownKeyCode = keyCode
            return true
        }

        // 3. Single-key shortcuts (when Alt is NOT active)
        if (!isAltActive) {
            when (keyCode) {
                KeyEvent.KEYCODE_J -> {
                    if (event.repeatCount == 0) {
                        switchRelativeCard(-1)
                    }
                    consumedDownKeyCode = keyCode
                    return true
                }

                KeyEvent.KEYCODE_K -> {
                    if (event.repeatCount == 0) {
                        switchRelativeCard(+1)
                    }
                    consumedDownKeyCode = keyCode
                    return true
                }

                KeyEvent.KEYCODE_SPACE -> {
                    if (event.repeatCount == 0) {
                        togglePauseForPayment()
                    }
                    consumedDownKeyCode = keyCode
                    return true
                }

                KeyEvent.KEYCODE_N -> {
                    if (event.repeatCount == 0) {
                        openScanDialog(diagnosticOnly = false)
                    }
                    consumedDownKeyCode = keyCode
                    return true
                }

                KeyEvent.KEYCODE_D -> {
                    if (event.repeatCount == 0) {
                        openScanDialog(diagnosticOnly = true)
                    }
                    consumedDownKeyCode = keyCode
                    return true
                }

                KeyEvent.KEYCODE_E -> {
                    if (event.repeatCount == 0) {
                        openEditorForActiveOrNew()
                    }
                    consumedDownKeyCode = keyCode
                    return true
                }

                KeyEvent.KEYCODE_I -> {
                    if (event.repeatCount == 0) {
                        val active = resolveActiveCard()
                        if (active != null) {
                            openDetailLogsDialog(active.id)
                        } else {
                            openScanDialog(diagnosticOnly = false)
                        }
                    }
                    consumedDownKeyCode = keyCode
                    return true
                }

                KeyEvent.KEYCODE_DEL,
                KeyEvent.KEYCODE_FORWARD_DEL -> {
                    if (event.repeatCount == 0) {
                        confirmDeleteActiveCard()
                    }
                    consumedDownKeyCode = keyCode
                    return true
                }
            }
        }

        return super.dispatchKeyEvent(event)
    }

    private fun activateStickyAlt() {
        stickyAltUntilMs = SystemClock.uptimeMillis() + STICKY_ALT_DURATION_MS
        mainHandler.removeCallbacks(clearStickyAltRunnable)
        mainHandler.postDelayed(clearStickyAltRunnable, STICKY_ALT_DURATION_MS)
        renderWalletState()
    }

    private fun clearStickyAlt() {
        stickyAltUntilMs = 0L
        mainHandler.removeCallbacks(clearStickyAltRunnable)
        renderWalletState()
    }

    // =========================================================================
    // Card Switching, Pause Handoff & Dialog Launchers
    // =========================================================================

    private fun selectAndActivateSlot(slot: Int) {
        val target = currentCards.firstOrNull { it.slotNumber == slot }
        if (target == null) {
            showInlineFeedback(getString(R.string.feedback_slot_empty, slot))
            return
        }
        activateCardProfile(target, showFeedback = true)
        val index = currentCards.indexOfFirst { it.id == target.id }
        if (index >= 0) {
            rvCardList.smoothScrollToPosition(index)
        }
    }

    private fun switchRelativeCard(delta: Int) {
        if (currentCards.isEmpty()) return
        val active = resolveActiveCard()
        val curIdx = currentCards.indexOfFirst { it.id == active?.id }.let { if (it < 0) 0 else it }
        val nextIdx = (curIdx + delta + currentCards.size) % currentCards.size
        val nextCard = currentCards[nextIdx]
        activateCardProfile(nextCard, showFeedback = true)
        rvCardList.smoothScrollToPosition(nextIdx)
    }

    private fun activateCardProfile(card: DoorCard, showFeedback: Boolean) {
        performTactileTick()
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                repository.setActiveCard(card.id, true)
                controller.activateCard(card)
            }
            if (showFeedback) {
                showInlineFeedback(
                    getString(R.string.feedback_slot_switched, card.slotNumber, card.name)
                )
            }
        }
    }

    private fun togglePauseForPayment() {
        if (currentCards.isEmpty()) {
            openScanDialog(diagnosticOnly = false)
            return
        }
        performTactileTick()
        val willPause = !currentIsPaused
        val active = resolveActiveCard()
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                if (willPause) {
                    repository.setPausedForPayment(true)
                    controller.pauseForPayment()
                } else {
                    repository.setPausedForPayment(false)
                    if (active != null) {
                        controller.activateCard(active)
                    } else {
                        controller.syncFromRepository()
                    }
                }
            }
            if (willPause) {
                showInlineFeedback(getString(R.string.feedback_paused_for_pay))
            } else if (active != null) {
                showInlineFeedback(getString(R.string.feedback_resumed_card, active.name))
            }
        }
    }

    private fun showInlineFeedback(message: String) {
        mainHandler.removeCallbacks(hideFeedbackRunnable)
        transientSubtitleMessage = message
        renderWalletState()
        mainHandler.postDelayed(hideFeedbackRunnable, TAP_FEEDBACK_VISIBLE_MS)
    }

    private fun performTactileTick() {
        runCatching {
            val vm = getSystemService(VibratorManager::class.java)
            val vibrator: Vibrator? = vm?.defaultVibrator ?: getSystemService(Vibrator::class.java)
            vibrator?.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
        }
    }

    private fun hasOpenDialog(): Boolean =
        activeDeleteAlertDialog?.isShowing == true ||
            supportFragmentManager.fragments.any { it is DialogFragment && it.dialog?.isShowing == true }

    private fun openScanDialog(diagnosticOnly: Boolean) {
        if (supportFragmentManager.findFragmentByTag(ScanCardDialogFragment.TAG) != null) return
        clearStickyAlt()
        ScanCardDialogFragment.newInstance(diagnosticOnly)
            .show(supportFragmentManager, ScanCardDialogFragment.TAG)
    }

    private fun openEditorForActiveOrNew() {
        val active = resolveActiveCard()
        openEditorDialog(active?.id ?: 0L)
    }

    fun openEditorDialog(cardId: Long) {
        if (supportFragmentManager.findFragmentByTag(CardEditorDialogFragment.TAG) != null) return
        clearStickyAlt()
        CardEditorDialogFragment.newInstance(cardId)
            .show(supportFragmentManager, CardEditorDialogFragment.TAG)
    }

    private fun openDetailLogsDialog(cardId: Long) {
        if (supportFragmentManager.findFragmentByTag(CardDetailLogsDialogFragment.TAG) != null) return
        clearStickyAlt()
        CardDetailLogsDialogFragment.newInstance(cardId)
            .show(supportFragmentManager, CardDetailLogsDialogFragment.TAG)
    }

    private fun confirmDeleteActiveCard() {
        val active = resolveActiveCard() ?: return
        if (activeDeleteAlertDialog?.isShowing == true) return
        clearStickyAlt()
        activeDeleteAlertDialog = MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_P26NfcWallet_Dialog)
            .setTitle(R.string.delete_confirm_title)
            .setMessage(getString(R.string.delete_confirm_msg_fmt, active.slotNumber, active.name))
            .setNegativeButton(R.string.btn_cancel, null)
            .setPositiveButton(R.string.delete_confirm_yes) { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        repository.deleteCard(active.id)
                        controller.syncFromRepository()
                    }
                }
            }
            .setOnDismissListener {
                activeDeleteAlertDialog = null
            }
            .show()
    }
}
