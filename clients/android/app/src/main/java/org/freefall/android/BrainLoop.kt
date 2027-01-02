package org.freefall.android

import android.os.SystemClock
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * The provider-agnostic brain loop (Freefall feedback loop):
 * fresh screenshot (+ accessibility element list) -> [AiProvider] ->
 * one action -> executor -> settle -> *verify the screen changed* ->
 * next action, until done / ask / stop / max steps.
 *
 * Safety: sensitive-app screenshots never leave the phone, duplicate
 * consecutive actions are suppressed, a "done" claim right after zero
 * executed actions is double-checked, network/429 failures retry with
 * backoff, and an optional per-action user confirmation can gate every
 * line (Settings toggle) through [confirmAction].
 */
class BrainLoop(
    private val executor: CommandExecutor,
    private val geometry: FrameGeometry,
    private val frameJpeg: () -> ByteArray?,
    private val foregroundPackage: () -> String? = { null },
    private val a11yContext: () -> String = { "" },
    private val refreshGeometry: () -> Unit = {},
    private val log: (String) -> Unit,
    private val onSay: (String) -> Unit = log,
    private val onFinished: (String) -> Unit = {},
    private val onStep: (Int, String) -> Unit = { _, _ -> },
    private val confirmAction: ((String) -> Boolean)? = null,
    private val memoryContext: () -> String = { "" },
    private val appsContext: () -> String = { "" },
) {
    @Volatile
    private var stopped = false

    @Volatile
    private var paused = false

    /** Settings-driven; read fresh at the start of every run/step. */
    @Volatile
    var maxSteps: Int = 30

    @Volatile
    var settleMs: Long = 700L

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "freefall-brain").apply { isDaemon = true }
    }

    /** Mid-task user notes (Jarvis panel / chat while busy), drained
     *  into the history at the start of every step. */
    private val inbox = java.util.concurrent.ConcurrentLinkedQueue<String>()

    fun postUserNote(text: String) {
        if (text.isNotBlank()) inbox.add(text.trim())
    }

    fun pause() {
        paused = true
    }

    fun resume() {
        paused = false
    }

    fun isPaused(): Boolean = paused

    /** Stop now: cancels any in-flight provider HTTP call too. */
    fun stop() {
        stopped = true
        paused = false
        AiHttp.cancelActive()
    }

    fun runAsync(
        provider: AiProvider, apiKey: String, baseUrl: String, model: String,
        task: String, mode: String = "drive",
    ) {
        stopped = false
        paused = false
        worker.execute { runLoop(provider, apiKey, baseUrl, model, task, mode) }
    }

    private fun runLoop(
        provider: AiProvider, apiKey: String, baseUrl: String, model: String,
        task: String, execMode: String,
    ) {
        var outcome = "failed"
        try {
            val history = StringBuilder()
            var step = 0
            var parseFails = 0
            var executed = 0
            var doneGuard = 0
            var lastLine: String? = null
            var dupStreak = 0
            var homePressStreak = 0
            var a11yOffStreak = 0
            var prevLine: String? = null
            var prevHash = 0

            while (!stopped && step < maxSteps) {
                while (paused && !stopped) SystemClock.sleep(150)
                if (stopped) break
                step++

                refreshGeometry()
                var jpeg = awaitFreshFrame()

                // --- black/stale screen guard: phone so gaya (screen
                //     kaali) ya capture atak gaya to AI ko andha tap mat
                //     karne do. Thoda wait karke dobara dekho; phir bhi
                //     kaala rahe to saaf bol kar ruk jao. ---
                var screenRetries = 0
                while (jpeg != null && isScreenProblem(jpeg)) {
                    screenRetries++
                    if (screenRetries == 1) {
                        onSay("Screen kaali/frozen lag rahi hai \u2014 phone jagao (power button), thoda rukna\u2026")
                        log("\u26a0\ufe0f Screen kaali/frozen frame mili - wait karke dubara dekh raha hoon (phone so gaya hoga ya capture atak gaya)")
                    }
                    if (screenRetries > 5 || stopped) break
                    var waitedMs = 0L
                    while (waitedMs < 2000L && !stopped) {
                        while (paused && !stopped) SystemClock.sleep(150)
                        SystemClock.sleep(250)
                        waitedMs += 250
                    }
                    refreshGeometry()
                    jpeg = awaitFreshFrame()
                }
                if (jpeg == null) {
                    outcome = "capture_off"
                    log("Screen frame nahi mila - capture band ho gaya lagta hai. Home/Settings se Start screen capture dabao, permission OK karo, phir task dobara bhejo")
                    return
                }
                if (isScreenProblem(jpeg)) {
                    outcome = "screen_black"
                    log("Screen kaali hi rahi - phone so gaya hoga ya capture atak gaya. Phone jagao (power button), capture ON rakho, phir task dobara bhejo")
                    return
                }
                val fg = foregroundPackage()?.lowercase()
                if (fg != null && SENSITIVE_PKGS.any { fg.contains(it) }) {
                    log("Sensitive app khula hai ($fg) - iski screen ${provider.label} ko NAHI bhej raha. Pehle woh app band karo, phir task bhejo")
                    return
                }
                val jpegHash = jpeg.contentHashCode()

                // --- action verification: did the screen change after the
                //     previous action? Tell the model in its history ---
                if (prevLine != null) {
                    val changed = jpegHash != prevHash
                    history.append(
                        "\nVerify after [$prevLine]: screen " +
                            if (changed) "CHANGED (action ka asar dikha)" else "bilkul NAHI badli - action fail ho sakta hai, galat jagah tap hua hoga, sahi jagah dobara dekho",
                    )
                    log("🔍 Verify [$prevLine]: screen ${if (changed) "badli ✅" else "nahi badli ⚠️"}")
                    prevLine = null
                }

                while (true) {
                    val note = inbox.poll() ?: break
                    history.append("\nUser ne beech me kaha: \"$note\" - agla action iske hisaab se lo")
                    log("📩 Tumhara note mila: $note")
                }

                val promptText = prompt(task, step, history.toString(), fg, a11yContext())

                // --- provider call with controlled retry (429/network/5xx) ---
                val t0 = SystemClock.elapsedRealtime()
                var answer: JSONObject? = null
                var attempt = 0
                while (answer == null && !stopped) {
                    attempt++
                    val a = provider.ask(apiKey, baseUrl, model, promptText, jpegBase64Of(jpeg), log)
                    if (a != null) {
                        answer = a
                        break
                    }
                    val code = provider.lastHttpCode
                    if (stopped) break
                    if (code in FATAL_CODES) break
                    if (attempt >= 3) break
                    val waitMs = if (code == 429) attempt * 3000L else 1500L
                    log("⏳ ${provider.label} jawab nahi de raha (code $code) - ${waitMs / 1000}s ruk kar retry $attempt/2...")
                    var waited = 0L
                    while (waited < waitMs && !stopped) {
                        SystemClock.sleep(250)
                        waited += 250
                    }
                    while (paused && !stopped) SystemClock.sleep(150)
                }
                val ans = answer ?: return
                val decisionMs = SystemClock.elapsedRealtime() - t0

                val action = ans.optString("action").trim().lowercase()
                val say = ans.optString("say").trim()
                if (say.isNotEmpty()) onSay(say)

                when (action) {
                    "done" -> {
                        if (executed == 0 && doneGuard == 0) {
                            doneGuard++
                            history.append(
                                "\nNote: tumne abhi koi action execute nahi kiya aur done bol rahe ho. " +
                                    "Screenshot dobara dhyaan se dekho - agar task sach me pehle se complete hai tabhi done bhejo, warna sahi action bhejo",
                            )
                            log("🔍 Done claim check: abhi koi action nahi hua tha, ek baar aur verify kar raha hoon...")
                            continue
                        }
                        outcome = "done"
                        log("Task ho gaya ✅ (AI faisla ${decisionMs}ms)")
                        return
                    }
                    "ask" -> {
                        outcome = "ask"
                        log("${provider.label} pooch raha hai - jawab Task box mein likhkar Send dabao")
                        return
                    }
                    "wait" -> {
                        history.append("\nStep $step: wait")
                        onStep(step, "wait (loading ruk raha hai)")
                        SystemClock.sleep(settleMs)
                    }
                    "parse_error" -> {
                        parseFails++
                        if (parseFails > 3) {
                            log("${provider.label} samajh nahi raha (galat jawab) - ruk raha hoon. Task dobara simple shabdon mein likho")
                            return
                        }
                        history.append("\nStep $step: pichhla jawab saaf JSON nahi tha, sirf JSON object bhejo")
                        SystemClock.sleep(settleMs)
                    }
                    else -> {
                        val line = toLine(ans, action)
                        if (line == null) {
                            history.append("\nStep $step: action '$action' valid nahi - tap/long_press/double_tap/swipe/scroll/type/key/open_app/wait/done/ask bhejo")
                            continue
                        }
                        onStep(step, line)

                        // --- press-home loop guard: HOME dabana app
                        //     kholne ka tareeka nahi hai (open_app hai).
                        //     Ek baar HOME ke baad dobara HOME roko.
                        if (line == "press home") {
                            if (homePressStreak >= 1) {
                                history.append(
                                    "\nStep $step: press home pehle hi dabaya ja chuka hai - HOME home hi rehta hai, kaam aage nahi badhega. " +
                                        "App kholne ke liye open_app bhejo (jaise {\"action\":\"open_app\",\"app\":\"Clock\"}), " +
                                        "ya screen par jo dikh raha hai uska sahi icon/element tap karo",
                                )
                                log("⚠️ HOME loop roka gaya - open_app ya sahi tap try karo")
                                SystemClock.sleep(settleMs)
                                continue
                            }
                            homePressStreak++
                        } else if (
                            line.startsWith("click") || line.startsWith("drag") ||
                            line.startsWith("double") || line.startsWith("type") ||
                            line.startsWith("open_app")
                        ) {
                            homePressStreak = 0
                        }

                        // --- optional per-action user confirmation gate ---
                        val confirm = confirmAction
                        if (confirm != null && !confirm(line)) {
                            history.append("\nStep $step: $line -> USER NE CONFIRM NAHI KIYA, skip ho gaya. Dusra safe action bhejo ya user se ask karo")
                            log("⏭ Confirm nahi hua, skip kiya: $line")
                            lastLine = line
                            dupStreak = 0
                            prevLine = null
                            SystemClock.sleep(settleMs)
                            continue
                        }

                        // --- duplicate suppression (same line 3x in a row) ---
                        if (line == lastLine) dupStreak++ else dupStreak = 0
                        lastLine = line
                        if (dupStreak >= 2) {
                            history.append(
                                "\nStep $step: $line -> ye action pichle steps jaisa hi hai (duplicate roka gaya). " +
                                    "Screen dobara dekho aur bilkul dusra sahi action bhejo",
                            )
                            log("⚠️ Duplicate action roka gaya: $line")
                            SystemClock.sleep(settleMs)
                            continue
                        }

                        val outcomeExec = executor.execute(
                            JSONObject().put("cmd_id", "brain-$step").put("line", line),
                            execMode,
                        )
                        executed++
                        val result = if (outcomeExec.ok) "ok" else "FAIL: ${outcomeExec.error}"
                        history.append("\nStep $step: $line -> $result")
                        if (!outcomeExec.ok && outcomeExec.error?.contains("accessibility service is off") == true) {
                            a11yOffStreak++
                            if (a11yOffStreak >= 2) {
                                outcome = "a11y_off"
                                log("Accessibility band ho gaya lagta hai - tap nahi chal rahe. Live screen par Accessibility chip tap karke Settings me wapas ON karo, phir task dobara bhejo")
                                return
                            }
                        } else {
                            a11yOffStreak = 0
                        }
                        log("Step $step: $line -> $result (AI ${decisionMs}ms)")
                        prevLine = line
                        prevHash = jpegHash
                        if (!stopped) SystemClock.sleep(settleMs)
                    }
                }
            }
            if (stopped) {
                outcome = "stopped"
                log("Rok diya gaya")
            } else {
                outcome = "max"
                log("Steps khatam ($maxSteps). Agar kaam adha hai to Task box mein likho kya bacha hai, Send dabao")
            }
        } finally {
            onFinished(outcome)
        }
    }

    /** Fresh frame: ask the capture service for a new encode and wait for
     *  its timestamp to move (static screens re-encode the cached bitmap,
     *  which also refreshes the timestamp). Never uses a minutes-old jpg. */
    private fun awaitFreshFrame(): ByteArray? {
        val svc = ScreenCaptureService.instance ?: return frameJpeg()
        val before = svc.lastJpegAtMs
        svc.sendFrame()
        repeat(14) {
            if (stopped) return null
            val cur = frameJpeg()
            if (cur != null && (svc.lastJpegAtMs > before || it >= 6)) return cur
            SystemClock.sleep(200)
        }
        return frameJpeg()
    }

    /** True when the frame cannot be trusted: capture service gone,
     *  frame timestamp stale (display off / frozen), or the image is
     *  (almost) entirely black (screen asleep or locked). */
    private fun isScreenProblem(jpeg: ByteArray): Boolean {
        val svc = ScreenCaptureService.instance ?: return true
        if (svc.lastJpegAtMs > 0 && System.currentTimeMillis() - svc.lastJpegAtMs > 7000) {
            return true
        }
        return isMostlyBlack(jpeg)
    }

    private fun isMostlyBlack(jpeg: ByteArray): Boolean {
        return runCatching {
            val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = 8 }
            val bmp = android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts)
                ?: return false
            try {
                var dark = 0
                var total = 0
                var y = 0
                while (y < bmp.height) {
                    var x = 0
                    while (x < bmp.width) {
                        val px = bmp.getPixel(x, y)
                        total++
                        if (
                            android.graphics.Color.red(px) < 14 &&
                            android.graphics.Color.green(px) < 14 &&
                            android.graphics.Color.blue(px) < 14
                        ) {
                            dark++
                        }
                        x += 2
                    }
                    y += 2
                }
                total > 0 && dark * 100 / total >= 98
            } finally {
                bmp.recycle()
            }
        }.getOrDefault(false)
    }

    private fun prompt(task: String, step: Int, history: String, fg: String?, ax: String): String {
        val hist = history.ifEmpty { "(none yet)" }
        val fgLine = fg?.let { "Current foreground app package: $it\n" } ?: ""
        val axBlock = ax.trim().let { if (it.isEmpty()) "" else "$it\n" }
        val appsLine = appsContext().trim().let { if (it.isEmpty()) "" else "Phone ki installed apps (open_app me naam sahi likho): $it\n" }
        val memLine = memoryContext().trim().let { if (it.isEmpty()) "" else "$it\n" }
        return """
You are controlling an Android phone for the user. The attached image is the current phone screen.
User task (may be Hindi or English): "$task"
Step $step of $maxSteps. Actions already done: $hist
$fgLine$axBlock$appsLine$memLine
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
- open_app: {"app":"Clock"} naam se app kholti hai (jaise "YouTube", "Gallery", "Settings", "Camera", "Instagram")
- wait: wait for loading
- done: task fully complete (say what was done)
- ask: you need information only the user knows (say = the question)
Rules: ONE action per reply. App kholne ke liye open_app use karo (jaise {"action":"open_app","app":"Clock"}). HOME key sirf tab dabao jab sach me home-screen ki koi cheez (widget/shortcut) chahiye. Agar open_app fail ho jaye (app mili nahi) tabhi HOME dabakar icon dhoondho. Jo app abhi khuli dikh rahi hai usi ke hisaab se action lo - agar Freefall khula hai to samjho tum abhi target app me NAHI ho. Before typing, tap the field. Agar screen elements list mili hai to button/field ke coordinates wahi se lo (center point diya hai). History me likha hoga pichhla action ke baad screen badli ya nahi - dhyaan do. Never tap password fields, payment or send-money buttons; use ask instead. If the target is not visible, swipe or scroll to find it. If something is already done, verify on screen before saying done. User se dost ki tarah short Hinglish me baat karo (say field). say me wahi likho jo screen par sach me dikh raha hai - andaza mat lagao. Memory me user ki aadat/pasand di hai to use kaam par lagao. Agar screenshot kaala aaye to tap/swipe mat karo - wait bhejo, system khud sambhal lega.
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
            "open_app", "open" -> {
                val app = answer.optString("app").trim()
                    .ifEmpty { answer.optString("name").trim() }
                if (app.isEmpty()) null else "open_app \"${escapeQuotes(app)}\""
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
        private const val SETTLE_DEFAULT_MS = 900L
        private const val FRAME_WAIT_MS = 200L

        private val FATAL_CODES = setOf(400, 401, 403, 404)

        private val SENSITIVE_PKGS = listOf(
            "bank", "wallet", "paytm", "phonepe", "bhim", "keeper", "bitwarden",
            "onepassword", "lastpass", "authenticator", "sbi", "hdfc", "icici", "kotak", "axisbank",
        )

        private val KEY_NAMES = setOf(
            "forwarddelete", "left", "right", "up", "down", "end", "pageup", "pagedown",
        )
    }
}
