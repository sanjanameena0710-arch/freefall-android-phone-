package org.freefall.android

import android.os.SystemClock
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * The provider-agnostic brain loop: screenshot -> [AiProvider] -> one
 * action JSON -> [CommandExecutor] line, until done/ask/stop/max steps.
 * The provider (Gemini/OpenAI/Claude/Custom) is chosen in Settings; this
 * loop never knows which API is behind [AiProvider].
 */
class BrainLoop(
    private val executor: CommandExecutor,
    private val geometry: FrameGeometry,
    private val frameJpeg: () -> ByteArray?,
    private val foregroundPackage: () -> String? = { null },
    private val log: (String) -> Unit,
    private val onSay: (String) -> Unit = log,
    private val onFinished: () -> Unit = {},
) {
    @Volatile
    private var stopped = false

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "freefall-brain").apply { isDaemon = true }
    }

    fun stop() {
        stopped = true
    }

    fun runAsync(provider: AiProvider, apiKey: String, baseUrl: String, model: String, task: String) {
        stopped = false
        worker.execute { runLoop(provider, apiKey, baseUrl, model, task) }
    }

    private fun runLoop(provider: AiProvider, apiKey: String, baseUrl: String, model: String, task: String) {
        try {
            val history = StringBuilder()
            var step = 0
            var parseFails = 0
            while (!stopped && step < MAX_STEPS) {
                step++
                val jpeg = awaitFrame()
                if (jpeg == null) {
                    log("Screen frame nahi mila - pehle Start screen capture ON karo (Settings me hai, permission do), phir task bhejo")
                    return
                }
                val fg = foregroundPackage()?.lowercase()
                if (fg != null && SENSITIVE_PKGS.any { fg.contains(it) }) {
                    log("Sensitive app khula hai ($fg) - iski screen ${provider.label} ko NAHI bhej raha. Pehle woh app band karo, phir task bhejo")
                    return
                }
                val promptText = prompt(task, step, history.toString())
                val answer = provider.ask(apiKey, baseUrl, model, promptText, jpegBase64Of(jpeg), log)
                    ?: return // fatal provider problem already logged
                val action = answer.optString("action").trim().lowercase()
                val say = answer.optString("say").trim()
                if (say.isNotEmpty()) onSay(say)
                when (action) {
                    "done" -> {
                        log("Task ho gaya ✅")
                        return
                    }
                    "ask" -> {
                        log("${provider.label} pooch raha hai - jawab Task box mein likhkar Send dabao")
                        return
                    }
                    "wait" -> {
                        history.append("\nStep $step: wait")
                        SystemClock.sleep(SETTLE_MS)
                    }
                    "parse_error" -> {
                        parseFails++
                        if (parseFails > 3) {
                            log("${provider.label} samajh nahi raha (galat jawab) - ruk raha hoon. Task dobara simple shabdon mein likho")
                            return
                        }
                        history.append("\nStep $step: pichhla jawab saaf JSON nahi tha, sirf JSON object bhejo")
                        SystemClock.sleep(SETTLE_MS)
                    }
                    else -> {
                        val line = toLine(answer, action)
                        if (line == null) {
                            history.append("\nStep $step: action '$action' valid nahi - tap/long_press/swipe/type/key/wait/done bhejo")
                            continue
                        }
                        val outcome = executor.execute(
                            JSONObject().put("cmd_id", "brain-$step").put("line", line),
                            "drive",
                        )
                        val result = if (outcome.ok) "ok" else "FAIL: ${outcome.error}"
                        history.append("\nStep $step: $line -> $result")
                        log("Step $step: $line -> $result")
                        SystemClock.sleep(SETTLE_MS)
                    }
                }
            }
            if (!stopped) {
                log("Steps khatam ($MAX_STEPS). Agar kaam adha hai to Task box mein likho kya bacha hai, Send dabao")
            } else {
                log("Rok diya gaya")
            }
        } finally {
            onFinished()
        }
    }

    private fun awaitFrame(): ByteArray? {
        repeat(FRAME_TRIES) {
            if (stopped) return null
            frameJpeg()?.let { return it }
            ScreenCaptureService.instance?.sendFrame()
            SystemClock.sleep(FRAME_WAIT_MS)
        }
        return frameJpeg()
    }

    private fun prompt(task: String, step: Int, history: String): String {
        val hist = history.ifEmpty { "(none yet)" }
        return """
You are controlling an Android phone for the user. The attached image is the current phone screen.
User task (may be Hindi or English): "$task"
Step $step of $MAX_STEPS. Actions already done: $hist

Reply with ONLY one JSON object, no markdown, no other text:
{"action":"tap","x":500,"y":500,"say":"short Hinglish note"}
"x","y","x2","y2" are integers 0..1000 relative to the screenshot, origin top-left.
Actions:
- tap: tap once at x,y
- long_press: press-and-hold at x,y
- double_tap: double tap at x,y
- swipe: drag from x,y to x2,y2 (to scroll down the page, swipe up: y large to y small)
- scroll: {"dir":"down"} scrolls the content down one screen
- type: {"text":"..."} type text; the text field must already be tapped/focused first
- key: {"key":"enter"} keys: enter, back, home, backspace, tab, space, up, down, left, right
- wait: wait for loading
- done: task fully complete (say what was done)
- ask: you need information only the user knows (say = the question)
Rules: ONE action per reply. To open an app, use key home first if needed, then tap its icon. Before typing, tap the field. Never tap password fields, payment or send-money buttons; use ask instead. If the target is not visible, swipe or scroll to find it. If something is already done, verify on screen before saying done.
""".trimIndent()
    }

    private fun toLine(answer: JSONObject, action: String): String? {
        val fw = frameWPx()
        val fh = frameHPx()
        fun x(key: String) = rel1000(answer.optDouble(key, Double.NaN), fw)
        fun y(key: String) = rel1000(answer.optDouble(key, Double.NaN), fh)
        return when (action) {
            "tap", "click" -> {
                val px = x("x") ?: return null
                val py = y("y") ?: return null
                "click $px $py"
            }
            "long_press" -> {
                val px = x("x") ?: return null
                val py = y("y") ?: return null
                "click $px $py right"
            }
            "double_tap" -> {
                val px = x("x") ?: return null
                val py = y("y") ?: return null
                "double $px $py"
            }
            "swipe", "drag" -> {
                val x1 = x("x") ?: return null
                val y1 = y("y") ?: return null
                val x2 = x("x2") ?: return null
                val y2 = y("y2") ?: return null
                "drag $x1 $y1 $x2 $y2"
            }
            "scroll" -> {
                val dir = answer.optString("dir").lowercase()
                val cx = fw / 2
                val cy = fh / 2
                val dy = fh / 5
                if (dir.contains("up")) "drag $cx ${cy - dy} $cx ${cy + dy}"
                else "drag $cx ${cy + dy} $cx ${cy - dy}"
            }
            "type" -> {
                val text = answer.optString("text")
                if (text.isEmpty()) null else "type \"${escapeQuotes(text)}\""
            }
            "key" -> keyLine(answer.optString("key"))
            else -> null
        }
    }

    private fun rel1000(v: Double, framePx: Int): Int? {
        if (v.isNaN()) return null
        return (v.coerceIn(0.0, 1000.0) / 1000.0 * framePx).toInt()
    }

    private fun frameWPx(): Int =
        geometry.frameW.takeIf { it > 0 } ?: geometry.screenW.takeIf { it > 0 } ?: 1080

    private fun frameHPx(): Int =
        geometry.frameH.takeIf { it > 0 } ?: geometry.screenH.takeIf { it > 0 } ?: 2400

    private fun escapeQuotes(text: String): String =
        text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")

    private fun keyLine(raw: String): String? {
        val k = raw.trim().lowercase()
        return when (k) {
            "back", "escape", "esc" -> "press escape"
            "enter", "return" -> "press enter"
            "home" -> "press home"
            "backspace", "delete", "del" -> "press backspace"
            "tab" -> "press tab"
            "space" -> "press space"
            else -> if (k in KEY_NAMES ||
                (k.length == 1 && (k[0] in 'a'..'z' || k[0] in '0'..'9'))
            ) {
                "press $k"
            } else {
                null
            }
        }
    }

    companion object {
        private const val MAX_STEPS = 30
        private const val SETTLE_MS = 900L
        private const val FRAME_TRIES = 10
        private const val FRAME_WAIT_MS = 250L

        private val SENSITIVE_PKGS = listOf(
            "bank", "wallet", "paytm", "phonepe", "bhim", "keeper", "bitwarden",
            "onepassword", "lastpass", "authenticator", "sbi", "hdfc", "icici", "kotak", "axisbank",
        )

        private val KEY_NAMES = setOf(
            "forwarddelete", "left", "right", "up", "down", "end", "pageup", "pagedown",
        )
    }
}
