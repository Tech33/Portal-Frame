package com.portalhacks.frame

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter

/**
 * Shared full-screen QR code screen layout used by both:
 * - [PhotosActivity] ("Add album with Phone")
 * - [SlideshowController] ("Web Remote" from the Paused on this photo screen)
 */
object FullscreenQrScreen {
    private const val TAG = "FullscreenQrScreen"
    private const val MATCH = FrameLayout.LayoutParams.MATCH_PARENT
    private const val WRAP = FrameLayout.LayoutParams.WRAP_CONTENT

    data class Handle(
        val rootView: ScrollView,
        val qrImage: ImageView,
        val titleView: TextView,
        val headingView: TextView,
        val subtitleView: TextView,
        val belowBox: LinearLayout,
        val exitButton: Button,
        val contentColumnWidthPx: Int,
    )

    fun build(
        context: Context,
        titleText: String,
        headingText: String,
        subtitleText: String,
        qrContent: String? = null,
        onExit: () -> Unit,
    ): Handle {
        val fontScale = Ui.fontScale(context)
        val f = FrameLayout(context).apply {
            setBackgroundColor(Color.BLACK)
            isClickable = true
            isFocusable = true
        }

        val boxSize = Ui.dp(context, 280f)
        val boxTop = Ui.dp(context, 56f)

        // QR Code display container with Apple squircle border
        val qrImage = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = Ui.roundRect(0xFFFFFFFF.toInt(), Ui.dp(context, 24f))
            val pad = Ui.dp(context, 16f)
            setPadding(pad, pad, pad, pad)
        }
        if (!qrContent.isNullOrEmpty()) {
            generateQrBitmap(qrContent, 280)?.let { qrImage.setImageBitmap(it) }
        }

        val bp = FrameLayout.LayoutParams(boxSize, boxSize).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            topMargin = boxTop
        }
        f.addView(qrImage, bp)

        val colW = Math.min(
            Ui.dp(context, 640f),
            context.resources.displayMetrics.widthPixels - Ui.dp(context, 48f),
        )

        val titleView = TextView(context).apply {
            text = titleText
            setTextColor(Color.WHITE)
            typeface = Ui.bold(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f * fontScale)
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val titleLp = FrameLayout.LayoutParams(colW, WRAP).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            topMargin = Ui.dp(context, 16f)
        }
        f.addView(titleView, titleLp)

        val exitButton = Button(context).apply {
            text = "✕ Exit"
            isAllCaps = false
            typeface = Ui.medium(context)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            stateListAnimator = null
            val pad = Ui.dp(context, 18f)
            setPadding(pad, 0, pad, 0)
            val btnH = Ui.dp(context, 42f)
            minHeight = btnH
            minimumHeight = btnH
            background = Ui.roundRect(0xFF2C2C2E.toInt(), Ui.dp(context, 14f))
            setOnClickListener { onExit() }
        }
        val exitLp = FrameLayout.LayoutParams(WRAP, WRAP).apply {
            gravity = Gravity.TOP or Gravity.START
            topMargin = Ui.dp(context, 14f)
            leftMargin = Ui.dp(context, 20f)
            marginStart = Ui.dp(context, 20f)
        }
        f.addView(exitButton, exitLp)

        val belowBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        val headingView = sectionHeading(context, headingText)
        belowBox.addView(headingView, LinearLayout.LayoutParams(MATCH, WRAP))

        val subtitleView = TextView(context).apply {
            text = subtitleText
            setTextColor(0xFFE5E5EA.toInt())
            typeface = Ui.medium(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f * fontScale)
            gravity = Gravity.CENTER_HORIZONTAL
            setLineSpacing(Ui.dp(context, 4f).toFloat(), 1f)
        }
        val subLp = LinearLayout.LayoutParams(MATCH, WRAP).apply {
            topMargin = Ui.dp(context, 8f)
        }
        belowBox.addView(subtitleView, subLp)

        val belowLp = FrameLayout.LayoutParams(colW, WRAP).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            topMargin = boxTop + boxSize + Ui.dp(context, 20f)
        }
        f.addView(belowBox, belowLp)

        val scroll = ScrollView(context).apply {
            isFillViewport = true
            setBackgroundColor(Color.BLACK)
            addView(f, FrameLayout.LayoutParams(MATCH, MATCH))
        }

        return Handle(
            rootView = scroll,
            qrImage = qrImage,
            titleView = titleView,
            headingView = headingView,
            subtitleView = subtitleView,
            belowBox = belowBox,
            exitButton = exitButton,
            contentColumnWidthPx = colW,
        )
    }

    fun sectionHeading(context: Context, text: String): TextView = TextView(context).apply {
        this.text = text
        setTextColor(0xFFF0F0F0.toInt())
        typeface = Ui.bold(context)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
        gravity = Gravity.CENTER_HORIZONTAL
        setShadowLayer(8f, 0f, 1f, Color.BLACK)
    }

    fun generateQrBitmap(text: String, sizePx: Int): Bitmap? {
        return try {
            val bitMatrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, sizePx, sizePx)
            val w = bitMatrix.width
            val h = bitMatrix.height
            val pixels = IntArray(w * h)
            for (y in 0 until h) {
                val offset = y * w
                for (x in 0 until w) {
                    pixels[offset + x] = if (bitMatrix.get(x, y)) Color.BLACK else Color.WHITE
                }
            }
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bmp.setPixels(pixels, 0, w, 0, 0, w, h)
            bmp
        } catch (e: Exception) {
            Log.e(TAG, "Failed to generate QR bitmap", e)
            null
        }
    }
}
