//
// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0
//

package org.p26.nfcwallet.ui

import android.content.Context
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.format.DateFormat
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.DialogFragment
import com.google.android.material.color.MaterialColors
import org.p26.nfcwallet.R
import org.p26.nfcwallet.model.CardCategory
import org.p26.nfcwallet.model.DoorCard
import org.p26.nfcwallet.model.EncryptionVerdict
import org.p26.nfcwallet.nfc.NciParamMapper
import org.p26.nfcwallet.util.HexUtils
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Shared Material 3 theme styling helpers, P26 30-key Passport numpad mapping,
 * and NCI byte preview formatting.
 */
object CardUiPalette {

    /**
     * Zinwa P26 Passport 3x3 physical numpad block (`P26-keyboard.kl`):
     * W=1, E=2, R=3, S=4, D=5, F=6, Z=7, X=8, C=9.
     */
    val P26_ALT_KEYCODE_TO_SLOT: Map<Int, Int> = mapOf(
        KeyEvent.KEYCODE_W to 1,
        KeyEvent.KEYCODE_E to 2,
        KeyEvent.KEYCODE_R to 3,
        KeyEvent.KEYCODE_S to 4,
        KeyEvent.KEYCODE_D to 5,
        KeyEvent.KEYCODE_F to 6,
        KeyEvent.KEYCODE_Z to 7,
        KeyEvent.KEYCODE_X to 8,
        KeyEvent.KEYCODE_C to 9,
    )

    private val SLOT_TO_P26_LETTER = arrayOf("", "W", "E", "R", "S", "D", "F", "Z", "X", "C")

    fun hasPhysicalQwertyKeyboard(context: Context): Boolean =
        context.resources.configuration.keyboard == Configuration.KEYBOARD_QWERTY

    fun p26LetterForSlot(slot: Int): String =
        if (slot in 1..9) SLOT_TO_P26_LETTER[slot] else ""

    fun slotBadgeText(context: Context, slot: Int, includeAltPrefix: Boolean = true): String {
        val letter = p26LetterForSlot(slot)
        val showAltHint = includeAltPrefix && hasPhysicalQwertyKeyboard(context) && letter.isNotEmpty()
        return when {
            showAltHint -> "$slot · Alt+$letter"
            includeAltPrefix -> "#$slot"
            else -> "[$slot]"
        }
    }

    fun themeColor(view: View, attrRes: Int, fallback: Int = 0xFF666666.toInt()): Int =
        MaterialColors.getColor(view, attrRes, fallback)

    fun themeColor(context: Context, attrRes: Int, fallback: Int = 0xFF666666.toInt()): Int =
        MaterialColors.getColor(context, attrRes, fallback)

    fun styleSelectablePill(view: TextView, selected: Boolean, cornerDp: Float = 10f) {
        val density = view.resources.displayMetrics.density
        val bgColor = themeColor(
            view,
            if (selected) {
                com.google.android.material.R.attr.colorSecondaryContainer
            } else {
                com.google.android.material.R.attr.colorSurfaceContainerLowest
            },
        )
        val strokeColor = themeColor(
            view,
            if (selected) {
                androidx.appcompat.R.attr.colorPrimary
            } else {
                com.google.android.material.R.attr.colorOutlineVariant
            },
        )
        val textColor = themeColor(
            view,
            if (selected) {
                com.google.android.material.R.attr.colorOnSecondaryContainer
            } else {
                com.google.android.material.R.attr.colorOnSurfaceVariant
            },
        )
        val strokePx = ((if (selected) 1.4f else 1.0f) * density).toInt().coerceAtLeast(1)
        view.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = cornerDp * density
            setColor(bgColor)
            setStroke(strokePx, strokeColor)
        }
        view.setTextColor(textColor)
        view.setTypeface(
            view.typeface,
            if (selected) Typeface.BOLD else Typeface.NORMAL,
        )
    }

    fun styleRoundedBadge(view: TextView, bgColor: Int, fgColor: Int, cornerDp: Float = 10f) {
        val density = view.resources.displayMetrics.density
        view.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = cornerDp * density
            setColor(bgColor)
        }
        view.setTextColor(fgColor)
    }

    fun categoryFullLabel(context: Context, category: CardCategory): String = when (category) {
        CardCategory.OFFICE -> context.getString(R.string.category_office_full)
        CardCategory.COMMUNITY -> context.getString(R.string.category_community_full)
        CardCategory.GARAGE -> context.getString(R.string.category_garage_full)
        CardCategory.CUSTOM_CPU -> context.getString(R.string.category_cpu_full)
    }

    fun categoryShortLabel(context: Context, category: CardCategory): String = when (category) {
        CardCategory.OFFICE -> context.getString(R.string.category_office_short)
        CardCategory.COMMUNITY -> context.getString(R.string.category_community_short)
        CardCategory.GARAGE -> context.getString(R.string.category_garage_short)
        CardCategory.CUSTOM_CPU -> context.getString(R.string.category_cpu_short)
    }

    fun protocolChipLabel(context: Context, card: DoorCard): String = when {
        card.verdict == EncryptionVerdict.UNSUPPORTED_RANDOM_RID_08 ->
            context.getString(R.string.proto_rid_08_conflict)
        card.hasCustomApdu ->
            context.getString(R.string.proto_uid_plus_hce)
        card.verdict == EncryptionVerdict.M1_SECTOR_ENCRYPTED_UID_ONLY ->
            context.getString(R.string.proto_m1_uid_only)
        card.verdict == EncryptionVerdict.ISO_DEP_CPU_CARD ->
            context.getString(R.string.proto_iso_dep_uid)
        card.uidHex.length == 14 ->
            context.getString(R.string.proto_fixed_uid_7b)
        else ->
            context.getString(R.string.proto_fixed_uid)
    }

    fun formatRelativeTapTime(context: Context, timestampMs: Long): String {
        if (timestampMs <= 0L) {
            return context.getString(R.string.card_last_tap_never)
        }
        val nowCal = Calendar.getInstance()
        val tapCal = Calendar.getInstance().apply { timeInMillis = timestampMs }
        val hm = DateFormat.format("HH:mm", Date(timestampMs)).toString()

        val sameDay = nowCal.get(Calendar.YEAR) == tapCal.get(Calendar.YEAR) &&
            nowCal.get(Calendar.DAY_OF_YEAR) == tapCal.get(Calendar.DAY_OF_YEAR)
        if (sameDay) {
            val rel = context.getString(R.string.card_time_today_fmt, hm)
            return context.getString(R.string.card_last_tap_fmt, rel)
        }

        val yestCal = (nowCal.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -1) }
        val isYesterday = yestCal.get(Calendar.YEAR) == tapCal.get(Calendar.YEAR) &&
            yestCal.get(Calendar.DAY_OF_YEAR) == tapCal.get(Calendar.DAY_OF_YEAR)
        if (isYesterday) {
            val rel = context.getString(R.string.card_time_yesterday_fmt, hm)
            return context.getString(R.string.card_last_tap_fmt, rel)
        }

        val mdHm = DateFormat.format("MM-dd HH:mm", Date(timestampMs)).toString()
        return context.getString(R.string.card_last_tap_fmt, mdHm)
    }

    /**
     * Computes exact ST21NFC `CORE_SET_CONFIG_CMD` (`20 02`) register bytes for the inspector UI.
     */
    fun buildNciInspectorText(card: DoorCard, isPaused: Boolean): String {
        if (isPaused) {
            return buildString {
                appendLine("// PAUSED -> Standard HCE / Payment Routing")
                appendLine("emulateNfcTechnologyATag(enable = false)")
                appendLine("overwriteRoutingTable(DEFAULT)")
                appendLine("> CORE_SET_CONFIG_CMD (20 02 ...)")
                appendLine("  85 01 01          // NFCC_CONFIG_CONTROL = AUTO")
                appendLine("  32 01 20          // LA_SEL_INFO = ISO-DEP (0x20)")
                appendLine("  33 00             // LA_NFCID1 = Dynamic 08:XX:XX:XX")
                appendLine("  58 01 00          // LI_A_RATS_TB1 = 0x00")
                append("  59 00             // LI_A_HIST_BY = empty")
            }
        }

        val cfg = try {
            NciParamMapper.mapDoorCard(card)
        } catch (_: IllegalArgumentException) {
            null
        }
        val uidBytes = cfg?.uidBytes ?: ByteArray(0)
        val sddByte = (cfg?.bitFrameSdd?.toInt() ?: 0x04) and 0xFF
        val platformByte = (cfg?.platformConfig?.toInt() ?: 0x00) and 0xFF
        val selInfoByte = (cfg?.selInfo?.toInt() ?: 0x00) and 0xFF
        val tb1Byte = (cfg?.ratsTb1?.toInt() ?: 0x00) and 0xFF
        val histBytes = cfg?.histBytes ?: ByteArray(0)

        val uidSpaced = uidBytes.joinToString(" ") { String.format(Locale.US, "%02X", it.toInt() and 0xFF) }
        val histSpaced = histBytes.joinToString(" ") { String.format(Locale.US, "%02X", it.toInt() and 0xFF) }

        return buildString {
            appendLine("// Slot [${card.slotNumber}] ${card.name} -> NFCC (NCI 2.0)")
            appendLine("overwriteRoutingTable(DH = 0x00)")
            appendLine("emulateNfcTechnologyATag(enable = true)")
            appendLine("> CORE_SET_CONFIG_CMD (20 02 ...)")
            appendLine("  85 01 00          // NFCC_CONFIG_CONTROL (lock host RF)")
            appendLine(String.format(Locale.US, "  30 01 %02X          // LA_BIT_FRAME_SDD (ATQA[0])", sddByte))
            appendLine(String.format(Locale.US, "  31 01 %02X          // LA_PLATFORM_CONFIG (ATQA[1])", platformByte))
            appendLine(String.format(Locale.US, "  32 01 %02X          // LA_SEL_INFO (%s)", selInfoByte, card.sakCompatMode.code))
            appendLine(
                String.format(
                    Locale.US,
                    "  33 %02X %s // LA_NFCID1 (%dB UID)",
                    uidBytes.size,
                    uidSpaced.ifEmpty { "--" },
                    uidBytes.size,
                )
            )
            appendLine(String.format(Locale.US, "  58 01 %02X          // LI_A_RATS_TB1", tb1Byte))
            if (histBytes.isEmpty()) {
                append("  59 00             // LI_A_HIST_BY (empty)")
            } else {
                append(String.format(Locale.US, "  59 %02X %s // LI_A_HIST_BY", histBytes.size, histSpaced))
            }
            if (card.hasCustomApdu) {
                appendLine()
                appendLine("// HCE Screen-Off APDU Rule (requireDeviceUnlock=false)")
                appendLine("  AID : ${HexUtils.normalizeHex(card.customAidHex)}")
                append("  RSP : ${HexUtils.normalizeHex(card.customApduResponseHex)}")
            }
        }
    }

    /**
     * Vertical [LinearLayout] dialog container that enforces [maxDialogHeightPx] during [onMeasure]
     * so header and sticky footer remain 100% visible on 498dp 1:1 square viewports.
     */
    class BoundedDialogLinearLayout @JvmOverloads constructor(
        context: Context,
        attrs: AttributeSet? = null,
        defStyleAttr: Int = 0,
    ) : LinearLayout(context, attrs, defStyleAttr) {

        var maxDialogHeightPx: Int = Int.MAX_VALUE
            set(value) {
                if (field != value) {
                    field = value
                    requestLayout()
                }
            }

        init {
            clipToOutline = true
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val cappedHeightSpec = if (maxDialogHeightPx < Int.MAX_VALUE) {
                val mode = MeasureSpec.getMode(heightMeasureSpec)
                val size = MeasureSpec.getSize(heightMeasureSpec)
                when (mode) {
                    MeasureSpec.UNSPECIFIED ->
                        MeasureSpec.makeMeasureSpec(maxDialogHeightPx, MeasureSpec.AT_MOST)
                    MeasureSpec.AT_MOST ->
                        MeasureSpec.makeMeasureSpec(minOf(size, maxDialogHeightPx), MeasureSpec.AT_MOST)
                    else ->
                        MeasureSpec.makeMeasureSpec(minOf(size, maxDialogHeightPx), MeasureSpec.EXACTLY)
                }
            } else {
                heightMeasureSpec
            }
            super.onMeasure(widthMeasureSpec, cappedHeightSpec)
        }
    }

    /**
     * Configures a square-viewport dialog window and caps [dialogRoot] height to `WindowMetrics`
     * minus `systemBars() | ime() | displayCutout()`.
     */
    fun configureSquareDialogWindow(
        fragment: DialogFragment,
        dialogRoot: BoundedDialogLinearLayout,
    ) {
        val window = fragment.dialog?.window ?: return
        val activity = fragment.activity ?: return
        val density = fragment.resources.displayMetrics.density
        val verticalMarginPx = (16f * density).toInt()
        val minDialogHeightPx = (160f * density).toInt()

        fun computeAndApplyBounds(liveWindowInsets: WindowInsetsCompat? = null) {
            val wm = activity.windowManager.currentWindowMetrics
            val wmInsets = wm.windowInsets.getInsets(
                WindowInsets.Type.systemBars() or
                    WindowInsets.Type.ime() or
                    WindowInsets.Type.displayCutout()
            )
            val liveInsets = liveWindowInsets?.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.ime() or
                    WindowInsetsCompat.Type.displayCutout()
            )
            val insetLeft = maxOf(wmInsets.left, liveInsets?.left ?: 0)
            val insetRight = maxOf(wmInsets.right, liveInsets?.right ?: 0)
            val insetTop = maxOf(wmInsets.top, liveInsets?.top ?: 0)
            val insetBottom = maxOf(wmInsets.bottom, liveInsets?.bottom ?: 0)

            val usableWidth = (wm.bounds.width() - insetLeft - insetRight).coerceAtLeast(1)
            val usableHeight = (wm.bounds.height() - insetTop - insetBottom)
                .coerceAtLeast(minDialogHeightPx)
            val targetWidth = minOf((usableWidth * 0.93f).toInt(), (464f * density).toInt())
            val targetMaxHeight = (usableHeight - verticalMarginPx).coerceAtLeast(minDialogHeightPx)

            dialogRoot.maxDialogHeightPx = targetMaxHeight
            if (window.attributes.width != targetWidth ||
                window.attributes.height != ViewGroup.LayoutParams.WRAP_CONTENT
            ) {
                window.setLayout(targetWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
        }

        window.setBackgroundDrawableResource(android.R.color.transparent)
        @Suppress("DEPRECATION")
        window.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        )
        computeAndApplyBounds(ViewCompat.getRootWindowInsets(window.decorView))

        ViewCompat.setOnApplyWindowInsetsListener(window.decorView) { view, windowInsets ->
            computeAndApplyBounds(windowInsets)
            ViewCompat.onApplyWindowInsets(view, windowInsets)
        }
        ViewCompat.requestApplyInsets(window.decorView)
    }
}
