package com.andrerinas.openheadunit.neta

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import kotlin.math.min

/**
 * Custom Canvas view rendering the floating EV battery card over Android Auto navigation,
 * 1:1 with BeeLauncher's `NavBatteryCardView`.
 */
class NavBatteryCardView(context: Context) : View(context) {

    var scale: Float = 1.0f
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    private var model: NavBatteryCardModel? = null
    private var night: Boolean = false

    private val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val rect = RectF()

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setLayerType(LAYER_TYPE_SOFTWARE, null)
    }

    override fun onTouchEvent(event: MotionEvent?): Boolean = false

    fun setModel(m: NavBatteryCardModel?) {
        if (m == model) return
        model = m
        invalidate()
    }

    fun setNight(isNight: Boolean) {
        if (isNight == night) return
        night = isNight
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val m = model ?: return
        val s = scale
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val headerColor = if (night) Color.rgb(129, 201, 149) else Color.rgb(23, 97, 45)
        var detailColor = if (night) Color.rgb(232, 234, 237) else Color.rgb(32, 33, 36)

        val cornerRadius = 21f * s
        val inset = SHADOW_INSET_PX * s
        val cardRight = w - inset
        val cardBottom = h - inset

        rect.set(inset, inset, cardRight, cardBottom)
        val shadowColor = Color.argb(if (night) 90 else 40, 0, 0, 0)
        shadowPaint.color = shadowColor
        shadowPaint.setShadowLayer(5f * s, 0f, 2f * s, shadowColor)
        canvas.drawRoundRect(rect, cornerRadius, cornerRadius, shadowPaint)

        cardPaint.color = if (night) Color.rgb(48, 49, 52) else Color.WHITE
        canvas.drawRoundRect(rect, cornerRadius, cornerRadius, cardPaint)

        val padX = 32f * s
        val contentLeft = inset + padX
        val iconTop = inset + (20f * s)

        // Battery outline + terminal tip + dynamic SOC fill
        strokePaint.color = headerColor
        strokePaint.strokeWidth = 3f * s
        rect.set(contentLeft, iconTop, contentLeft + (33f * s), iconTop + (18f * s))
        canvas.drawRoundRect(rect, inset, inset, strokePaint)

        fillPaint.color = headerColor
        val headerSize = 34f * s
        val tipBottomOffset = 12f * s
        canvas.drawRect(
            contentLeft + headerSize,
            iconTop + (6f * s),
            contentLeft + (37f * s),
            iconTop + tipBottomOffset,
            fillPaint
        )
        val fillRight = contentLeft + ((((m.socPercent * 25f) / 100f) + 4f) * s)
        canvas.drawRect(
            contentLeft + inset,
            iconTop + inset,
            fillRight,
            iconTop + (14f * s),
            fillPaint
        )

        // Top row: SOC % + estimated range
        titlePaint.color = headerColor
        titlePaint.textSize = headerSize
        val textLeft = contentLeft + (46f * s)
        val headerBaseline = inset + (42f * s)
        canvas.drawText(m.socLabel, textLeft, headerBaseline, titlePaint)
        val socWidth = titlePaint.measureText(m.socLabel)
        titlePaint.textSize = 27f * s
        canvas.drawText(m.rangeLabel, textLeft + socWidth + tipBottomOffset, headerBaseline, titlePaint)

        // Middle row: trip battery usage / arrival SOC / shortage warning
        if (m.detailPending) {
            detailColor = if (night) Color.rgb(154, 160, 166) else Color.rgb(128, 134, 139)
        } else if (m.batteryShortPercent != null) {
            detailColor = Color.rgb(217, 48, 37)
        }
        subPaint.color = detailColor
        subPaint.textSize = 25f * s
        val maxTextWidth = w - (contentLeft * 2f)
        val measuredDetail = subPaint.measureText(m.detailThai)
        if (measuredDetail > maxTextWidth && measuredDetail > 0f) {
            subPaint.textSize = subPaint.textSize * (maxTextWidth / measuredDetail)
        }
        canvas.drawText(m.detailThai, contentLeft, inset + (80f * s), subPaint)

        // Bottom row: 3-layer progress bar (track -> green SOC -> orange/red trip burn -> blue reserve)
        val barRight = cardRight - padX
        val barTop = inset + (96f * s)
        val barHeight = 8f * s
        val barRadius = barHeight / 2f
        val barBottom = barTop + barHeight

        fillPaint.color = if (night) Color.rgb(95, 99, 104) else Color.rgb(232, 234, 237)
        rect.set(contentLeft, barTop, barRight, barBottom)
        canvas.drawRoundRect(rect, barRadius, barRadius, fillPaint)

        fillPaint.color = if (night) Color.rgb(129, 201, 149) else Color.rgb(52, 168, 83)
        rect.set(contentLeft, barTop, barX(contentLeft, barRight, m.socPercent), barBottom)
        canvas.drawRoundRect(rect, barRadius, barRadius, fillPaint)

        val arrival = m.arrivalPercent
        if (arrival != null && arrival < m.socPercent) {
            fillPaint.color = if (m.arrivalInReserve) {
                Color.rgb(217, 48, 37)
            } else {
                Color.rgb(242, 153, 0)
            }
            rect.set(
                barX(contentLeft, barRight, arrival),
                barTop,
                barX(contentLeft, barRight, m.socPercent),
                barBottom
            )
            canvas.drawRoundRect(rect, barRadius, barRadius, fillPaint)
        }

        fillPaint.color = if (night) Color.rgb(138, 180, 248) else Color.rgb(26, 115, 232)
        rect.set(
            contentLeft,
            barTop,
            barX(contentLeft, barRight, min(m.reservePercent, m.socPercent)),
            barBottom
        )
        canvas.drawRoundRect(rect, barRadius, barRadius, fillPaint)
    }

    private fun barX(left: Float, right: Float, pct: Int): Float =
        left + (((right - left) * pct.coerceIn(0, 100)) / 100f)

    companion object {
        const val WIDTH_PX = 400f
        const val HEIGHT_PX = 124f
        const val SHADOW_INSET_PX = 4f
    }
}
