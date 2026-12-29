package org.freefall.android

import android.os.SystemClock
import android.util.Base64
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The local brain: no server and no WebSocket URL. The phone sends a
 * screenshot plus the task straight to Google Gemini (the user's free AI
 * Studio key, kept only on this phone) and runs each returned action
 * through the same [CommandExecutor] lines the server brain used.
 *
 * Gemini answers ONE action as JSON in a 0..1000 coordinate space; this
 * class converts to frame pixels and feeds lines like `click X Y`,
 * `drag X1 Y1 X2 Y2`, `type "..."`, `press enter` to the executor in
 * `drive` mode, waits for the UI to settle, then screenshots again.
 */
class GeminiBrain(
    private val executor: CommandExecutor,
    private val geometry: FrameGeometry,
    private val frameJpeg: () -> ByteArray?,
    private val foregroundPackage: () -> String? = { null },
    private val log: (String) -> Unit,
) {
    @Volatile
    private var stopped = false

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "freefall-gemini").apply { isDaemon = true }
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .build()

    /** Stop the loop at the next step boundary (a running call finishes). */
    fun stop() {
        stopped = true
    }

    fun runAsync(apiKey: String, model: String, task: String) {
        stopped = false
        worker.execute { runLoop(apiKey, model, task) }
    }

    private fun runLoop(apiKey: String, model: String, task: String) {
        val history = StringBuilder()
        var step = 0
        var parseFails = 0
        while (!stopped && step < MAX_STEPS) {
            step++
            val jpeg = awaitFrame()
            if (jpeg == null) {
                log("Screen frame nahi mila - pehle Start screen capture ON karo (permission do), phir task bhejo")
                return
            }
            val fg = foregroundPackage()?.lowercase()
            if (fg != null && SENSITIVE_PKGS.any { fg.contains(it) }) {
                log("Sensitive app khula hai ($fg) - iski screen Gemini ko NAHI bhej raha. Pehle woh app band karo, phir task bhejo")
                return
            }
            val answer = ask(apiKey, model, task, jpeg, step, history.toString())
                ?: return // fatal HTTP problem already logged
            val action = answer.optString("action").trim().lowercase()
            val say = answer.optString("say").trim()
            if (say.isNotEmpty()) log("Gemini: $say")
            when (action) {
                "done" -> {
                    log("Ho gaya. $say".trim())
                    return
                }
                "ask" -> {
                    log("Gemini pooch raha hai: $say - Task box mein jawab likhkar Send dabao")
                    return
                }
                "wait" -> {
                    history.append("\nStep $step: wait")
                    SystemClock.sleep(SETTLE_MS)
                }
                "parse_error" -> {
                    parseFails++
                    if (parseFails > 3) {
                        log("Gemini samajh nahi raha (galat jawab) - ruk raha hoon. Task dobara simple shabdon mein likho")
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
                        JSONObject().put("cmd_id", "gemini-$step").put("line", line),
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
    }

    /** Latest capture JPEG, waiting briefly for the first frame. */
    private fun awaitFrame(): ByteArray? {
        repeat(FRAME_TRIES) {
            if (stopped) return null
            frameJpeg()?.let { return it }
            ScreenCaptureService.instance?.sendFrame()
            SystemClock.sleep(FRAME_WAIT_MS)
        }
        return frameJpeg()
    }

    /** One Gemini call. Null = fatal (already logged); else the action JSON. */
    private fun ask(
        apiKey: String,
        model: String,
        task: String,
        jpeg: ByteArray,
        step: Int,
        history: String,
    ): JSONObject? {
        val partText = JSONObject().put("text", prompt(task, step, history))
        val partImg = JSONObject().put(
            "inline_data",
            JSONObject()
                .put("mime_type", "image/jpeg")
                .put("data", Base64.encodeToString(jpeg, Base64.NO_WRAP)),
        )
        val content = JSONObject()
            .put("role", "user")
            .put("parts", JSONArray().put(partText).put(partImg))
        val body = JSONObject()
            .put("contents", JSONArray().put(content))
            .put(
                "generationConfig",
                JSONObject()
                    .put("responseMimeType", "application/json")
                    .put("temperature", 0.2),
            )
        val request = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
            .header("x-goog-api-key", apiKey)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        try {
            client.newCall(request).execute().use { resp ->
                val text = resp.body?.string() ?: ""
                if (!resp.isSuccessful) {
                    log(httpError(resp.code, text).let { if (apiKey.isNotEmpty()) it.replace(apiKey, "***") else it })
                    return null
                }
                val root = JSONObject(text)
                val candidates = root.optJSONArray("candidates")
                if (candidates == null) {
                    // Safety prompt feedback or an empty reply: stop, tell user.
                    return JSONObject()
                        .put("action", "ask")
                        .put("say", "Gemini ne is screenshot ko block kiya ya khali jawab diya")
                }
                val parts = candidates.optJSONObject(0)
                    ?.optJSONObject("content")
                    ?.optJSONArray("parts")
                    ?: return parseError()
                val reply = parts.optJSONObject(0)?.optString("text") ?: return parseError()
                return parseReply(reply)
            }
        } catch (e: Exception) {
            log("Gemini call fail: ${e.message ?: e.javaClass.simpleName} - internet ON hai? key sahi hai?")
            return null
        }
        return null
    }

    private fun parseError(): JSONObject = JSONObject().put("action", "parse_error")

    private fun parseReply(reply: String): JSONObject {
        val cleaned = reply.trim()
            .removePrefix("```json").removePrefix("```")
            .removeSuffix("```").trim()
        return try {
            JSONObject(cleaned)
        } catch (_: Exception) {
            runCatching {
                JSONObject(cleaned.substring(cleaned.indexOf('{'), cleaned.lastIndexOf('}') + 1))
            }.getOrDefault(parseError())
        }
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

    /** Gemini action JSON -> one executor line in frame pixels, or null. */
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
                // Content down = finger swipes up; content up = finger down.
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

    /** Inside the executor's quoted-string syntax: \\, \" and \n escapes. */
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

    private fun httpError(code: Int, body: String): String {
        val snippet = body.trim().take(240)
        return when (code) {
            400 -> "Gemini 400: API key galat hai ya model select galat hai. $snippet"
            401, 403 -> "Gemini $code: API key reject hui - AI Studio se nayi key banao. $snippet"
            404 -> "Gemini 404: ye model is free key pe available nahi - doosra model chuno"
            429 -> "Gemini 429: free quota/throttle - thodi der ruk kar dobara bhejo"
            else -> "Gemini HTTP $code: $snippet"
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
