//
// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0
//

package org.p26.nfcwallet

import android.app.Application
import android.content.Context
import org.p26.nfcwallet.data.CardRepository

/**
 * Direct-Boot-aware [Application] entry point for `P26NfcWallet`.
 *
 * Pre-warms the Device-Protected [CardRepository] singleton during process startup (including
 * `LOCKED_BOOT_COMPLETED` before credential unlock) while keeping zero compile-time coupling
 * to NFC/UI subpackages so components can initialize independently.
 */
class P26WalletApp : Application() {

    override fun onCreate() {
        super.onCreate()
        CardRepository.getInstance(this)
    }

    companion object {
        @JvmStatic
        fun repository(context: Context): CardRepository =
            CardRepository.getInstance(context)
    }
}
