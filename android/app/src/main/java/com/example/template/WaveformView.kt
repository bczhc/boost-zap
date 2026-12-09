package com.example.template

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View

class WaveformView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private var steps: List<WaveStep> = emptyList()
    private var masterPower: Int = 1
    private var maxPulseUs: Int = 200
    private var energyLinear: Boolean = true
    private var playheadFraction: Float = -1f

    private val density = resources.displayMetrics.density

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0B0F14")
        style = Paint.Style.FILL
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#253041")
        strokeWidth = 1.2f * density
        style = Paint.Style.STROKE
    }

    private val gridPaint = Paint().apply {
        color = Color.parseColor("#1E293B")
        strokeWidth = 1f * density
        style = Paint.Style.STROKE
    }

    private val segDividerPaint = Paint().apply {
        color = Color.parseColor("#334155")
        strokeWidth = 1f * density
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(4f * density, 4f * density), 0f)
    }

    private val rawAmpFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#1838BDF8")
        style = Paint.Style.FILL
    }

    private val effAmpFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val effAmpStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#22D3EE")
        strokeWidth = 2.4f * density
        style = Paint.Style.STROKE
    }

    private val freqStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F59E0B")
        strokeWidth = 1.8f * density
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(6f * density, 4f * density), 0f)
    }

    private val playheadPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FB7185")
        strokeWidth = 2.4f * density
        style = Paint.Style.STROKE
    }

    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#94A3B8")
        textSize = 11f * density
    }

    fun setWaveform(newSteps: List<WaveStep>, power: Int) {
        steps = newSteps.map { it.copyStep() }
        masterPower = power.coerceIn(0, 100)
        invalidate()
    }

    fun setMasterPower(
        power: Int,
        isEnergyLinear: Boolean = energyLinear,
        maxUs: Int = maxPulseUs,
    ) {
        masterPower = power.coerceIn(0, 100)
        energyLinear = isEnergyLinear
        maxPulseUs = maxUs.coerceIn(20, 2000)
        invalidate()
    }

    fun setPlayhead(fraction: Float) {
        playheadFraction = fraction
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val radius = 14f * density
        val padL = 12f * density
        val padR = 12f * density
        val padT = 26f * density
        val padB = 24f * density
        val plotW = (w - padL - padR).coerceAtLeast(1f)
        val plotH = (h - padT - padB).coerceAtLeast(1f)
        val bottomY = padT + plotH

        canvas.drawRoundRect(0f, 0f, w, h, radius, radius, bgPaint)
        canvas.drawRoundRect(
            density * 0.6f,
            density * 0.6f,
            w - density * 0.6f,
            h - density * 0.6f,
            radius,
            radius,
            borderPaint,
        )

        for (pct in listOf(0f, 0.5f, 1f)) {
            val y = bottomY - plotH * pct
            canvas.drawLine(padL, y, padL + plotW, y, gridPaint)
        }

        canvas.drawText("■ 青色: 充能强度(脉宽)   --- 橙色: 脉冲频率(Hz)", padL, 17f * density, labelPaint)

        if (steps.isEmpty()) {
            canvas.drawText("暂无波形段，请在「波形编排」中添加", padL + 10f * density, padT + plotH * 0.5f, labelPaint)
            return
        }

        effAmpFillPaint.shader = LinearGradient(
            0f,
            padT,
            0f,
            bottomY,
            Color.parseColor("#6622D3EE"),
            Color.parseColor("#0822D3EE"),
            Shader.TileMode.CLAMP,
        )

        val totalMs = steps.sumOf { it.durationMs }.coerceAtLeast(1).toFloat()
        val maxFreq = steps.maxOf { maxOf(it.freqStartHz, it.freqEndHz) }.coerceAtLeast(100).toFloat()

        val rawFillPath = Path()
        val effFillPath = Path()
        val effLinePath = Path()
        val freqLinePath = Path()

        var curMs = 0f
        var started = false

        for ((idx, s) in steps.withIndex()) {
            val x0 = padL + (curMs / totalMs) * plotW
            val x1 = padL + ((curMs + s.durationMs) / totalMs) * plotW

            if (idx > 0) {
                canvas.drawLine(x0, padT, x0, bottomY, segDividerPaint)
            }

            val rawY0 = bottomY - (s.ampStart / 100f) * plotH
            val rawY1 = bottomY - (s.ampEnd / 100f) * plotH

            val effA0 = (s.ampStart * masterPower) / 10000f
            val effA1 = (s.ampEnd * masterPower) / 10000f
            val effY0 = bottomY - effA0 * plotH
            val effY1 = bottomY - effA1 * plotH

            val freqY0 = bottomY - (s.freqStartHz / maxFreq) * plotH
            val freqY1 = bottomY - (s.freqEndHz / maxFreq) * plotH

            if (!started) {
                rawFillPath.moveTo(x0, bottomY)
                rawFillPath.lineTo(x0, rawY0)
                effFillPath.moveTo(x0, bottomY)
                effFillPath.lineTo(x0, effY0)
                effLinePath.moveTo(x0, effY0)
                freqLinePath.moveTo(x0, freqY0)
                started = true
            } else {
                rawFillPath.lineTo(x0, rawY0)
                effFillPath.lineTo(x0, effY0)
                effLinePath.lineTo(x0, effY0)
                freqLinePath.lineTo(x0, freqY0)
            }

            rawFillPath.lineTo(x1, rawY1)
            effFillPath.lineTo(x1, effY1)
            effLinePath.lineTo(x1, effY1)
            if (s.freqStartHz != s.freqEndHz) {
                // Draw smooth logarithmic frequency sweep curve
                val subSteps = 12
                val f0 = s.freqStartHz.toDouble()
                val ratio = s.freqEndHz.toDouble() / f0
                for (k in 1..subSteps) {
                    val frac = k.toDouble() / subSteps
                    val xk = x0 + (x1 - x0) * frac.toFloat()
                    val fk = (f0 * Math.pow(ratio, frac)).toFloat()
                    val yk = bottomY - (fk / maxFreq) * plotH
                    freqLinePath.lineTo(xk, yk)
                }
            } else {
                freqLinePath.lineTo(x1, freqY1)
            }

            curMs += s.durationMs
        }

        val endX = padL + plotW
        rawFillPath.lineTo(endX, bottomY)
        rawFillPath.close()
        effFillPath.lineTo(endX, bottomY)
        effFillPath.close()

        canvas.drawPath(rawFillPath, rawAmpFillPaint)
        canvas.drawPath(effFillPath, effAmpFillPaint)
        canvas.drawPath(freqLinePath, freqStrokePaint)
        canvas.drawPath(effLinePath, effAmpStrokePaint)

        val totalSec = totalMs / 1000f
        val curUs = FeelHelper.strengthToGateUs(masterPower.toDouble(), maxPulseUs, energyLinear)
        canvas.drawText(
            String.format("周期 %.2fs  ·  最高 %.0fHz  ·  %d%% (%d/%dμs)", totalSec, maxFreq, masterPower, curUs, maxPulseUs),
            padL,
            h - 7f * density,
            labelPaint,
        )

        if (playheadFraction in 0f..1f) {
            val px = padL + playheadFraction * plotW
            canvas.drawLine(px, padT, px, bottomY, playheadPaint)
        }
    }
}
