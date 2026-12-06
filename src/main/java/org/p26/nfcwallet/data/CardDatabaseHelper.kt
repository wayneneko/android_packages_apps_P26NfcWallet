//
// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0
//

package org.p26.nfcwallet.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.p26.nfcwallet.model.CardCategory
import org.p26.nfcwallet.model.CardSkin
import org.p26.nfcwallet.model.DoorCard
import org.p26.nfcwallet.model.EncryptionVerdict
import org.p26.nfcwallet.model.SakCompatMode
import org.p26.nfcwallet.model.TapLogEntry

/**
 * Device-Protected SQLite helper (`"p26_nfc_wallet.db"`, version 1) backing [CardRepository].
 *
 * Always resolves [Context.createDeviceProtectedStorageContext] on the application context so
 * card profiles and tap audit logs are accessible during Direct Boot (`LOCKED_BOOT_COMPLETED`)
 * before the user unlocks credential-protected storage.
 */
class CardDatabaseHelper(context: Context) : SQLiteOpenHelper(
    deviceProtectedContext(context),
    DATABASE_NAME,
    null,
    DATABASE_VERSION,
) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(SQL_CREATE_DOOR_CARDS)
        db.execSQL(SQL_CREATE_DOOR_CARDS_SLOT_INDEX)
        db.execSQL(SQL_CREATE_TAP_LOGS)
        db.execSQL(SQL_CREATE_TAP_LOGS_TIME_INDEX)
        db.execSQL(SQL_CREATE_TAP_LOGS_CARD_INDEX)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 1) {
            onCreate(db)
        }
    }

    fun queryAllCards(db: SQLiteDatabase = readableDatabase): List<DoorCard> {
        val out = ArrayList<DoorCard>()
        db.query(
            TABLE_DOOR_CARDS,
            null,
            null,
            null,
            null,
            null,
            "$COL_SLOT_NUMBER ASC, $COL_ID ASC",
        ).use { cursor ->
            while (cursor.moveToNext()) {
                out.add(cursor.toDoorCard())
            }
        }
        return out
    }

    fun queryCardById(id: Long, db: SQLiteDatabase = readableDatabase): DoorCard? {
        if (id <= 0L) return null
        db.query(
            TABLE_DOOR_CARDS,
            null,
            "$COL_ID = ?",
            arrayOf(id.toString()),
            null,
            null,
            null,
            "1",
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.toDoorCard() else null
        }
    }

    fun insertCardRow(card: DoorCard, db: SQLiteDatabase = writableDatabase): Long {
        val values = card.toContentValues(includeId = false)
        return db.insertOrThrow(TABLE_DOOR_CARDS, null, values)
    }

    fun updateCardRow(card: DoorCard, db: SQLiteDatabase = writableDatabase): Int {
        val values = card.toContentValues(includeId = false)
        return db.update(
            TABLE_DOOR_CARDS,
            values,
            "$COL_ID = ?",
            arrayOf(card.id.toString()),
        )
    }

    fun updateCardSlot(cardId: Long, slotNumber: Int, db: SQLiteDatabase = writableDatabase): Int {
        val values = ContentValues(1).apply {
            put(COL_SLOT_NUMBER, slotNumber)
        }
        return db.update(
            TABLE_DOOR_CARDS,
            values,
            "$COL_ID = ?",
            arrayOf(cardId.toString()),
        )
    }

    fun deleteCardRow(cardId: Long, db: SQLiteDatabase = writableDatabase): Int {
        return db.delete(
            TABLE_DOOR_CARDS,
            "$COL_ID = ?",
            arrayOf(cardId.toString()),
        )
    }

    fun incrementCardTapStats(
        cardId: Long,
        timestampMs: Long,
        db: SQLiteDatabase = writableDatabase,
    ) {
        db.execSQL(
            """
            UPDATE $TABLE_DOOR_CARDS
            SET $COL_TAP_COUNT = $COL_TAP_COUNT + 1,
                $COL_LAST_TAP_AT_MS = ?
            WHERE $COL_ID = ?
            """.trimIndent(),
            arrayOf<Any>(timestampMs, cardId),
        )
    }

    fun insertTapLogAndTrim(
        cardId: Long,
        cardName: String,
        timestampMs: Long,
        modeLabel: String,
        maxEntries: Int = MAX_TAP_LOGS,
        db: SQLiteDatabase = writableDatabase,
    ): Long {
        val values = ContentValues(4).apply {
            put(COL_LOG_CARD_ID, cardId)
            put(COL_LOG_CARD_NAME, cardName)
            put(COL_LOG_TIMESTAMP_MS, timestampMs)
            put(COL_LOG_MODE_LABEL, modeLabel)
        }
        val insertedId = db.insertOrThrow(TABLE_TAP_LOGS, null, values)
        trimTapLogs(maxEntries, db)
        return insertedId
    }

    fun trimTapLogs(maxEntries: Int = MAX_TAP_LOGS, db: SQLiteDatabase = writableDatabase) {
        val safeLimit = maxEntries.coerceAtLeast(1)
        db.execSQL(
            """
            DELETE FROM $TABLE_TAP_LOGS
            WHERE $COL_ID NOT IN (
                SELECT $COL_ID
                FROM $TABLE_TAP_LOGS
                ORDER BY $COL_LOG_TIMESTAMP_MS DESC, $COL_ID DESC
                LIMIT $safeLimit
            )
            """.trimIndent()
        )
    }

    fun queryRecentTapLogs(
        limit: Int = MAX_TAP_LOGS,
        db: SQLiteDatabase = readableDatabase,
    ): List<TapLogEntry> {
        if (limit <= 0) return emptyList()
        val out = ArrayList<TapLogEntry>()
        db.query(
            TABLE_TAP_LOGS,
            null,
            null,
            null,
            null,
            null,
            "$COL_LOG_TIMESTAMP_MS DESC, $COL_ID DESC",
            limit.toString(),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                out.add(cursor.toTapLogEntry())
            }
        }
        return out
    }

    fun queryTapLogsForCard(
        cardId: Long,
        limit: Int = 20,
        db: SQLiteDatabase = readableDatabase,
    ): List<TapLogEntry> {
        if (cardId <= 0L || limit <= 0) return emptyList()
        val out = ArrayList<TapLogEntry>()
        db.query(
            TABLE_TAP_LOGS,
            null,
            "$COL_LOG_CARD_ID = ?",
            arrayOf(cardId.toString()),
            null,
            null,
            "$COL_LOG_TIMESTAMP_MS DESC, $COL_ID DESC",
            limit.toString(),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                out.add(cursor.toTapLogEntry())
            }
        }
        return out
    }

    private fun DoorCard.toContentValues(includeId: Boolean): ContentValues {
        return ContentValues(18).apply {
            if (includeId && id > 0L) {
                put(COL_ID, id)
            }
            put(COL_SLOT_NUMBER, slotNumber)
            put(COL_NAME, name)
            put(COL_CATEGORY, category.code)
            put(COL_SKIN, skin.code)
            put(COL_UID_HEX, uidHex)
            put(COL_ATQA_HEX, atqaHex)
            put(COL_SAK_BYTE, sakByte and 0xFF)
            put(COL_SAK_COMPAT_MODE, sakCompatMode.code)
            put(COL_CUSTOM_AID_HEX, customAidHex)
            put(COL_CUSTOM_APDU_RESP_HEX, customApduResponseHex)
            put(COL_RATS_TB1, ratsTb1 and 0xFF)
            put(COL_HIST_BYTES_HEX, histBytesHex)
            put(COL_VERDICT, verdict.code)
            put(COL_ENCRYPTED_SECTORS_CSV, encryptedSectorsCsv)
            put(COL_LAST_TAP_AT_MS, lastTapAtMs)
            put(COL_TAP_COUNT, tapCount)
            put(COL_CREATED_AT_MS, createdAtMs)
        }
    }

    private fun Cursor.toDoorCard(): DoorCard {
        return DoorCard(
            id = getLong(getColumnIndexOrThrow(COL_ID)),
            slotNumber = getInt(getColumnIndexOrThrow(COL_SLOT_NUMBER)),
            name = getString(getColumnIndexOrThrow(COL_NAME)),
            category = CardCategory.fromCode(getString(getColumnIndexOrThrow(COL_CATEGORY))),
            skin = CardSkin.fromCode(getString(getColumnIndexOrThrow(COL_SKIN))),
            uidHex = getString(getColumnIndexOrThrow(COL_UID_HEX)),
            atqaHex = getString(getColumnIndexOrThrow(COL_ATQA_HEX)),
            sakByte = getInt(getColumnIndexOrThrow(COL_SAK_BYTE)) and 0xFF,
            sakCompatMode = SakCompatMode.fromCode(
                getString(getColumnIndexOrThrow(COL_SAK_COMPAT_MODE))
            ),
            customAidHex = getString(getColumnIndexOrThrow(COL_CUSTOM_AID_HEX)),
            customApduResponseHex = getString(getColumnIndexOrThrow(COL_CUSTOM_APDU_RESP_HEX)),
            ratsTb1 = getInt(getColumnIndexOrThrow(COL_RATS_TB1)) and 0xFF,
            histBytesHex = getString(getColumnIndexOrThrow(COL_HIST_BYTES_HEX)),
            verdict = EncryptionVerdict.fromCode(getString(getColumnIndexOrThrow(COL_VERDICT))),
            encryptedSectorsCsv = getString(getColumnIndexOrThrow(COL_ENCRYPTED_SECTORS_CSV)),
            lastTapAtMs = getLong(getColumnIndexOrThrow(COL_LAST_TAP_AT_MS)),
            tapCount = getInt(getColumnIndexOrThrow(COL_TAP_COUNT)),
            createdAtMs = getLong(getColumnIndexOrThrow(COL_CREATED_AT_MS)),
        )
    }

    private fun Cursor.toTapLogEntry(): TapLogEntry {
        return TapLogEntry(
            id = getLong(getColumnIndexOrThrow(COL_ID)),
            cardId = getLong(getColumnIndexOrThrow(COL_LOG_CARD_ID)),
            cardName = getString(getColumnIndexOrThrow(COL_LOG_CARD_NAME)),
            timestampMs = getLong(getColumnIndexOrThrow(COL_LOG_TIMESTAMP_MS)),
            modeLabel = getString(getColumnIndexOrThrow(COL_LOG_MODE_LABEL)),
        )
    }

    companion object {
        const val DATABASE_NAME = "p26_nfc_wallet.db"
        const val DATABASE_VERSION = 1

        const val TABLE_DOOR_CARDS = "door_cards"
        const val TABLE_TAP_LOGS = "tap_logs"
        const val MAX_TAP_LOGS = 100

        // Shared primary key column
        const val COL_ID = "id"

        // door_cards columns
        const val COL_SLOT_NUMBER = "slot_number"
        const val COL_NAME = "name"
        const val COL_CATEGORY = "category"
        const val COL_SKIN = "skin"
        const val COL_UID_HEX = "uid_hex"
        const val COL_ATQA_HEX = "atqa_hex"
        const val COL_SAK_BYTE = "sak_byte"
        const val COL_SAK_COMPAT_MODE = "sak_compat_mode"
        const val COL_CUSTOM_AID_HEX = "custom_aid_hex"
        const val COL_CUSTOM_APDU_RESP_HEX = "custom_apdu_resp_hex"
        const val COL_RATS_TB1 = "rats_tb1"
        const val COL_HIST_BYTES_HEX = "hist_bytes_hex"
        const val COL_VERDICT = "verdict"
        const val COL_ENCRYPTED_SECTORS_CSV = "encrypted_sectors_csv"
        const val COL_LAST_TAP_AT_MS = "last_tap_at_ms"
        const val COL_TAP_COUNT = "tap_count"
        const val COL_CREATED_AT_MS = "created_at_ms"

        // tap_logs columns
        const val COL_LOG_CARD_ID = "card_id"
        const val COL_LOG_CARD_NAME = "card_name"
        const val COL_LOG_TIMESTAMP_MS = "timestamp_ms"
        const val COL_LOG_MODE_LABEL = "mode_label"

        private const val SQL_CREATE_DOOR_CARDS = """
            CREATE TABLE IF NOT EXISTS $TABLE_DOOR_CARDS (
                $COL_ID INTEGER PRIMARY KEY AUTOINCREMENT,
                $COL_SLOT_NUMBER INTEGER NOT NULL,
                $COL_NAME TEXT NOT NULL,
                $COL_CATEGORY TEXT NOT NULL,
                $COL_SKIN TEXT NOT NULL,
                $COL_UID_HEX TEXT NOT NULL,
                $COL_ATQA_HEX TEXT NOT NULL,
                $COL_SAK_BYTE INTEGER NOT NULL,
                $COL_SAK_COMPAT_MODE TEXT NOT NULL,
                $COL_CUSTOM_AID_HEX TEXT NOT NULL,
                $COL_CUSTOM_APDU_RESP_HEX TEXT NOT NULL,
                $COL_RATS_TB1 INTEGER NOT NULL,
                $COL_HIST_BYTES_HEX TEXT NOT NULL,
                $COL_VERDICT TEXT NOT NULL,
                $COL_ENCRYPTED_SECTORS_CSV TEXT NOT NULL,
                $COL_LAST_TAP_AT_MS INTEGER NOT NULL,
                $COL_TAP_COUNT INTEGER NOT NULL,
                $COL_CREATED_AT_MS INTEGER NOT NULL
            )
        """

        private const val SQL_CREATE_DOOR_CARDS_SLOT_INDEX = """
            CREATE INDEX IF NOT EXISTS idx_door_cards_slot
            ON $TABLE_DOOR_CARDS ($COL_SLOT_NUMBER ASC, $COL_ID ASC)
        """

        private const val SQL_CREATE_TAP_LOGS = """
            CREATE TABLE IF NOT EXISTS $TABLE_TAP_LOGS (
                $COL_ID INTEGER PRIMARY KEY AUTOINCREMENT,
                $COL_LOG_CARD_ID INTEGER NOT NULL,
                $COL_LOG_CARD_NAME TEXT NOT NULL,
                $COL_LOG_TIMESTAMP_MS INTEGER NOT NULL,
                $COL_LOG_MODE_LABEL TEXT NOT NULL
            )
        """

        private const val SQL_CREATE_TAP_LOGS_TIME_INDEX = """
            CREATE INDEX IF NOT EXISTS idx_tap_logs_timestamp
            ON $TABLE_TAP_LOGS ($COL_LOG_TIMESTAMP_MS DESC, $COL_ID DESC)
        """

        private const val SQL_CREATE_TAP_LOGS_CARD_INDEX = """
            CREATE INDEX IF NOT EXISTS idx_tap_logs_card_id
            ON $TABLE_TAP_LOGS ($COL_LOG_CARD_ID, $COL_LOG_TIMESTAMP_MS DESC, $COL_ID DESC)
        """

        @JvmStatic
        fun deviceProtectedContext(context: Context): Context {
            val appContext = context.applicationContext ?: context
            return appContext.createDeviceProtectedStorageContext()
        }
    }
}
