//
// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0
//

package org.p26.nfcwallet.ui.views

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.MotionEvent
import android.view.SoundEffectConstants
import android.view.View
import android.view.animation.PathInterpolator
import org.p26.nfcwallet.R
import org.p26.nfcwallet.model.CardSkin
import org.p26.nfcwallet.model.DoorCard
import org.p26.nfcwallet.ui.CardUiPalette
import org.p26.nfcwallet.util.HexUtils
import java.util.Locale
import kotlin.math.min

/**
 * Custom metallic skeuomorphic access card renderer tailored for Zinwa P26's
 * 1440x1440 @ 416dpi (498dp x 498dp) 1:1 Passport display.
 *
 * Renders all 5 [CardSkin] anodized/ceramic finishes with multi-stop diagonal
 * [LinearGradient], specular sheen, fine brushed micro-lines, keycap slot badge,
 * embossed monospace UID/SAK/ATQA foil, and a 950ms dual-ring RF pulse animation.
 */
class SkeuomorphicCardView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    var card: DoorCard? = null
        private set

    var isPaused: Boolean = false
        private set

    /**
     * Invoked when the user taps the top-right contactless RF emblem touch target
     * (48dp diameter / 24dp radius around `(rfCenterX, rfCenterY)`) while a card is bound.
     */
    var onRfPreviewClickListener: (() -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val cornerRadiusPx = dp(14f)
    private val borderWidthPx = dp(1.2f)
    private val focusBorderWidthPx = dp(1.9f)
    private val rfTouchRadiusPx = dp(24f)
    private val emblemRadii = floatArrayOf(dp(4.0f), dp(7.4f), dp(10.8f))

    private var rfCenterX = 0f
    private var rfCenterY = 0f
    private var trackingRfEmblemTouch = false

    private val cardRect = RectF()
    private val innerBevelRect = RectF()
    private val badgeRect = RectF()
    private val chipRect = RectF()
    private val pausedRect = RectF()
    private val arcRect = RectF()
    private val cardClipPath = Path()

    // Cached shaders rebuilt only when size or skin changes
    private var cachedShaderWidth = -1
    private var cachedShaderHeight = -1
    private var cachedSkin: CardSkin? = null
    private var surfaceShader: LinearGradient? = null
    private var sheenShader: LinearGradient? = null
    private var emptyShader: LinearGradient? = null

    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x58000000
    }

    private val surfacePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val brushLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(0.65f)
        color = 0x0BFFFFFF
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = borderWidthPx
    }

    private val dashedBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.2f)
        color = 0x55D4AF37
        pathEffect = DashPathEffect(floatArrayOf(dp(6f), dp(4f)), 0f)
    }

    private val innerHighlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(0.8f)
        color = 0x1EFFFFFF
    }

    private val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(0.9f)
        color = 0x26FFFFFF
    }

    private val pillFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val pillStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(0.9f)
    }

    private val emblemPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.85f)
        strokeCap = Paint.Cap.ROUND
    }

    private val rfPulsePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }

    private val chipEtchPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(0.9f)
    }

    private val monoBoldTypeface: Typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    private val monoRegularTypeface: Typeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
    private val sansBoldTypeface: Typeface = Typeface.create("sans-serif", Typeface.BOLD)
    private val sansMediumTypeface: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    private val slotTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = monoBoldTypeface
        textSize = sp(10.5f)
    }

    private val categoryTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = sansMediumTypeface
        textSize = sp(11.5f)
        color = 0xDBFFFFFF.toInt()
    }

    private val titleTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = sansBoldTypeface
        textSize = sp(17.5f)
        color = 0xFFF9FAFB.toInt()
        setShadowLayer(dp(2.5f), 0f, dp(1.2f), 0x88000000.toInt())
    }

    private val protoTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = monoRegularTypeface
        textSize = sp(10.2f)
        color = 0xFFE5E7EB.toInt()
    }

    private val uidLabelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = monoRegularTypeface
        textSize = sp(9.5f)
        color = 0x8CFFFFFF.toInt()
    }

    private val uidValuePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = monoBoldTypeface
        textSize = sp(12.5f)
        setShadowLayer(dp(1.5f), 0f, dp(0.9f), 0x77000000)
    }

    private val metaRightPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = monoRegularTypeface
        textSize = sp(10.0f)
        textAlign = Paint.Align.RIGHT
    }

    // RF Pulse Animator state
    private var rfAnimator: ValueAnimator? = null
    private var rfPulseProgress = 0f
    private var rfPulseActive = false
    private val rfInterpolator = PathInterpolator(0.16f, 1f, 0.3f, 1f)

    // Precomputed text/layout cache so 60/120fps RF pulse frames perform zero allocations
    private var displayCacheValid = false
    private var cachedTapMinuteBucket = -1L
    private var cachedEmptyTitle = ""
    private var cachedEmptySub = ""
    private var cachedEmptyHint = ""
    private var cachedUidLabel = ""
    private var cachedPausedLabel = ""
    private var cachedPausedBadgeWidth = 0f
    private var cachedSlotLabel = ""
    private var cachedSlotTextWidth = 0f
    private var cachedCategoryLabel = ""
    private var cachedSakAtqaStr = ""
    private var cachedLastTapStr = ""
    private var cachedSafeUid = ""
    private var cachedUidTextSizePx = sp(12.5f)
    private var cachedSafeTitle = ""
    private var cachedProtoLabel = ""
    private var cachedProtoWidth = 0f

    init {
        isClickable = true
        isFocusable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    fun bindCard(newCard: DoorCard?, paused: Boolean) {
        val skinChanged = card?.skin != newCard?.skin
        val changed = card != newCard || isPaused != paused
        card = newCard
        isPaused = paused
        if (skinChanged) {
            cachedSkin = null
        }
        contentDescription = if (newCard == null) {
            context.getString(R.string.card_empty_title)
        } else {
            "[${newCard.slotNumber}] ${newCard.name}"
        }
        if (changed || !displayCacheValid) {
            if (width > 0 && height > 0) {
                rebuildDisplayCache()
            } else {
                displayCacheValid = false
            }
        }
        invalidate()
    }

    /**
     * Runs a smooth 950ms dual-ring emerald & champagne-gold RF wave expansion
     * around the top-right contactless emblem.
     */
    fun triggerRfPulse() {
        rfAnimator?.cancel()
        rfPulseActive = true
        rfPulseProgress = 0f
        rfAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 950L
            interpolator = rfInterpolator
            addUpdateListener { anim ->
                rfPulseProgress = anim.animatedValue as Float
                postInvalidateOnAnimation()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    rfPulseActive = false
                    rfPulseProgress = 0f
                    postInvalidateOnAnimation()
                }

                override fun onAnimationCancel(animation: Animator) {
                    rfPulseActive = false
                    rfPulseProgress = 0f
                }
            })
            start()
        }
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        invalidate()
    }

    override fun onDetachedFromWindow() {
        rfAnimator?.cancel()
        rfAnimator = null
        rfPulseActive = false
        super.onDetachedFromWindow()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (isInRfEmblemTouchTarget(event.x, event.y)) {
                    trackingRfEmblemTouch = true
                    isPressed = true
                    return true
                }
                trackingRfEmblemTouch = false
            }

            MotionEvent.ACTION_MOVE -> {
                if (trackingRfEmblemTouch) {
                    if (!isInRfEmblemTouchTarget(event.x, event.y)) {
                        trackingRfEmblemTouch = false
                        isPressed = false
                    }
                    return true
                }
            }

            MotionEvent.ACTION_UP -> {
                if (trackingRfEmblemTouch) {
                    val shouldFire = isInRfEmblemTouchTarget(event.x, event.y)
                    trackingRfEmblemTouch = false
                    isPressed = false
                    if (shouldFire) {
                        playSoundEffect(SoundEffectConstants.CLICK)
                        onRfPreviewClickListener?.invoke()
                    }
                    return true
                }
            }

            MotionEvent.ACTION_CANCEL -> {
                if (trackingRfEmblemTouch) {
                    trackingRfEmblemTouch = false
                    isPressed = false
                    return true
                }
            }
        }
        return super.onTouchEvent(event)
    }

    private fun isInRfEmblemTouchTarget(x: Float, y: Float): Boolean {
        if (card == null || onRfPreviewClickListener == null) return false
        val dx = x - rfCenterX
        val dy = y - rfCenterY
        return (dx * dx + dy * dy) <= (rfTouchRadiusPx * rfTouchRadiusPx)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val inset = dp(2.5f)
        cardRect.set(inset, inset, w - inset, h - inset)
        innerBevelRect.set(
            cardRect.left + dp(1.2f),
            cardRect.top + dp(1.2f),
            cardRect.right - dp(1.2f),
            cardRect.bottom - dp(1.2f),
        )
        rfCenterX = cardRect.right - dp(24f)
        rfCenterY = cardRect.top + dp(23f)
        cardClipPath.reset()
        cardClipPath.addRoundRect(cardRect, cornerRadiusPx, cornerRadiusPx, Path.Direction.CW)
        cachedShaderWidth = -1
        cachedShaderHeight = -1
        if (w > 0 && h > 0) {
            rebuildDisplayCache()
        } else {
            displayCacheValid = false
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return

        val activeCard = card
        if (!displayCacheValid) {
            rebuildDisplayCache()
        } else if (!rfPulseActive && activeCard != null && activeCard.lastTapAtMs > 0L) {
            val nowMinute = System.currentTimeMillis() / 60_000L
            if (nowMinute != cachedTapMinuteBucket) {
                rebuildDisplayCache()
            }
        }

        if (activeCard == null) {
            drawEmptyPlaceholder(canvas)
        } else {
            drawMetallicCard(canvas, activeCard)
        }
    }

    private fun rebuildDisplayCache() {
        displayCacheValid = true
        val padH = dp(13f)
        val contentLeft = cardRect.left + padH
        val contentRight = cardRect.right - padH
        rfCenterX = contentRight - dp(11f)
        rfCenterY = cardRect.top + dp(12f) + dp(11f)

        val maxEmptyTextW = (cardRect.width() - dp(24f)).coerceAtLeast(dp(60f))
        cachedEmptyTitle = context.getString(R.string.card_empty_title)
        categoryTextPaint.textSize = sp(11.5f)
        cachedEmptySub = TextUtils.ellipsize(
            context.getString(R.string.card_empty_subtitle),
            categoryTextPaint,
            maxEmptyTextW,
            TextUtils.TruncateAt.END,
        ).toString()
        protoTextPaint.textSize = sp(9.8f)
        cachedEmptyHint = TextUtils.ellipsize(
            context.getString(R.string.card_empty_hint),
            protoTextPaint,
            maxEmptyTextW,
            TextUtils.TruncateAt.END,
        ).toString()

        cachedUidLabel = context.getString(R.string.card_uid_label)
        cachedPausedLabel = context.getString(R.string.card_paused_badge)
        protoTextPaint.textSize = sp(10.0f)
        cachedPausedBadgeWidth = protoTextPaint.measureText(cachedPausedLabel) + dp(6f) * 2f

        val c = card ?: return
        cachedTapMinuteBucket = if (c.lastTapAtMs > 0L) System.currentTimeMillis() / 60_000L else -1L

        cachedSlotLabel = CardUiPalette.slotBadgeText(c.slotNumber, includeAltPrefix = true)
        cachedSlotTextWidth = slotTextPaint.measureText(cachedSlotLabel)

        val badgeRight = contentLeft + cachedSlotTextWidth + dp(5.5f) * 2f
        val catLeft = badgeRight + dp(7f)
        val catMaxWidth = (rfCenterX - dp(18f) - catLeft).coerceAtLeast(dp(40f))
        categoryTextPaint.textSize = sp(11.5f)
        cachedCategoryLabel = TextUtils.ellipsize(
            CardUiPalette.categoryFullLabel(context, c.category),
            categoryTextPaint,
            catMaxWidth,
            TextUtils.TruncateAt.END,
        ).toString()

        val cleanAtqa = try {
            HexUtils.normalizeHex(c.atqaHex).ifEmpty { "0400" }
        } catch (_: IllegalArgumentException) {
            c.atqaHex
        }
        cachedSakAtqaStr = context.getString(R.string.card_sak_atqa_fmt, c.sakByte and 0xFF, cleanAtqa)
        cachedLastTapStr = CardUiPalette.formatRelativeTapTime(context, c.lastTapAtMs)

        metaRightPaint.textSize = sp(9.8f)
        val sakAtqaWidth = metaRightPaint.measureText(cachedSakAtqaStr)
        metaRightPaint.textSize = sp(10.0f)
        val lastTapWidth = metaRightPaint.measureText(cachedLastTapStr)
        val rightColWidth = maxOf(sakAtqaWidth, lastTapWidth)

        val normalizedUid = try {
            HexUtils.normalizeHex(c.uidHex)
        } catch (_: IllegalArgumentException) {
            c.uidHex.uppercase(Locale.US)
        }
        val formattedUid = if (normalizedUid.length <= 8) {
            HexUtils.formatColonHex(normalizedUid, spaced = true)
        } else {
            HexUtils.formatColonHex(normalizedUid, spaced = false)
        }
        val availUidWidth = (cardRect.width() - padH * 2f - rightColWidth - dp(10f)).coerceAtLeast(dp(80f))
        var uidTextSize = sp(12.5f)
        uidValuePaint.textSize = uidTextSize
        while (uidTextSize > sp(9.2f) && uidValuePaint.measureText(formattedUid) > availUidWidth) {
            uidTextSize -= dp(0.5f)
            uidValuePaint.textSize = uidTextSize
        }
        cachedUidTextSizePx = uidTextSize
        cachedSafeUid = TextUtils.ellipsize(
            formattedUid,
            uidValuePaint,
            availUidWidth,
            TextUtils.TruncateAt.MIDDLE,
        ).toString()

        titleTextPaint.textSize = sp(17.5f)
        val maxTitleW = (contentRight - contentLeft - dp(4f)).coerceAtLeast(dp(60f))
        cachedSafeTitle = TextUtils.ellipsize(
            c.name,
            titleTextPaint,
            maxTitleW,
            TextUtils.TruncateAt.END,
        ).toString()

        val protoPadH = dp(6f)
        protoTextPaint.textSize = sp(10.0f)
        val rawProto = CardUiPalette.protocolChipLabel(context, c)
        cachedProtoLabel = TextUtils.ellipsize(
            rawProto,
            protoTextPaint,
            (maxTitleW - protoPadH * 2f).coerceAtLeast(dp(40f)),
            TextUtils.TruncateAt.END,
        ).toString()
        cachedProtoWidth = min(protoTextPaint.measureText(cachedProtoLabel) + protoPadH * 2f, maxTitleW)
    }

    private fun ensureShaders(skin: CardSkin?) {
        if (cachedShaderWidth == width && cachedShaderHeight == height && cachedSkin == skin) {
            return
        }
        cachedShaderWidth = width
        cachedShaderHeight = height
        cachedSkin = skin

        if (skin == null) {
            emptyShader = LinearGradient(
                cardRect.left,
                cardRect.top,
                cardRect.right,
                cardRect.bottom,
                intArrayOf(0xFF1C212B.toInt(), 0xFF12161D.toInt(), 0xFF191815.toInt()),
                floatArrayOf(0f, 0.6f, 1f),
                Shader.TileMode.CLAMP,
            )
        } else {
            val spec = CardUiPalette.specFor(skin)
            surfaceShader = LinearGradient(
                cardRect.left,
                cardRect.top,
                cardRect.right,
                cardRect.bottom,
                spec.gradientColors,
                spec.gradientStops,
                Shader.TileMode.CLAMP,
            )
        }

        // 115-degree diagonal specular metallic sheen
        sheenShader = LinearGradient(
            cardRect.left,
            cardRect.top,
            cardRect.left + cardRect.width() * 0.85f,
            cardRect.top + cardRect.height() * 0.95f,
            intArrayOf(0x22FFFFFF, 0x07FFFFFF, 0x00FFFFFF),
            floatArrayOf(0f, 0.38f, 0.54f),
            Shader.TileMode.CLAMP,
        )
    }

    private fun drawEmptyPlaceholder(canvas: Canvas) {
        ensureShaders(null)

        // Subtle drop shadow
        canvas.save()
        canvas.translate(0f, dp(2f))
        canvas.drawRoundRect(cardRect, cornerRadiusPx, cornerRadiusPx, shadowPaint)
        canvas.restore()

        // Carbon empty card fill + sheen
        surfacePaint.shader = emptyShader
        canvas.drawRoundRect(cardRect, cornerRadiusPx, cornerRadiusPx, surfacePaint)

        canvas.save()
        canvas.clipPath(cardClipPath)
        drawBrushedMicroLines(canvas)
        sheenPaint.shader = sheenShader
        canvas.drawRect(cardRect, sheenPaint)
        canvas.restore()

        // Border (gold solid on DPAD focus, dashed champagne gold otherwise)
        if (isFocused) {
            borderPaint.strokeWidth = focusBorderWidthPx
            borderPaint.color = 0xFFFBBF24.toInt()
            canvas.drawRoundRect(cardRect, cornerRadiusPx, cornerRadiusPx, borderPaint)
        } else {
            canvas.drawRoundRect(cardRect, cornerRadiusPx, cornerRadiusPx, dashedBorderPaint)
        }

        val cx = cardRect.centerX()
        val cy = cardRect.centerY()

        // Contactless + Plus emblem above center (generous vertical clearance for large font scales)
        val iconCenterY = cy - dp(32f)
        if (rfPulseActive) {
            drawPulseRings(canvas, cx, iconCenterY)
        }
        pillFillPaint.color = 0x33D4AF37
        pillStrokePaint.color = 0x66FBBF24
        canvas.drawCircle(cx, iconCenterY, dp(18f), pillFillPaint)
        canvas.drawCircle(cx, iconCenterY, dp(18f), pillStrokePaint)

        emblemPaint.color = 0xFFFDE68A.toInt()
        val plusHalf = dp(6.5f)
        canvas.drawLine(cx - plusHalf, iconCenterY, cx + plusHalf, iconCenterY, emblemPaint)
        canvas.drawLine(cx, iconCenterY - plusHalf, cx, iconCenterY + plusHalf, emblemPaint)

        // Empty state title & instructions
        titleTextPaint.textAlign = Paint.Align.CENTER
        titleTextPaint.textSize = sp(16f)
        titleTextPaint.color = 0xFFF3F4F6.toInt()
        canvas.drawText(cachedEmptyTitle, cx, cy + dp(8f), titleTextPaint)

        categoryTextPaint.textAlign = Paint.Align.CENTER
        categoryTextPaint.textSize = sp(11.5f)
        categoryTextPaint.color = 0xFFFCD34D.toInt()
        canvas.drawText(cachedEmptySub, cx, cy + dp(27f), categoryTextPaint)

        protoTextPaint.textAlign = Paint.Align.CENTER
        protoTextPaint.textSize = sp(9.8f)
        protoTextPaint.color = 0x99FFFFFF.toInt()
        canvas.drawText(cachedEmptyHint, cx, cy + dp(45f), protoTextPaint)

        // Restore alignments for active card mode
        titleTextPaint.textAlign = Paint.Align.LEFT
        categoryTextPaint.textAlign = Paint.Align.LEFT
        protoTextPaint.textAlign = Paint.Align.LEFT
    }

    private fun drawMetallicCard(canvas: Canvas, c: DoorCard) {
        val spec = CardUiPalette.specFor(c.skin)
        ensureShaders(c.skin)

        // Ambient shadow
        canvas.save()
        canvas.translate(0f, dp(2.2f))
        canvas.drawRoundRect(cardRect, cornerRadiusPx, cornerRadiusPx, shadowPaint)
        canvas.restore()

        // Base multi-stop metallic gradient
        surfacePaint.shader = surfaceShader
        canvas.drawRoundRect(cardRect, cornerRadiusPx, cornerRadiusPx, surfacePaint)

        // Clipped interior textures: brushed micro-lines, metallic chip watermark, specular sheen, paused veil
        canvas.save()
        canvas.clipPath(cardClipPath)
        drawBrushedMicroLines(canvas)
        drawSubtleSmartChipEtch(canvas, spec.foilPrimaryColor)
        sheenPaint.shader = sheenShader
        canvas.drawRect(cardRect, sheenPaint)

        if (isPaused) {
            pillFillPaint.color = 0x4D090B10
            canvas.drawRect(cardRect, pillFillPaint)
        }
        canvas.restore()

        // Inner bevel highlight & crisp 1.2dp metallic outer border
        canvas.drawRoundRect(
            innerBevelRect,
            cornerRadiusPx - dp(1f),
            cornerRadiusPx - dp(1f),
            innerHighlightPaint,
        )
        borderPaint.strokeWidth = if (isFocused) focusBorderWidthPx else borderWidthPx
        borderPaint.color = if (isFocused) 0xFFFDE68A.toInt() else spec.borderColor
        canvas.drawRoundRect(cardRect, cornerRadiusPx, cornerRadiusPx, borderPaint)

        val padH = dp(13f)
        val padV = dp(12f)
        val contentLeft = cardRect.left + padH
        val contentRight = cardRect.right - padH
        val contentTop = cardRect.top + padV
        val contentBottom = cardRect.bottom - padV

        // 1. Top-Right Contactless RF Emblem + Animated Concentric RF Pulse Rings
        rfCenterX = contentRight - dp(11f)
        rfCenterY = contentTop + dp(11f)
        drawContactlessEmblemAndPulse(canvas, rfCenterX, rfCenterY, spec.emblemTintColor)

        // 2. Top-Left Keycap Slot Badge [1·Alt+W] + Category Label
        slotTextPaint.color = spec.foilPrimaryColor
        val badgePadH = dp(5.5f)
        val badgeH = dp(20f)
        badgeRect.set(
            contentLeft,
            contentTop,
            contentLeft + cachedSlotTextWidth + badgePadH * 2f,
            contentTop + badgeH,
        )
        pillFillPaint.color = 0x78000000
        pillStrokePaint.color = 0x3DFFFFFF
        canvas.drawRoundRect(badgeRect, dp(5f), dp(5f), pillFillPaint)
        canvas.drawRoundRect(badgeRect, dp(5f), dp(5f), pillStrokePaint)

        val slotTextBaseline = badgeRect.centerY() - (slotTextPaint.descent() + slotTextPaint.ascent()) / 2f
        canvas.drawText(cachedSlotLabel, badgeRect.left + badgePadH, slotTextBaseline, slotTextPaint)

        categoryTextPaint.textSize = sp(11.5f)
        categoryTextPaint.color = 0xDEFFFFFF.toInt()
        val catLeft = badgeRect.right + dp(7f)
        canvas.drawText(cachedCategoryLabel, catLeft, slotTextBaseline, categoryTextPaint)

        // 3. Bottom Embossed Foil Metadata Section
        val dividerY = contentBottom - dp(35f)
        canvas.drawLine(contentLeft, dividerY, contentRight, dividerY, dividerPaint)

        val topMetaBaseline = dividerY + dp(14f)
        val bottomMetaBaseline = contentBottom - dp(2f)

        metaRightPaint.color = 0xBFFFFFFF.toInt()
        metaRightPaint.textSize = sp(9.8f)
        canvas.drawText(cachedSakAtqaStr, contentRight, topMetaBaseline, metaRightPaint)

        metaRightPaint.color = if (c.lastTapAtMs > 0L && !isPaused) {
            0xFF6EE7B7.toInt()
        } else {
            0x9EFFFFFF.toInt()
        }
        metaRightPaint.textSize = sp(10.0f)
        canvas.drawText(cachedLastTapStr, contentRight, bottomMetaBaseline, metaRightPaint)

        // Left metadata: UID (HEX) + Embossed UID value
        canvas.drawText(cachedUidLabel, contentLeft, topMetaBaseline, uidLabelPaint)

        uidValuePaint.color = if (isPaused) 0xB8FDE68A.toInt() else spec.foilPrimaryColor
        uidValuePaint.textSize = cachedUidTextSizePx
        canvas.drawText(cachedSafeUid, contentLeft, bottomMetaBaseline, uidValuePaint)

        // 4. Middle Card Title & Protocol / Paused Pills
        val midTop = badgeRect.bottom + dp(6f)
        val midBottom = dividerY - dp(6f)
        val midCenterY = (midTop + midBottom) * 0.5f

        titleTextPaint.textSize = sp(17.5f)
        titleTextPaint.color = if (isPaused) 0xD8F9FAFB.toInt() else 0xFFF9FAFB.toInt()
        val titleBaseline = midCenterY - dp(4f)
        canvas.drawText(cachedSafeTitle, contentLeft, titleBaseline, titleTextPaint)

        // Protocol chip below title
        protoTextPaint.textSize = sp(10.0f)
        protoTextPaint.color = 0xFFE5E7EB.toInt()
        val protoPadH = dp(6f)
        val protoH = dp(18.5f)
        val protoTop = titleBaseline + dp(7f)
        chipRect.set(contentLeft, protoTop, contentLeft + cachedProtoWidth, protoTop + protoH)

        pillFillPaint.color = 0x22FFFFFF
        pillStrokePaint.color = 0x33FFFFFF
        canvas.drawRoundRect(chipRect, dp(4.5f), dp(4.5f), pillFillPaint)
        canvas.drawRoundRect(chipRect, dp(4.5f), dp(4.5f), pillStrokePaint)
        val protoBaseline = chipRect.centerY() - (protoTextPaint.descent() + protoTextPaint.ascent()) / 2f
        canvas.drawText(cachedProtoLabel, chipRect.left + protoPadH, protoBaseline, protoTextPaint)

        // Paused overlay badge when isPaused = true
        if (isPaused) {
            protoTextPaint.color = 0xFFFDE68A.toInt()
            val pLeft = chipRect.right + dp(6f)
            if (pLeft + cachedPausedBadgeWidth <= contentRight + dp(2f)) {
                pausedRect.set(pLeft, protoTop, pLeft + cachedPausedBadgeWidth, protoTop + protoH)
                pillFillPaint.color = 0x44F59E0B
                pillStrokePaint.color = 0x88FBBF24.toInt()
                canvas.drawRoundRect(pausedRect, dp(4.5f), dp(4.5f), pillFillPaint)
                canvas.drawRoundRect(pausedRect, dp(4.5f), dp(4.5f), pillStrokePaint)
                canvas.drawText(cachedPausedLabel, pausedRect.left + protoPadH, protoBaseline, protoTextPaint)
            }
        }
    }

    private fun drawBrushedMicroLines(canvas: Canvas) {
        val step = dp(3.8f)
        var y = cardRect.top + step
        var index = 0
        while (y < cardRect.bottom) {
            brushLinePaint.color = if (index % 2 == 0) 0x09FFFFFF else 0x0A000000
            canvas.drawLine(cardRect.left, y, cardRect.right, y - dp(4f), brushLinePaint)
            y += step
            index++
        }
    }

    private fun drawSubtleSmartChipEtch(canvas: Canvas, foilColor: Int) {
        val chipW = dp(28f)
        val chipH = dp(20f)
        val right = cardRect.right - dp(14f)
        val top = cardRect.centerY() - dp(8f)
        arcRect.set(right - chipW, top, right, top + chipH)

        chipEtchPaint.color = (foilColor and 0x00FFFFFF) or 0x26000000
        canvas.drawRoundRect(arcRect, dp(3.5f), dp(3.5f), chipEtchPaint)
        canvas.drawLine(arcRect.left, arcRect.centerY(), arcRect.right, arcRect.centerY(), chipEtchPaint)
        canvas.drawLine(arcRect.centerX(), arcRect.top, arcRect.centerX(), arcRect.bottom, chipEtchPaint)
    }

    private fun drawPulseRings(canvas: Canvas, cx: Float, cy: Float) {
        // Outer Ring 1: Emerald (#34D399)
        val t1 = rfPulseProgress.coerceIn(0f, 1f)
        val r1 = dp(8f) + dp(23f) * t1
        val a1 = ((1f - t1) * 235f).toInt().coerceIn(0, 255)
        rfPulsePaint.strokeWidth = dp(2.0f)
        rfPulsePaint.color = (a1 shl 24) or 0x0034D399
        canvas.drawCircle(cx, cy, r1, rfPulsePaint)

        // Inner Staggered Ring 2: Champagne Gold (#FBBF24)
        if (rfPulseProgress > 0.14f) {
            val t2 = ((rfPulseProgress - 0.14f) / 0.86f).coerceIn(0f, 1f)
            val r2 = dp(7f) + dp(19f) * t2
            val a2 = ((1f - t2) * 215f).toInt().coerceIn(0, 255)
            rfPulsePaint.strokeWidth = dp(1.4f)
            rfPulsePaint.color = (a2 shl 24) or 0x00FBBF24
            canvas.drawCircle(cx, cy, r2, rfPulsePaint)
        }
    }

    private fun drawContactlessEmblemAndPulse(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        tintColor: Int,
    ) {
        if (rfPulseActive) {
            drawPulseRings(canvas, cx, cy)
        }

        // Subtle circular contactless badge well
        pillFillPaint.color = 0x30000000
        canvas.drawCircle(cx, cy, dp(12.5f), pillFillPaint)

        // Three crisp concentric RF wave arcs facing right
        val waveOriginX = cx - dp(5.5f)
        emblemPaint.color = if (isPaused) 0x77FFFFFF else ((tintColor and 0x00FFFFFF) or 0xE6000000.toInt())
        for (i in emblemRadii.indices) {
            val r = emblemRadii[i]
            arcRect.set(waveOriginX - r, cy - r, waveOriginX + r, cy + r)
            canvas.drawArc(arcRect, -42f, 84f, false, emblemPaint)
        }
    }

    private fun dp(value: Float): Float = value * density

    private fun sp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, resources.displayMetrics)
}
