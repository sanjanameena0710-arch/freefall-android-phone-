package org.freefall.android

import android.util.Base64
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * API adapter layer ("gateway"): every AI provider speaks one contract
 * ([AiProvider]) and the brain loop only ever sees screenshot+prompt in
 * and an action JSON out. Adding a provider means adding one object —
 * the loop, executor and UI never change.
 *
 * Providers:
 * - Gemini (Google native, free AI Studio key)
 * - OpenAI (chat completions, needs a vision model such as gpt-4o-mini)
 * - Anthropic Claude (messages API, vision models)
 * - Custom (any OpenAI-compatible base URL: OpenRouter, DeepSeek,
 *   LM Studio, a LAN server, ... — the user supplies base URL + model)
 *
 * The API key is only ever sent to the provider the user picked, inside
 * an HTTPS request header/body, and is masked out of every log line.
 */
interface AiProvider {
    val id: String
    val label: String

    /** Screenshot + prompt -> parsed action JSON. Null = fatal (logged). */
    fun ask(
        apiKey: String,
        baseUrl: String,
        model: String,
        prompt: String,
        jpegBase64: String,
        log: (String) -> Unit,
    ): JSONObject?

    /** HTTP status of the most recent call (-1 = network error). The
     *  brain loop reads this after a null answer to decide retries. */
    var lastHttpCode: Int

    /** Tiny test call behind the "API check" button. */
    fun ping(apiKey: String, baseUrl: String, model: String, log: (String) -> Unit): Boolean
}

data class ProviderDef(
    val id: String,
    val label: String,
    val models: List<String>,
    val autoModel: String,
    val hint: String,
)

object ProviderCatalog {
    val all: List<ProviderDef> = listOf(
        ProviderDef(
            id = "gemini",
            label = "Gemini (Google)",
            models = listOf("Auto (recommended)", "gemini-2.5-flash", "gemini-2.5-flash-lite", "gemini-2.0-flash"),
            autoModel = "gemini-2.5-flash",
            hint = "Free key: aistudio.google.com/apikey • Key sirf is phone mein encrypted save hoti hai. Free tier mein Google data ko products improve karne ke liye use kar sakta hai — password/bank/OTP wali screen task ke time mat kholo.",
        ),
        ProviderDef(
            id = "openai",
            label = "OpenAI (ChatGPT)",
            models = listOf("Auto (recommended)", "gpt-4o-mini", "gpt-4o", "gpt-4.1-mini"),
            autoModel = "gpt-4o-mini",
            hint = "Key: platform.openai.com/api-keys • OpenAI paid hai (free tier nahi). Screenshot ke liye vision model hi chalega (gpt-4o-mini / gpt-4o).",
        ),
        ProviderDef(
            id = "anthropic",
            label = "Anthropic (Claude)",
            models = listOf("Auto (recommended)", "claude-haiku-4-5", "claude-sonnet-4-6", "claude-sonnet-5-5", "claude-haiku-5-5"),
            autoModel = "claude-haiku-4-5",
            hint = "Key: console.anthropic.com/settings/keys • Anthropic paid hai. Claude vision models screenshot samajhte hain.",
        ),
        ProviderDef(
            id = "custom",
            label = "Custom (OpenAI-compatible)",
            models = listOf("Custom model (neeche likho)"),
            autoModel = "",
            hint = "Koi bhi OpenAI-compatible server: OpenRouter, DeepSeek, LM Studio, ya LAN par chalta server. Base URL me jaise https://api.openrouter.ai/api/v1 likho (aage /chat/completions app khud lagayega). Local server par key khaali ho sakti hai.",
        ),
    )

    fun byId(id: String): ProviderDef = all.firstOrNull { it.id == id } ?: all.first()
}

private object AiHttp {
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .build()

    val JSON = "application/json".toMediaType()

    @Volatile
    var sharedLastCode: Int = -1

    private val activeCalls = java.util.Collections.synchronizedSet(mutableSetOf<okhttp3.Call>())

    /** Cancel every in-flight provider call (Stop button must be instant). */
    fun cancelActive() {
        val copy = synchronized(activeCalls) { activeCalls.toList() }
        copy.forEach { runCatching { it.cancel() } }
    }

    fun track(call: okhttp3.Call) {
        activeCalls.add(call)
    }

    fun untrack(call: okhttp3.Call) {
        activeCalls.remove(call)
    }
}

/** One HTTP call. Returns code to body, or null after logging the failure. */
private fun call(req: Request, label: String, log: (String) -> Unit): Pair<Int, String>? {
    val c = AiHttp.client.newCall(req)
    AiHttp.track(c)
    return try {
        c.execute().use { resp ->
            AiHttp.sharedLastCode = resp.code
            resp.code to (resp.body?.string() ?: "")
        }
    } catch (e: Exception) {
        AiHttp.sharedLastCode = -1
        // A cancelled call throws because the user pressed Stop: stay quiet.
        if (!c.isCanceled()) {
            log("$label call fail: ${e.message ?: e.javaClass.simpleName} - internet ON hai? key/base URL sahi hai?")
        }
        null
    } finally {
        AiHttp.untrack(c)
    }
}

private fun mask(key: String, text: String): String =
    if (key.isNotEmpty()) text.replace(key, "***") else text

private fun httpError(label: String, code: Int, body: String, key: String): String {
    val snippet = mask(key, body.trim()).take(240)
    return when (code) {
        400 -> "$label 400: key ya model galat hai. $snippet"
        401, 403 -> "$label $code: API key reject hui - nayi key banao. $snippet"
        404 -> "$label 404: ye model is provider par nahi mila - Auto model chuno ya Custom me sahi naam likho. $snippet"
        429 -> "$label 429: quota/throttle - thodi der ruk kar dobara bhejo. $snippet"
        else -> "$label HTTP $code: $snippet"
    }
}

private fun parseError(): JSONObject = JSONObject().put("action", "parse_error")

/** Model reply text -> action JSON (fences tolerated). */
private fun parseAction(reply: String): JSONObject {
    val cleaned = reply.trim()
        .removePrefix("```json").removePrefix("```")
        .removeSuffix("```").trim()
    return try {
        JSONObject(cleaned)
    } catch (_: Exception) {
        runCatching {
            val a = cleaned.indexOf('{')
            val b = cleaned.lastIndexOf('}')
            require(a >= 0 && b > a) { "no json object" }
            JSONObject(cleaned.substring(a, b + 1))
        }.getOrDefault(parseError())
    }
}

/** Base URL typed by the user -> ".../chat/completions" ready prefix. */
private fun normalizeBase(raw: String): String {
    var b = raw.trim().trimEnd('/')
    if (b.endsWith("/chat/completions")) b = b.removeSuffix("/chat/completions")
    return b
}

// ---- Gemini -----------------------------------------------------------------

object GeminiProvider : AiProvider {
    override val id = "gemini"
    override val label = "Gemini"
    override var lastHttpCode: Int
        get() = AiHttp.sharedLastCode
        set(value) { AiHttp.sharedLastCode = value }

    override fun ask(
        apiKey: String, baseUrl: String, model: String,
        prompt: String, jpegBase64: String, log: (String) -> Unit,
    ): JSONObject? {
        val partText = JSONObject().put("text", prompt)
        val partImg = JSONObject().put(
            "inline_data",
            JSONObject().put("mime_type", "image/jpeg").put("data", jpegBase64),
        )
        val content = JSONObject()
            .put("role", "user")
            .put("parts", JSONArray().put(partText).put(partImg))
        val body = JSONObject()
            .put("contents", JSONArray().put(content))
            .put(
                "generationConfig",
                JSONObject().put("responseMimeType", "application/json").put("temperature", 0.2),
            )
        val req = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
            .header("x-goog-api-key", apiKey)
            .post(body.toString().toRequestBody(AiHttp.JSON))
            .build()
        val (code, text) = call(req, label, log) ?: return null
        if (code !in 200..299) {
            log(httpError(label, code, text, apiKey))
            return null
        }
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return parseError()
        val candidates = root.optJSONArray("candidates")
            ?: return JSONObject()
                .put("action", "ask")
                .put("say", "Gemini ne is screenshot ko block kiya ya khali jawab diya")
        val parts = candidates.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts")
            ?: return parseError()
        val reply = parts.optJSONObject(0)?.optString("text") ?: return parseError()
        return parseAction(reply)
    }

    override fun ping(apiKey: String, baseUrl: String, model: String, log: (String) -> Unit): Boolean {
        if (apiKey.isEmpty()) {
            log("Gemini test: pehle API key daalo")
            return false
        }
        log("Gemini test: key check kar raha hoon...")
        val req = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models")
            .header("x-goog-api-key", apiKey)
            .get()
            .build()
        val (code, text) = call(req, label, log) ?: return false
        if (code in 200..299) {
            log("Gemini test OK: key chal rahi hai (model: $model)")
            return true
        }
        log(httpError(label, code, text, apiKey))
        return false
    }
}

// ---- OpenAI + Custom (OpenAI-compatible chat completions) -------------------

private fun openAiAsk(
    label: String, url: String, apiKey: String, model: String,
    prompt: String, jpegBase64: String, log: (String) -> Unit,
): JSONObject? {
    val content = JSONArray()
        .put(JSONObject().put("type", "text").put("text", prompt))
        .put(
            JSONObject()
                .put("type", "image_url")
                .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$jpegBase64")),
        )
    val body = JSONObject()
        .put("model", model)
        .put("temperature", 0.2)
        .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", content)))
    val builder = Request.Builder()
        .url(url)
        .post(body.toString().toRequestBody(AiHttp.JSON))
    if (apiKey.isNotEmpty()) builder.header("Authorization", "Bearer $apiKey")
    val (code, text) = call(builder.build(), label, log) ?: return null
    if (code !in 200..299) {
        log(httpError(label, code, text, apiKey))
        return null
    }
    val root = runCatching { JSONObject(text) }.getOrNull() ?: return parseError()
    val message = root.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
        ?: return parseError()
    val raw = message.opt("content")
    val reply = when (raw) {
        is String -> raw
        is JSONArray -> {
            var out = ""
            for (i in 0 until raw.length()) {
                val t = raw.optJSONObject(i)?.optString("text") ?: ""
                if (t.isNotEmpty()) { out = t; break }
            }
            out
        }
        else -> ""
    }
    if (reply.isEmpty()) return parseError()
    return parseAction(reply)
}

private fun openAiPing(
    label: String, url: String, apiKey: String, log: (String) -> Unit,
): Boolean {
    log("$label test: $url check kar raha hoon...")
    val builder = Request.Builder().url(url).get()
    if (apiKey.isNotEmpty()) builder.header("Authorization", "Bearer $apiKey")
    val (code, text) = call(builder.build(), label, log) ?: return false
    if (code in 200..299) {
        log("$label test OK: server mil gaya, key chal rahi hai")
        return true
    }
    log(httpError(label, code, text, apiKey))
    return false
}

object OpenAiProvider : AiProvider {
    override val id = "openai"
    override val label = "OpenAI"
    override var lastHttpCode: Int
        get() = AiHttp.sharedLastCode
        set(value) { AiHttp.sharedLastCode = value }

    override fun ask(
        apiKey: String, baseUrl: String, model: String,
        prompt: String, jpegBase64: String, log: (String) -> Unit,
    ): JSONObject? = openAiAsk(
        label, "https://api.openai.com/v1/chat/completions", apiKey, model, prompt, jpegBase64, log,
    )

    override fun ping(apiKey: String, baseUrl: String, model: String, log: (String) -> Unit): Boolean {
        if (apiKey.isEmpty()) {
            log("OpenAI test: pehle API key daalo")
            return false
        }
        return openAiPing(label, "https://api.openai.com/v1/models", apiKey, log)
    }
}

object CustomProvider : AiProvider {
    override val id = "custom"
    override val label = "Custom"
    override var lastHttpCode: Int
        get() = AiHttp.sharedLastCode
        set(value) { AiHttp.sharedLastCode = value }

    override fun ask(
        apiKey: String, baseUrl: String, model: String,
        prompt: String, jpegBase64: String, log: (String) -> Unit,
    ): JSONObject? {
        val base = normalizeBase(baseUrl)
        if (base.isEmpty()) {
            log("Custom: pehle Base URL likho (Settings me)")
            return null
        }
        if (model.isBlank()) {
            log("Custom: pehle model ka naam likho (Settings me)")
            return null
        }
        return openAiAsk(label, "$base/chat/completions", apiKey, model, prompt, jpegBase64, log)
    }

    override fun ping(apiKey: String, baseUrl: String, model: String, log: (String) -> Unit): Boolean {
        val base = normalizeBase(baseUrl)
        if (base.isEmpty()) {
            log("Custom test: pehle Base URL likho")
            return false
        }
        if (openAiPing(label, "$base/models", apiKey, log)) return true
        if (model.isBlank()) {
            log("Custom test: /models nahi mila aur model naam bhi khaali hai - model likho")
            return false
        }
        log("Custom test: /models nahi mila, ab chhota chat ping bhej raha hoon (model: $model)...")
        val body = JSONObject()
            .put("model", model)
            .put("max_tokens", 5)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "hi")))
        val builder = Request.Builder()
            .url("$base/chat/completions")
            .post(body.toString().toRequestBody(AiHttp.JSON))
        if (apiKey.isNotEmpty()) builder.header("Authorization", "Bearer $apiKey")
        val (code, text) = call(builder.build(), label, log) ?: return false
        if (code in 200..299) {
            log("Custom test OK: chat ping chal gaya (model: $model)")
            return true
        }
        log(httpError(label, code, text, apiKey))
        return false
    }
}

// ---- Anthropic (Claude) -----------------------------------------------------

object AnthropicProvider : AiProvider {
    override val id = "anthropic"
    override val label = "Claude"
    override var lastHttpCode: Int
        get() = AiHttp.sharedLastCode
        set(value) { AiHttp.sharedLastCode = value }

    private fun builder(url: String, apiKey: String, body: JSONObject): Request.Builder =
        Request.Builder()
            .url(url)
            .header("x-api-key", apiKey)
            .header("anthropic-version", "2023-06-01")
            .post(body.toString().toRequestBody(AiHttp.JSON))

    override fun ask(
        apiKey: String, baseUrl: String, model: String,
        prompt: String, jpegBase64: String, log: (String) -> Unit,
    ): JSONObject? {
        val content = JSONArray()
            .put(JSONObject().put("type", "text").put("text", prompt))
            .put(
                JSONObject()
                    .put("type", "image")
                    .put(
                        "source",
                        JSONObject()
                            .put("type", "base64")
                            .put("media_type", "image/jpeg")
                            .put("data", jpegBase64),
                    ),
            )
        val body = JSONObject()
            .put("model", model)
            .put("max_tokens", 600)
            .put("temperature", 0.2)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", content)))
        val (code, text) = call(builder("https://api.anthropic.com/v1/messages", apiKey, body).build(), label, log)
            ?: return null
        if (code !in 200..299) {
            log(httpError(label, code, text, apiKey))
            return null
        }
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return parseError()
        val arr = root.optJSONArray("content") ?: return parseError()
        var reply = ""
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            if (obj.optString("type") == "text") {
                reply = obj.optString("text")
                if (reply.isNotEmpty()) break
            }
        }
        if (reply.isEmpty()) return parseError()
        return parseAction(reply)
    }

    override fun ping(apiKey: String, baseUrl: String, model: String, log: (String) -> Unit): Boolean {
        if (apiKey.isEmpty()) {
            log("Claude test: pehle API key daalo")
            return false
        }
        log("Claude test: chhota ping bhej raha hoon (model: $model)...")
        val body = JSONObject()
            .put("model", model)
            .put("max_tokens", 5)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "hi")))
        val (code, text) = call(builder("https://api.anthropic.com/v1/messages", apiKey, body).build(), label, log)
            ?: return false
        if (code in 200..299) {
            log("Claude test OK: key + model chal rahe hain")
            return true
        }
        log(httpError(label, code, text, apiKey))
        return false
    }
}

/** Provider id -> adapter object. */
fun aiProvider(id: String): AiProvider = when (id) {
    "openai" -> OpenAiProvider
    "anthropic" -> AnthropicProvider
    "custom" -> CustomProvider
    else -> GeminiProvider
}

// keep Base64 referenced for callers building jpeg strings via BrainLoop
internal fun jpegBase64Of(bytes: ByteArray): String =
    Base64.encodeToString(bytes, Base64.NO_WRAP)
