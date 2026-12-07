//
// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0
//

package org.p26.nfcwallet.nfc

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.nfc.NdefMessage
import android.nfc.NfcAdapter
import android.nfc.NfcOemExtension
import android.nfc.OemLogItems
import android.nfc.Tag
import android.nfc.cardemulation.ApduServiceInfo
import android.nfc.cardemulation.CardEmulation
import android.os.VibrationEffect
import android.os.VibratorManager
import android.service.quicksettings.TileService
import android.util.Log
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.function.Consumer
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.p26.nfcwallet.data.CardRepository
import org.p26.nfcwallet.model.DoorCard
import org.p26.nfcwallet.model.EmulationStatus
import org.p26.nfcwallet.model.SakCompatMode
import org.p26.nfcwallet.tile.P26NfcTileService
import org.p26.nfcwallet.util.HexUtils

/**
 * Coordinates ST21NFC Listen-A emulation (`NfcOemExtension.emulateNfcTechnologyATag`),
 * DH/Default routing table handoff (`overwriteRoutingTable`), dynamic HCE AID registration,
 * and non-blocking RF tap telemetry.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NfcEmulationController private constructor(
    context: Context,
) {
    private val appContext: Context =
        (context.applicationContext ?: context).createDeviceProtectedStorageContext()

    private val repository: CardRepository
        get() = CardRepository.getInstance(appContext)

    private val serialDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val controllerScope = CoroutineScope(SupervisorJob() + serialDispatcher)

    private val callbackExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "P26NfcOemCallback").apply { isDaemon = true }
    }
    private val callbackRegistered = AtomicBoolean(false)
    @Volatile
    private var uiForegroundActive: Boolean = false
    private val callbackLock = Any()
    private val lastTapAtMs = AtomicLong(0L)

    @Volatile
    private var isPhysicalTagConnected: Boolean = false

    @Volatile
    private var lastAppliedTarget: AppliedHardwareTarget? = null

    private var lastTileSnapshotKey: String? = null

    private val _statusFlow = MutableStateFlow(
        EmulationStatus(
            activeCardId = null,
            isPausedForPayment = false,
            isNfcEnabled = false,
            lastAppliedOk = false,
            statusMessage = "",
            lastRfTapAtMs = 0L,
        )
    )
    val statusFlow: StateFlow<EmulationStatus> = _statusFlow.asStateFlow()

    private val _rfPulseEvents = MutableSharedFlow<Long>(
        replay = 0,
        extraBufferCapacity = 4,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val rfPulseEvents: SharedFlow<Long> = _rfPulseEvents.asSharedFlow()

    private data class AppliedHardwareTarget(
        val isPaused: Boolean,
        val cardId: Long?,
        val uidHex: String,
        val atqaHex: String,
        val sakByte: Int,
        val sakCompatMode: SakCompatMode,
        val customAidHex: String,
        val customApduResponseHex: String,
        val ratsTb1: Int,
        val histBytesHex: String,
    ) {
        companion object {
            fun from(paused: Boolean, card: DoorCard?): AppliedHardwareTarget {
                if (paused || card == null) {
                    return AppliedHardwareTarget(
                        isPaused = paused,
                        cardId = null,
                        uidHex = "",
                        atqaHex = "",
                        sakByte = 0,
                        sakCompatMode = SakCompatMode.AUTO,
                        customAidHex = "",
                        customApduResponseHex = "",
                        ratsTb1 = 0,
                        histBytesHex = "",
                    )
                }
                return AppliedHardwareTarget(
                    isPaused = false,
                    cardId = card.id,
                    uidHex = card.uidHex,
                    atqaHex = card.atqaHex,
                    sakByte = card.sakByte,
                    sakCompatMode = card.sakCompatMode,
                    customAidHex = card.customAidHex,
                    customApduResponseHex = card.customApduResponseHex,
                    ratsTb1 = card.ratsTb1,
                    histBytesHex = card.histBytesHex,
                )
            }
        }
    }

    /**
     * Implements ALL 29 callbacks of [NfcOemExtension.Callback].
     * Every synchronous [Consumer] callback completes immediately on [callbackExecutor]
     * without I/O so `NfcService`'s 2000ms watchdog is never blocked.
     */
    private val oemCallback = object : NfcOemExtension.Callback {
        override fun onTagConnected(connected: Boolean) {
            isPhysicalTagConnected = connected
        }

        override fun onStateUpdated(state: Int) {
            when (state) {
                NfcAdapter.STATE_ON -> syncFromRepository(force = true)
                NfcAdapter.STATE_OFF, NfcAdapter.STATE_TURNING_OFF -> onAdapterStateChanged(state)
            }
        }

        override fun onApplyRouting(isSkipped: Consumer<Boolean>) {
            isSkipped.accept(false)
        }

        override fun onNdefRead(isSkipped: Consumer<Boolean>) {
            isSkipped.accept(false)
        }

        override fun onEnableRequested(isAllowed: Consumer<Boolean>) {
            isAllowed.accept(true)
        }

        override fun onDisableRequested(isAllowed: Consumer<Boolean>) {
            isAllowed.accept(true)
        }

        override fun onBootStarted() {}

        override fun onEnableStarted() {}

        override fun onDisableStarted() {
            lastAppliedTarget = null
        }

        override fun onBootFinished(status: Int) {
            if (status == NfcOemExtension.STATUS_OK) {
                syncFromRepository(force = true)
            }
        }

        override fun onEnableFinished(status: Int) {
            if (status == NfcOemExtension.STATUS_OK) {
                syncFromRepository(force = true)
            }
        }

        override fun onDisableFinished(status: Int) {
            onAdapterStateChanged(NfcAdapter.STATE_OFF)
        }

        override fun onTagDispatch(isSkipped: Consumer<Boolean>) {
            isSkipped.accept(false)
        }

        override fun onRoutingChanged(isCommitRoutingSkipped: Consumer<Boolean>) {
            isCommitRoutingSkipped.accept(false)
        }

        override fun onRoutingChangeCompleted() {}

        override fun onHceEventReceived(action: Int) {}

        override fun onReaderOptionChanged(enabled: Boolean) {}

        override fun onCardEmulationActivated(isActivated: Boolean) {
            if (isActivated) {
                handleRfActivationSignal(isCardEmulationActivated = true)
            }
        }

        override fun onRfFieldDetected(isActive: Boolean) {
            if (isActive) {
                handleRfActivationSignal(isCardEmulationActivated = false)
            }
        }

        override fun onRfDiscoveryStarted(isDiscoveryStarted: Boolean) {}

        override fun onEeListenActivated(isActivated: Boolean) {}

        override fun onEeUpdated() {}

        override fun onGetOemAppSearchIntent(
            packages: List<String>,
            intentConsumer: Consumer<Intent?>,
        ) {
            intentConsumer.accept(null)
        }

        override fun onNdefMessage(
            tag: Tag,
            message: NdefMessage,
            hasOemExecutableContent: Consumer<Boolean>,
        ) {
            hasOemExecutableContent.accept(false)
        }

        override fun onLaunchHceAppChooserActivity(
            selectedAid: String,
            services: List<ApduServiceInfo>,
            failedComponent: ComponentName,
            category: String,
        ) {}

        override fun onLaunchHceTapAgainDialog(
            service: ApduServiceInfo,
            category: String,
        ) {}

        override fun onRoutingTableFull() {
            Log.w(TAG, "NFC routing table reported full by NfcOemExtension")
        }

        override fun onLogEventNotified(item: OemLogItems) {}

        override fun onExtractOemPackages(
            message: NdefMessage,
            packageConsumer: Consumer<List<String>>,
        ) {
            packageConsumer.accept(emptyList())
        }
    }

    init {
        controllerScope.launch {
            combine(
                repository.cardsFlow,
                repository.activeCardIdFlow,
                repository.isPausedFlow,
            ) { cards, activeId, paused ->
                Triple(cards, activeId, paused)
            }.collect {
                syncInternal(force = false)
            }
        }
    }

    /**
     * Scopes [NfcOemExtension.Callback] strictly to active [org.p26.nfcwallet.ui.WalletMainActivity]
     * foreground visibility.
     *
     * CRITICAL: `NfcService` attaches an `IBinder.DeathRecipient` (`mOemExtensionCbDeathRecipient`)
     * to any registered `INfcOemExtensionCallback` and invokes `restartStack()` if that client
     * process dies while still registered — rebooting `ST21NFC` and wiping `LA_NFCID1` (`0x33`).
     * Unregistering synchronously in `Activity.onPause()` unlinks that death recipient before the
     * app can be swiped away from Recents / Active Frames or killed by LMK, allowing `ST21NFC` to
     * keep emulating the door card in hardware at 0 MB app RAM even after the app is killed.
     */
    fun setUiForegroundActive(active: Boolean) {
        uiForegroundActive = active
        val adapter = NfcAdapter.getDefaultAdapter(appContext) ?: return
        if (active) {
            if (adapter.isEnabled) {
                registerOemCallbackIfForeground(adapter)
            }
        } else {
            unregisterOemCallbackNow(adapter)
        }
    }

    /**
     * Checks `NfcOemExtension.getRoutingStatus()` when woken in background (e.g. Quick Settings)
     * to detect if `NfcService` restarted while this process was dead, re-applying the active card
     * only when needed.
     */
    fun ensureSyncedWithNfcStack(): Job {
        return controllerScope.launch {
            val adapter = NfcAdapter.getDefaultAdapter(appContext) ?: return@launch
            if (!adapter.isEnabled) return@launch
            val paused = repository.isPausedForPayment()
            val activeCard = repository.getActiveCard()
            if (!paused && activeCard != null) {
                val needsHardwareRestore = lastAppliedTarget == null || !isHardwareRoutedToDh(adapter)
                if (needsHardwareRestore) {
                    Log.i(TAG, "Detected unapplied or reset NFC routing; restoring active door card ${activeCard.id}")
                    syncInternal(force = true)
                }
            }
        }
    }

    /**
     * Synchronizes NCI Listen-A parameters, routing table, dynamic HCE AIDs, and QS tile
     * from [CardRepository].
     */
    @JvmOverloads
    fun syncFromRepository(force: Boolean = false): Job {
        return controllerScope.launch {
            syncInternal(force = force)
        }
    }

    /**
     * Marks [card] as the active unpaused door card in [CardRepository] and immediately
     * applies its Listen-A emulation parameters to ST21NFC.
     */
    fun activateCard(card: DoorCard): Job {
        return controllerScope.launch {
            repository.setActiveCard(card.id, unpause = true)
            syncInternal(force = true)
        }
    }

    /**
     * Pauses door card emulation so standard HCE payment services (Google Wallet) reclaim
     * default NFC routing.
     */
    fun pauseForPayment(): Job {
        return controllerScope.launch {
            repository.setPausedForPayment(true)
            syncInternal(force = true)
        }
    }

    /**
     * Updates controller state when NFC adapter transitions to `STATE_OFF` / `STATE_ON`.
     */
    fun onAdapterStateChanged(state: Int): Job {
        return controllerScope.launch {
            if (state == NfcAdapter.STATE_ON) {
                syncInternal(force = true)
            } else if (state == NfcAdapter.STATE_OFF || state == NfcAdapter.STATE_TURNING_OFF) {
                lastAppliedTarget = null
                val paused = repository.isPausedForPayment()
                val activeCard = repository.getActiveCard()
                _statusFlow.value = _statusFlow.value.copy(
                    activeCardId = activeCard?.id,
                    isPausedForPayment = paused,
                    isNfcEnabled = false,
                    lastAppliedOk = false,
                    statusMessage = localizedText("NFC 未开启", "NFC Off"),
                )
                requestTileRefresh()
            }
        }
    }

    /**
     * Called by [P26HostApduService] when an HCE SELECT/APDU exchange completes so
     * RF ripple animation, haptics, SQLite tap persistence, and debounce state run
     * asynchronously on [controllerScope] without blocking real-time ISO-DEP FWT.
     */
    fun notifyHceTap(cardId: Long, timestampMs: Long = System.currentTimeMillis()) {
        controllerScope.launch {
            val prev = lastTapAtMs.get()
            val shouldRecord = prev == 0L || abs(timestampMs - prev) >= TAP_DEBOUNCE_MS
            lastTapAtMs.set(maxOf(prev, timestampMs))
            if (shouldRecord) {
                vibrateClick()
                runCatching {
                    repository.recordCardTap(cardId, MODE_LABEL_HCE_APDU, timestampMs)
                }.onFailure { e ->
                    Log.w(TAG, "Failed to log HCE-APDU tap for card $cardId", e)
                }
                _rfPulseEvents.tryEmit(timestampMs)
            }
            if (_statusFlow.value.activeCardId == cardId) {
                _statusFlow.value = _statusFlow.value.copy(lastRfTapAtMs = timestampMs)
            }
        }
    }

    private fun handleRfActivationSignal(isCardEmulationActivated: Boolean) {
        if (isPhysicalTagConnected) return
        val now = System.currentTimeMillis()
        controllerScope.launch {
            if (repository.isPausedForPayment()) return@launch
            val activeCard = repository.getActiveCard() ?: return@launch
            val prev = lastTapAtMs.get()
            if (prev != 0L && abs(now - prev) < TAP_DEBOUNCE_MS) {
                lastTapAtMs.set(maxOf(prev, now))
                return@launch
            }
            lastTapAtMs.set(maxOf(prev, now))

            vibrateClick()
            val modeLabel = when {
                activeCard.hasCustomApdu -> "ISO-DEP"
                activeCard.sakCompatMode == SakCompatMode.ISO_DEP_20 -> "UID+ISO"
                activeCard.sakCompatMode == SakCompatMode.RAW_SAK -> "RAW-SAK"
                isCardEmulationActivated -> "UID-CE"
                else -> "UID-RF"
            }
            runCatching {
                repository.recordCardTap(activeCard.id, modeLabel, now)
            }.onFailure { e ->
                Log.w(TAG, "Failed to record card tap for card ${activeCard.id}", e)
            }
            _statusFlow.value = _statusFlow.value.copy(lastRfTapAtMs = now)
            _rfPulseEvents.tryEmit(now)
        }
    }

    private suspend fun syncInternal(force: Boolean) {
        val paused = repository.isPausedForPayment()
        val cards = repository.getCards()
        val activeCard = if (cards.isEmpty()) null else repository.getActiveCard()
        val tileKey = "$paused|${cards.size}|${activeCard?.id}|${activeCard?.slotNumber}|${activeCard?.name}"

        val adapter = NfcAdapter.getDefaultAdapter(appContext)
        if (adapter == null) {
            lastAppliedTarget = null
            _statusFlow.value = _statusFlow.value.copy(
                activeCardId = activeCard?.id,
                isPausedForPayment = paused,
                isNfcEnabled = false,
                lastAppliedOk = false,
                statusMessage = localizedText("设备不支持 NFC", "NFC Unavailable"),
            )
            requestTileRefreshIfNeeded(tileKey, force)
            return
        }

        if (uiForegroundActive && adapter.isEnabled) {
            registerOemCallbackIfForeground(adapter)
        } else if (!adapter.isEnabled) {
            callbackRegistered.set(false)
        }

        if (!adapter.isEnabled) {
            lastAppliedTarget = null
            _statusFlow.value = _statusFlow.value.copy(
                activeCardId = activeCard?.id,
                isPausedForPayment = paused,
                isNfcEnabled = false,
                lastAppliedOk = false,
                statusMessage = localizedText("NFC 未开启", "NFC Off"),
            )
            requestTileRefreshIfNeeded(tileKey, force)
            return
        }

        val desiredTarget = AppliedHardwareTarget.from(paused, activeCard)
        val stackStillRouted = paused || activeCard == null || isHardwareRoutedToDh(adapter)
        if (!force && _statusFlow.value.lastAppliedOk && desiredTarget == lastAppliedTarget && stackStillRouted) {
            // Card metadata (e.g. name, skin, or tap counter) may have changed without altering RF parameters.
            _statusFlow.value = _statusFlow.value.copy(
                activeCardId = activeCard?.id,
                isPausedForPayment = paused,
                isNfcEnabled = true,
            )
            requestTileRefreshIfNeeded(tileKey, force = false)
            return
        }

        syncDynamicHceAids(adapter, activeCard, paused)

        if (paused || activeCard == null) {
            val appliedOk = releaseEmulationForPayment(adapter)
            lastAppliedTarget = if (appliedOk) desiredTarget else null
            val message = when {
                paused -> localizedText("已暂停 · Google Pay 优先", "Paused · Pay Ready")
                cards.isEmpty() -> localizedText("卡包为空 · 请添加门禁卡", "Empty · Add a door card")
                else -> localizedText("未选择激活卡片", "No active card selected")
            }
            _statusFlow.value = _statusFlow.value.copy(
                activeCardId = activeCard?.id,
                isPausedForPayment = paused,
                isNfcEnabled = true,
                lastAppliedOk = appliedOk,
                statusMessage = message,
            )
            requestTileRefreshIfNeeded(tileKey, force = true)
            return
        }

        val (appliedOk, statusMsg) = applyCardEmulation(adapter, activeCard)
        lastAppliedTarget = if (appliedOk) desiredTarget else null
        _statusFlow.value = _statusFlow.value.copy(
            activeCardId = activeCard.id,
            isPausedForPayment = false,
            isNfcEnabled = true,
            lastAppliedOk = appliedOk,
            statusMessage = statusMsg,
        )
        requestTileRefreshIfNeeded(tileKey, force = true)
    }

    private fun syncDynamicHceAids(
        adapter: NfcAdapter,
        activeCard: DoorCard?,
        paused: Boolean,
    ) {
        val hceComponent = ComponentName(appContext, P26HostApduService::class.java)
        val cardEmulation = runCatching { CardEmulation.getInstance(adapter) }.getOrNull() ?: return
        if (!paused && activeCard != null && activeCard.hasCustomApdu && HexUtils.isValidAidHex(activeCard.customAidHex)) {
            val normalizedAid = runCatching { HexUtils.normalizeHex(activeCard.customAidHex) }.getOrDefault("")
            if (normalizedAid.isNotEmpty()) {
                runCatching {
                    cardEmulation.registerAidsForService(
                        hceComponent,
                        CardEmulation.CATEGORY_OTHER,
                        listOf(normalizedAid),
                    )
                }.onFailure { e ->
                    Log.w(TAG, "Failed to register dynamic HCE AID $normalizedAid", e)
                }
                return
            }
        }
        runCatching {
            cardEmulation.removeAidsForService(hceComponent, CardEmulation.CATEGORY_OTHER)
        }.onFailure { e ->
            Log.w(TAG, "Failed to remove dynamic HCE AIDs", e)
        }
    }

    private suspend fun applyCardEmulation(
        adapter: NfcAdapter,
        card: DoorCard,
    ): Pair<Boolean, String> {
        val cfg = try {
            NciParamMapper.mapDoorCard(card)
        } catch (e: IllegalArgumentException) {
            Log.e(TAG, "Invalid NCI config on card ${card.id}: ${e.message}")
            return false to localizedText("卡号格式无效", "Invalid UID configuration")
        }

        val oemExt = try {
            adapter.nfcOemExtension
        } catch (e: Exception) {
            Log.e(TAG, "Failed to obtain NfcOemExtension", e)
            return false to localizedText("NFC 扩展不可用", "NFC OEM extension unavailable")
        }

        val overwriteDhRouting = {
            oemExt.overwriteRoutingTable(
                CardEmulation.PROTOCOL_AND_TECHNOLOGY_ROUTE_DH,
                CardEmulation.PROTOCOL_AND_TECHNOLOGY_ROUTE_DH,
                CardEmulation.PROTOCOL_AND_TECHNOLOGY_ROUTE_UNSET,
                CardEmulation.PROTOCOL_AND_TECHNOLOGY_ROUTE_DH,
                CardEmulation.PROTOCOL_AND_TECHNOLOGY_ROUTE_UNSET,
            )
        }
        try {
            overwriteDhRouting()
        } catch (firstErr: Exception) {
            // During NFC stack enablement, adapter.isEnabled flips to STATE_ON ~150-250ms before
            // RegisteredAidCache.onNfcEnabled() finishes. Wait briefly and retry once.
            delay(350L)
            try {
                overwriteDhRouting()
            } catch (retryErr: Exception) {
                Log.w(TAG, "overwriteRoutingTable(DH) deferred or rejected: ${retryErr.message ?: firstErr.message}")
            }
        }

        var usedFallbackSelInfo = false
        var status = try {
            oemExt.emulateNfcTechnologyATag(
                true,
                cfg.bitFrameSdd,
                cfg.platformConfig,
                cfg.selInfo,
                cfg.uidBytes,
                cfg.ratsTb1,
                cfg.histBytes,
            )
        } catch (e: Exception) {
            Log.e(TAG, "emulateNfcTechnologyATag failed for card ${card.id}", e)
            NfcOemExtension.EMULATE_NFC_A_TAG_STATUS_FAILED_INTERNAL
        }

        if (cfg.selInfo != 0x00.toByte() && status != NfcOemExtension.EMULATE_NFC_A_TAG_STATUS_OK) {
            Log.w(
                TAG,
                "emulateNfcTechnologyATag status=$status with selInfo=0x%02X; retrying 0x00 fallback"
                    .format(cfg.selInfo.toInt() and 0xFF)
            )
            status = try {
                usedFallbackSelInfo = true
                oemExt.emulateNfcTechnologyATag(
                    true,
                    cfg.bitFrameSdd,
                    cfg.platformConfig,
                    0x00.toByte(),
                    cfg.uidBytes,
                    0x00.toByte(),
                    null,
                )
            } catch (e: Exception) {
                Log.e(TAG, "Fallback emulateNfcTechnologyATag(0x00) failed", e)
                NfcOemExtension.EMULATE_NFC_A_TAG_STATUS_FAILED_INTERNAL
            }
        }

        val ok = status == NfcOemExtension.EMULATE_NFC_A_TAG_STATUS_OK
        val message = when {
            !ok -> localizedText("门禁参数下发失败 ($status)", "Emulation failed ($status)")
            cfg.isRandomRid08Conflict -> localizedText(
                "注意: 0x08 首字节可能被识别为随机卡号",
                "Warning: 0x08 UID prefix conflicts with random RID"
            )
            usedFallbackSelInfo -> localizedText(
                "模拟就绪 · 已自动降级 T2T 兼容档",
                "Ready · T2T 0x00 fallback active"
            )
            else -> localizedText("模拟就绪 · 息屏可用", "Ready · Screen-off active")
        }
        return ok to message
    }

    private fun releaseEmulationForPayment(adapter: NfcAdapter): Boolean {
        val oemExt = try {
            adapter.nfcOemExtension
        } catch (e: Exception) {
            Log.e(TAG, "Failed to access NfcOemExtension during release", e)
            return false
        }

        val status = try {
            oemExt.emulateNfcTechnologyATag(
                false,
                0x04.toByte(),
                0x00.toByte(),
                0x20.toByte(),
                byteArrayOf(),
                0x00.toByte(),
                null,
            )
        } catch (e: Exception) {
            Log.w(TAG, "emulateNfcTechnologyATag(false) threw exception", e)
            NfcOemExtension.EMULATE_NFC_A_TAG_STATUS_FAILED_INTERNAL
        }

        try {
            oemExt.overwriteRoutingTable(
                CardEmulation.PROTOCOL_AND_TECHNOLOGY_ROUTE_DEFAULT,
                CardEmulation.PROTOCOL_AND_TECHNOLOGY_ROUTE_DEFAULT,
                CardEmulation.PROTOCOL_AND_TECHNOLOGY_ROUTE_UNSET,
                CardEmulation.PROTOCOL_AND_TECHNOLOGY_ROUTE_DEFAULT,
                CardEmulation.PROTOCOL_AND_TECHNOLOGY_ROUTE_UNSET,
            )
        } catch (e: Exception) {
            Log.w(TAG, "overwriteRoutingTable(DEFAULT) threw exception: ${e.message}")
        }

        return status == NfcOemExtension.EMULATE_NFC_A_TAG_STATUS_OK
    }

    private fun isHardwareRoutedToDh(adapter: NfcAdapter): Boolean {
        return runCatching {
            val routing = adapter.nfcOemExtension.routingStatus
            routing.defaultOffHostRoute == CardEmulation.PROTOCOL_AND_TECHNOLOGY_ROUTE_DH
        }.getOrDefault(true)
    }

    private fun registerOemCallbackIfForeground(adapter: NfcAdapter) {
        synchronized(callbackLock) {
            if (!uiForegroundActive || callbackRegistered.get()) return
            runCatching {
                adapter.nfcOemExtension.registerCallback(callbackExecutor, oemCallback)
                callbackRegistered.set(true)
            }.onFailure { e ->
                callbackRegistered.set(false)
                Log.w(TAG, "Deferred NfcOemExtension.registerCallback: ${e.message}")
            }
        }
    }

    private fun unregisterOemCallbackNow(adapter: NfcAdapter) {
        synchronized(callbackLock) {
            if (!callbackRegistered.getAndSet(false)) return
            runCatching {
                adapter.nfcOemExtension.unregisterCallback(oemCallback)
                Log.d(TAG, "Unregistered NfcOemExtension.Callback (unlinked binder death reset)")
            }.onFailure { e ->
                Log.d(TAG, "NfcOemExtension.unregisterCallback skipped: ${e.message}")
            }
        }
    }

    private fun requestTileRefreshIfNeeded(tileKey: String, force: Boolean) {
        if (!force && tileKey == lastTileSnapshotKey) return
        lastTileSnapshotKey = tileKey
        requestTileRefresh()
    }

    private fun requestTileRefresh() {
        runCatching {
            TileService.requestListeningState(
                appContext,
                ComponentName(appContext, P26NfcTileService::class.java),
            )
        }.onFailure { e ->
            Log.d(TAG, "TileService.requestListeningState skipped: ${e.message}")
        }
    }

    private fun vibrateClick() {
        runCatching {
            val vm = appContext.getSystemService(VibratorManager::class.java)
            vm?.defaultVibrator?.vibrate(
                VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK)
            )
        }.onFailure { e ->
            Log.d(TAG, "Vibration skipped: ${e.message}")
        }
    }

    private fun localizedText(zh: String, en: String): String {
        return if (Locale.getDefault().language.startsWith("zh", ignoreCase = true)) zh else en
    }

    companion object {
        private const val TAG = "P26NfcWallet"
        private const val MODE_LABEL_HCE_APDU = "HCE-APDU"
        private const val TAP_DEBOUNCE_MS = 800L

        @Volatile
        private var instance: NfcEmulationController? = null

        @JvmStatic
        fun getInstance(context: Context): NfcEmulationController {
            return instance ?: synchronized(this) {
                instance ?: NfcEmulationController(
                    (context.applicationContext ?: context).createDeviceProtectedStorageContext()
                ).also { instance = it }
            }
        }
    }
}
