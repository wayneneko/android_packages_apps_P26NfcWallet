//
// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0
//

package org.p26.nfcwallet.nfc

import android.content.ComponentName
import android.content.Context
import android.nfc.NfcAdapter
import android.nfc.cardemulation.CardEmulation
import android.os.VibrationEffect
import android.os.VibratorManager
import android.service.quicksettings.TileService
import android.util.Log
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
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
 * Coordinates NCI Listen-A fixed-UID emulation, DH/Default routing handoff, dynamic HCE AID
 * registration, and non-blocking RF tap telemetry across Android 16+ (`NfcOemExtension`) and
 * Android 14 AOSP (`patches/android-14/` backport provider) via [NfcControllerBridge].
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

    @Volatile
    private var uiForegroundActive: Boolean = false
    private val lastTapAtMs = AtomicLong(0L)

    @Volatile
    private var isPhysicalTagConnected: Boolean = false

    @Volatile
    private var lastAppliedTarget: AppliedHardwareTarget? = null

    private var lastTileSnapshotKey: String? = null

    private val bridge = NfcControllerBridge(
        appContext = appContext,
        listener = object : NfcControllerBridge.BridgeEvents {
            override fun onPhysicalTagConnected(connected: Boolean) {
                isPhysicalTagConnected = connected
            }

            override fun onAdapterStateUpdated(state: Int) {
                when (state) {
                    NfcAdapter.STATE_ON -> syncFromRepository(force = true)
                    NfcAdapter.STATE_OFF, NfcAdapter.STATE_TURNING_OFF -> onAdapterStateChanged(state)
                }
            }

            override fun onStackBootOrEnableFinished() {
                syncFromRepository(force = true)
            }

            override fun onStackDisableStarted() {
                lastAppliedTarget = null
            }

            override fun onRfActivationDetected(isCardEmulationActivated: Boolean) {
                handleRfActivationSignal(isCardEmulationActivated = isCardEmulationActivated)
            }
        },
    )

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
     * Scopes foreground RF callback strictly to active [org.p26.nfcwallet.ui.WalletMainActivity]
     * visibility so swiping/killing the app from Recents never triggers `NfcService.restartStack()`.
     */
    fun setUiForegroundActive(active: Boolean) {
        uiForegroundActive = active
        val adapter = NfcAdapter.getDefaultAdapter(appContext) ?: return
        if (active) {
            if (adapter.isEnabled) {
                bridge.registerForegroundCallback(adapter)
            }
        } else {
            bridge.unregisterForegroundCallback(adapter)
        }
    }

    /**
     * Checks hardware routing status when woken in background (e.g. Quick Settings) to detect
     * if `NfcService` restarted while this process was dead, re-applying the active card when needed.
     */
    fun ensureSyncedWithNfcStack(): Job {
        return controllerScope.launch {
            val adapter = NfcAdapter.getDefaultAdapter(appContext) ?: return@launch
            if (!adapter.isEnabled) return@launch
            val paused = repository.isPausedForPayment()
            val activeCard = repository.getActiveCard()
            if (!paused && activeCard != null) {
                val needsHardwareRestore = lastAppliedTarget == null || !bridge.isRoutedToDh(adapter)
                if (needsHardwareRestore) {
                    Log.i(TAG, "Detected unapplied or reset NFC routing; restoring active door card ${activeCard.id}")
                    syncInternal(force = true)
                }
            }
        }
    }

    @JvmOverloads
    fun syncFromRepository(force: Boolean = false): Job {
        return controllerScope.launch {
            syncInternal(force = force)
        }
    }

    fun activateCard(card: DoorCard): Job {
        return controllerScope.launch {
            repository.setActiveCard(card.id, unpause = true)
            syncInternal(force = true)
        }
    }

    fun pauseForPayment(): Job {
        return controllerScope.launch {
            repository.setPausedForPayment(true)
            syncInternal(force = true)
        }
    }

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
            bridge.registerForegroundCallback(adapter)
        } else if (!adapter.isEnabled) {
            bridge.markCallbackDisconnected()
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
        val stackStillRouted = paused || activeCard == null || bridge.isRoutedToDh(adapter)
        if (!force && _statusFlow.value.lastAppliedOk && desiredTarget == lastAppliedTarget && stackStillRouted) {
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
                paused -> localizedText("已暂停 · 移动支付优先", "Paused · Pay Ready")
                cards.isEmpty() -> localizedText("尚未添加门禁卡", "Empty · Add an access card")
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

        try {
            bridge.overwriteRoutingToDh(adapter)
        } catch (firstErr: UnsupportedOperationException) {
            Log.e(TAG, "ROM missing NfcOemExtension / Android 14 Listen-A patch: ${firstErr.message}")
            return false to localizedText(
                "当前系统缺少 Listen-A 扩展补丁",
                "ROM missing Listen-A NFC patch",
            )
        } catch (firstErr: Exception) {
            delay(350L)
            try {
                bridge.overwriteRoutingToDh(adapter)
            } catch (retryErr: Exception) {
                Log.w(TAG, "overwriteRoutingToDh deferred or rejected: ${retryErr.message ?: firstErr.message}")
            }
        }

        var usedFallbackSelInfo = false
        var status = try {
            bridge.emulateListenA(
                adapter = adapter,
                enable = true,
                bitFrameSdd = cfg.bitFrameSdd,
                platformConfig = cfg.platformConfig,
                selInfo = cfg.selInfo,
                uidBytes = cfg.uidBytes,
                ratsTb1 = cfg.ratsTb1,
                histBytes = cfg.histBytes,
            )
        } catch (e: Exception) {
            Log.e(TAG, "emulateListenA failed for card ${card.id}", e)
            NfcControllerBridge.STATUS_FAILED_INTERNAL
        }

        if (cfg.selInfo != 0x00.toByte() &&
            status != NfcControllerBridge.STATUS_OK &&
            status != NfcControllerBridge.STATUS_UNSUPPORTED_ROM
        ) {
            Log.w(
                TAG,
                "emulateListenA status=$status with selInfo=0x%02X; retrying 0x00 fallback"
                    .format(cfg.selInfo.toInt() and 0xFF)
            )
            status = try {
                usedFallbackSelInfo = true
                bridge.emulateListenA(
                    adapter = adapter,
                    enable = true,
                    bitFrameSdd = cfg.bitFrameSdd,
                    platformConfig = cfg.platformConfig,
                    selInfo = 0x00.toByte(),
                    uidBytes = cfg.uidBytes,
                    ratsTb1 = 0x00.toByte(),
                    histBytes = null,
                )
            } catch (e: Exception) {
                Log.e(TAG, "Fallback emulateListenA(0x00) failed", e)
                NfcControllerBridge.STATUS_FAILED_INTERNAL
            }
        }

        val ok = status == NfcControllerBridge.STATUS_OK
        val message = when {
            status == NfcControllerBridge.STATUS_UNSUPPORTED_ROM -> localizedText(
                "当前系统缺少 Listen-A 扩展补丁",
                "ROM missing Listen-A NFC patch",
            )
            !ok -> localizedText("门禁参数下发失败 ($status)", "Emulation failed ($status)")
            cfg.isRandomRid08Conflict -> localizedText(
                "注意: 0x08 首字节可能被识别为随机卡号",
                "Warning: 0x08 UID prefix conflicts with random RID",
            )
            usedFallbackSelInfo -> localizedText(
                "模拟就绪 · 已自动降级 T2T 兼容档",
                "Ready · T2T 0x00 fallback active",
            )
            else -> localizedText("模拟就绪 · 息屏可用", "Ready · Screen-off active")
        }
        return ok to message
    }

    private fun releaseEmulationForPayment(adapter: NfcAdapter): Boolean {
        val status = try {
            bridge.emulateListenA(
                adapter = adapter,
                enable = false,
                bitFrameSdd = 0x04.toByte(),
                platformConfig = 0x00.toByte(),
                selInfo = 0x20.toByte(),
                uidBytes = byteArrayOf(),
                ratsTb1 = 0x00.toByte(),
                histBytes = null,
            )
        } catch (e: Exception) {
            Log.w(TAG, "emulateListenA(false) threw exception", e)
            NfcControllerBridge.STATUS_FAILED_INTERNAL
        }

        try {
            bridge.restoreDefaultRouting(adapter)
        } catch (e: Exception) {
            Log.w(TAG, "restoreDefaultRouting threw exception: ${e.message}")
        }

        return status == NfcControllerBridge.STATUS_OK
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
