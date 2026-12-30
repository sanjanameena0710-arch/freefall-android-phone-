package org.freefall.android

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Freefall v0.3 — three panels in one activity:
 * - Chat: task bubbles + AI replies, capture/accessibility chips, input row.
 * - Settings: API gateway (Gemini / OpenAI / Anthropic / Custom provider,
 *   per-provider encrypted key, model picker with Auto, API check button,
 *   privacy ack), phone permissions, voice, advanced brain-server mode,
 *   debug log.
 * - Chats: local history (SharedPreferences JSON, on this phone only).
 *
 * Voice (UI text is English/Hinglish by design) follows the speech-locale
 * spinner: Hindi by default.
 */
class MainActivity : ComponentActivity(), SessionManager.Listener,
    FreefallAccessibilityService.Listener {

    // ---- existing controls ---------------------------------------------------
    private lateinit var brainUrl: EditText
    private lateinit var modeSpinner: Spinner
    private lateinit var connectButton: Button
    private lateinit var captureButton: Button
    private lateinit var a11yButton: Button
    private lateinit var imeButton: Button
    private lateinit var driveConsent: CheckBox
    private lateinit var talkButton: Button
    private lateinit var stopButton: Button
    private lateinit var taskInput: EditText
    private lateinit var sendButton: Button
    private lateinit var speechLocale: Spinner
    private lateinit var statusLog: TextView
    private lateinit var statusScroll: ScrollView
    private lateinit var advancedBrain: CheckBox

    // ---- new UI --------------------------------------------------------------
    private lateinit var panelChat: View
    private lateinit var panelSettings: View
    private lateinit var panelHistory: View
    private lateinit var settingsButton: Button
    private lateinit var historyButton: Button
    private lateinit var newChatButton: Button
    private lateinit var chipCapture: TextView
    private lateinit var chipA11y: TextView
    private lateinit var chatContainer: LinearLayout
    private lateinit var chatScroll: ScrollView

    private lateinit var providerCard: View
    private lateinit var providerSpinner: Spinner
    private lateinit var providerKey: EditText
    private lateinit var providerHint: TextView
    private lateinit var modelSpinner: Spinner
    private lateinit var customFields: View
    private lateinit var customBaseUrl: EditText
    private lateinit var customModel: EditText
    private lateinit var checkApiButton: Button
    private lateinit var checkResult: TextView
    private lateinit var clearKeyButton: Button
    private lateinit var privacyAck: CheckBox

    private lateinit var clearHistoryButton: Button
    private lateinit var historyContainer: LinearLayout
    private lateinit var brainRow: View

    private val modes = listOf("dry-run", "drive", "guide")
    private val modeLabels = listOf("Dry run (nothing posted)", "Drive (controls the phone)", "Guide (points and draws)")

    private var mic: MicRecorder? = null
    private var speech: SpeechRecognizer? = null
    private var confirmInFlight: String? = null
    private var backArmedAt = 0L
    private var brain: BrainLoop? = null

    @Volatile
    private var runningLocal = false

    private var currentProviderId: String = "gemini"
    private var providerChanging = false

    private val testExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "freefall-apicheck").apply { isDaemon = true }
    }

    private val prefs by lazy { getSharedPreferences("freefall", Context.MODE_PRIVATE) }

    // ---- local chat history --------------------------------------------------
    private data class ChatMsg(val who: String, val text: String, val ts: Long)

    private class ChatSession(
        val id: Long,
        var title: String,
        val created: Long,
        var provider: String,
        var model: String,
    ) {
        val messages = mutableListOf<ChatMsg>()
    }

    private val chatLock = Any()
    private val chats = mutableListOf<ChatSession>()

    @Volatile
    private var currentChatId: Long = 0

    private val projectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK && result.data != null) {
                ScreenCaptureService.start(this, result.resultCode, result.data!!)
                if (::captureButton.isInitialized) {
                    captureButton.text = getString(R.string.stop_capture)
                }
                refreshStatusDots()
            } else {
                log("screen capture denied")
            }
        }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { perms ->
            if (perms[Manifest.permission.RECORD_AUDIO] != true) {
                log("microphone permission denied: voice is off")
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        installCrashLog()
        try {
            setupUi()
        } catch (th: Throwable) {
            showFallback(th)
        }
    }

    private fun writeCrash(th: Throwable) {
        runCatching {
            File(filesDir, "freefall-crash.txt").appendText(
                "\n--- ${System.currentTimeMillis()} ---\n" +
                    android.util.Log.getStackTraceString(th) + "\n",
            )
        }
    }

    private fun installCrashLog() {
        runCatching {
            val prev = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, e ->
                runCatching { writeCrash(e) }
                prev?.uncaughtException(thread, e)
            }
        }
    }

    private fun showFallback(th: Throwable) {
        writeCrash(th)
        runCatching {
            val tv = TextView(this).apply {
                text = "Freefall shuru nahi hua:\n${th.javaClass.simpleName}: ${th.message}\n\nIs screen ka screenshot bhej do, fix kar dunga."
                textSize = 16f
                setPadding(48, 48, 48, 48)
            }
            val ll = LinearLayout(this)
            ll.addView(tv)
            setContentView(ll)
        }
    }

    private fun setupUi() {
        setContentView(R.layout.activity_main)

        brainUrl = findViewById(R.id.brainUrl)
        modeSpinner = findViewById(R.id.modeSpinner)
        connectButton = findViewById(R.id.connectButton)
        captureButton = findViewById(R.id.captureButton)
        a11yButton = findViewById(R.id.a11yButton)
        imeButton = findViewById(R.id.imeButton)
        driveConsent = findViewById(R.id.driveConsent)
        talkButton = findViewById(R.id.talkButton)
        stopButton = findViewById(R.id.stopButton)
        taskInput = findViewById(R.id.taskInput)
        sendButton = findViewById(R.id.sendButton)
        speechLocale = findViewById(R.id.speechLocale)
        statusLog = findViewById(R.id.statusLog)
        statusScroll = findViewById(R.id.statusScroll)
        advancedBrain = findViewById(R.id.advancedBrain)
        brainRow = findViewById(R.id.brainRow)

        panelChat = findViewById(R.id.panelChat)
        panelSettings = findViewById(R.id.panelSettings)
        panelHistory = findViewById(R.id.panelHistory)
        settingsButton = findViewById(R.id.settingsButton)
        historyButton = findViewById(R.id.historyButton)
        newChatButton = findViewById(R.id.newChatButton)
        chipCapture = findViewById(R.id.chipCapture)
        chipA11y = findViewById(R.id.chipA11y)
        chatContainer = findViewById(R.id.chatContainer)
        chatScroll = findViewById(R.id.chatScroll)

        providerCard = findViewById(R.id.providerCard)
        providerSpinner = findViewById(R.id.providerSpinner)
        providerKey = findViewById(R.id.providerKey)
        providerHint = findViewById(R.id.providerHint)
        modelSpinner = findViewById(R.id.modelSpinner)
        customFields = findViewById(R.id.customFields)
        customBaseUrl = findViewById(R.id.customBaseUrl)
        customModel = findViewById(R.id.customModel)
        checkApiButton = findViewById(R.id.checkApiButton)
        checkResult = findViewById(R.id.checkResult)
        clearKeyButton = findViewById(R.id.clearKeyButton)
        privacyAck = findViewById(R.id.privacyAck)

        clearHistoryButton = findViewById(R.id.clearHistoryButton)
        historyContainer = findViewById(R.id.historyContainer)

        modeSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, modeLabels)
            .also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        speechLocale.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            listOf("Hindi (hi-IN)", "English (en-US)", "Auto (hi-IN)"),
        ).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }

        // Advanced brain (same-phone Termux/proot is realistic; 10.0.2.2 is emulator-only).
        brainUrl.setText("ws://127.0.0.1:8765/v1/session")

        // ---- provider (API gateway) initial state ----
        providerSpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            ProviderCatalog.all.map { it.label },
        ).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        customBaseUrl.setText(prefs.getString("custom_base", "") ?: "")
        customModel.setText(prefs.getString("custom_model", "") ?: "")
        currentProviderId = prefs.getString("provider_id", "gemini") ?: "gemini"
        val initialDef = currentProviderDef()
        providerSpinner.setSelection(ProviderCatalog.all.indexOf(initialDef).coerceAtLeast(0))
        applyProvider(initialDef, loadKey = true)

        providerSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (providerChanging) return
                val def = ProviderCatalog.all.getOrNull(position) ?: return
                if (def.id == currentProviderId) return
                KeyVault.save(this@MainActivity, currentProviderId, providerKey.text.toString())
                currentProviderId = def.id
                prefs.edit().putString("provider_id", def.id).apply()
                applyProvider(def, loadKey = true)
                checkResult.text = ""
                log("Provider badla: ${def.label}")
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }

        modelSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (providerChanging) return
                val sel = currentProviderDef().models.getOrNull(position) ?: return
                prefs.edit().putString("model_$currentProviderId", sel).apply()
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }

        checkApiButton.setOnClickListener { doApiCheck() }

        clearKeyButton.setOnClickListener {
            KeyVault.clear(this, currentProviderId)
            providerKey.text.clear()
            checkResult.text = ""
            toast("Saved API key delete ho gayi")
            log("Saved API key (is provider ki) is phone se delete kar di gayi")
        }

        advancedBrain.setOnCheckedChangeListener { _, _ -> applyAdvancedVisibility() }

        // ---- navigation ----
        settingsButton.setOnClickListener { showPanel("settings") }
        historyButton.setOnClickListener { showPanel("history") }
        newChatButton.setOnClickListener { startNewChat() }
        chipCapture.setOnClickListener { showPanel("settings") }
        chipA11y.setOnClickListener { showPanel("settings") }
        clearHistoryButton.setOnClickListener {
            synchronized(chatLock) { chats.clear() }
            currentChatId = 0
            saveChats()
            if (::chatContainer.isInitialized) chatContainer.removeAllViews()
            bubble("Saari local history delete kar di gayi. Nayi chat ready hai.", "sys")
            refreshHistory()
            showPanel("chat")
        }

        SessionManager.listener = this
        FreefallAccessibilityService.instance?.listener = this

        val geometry = SessionManager.geometry
        val dm = resources.displayMetrics
        geometry.updateScreen(dm.widthPixels, dm.heightPixels, dm.density)
        try {
            val overlay = DrawOverlay(this, geometry)
            val executor = CommandExecutor(
                this,
                geometry,
                overlay,
                a11y = { FreefallAccessibilityService.instance },
                ime = { FreefallIme.instance },
            )
            SessionManager.attachExecutor(executor, overlay)
            brain = BrainLoop(
                executor,
                geometry,
                frameJpeg = { ScreenCaptureService.instance?.lastJpeg },
                foregroundPackage = { FreefallAccessibilityService.instance?.frontmostPackage },
                log = { line -> log(line) },
                onSay = { say -> addAiBubble(say) },
                onFinished = { runningLocal = false },
            )
        } catch (e: Exception) {
            log("setup kharab hua: ${e.message ?: e.javaClass.simpleName}")
        }

        connectButton.setOnClickListener {
            if (SessionManager.isConnected) {
                SessionManager.disconnect()
            } else {
                val selected = modes[modeSpinner.selectedItemPosition.coerceIn(0, modes.lastIndex)]
                if (selected == "drive" && !driveConsent.isChecked) {
                    toast("Tick the Drive consent checkbox first")
                    return@setOnClickListener
                }
                requestPermissions()
                SessionManager.mode = selected
                SessionManager.driveConsent = driveConsent.isChecked
                SessionManager.connect(brainUrl.text.toString().trim())
            }
        }

        modeSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                SessionManager.mode = modes[position]
                driveConsent.visibility =
                    if (advancedBrain.isChecked && modes[position] == "drive") View.VISIBLE else View.GONE
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }

        captureButton.setOnClickListener {
            if (ScreenCaptureService.instance != null) {
                ScreenCaptureService.stop(this)
                captureButton.text = getString(R.string.start_capture)
                refreshStatusDots()
            } else {
                val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                projectionLauncher.launch(mpm.createScreenCaptureIntent())
            }
        }

        a11yButton.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        imeButton.setOnClickListener {
            startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
        }

        driveConsent.setOnCheckedChangeListener { _, checked ->
            SessionManager.driveConsent = checked
            SessionManager.sendClientState()
        }

        talkButton.setOnTouchListener { _, event ->
            when (event.action) {
                android.view.MotionEvent.ACTION_DOWN -> startTalking()
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> stopTalking()
            }
            true
        }

        stopButton.setOnClickListener {
            brain?.stop()
            if (SessionManager.isConnected) SessionManager.sendNackEscape()
        }

        sendButton.setOnClickListener {
            val text = taskInput.text.toString().trim()
            if (text.isEmpty()) return@setOnClickListener
            taskInput.text.clear()
            sendTask(text, spoken = false)
        }

        applyAdvancedVisibility()
        loadChats()
        val latest = synchronized(chatLock) { chats.maxByOrNull { it.created } }
        if (latest != null && latest.messages.isNotEmpty()) {
            openChat(latest.id)
            bubble("Purani chat dobara khul gayi hai. Nayi chat ke liye upar + New chat dabao.", "sys")
        } else {
            startNewChat()
        }
        showPanel("chat")
        refreshStatusDots()
    }

    override fun onResume() {
        super.onResume()
        runCatching { FreefallAccessibilityService.instance?.listener = this }
        runCatching { refreshStatusDots() }
    }

    override fun onPause() {
        FreefallAccessibilityService.instance?.let { if (it.listener === this) it.listener = null }
        runCatching {
            if (::providerKey.isInitialized) {
                KeyVault.save(this, currentProviderId, providerKey.text.toString().trim())
            }
        }
        runCatching {
            if (::customBaseUrl.isInitialized && ::customModel.isInitialized) {
                prefs.edit()
                    .putString("custom_base", customBaseUrl.text.toString().trim())
                    .putString("custom_model", customModel.text.toString().trim())
                    .apply()
            }
        }
        super.onPause()
    }

    // ---- panels ---------------------------------------------------------------

    private fun showPanel(name: String) {
        if (!::panelChat.isInitialized) return
        panelChat.visibility = if (name == "chat") View.VISIBLE else View.GONE
        panelSettings.visibility = if (name == "settings") View.VISIBLE else View.GONE
        panelHistory.visibility = if (name == "history") View.VISIBLE else View.GONE
        runCatching {
            settingsButton.alpha = if (name == "settings") 1f else 0.65f
            historyButton.alpha = if (name == "history") 1f else 0.65f
        }
        if (name == "history") refreshHistory()
    }

    private fun refreshStatusDots() {
        runCatching {
            if (!::a11yButton.isInitialized) return
            val am = getSystemService(ACCESSIBILITY_SERVICE) as AccessibilityManager
            val a11yOn = (am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                ?: emptyList()).any { it.resolveInfo.serviceInfo.packageName == packageName }
            a11yButton.alpha = if (a11yOn) 1f else 0.55f
            imeButton.alpha = if (FreefallIme.isOurImeEnabled(this)) 1f else 0.55f
            captureButton.alpha = if (ScreenCaptureService.instance != null) 1f else 0.55f
            if (::chipCapture.isInitialized) {
                val on = ScreenCaptureService.instance != null
                chipCapture.text = if (on) "Capture ON" else "Capture OFF"
                chipCapture.setTextColor(Color.parseColor(if (on) "#4ADE80" else "#F87171"))
            }
            if (::chipA11y.isInitialized) {
                chipA11y.text = if (a11yOn) "Accessibility ON" else "Accessibility OFF"
                chipA11y.setTextColor(Color.parseColor(if (a11yOn) "#4ADE80" else "#F87171"))
            }
        }
    }

    /** Local-provider UI vs the advanced brain-server UI. */
    private fun applyAdvancedVisibility() {
        if (!::advancedBrain.isInitialized) return
        val adv = advancedBrain.isChecked
        brainRow.visibility = if (adv) View.VISIBLE else View.GONE
        providerCard.visibility = if (adv) View.GONE else View.VISIBLE
        driveConsent.visibility =
            if (adv && modes[modeSpinner.selectedItemPosition.coerceIn(0, modes.lastIndex)] == "drive") {
                View.VISIBLE
            } else {
                View.GONE
            }
        if (!SessionManager.isConnected && ::connectButton.isInitialized) {
            connectButton.text = getString(R.string.connect)
        }
    }

    // ---- provider (API gateway) ------------------------------------------------

    private fun currentProviderDef(): ProviderDef = ProviderCatalog.byId(currentProviderId)

    private fun applyProvider(def: ProviderDef, loadKey: Boolean) {
        providerChanging = true
        try {
            providerHint.text = def.hint
            customFields.visibility = if (def.id == "custom") View.VISIBLE else View.GONE
            modelSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, def.models)
                .also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            val savedModel = prefs.getString("model_${def.id}", null)
            val idx = def.models.indexOf(savedModel)
            modelSpinner.setSelection(if (idx >= 0) idx else 0)
            if (loadKey) providerKey.setText(KeyVault.load(this, def.id))
        } finally {
            providerChanging = false
        }
    }

    private fun resolveModel(def: ProviderDef): String {
        if (def.id == "custom") return customModel.text.toString().trim()
        val pos = modelSpinner.selectedItemPosition.coerceIn(0, def.models.lastIndex)
        val sel = def.models.getOrNull(pos) ?: return def.autoModel
        return if (sel.startsWith("Auto")) def.autoModel else sel
    }

    private fun resolveBaseUrl(def: ProviderDef): String =
        if (def.id == "custom") customBaseUrl.text.toString().trim() else ""

    private fun resolveModelNameSafe(): String = runCatching {
        if (!::modelSpinner.isInitialized) return currentProviderId
        val def = currentProviderDef()
        resolveModel(def).ifEmpty { def.label }
    }.getOrDefault(currentProviderId)

    private fun saveCustomPrefs() {
        runCatching {
            prefs.edit()
                .putString("custom_base", customBaseUrl.text.toString().trim())
                .putString("custom_model", customModel.text.toString().trim())
                .apply()
        }
    }

    /** The "API check" button: tiny test call per provider, no screenshot. */
    private fun doApiCheck() {
        val def = currentProviderDef()
        val key = providerKey.text.toString().trim()
        KeyVault.save(this, def.id, key)
        saveCustomPrefs()
        val model = resolveModel(def)
        val base = resolveBaseUrl(def)
        checkResult.text = "Check ho raha hai — ${def.label} se connect kar raha hoon..."
        checkApiButton.isEnabled = false
        checkApiButton.text = "Check ho raha hai…"
        testExecutor.execute {
            val ok = runCatching {
                aiProvider(def.id).ping(key, base, model) { line ->
                    runOnUiThread { runCatching { checkResult.text = line } }
                }
            }.getOrDefault(false)
            runOnUiThread {
                runCatching {
                    checkApiButton.isEnabled = true
                    checkApiButton.text = getString(R.string.check_api)
                    checkResult.text = if (ok) {
                        "✅ ${def.label} API chal rahi hai — key sahi hai"
                    } else {
                        "❌ ${def.label} API nahi chali — upar wali line dekho (key / model / internet check karo)"
                    }
                    log(checkResult.text.toString())
                }
            }
        }
    }

    // ---- chat bubbles + local history -------------------------------------------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun bubble(text: String, who: String) {
        if (!::chatContainer.isInitialized) return
        chatContainer.post {
            runCatching {
                val tv = TextView(this)
                tv.text = text
                tv.textSize = if (who == "sys") 12f else 15f
                tv.setTextColor(
                    Color.parseColor(
                        when (who) {
                            "user" -> "#FFFFFF"
                            "ai" -> "#F1F5F9"
                            else -> "#94A3B8"
                        },
                    ),
                )
                tv.setPadding(dp(12), dp(9), dp(12), dp(9))
                tv.background = ContextCompat.getDrawable(
                    this,
                    when (who) {
                        "user" -> R.drawable.bg_bubble_user
                        "ai" -> R.drawable.bg_bubble_ai
                        else -> R.drawable.bg_bubble_sys
                    },
                )
                tv.maxWidth = (resources.displayMetrics.widthPixels * 0.85).toInt()
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
                lp.setMargins(0, dp(6), 0, dp(6))
                lp.gravity = if (who == "user") Gravity.END else Gravity.START
                tv.layoutParams = lp
                chatContainer.addView(tv)
                while (chatContainer.childCount > 250) chatContainer.removeViewAt(0)
                if (::chatScroll.isInitialized) {
                    chatScroll.post { runCatching { chatScroll.fullScroll(View.FOCUS_DOWN) } }
                }
            }
        }
    }

    private fun addUserBubble(text: String) {
        bubble(text, "user")
        appendMsg("user", text)
    }

    private fun addAiBubble(text: String) {
        bubble(text, "ai")
        appendMsg("ai", text)
    }

    private fun ensureChat(): ChatSession = synchronized(chatLock) {
        chats.firstOrNull { it.id == currentChatId } ?: ChatSession(
            id = System.currentTimeMillis(),
            title = "Nayi chat",
            created = System.currentTimeMillis(),
            provider = currentProviderId,
            model = resolveModelNameSafe(),
        ).also {
            chats.add(it)
            currentChatId = it.id
        }
    }

    private fun appendMsg(who: String, text: String) {
        synchronized(chatLock) {
            val s = ensureChat()
            val isFirstUser = who == "user" && s.messages.none { it.who == "user" }
            s.messages.add(ChatMsg(who, text, System.currentTimeMillis()))
            if (isFirstUser) s.title = text.trim().take(42)
            s.provider = currentProviderId
            s.model = resolveModelNameSafe()
        }
        saveChats()
    }

    private fun loadChats() {
        runCatching {
            val raw = prefs.getString("chats_json", null) ?: return
            val arr = JSONArray(raw)
            val loaded = mutableListOf<ChatSession>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val s = ChatSession(
                    id = o.optLong("id", System.currentTimeMillis() + i),
                    title = o.optString("title", "Chat"),
                    created = o.optLong("created", o.optLong("id", 0L)),
                    provider = o.optString("provider", "gemini"),
                    model = o.optString("model", ""),
                )
                val msgs = o.optJSONArray("messages")
                if (msgs != null) {
                    for (j in 0 until msgs.length()) {
                        val m = msgs.optJSONObject(j) ?: continue
                        s.messages.add(
                            ChatMsg(
                                m.optString("who", "sys"),
                                m.optString("text", ""),
                                m.optLong("ts", 0L),
                            ),
                        )
                    }
                }
                loaded.add(s)
            }
            synchronized(chatLock) {
                chats.clear()
                chats.addAll(loaded)
            }
        }
    }

    private fun saveChats() {
        runCatching {
            val arr = JSONArray()
            synchronized(chatLock) {
                chats.filter { it.messages.isNotEmpty() }
                    .sortedByDescending { it.created }
                    .take(50)
                    .forEach { s ->
                        val msgs = JSONArray()
                        s.messages.takeLast(200).forEach { m ->
                            msgs.put(
                                JSONObject()
                                    .put("who", m.who)
                                    .put("text", m.text)
                                    .put("ts", m.ts),
                            )
                        }
                        arr.put(
                            JSONObject()
                                .put("id", s.id)
                                .put("title", s.title)
                                .put("created", s.created)
                                .put("provider", s.provider)
                                .put("model", s.model)
                                .put("messages", msgs),
                        )
                    }
            }
            prefs.edit().putString("chats_json", arr.toString()).apply()
        }
    }

    private fun startNewChat() {
        currentChatId = 0
        ensureChat()
        if (::chatContainer.isInitialized) chatContainer.removeAllViews()
        bubble(
            "Nayi chat ready hai. Task likho ya 🎤 Bolo dabao.\nProvider aur model Settings (upar right) se badal sakte ho.",
            "sys",
        )
        refreshHistory()
        showPanel("chat")
    }

    private fun openChat(id: Long) {
        val snapshot: List<ChatMsg> = synchronized(chatLock) {
            val s = chats.firstOrNull { it.id == id } ?: return@synchronized emptyList()
            currentChatId = id
            s.messages.toList()
        }
        if (::chatContainer.isInitialized) chatContainer.removeAllViews()
        if (snapshot.isEmpty()) {
            bubble("Ye chat khaali hai. Task likho ya 🎤 Bolo dabao.", "sys")
        } else {
            snapshot.forEach { bubble(it.text, if (it.who == "user") "user" else "ai") }
        }
        showPanel("chat")
    }

    private fun deleteChat(id: Long) {
        val wasCurrent = currentChatId == id
        synchronized(chatLock) { chats.removeAll { it.id == id } }
        if (wasCurrent) {
            currentChatId = 0
            if (::chatContainer.isInitialized) chatContainer.removeAllViews()
            bubble("Chat delete ho gayi. Nayi chat ready hai — task likho ya 🎤 Bolo dabao.", "sys")
        }
        saveChats()
        refreshHistory()
    }

    private fun refreshHistory() {
        if (!::historyContainer.isInitialized) return
        historyContainer.post {
            runCatching {
                historyContainer.removeAllViews()
                val list = synchronized(chatLock) {
                    chats.filter { it.messages.any { m -> m.who == "user" } }
                        .sortedByDescending { it.created }
                }
                if (list.isEmpty()) {
                    val tv = TextView(this)
                    tv.text = "Abhi koi chat nahi hai. Chat panel se pehla task bhejo, yahan save hoga."
                    tv.setTextColor(Color.parseColor("#94A3B8"))
                    tv.textSize = 13f
                    tv.setPadding(dp(6), dp(10), dp(6), dp(10))
                    historyContainer.addView(tv)
                    return@post
                }
                val fmt = SimpleDateFormat("dd MMM yyyy, hh:mm a", Locale.ENGLISH)
                list.forEach { s ->
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_card)
                        setPadding(dp(14), dp(12), dp(14), dp(12))
                        val lp = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        )
                        lp.setMargins(0, 0, 0, dp(10))
                        layoutParams = lp
                    }
                    val title = TextView(this).apply {
                        text = "${s.title}\n${fmt.format(Date(s.created))} • ${s.provider} • ${s.messages.size} messages"
                        setTextColor(Color.parseColor("#F8FAFC"))
                        textSize = 13f
                        val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                        layoutParams = lp
                    }
                    val del = Button(this).apply {
                        text = "Delete"
                        textAllCaps = false
                        background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_button_neutral)
                        setTextColor(Color.parseColor("#FCA5A5"))
                        setOnClickListener { deleteChat(s.id) }
                    }
                    row.addView(title)
                    row.addView(del)
                    row.setOnClickListener { openChat(s.id) }
                    historyContainer.addView(row)
                }
            }
        }
    }

    // ---- task flow ---------------------------------------------------------------

    private fun sendTask(text: String, spoken: Boolean) {
        val t = text.trim()
        if (t.isEmpty()) return
        if (!advancedBrain.isChecked && !SessionManager.isConnected && runningLocal) {
            toast("Ek task chal raha hai — pehle Stop dabao")
            log("Pichhla task abhi chal raha hai. Stop dabakar naya task bhejo")
            return
        }
        addUserBubble(t)
        if (SessionManager.isConnected) {
            SessionManager.sendText(t, spoken = spoken)
            return
        }
        if (!advancedBrain.isChecked) {
            runBrain(t)
            return
        }
        toast("Connect to the brain first")
        log("Advanced mode hai: Settings me jaakar Connect karo, phir task bhejo")
    }

    private fun runBrain(task: String) {
        val def = currentProviderDef()
        val key = providerKey.text.toString().trim()
        KeyVault.save(this, def.id, key)
        saveCustomPrefs()

        if (def.id == "custom") {
            if (customBaseUrl.text.toString().trim().isEmpty()) {
                toast("Pehle Base URL likho (Settings)")
                log("Custom provider: Base URL khaali hai. Settings me jaise https://api.openrouter.ai/api/v1 likho")
                showPanel("settings")
                return
            }
            if (customModel.text.toString().trim().isEmpty()) {
                toast("Pehle model naam likho (Settings)")
                log("Custom provider: model naam khaali hai (jaise deepseek/deepseek-chat)")
                showPanel("settings")
                return
            }
        } else if (key.isEmpty()) {
            toast("Pehle ${def.label} ki API key daalo")
            log("Settings me ${def.label} ki API key daalo. ${def.hint}")
            showPanel("settings")
            return
        }

        if (!privacyAck.isChecked) {
            toast("Pehle privacy wala tick-box tick karo")
            log("Privacy: task ke time screen ka screenshot ${def.label} ko jayega. Samajhkar Settings me privacy tick-box tick karo, tabhi task chalega")
            showPanel("settings")
            return
        }
        if (ScreenCaptureService.instance == null) {
            toast("Pehle screen capture ON karo")
            log("Settings me Start screen capture dabao aur permission OK karo — AI ko bina screen ke kaam nahi hoga")
            showPanel("settings")
            return
        }
        if (FreefallAccessibilityService.instance == null) {
            log("Warning: Accessibility service OFF hai - taps nahi chalenge. Settings me Accessibility settings button se ON karo")
        }
        val loop = brain
        if (loop == null) {
            toast("Setup adhoora hai")
            return
        }
        val model = resolveModel(def)
        val base = resolveBaseUrl(def)
        runningLocal = true
        log("Screenshot ${def.label} ko bhej raha hoon ($model) - password/bank app khula hai to pehle band karo")
        log("Task (${def.label} / $model): $task")
        loop.runAsync(aiProvider(def.id), key, base, model, task)
        showPanel("chat")
    }

    // ---- permissions / status -----------------------------------------------------

    private fun requestPermissions() {
        val need = ArrayList<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            need += Manifest.permission.RECORD_AUDIO
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            need += Manifest.permission.POST_NOTIFICATIONS
        }
        if (need.isNotEmpty()) permissionLauncher.launch(need.toTypedArray())
    }

    // ---- push to talk --------------------------------------------------------------

    private fun startTalking() {
        if (!advancedBrain.isChecked) {
            if (runningLocal) {
                toast("Task chal raha hai — pehle Stop dabao")
                return
            }
            recognizeOnce { text -> if (text.isNotEmpty()) sendTask(text, spoken = true) }
            return
        }
        if (!SessionManager.isConnected) {
            toast("Connect to the brain first")
            return
        }
        val recorder = MicRecorder { chunk -> SessionManager.sendAudio(chunk) }
        mic = recorder
        val err = recorder.start()
        if (err != null) {
            toast(err)
            mic = null
            return
        }
        talkButton.alpha = 0.6f
    }

    private fun stopTalking() {
        talkButton.alpha = 1f
        val recorder = mic ?: return
        mic = null
        if (recorder.stop()) {
            SessionManager.sendAudioEnd()
        }
    }

    // ---- on-device speech ------------------------------------------------------------

    override fun onSpeechFallback() {
        recognizeOnce { text -> SessionManager.sendText(text, spoken = true) }
    }

    private fun recognizeOnce(onText: (String) -> Unit) {
        toast("Boliye…")
        val locale = when (speechLocale.selectedItemPosition) {
            1 -> Locale.US
            else -> Locale("hi", "IN")
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            log("speech fallback: no recognizer on this device")
            return
        }
        speech?.destroy()
        speech = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onResults(results: Bundle?) {
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()?.trim()
                    if (!text.isNullOrEmpty()) onText(text)
                    else log("kuch sunai nahi diya - dobara try karo")
                }

                override fun onError(error: Int) {
                    log("speech fallback failed ($error)")
                }

                override fun onReadyForSpeech(params: Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit
                override fun onPartialResults(partialResults: Bundle?) = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })
            startListening(
                Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(
                        RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                        RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
                    )
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, locale.toLanguageTag())
                },
            )
        }
    }

    // ---- SessionManager.Listener -------------------------------------------------------

    override fun onLog(line: String) = log(line)

    override fun onConnected(session: String) {
        log("session $session")
        if (::connectButton.isInitialized) connectButton.text = getString(R.string.disconnect)
        refreshStatusDots()
        if (ScreenCaptureService.instance == null) {
            log("grant screen capture so the brain can see the phone")
        }
    }

    override fun onDisconnected(reason: String) {
        log("disconnected: $reason")
        if (::connectButton.isInitialized) connectButton.text = getString(R.string.connect)
        refreshStatusDots()
    }

    override fun onConfirm(confirmId: String, summary: String, countdownS: Double) {
        if (confirmInFlight != null) {
            SessionManager.sendConfirm(confirmId, false)
            return
        }
        confirmInFlight = confirmId
        var answered = false
        val dialog = AlertDialog.Builder(this)
            .setTitle("Freefall asks")
            .setMessage(summary)
            .setPositiveButton("Approve") { _, _ ->
                answered = true
                confirmInFlight = null
                SessionManager.sendConfirm(confirmId, true)
            }
            .setNegativeButton("Deny") { _, _ ->
                answered = true
                confirmInFlight = null
                SessionManager.sendConfirm(confirmId, false)
            }
            .setOnCancelListener {
                confirmInFlight = null
                SessionManager.sendConfirm(confirmId, false)
            }
            .create()
        dialog.show()
        dialog.window?.decorView?.postDelayed({
            if (!answered && confirmInFlight == confirmId) {
                answered = true
                confirmInFlight = null
                SessionManager.sendConfirm(confirmId, false)
                dialog.dismiss()
            }
        }, (countdownS * 1000).toLong())
    }

    override fun onLabel(label: String) {
        if (label.isNotEmpty()) log("status: $label")
    }

    override fun requestFrame() {
        ScreenCaptureService.instance?.sendFrame()
    }

    // ---- FreefallAccessibilityService.Listener ------------------------------------------

    override fun onFrontmostApp(pkg: String?, label: String?) {
        SessionManager.onA11yStateChanged()
    }

    override fun onFocusChanged(role: String?, title: String?) {
        SessionManager.onA11yStateChanged()
    }

    // ---- back = stop ----------------------------------------------------------------------

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (runningLocal) {
            brain?.stop()
            toast("Task roka gaya")
            return
        }
        val now = android.os.SystemClock.elapsedRealtime()
        if (SessionManager.isConnected && now - backArmedAt < 1500) {
            SessionManager.sendNackEscape()
            backArmedAt = 0
            return
        }
        if (SessionManager.isConnected) {
            backArmedAt = now
            toast("Press Back again to stop Freefall")
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    // ---- helpers ---------------------------------------------------------------------------

    // log() is also called from socket/capture/brain threads: never touch
    // views off the main thread. Safe even if a view is not initialized yet.
    private fun log(line: String) {
        if (::statusLog.isInitialized && ::statusScroll.isInitialized) {
            statusLog.post {
                runCatching {
                    statusLog.append("\n$line")
                    statusScroll.fullScroll(View.FOCUS_DOWN)
                }
            }
        }
        bubble(line, "sys")
    }

    private fun toast(msg: String) {
        runOnUiThread { runCatching { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() } }
    }
}
