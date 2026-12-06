//
// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0
//

package org.p26.nfcwallet.nfc

import android.nfc.cardemulation.HostApduService
import android.os.Bundle
import android.util.Log
import org.p26.nfcwallet.data.CardRepository
import org.p26.nfcwallet.util.HexUtils

/**
 * Direct-Boot-aware ISO-DEP Host Card Emulation service (`android:requireDeviceUnlock="false"`)
 * responding to custom access-card `SELECT AID` and follow-up APDUs even when the screen is off.
 */
class P26HostApduService : HostApduService() {

    @Volatile
    private var selectedCardIdInSession: Long? = null

    @Volatile
    private var tapRecordedInSession: Boolean = false

    override fun processCommandApdu(commandApdu: ByteArray?, extras: Bundle?): ByteArray {
        if (commandApdu == null || commandApdu.isEmpty()) {
            return SW_FILE_NOT_FOUND.clone()
        }

        val dpContext = if (isDeviceProtectedStorage) this else createDeviceProtectedStorageContext()
        val repo = CardRepository.getInstance(dpContext)

        if (repo.isPausedForPayment()) {
            resetSession()
            return SW_FILE_NOT_FOUND.clone()
        }

        val card = repo.getActiveCard()
        if (card == null || card.customAidHex.isBlank() || !HexUtils.isValidAidHex(card.customAidHex)) {
            resetSession()
            return SW_FILE_NOT_FOUND.clone()
        }

        val isSelectMatch = NciParamMapper.matchSelectAidApdu(commandApdu, card.customAidHex)
        if (NciParamMapper.isSelectByAidHeader(commandApdu) && !isSelectMatch) {
            // Reader probed a different AID (e.g. PPSE); decline cleanly so we do not spoof unrelated AIDs.
            resetSession()
            return SW_FILE_NOT_FOUND.clone()
        }

        if (isSelectMatch || selectedCardIdInSession == card.id) {
            val responseBytes = try {
                NciParamMapper.buildApduResponse(card.customApduResponseHex)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "Malformed customApduResponseHex on card ${card.id}; returning 9000", e)
                byteArrayOf(0x90.toByte(), 0x00.toByte())
            }
            selectedCardIdInSession = card.id
            if (!tapRecordedInSession) {
                tapRecordedInSession = true
                NfcEmulationController.getInstance(dpContext)
                    .notifyHceTap(card.id, System.currentTimeMillis())
            }
            return responseBytes
        }

        return SW_FILE_NOT_FOUND.clone()
    }

    override fun onDeactivated(reason: Int) {
        resetSession()
    }

    private fun resetSession() {
        selectedCardIdInSession = null
        tapRecordedInSession = false
    }

    companion object {
        private const val TAG = "P26NfcWallet"
        private val SW_FILE_NOT_FOUND = byteArrayOf(0x6A.toByte(), 0x82.toByte())
    }
}
