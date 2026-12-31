package io.astrbot.android

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.*
import kotlin.math.roundToInt

/** Native login overlay. Uses the actual WebView slot after toolbar and system insets. */
internal class QrLoginPanel(context: Context, foreground: Int, backgroundColor: Int) : ScrollView(context) {
    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
    private fun column() = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
    }
    private val body = column()
    private val code = column()
    private val instructions = column()
    val image = ImageView(context).apply {
        contentDescription = "QQ 登录二维码"
        adjustViewBounds = true
        scaleType = ImageView.ScaleType.FIT_CENTER
        setBackgroundColor(Color.WHITE)
        setPadding(dp(12), dp(12), dp(12), dp(12))
    }
    val status = TextView(context).apply {
        textSize = 15f
        setTextColor(foreground)
        gravity = Gravity.CENTER
        setPadding(0, dp(12), 0, dp(14))
    }
    val logs = TextView(context).apply {
        setTextColor(foreground)
        textSize = 12f
        typeface = Typeface.MONOSPACE
        maxLines = 20
        setPadding(0, dp(16), 0, 0)
    }
    val refresh = Button(context).apply { text = "刷新二维码" }
    val direct = Button(context).apply { text = "改用桌面 QQ" }
    val desktop = Button(context).apply { text = "查看桌面" }
    private var previousSize = Pair(0, 0)

    init {
        isFillViewport = true
        setBackgroundColor(backgroundColor)
        code.addView(TextView(context).apply {
            text = "QQ 登录二维码"
            textSize = 20f
            setTextColor(foreground)
            gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
        }, LinearLayout.LayoutParams(-1, -2))
        code.addView(image, LinearLayout.LayoutParams(dp(260), dp(260)).apply { topMargin = dp(12) })
        instructions.addView(status, LinearLayout.LayoutParams(-1, -2))
        listOf(refresh, direct, desktop).forEach {
            it.minHeight = dp(48)
            it.isAllCaps = false
            instructions.addView(it, LinearLayout.LayoutParams(-1, -2))
        }
        instructions.addView(logs, LinearLayout.LayoutParams(-1, -2))
        body.addView(code, LinearLayout.LayoutParams(-2, -2))
        body.addView(instructions, LinearLayout.LayoutParams(-2, -2))
        addView(body, FrameLayout.LayoutParams(-1, -2))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = View.MeasureSpec.getSize(widthMeasureSpec)
        val height = View.MeasureSpec.getSize(heightMeasureSpec)
        if (previousSize != Pair(width, height)) {
            previousSize = Pair(width, height)
            val split = width >= dp(760) && width > height
            val pad = if (width >= dp(600)) dp(24) else dp(12)
            val usable = (width - pad * 2).coerceAtLeast(1)
            val gap = if (split) dp(32) else 0
            val pane = if (split) minOf(dp(410), (usable - gap) / 2) else minOf(usable, dp(480))
            body.orientation = if (split) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            body.setPadding(pad, pad, pad, pad)
            code.layoutParams.width = pane
            instructions.layoutParams.width = pane
            (instructions.layoutParams as LinearLayout.LayoutParams).marginStart = gap
            val preferred = if (width >= dp(600)) dp(332) else dp(260)
            val side = minOf(preferred, pane, (height - 2 * pad - dp(60)).coerceAtLeast(dp(200)))
            image.layoutParams.width = side
            image.layoutParams.height = side
            code.forceLayout()
            image.forceLayout()
            instructions.forceLayout()
            body.forceLayout()
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
