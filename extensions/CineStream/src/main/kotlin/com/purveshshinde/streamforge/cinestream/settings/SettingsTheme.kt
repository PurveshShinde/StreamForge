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

    // ── Minimalistic Zinc-Obsidian Palette ───────────────────
    val BG_DARK        = Color.parseColor("#09090B")
    val BG_CARD        = Color.parseColor("#111114")
    val BORDER_SUBTLE  = Color.parseColor("#27272A")
    val ACCENT_START   = Color.parseColor("#10B981")
    val ACCENT_END     = Color.parseColor("#10B981")
    val TEXT_PRIMARY   = Color.parseColor("#FAFAFA")
    val TEXT_SECONDARY = Color.parseColor("#A1A1AA")
    val SWITCH_ON      = Color.parseColor("#10B981")
    val SWITCH_OFF     = Color.parseColor("#27272A")
    val DIVIDER_COLOR  = Color.parseColor("#1F1F23")
    val DANGER_COLOR   = Color.parseColor("#EF4444")

    // ── Drawable factories ───────────────────────────────────

    fun roundRect(color: Int, radius: Float, strokeColor: Int? = null) = GradientDrawable().apply {
        cornerRadius = radius
        setColor(color)
        if (strokeColor != null) setStroke(1, strokeColor)
    }

    fun colorDrawable(color: Int) = ColorDrawable(color)

    fun stateDrawable(context: Context) = StateListDrawable().apply {
        addState(
            intArrayOf(android.R.attr.state_pressed),
            GradientDrawable().apply { setColor(Color.parseColor("#18181B")) }
        )
        addState(
            intArrayOf(android.R.attr.state_focused),
            GradientDrawable().apply {
                setColor(Color.parseColor("#18181B"))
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
