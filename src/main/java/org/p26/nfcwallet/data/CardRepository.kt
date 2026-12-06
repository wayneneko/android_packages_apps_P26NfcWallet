//
// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0
//

package org.p26.nfcwallet.data

import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.p26.nfcwallet.model.DoorCard
import org.p26.nfcwallet.model.TapLogEntry
import org.p26.nfcwallet.util.HexUtils

/**
 * Thread-safe, Direct-Boot-aware singleton repository managing persisted [DoorCard] profiles,
 * active card / payment-pause state, and recent [TapLogEntry] audit records.
 *
 * All reads are served from an in-memory synchronized mirror of Device-Protected SQLite and
 * `SharedPreferences` (`"p26_wallet_state"`), guaranteeing non-blocking sub-millisecond access
 * on `NfcOemExtension` callbacks, `P26HostApduService`, and `P26NfcTileService`.
 */
class CardRepository private constructor(context: Context) {

    private val dpContext: Context = CardDatabaseHelper.deviceProtectedContext(context)
    private val dbHelper: CardDatabaseHelper = CardDatabaseHelper(dpContext)
    private val prefs: SharedPreferences =
        dpContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val lock = Any()

    private val _cardsFlow: MutableStateFlow<List<DoorCard>>
    val cardsFlow: StateFlow<List<DoorCard>>

    private val _activeCardIdFlow: MutableStateFlow<Long?>
    val activeCardIdFlow: StateFlow<Long?>

    private val _isPausedFlow: MutableStateFlow<Boolean>
    val isPausedFlow: StateFlow<Boolean>

    private val _recentLogsFlow: MutableStateFlow<List<TapLogEntry>>
    val recentLogsFlow: StateFlow<List<TapLogEntry>>

    init {
        val initialCards = dbHelper.queryAllCards()
        val rawActiveId = prefs.getLong(KEY_ACTIVE_CARD_ID, NO_ACTIVE_CARD_ID)
        val rawPaused = prefs.getBoolean(KEY_PAUSED_FOR_PAYMENT, false)

        val resolvedActiveId: Long? = when {
            rawActiveId > 0L && initialCards.any { it.id == rawActiveId } -> rawActiveId
            rawActiveId > 0L -> initialCards.firstOrNull()?.id
            else -> null
        }
        val resolvedPaused = if (initialCards.isEmpty()) false else rawPaused

        if ((resolvedActiveId ?: NO_ACTIVE_CARD_ID) != rawActiveId || resolvedPaused != rawPaused) {
            prefs.edit()
                .putLong(KEY_ACTIVE_CARD_ID, resolvedActiveId ?: NO_ACTIVE_CARD_ID)
                .putBoolean(KEY_PAUSED_FOR_PAYMENT, resolvedPaused)
                .apply()
        }

        val initialLogs = dbHelper.queryRecentTapLogs(CardDatabaseHelper.MAX_TAP_LOGS)

        _cardsFlow = MutableStateFlow(initialCards)
        cardsFlow = _cardsFlow.asStateFlow()

        _activeCardIdFlow = MutableStateFlow(resolvedActiveId)
        activeCardIdFlow = _activeCardIdFlow.asStateFlow()

        _isPausedFlow = MutableStateFlow(resolvedPaused)
        isPausedFlow = _isPausedFlow.asStateFlow()

        _recentLogsFlow = MutableStateFlow(initialLogs)
        recentLogsFlow = _recentLogsFlow.asStateFlow()
    }

    /**
     * Returns all persisted door cards ordered by `slot_number ASC, id ASC`.
     */
    fun getCards(): List<DoorCard> = _cardsFlow.value

    /**
     * Returns the persisted [DoorCard] matching [id], or `null` if not found.
     */
    fun getCardById(id: Long): DoorCard? {
        if (id <= 0L) return null
        return _cardsFlow.value.firstOrNull { it.id == id }
    }

    /**
     * Returns the persisted [DoorCard] assigned to [slotNumber], or `null` if unoccupied.
     */
    fun getCardBySlot(slotNumber: Int): DoorCard? {
        if (slotNumber <= 0) return null
        return _cardsFlow.value.firstOrNull { it.slotNumber == slotNumber }
    }

    /**
     * Returns the currently selected [DoorCard], or `null` if no card is selected.
     */
    fun getActiveCard(): DoorCard? {
        val activeId = _activeCardIdFlow.value ?: return null
        return _cardsFlow.value.firstOrNull { it.id == activeId }
    }

    /**
     * Returns `true` when door-card emulation is paused so standard HCE payment apps
     * (e.g. Google Wallet) take priority.
     */
    fun isPausedForPayment(): Boolean = _isPausedFlow.value

    /**
     * Returns the lowest unused slot in `1..9`, or `(maxSlot + 1)` if all slots `1..9` are full.
     */
    fun nextAvailableSlot(): Int = synchronized(lock) {
        computeNextAvailableSlotLocked(_cardsFlow.value)
    }

    /**
     * Inserts a new [DoorCard] or updates an existing one (`card.id > 0`), resolving any
     * `slotNumber` collision (swapping on slot reassignment of an existing card, or shifting
     * contiguous occupied slots upward on insert) and refreshing all exposed [StateFlow]s.
     */
    @JvmOverloads
    fun insertOrUpdateCard(card: DoorCard, activateImmediately: Boolean = true): DoorCard =
        synchronized(lock) {
            val db = dbHelper.writableDatabase
            val savedCard: DoorCard

            db.beginTransaction()
            try {
                val currentCards = dbHelper.queryAllCards(db)
                val existing = if (card.id > 0L) {
                    currentCards.firstOrNull { it.id == card.id }
                } else {
                    null
                }

                val targetSlot = when {
                    card.slotNumber > 0 -> card.slotNumber
                    existing != null -> existing.slotNumber
                    else -> computeNextAvailableSlotLocked(currentCards)
                }

                if (existing != null) {
                    resolveSlotCollisionForUpdate(
                        db = db,
                        currentCards = currentCards,
                        updatingCard = existing,
                        targetSlot = targetSlot,
                    )
                    val normalized = normalizeCardForSave(
                        card = card,
                        resolvedId = existing.id,
                        resolvedSlot = targetSlot,
                        existing = existing,
                    )
                    dbHelper.updateCardRow(normalized, db)
                    savedCard = dbHelper.queryCardById(existing.id, db) ?: normalized
                } else {
                    resolveSlotCollisionForInsert(
                        db = db,
                        currentCards = currentCards,
                        targetSlot = targetSlot,
                    )
                    val normalized = normalizeCardForSave(
                        card = card,
                        resolvedId = 0L,
                        resolvedSlot = targetSlot,
                        existing = null,
                    )
                    val newId = dbHelper.insertCardRow(normalized, db)
                    savedCard = dbHelper.queryCardById(newId, db) ?: normalized.copy(id = newId)
                }

                val updatedCards = dbHelper.queryAllCards(db)
                db.setTransactionSuccessful()

                _cardsFlow.value = updatedCards

                if (activateImmediately) {
                    persistStateLocked(activeCardId = savedCard.id, paused = false)
                } else {
                    val currentActiveId = _activeCardIdFlow.value
                    if (currentActiveId != null && updatedCards.none { it.id == currentActiveId }) {
                        persistStateLocked(
                            activeCardId = updatedCards.firstOrNull()?.id,
                            paused = _isPausedFlow.value,
                        )
                    }
                }
            } finally {
                db.endTransaction()
            }

            savedCard
        }

    /**
     * Deletes the card identified by [cardId]. If the deleted card was active, automatically
     * selects the first remaining card (ordered by slot) or clears `activeCardId` when empty.
     */
    fun deleteCard(cardId: Long) = synchronized(lock) {
        if (cardId <= 0L) return@synchronized
        val db = dbHelper.writableDatabase
        val remainingCards: List<DoorCard>
        db.beginTransaction()
        try {
            dbHelper.deleteCardRow(cardId, db)
            remainingCards = dbHelper.queryAllCards(db)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }

        _cardsFlow.value = remainingCards

        val currentActiveId = _activeCardIdFlow.value
        val activeRemoved =
            currentActiveId == cardId ||
                (currentActiveId != null && remainingCards.none { it.id == currentActiveId })

        if (activeRemoved) {
            val nextActiveId = remainingCards.firstOrNull()?.id
            val nextPaused = if (remainingCards.isEmpty()) false else _isPausedFlow.value
            persistStateLocked(activeCardId = nextActiveId, paused = nextPaused)
        } else if (remainingCards.isEmpty() && _isPausedFlow.value) {
            persistStateLocked(activeCardId = null, paused = false)
        }
    }

    /**
     * Sets the active card to [cardId] (`null` clears active selection). When [unpause] is `true`,
     * also exits payment-pause mode so the selected card is immediately ready for emulation.
     */
    @JvmOverloads
    fun setActiveCard(cardId: Long?, unpause: Boolean = true) = synchronized(lock) {
        if (cardId == null || cardId <= 0L) {
            val nextPaused = if (unpause) false else _isPausedFlow.value
            persistStateLocked(activeCardId = null, paused = nextPaused)
            return@synchronized
        }

        val exists = _cardsFlow.value.any { it.id == cardId }
        if (!exists) {
            Log.w(TAG, "Ignoring setActiveCard($cardId): card does not exist")
            return@synchronized
        }

        val nextPaused = if (unpause) false else _isPausedFlow.value
        persistStateLocked(activeCardId = cardId, paused = nextPaused)
    }

    /**
     * Updates the payment-handoff pause state. When unpausing (`paused == false`) with no active
     * card selected and at least one stored card available, automatically selects the first card.
     */
    fun setPausedForPayment(paused: Boolean) = synchronized(lock) {
        var targetActiveId = _activeCardIdFlow.value
        if (!paused && targetActiveId == null && _cardsFlow.value.isNotEmpty()) {
            targetActiveId = _cardsFlow.value.first().id
        }
        persistStateLocked(activeCardId = targetActiveId, paused = paused)
    }

    /**
     * Cycles through stored cards and payment-pause mode for Quick Settings Tile taps:
     * - If `cards.isEmpty()` -> `(null, false)`
     * - If currently paused and cards exist -> unpauses & activates `cards[0]`, returns `(cards[0], false)`
     * - If active at `i < cards.lastIndex` -> activates `cards[i + 1]`, returns `(cards[i + 1], false)`
     * - If active at last card -> sets `paused = true` and returns `(activeCard, true)`
     */
    fun cycleNextCardOrPause(): Pair<DoorCard?, Boolean> = synchronized(lock) {
        val cards = _cardsFlow.value
        if (cards.isEmpty()) {
            if (_activeCardIdFlow.value != null || _isPausedFlow.value) {
                persistStateLocked(activeCardId = null, paused = false)
            }
            return@synchronized Pair(null, false)
        }

        if (_isPausedFlow.value) {
            val firstCard = cards[0]
            persistStateLocked(activeCardId = firstCard.id, paused = false)
            return@synchronized Pair(firstCard, false)
        }

        val currentActiveId = _activeCardIdFlow.value
        val currentIndex = if (currentActiveId != null) {
            cards.indexOfFirst { it.id == currentActiveId }
        } else {
            -1
        }

        return@synchronized when {
            currentIndex < 0 -> {
                val firstCard = cards[0]
                persistStateLocked(activeCardId = firstCard.id, paused = false)
                Pair(firstCard, false)
            }
            currentIndex < cards.lastIndex -> {
                val nextCard = cards[currentIndex + 1]
                persistStateLocked(activeCardId = nextCard.id, paused = false)
                Pair(nextCard, false)
            }
            else -> {
                val lastCard = cards[currentIndex]
                persistStateLocked(activeCardId = lastCard.id, paused = true)
                Pair(lastCard, true)
            }
        }
    }

    /**
     * Records an RF / HCE card tap event: increments `tap_count`, updates `last_tap_at_ms`,
     * inserts a [TapLogEntry], trims history beyond 100 entries, and refreshes [StateFlow]s.
     */
    @JvmOverloads
    fun recordCardTap(
        cardId: Long,
        modeLabel: String,
        timestampMs: Long = System.currentTimeMillis(),
    ) = synchronized(lock) {
        if (cardId <= 0L) return@synchronized
        val card = _cardsFlow.value.firstOrNull { it.id == cardId }
            ?: dbHelper.queryCardById(cardId)
            ?: return@synchronized

        val resolvedModeLabel = modeLabel.trim().ifEmpty { "NFC-A" }
        val db = dbHelper.writableDatabase
        val updatedCards: List<DoorCard>
        val updatedLogs: List<TapLogEntry>

        db.beginTransaction()
        try {
            dbHelper.incrementCardTapStats(card.id, timestampMs, db)
            dbHelper.insertTapLogAndTrim(
                cardId = card.id,
                cardName = card.name,
                timestampMs = timestampMs,
                modeLabel = resolvedModeLabel,
                maxEntries = CardDatabaseHelper.MAX_TAP_LOGS,
                db = db,
            )
            updatedCards = dbHelper.queryAllCards(db)
            updatedLogs = dbHelper.queryRecentTapLogs(CardDatabaseHelper.MAX_TAP_LOGS, db)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }

        _cardsFlow.value = updatedCards
        _recentLogsFlow.value = updatedLogs
    }

    /**
     * Returns up to [limit] most recent [TapLogEntry] items for [cardId].
     */
    @JvmOverloads
    fun getTapLogsForCard(cardId: Long, limit: Int = 20): List<TapLogEntry> = synchronized(lock) {
        if (cardId <= 0L || limit <= 0) return@synchronized emptyList()
        dbHelper.queryTapLogsForCard(cardId, limit)
    }

    private fun persistStateLocked(activeCardId: Long?, paused: Boolean) {
        prefs.edit()
            .putLong(KEY_ACTIVE_CARD_ID, activeCardId ?: NO_ACTIVE_CARD_ID)
            .putBoolean(KEY_PAUSED_FOR_PAYMENT, paused)
            .apply()
        _activeCardIdFlow.value = activeCardId
        _isPausedFlow.value = paused
    }

    private fun computeNextAvailableSlotLocked(cards: List<DoorCard>): Int {
        val usedSlots = cards.mapTo(HashSet()) { it.slotNumber }
        for (slot in 1..9) {
            if (slot !in usedSlots) return slot
        }
        val maxSlot = cards.maxOfOrNull { it.slotNumber } ?: 9
        return maxOf(maxSlot + 1, 10)
    }

    private fun resolveSlotCollisionForUpdate(
        db: SQLiteDatabase,
        currentCards: List<DoorCard>,
        updatingCard: DoorCard,
        targetSlot: Int,
    ) {
        val collidingCards = currentCards.filter {
            it.id != updatingCard.id && it.slotNumber == targetSlot
        }
        if (collidingCards.isEmpty()) return

        if (updatingCard.slotNumber != targetSlot) {
            // Swap the primary occupant into updatingCard's previous slot
            val primaryOccupant = collidingCards.first()
            dbHelper.updateCardSlot(primaryOccupant.id, updatingCard.slotNumber, db)
            // Defensive cleanup if extra duplicates existed
            if (collidingCards.size > 1) {
                var fallbackSlot = computeNextAvailableSlotLocked(currentCards)
                for (extra in collidingCards.drop(1)) {
                    dbHelper.updateCardSlot(extra.id, fallbackSlot, db)
                    fallbackSlot++
                }
            }
        } else {
            var fallbackSlot = computeNextAvailableSlotLocked(currentCards)
            for (extra in collidingCards) {
                dbHelper.updateCardSlot(extra.id, fallbackSlot, db)
                fallbackSlot++
            }
        }
    }

    private fun resolveSlotCollisionForInsert(
        db: SQLiteDatabase,
        currentCards: List<DoorCard>,
        targetSlot: Int,
    ) {
        if (currentCards.none { it.slotNumber == targetSlot }) return

        // Shift contiguous chain starting at targetSlot upward by 1 slot in reverse order
        val bySlot = currentCards.groupBy { it.slotNumber }
        val chainToShift = ArrayList<DoorCard>()
        var cursorSlot = targetSlot
        while (true) {
            val cardsAtSlot = bySlot[cursorSlot] ?: break
            chainToShift.addAll(cardsAtSlot)
            cursorSlot++
        }
        for (card in chainToShift.asReversed()) {
            dbHelper.updateCardSlot(card.id, card.slotNumber + 1, db)
        }
    }

    private fun normalizeCardForSave(
        card: DoorCard,
        resolvedId: Long,
        resolvedSlot: Int,
        existing: DoorCard?,
    ): DoorCard {
        val now = System.currentTimeMillis()
        val resolvedCreatedAt = when {
            existing != null && existing.createdAtMs > 0L -> existing.createdAtMs
            card.createdAtMs > 0L -> card.createdAtMs
            else -> now
        }
        val resolvedTapCount = if (existing != null) {
            maxOf(card.tapCount, existing.tapCount)
        } else {
            card.tapCount.coerceAtLeast(0)
        }
        val resolvedLastTapAt = if (existing != null) {
            maxOf(card.lastTapAtMs, existing.lastTapAtMs)
        } else {
            card.lastTapAtMs.coerceAtLeast(0L)
        }

        return card.copy(
            id = resolvedId,
            slotNumber = resolvedSlot.coerceAtLeast(1),
            name = card.name.trim().ifEmpty { "门禁卡 #$resolvedSlot" },
            uidHex = sanitizeHex(card.uidHex),
            atqaHex = sanitizeHex(card.atqaHex, fallback = "0400"),
            sakByte = card.sakByte and 0xFF,
            customAidHex = sanitizeHex(card.customAidHex),
            customApduResponseHex = sanitizeHex(card.customApduResponseHex),
            ratsTb1 = card.ratsTb1 and 0xFF,
            histBytesHex = sanitizeHex(card.histBytesHex),
            encryptedSectorsCsv = card.encryptedSectorsCsv.trim(),
            lastTapAtMs = resolvedLastTapAt,
            tapCount = resolvedTapCount,
            createdAtMs = resolvedCreatedAt,
        )
    }

    private fun sanitizeHex(raw: String, fallback: String = ""): String {
        if (raw.isBlank()) return fallback
        return try {
            HexUtils.normalizeHex(raw)
        } catch (_: IllegalArgumentException) {
            raw.trim().uppercase()
        }
    }

    companion object {
        private const val TAG = "P26CardRepository"

        const val PREFS_NAME = "p26_wallet_state"
        const val KEY_ACTIVE_CARD_ID = "active_card_id"
        const val KEY_PAUSED_FOR_PAYMENT = "paused_for_payment"
        private const val NO_ACTIVE_CARD_ID = -1L

        @Volatile
        private var instance: CardRepository? = null

        @JvmStatic
        fun getInstance(context: Context): CardRepository {
            return instance ?: synchronized(this) {
                instance ?: CardRepository(context).also { instance = it }
            }
        }
    }
}
