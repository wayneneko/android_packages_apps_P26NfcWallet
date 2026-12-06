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
                    Intent.ACTION_MY_PACKAGE_REPLACED -> {
                        Log.i(TAG, "Restoring P26 NFC door card emulation on $action")
                        controller.syncFromRepository(force = true).join()
                    }
                    NfcAdapter.ACTION_ADAPTER_STATE_CHANGED -> {
                        val state = intent.getIntExtra(
                            NfcAdapter.EXTRA_ADAPTER_STATE,
                            NfcAdapter.STATE_OFF,
                        )
                        when (state) {
                            NfcAdapter.STATE_ON -> {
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
        private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
