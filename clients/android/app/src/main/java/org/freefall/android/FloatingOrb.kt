package org.freefall.android

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

/**
 * Jarvis-style floating side orb (Tony Stark vibe, within Android
 * limits): a small draggable orb stays at the screen edge while the AI
 * works in other apps. Tap opens a mini panel with the live step,
 * Pause/Stop, and a way to send the AI a voice/message note mid-task.
 *
 * The window is added through the application WindowManager so it
 * stays visible while another app is in the foreground. Needs the
 * "draw over other apps" permission (checked by the caller).
 */
class FloatingOrb(
    private val activity: Activity,
    private val stepText: () -> String,
    private val pausedNow: () -> Boolean,
    private val onTogglePause: () -> Unit,
    private val onStop: () -> Unit,
    private val onNote: (String) -> Unit,
    private val onMic: () -> Unit,
) {
    private val wm: WindowManager =
        activity.applicationContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val density = activity.resources.displayMetrics.density
    private val screenW = activity.resources.displayMetrics.widthPixels
    private val screenH = activity.resources.displayMetrics.heightPixels

    private var orbView: View? = null
    private var orbParams: WindowManager.LayoutParams? = null
    private var panelView: View? = null
    private var statusTv: TextView? = null
    private var pauseBtn: Button? = null

    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            updateLabels()
            handler.postDelayed(this, 700)
        }
    }

    private fun dp(v: Int): Int = (v * density).toInt()

    private fun roundBg(color: String, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(Color.parseColor(color))
        }

    fun start() {
        if (orbView != null) return
        val ctx = activity.applicationContext
        val orb = TextView(ctx).apply {
            text = "✦"
            textSize = 22f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#2563EB"))
                setStroke(dp(2), Color.parseColor("#93C5FD"))
            }
            elevation = dp(6).toFloat()
        }
        val size = dp(52)
        val params = WindowManager.LayoutParams(
            size,
            size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = screenW - size - dp(10)
            y = dp(170)
        }
        orbParams = params
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        orb.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX
                    downY = ev.rawY
                    startX = params.x
                    startY = params.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (ev.rawX - downX).toInt()
                    val dy = (ev.rawY - downY).toInt()
                    if (abs(dx) > dp(8) || abs(dy) > dp(8)) moved = true
                    params.x = (startX + dx).coerceIn(0, maxOf(0, screenW - size))
                    params.y = (startY + dy).coerceIn(0, maxOf(0, screenH - size))
                    runCatching { wm.updateViewLayout(orb, params) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) togglePanel()
                    true
                }
                else -> false
            }
        }
        orbView = orb
        runCatching { wm.addView(orb, params) }
        handler.post(ticker)
    }

    fun stop() {
        handler.removeCallbacks(ticker)
        panelView?.let { runCatching { wm.removeView(it) } }
        panelView = null
        orbView?.let { runCatching { wm.removeView(it) } }
        orbView = null
    }

    private fun updateLabels() {
        runCatching {
            statusTv?.text = stepText()
            pauseBtn?.text = if (pausedNow()) "Resume" else "Pause"
        }
    }

    private fun togglePanel() {
        val existing = panelView
        if (existing != null) {
            runCatching { wm.removeView(existing) }
            panelView = null
            return
        }
        val ctx = activity.applicationContext
        val panel = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = roundBg("#F111827", 16)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            elevation = dp(8).toFloat()
        }
        val title = TextView(ctx).apply {
            text = "Jarvis • Freefall"
            textSize = 15f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
        }
        panel.addView(title)
        val status = TextView(ctx).apply {
            textSize = 12.5f
            setTextColor(Color.parseColor("#93C5FD"))
            setPadding(0, dp(6), 0, dp(8))
            maxLines = 3
        }
        statusTv = status
        panel.addView(status)

        fun orbButton(label: String, color: String): Button = Button(ctx).apply {
            text = label
            textAllCaps = false
            textSize = 13f
            setTextColor(Color.parseColor(color))
            background = roundBg("#1F2937", 12)
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }

        val row1 = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val pause = orbButton("Pause", "#FDE68A")
        pauseBtn = pause
        pause.setOnClickListener {
            onTogglePause()
            updateLabels()
        }
        val stopBtn = orbButton("Stop", "#FCA5A5")
        stopBtn.setOnClickListener { onStop() }
        row1.addView(
            pause,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginEnd = dp(8) },
        )
        row1.addView(
            stopBtn,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        panel.addView(row1)

        val row2 = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        val input = EditText(ctx).apply {
            hint = "AI ko kuch kaho…"
            textSize = 13f
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#94A3B8"))
            background = roundBg("#1F2937", 12)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEND
        }
        val send = orbButton("Send", "#FFFFFF")
        send.setOnClickListener {
            val t = input.text.toString().trim()
            if (t.isNotEmpty()) {
                onNote(t)
                input.text.clear()
            }
        }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                send.performClick()
                true
            } else {
                false
            }
        }
        row2.addView(
            input,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginEnd = dp(8) },
        )
        row2.addView(
            send,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        panel.addView(row2)

        val mic = orbButton("🎤 Bolo (AI ko beech me batao)", "#FFFFFF")
        mic.setOnClickListener { onMic() }
        val micLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(8) }
        panel.addView(mic, micLp)

        val p = orbParams
        val panelParams = WindowManager.LayoutParams(
            dp(270),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            0,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = ((p?.x ?: 0) - dp(270) + dp(52)).coerceIn(dp(4), maxOf(dp(4), screenW - dp(274)))
            y = ((p?.y ?: 0) + dp(58)).coerceAtLeast(dp(8))
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
        panelView = panel
        runCatching { wm.addView(panel, panelParams) }
        updateLabels()
    }
}
