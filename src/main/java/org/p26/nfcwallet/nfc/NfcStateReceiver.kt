//
// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0
//

package org.p26.nfcwallet.nfc

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.nfc.NfcAdapter
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Restores active door-card NCI Listen-A emulation immediately upon Direct Boot
 * (`LOCKED_BOOT_COMPLETED`), normal boot, app update, or NFC toggle-on.
 */
class NfcStateReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        val safeContext = context ?: return
        val action = intent?.action ?: return

        val shouldHandle = when (action) {
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_USER_UNLOCKED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            NfcAdapter.ACTION_ADAPTER_STATE_CHANGED -> true
            else -> false
        }
        if (!shouldHandle) return

        val dpContext = (safeContext.applicationContext ?: safeContext).createDeviceProtectedStorageContext()
        val pendingResult = goAsync()

        receiverScope.launch {
            try {
                val controller = NfcEmulationController.getInstance(dpContext)
                when (action) {
                    Intent.ACTION_LOCKED_BOOT_COMPLETED,
                    Intent.ACTION_BOOT_COMPLETED,
                    Intent.ACTION_USER_UNLOCKED,
                    Intent.ACTION_MY_PACKAGE_REPLACED -> {
                        val adapter = NfcAdapter.getDefaultAdapter(dpContext)
                        if (adapter != null) {
                            // ST21NFC takes ~4.5s of I2C init (st21nfc_conf.txt) during boot.
                            // Poll until STATE_ON (within BroadcastReceiver's safe window), then
                            // wait 700ms so NfcService.onNfcEnabled() finishes initial routing commit.
                            var waitedMs = 0L
                            var hadToWaitForInit = false
                            while (!adapter.isEnabled &&
                                adapter.adapterState == NfcAdapter.STATE_TURNING_ON &&
                                waitedMs < MAX_BOOT_NFC_WAIT_MS
                            ) {
                                hadToWaitForInit = true
                                kotlinx.coroutines.delay(BOOT_POLL_INTERVAL_MS)
                                waitedMs += BOOT_POLL_INTERVAL_MS
                            }
                            if (adapter.isEnabled) {
                                if (hadToWaitForInit || action == Intent.ACTION_LOCKED_BOOT_COMPLETED) {
                                    kotlinx.coroutines.delay(POST_ENABLE_SETTLE_MS)
                                }
                                Log.i(TAG, "Restoring P26 NFC door card emulation on $action (waited=${waitedMs}ms)")
                                controller.syncFromRepository(force = true).join()
                            } else {
                                Log.i(TAG, "Skipping restore on $action because NFC state=${adapter.adapterState}")
                            }
                        }
                    }
                    NfcAdapter.ACTION_ADAPTER_STATE_CHANGED -> {
                        val state = intent.getIntExtra(
                            NfcAdapter.EXTRA_ADAPTER_STATE,
                            NfcAdapter.STATE_OFF,
                        )
                        when (state) {
                            NfcAdapter.STATE_ON -> {
                                kotlinx.coroutines.delay(POST_ENABLE_SETTLE_MS)
                                Log.i(TAG, "NFC adapter STATE_ON -> syncing P26 door card emulation")
                                controller.syncFromRepository(force = true).join()
                            }
                            NfcAdapter.STATE_OFF, NfcAdapter.STATE_TURNING_OFF -> {
                                controller.onAdapterStateChanged(state).join()
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "NfcStateReceiver failed handling $action", e)
            } finally {
                runCatching { pendingResult.finish() }
            }
        }
    }

    companion object {
        private const val TAG = "P26NfcWallet"
        private const val MAX_BOOT_NFC_WAIT_MS = 7500L
        private const val BOOT_POLL_INTERVAL_MS = 300L
        private const val POST_ENABLE_SETTLE_MS = 700L
        private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
