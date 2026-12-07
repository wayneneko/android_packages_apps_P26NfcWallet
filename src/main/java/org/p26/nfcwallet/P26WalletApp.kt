//
// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0
//

package org.p26.nfcwallet

import android.app.Application
import android.content.Context
import com.google.android.material.color.DynamicColors
import org.p26.nfcwallet.data.CardRepository

/**
 * Direct-Boot-aware [Application] entry point for `P26NfcWallet`.
 *
 * Applies Material You dynamic colors across activities when available and pre-warms
 * the Device-Protected [CardRepository] singleton during startup.
 */
class P26WalletApp : Application() {

    override fun onCreate() {
        super.onCreate()
        DynamicColors.applyToActivitiesIfAvailable(this)
        CardRepository.getInstance(this)
    }

    companion object {
        @JvmStatic
        fun repository(context: Context): CardRepository =
            CardRepository.getInstance(context)
    }
}
