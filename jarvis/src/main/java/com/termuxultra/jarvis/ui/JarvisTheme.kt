package com.termuxultra.jarvis.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Pure #000000 Termux-minimal UI design system for JARVIS.
 * Zero flashy gradients, monospace typography, 1dp hairline borders, single terminal-green accent.
 */
object JarvisTheme {
    val BG = Color.parseColor("#000000")
    val SURFACE = Color.parseColor("#0A0A0A")
    val BORDER = Color.parseColor("#262626")
    val BORDER_ACTIVE = Color.parseColor("#00E676")
    val ACCENT = Color.parseColor("#00E676")
    val ACCENT_DIM = Color.parseColor("#072616")
    val TEXT = Color.parseColor("#E6E6E6")
    val MUTED = Color.parseColor("#7A7A7A")
    val WARN = Color.parseColor("#FFB300")
    val ERR = Color.parseColor("#FF5252")
    val ERR_DIM = Color.parseColor("#2A0A0A")

    fun dp(ctx: Context, value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            ctx.resources.displayMetrics
        ).toInt()

    fun boxDrawable(
        fill: Int = BG,
        stroke: Int = BORDER,
        strokeDp: Int = 1,
        radiusDp: Int = 2,
        ctx: Context
    ): GradientDrawable = GradientDrawable().apply {
        setColor(fill)
        setStroke(dp(ctx, strokeDp), stroke)
        cornerRadius = dp(ctx, radiusDp).toFloat()
    }

    fun monoText(
        ctx: Context,
        text: String = "",
        sizeSp: Float = 12f,
        color: Int = TEXT,
        bold: Boolean = false
    ): TextView = TextView(ctx).apply {
        this.text = text
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        typeface = if (bold) Typeface.create(Typeface.MONOSPACE, Typeface.BOLD) else Typeface.MONOSPACE
    }

    fun sectionHeader(ctx: Context, label: String): TextView =
        monoText(ctx, label.uppercase(), 10.5f, ACCENT, bold = true).apply {
            setPadding(0, dp(ctx, 10), 0, dp(ctx, 4))
            letterSpacing = 0.08f
        }

    fun card(ctx: Context, padDp: Int = 10, accentBorder: Boolean = false): LinearLayout =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = boxDrawable(SURFACE, if (accentBorder) BORDER_ACTIVE else BORDER, 1, 2, ctx)
            val p = dp(ctx, padDp)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(ctx, 8)
            }
        }

    fun button(
        ctx: Context,
        label: String,
        accent: Boolean = false,
        danger: Boolean = false,
        onClick: (() -> Unit)? = null
    ): TextView = monoText(
        ctx,
        label,
        11.5f,
        when {
            danger -> ERR
            accent -> ACCENT
            else -> TEXT
        },
        bold = accent || danger
    ).apply {
        gravity = Gravity.CENTER
        background = boxDrawable(
            fill = when {
                danger -> ERR_DIM
                accent -> ACCENT_DIM
                else -> BG
            },
            stroke = when {
                danger -> ERR
                accent -> ACCENT
                else -> BORDER
            },
            ctx = ctx
        )
        setPadding(dp(ctx, 10), dp(ctx, 8), dp(ctx, 10), dp(ctx, 8))
        isClickable = true
        isFocusable = true
        onClick?.let { fn -> setOnClickListener { fn() } }
    }

    fun input(
        ctx: Context,
        hint: String,
        secret: Boolean = false,
        multiLine: Boolean = false
    ): EditText = EditText(ctx).apply {
        this.hint = hint
        setHintTextColor(MUTED)
        setTextColor(TEXT)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        typeface = Typeface.MONOSPACE
        background = boxDrawable(BG, BORDER, 1, 2, ctx)
        setPadding(dp(ctx, 10), dp(ctx, 8), dp(ctx, 10), dp(ctx, 8))
        if (multiLine) {
            isSingleLine = false
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 3
            maxLines = 6
            gravity = Gravity.TOP or Gravity.START
        } else {
            isSingleLine = true
            inputType = if (secret) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            } else {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            }
        }
    }

    fun hairline(ctx: Context): View = View(ctx).apply {
        setBackgroundColor(BORDER)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 1))
    }

    fun scrollColumn(ctx: Context): Pair<ScrollView, LinearLayout> {
        val scroll = ScrollView(ctx).apply {
            setBackgroundColor(BG)
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val p = dp(ctx, 10)
            setPadding(p, p, p, dp(ctx, 18))
            setBackgroundColor(BG)
        }
        scroll.addView(col)
        return scroll to col
    }

    fun row(ctx: Context, gapDp: Int = 6): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dp(ctx, gapDp)
        }
    }

    fun chip(ctx: Context, text: String, ok: Boolean): TextView =
        monoText(ctx, text, 10f, if (ok) ACCENT else WARN, bold = true).apply {
            background = boxDrawable(if (ok) ACCENT_DIM else BG, if (ok) ACCENT else BORDER, 1, 2, ctx)
            setPadding(dp(ctx, 6), dp(ctx, 3), dp(ctx, 6), dp(ctx, 3))
        }
}
