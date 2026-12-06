//
// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0
//

package org.p26.nfcwallet.model

import org.p26.nfcwallet.util.HexUtils

/**
 * Five metallic skeuomorphic card materials tailored for P26's 1:1 Passport aesthetic.
 */
enum class CardSkin(val code: String) {
    OBSIDIAN_GOLD("OBSIDIAN_GOLD"),
    ANODIZED_TITANIUM("ANODIZED_TITANIUM"),
    MIDNIGHT_CERAMIC("MIDNIGHT_CERAMIC"),
    RACING_EMERALD("RACING_EMERALD"),
    EXECUTIVE_BURGUNDY("EXECUTIVE_BURGUNDY");

    companion object {
        @JvmStatic
        fun fromCode(code: String?): CardSkin =
            entries.firstOrNull { it.code.equals(code?.trim(), ignoreCase = true) } ?: OBSIDIAN_GOLD
    }
}

/**
 * Access card usage scenario category with compact badge emoji.
 */
enum class CardCategory(val code: String, val badgeEmoji: String) {
    OFFICE("OFFICE", "🏢"),
    COMMUNITY("COMMUNITY", "🏠"),
    GARAGE("GARAGE", "🚗"),
    CUSTOM_CPU("CUSTOM_CPU", "⚡");

    companion object {
        @JvmStatic
        fun fromCode(code: String?): CardCategory =
            entries.firstOrNull { it.code.equals(code?.trim(), ignoreCase = true) } ?: OFFICE
    }
}

/**
 * NCI `LA_SEL_INFO` (`0x32`) compatibility mode for ST21NFC Listen-A emulation.
 */
enum class SakCompatMode(val code: String) {
    AUTO("AUTO"),
    ISO_DEP_20("ISO_DEP_20"),
    RAW_SAK("RAW_SAK");

    companion object {
        @JvmStatic
        fun fromCode(code: String?): SakCompatMode =
            entries.firstOrNull { it.code.equals(code?.trim(), ignoreCase = true) } ?: AUTO
    }
}

/**
 * Honest tag diagnostic classification from `TagDiagnosticEngine`.
 */
enum class EncryptionVerdict(val code: String) {
    PLAIN_UID_READY("PLAIN_UID_READY"),
    M1_SECTOR_ENCRYPTED_UID_ONLY("M1_SECTOR_ENCRYPTED_UID_ONLY"),
    ISO_DEP_CPU_CARD("ISO_DEP_CPU_CARD"),
    UNSUPPORTED_RANDOM_RID_08("UNSUPPORTED_RANDOM_RID_08"),
    OTHER_TAG("OTHER_TAG");

    companion object {
        @JvmStatic
        fun fromCode(code: String?): EncryptionVerdict =
            entries.firstOrNull { it.code.equals(code?.trim(), ignoreCase = true) } ?: PLAIN_UID_READY
    }
}

/**
 * Persisted door/access card profile stored in device-protected SQLite storage.
 */
data class DoorCard(
    val id: Long = 0L,
    val slotNumber: Int,
    val name: String,
    val category: CardCategory,
    val skin: CardSkin,
    val uidHex: String,
    val atqaHex: String = "0400",
    val sakByte: Int = 0x08,
    val sakCompatMode: SakCompatMode = SakCompatMode.AUTO,
    val customAidHex: String = "",
    val customApduResponseHex: String = "",
    val ratsTb1: Int = 0x00,
    val histBytesHex: String = "",
    val verdict: EncryptionVerdict = EncryptionVerdict.PLAIN_UID_READY,
    val encryptedSectorsCsv: String = "",
    val lastTapAtMs: Long = 0L,
    val tapCount: Int = 0,
    val createdAtMs: Long = System.currentTimeMillis(),
) {
    val uidBytes: ByteArray
        get() = HexUtils.hexToBytes(uidHex)

    val histBytes: ByteArray
        get() = if (histBytesHex.isBlank()) ByteArray(0) else HexUtils.hexToBytes(histBytesHex)

    val hasCustomApdu: Boolean
        get() {
            if (customAidHex.isBlank() || customApduResponseHex.isBlank()) return false
            return try {
                HexUtils.isValidAidHex(customAidHex) &&
                    HexUtils.normalizeHex(customApduResponseHex).isNotEmpty()
            } catch (_: IllegalArgumentException) {
                false
            }
        }

    val encryptedSectors: List<Int>
        get() = if (encryptedSectorsCsv.isBlank()) {
            emptyList()
        } else {
            encryptedSectorsCsv
                .split(',')
                .mapNotNull { it.trim().toIntOrNull() }
        }
}

/**
 * RF field / card emulation tap event record.
 */
data class TapLogEntry(
    val id: Long = 0L,
    val cardId: Long,
    val cardName: String,
    val timestampMs: Long,
    val modeLabel: String,
)

/**
 * Structured tag scan & MIFARE Classic sector encryption diagnostic result.
 */
data class ScanDiagnosisResult(
    val uidHex: String,
    val atqaHex: String,
    val sakByte: Int,
    val techNames: List<String>,
    val verdict: EncryptionVerdict,
    val encryptedSectors: List<Int>,
    val totalSectors: Int,
    val histBytesHex: String,
    val isRandomRid08Conflict: Boolean,
)

/**
 * Live NFC card emulation & Google Wallet payment-handoff state.
 */
data class EmulationStatus(
    val activeCardId: Long?,
    val isPausedForPayment: Boolean,
    val isNfcEnabled: Boolean,
    val lastAppliedOk: Boolean,
    val statusMessage: String = "",
    val lastRfTapAtMs: Long = 0L,
)
