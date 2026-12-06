//
// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0
//

package org.p26.nfcwallet

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.p26.nfcwallet.model.CardCategory
import org.p26.nfcwallet.model.CardSkin
import org.p26.nfcwallet.model.DoorCard
import org.p26.nfcwallet.model.SakCompatMode
import org.p26.nfcwallet.nfc.NciParamMapper
import org.p26.nfcwallet.util.HexUtils

class NciParamMapperTest {

    // ---- HexUtils tests ----

    @Test
    fun hexUtils_parsesAndFormatsCleanAndPrefixedHex() {
        val parsed = HexUtils.hexToBytes("0xA4 : 9e : 3b : 0x12")
        assertArrayEquals(
            byteArrayOf(0xA4.toByte(), 0x9E.toByte(), 0x3B.toByte(), 0x12.toByte()),
            parsed,
        )
        assertEquals("A49E3B12", HexUtils.bytesToHex(parsed))
        assertEquals("A4 : 9E : 3B : 12", HexUtils.bytesToColonHex(parsed, spaced = true))
        assertEquals("A4:9E:3B:12", HexUtils.bytesToColonHex(parsed, spaced = false))
        assertEquals("", HexUtils.normalizeHex("   "))
        assertEquals(0, HexUtils.hexToBytes("").size)
    }

    @Test(expected = IllegalArgumentException::class)
    fun hexUtils_rejectsOddLengthHex() {
        HexUtils.hexToBytes("A49E3")
    }

    @Test(expected = IllegalArgumentException::class)
    fun hexUtils_rejectsNonHexCharacter() {
        HexUtils.hexToBytes("A49G")
    }

    @Test
    fun hexUtils_validatesUidLengths() {
        // Valid 4-byte, 7-byte, and 10-byte NFCID1
        assertTrue(HexUtils.isValidUidHex("A4:9E:3B:12"))
        assertTrue(HexUtils.isValidUidHex("04 AA BB CC DD EE 11"))
        assertTrue(HexUtils.isValidUidHex("04112233445566778899"))

        // Invalid lengths (0, 3, 5, 8 bytes) and malformed input
        assertFalse(HexUtils.isValidUidHex(""))
        assertFalse(HexUtils.isValidUidHex("A49E3B"))
        assertFalse(HexUtils.isValidUidHex("A49E3B1200"))
        assertFalse(HexUtils.isValidUidHex("0102030405060708"))
        assertFalse(HexUtils.isValidUidHex("ZZZZZZZZ"))
    }

    @Test
    fun hexUtils_validatesIso7816AidLengths() {
        assertTrue(HexUtils.isValidAidHex(""))
        assertTrue(HexUtils.isValidAidHex("   "))
        // 5-byte minimum AID
        assertTrue(HexUtils.isValidAidHex("A000000003"))
        // 8-byte P26 demo AID
        assertTrue(HexUtils.isValidAidHex("F0:50:32:36:44:4F:4F:52"))
        // 16-byte maximum AID
        assertTrue(HexUtils.isValidAidHex("0102030405060708090A0B0C0D0E0F10"))

        // Too short (4 bytes) & too long (17 bytes) & odd nibbles
        assertFalse(HexUtils.isValidAidHex("01020304"))
        assertFalse(HexUtils.isValidAidHex("0102030405060708090A0B0C0D0E0F1011"))
        assertFalse(HexUtils.isValidAidHex("F05032364"))
    }

    // ---- NciParamMapper.mapDoorCard tests ----

    @Test
    fun mapDoorCard_4ByteMifareClassicAuto_usesT2tSelInfo00() {
        val card = sampleCard(
            uidHex = "A4:9E:3B:12",
            atqaHex = "0400",
            sakByte = 0x08,
            sakCompatMode = SakCompatMode.AUTO,
        )
        val cfg = NciParamMapper.mapDoorCard(card)

        assertEquals(0x04.toByte(), cfg.bitFrameSdd)
        assertEquals(0x00.toByte(), cfg.platformConfig)
        assertEquals(0x00.toByte(), cfg.selInfo)
        assertArrayEquals(
            byteArrayOf(0xA4.toByte(), 0x9E.toByte(), 0x3B.toByte(), 0x12.toByte()),
            cfg.uidBytes,
        )
        assertEquals(0x00.toByte(), cfg.ratsTb1)
        assertNull(cfg.histBytes)
        assertFalse(cfg.isRandomRid08Conflict)
    }

    @Test
    fun mapDoorCard_7ByteNtagAnd10ByteTripleUid_setsCascadeBitsInBitFrameSdd() {
        val ntagWithDefaultAtqa = sampleCard(
            uidHex = "04:AA:BB:CC:DD:EE:11",
            atqaHex = "0400",
            sakByte = 0x00,
            sakCompatMode = SakCompatMode.AUTO,
        )
        val cfg7 = NciParamMapper.mapDoorCard(ntagWithDefaultAtqa)
        assertEquals(0x44.toByte(), cfg7.bitFrameSdd)
        assertEquals(0x00.toByte(), cfg7.selInfo)
        assertFalse(cfg7.isRandomRid08Conflict)

        val ntagWith4400 = ntagWithDefaultAtqa.copy(atqaHex = "4400")
        assertEquals(0x44.toByte(), NciParamMapper.mapDoorCard(ntagWith4400).bitFrameSdd)

        val tripleUidCard = sampleCard(
            uidHex = "04112233445566778899",
            atqaHex = "0400",
            sakByte = 0x00,
            sakCompatMode = SakCompatMode.AUTO,
        )
        val cfg10 = NciParamMapper.mapDoorCard(tripleUidCard)
        assertEquals(0x84.toByte(), cfg10.bitFrameSdd)
        assertEquals(0x00.toByte(), cfg10.selInfo)
    }

    @Test
    fun mapDoorCard_cpuCardWithCustomAidAuto_promotesToIsoDep20AndCapsHistBytes() {
        val twentyBytesHex = "000102030405060708090A0B0C0D0E0F10111213"
        val cpuCard = sampleCard(
            uidHex = "12345678",
            atqaHex = "0800",
            sakByte = 0x20,
            sakCompatMode = SakCompatMode.AUTO,
            customAidHex = "F0503236444F4F52",
            customApduResponseHex = "CAFE9000",
            ratsTb1 = 0x00,
            histBytesHex = twentyBytesHex,
        )
        val cfg = NciParamMapper.mapDoorCard(cpuCard)

        assertEquals(0x08.toByte(), cfg.bitFrameSdd)
        assertEquals(0x20.toByte(), cfg.selInfo)
        assertEquals(0x40.toByte(), cfg.ratsTb1)
        assertNotNull(cfg.histBytes)
        assertEquals(15, cfg.histBytes!!.size)
        assertEquals("000102030405060708090A0B0C0D0E", HexUtils.bytesToHex(cfg.histBytes!!))
    }

    @Test
    fun mapDoorCard_rawSakAndIsoDepModes_respectExplicitOverrides() {
        val rawSakCard = sampleCard(
            uidHex = "DEADBEEF",
            atqaHex = "0200",
            sakByte = 0x08,
            sakCompatMode = SakCompatMode.RAW_SAK,
            histBytesHex = "80318065",
        )
        val rawCfg = NciParamMapper.mapDoorCard(rawSakCard)
        assertEquals(0x02.toByte(), rawCfg.bitFrameSdd)
        assertEquals(0x08.toByte(), rawCfg.selInfo)
        assertEquals(0x00.toByte(), rawCfg.ratsTb1)
        assertNull(rawCfg.histBytes)

        val isoDepCard = sampleCard(
            uidHex = "DEADBEEF",
            atqaHex = "0403",
            sakByte = 0x08,
            sakCompatMode = SakCompatMode.ISO_DEP_20,
            ratsTb1 = 0x75,
            histBytesHex = "80318065",
        )
        val isoCfg = NciParamMapper.mapDoorCard(isoDepCard)
        assertEquals(0x03.toByte(), isoCfg.platformConfig)
        assertEquals(0x20.toByte(), isoCfg.selInfo)
        assertEquals(0x75.toByte(), isoCfg.ratsTb1)
        assertArrayEquals(HexUtils.hexToBytes("80318065"), isoCfg.histBytes)
    }

    @Test
    fun mapDoorCard_detects4ByteRandomRid08ConflictOnlyOnSingleSizeUid() {
        val conflict4B = sampleCard(uidHex = "08:11:22:33")
        assertTrue(NciParamMapper.mapDoorCard(conflict4B).isRandomRid08Conflict)

        val nonConflict7B = sampleCard(uidHex = "08:11:22:33:44:55:66")
        assertFalse(NciParamMapper.mapDoorCard(nonConflict7B).isRandomRid08Conflict)
    }

    @Test(expected = IllegalArgumentException::class)
    fun mapDoorCard_rejectsInvalidUidLength() {
        NciParamMapper.mapDoorCard(sampleCard(uidHex = "1122334455"))
    }

    // ---- ISO 7816-4 APDU helper tests ----

    @Test
    fun matchSelectAidApdu_matchesStandardAndLeSuffixedSelectCommands() {
        val aid = "F0503236444F4F52"
        // Case 3: 00 A4 04 00 08 F0503236444F4F52
        val selectWithoutLe = HexUtils.hexToBytes("00A4040008F0503236444F4F52")
        // Case 4: 00 A4 04 00 08 F0503236444F4F52 00
        val selectWithLe = HexUtils.hexToBytes("00A4040008F0503236444F4F5200")

        assertTrue(NciParamMapper.matchSelectAidApdu(selectWithoutLe, aid))
        assertTrue(NciParamMapper.matchSelectAidApdu(selectWithLe, "f0:50:32:36:44:4f:4f:52"))

        // Wrong AID (PPSE)
        val selectPpse = HexUtils.hexToBytes("00A404000E325041592E5359532E444446303100")
        assertFalse(NciParamMapper.matchSelectAidApdu(selectPpse, aid))
        assertTrue(NciParamMapper.isSelectByAidHeader(selectPpse))

        // Non-SELECT command (READ BINARY)
        val readBinary = HexUtils.hexToBytes("00B0000010")
        assertFalse(NciParamMapper.matchSelectAidApdu(readBinary, aid))
        assertFalse(NciParamMapper.isSelectByAidHeader(readBinary))

        // Mismatched Lc or truncated command
        val badLc = HexUtils.hexToBytes("00A4040007F0503236444F4F52")
        assertFalse(NciParamMapper.matchSelectAidApdu(badLc, aid))
        assertFalse(NciParamMapper.matchSelectAidApdu(null, aid))
        assertFalse(NciParamMapper.matchSelectAidApdu(selectWithoutLe, ""))
    }

    @Test
    fun buildApduResponse_handlesStatusWordAppendingAndPreservation() {
        // Blank defaults to 9000
        assertEquals("9000", HexUtils.bytesToHex(NciParamMapper.buildApduResponse("")))
        assertEquals("9000", HexUtils.bytesToHex(NciParamMapper.buildApduResponse("   ")))

        // Standalone 9000 is not duplicated
        assertEquals("9000", HexUtils.bytesToHex(NciParamMapper.buildApduResponse("9000")))

        // Raw payload without status word gets 9000 appended
        assertEquals(
            "010203049000",
            HexUtils.bytesToHex(NciParamMapper.buildApduResponse("01 02 03 04")),
        )

        // Payload already ending in 9000 is preserved as-is
        assertEquals(
            "010203049000",
            HexUtils.bytesToHex(NciParamMapper.buildApduResponse("010203049000")),
        )

        // ASCII payload ending in 0x65 0x64 ("verified") still gets 9000 appended
        assertEquals(
            "76657269666965649000",
            HexUtils.bytesToHex(NciParamMapper.buildApduResponse("7665726966696564")),
        )

        // Standalone 2-byte ISO 7816 error status word is preserved
        assertEquals("6A82", HexUtils.bytesToHex(NciParamMapper.buildApduResponse("6A82")))
    }

    private fun sampleCard(
        uidHex: String,
        atqaHex: String = "0400",
        sakByte: Int = 0x08,
        sakCompatMode: SakCompatMode = SakCompatMode.AUTO,
        customAidHex: String = "",
        customApduResponseHex: String = "",
        ratsTb1: Int = 0x00,
        histBytesHex: String = "",
    ): DoorCard {
        return DoorCard(
            id = 1L,
            slotNumber = 1,
            name = "Test Card",
            category = CardCategory.OFFICE,
            skin = CardSkin.OBSIDIAN_GOLD,
            uidHex = uidHex,
            atqaHex = atqaHex,
            sakByte = sakByte,
            sakCompatMode = sakCompatMode,
            customAidHex = customAidHex,
            customApduResponseHex = customApduResponseHex,
            ratsTb1 = ratsTb1,
            histBytesHex = histBytesHex,
        )
    }
}
