package org.freefall.android

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
import android.text.InputType
import android.widget.ImageView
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
import android.text.Editable
import android.text.TextWatcher
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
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
    private lateinit var advancedFields: LinearLayout

    // ---- new UI --------------------------------------------------------------
    private lateinit var panelChat: View
    private lateinit var panelSettings: View
    private lateinit var panelHistory: View
    private lateinit var newChatButton: Button
    private lateinit var panelHome: View
    private lateinit var panelModes: View
    private lateinit var navHome: Button
    private lateinit var navLive: Button
    private lateinit var navHistory: Button
    private lateinit var navModes: Button
    private lateinit var navSettings: Button
    private lateinit var homeOrb: TextView
    private lateinit var homeAgentStatus: TextView
    private lateinit var homeProviderInfo: TextView
    private lateinit var homeInput: EditText
    private lateinit var homeTalkButton: Button
    private lateinit var homeSendButton: Button
    private lateinit var sugg1: TextView
    private lateinit var sugg2: TextView
    private lateinit var sugg3: TextView
    private lateinit var homeCaptureButton: Button
    private lateinit var homeStopButton: Button
    private lateinit var homeModesButton: Button
    private lateinit var homeSettingsButton: Button
    private lateinit var homeModeInfo: TextView
    private lateinit var homeScreenInfo: TextView
    private lateinit var pauseButton: Button
    private lateinit var liveStatusText: TextView
    private lateinit var liveTimer: TextView
    private lateinit var liveStepText: TextView
    private lateinit var livePreview: ImageView
    private lateinit var listeningText: TextView
    private lateinit var showKeyCheck: CheckBox
    private lateinit var maxStepsSpinner: Spinner
    private lateinit var settleSpinner: Spinner
    private lateinit var confirmEachCheck: CheckBox
    private lateinit var screenInfoText: TextView
    private lateinit var historySearch: EditText
    private lateinit var modeCardDrive: View
    private lateinit var modeCardDryRun: View
    private lateinit var modeCardGuide: View
    private lateinit var modeCardBackground: View
    private lateinit var modeStateDrive: TextView
    private lateinit var modeStateDryRun: TextView
    private lateinit var modeStateGuide: TextView
    private lateinit var modeStateBackground: TextView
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
    private lateinit var jarvisToggle: CheckBox
    private lateinit var batteryButton: Button
    private lateinit var memorySummary: TextView
    private lateinit var memoryNoteInput: EditText
    private lateinit var memorySaveButton: Button
    private lateinit var memoryClearButton: Button
    private var jarvisOrb: FloatingOrb? = null
    private var currentTaskText: String = ""
    private var lastStepNum: Int = 0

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

    private var loopStartedAt: Long = 0L
    @Volatile private var lastStepText: String = ""
    @Volatile private var localMode: String = "drive"
    private var currentPanel: String = "home"
    private var historyQuery: String = ""
    private var orbAnimator: ObjectAnimator? = null
    private var lastPreviewBmp: Bitmap? = null
    private var tickerCount: Int = 0
    private var tickerActive: Boolean = false
    private val uiHandler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            if (!runningLocal) {
                tickerActive = false
                return
            }
            runCatching {
                val sec = (System.currentTimeMillis() - loopStartedAt) / 1000
                if (::liveTimer.isInitialized) {
                    liveTimer.text = String.format(Locale.ENGLISH, "%d:%02d", sec / 60, sec % 60)
                }
                if (::liveStepText.isInitialized) liveStepText.text = lastStepText
                tickerCount++
                if (tickerCount % 2 == 0) refreshPreview()
            }
            uiHandler.postDelayed(this, 1000)
        }
    }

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
        var status: String = "",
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
        advancedFields = findViewById(R.id.advancedFields)
        advancedBrain.isChecked = prefs.getBoolean("advanced_brain", false)
        brainRow = findViewById(R.id.brainRow)

        panelChat = findViewById(R.id.panelChat)
        panelSettings = findViewById(R.id.panelSettings)
        panelHistory = findViewById(R.id.panelHistory)
        newChatButton = findViewById(R.id.newChatButton)
        panelHome = findViewById(R.id.panelHome)
        panelModes = findViewById(R.id.panelModes)
        navHome = findViewById(R.id.navHome)
        navLive = findViewById(R.id.navLive)
        navHistory = findViewById(R.id.navHistory)
        navModes = findViewById(R.id.navModes)
        navSettings = findViewById(R.id.navSettings)
        homeOrb = findViewById(R.id.homeOrb)
        homeAgentStatus = findViewById(R.id.homeAgentStatus)
        homeProviderInfo = findViewById(R.id.homeProviderInfo)
        homeInput = findViewById(R.id.homeInput)
        homeTalkButton = findViewById(R.id.homeTalkButton)
        homeSendButton = findViewById(R.id.homeSendButton)
        sugg1 = findViewById(R.id.sugg1)
        sugg2 = findViewById(R.id.sugg2)
        sugg3 = findViewById(R.id.sugg3)
        homeCaptureButton = findViewById(R.id.homeCaptureButton)
        homeStopButton = findViewById(R.id.homeStopButton)
        homeModesButton = findViewById(R.id.homeModesButton)
        homeSettingsButton = findViewById(R.id.homeSettingsButton)
        homeModeInfo = findViewById(R.id.homeModeInfo)
        homeScreenInfo = findViewById(R.id.homeScreenInfo)
        pauseButton = findViewById(R.id.pauseButton)
        liveStatusText = findViewById(R.id.liveStatusText)
        liveTimer = findViewById(R.id.liveTimer)
        liveStepText = findViewById(R.id.liveStepText)
        livePreview = findViewById(R.id.livePreview)
        listeningText = findViewById(R.id.listeningText)
        showKeyCheck = findViewById(R.id.showKeyCheck)
        maxStepsSpinner = findViewById(R.id.maxStepsSpinner)
        settleSpinner = findViewById(R.id.settleSpinner)
        confirmEachCheck = findViewById(R.id.confirmEachCheck)
        screenInfoText = findViewById(R.id.screenInfoText)
        historySearch = findViewById(R.id.historySearch)
        modeCardDrive = findViewById(R.id.modeCardDrive)
        modeCardDryRun = findViewById(R.id.modeCardDryRun)
        modeCardGuide = findViewById(R.id.modeCardGuide)
        modeCardBackground = findViewById(R.id.modeCardBackground)
        modeStateDrive = findViewById(R.id.modeStateDrive)
        modeStateDryRun = findViewById(R.id.modeStateDryRun)
        modeStateGuide = findViewById(R.id.modeStateGuide)
        modeStateBackground = findViewById(R.id.modeStateBackground)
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
        privacyAck.isChecked = prefs.getBoolean("privacy_ack", false)
        jarvisToggle = findViewById(R.id.jarvisToggle)
        memorySummary = findViewById(R.id.memorySummary)
        memoryNoteInput = findViewById(R.id.memoryNoteInput)
        memorySaveButton = findViewById(R.id.memorySaveButton)
        memoryClearButton = findViewById(R.id.memoryClearButton)
        batteryButton = findViewById(R.id.batteryButton)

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
        runCatching { MemoryStore.init(this) }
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

        // ---- agent behaviour (steps / settle / confirm / show-key) ----
        maxStepsSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_item,
            listOf("10 steps", "20 steps", "30 steps", "50 steps"),
        ).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        settleSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_item,
            listOf("0.4 second", "0.7 second", "1.2 second"),
        ).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        maxStepsSpinner.setSelection(
            when (prefs.getInt("max_steps", 30)) { 10 -> 0; 20 -> 1; 50 -> 3; else -> 2 },
        )
        settleSpinner.setSelection(
            when (prefs.getInt("settle_ms", 700)) { 400 -> 0; 1200 -> 2; else -> 1 },
        )
        maxStepsSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                val v = listOf(10, 20, 30, 50)[position.coerceIn(0, 3)]
                prefs.edit().putInt("max_steps", v).apply()
                this@MainActivity.brain?.maxSteps = v
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }
        settleSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                val v = listOf(400, 700, 1200)[position.coerceIn(0, 2)]
                prefs.edit().putInt("settle_ms", v).apply()
                this@MainActivity.brain?.settleMs = v.toLong()
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }
        confirmEachCheck.isChecked = prefs.getBoolean("confirm_each", false)
        confirmEachCheck.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean("confirm_each", checked).apply()
            if (checked) {
                log("Safe mode ON: ab har action se pehle tumhara Approve/Deny aayega")
            }
        }
        showKeyCheck.setOnCheckedChangeListener { _, checked -> toggleKeyVisibility(checked) }
        jarvisToggle.isChecked = prefs.getBoolean("jarvis_orb", false)
        jarvisToggle.setOnCheckedChangeListener { _, checked -> setJarvisEnabled(checked, fromUser = true) }
        if (jarvisToggle.isChecked) setJarvisEnabled(true, fromUser = false)
        memorySaveButton.setOnClickListener {
            val t = memoryNoteInput.text.toString().trim()
            if (t.isNotEmpty()) {
                MemoryStore.addNote(t)
                memoryNoteInput.text.clear()
                toast("Memory me save ho gaya")
                refreshMemorySummary()
            }
        }
        memoryClearButton.setOnClickListener {
            MemoryStore.clearAll()
            refreshMemorySummary()
            toast("Memory saaf ho gayi")
        }
        refreshMemorySummary()

        advancedBrain.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean("advanced_brain", checked).apply()
            if (!checked && SessionManager.session != null) {
                // Back to local mode: close the brain socket so it cannot
                // keep failing/reconnecting behind the local provider flow.
                SessionManager.disconnect("local mode wapas chalu")
            }
            applyAdvancedVisibility()
        }
        privacyAck.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean("privacy_ack", checked).apply()
        }

        // ---- navigation ----
        navHome.setOnClickListener { showPanel("home") }
        navLive.setOnClickListener { showPanel("live") }
        navHistory.setOnClickListener { showPanel("history") }
        navModes.setOnClickListener { showPanel("modes") }
        navSettings.setOnClickListener { showPanel("settings") }
        homeSendButton.setOnClickListener {
            val text = homeInput.text.toString().trim()
            if (text.isNotEmpty()) {
                homeInput.text.clear()
                showPanel("live")
                sendTask(text, spoken = false)
            }
        }
        homeTalkButton.setOnClickListener {
            if (advancedBrain.isChecked) {
                showPanel("live")
                toast("Advanced mode me Live panel se Hold to talk dabao")
            } else {
                showPanel("live")
                startTalking()
            }
        }
        sugg1.setOnClickListener { homeInput.setText("YouTube kholo aur gana chalao") }
        sugg2.setOnClickListener { homeInput.setText("Gallery me aakhri photo dikhao") }
        sugg3.setOnClickListener { homeInput.setText("Chrome kholo aur news padho") }
        homeCaptureButton.setOnClickListener { toggleCapture() }
        homeStopButton.setOnClickListener { stopAll() }
        homeModesButton.setOnClickListener { showPanel("modes") }
        homeSettingsButton.setOnClickListener { showPanel("settings") }
        homeModeInfo.setOnClickListener { showPanel("modes") }
        pauseButton.setOnClickListener { togglePause() }
        localMode = prefs.getString("local_mode", "drive") ?: "drive"
        modeCardDrive.setOnClickListener { setLocalMode("drive") }
        modeCardDryRun.setOnClickListener { setLocalMode("dry-run") }
        modeCardGuide.setOnClickListener { setLocalMode("guide") }
        modeCardBackground.setOnClickListener { setLocalMode("background") }
        refreshModeCards()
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

        historySearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                historyQuery = s?.toString()?.trim()?.lowercase() ?: ""
                refreshHistory()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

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
                a11yContext = { buildA11yContext(geometry) },
                memoryContext = { MemoryStore.brainContext() },
                appsContext = { MemoryStore.appsPromptLine(this@MainActivity) },
                refreshGeometry = { refreshGeometryNow() },
                log = { line -> log(line) },
                onSay = { say -> addAiBubble(say) },
                onFinished = { status -> onBrainFinished(status) },
                onStep = { step, line -> lastStepNum = step; lastStepText = "Step $step: $line" },
                confirmAction = { line ->
                    if (::confirmEachCheck.isInitialized && confirmEachCheck.isChecked) {
                        confirmActionDialog(line)
                    } else {
                        true
                    }
                },
            )
            applyBehaviourPrefs()
        } catch (e: Exception) {
            log("setup kharab hua: ${e.message ?: e.javaClass.simpleName}")
        }

        connectButton.setOnClickListener {
            if (SessionManager.isConnected) {
                SessionManager.disconnect()
            } else {
                if (!advancedBrain.isChecked) {
                    toast("Local mode me Connect ki jarurat nahi hai")
                    notice("Ye Connect button sirf Advanced brain-server mode ke liye hai. Local AI ke liye upar provider card me key daal kar seedha task Send karo.")
                    return@setOnClickListener
                }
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

        captureButton.setOnClickListener { toggleCapture() }

        a11yButton.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        batteryButton.setOnClickListener {
            // OEM battery killers switch accessibility off when Freefall
            // is backgrounded; excluding Freefall from battery
            // optimisation (and allowing autostart) is the reliable cure.
            val granted = runCatching {
                startActivity(
                    Intent(
                        android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:$packageName"),
                    )
                )
                true
            }.getOrDefault(false)
            if (!granted) {
                runCatching {
                    startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                }
            }
            log("Battery setting khula hai - Freefall ko 'No restrictions' / 'Don't optimize' par rakho, warna phone accessibility band kar deta hai")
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

        stopButton.setOnClickListener { stopAll() }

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
        showPanel("home")
        refreshStatusDots()
        updateAgentUi()
        log("Ready: ${currentProviderDef().label} / ${resolveModelNameSafe()} \u00b7 mode $localMode \u00b7 privacy ${if (privacyAck.isChecked) "tick hai" else "tick NAHI hai (Settings me tick karo)"} \u00b7 local mode me 'Not connected' normal hai")
    }

    override fun onDestroy() {
        jarvisOrb?.stop()
        jarvisOrb = null
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        runCatching { FreefallAccessibilityService.instance?.listener = this }
        runCatching { refreshStatusDots() }
        runCatching {
            if (prefs.getBoolean("jarvis_orb", false)) setJarvisEnabled(true, fromUser = false)
        }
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
        val canon = if (name == "chat") "live" else name
        currentPanel = canon
        panelHome.visibility = if (canon == "home") View.VISIBLE else View.GONE
        panelChat.visibility = if (canon == "live") View.VISIBLE else View.GONE
        panelSettings.visibility = if (canon == "settings") View.VISIBLE else View.GONE
        panelHistory.visibility = if (canon == "history") View.VISIBLE else View.GONE
        panelModes.visibility = if (canon == "modes") View.VISIBLE else View.GONE
        runCatching {
            fun navColor(active: Boolean) = Color.parseColor(if (active) "#60A5FA" else "#94A3B8")
            navHome.setTextColor(navColor(canon == "home"))
            navLive.setTextColor(navColor(canon == "live"))
            navHistory.setTextColor(navColor(canon == "history"))
            navModes.setTextColor(navColor(canon == "modes"))
            navSettings.setTextColor(navColor(canon == "settings"))
        }
        if (canon == "history") refreshHistory()
        updateAgentUi()
    }

    private fun refreshStatusDots() {
        runCatching {
            if (!::a11yButton.isInitialized) return
            val am = getSystemService(ACCESSIBILITY_SERVICE) as AccessibilityManager
            val a11yEnabled = (am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                ?: emptyList()).any { it.resolveInfo.serviceInfo.packageName == packageName }
            // Truthful state: enabled in Settings AND actually running.
            // (OEM battery killers often leave it "enabled" but dead, or
            // switch it off entirely when Freefall is backgrounded.)
            val a11yOn = a11yEnabled && FreefallAccessibilityService.instance != null
            // Action buttons stay fully opaque: dimming the very button
            // you must tap (Start capture) looked like it was disabled.
            // The ON/OFF chips and the capture button text carry state.
            if (::captureButton.isInitialized) {
                captureButton.text = if (ScreenCaptureService.instance != null) {
                    getString(R.string.stop_capture)
                } else {
                    getString(R.string.start_capture)
                }
            }
            if (::chipCapture.isInitialized) {
                val on = ScreenCaptureService.instance != null
                chipCapture.text = if (on) "Capture ON" else "Capture OFF"
                chipCapture.setTextColor(Color.parseColor(if (on) "#4ADE80" else "#F87171"))
            }
            if (::chipA11y.isInitialized) {
                chipA11y.text = if (a11yOn) "Accessibility ON" else "Accessibility OFF"
                chipA11y.setTextColor(Color.parseColor(if (a11yOn) "#4ADE80" else "#F87171"))
            }
            if (::homeCaptureButton.isInitialized) {
                homeCaptureButton.text = if (ScreenCaptureService.instance != null) {
                    getString(R.string.stop_capture)
                } else {
                    getString(R.string.start_capture)
                }
            }
            if (::homeScreenInfo.isInitialized) homeScreenInfo.text = screenInfoString()
            if (::screenInfoText.isInitialized) screenInfoText.text = screenInfoString()
        }
    }

    /** Local-provider UI vs the advanced brain-server UI. */
    private fun applyAdvancedVisibility() {
        if (!::advancedBrain.isInitialized) return
        val adv = advancedBrain.isChecked
        if (::advancedFields.isInitialized) advancedFields.visibility = if (adv) View.VISIBLE else View.GONE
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
                // Side margins so bubbles never touch the screen edges
                // (single-letter user bubbles were clipped at the right).
                if (who == "user") {
                    lp.gravity = Gravity.END
                    lp.setMargins(dp(56), dp(6), dp(12), dp(6))
                } else {
                    lp.gravity = Gravity.START
                    lp.setMargins(dp(12), dp(6), dp(56), dp(6))
                }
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
                    status = o.optString("status", ""),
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
                                .put("status", s.status)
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
                    val base = chats.filter { it.messages.any { m -> m.who == "user" } }
                    val filtered = if (historyQuery.isEmpty()) base else base.filter { s ->
                        s.title.lowercase().contains(historyQuery) ||
                            s.messages.any { it.text.lowercase().contains(historyQuery) }
                    }
                    filtered.sortedByDescending { it.created }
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
                        val st = when (s.status) {
                            "done" -> "✅ Ho gaya"
                            "failed" -> "❌ Fail hua"
                            "stopped" -> "⏹ Roka gaya"
                            "running" -> "▶ Chal raha hai"
                            "ask" -> "💬 Jawab chahiye"
                            "max" -> "⏸ Adhoora (steps khatam)"
                            else -> "Chat"
                        }
                        text = "${s.title} • $st\n${fmt.format(Date(s.created))} • ${s.provider} • ${s.messages.size} messages"
                        setTextColor(Color.parseColor("#F8FAFC"))
                        textSize = 13f
                        val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                        layoutParams = lp
                    }
                    val del = Button(this).apply {
                        text = "Delete"
                        setAllCaps(false)
                        background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_button_neutral)
                        setTextColor(Color.parseColor("#FCA5A5"))
                        setOnClickListener { deleteChat(s.id) }
                    }
                    val retry = Button(this).apply {
                        text = "Retry"
                        setAllCaps(false)
                        textSize = 11f
                        background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_button_neutral)
                        setTextColor(Color.parseColor("#93C5FD"))
                        setOnClickListener {
                            val lastUser = synchronized(chatLock) {
                                chats.firstOrNull { it.id == s.id }?.messages?.lastOrNull { it.who == "user" }?.text
                            }
                            openChat(s.id)
                            if (lastUser.isNullOrBlank()) {
                                bubble("Is chat me retry ke liye koi task text nahi mila", "sys")
                            } else {
                                sendTask(lastUser, spoken = false)
                            }
                        }
                    }
                    row.addView(title)
                    row.addView(retry)
                    row.addView(del)
                    row.setOnClickListener { openChat(s.id) }
                    historyContainer.addView(row)
                }
            }
        }
    }

    // ---- v0.4 engine helpers ---------------------------------------------------

    /** Accessibility element list for the prompt: role + label + centre
     *  coordinates (0..1000), so the model taps real elements, not guesses. */
    private fun buildA11yContext(geometry: FrameGeometry): String {
        return runCatching {
            val svc = FreefallAccessibilityService.instance ?: return@runCatching ""
            val fw = geometry.frameW.takeIf { it > 0 } ?: return@runCatching ""
            val fh = geometry.frameH.takeIf { it > 0 } ?: return@runCatching ""
            val els = svc.queryElements(fw, fh, geometry.screenW.takeIf { it > 0 } ?: fw)
            val interesting = setOf("button", "field", "checkbox", "switch", "radio", "tab", "image")
            val lines = els.filter { e ->
                val role = e["role"]?.toString() ?: ""
                val title = (e["title"] ?: e["label"] ?: e["value"])?.toString() ?: ""
                role in interesting && title.isNotBlank()
            }.take(35).map { e ->
                val cx = (((e["x"] as? Number)?.toInt() ?: 0) +
                    ((e["w"] as? Number)?.toInt() ?: 0) / 2) * 1000 / fw
                val cy = (((e["y"] as? Number)?.toInt() ?: 0) +
                    ((e["h"] as? Number)?.toInt() ?: 0) / 2) * 1000 / fh
                val role = e["role"]?.toString() ?: "el"
                val title = (e["title"] ?: e["label"] ?: e["value"])?.toString()
                    ?.replace("\"", "'")?.replace("\n", " ") ?: ""
                val extra = e["value"]?.toString()
                    ?.let { " text='" + it.replace("'", "") + "'" } ?: ""
                "- $role \"$title\" @ (${cx.coerceIn(0, 1000)},${cy.coerceIn(0, 1000)})$extra"
            }
            if (lines.isEmpty()) "" else "Screen elements (accessibility se, center 0..1000):\n" + lines.joinToString("\n")
        }.getOrDefault("")
    }

    private fun refreshGeometryNow() {
        runCatching {
            val dm = resources.displayMetrics
            SessionManager.geometry.updateScreen(dm.widthPixels, dm.heightPixels, dm.density)
        }
    }

    private fun screenInfoString(): String {
        val dm = resources.displayMetrics
        val g = SessionManager.geometry
        val frame = if (g.frameW > 0) "${g.frameW}×${g.frameH}" else "frame nahi mila (capture ON karo)"
        return "Screen: ${dm.widthPixels}×${dm.heightPixels} • density ${dm.density} • Frame: $frame"
    }

    private fun updateAgentUi() {
        runCatching {
            val prov = currentProviderDef()
            val model = resolveModelNameSafe()
            val captureOn = ScreenCaptureService.instance != null
            val pausedNow = brain?.isPaused() == true
            val state = when {
                runningLocal && pausedNow -> "Paused"
                runningLocal -> "Working…"
                SessionManager.isConnected -> "Online (brain server)"
                else -> "Idle"
            }
            if (::homeAgentStatus.isInitialized) {
                homeAgentStatus.text = "$state • ${prov.label} • Capture ${if (captureOn) "ON" else "OFF"}"
            }
            if (::homeProviderInfo.isInitialized) {
                homeProviderInfo.text = "${prov.label} • $model • Mode: ${localModeLabel()}"
            }
            if (::homeModeInfo.isInitialized) {
                homeModeInfo.text = "Mode: ${localModeLabel()} — badalne ke liye tap karo"
            }
            if (::liveStatusText.isInitialized) {
                liveStatusText.text = when {
                    runningLocal && pausedNow -> "⏸ Live paused hai (Resume dabao)"
                    runningLocal -> "▶ Live chal raha hai"
                    SessionManager.isConnected -> "Live: brain server connected hai"
                    else -> getString(R.string.live_idle)
                }
            }
            if (::pauseButton.isInitialized) {
                pauseButton.text = if (pausedNow) "Resume" else "Pause"
            }
            if (::livePreview.isInitialized) {
                livePreview.visibility = if (captureOn) View.VISIBLE else View.GONE
            }
        }
    }

    private fun effectiveExecMode(): String = if (localMode == "background") "drive" else localMode

    private fun localModeLabel(): String = when (localMode) {
        "dry-run" -> "Dry-Run"
        "guide" -> "Guide"
        "background" -> "Background (Drive jaisa)"
        else -> "Drive"
    }

    private fun setModeCard(card: View, state: TextView, on: Boolean) {
        card.background = ContextCompat.getDrawable(
            this, if (on) R.drawable.bg_mode_selected else R.drawable.bg_card,
        )
        state.text = if (on) "Abhi chalu hai ✅" else "Tap karke chalu karo"
        state.setTextColor(Color.parseColor(if (on) "#4ADE80" else "#94A3B8"))
    }

    private fun refreshModeCards() {
        runCatching {
            if (!::modeCardDrive.isInitialized) return
            setModeCard(modeCardDrive, modeStateDrive, localMode == "drive")
            setModeCard(modeCardDryRun, modeStateDryRun, localMode == "dry-run")
            setModeCard(modeCardGuide, modeStateGuide, localMode == "guide")
            setModeCard(modeCardBackground, modeStateBackground, localMode == "background")
        }
    }

    private fun setLocalMode(mode: String) {
        localMode = mode
        prefs.edit().putString("local_mode", mode).apply()
        val idx = when (effectiveExecMode()) {
            "dry-run" -> 0
            "guide" -> 2
            else -> 1
        }
        runCatching { if (::modeSpinner.isInitialized) modeSpinner.setSelection(idx) }
        SessionManager.mode = effectiveExecMode()
        refreshModeCards()
        updateAgentUi()
        toast("Mode: ${localModeLabel()} — agle task se lagu hoga")
        log("Mode badla: ${localModeLabel()} (agle task se lagu hoga)")
    }

    private fun toggleCapture() {
        if (ScreenCaptureService.instance != null) {
            ScreenCaptureService.stop(this)
            if (::captureButton.isInitialized) captureButton.text = getString(R.string.start_capture)
            log("Screen capture band kar diya")
        } else {
            val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projectionLauncher.launch(mpm.createScreenCaptureIntent())
        }
        refreshStatusDots()
        updateAgentUi()
    }

    private fun stopAll() {
        brain?.stop()
        runCatching { speech?.destroy() }
        speech = null
        runCatching { if (::listeningText.isInitialized) listeningText.visibility = View.GONE }
        if (SessionManager.isConnected) SessionManager.sendNackEscape()
        updateAgentUi()
    }

    private fun onJarvisNote(text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        brain?.postUserNote(t)
        MemoryStore.addNote("Beech task me user ne kaha: $t")
        notice("📩 Jarvis note AI ko bhej diya hai: $t")
        refreshMemorySummary()
    }

    private fun refreshMemorySummary() {
        runCatching {
            if (::memorySummary.isInitialized) {
                memorySummary.text = MemoryStore.summaryForUi()
            }
        }
    }

    private fun setJarvisEnabled(on: Boolean, fromUser: Boolean) {
        if (on) {
            prefs.edit().putBoolean("jarvis_orb", true).apply()
            if (!android.provider.Settings.canDrawOverlays(this)) {
                prefs.edit().putBoolean("jarvis_orb", false).apply()
                runCatching { if (::jarvisToggle.isInitialized) jarvisToggle.isChecked = false }
                if (fromUser) {
                    toast("Jarvis side icon ke liye pehle floating window (Draw over other apps) permission do, phir toggle ON karo")
                    runCatching {
                        startActivity(
                            Intent(
                                android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:$packageName"),
                            )
                        )
                    }
                }
                return
            }
            if (jarvisOrb == null) {
                jarvisOrb = FloatingOrb(
                    this,
                    stepText = { lastStepText },
                    pausedNow = { brain?.isPaused() == true },
                    onTogglePause = { togglePause() },
                    onStop = { stopAll() },
                    onNote = { text -> onJarvisNote(text) },
                    onMic = { recognizeOnce { txt -> onJarvisNote(txt) } },
                ).also { it.start() }
            }
        } else {
            prefs.edit().putBoolean("jarvis_orb", false).apply()
            jarvisOrb?.stop()
            jarvisOrb = null
        }
    }

    private fun togglePause() {
        val b = brain ?: return
        if (!runningLocal) {
            toast("Abhi koi task nahi chal raha")
            return
        }
        if (b.isPaused()) {
            b.resume()
            notice("▶ Task wapas shuru (Resume)")
        } else {
            b.pause()
            notice("⏸ Task pause hai — Resume dabane tak AI nahi chalega")
        }
        updateAgentUi()
    }

    /** Blocking confirmation for safe-mode: shows a dialog on the UI
     *  thread and waits (background loop thread) for the user's tap. */
    private fun confirmActionDialog(line: String): Boolean {
        val latch = CountDownLatch(1)
        val result = AtomicBoolean(false)
        runOnUiThread {
            runCatching {
                AlertDialog.Builder(this)
                    .setTitle("Ye action karun?")
                    .setMessage(
                        "$line" +
                            (if (line == "press home") "\n\nYe phone ko Home screen par le jayega." else "") +
                            "\n\nApprove = haan chalao. Deny = skip karo."
                    )
                    .setPositiveButton("Approve") { _, _ ->
                        result.set(true)
                        latch.countDown()
                    }
                    .setNegativeButton("Deny") { _, _ ->
                        result.set(false)
                        latch.countDown()
                    }
                    .setOnCancelListener {
                        result.set(false)
                        latch.countDown()
                    }
                    .show()
            }.onFailure {
                result.set(false)
                latch.countDown()
            }
        }
        val finished = latch.await(90, java.util.concurrent.TimeUnit.SECONDS)
        return finished && result.get()
    }

    private fun toggleKeyVisibility(show: Boolean) {
        runCatching {
            if (!::providerKey.isInitialized) return
            val sel = providerKey.selectionEnd
            providerKey.inputType = if (show) {
                InputType.TYPE_CLASS_TEXT
            } else {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            providerKey.setSelection(sel.coerceAtMost(providerKey.text?.length ?: 0))
        }
    }

    private fun applyBehaviourPrefs() {
        val ms = prefs.getInt("max_steps", 30)
        val settle = prefs.getInt("settle_ms", 700).toLong()
        brain?.let {
            it.maxSteps = ms
            it.settleMs = settle
        }
    }

    private fun onBrainFinished(status: String) {
        runningLocal = false
        val finishMsg = when {
            status.startsWith("done") -> "✅ Task ho gaya"
            status == "stopped" -> "⏹ Task roka gaya"
            status == "max" -> "⚠️ Steps khatam ho gaye \u2014 kaam adha reh sakta hai. Task box me likho kya bacha hai, phir Send dabao"
            status == "screen_black" -> "📵 Screen kaali mili \u2014 phone so gaya tha ya capture atak gaya. Phone jagao (power button), capture ON rakho, phir task dobara bhejo"
            status == "capture_off" -> "📷 Screen capture band ho gaya tha \u2014 Start screen capture dabao (Home/Settings), permission OK karo, phir task dobara bhejo"
            status == "a11y_off" -> "♿ Accessibility band ho gaya tha \u2014 chip tap karke wapas ON karo. Baar-baar band ho to Settings me Battery wala button dabao, phir task dobara bhejo"
            else -> "Task khatam ($status) \u2014 poori detail debug log me hai"
        }
        notice(finishMsg)
        runCatching { MemoryStore.recordTask(currentTaskText, status, lastStepNum) }
        refreshMemorySummary()
        synchronized(chatLock) {
            chats.firstOrNull { it.id == currentChatId }?.status = status
        }
        saveChats()
        runOnUiThread {
            runCatching {
                if (::liveTimer.isInitialized) liveTimer.text = ""
                if (::liveStepText.isInitialized) liveStepText.text = ""
                if (::listeningText.isInitialized) listeningText.visibility = View.GONE
            }
            stopOrb()
            updateAgentUi()
            refreshHistory()
            refreshStatusDots()
        }
    }

    private fun startOrb() {
        runCatching {
            if (!::homeOrb.isInitialized || orbAnimator != null) return
            orbAnimator = ObjectAnimator.ofFloat(homeOrb, "alpha", 1f, 0.6f).apply {
                duration = 700
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                start()
            }
        }
    }

    private fun stopOrb() {
        runCatching {
            orbAnimator?.cancel()
            orbAnimator = null
            if (::homeOrb.isInitialized) homeOrb.alpha = 1f
        }
    }

    private fun refreshPreview() {
        runCatching {
            if (!::livePreview.isInitialized) return
            val bytes = ScreenCaptureService.instance?.lastJpeg ?: return
            val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return
            val old = lastPreviewBmp
            livePreview.setImageBitmap(bmp)
            lastPreviewBmp = bmp
            old?.recycle()
        }
    }

    // ---- task flow ---------------------------------------------------------------

    private fun sendTask(text: String, spoken: Boolean) {
        val t = text.trim()
        if (t.isEmpty()) return
        if (!advancedBrain.isChecked && !SessionManager.isConnected && runningLocal) {
            // Task chal raha hai: naya task baad me. Ye text beech me
            // AI ko note ke roop me bhej do (Jarvis style correction) -
            // wo agle step se iska dhyaan rakhega.
            addUserBubble(t)
            brain?.postUserNote(t)
            MemoryStore.addNote("Beech task me user ne kaha: $t")
            notice("📩 Note AI ko bhej diya hai — wo agle step me iska dhyaan rakhega. ROKNA hai to Stop dabao")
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
        toast("Advanced mode ON hai — pehle Settings check karo")
        notice("Advanced (brain-server) mode ON hai, isliye local AI task nahi chalega. Local AI chahiye to Settings me 'Brain server use karna hai' wala tick HATA do. Brain-server hi chahiye to Settings me Connect dabao.")
    }

    private fun runBrain(task: String) {
        val def = currentProviderDef()
        val key = providerKey.text.toString().trim()
        KeyVault.save(this, def.id, key)
        saveCustomPrefs()

        if (!privacyAck.isChecked) {
            toast("Pehle privacy wala tick-box tick karo")
            notice("Privacy wala tick tick NAHI hai: task ke time screen ka screenshot ${def.label} ko jayega. Settings khul gaya hai \u2014 provider card me Privacy wala tick tick karke dobara Send dabao.")
            showPanel("settings")
            return
        }
        if (def.id == "custom") {
            if (customBaseUrl.text.toString().trim().isEmpty()) {
                toast("Pehle Base URL likho (Settings)")
                notice("Custom provider: Base URL khaali hai. Settings me jaise https://api.openrouter.ai/api/v1 likho")
                showPanel("settings")
                return
            }
            if (customModel.text.toString().trim().isEmpty()) {
                toast("Pehle model naam likho (Settings)")
                notice("Custom provider: model naam khaali hai (jaise deepseek/deepseek-chat)")
                showPanel("settings")
                return
            }
        } else if (key.isEmpty()) {
            toast("Pehle ${def.label} ki API key daalo")
            notice("Settings me ${def.label} ki API key daalo. ${def.hint}")
            showPanel("settings")
            return
        }

        if (ScreenCaptureService.instance == null) {
            toast("Pehle screen capture ON karo")
            notice("Screen capture OFF hai: Settings me Start screen capture dabao aur permission OK karo \u2014 AI ko bina screen ke kaam nahi hoga")
            showPanel("settings")
            return
        }
        if (FreefallAccessibilityService.instance == null) {
            notice("Warning: Accessibility OFF hai — tap nahi chalenge (app kholna/batana chalega). Upar Accessibility chip tap karke ON karo, phir task bhejo. Baar-baar band ho to Settings me Battery wala button dabao")
        }
        val loop = brain
        if (loop == null) {
            toast("Setup adhoora hai")
            return
        }
        val model = resolveModel(def)
        val base = resolveBaseUrl(def)
        applyBehaviourPrefs()
        synchronized(chatLock) { ensureChat().status = "running" }
        saveChats()
        runningLocal = true
        loopStartedAt = System.currentTimeMillis()
        lastStepText = "Shuru ho raha hai…"
        tickerCount = 0
        if (!tickerActive) {
            tickerActive = true
            uiHandler.post(ticker)
        }
        startOrb()
        updateAgentUi()
        log("Screenshot ${def.label} ko bhej raha hoon ($model) - password/bank app khula hai to pehle band karo")
        log("Task (${def.label} / $model): $task")
        currentTaskText = task
        lastStepNum = 0
        loop.runAsync(aiProvider(def.id), key, base, model, task, mode = effectiveExecMode())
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
            requestPermissions()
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
        runCatching {
            listeningText.visibility = View.VISIBLE
            listeningText.text = "🎤 Sun raha hoon… bolo"
        }
        val locale = when (speechLocale.selectedItemPosition) {
            1 -> Locale.US
            else -> Locale("hi", "IN")
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            log("speech fallback: no recognizer on this device")
            return
        }
        try {
        speech?.destroy()
        speech = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onResults(results: Bundle?) {
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()?.trim()
                    runCatching { listeningText.visibility = View.GONE }
                    if (!text.isNullOrEmpty()) onText(text)
                    else log("kuch sunai nahi diya - dobara try karo")
                }

                override fun onError(error: Int) {
                    runCatching { listeningText.visibility = View.GONE }
                    log("speech fallback failed ($error) - mic permission Settings se do aur dobara try karo")
                }

                override fun onReadyForSpeech(params: Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit
                override fun onPartialResults(partialResults: Bundle?) {
                    val t = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                    runCatching {
                        if (!t.isNullOrBlank()) {
                            listeningText.visibility = View.VISIBLE
                            listeningText.text = "🎤 $t…"
                        }
                    }
                }
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })
            startListening(
                Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(
                        RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                        RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
                    )
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, locale.toLanguageTag())
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                },
            )
        } } catch (e: Exception) {
            log("Mic shuru nahi hua: ${e.message ?: e.javaClass.simpleName} — microphone permission Settings se do, phir Bolo dabao")
            runCatching { listeningText.visibility = View.GONE }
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
            stopAll()
            toast("Task roka gaya")
            return
        }
        if (currentPanel == "settings" || currentPanel == "history" || currentPanel == "modes") {
            showPanel("home")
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
    /** Debug log only. Never creates a chat bubble (technical lines
     *  like "disconnected: ..." flooded the Live timeline before). */
    private fun log(line: String) {
        if (::statusLog.isInitialized && ::statusScroll.isInitialized) {
            statusLog.post {
                runCatching {
                    statusLog.append("\n$line")
                    statusScroll.fullScroll(View.FOCUS_DOWN)
                }
            }
        }
    }

    /** User-facing message: debug log AND a system bubble in the chat. */
    private fun notice(line: String) {
        log(line)
        bubble(line, "sys")
    }

    private fun toast(msg: String) {
        runOnUiThread { runCatching { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() } }
    }
}
