//
// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0
//

package org.p26.nfcwallet.nfc

import android.nfc.Tag
import android.nfc.TagLostException
import android.nfc.tech.IsoDep
import android.nfc.tech.MifareClassic
import android.nfc.tech.NfcA
import android.util.Log
import java.io.IOException
import org.p26.nfcwallet.model.EncryptionVerdict
import org.p26.nfcwallet.model.ScanDiagnosisResult
import org.p26.nfcwallet.util.HexUtils

/**
 * Extracts NFC-A / ISO-DEP RF parameters and performs honest MIFARE Classic sector
 * default-key authentication diagnostics.
 */
object TagDiagnosticEngine {

    private const val TAG = "P26NfcWallet"

    private val DEFAULT_M1_KEYS: Array<ByteArray> = arrayOf(
        MifareClassic.KEY_DEFAULT,
        MifareClassic.KEY_MIFARE_APPLICATION_DIRECTORY,
        MifareClassic.KEY_NFC_FORUM,
    )

    @JvmStatic
    fun diagnose(tag: Tag): ScanDiagnosisResult {
        val rawUid = tag.id ?: ByteArray(0)
        val uidHex = HexUtils.bytesToHex(rawUid)
        val techNames = tag.techList?.map { it.substringAfterLast('.') } ?: emptyList()

        val nfcA = NfcA.get(tag)
        val atqaBytes = nfcA?.atqa
        val atqaHex = if (atqaBytes != null && atqaBytes.size == 2) {
            HexUtils.bytesToHex(atqaBytes)
        } else {
            when (rawUid.size) {
                7 -> "4400"
                10 -> "8400"
                else -> "0400"
            }
        }
        val sakByte = if (nfcA != null) (nfcA.sak.toInt() and 0xFF) else 0x00

        val isoDep = IsoDep.get(tag)
        val rawHistBytes = isoDep?.historicalBytes ?: isoDep?.hiLayerResponse
        val histBytesHex = if (rawHistBytes != null && rawHistBytes.isNotEmpty()) {
            HexUtils.bytesToHex(rawHistBytes)
        } else {
            ""
        }

        val isRandomRid08Conflict = rawUid.size == 4 && (rawUid[0].toInt() and 0xFF) == 0x08

        val mifareClassic = MifareClassic.get(tag)
        if (mifareClassic != null) {
            val m1Probe = probeMifareClassicSectors(mifareClassic)
            val verdict = when {
                isRandomRid08Conflict -> EncryptionVerdict.UNSUPPORTED_RANDOM_RID_08
                m1Probe.encryptedSectors.isNotEmpty() || m1Probe.hasProprietarySectorData ->
                    EncryptionVerdict.M1_SECTOR_ENCRYPTED_UID_ONLY
                else -> EncryptionVerdict.PLAIN_UID_READY
            }
            return ScanDiagnosisResult(
                uidHex = uidHex,
                atqaHex = atqaHex,
                sakByte = sakByte,
                techNames = techNames,
                verdict = verdict,
                encryptedSectors = m1Probe.encryptedSectors,
                totalSectors = m1Probe.totalSectors,
                histBytesHex = histBytesHex,
                isRandomRid08Conflict = isRandomRid08Conflict,
            )
        }

        val verdict = when {
            isRandomRid08Conflict -> EncryptionVerdict.UNSUPPORTED_RANDOM_RID_08
            isoDep != null -> EncryptionVerdict.ISO_DEP_CPU_CARD
            nfcA != null -> EncryptionVerdict.PLAIN_UID_READY
            else -> EncryptionVerdict.OTHER_TAG
        }

        return ScanDiagnosisResult(
            uidHex = uidHex,
            atqaHex = atqaHex,
            sakByte = sakByte,
            techNames = techNames,
            verdict = verdict,
            encryptedSectors = emptyList(),
            totalSectors = 0,
            histBytesHex = histBytesHex,
            isRandomRid08Conflict = isRandomRid08Conflict,
        )
    }

    private data class M1ProbeSummary(
        val totalSectors: Int,
        val encryptedSectors: List<Int>,
        val hasProprietarySectorData: Boolean,
    )

    private fun probeMifareClassicSectors(mfc: MifareClassic): M1ProbeSummary {
        val totalSectors = mfc.sectorCount.coerceAtLeast(0)
        val encryptedSectors = mutableListOf<Int>()
        var hasProprietaryData = false

        try {
            mfc.connect()
            for (sector in 0 until totalSectors) {
                var authenticated = false
                for (key in DEFAULT_M1_KEYS) {
                    if (!mfc.isConnected) {
                        mfc.connect()
                    }
                    val ok = try {
                        mfc.authenticateSectorWithKeyA(sector, key)
                    } catch (lost: TagLostException) {
                        throw lost
                    } catch (_: IOException) {
                        false
                    }
                    if (ok) {
                        authenticated = true
                        break
                    }
                }

                if (!authenticated) {
                    encryptedSectors.add(sector)
                    continue
                }

                // Inspect non-trailer data blocks on non-zero sectors for custom access payload.
                if (sector >= 1 && !hasProprietaryData) {
                    val blockCount = mfc.getBlockCountInSector(sector)
                    val firstBlock = mfc.sectorToBlock(sector)
                    for (offset in 0 until (blockCount - 1)) {
                        val blockBytes = try {
                            mfc.readBlock(firstBlock + offset)
                        } catch (lost: TagLostException) {
                            throw lost
                        } catch (_: IOException) {
                            null
                        }
                        if (blockBytes != null && blockBytes.any { it.toInt() != 0 }) {
                            hasProprietaryData = true
                            break
                        }
                    }
                }
            }
        } catch (e: TagLostException) {
            Log.w(TAG, "Tag moved away mid-M1 probe (${encryptedSectors.size} encrypted so far): ${e.message}")
        } catch (e: IOException) {
            Log.w(TAG, "I/O interruption during M1 sector probe: ${e.message}")
        } catch (e: SecurityException) {
            Log.w(TAG, "SecurityException during M1 sector probe: ${e.message}")
        } finally {
            runCatching {
                if (mfc.isConnected) {
                    mfc.close()
                }
            }
        }

        return M1ProbeSummary(
            totalSectors = totalSectors,
            encryptedSectors = encryptedSectors,
            hasProprietarySectorData = hasProprietaryData,
        )
    }
}
