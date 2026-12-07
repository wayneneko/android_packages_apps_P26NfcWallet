//
// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0
//

package org.p26.nfcwallet.ui

import android.content.Intent
import android.graphics.drawable.GradientDrawable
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
import android.widget.LinearLayout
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
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.p26.nfcwallet.R
import org.p26.nfcwallet.data.CardRepository
import org.p26.nfcwallet.model.DoorCard
import org.p26.nfcwallet.model.EmulationStatus
import org.p26.nfcwallet.nfc.NfcEmulationController
import org.p26.nfcwallet.ui.views.SkeuomorphicCardView

/**
 * 1:1 Square Main Activity (`498dp x 498dp` BB10 Skeuomorphic Pass Stage)
 * with Zinwa P26 30-Key Passport Keyboard & Capacitive Touchpad Engine.
 */
class WalletMainActivity : AppCompatActivity() {

    companion object {
        private const val STICKY_ALT_DURATION_MS = 2500L
        private const val TAP_FEEDBACK_VISIBLE_MS = 2200L
    }

    private lateinit var repository: CardRepository
    private lateinit var controller: NfcEmulationController

    private lateinit var systemRoot: View
    private lateinit var headerStatusContainer: View
    private lateinit var viewStatusDot: View
    private lateinit var tvLiveStatus: TextView
    private lateinit var btnHeaderPause: TextView
    private lateinit var btnHeaderScan: TextView

    private lateinit var activeCardView: SkeuomorphicCardView
    private lateinit var btnRailToggle: LinearLayout
    private lateinit var tvRailToggleTitle: TextView
    private lateinit var btnRailEdit: LinearLayout
    private lateinit var btnRailDiagnose: LinearLayout

    private lateinit var tvDockLabel: TextView
    private lateinit var tvTapFeedback: TextView
    private lateinit var rvCardDock: RecyclerView
    private lateinit var dockAdapter: CardDockAdapter

    // Live UI state snapshot
    private var currentCards: List<DoorCard> = emptyList()
    private var currentActiveCardId: Long? = null
    private var currentIsPaused: Boolean = false
    private var currentEmulationStatus: EmulationStatus? = null

    // P26 Passport Sticky-Alt & Keyboard Engine State
    private val mainHandler = Handler(Looper.getMainLooper())
    private var stickyAltUntilMs: Long = 0L
    private var altChordUsed: Boolean = false
    private var consumedDownKeyCode: Int = KeyEvent.KEYCODE_UNKNOWN
    private var activeDeleteAlertDialog: AlertDialog? = null

    private val clearStickyAltRunnable = Runnable {
        stickyAltUntilMs = 0L
        refreshDockHeaderLabel()
    }

    private val hideFeedbackRunnable = Runnable {
        tvTapFeedback.animate().alpha(0f).setDuration(240L).start()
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
        // Re-sync NFC status whenever returning from system settings or screen lock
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
        headerStatusContainer = findViewById(R.id.headerStatusContainer)
        viewStatusDot = findViewById(R.id.viewStatusDot)
        tvLiveStatus = findViewById(R.id.tvLiveStatus)
        btnHeaderPause = findViewById(R.id.btnHeaderPause)
        btnHeaderScan = findViewById(R.id.btnHeaderScan)

        activeCardView = findViewById(R.id.activeCardView)
        btnRailToggle = findViewById(R.id.btnRailToggle)
        tvRailToggleTitle = findViewById(R.id.tvRailToggleTitle)
        btnRailEdit = findViewById(R.id.btnRailEdit)
        btnRailDiagnose = findViewById(R.id.btnRailDiagnose)

        tvDockLabel = findViewById(R.id.tvDockLabel)
        tvTapFeedback = findViewById(R.id.tvTapFeedback)
        rvCardDock = findViewById(R.id.rvCardDock)

        dockAdapter = CardDockAdapter(
            onCardClicked = { card -> activateCardProfile(card, showFeedback = true) },
            onCardLongClicked = { card -> openEditorDialog(card.id) },
            onAddTileClicked = { openScanDialog(diagnosticOnly = false) },
        )
        rvCardDock.layoutManager = LinearLayoutManager(this, RecyclerView.HORIZONTAL, false)
        rvCardDock.adapter = dockAdapter
        rvCardDock.itemAnimator = null
    }

    private fun setupEdgeToEdgeInsets() {
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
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
        headerStatusContainer.setOnClickListener {
            val hasNfcHardware = NfcAdapter.getDefaultAdapter(applicationContext) != null
            val status = currentEmulationStatus
            if (hasNfcHardware && status != null && !status.isNfcEnabled) {
                runCatching {
                    startActivity(Intent(Settings.ACTION_NFC_SETTINGS))
                }
            }
        }

        btnHeaderPause.setOnClickListener {
            togglePauseForPayment()
        }

        btnHeaderScan.setOnClickListener {
            openScanDialog(diagnosticOnly = false)
        }

        activeCardView.onRfPreviewClickListener = {
            triggerRfPulsePreview()
        }

        activeCardView.setOnClickListener {
            val active = resolveActiveCard()
            if (active != null) {
                openDetailLogsDialog(active.id)
            } else {
                openScanDialog(diagnosticOnly = false)
            }
        }

        activeCardView.setOnLongClickListener {
            val active = resolveActiveCard()
            if (active != null) {
                openEditorDialog(active.id)
                true
            } else {
                false
            }
        }

        btnRailToggle.setOnClickListener {
            if (currentCards.isEmpty()) {
                openScanDialog(diagnosticOnly = false)
            } else {
                togglePauseForPayment()
            }
        }

        btnRailEdit.setOnClickListener {
            openEditorForActiveOrNew()
        }

        btnRailDiagnose.setOnClickListener {
            openScanDialog(diagnosticOnly = true)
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
                        activeCardView.triggerRfPulse()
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

        activeCardView.bindCard(activeCard, paused)
        dockAdapter.submitState(currentCards, effectiveActiveId, paused)

        headerStatusContainer.isClickable = hasNfcHardware && !nfcEnabled
        headerStatusContainer.isFocusable = hasNfcHardware && !nfcEnabled

        // Status Dot & Header Subtitle
        val dotColor: Int
        val statusText: String
        val statusTextColor: Int

        when {
            !hasNfcHardware -> {
                dotColor = if (paused) 0xFFFBBF24.toInt() else 0xFF9CA3AF.toInt()
                statusText = if (paused) {
                    getString(R.string.status_paused_gpay)
                } else {
                    status?.statusMessage?.takeIf { it.isNotBlank() }
                        ?: getString(R.string.status_nfc_unavailable)
                }
                statusTextColor = getColor(if (paused) R.color.accent_amber else R.color.text_muted)
            }
            !nfcEnabled -> {
                dotColor = 0xFFFB7185.toInt()
                statusText = getString(R.string.status_nfc_disabled)
                statusTextColor = getColor(R.color.accent_rose)
            }
            activeCard == null -> {
                dotColor = 0xFF9CA3AF.toInt()
                statusText = getString(R.string.status_wallet_empty)
                statusTextColor = getColor(R.color.text_muted)
            }
            paused -> {
                dotColor = 0xFFFBBF24.toInt()
                statusText = getString(R.string.status_paused_gpay)
                statusTextColor = getColor(R.color.accent_amber)
            }
            else -> {
                dotColor = 0xFF34D399.toInt()
                statusText = getString(R.string.status_ready_screen_off)
                statusTextColor = getColor(R.color.accent_emerald)
            }
        }

        viewStatusDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(dotColor)
        }
        tvLiveStatus.text = statusText
        tvLiveStatus.setTextColor(statusTextColor)

        // Header & Rail Pause/Resume Buttons
        if (paused) {
            btnHeaderPause.text = getString(R.string.btn_resume_access)
            btnHeaderPause.setTextColor(getColor(R.color.accent_emerald))
            tvRailToggleTitle.text = getString(R.string.rail_resume_title)
            tvRailToggleTitle.setTextColor(getColor(R.color.accent_emerald))
        } else {
            btnHeaderPause.text = getString(R.string.btn_yield_payment)
            btnHeaderPause.setTextColor(getColor(R.color.accent_amber_soft))
            tvRailToggleTitle.text = getString(R.string.rail_pause_title)
            tvRailToggleTitle.setTextColor(getColor(R.color.accent_amber_soft))
        }
    }

    // =========================================================================
    // Zinwa P26 30-Key Passport Physical Keyboard & Capacitive Touchpad Engine
    // =========================================================================

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (hasOpenDialog() || currentFocus is EditText) {
            return super.dispatchKeyEvent(event)
        }

        val keyCode = event.keyCode

        // Consume matching ACTION_UP for shortcut keys handled on ACTION_DOWN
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

        // Also support KCM-translated unicode digit '1'..'9'
        val uniChar = event.unicodeChar
        if (uniChar in '1'.code..'9'.code) {
            if (event.repeatCount == 0) {
                selectAndActivateSlot(uniChar - '0'.code)
            }
            consumedDownKeyCode = keyCode
            return true
        }

        // 3. Single-key BB10 shortcuts (when Alt is NOT active)
        if (!isAltActive) {
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    val focused = currentFocus
                    if ((focused == null || focused.id == R.id.activeCardView) && currentCards.isNotEmpty()) {
                        if (event.repeatCount == 0) {
                            switchRelativeCard(-1)
                        }
                        consumedDownKeyCode = keyCode
                        return true
                    }
                }

                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    val focused = currentFocus
                    if ((focused == null || focused.id == R.id.activeCardView) && currentCards.isNotEmpty()) {
                        if (event.repeatCount == 0) {
                            switchRelativeCard(+1)
                        }
                        consumedDownKeyCode = keyCode
                        return true
                    }
                }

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

                KeyEvent.KEYCODE_T -> {
                    if (event.repeatCount == 0) {
                        triggerRfPulsePreview()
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

                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    val focused = currentFocus
                    val isSecondaryButtonFocused = focused != null &&
                        focused.id != R.id.activeCardView &&
                        focused.isClickable
                    if (isSecondaryButtonFocused) {
                        return super.dispatchKeyEvent(event)
                    }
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
        refreshDockHeaderLabel()
    }

    private fun clearStickyAlt() {
        stickyAltUntilMs = 0L
        mainHandler.removeCallbacks(clearStickyAltRunnable)
        refreshDockHeaderLabel()
    }

    private fun refreshDockHeaderLabel() {
        val activeSticky = SystemClock.uptimeMillis() < stickyAltUntilMs
        if (activeSticky) {
            tvDockLabel.text = getString(R.string.dock_sticky_alt_active)
            tvDockLabel.setTextColor(getColor(R.color.accent_amber))
        } else {
            tvDockLabel.text = getString(R.string.dock_section_label)
            tvDockLabel.setTextColor(getColor(R.color.text_muted))
        }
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
            rvCardDock.smoothScrollToPosition(index)
        }
    }

    private fun switchRelativeCard(delta: Int) {
        if (currentCards.isEmpty()) return
        val active = resolveActiveCard()
        val curIdx = currentCards.indexOfFirst { it.id == active?.id }.let { if (it < 0) 0 else it }
        val nextIdx = (curIdx + delta + currentCards.size) % currentCards.size
        val nextCard = currentCards[nextIdx]
        activateCardProfile(nextCard, showFeedback = true)
        rvCardDock.smoothScrollToPosition(nextIdx)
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
        tvTapFeedback.text = message
        tvTapFeedback.animate().cancel()
        tvTapFeedback.alpha = 1f
        mainHandler.postDelayed(hideFeedbackRunnable, TAP_FEEDBACK_VISIBLE_MS)
    }

    private fun performTactileTick() {
        runCatching {
            val vm = getSystemService(VibratorManager::class.java)
            val vibrator: Vibrator? = vm?.defaultVibrator ?: getSystemService(Vibrator::class.java)
            vibrator?.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
        }
    }

    private fun triggerRfPulsePreview() {
        activeCardView.triggerRfPulse()
        performTactileTick()
        showInlineFeedback(getString(R.string.feedback_rf_preview))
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
