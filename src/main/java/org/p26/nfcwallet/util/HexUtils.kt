//
// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0
//

package org.p26.nfcwallet.util

/**
 * Pure-Kotlin hexadecimal conversion and ISO 14443 / ISO 7816-4 validation helpers.
 *
 * Kept strictly free of `android.*` dependencies so `P26NfcWalletHostTests` can execute on the host JVM.
 */
object HexUtils {

    private const val HEX_DIGITS = "0123456789ABCDEF"
    private val HEX_PREFIX_REGEX = Regex("(?i)(?:^|(?<=[\\s:]))0x(?=[0-9a-f])")

    /**
     * Formats [bytes] into an uppercase contiguous hex string (e.g. `"A49E3B12"`).
     */
    @JvmStatic
    fun bytesToHex(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val chars = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = HEX_DIGITS[v ushr 4]
            chars[i * 2 + 1] = HEX_DIGITS[v and 0x0F]
        }
        return String(chars)
    }

    /**
     * Formats [bytes] into a colon-delimited uppercase hex string
     * (e.g. `"A4 : 9E : 3B : 12"` when [spaced] is `true`, `"A4:9E:3B:12"` when `false`).
     */
    @JvmStatic
    @JvmOverloads
    fun bytesToColonHex(bytes: ByteArray, spaced: Boolean = true): String {
        if (bytes.isEmpty()) return ""
        return formatColonHex(bytesToHex(bytes), spaced)
    }

    /**
     * Formats a hex string into colon-separated byte pairs
     * (e.g. `"A4 : 9E : 3B : 12"` when [spaced] is `true`, `"A4:9E:3B:12"` when `false`).
     */
    @JvmStatic
    @JvmOverloads
    fun formatColonHex(cleanHex: String, spaced: Boolean = true): String {
        val normalized = normalizeHex(cleanHex)
        if (normalized.isEmpty()) return ""
        val separator = if (spaced) " : " else ":"
        return normalized.chunked(2).joinToString(separator)
    }

    /**
     * Parses [hex] into a [ByteArray], stripping whitespace, colons (`:`), and `0x`/`0X` prefixes.
     *
     * @throws IllegalArgumentException if the cleaned string has odd length or contains non-hex characters.
     */
    @JvmStatic
    fun hexToBytes(hex: String): ByteArray {
        val normalized = normalizeHex(hex)
        if (normalized.isEmpty()) return ByteArray(0)
        val out = ByteArray(normalized.length / 2)
        for (i in out.indices) {
            val hi = hexCharToNibble(normalized[i * 2])
            val lo = hexCharToNibble(normalized[i * 2 + 1])
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    /**
     * Strips whitespace, colons (`:`), and `0x`/`0X` prefixes, validates even-length hexadecimal digits,
     * and returns the uppercase contiguous hex string.
     *
     * @throws IllegalArgumentException if the cleaned string has odd length or contains non-hex characters.
     */
    @JvmStatic
    fun normalizeHex(input: String): String {
        if (input.isBlank()) return ""
        val withoutPrefixes = HEX_PREFIX_REGEX.replace(input, "")
        val sb = StringBuilder(withoutPrefixes.length)
        for (ch in withoutPrefixes) {
            if (ch.isWhitespace() || ch == ':') continue
            val upper = when (ch) {
                in '0'..'9', in 'A'..'F' -> ch
                in 'a'..'f' -> (ch.code - ('a'.code - 'A'.code)).toChar()
                else -> throw IllegalArgumentException("Invalid hexadecimal character '$ch' in \"$input\"")
            }
            sb.append(upper)
        }
        if (sb.length % 2 != 0) {
            throw IllegalArgumentException(
                "Hex string must contain an even number of hex digits (got ${sb.length}) in \"$input\""
            )
        }
        return sb.toString()
    }

    /**
     * Returns `true` iff [input] normalizes to a valid 4-byte (8 chars), 7-byte (14 chars),
     * or 10-byte (20 chars) NFC-A UID (`NFCID1`).
     */
    @JvmStatic
    fun isValidUidHex(input: String): Boolean {
        val normalized = try {
            normalizeHex(input)
        } catch (_: IllegalArgumentException) {
            return false
        }
        return normalized.length == 8 || normalized.length == 14 || normalized.length == 20
    }

    /**
     * Returns `true` iff [input] is empty/blank or normalizes to a valid ISO/IEC 7816-4 AID
     * of 5..16 bytes (10..32 even hex characters).
     */
    @JvmStatic
    fun isValidAidHex(input: String): Boolean {
        if (input.isBlank()) return true
        val normalized = try {
            normalizeHex(input)
        } catch (_: IllegalArgumentException) {
            return false
        }
        return normalized.isEmpty() || (normalized.length in 10..32 && normalized.length % 2 == 0)
    }

    private fun hexCharToNibble(ch: Char): Int = when (ch) {
        in '0'..'9' -> ch.code - '0'.code
        in 'A'..'F' -> ch.code - 'A'.code + 10
        in 'a'..'f' -> ch.code - 'a'.code + 10
        else -> throw IllegalArgumentException("Invalid hexadecimal character '$ch'")
    }
}
