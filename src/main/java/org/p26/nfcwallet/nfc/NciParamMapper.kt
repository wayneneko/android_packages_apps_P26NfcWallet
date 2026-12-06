//
// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0
//

package org.p26.nfcwallet.nfc

import org.p26.nfcwallet.model.DoorCard
import org.p26.nfcwallet.model.SakCompatMode
import org.p26.nfcwallet.util.HexUtils

/**
 * NCI Listen-A (`LA_*` / `LI_A_*`) parameter set mapped from a [DoorCard] profile
 * for `NfcOemExtension.emulateNfcTechnologyATag(...)`.
 *
 * Strictly pure Kotlin (zero `android.*` dependencies) so host JVM unit tests can validate
 * every mapping branch directly.
 */
data class NciListenAConfig(
    val bitFrameSdd: Byte,
    val platformConfig: Byte,
    val selInfo: Byte,
    val uidBytes: ByteArray,
    val ratsTb1: Byte,
    val histBytes: ByteArray?,
    val isRandomRid08Conflict: Boolean,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is NciListenAConfig) return false
        return bitFrameSdd == other.bitFrameSdd &&
            platformConfig == other.platformConfig &&
            selInfo == other.selInfo &&
            uidBytes.contentEquals(other.uidBytes) &&
            ratsTb1 == other.ratsTb1 &&
            ((histBytes == null && other.histBytes == null) ||
                (histBytes != null && other.histBytes != null && histBytes.contentEquals(other.histBytes))) &&
            isRandomRid08Conflict == other.isRandomRid08Conflict
    }

    override fun hashCode(): Int {
        var result = bitFrameSdd.toInt()
        result = 31 * result + platformConfig.toInt()
        result = 31 * result + selInfo.toInt()
        result = 31 * result + uidBytes.contentHashCode()
        result = 31 * result + ratsTb1.toInt()
        result = 31 * result + (histBytes?.contentHashCode() ?: 0)
        result = 31 * result + isRandomRid08Conflict.hashCode()
        return result
    }
}

/**
 * Pure-Kotlin NCI Listen-A parameter mapper and ISO/IEC 7816-4 SELECT AID / APDU helpers.
 */
object NciParamMapper {

    const val MAX_HIST_BYTES: Int = 15
    const val SEL_INFO_T2T_UID_ONLY: Byte = 0x00
    const val SEL_INFO_ISO_DEP: Byte = 0x20
    const val DEFAULT_SDD_SINGLE_4B: Byte = 0x04
    const val DEFAULT_ISO_DEP_RATS_TB1: Byte = 0x40

    private const val CASCADE_SINGLE_4B: Int = 0x00
    private const val CASCADE_DOUBLE_7B: Int = 0x40
    private const val CASCADE_TRIPLE_10B: Int = 0x80

    private const val CLA_ISO7816: Int = 0x00
    private const val INS_SELECT: Int = 0xA4
    private const val P1_SELECT_BY_DF_NAME: Int = 0x04

    /**
     * Maps a persisted [DoorCard] into concrete NCI Listen-A configuration bytes.
     *
     * @throws IllegalArgumentException if [DoorCard.uidHex] is malformed or not 4, 7, or 10 bytes.
     */
    @JvmStatic
    fun mapDoorCard(card: DoorCard): NciListenAConfig {
        val uidBytes = HexUtils.hexToBytes(card.uidHex)
        require(uidBytes.size == 4 || uidBytes.size == 7 || uidBytes.size == 10) {
            "NFC-A UID must be 4, 7, or 10 bytes, got ${uidBytes.size} bytes for \"${card.uidHex}\""
        }

        val normalizedAtqa = try {
            HexUtils.normalizeHex(card.atqaHex)
        } catch (_: IllegalArgumentException) {
            ""
        }
        val atqaBytes = if (normalizedAtqa.length == 4) {
            HexUtils.hexToBytes(normalizedAtqa)
        } else {
            ByteArray(0)
        }

        // Preserve non-zero anticollision SDD low bits (e.g. 0x04 or 0x02 for M1 4K), defaulting to 0x04,
        // and enforce ISO/IEC 14443-3 UID size cascade bits in b8..b7 (0x00=4B, 0x40=7B, 0x80=10B).
        val rawLowSdd = if (atqaBytes.isNotEmpty()) (atqaBytes[0].toInt() and 0x3F) else 0
        val lowSdd = if (rawLowSdd != 0) rawLowSdd else DEFAULT_SDD_SINGLE_4B.toInt()
        val cascadeBits = when (uidBytes.size) {
            4 -> CASCADE_SINGLE_4B
            7 -> CASCADE_DOUBLE_7B
            10 -> CASCADE_TRIPLE_10B
            else -> CASCADE_SINGLE_4B
        }
        val bitFrameSdd = ((lowSdd and 0x3F) or cascadeBits).toByte()

        val platformConfig: Byte = if (atqaBytes.size >= 2) {
            (atqaBytes[1].toInt() and 0x0F).toByte()
        } else {
            0x00.toByte()
        }

        val selInfo: Byte = when (card.sakCompatMode) {
            SakCompatMode.ISO_DEP_20 -> SEL_INFO_ISO_DEP
            SakCompatMode.RAW_SAK -> (card.sakByte and 0xFF).toByte()
            SakCompatMode.AUTO -> {
                val requiresIsoDep = card.hasCustomApdu ||
                    ((card.sakByte and 0x20) != 0 &&
                        card.customAidHex.isNotBlank() &&
                        HexUtils.isValidAidHex(card.customAidHex))
                if (requiresIsoDep) SEL_INFO_ISO_DEP else SEL_INFO_T2T_UID_ONLY
            }
        }

        val ratsTb1: Byte = when {
            card.ratsTb1 != 0 -> (card.ratsTb1 and 0xFF).toByte()
            selInfo == SEL_INFO_ISO_DEP -> DEFAULT_ISO_DEP_RATS_TB1
            else -> 0x00.toByte()
        }

        val histBytes: ByteArray? = if (selInfo == SEL_INFO_ISO_DEP && card.histBytesHex.isNotBlank()) {
            val parsed = HexUtils.hexToBytes(card.histBytesHex)
            when {
                parsed.isEmpty() -> null
                parsed.size > MAX_HIST_BYTES -> parsed.copyOf(MAX_HIST_BYTES)
                else -> parsed
            }
        } else {
            null
        }

        val isRandomRid08Conflict = uidBytes.size == 4 && (uidBytes[0].toInt() and 0xFF) == 0x08

        return NciListenAConfig(
            bitFrameSdd = bitFrameSdd,
            platformConfig = platformConfig,
            selInfo = selInfo,
            uidBytes = uidBytes,
            ratsTb1 = ratsTb1,
            histBytes = histBytes,
            isRandomRid08Conflict = isRandomRid08Conflict,
        )
    }

    /**
     * Returns `true` iff [commandApdu] is an ISO/IEC 7816-4 `SELECT` by DF Name (`00 A4 04 P2 <Lc> <AID> [Le]`)
     * whose AID payload matches [expectedAidHex].
     */
    @JvmStatic
    fun matchSelectAidApdu(commandApdu: ByteArray?, expectedAidHex: String): Boolean {
        if (commandApdu == null || commandApdu.size < 5) return false
        if (expectedAidHex.isBlank() || !HexUtils.isValidAidHex(expectedAidHex)) return false

        val expectedAid = try {
            HexUtils.hexToBytes(expectedAidHex)
        } catch (_: IllegalArgumentException) {
            return false
        }
        if (expectedAid.size !in 5..16) return false

        val cla = commandApdu[0].toInt() and 0xFF
        val ins = commandApdu[1].toInt() and 0xFF
        val p1 = commandApdu[2].toInt() and 0xFF
        val p2 = commandApdu[3].toInt() and 0xFF
        val lc = commandApdu[4].toInt() and 0xFF

        if (cla != CLA_ISO7816 || ins != INS_SELECT || p1 != P1_SELECT_BY_DF_NAME || (p2 and 0xF0) != 0x00) {
            return false
        }
        if (lc != expectedAid.size) return false
        if (commandApdu.size != 5 + lc && commandApdu.size != 5 + lc + 1) return false

        for (i in expectedAid.indices) {
            if (commandApdu[5 + i] != expectedAid[i]) return false
        }
        return true
    }

    /**
     * Returns `true` iff [commandApdu] has an ISO/IEC 7816-4 `SELECT` by DF Name header (`00 A4 04 P2`).
     */
    @JvmStatic
    fun isSelectByAidHeader(commandApdu: ByteArray?): Boolean {
        if (commandApdu == null || commandApdu.size < 5) return false
        val cla = commandApdu[0].toInt() and 0xFF
        val ins = commandApdu[1].toInt() and 0xFF
        val p1 = commandApdu[2].toInt() and 0xFF
        val p2 = commandApdu[3].toInt() and 0xFF
        return cla == CLA_ISO7816 && ins == INS_SELECT && p1 == P1_SELECT_BY_DF_NAME && (p2 and 0xF0) == 0x00
    }

    /**
     * Builds an APDU response from [responseHex], appending ISO/IEC 7816-4 `90 00` (`SW_NO_ERROR`)
     * unless [responseHex] already ends with `90 00` (or is a standalone 2-byte status word in `61xx..6Fxx`).
     */
    @JvmStatic
    fun buildApduResponse(responseHex: String): ByteArray {
        if (responseHex.isBlank()) {
            return byteArrayOf(0x90.toByte(), 0x00.toByte())
        }
        val payload = HexUtils.hexToBytes(responseHex)
        if (payload.isEmpty()) {
            return byteArrayOf(0x90.toByte(), 0x00.toByte())
        }
        if (hasStatusWord(payload)) {
            return payload
        }
        val out = ByteArray(payload.size + 2)
        payload.copyInto(out, destinationOffset = 0)
        out[payload.size] = 0x90.toByte()
        out[payload.size + 1] = 0x00.toByte()
        return out
    }

    private fun hasStatusWord(bytes: ByteArray): Boolean {
        if (bytes.size < 2) return false
        val sw1 = bytes[bytes.size - 2].toInt() and 0xFF
        val sw2 = bytes[bytes.size - 1].toInt() and 0xFF
        if (sw1 == 0x90 && sw2 == 0x00) return true
        if (bytes.size == 2 && sw1 in 0x61..0x6F) return true
        return false
    }
}
