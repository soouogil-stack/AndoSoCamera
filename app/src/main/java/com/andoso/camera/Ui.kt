package com.andoso.camera

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView

/** Peças de interface feitas em código (sem XML), no estilo do Ando Só. */
object Ui {
    const val ACCENT = 0xFFE0A33A.toInt()
    const val PANEL = 0xB3000000.toInt()
    const val CHIP = 0x33FFFFFF
    const val CHIP_ON = 0xFFE0A33A.toInt()

    fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()

    fun rounded(color: Int, radius: Float, stroke: Int = 0, strokeColor: Int = 0) = GradientDrawable().apply {
        setColor(color); cornerRadius = radius
        if (stroke > 0) setStroke(stroke, strokeColor)
    }

    fun text(ctx: Context, s: String, size: Float = 13f, color: Int = Color.WHITE, bold: Boolean = false) =
        TextView(ctx).apply {
            text = s; textSize = size; setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
            setShadowLayer(3f, 0f, 0f, Color.BLACK)
        }

    /** Botão "pílula" que pode ficar aceso (selecionado). */
    fun chip(ctx: Context, label: String, on: Boolean = false, onClick: (TextView) -> Unit): TextView =
        TextView(ctx).apply {
            text = label; textSize = 13f; gravity = Gravity.CENTER
            val p = dp(ctx, 10); val v = dp(ctx, 6)
            setPadding(p, v, p, v)
            setChip(this, on)
            setOnClickListener { onClick(this) }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(dp(ctx, 3), dp(ctx, 3), dp(ctx, 3), dp(ctx, 3)) }
        }

    fun setChip(t: TextView, on: Boolean) {
        t.background = rounded(if (on) CHIP_ON else CHIP, dp(t.context, 16).toFloat())
        t.setTextColor(if (on) Color.BLACK else Color.WHITE)
        t.tag = on
    }

    fun row(ctx: Context, vararg views: View): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        views.forEach { addView(it) }
    }

    /**
     * Linha com rótulo + barra + valor. [labels] dá o texto de cada posição.
     * Devolve a linha; [onChange] recebe a posição escolhida.
     */
    fun slider(
        ctx: Context, title: String, count: Int, start: Int,
        labels: (Int) -> String, onChange: (Int) -> Unit
    ): LinearLayout {
        val value = text(ctx, labels(start), 13f, ACCENT, true).apply {
            minWidth = dp(ctx, 64); gravity = Gravity.END
        }
        val name = text(ctx, title, 13f).apply { minWidth = dp(ctx, 78) }
        val bar = SeekBar(ctx).apply {
            max = (count - 1).coerceAtLeast(0)
            progress = start.coerceIn(0, max)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                    value.text = labels(p)
                    if (fromUser) onChange(p)
                }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        }
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(name); addView(bar); addView(value)
            setPadding(dp(ctx, 8), 0, dp(ctx, 8), 0)
        }
    }

    /** Grupo de chips em que só um fica aceso. */
    fun choice(ctx: Context, options: List<String>, selected: Int, onPick: (Int) -> Unit): LinearLayout {
        val r = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val chips = mutableListOf<TextView>()
        options.forEachIndexed { i, o ->
            val c = chip(ctx, o, i == selected) {
                chips.forEach { ch -> setChip(ch, false) }
                setChip(it, true)
                onPick(i)
            }
            chips += c; r.addView(c)
        }
        return r
    }

    /** Chip liga/desliga. */
    fun toggle(ctx: Context, label: String, on: Boolean, onToggle: (Boolean) -> Unit): TextView =
        chip(ctx, label, on) {
            val now = !(it.tag as Boolean)
            setChip(it, now)
            onToggle(now)
        }
}
