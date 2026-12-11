package com.purveshshinde.streamforge.vegamovies

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.lagradost.cloudstream3.CloudStreamApp

internal object VegaMoviesSettings {

    private const val CF_COOKIE_KEY = "vegamovies_cf_cookie"

    fun getSavedCookie(): String? =
        CloudStreamApp.getKey<String>(CF_COOKIE_KEY)?.takeIf { it.isNotBlank() }

    private fun saveCookie(cookie: String) {
        CloudStreamApp.setKey(CF_COOKIE_KEY, cookie.trim())
    }

    private fun clearCookie() {
        CloudStreamApp.setKey(CF_COOKIE_KEY, null as String?)
    }

    private fun Int.dp(context: Context): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, toFloat(), context.resources.displayMetrics
        ).toInt()

    private fun Float.dp(context: Context): Float =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, this, context.resources.displayMetrics
        )

    private fun roundRect(color: Int, radius: Float, strokeColor: Int? = null) =
        GradientDrawable().apply {
            cornerRadius = radius
            setColor(color)
            if (strokeColor != null) setStroke(1, strokeColor)
        }

    fun show(context: Context) {
        val bgDark = Color.parseColor("#000000")
        val bgCard = Color.parseColor("#0A0A0A")
        val border = Color.parseColor("#262626")
        val textPrimary = Color.parseColor("#FFFFFF")
        val textSecondary = Color.parseColor("#A3A3A3")

        val sheet = BottomSheetDialog(context)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20.dp(context), 14.dp(context), 20.dp(context), 28.dp(context))
            setBackgroundColor(bgDark)
        }

        // Drag handle
        root.addView(View(context).apply {
            layoutParams = LinearLayout.LayoutParams(40.dp(context), 4.dp(context)).also {
                it.gravity = Gravity.CENTER_HORIZONTAL
                it.bottomMargin = 16.dp(context)
            }
            background = roundRect(Color.parseColor("#404040"), 99f)
        })

        root.addView(TextView(context).apply {
            text = "VegaMovies Settings"
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setTextColor(textPrimary)
        })
        root.addView(TextView(context).apply {
            text = "Verify Cloudflare if search or pages are blocked"
            textSize = 12f
            setTextColor(textSecondary)
            setPadding(0, 4.dp(context), 0, 16.dp(context))
        })

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16.dp(context), 16.dp(context), 16.dp(context), 16.dp(context))
            background = roundRect(bgCard, 12f.dp(context), border)
        }

        val statusText = TextView(context).apply {
            textSize = 12f
            setPadding(0, 4.dp(context), 0, 12.dp(context))
        }
        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
        }

        fun refresh() {
            val has = getSavedCookie() != null
            statusText.text = if (has) "Cookie Saved" else "Not Verified"
            statusText.setTextColor(if (has) textPrimary else textSecondary)
            btnRow.removeAllViews()

            btnRow.addView(TextView(context).apply {
                text = "Verify Cloudflare"
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.BLACK)
                setPadding(16.dp(context), 9.dp(context), 16.dp(context), 9.dp(context))
                background = roundRect(Color.WHITE, 99f)
                isClickable = true; isFocusable = true
                setOnClickListener {
                    openCfWebView(context, "https://vegamoviee.co/") { refresh() }
                }
            })

            if (has) {
                btnRow.addView(View(context).apply {
                    layoutParams = LinearLayout.LayoutParams(10.dp(context), 1)
                })
                btnRow.addView(TextView(context).apply {
                    text = "Clear"
                    textSize = 12f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(textSecondary)
                    setPadding(16.dp(context), 9.dp(context), 16.dp(context), 9.dp(context))
                    background = roundRect(Color.parseColor("#141414"), 99f, border)
                    isClickable = true; isFocusable = true
                    setOnClickListener {
                        clearCookie()
                        refresh()
                        Toast.makeText(context, "Cookie cleared", Toast.LENGTH_SHORT).show()
                    }
                })
            }
        }

        card.addView(TextView(context).apply {
            text = "Cloudflare Bypass (vegamoviee.co)"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(textPrimary)
        })
        card.addView(statusText)
        card.addView(btnRow)
        refresh()

        root.addView(card)

        sheet.setContentView(root)
        sheet.behavior.apply {
            state = BottomSheetBehavior.STATE_EXPANDED
            skipCollapsed = true
            isDraggable = true
        }
        sheet.findViewById<FrameLayout>(com.google.android.material.R.id.design_bottom_sheet)?.let { bs ->
            val r = 20f.dp(context)
            bs.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(bgDark)
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
        }
        sheet.show()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun openCfWebView(context: Context, url: String, onDone: () -> Unit) {
        val sheet = BottomSheetDialog(context)
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (context.resources.displayMetrics.heightPixels * 0.78).toInt()
            )
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(16.dp(context), 12.dp(context), 16.dp(context), 12.dp(context))
            setBackgroundColor(Color.parseColor("#0A0A0A"))
        }
        header.addView(TextView(context).apply {
            text = "Tap 'Verify you are human' if prompted"
            textSize = 13f
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(TextView(context).apply {
            text = "Save & Close"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.BLACK)
            setPadding(14.dp(context), 7.dp(context), 14.dp(context), 7.dp(context))
            background = roundRect(Color.WHITE, 99f)
            isClickable = true; isFocusable = true
            setOnClickListener {
                val ck = CookieManager.getInstance().getCookie(url).orEmpty()
                if (ck.isNotBlank()) saveCookie(ck)
                sheet.dismiss()
                onDone()
            }
        })
        container.addView(header)

        val webView = WebView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = false
                override fun onPageFinished(view: WebView?, loadedUrl: String?) {
                    val ck = CookieManager.getInstance().getCookie(url).orEmpty()
                    if (ck.contains("cf_clearance")) {
                        saveCookie(ck)
                        Toast.makeText(context, "Cloudflare verified!", Toast.LENGTH_SHORT).show()
                        sheet.dismiss()
                        onDone()
                    }
                }
            }
            loadUrl(url)
        }
        container.addView(webView)

        sheet.setContentView(container)
        sheet.behavior.apply {
            state = BottomSheetBehavior.STATE_EXPANDED
            skipCollapsed = true
        }
        sheet.show()
    }
}
