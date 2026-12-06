//
// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0
//

package org.p26.nfcwallet.tile

import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.nfc.NfcAdapter
import android.os.VibrationEffect
import android.os.VibratorManager
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import java.util.Locale
import org.p26.nfcwallet.R
import org.p26.nfcwallet.data.CardRepository
import org.p26.nfcwallet.nfc.NfcEmulationController

/**
 * Quick Settings tile allowing single-tap cycling across saved door cards and
 * instant "Pause for Payment" handoff to Google Wallet — even from the lockscreen.
 */
class P26NfcTileService : TileService() {

    override fun onTileAdded() {
        super.onTileAdded()
        updateTileFromState()
    }

    override fun onStartListening() {
        super.onStartListening()
        updateTileFromState()
    }

    override fun onClick() {
        super.onClick()
        val dpContext = if (isDeviceProtectedStorage) this else createDeviceProtectedStorageContext()
        val repo = CardRepository.getInstance(dpContext)
        val cards = repo.getCards()

        if (cards.isEmpty()) {
            launchWalletMainActivity()
            return
        }

        repo.cycleNextCardOrPause()
        NfcEmulationController.getInstance(dpContext).syncFromRepository(force = true)
        vibrateTick()
        updateTileFromState()
    }

    private fun updateTileFromState() {
        val tile = qsTile ?: return
        val dpContext = if (isDeviceProtectedStorage) this else createDeviceProtectedStorageContext()
        val adapter = NfcAdapter.getDefaultAdapter(dpContext)
        val nfcEnabled = adapter?.isEnabled == true
        val repo = CardRepository.getInstance(dpContext)
        val cards = repo.getCards()
        val isPaused = repo.isPausedForPayment()
        val activeCard = repo.getActiveCard()

        tile.label = getString(R.string.qs_tile_label)
        tile.icon = Icon.createWithResource(this, R.drawable.ic_qs_nfc_card)

        when {
            adapter == null -> {
                tile.state = Tile.STATE_UNAVAILABLE
                tile.subtitle = localizedText("设备不支持 NFC", "NFC Unavailable")
            }
            !nfcEnabled -> {
                tile.state = Tile.STATE_UNAVAILABLE
                tile.subtitle = localizedText("NFC 未开启", "NFC Off")
            }
            cards.isEmpty() -> {
                tile.state = Tile.STATE_INACTIVE
                tile.subtitle = localizedText("点按添加门禁卡", "Tap to add card")
            }
            isPaused -> {
                tile.state = Tile.STATE_INACTIVE
                tile.subtitle = localizedText("已暂停 (支付优先)", "Paused (Pay Ready)")
            }
            activeCard != null -> {
                tile.state = Tile.STATE_ACTIVE
                tile.subtitle = "[${activeCard.slotNumber}] ${activeCard.name}"
            }
            else -> {
                tile.state = Tile.STATE_INACTIVE
                tile.subtitle = localizedText("点按切换门禁卡", "Tap to select card")
            }
        }

        tile.updateTile()
    }

    private fun launchWalletMainActivity() {
        runCatching {
            val activityIntent = runCatching {
                Intent(this, Class.forName(WALLET_MAIN_ACTIVITY_CLASS))
            }.getOrElse {
                Intent().setClassName(packageName, WALLET_MAIN_ACTIVITY_CLASS)
            }.apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
            }
            val pendingIntent = PendingIntent.getActivity(
                this,
                0,
                activityIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            startActivityAndCollapse(pendingIntent)
        }.onFailure { e ->
            Log.e(TAG, "Failed to launch WalletMainActivity from QS tile", e)
        }
    }

    private fun vibrateTick() {
        runCatching {
            val vm = getSystemService(VibratorManager::class.java)
            vm?.defaultVibrator?.vibrate(
                VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK)
            )
        }.onFailure { e ->
            Log.d(TAG, "QS tile tick vibration skipped: ${e.message}")
        }
    }

    private fun localizedText(zh: String, en: String): String {
        return if (Locale.getDefault().language.startsWith("zh", ignoreCase = true)) zh else en
    }

    companion object {
        private const val TAG = "P26NfcWallet"
        private const val WALLET_MAIN_ACTIVITY_CLASS = "org.p26.nfcwallet.ui.WalletMainActivity"
    }
}
