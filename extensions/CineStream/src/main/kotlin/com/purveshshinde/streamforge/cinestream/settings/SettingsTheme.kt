package com.purveshshinde.streamforge.cinestream.settings

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.util.TypedValue

/**
 * All color tokens, drawable factories, and dp conversion helpers.
 * Everything here is internal — only Settings* files in this package use it.
 */
internal object SettingsTheme {

    // ── Color palette ────────────────────────────────────────
    val BG_DARK        = Color.parseColor("#080D1A")
    val BG_CARD        = Color.parseColor("#0F172A")
    val ACCENT_START   = Color.parseColor("#0EA5E9")
    val ACCENT_END     = Color.parseColor("#6366F1")
    val TEXT_PRIMARY   = Color.parseColor("#F8FAFC")
    val TEXT_SECONDARY = Color.parseColor("#94A3B8")
    val SWITCH_ON      = Color.parseColor("#0EA5E9")
    val SWITCH_OFF     = Color.parseColor("#334155")
    val DIVIDER_COLOR  = Color.parseColor("#1E293B")
    val DANGER_COLOR   = Color.parseColor("#F43F5E")

    // ── Drawable factories ───────────────────────────────────

    fun roundRect(color: Int, radius: Float) = GradientDrawable().apply {
        cornerRadius = radius
        setColor(color)
    }

    fun colorDrawable(color: Int) = ColorDrawable(color)

    fun stateDrawable(context: Context) = StateListDrawable().apply {
        addState(
            intArrayOf(android.R.attr.state_pressed),
            GradientDrawable().apply { setColor(Color.parseColor("#1E293B")) }
        )
        addState(
            intArrayOf(android.R.attr.state_focused),
            GradientDrawable().apply {
                setColor(Color.parseColor("#1E293B"))
                setStroke(2, ACCENT_START)
            }
        )
        addState(
            intArrayOf(),
            GradientDrawable().apply { setColor(Color.TRANSPARENT) }
        )
    }

    fun verticalGradient(top: Int, bottom: Int, radius: Float = 99f) =
        GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(top, bottom))
            .apply { cornerRadius = radius }

    fun pill(bgColor: Int, borderColor: Int, radius: Float = 99f) =
        GradientDrawable().apply {
            cornerRadius = radius
            setColor(bgColor)
            setStroke(1, borderColor)
        }

    fun inputBackground(context: Context) = GradientDrawable().apply {
        cornerRadius = 10f.dp(context)
        setColor(Color.parseColor("#020617"))
        setStroke(1, Color.parseColor("#334155"))
    }

    // ── dp helpers ───────────────────────────────────────────

    fun Int.dp(context: Context): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, toFloat(), context.resources.displayMetrics
        ).toInt()

    fun Float.dp(context: Context): Float =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, this, context.resources.displayMetrics
        )
}
