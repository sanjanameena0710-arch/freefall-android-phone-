package org.freefall.android

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import android.app.AlertDialog
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import java.io.File
import java.util.Locale

/**
 * The one screen of the app, in English by design (the voice, not the UI,
 * follows the user's language: the brain transcribes with its configured
 * `stt_language`, and the speech-fallback recognizer below defaults to
 * Hindi).
 *
 * Flow: connect -> grant screen capture -> enable the Freefall accessibility
 * service (and the keyboard for keys) -> hold to talk or type a task.
 */
class MainActivity : ComponentActivity(), SessionManager.Listener,
    FreefallAccessibilityService.Listener {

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
    private lateinit var geminiKey: EditText
    private lateinit var modelSpinner: Spinner
    private lateinit var geminiRow: View
    private lateinit var brainRow: View
    private lateinit var geminiHint: TextView
    private lateinit var advancedBrain: CheckBox
    private lateinit var clearKeyButton: Button
    private lateinit var privacyAck: CheckBox

    private val geminiModels = listOf("gemini-2.5-flash", "gemini-2.5-flash-lite", "gemini-2.0-flash")

    private var gemini: GeminiBrain? = null

    private val prefs by lazy { getSharedPreferences("freefall", Context.MODE_PRIVATE) }

    private val modes = listOf("dry-run", "drive", "guide")
    private val modeLabels = listOf("Dry run (nothing posted)", "Drive (controls the phone)", "Guide (points and draws)")

    private var mic: MicRecorder? = null
    private var speech: SpeechRecognizer? = null
    private var confirmInFlight: String? = null
    private var backArmedAt = 0L

    private val projectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK && result.data != null) {
                ScreenCaptureService.start(this, result.resultCode, result.data!!)
                captureButton.text = getString(R.string.stop_capture)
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
            // Never exit silently on open: show the reason on screen instead.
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
        geminiKey = findViewById(R.id.geminiKey)
        modelSpinner = findViewById(R.id.modelSpinner)
        geminiRow = findViewById(R.id.geminiRow)
        brainRow = findViewById(R.id.brainRow)
        geminiHint = findViewById(R.id.geminiHint)
        advancedBrain = findViewById(R.id.advancedBrain)
        clearKeyButton = findViewById(R.id.clearKeyButton)
        privacyAck = findViewById(R.id.privacyAck)

        modeSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, modeLabels)
            .also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        speechLocale.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            listOf("Hindi (hi-IN)", "English (en-US)", "Auto (hi-IN)"),
        ).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        modelSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, geminiModels)
            .also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        // Same-phone brain (Termux/proot) is the realistic advanced setup;
        // 10.0.2.2 only works inside an emulator.
        brainUrl.setText("ws://127.0.0.1:8765/v1/session")
        geminiKey.setText(KeyVault.load(this))
        advancedBrain.setOnCheckedChangeListener { _, _ -> applyAdvancedVisibility() }
        clearKeyButton.setOnClickListener {
            KeyVault.clear(this)
            geminiKey.text.clear()
            toast("Saved API key delete ho gayi")
            log("Saved Gemini API key is phone se delete kar di gayi")
        }
        applyAdvancedVisibility()

        SessionManager.listener = this
        FreefallAccessibilityService.instance?.listener = this

        val geometry = SessionManager.geometry
        val dm = resources.displayMetrics
        geometry.updateScreen(dm.widthPixels, dm.heightPixels, dm.density)
        // One overlay shared by the executor (draw lines) and the session
        // (detach on disconnect). Guarded: a setup failure must log, never
        // crash-exit on open.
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
            gemini = GeminiBrain(
                executor,
                geometry,
                frameJpeg = { ScreenCaptureService.instance?.lastJpeg },
                foregroundPackage = { FreefallAccessibilityService.instance?.frontmostPackage },
                log = { line -> log(line) },
            )
        } catch (e: Exception) {
            log("setup kharab hua: ${e.message ?: e.javaClass.simpleName}")
        }

        connectButton.setOnClickListener {
            if (!advancedBrain.isChecked) {
                // Local mode: the Gemini brain lives on this phone. Start
                // just saves the key and asks for the one-time permissions.
                requestPermissions()
                val key = geminiKey.text.toString().trim()
                KeyVault.save(this, key)
                if (key.isEmpty()) {
                    toast("Gemini API key daalo pehle (free)")
                    log("Upar Gemini API key wale box mein key daalo: aistudio.google.com/apikey se free key banti hai. Key sirf is phone mein save hoti hai.")
                } else {
                    if (ScreenCaptureService.instance == null) {
                        log("Ab Start screen capture dabao aur permission OK karo - Gemini ko screen dikhegi")
                    }
                    if (FreefallAccessibilityService.instance == null) {
                        log("Accessibility bhi ON karo (Accessibility settings button) - bina uske taps nahi chalenge")
                    }
                    toast("Gemini taiyaar - task likho ya Hold to talk dabao")
                }
                return@setOnClickListener
            }
            if (SessionManager.isConnected) {
                SessionManager.disconnect()
            } else {
                val selected = modes[modeSpinner.selectedItemPosition]
                // The brain refuses session.create without consent on Drive.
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
            gemini?.stop()
            if (SessionManager.isConnected) SessionManager.sendNackEscape()
        }

        sendButton.setOnClickListener {
            val text = taskInput.text.toString().trim()
            if (text.isEmpty()) return@setOnClickListener
            taskInput.text.clear()
            if (SessionManager.isConnected) {
                SessionManager.sendText(text, spoken = false)
            } else if (!advancedBrain.isChecked) {
                runGemini(text)
            } else {
                toast("Connect to the brain first")
            }
        }

        refreshStatusDots()
        log("Gemini mode ready: upar API key daalo (free), Start dabao, Start screen capture dabakar permission do, Accessibility ON karo - phir task likho ya Hold to talk dabao. Sab is phone se hoga, koi server/URL nahi chahiye.")
    }

    override fun onResume() {
        super.onResume()
        runCatching { FreefallAccessibilityService.instance?.listener = this }
        runCatching { refreshStatusDots() }
    }

    override fun onPause() {
        FreefallAccessibilityService.instance?.let { if (it.listener === this) it.listener = null }
        KeyVault.save(this, geminiKey.text.toString().trim())
        super.onPause()
    }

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

    private fun refreshStatusDots() {
        runCatching {
            if (!::a11yButton.isInitialized) return
            val am = getSystemService(ACCESSIBILITY_SERVICE) as AccessibilityManager
            val a11yOn = (am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                ?: emptyList()).any { it.resolveInfo.serviceInfo.packageName == packageName }
            a11yButton.alpha = if (a11yOn) 1f else 0.55f
            imeButton.alpha = if (FreefallIme.isOurImeEnabled(this)) 1f else 0.55f
            captureButton.alpha = if (ScreenCaptureService.instance != null) 1f else 0.55f
        }
    }

    // ---- push to talk --------------------------------------------------------

    /** Local-Gemini UI vs the advanced brain-server UI. */
    private fun applyAdvancedVisibility() {
        val adv = advancedBrain.isChecked
        brainRow.visibility = if (adv) View.VISIBLE else View.GONE
        geminiRow.visibility = if (adv) View.GONE else View.VISIBLE
        geminiHint.visibility = if (adv) View.GONE else View.VISIBLE
        privacyAck.visibility = if (adv) View.GONE else View.VISIBLE
        clearKeyButton.visibility = if (adv) View.GONE else View.VISIBLE
        driveConsent.visibility =
            if (adv && modes[modeSpinner.selectedItemPosition.coerceIn(0, modes.lastIndex)] == "drive") View.VISIBLE else View.GONE
        connectButton.text =
            if (adv) getString(R.string.connect) else getString(R.string.start_gemini)
    }

    /** Run one task on the on-phone Gemini brain. */
    private fun runGemini(task: String) {
        val key = geminiKey.text.toString().trim()
        if (key.isEmpty()) {
            toast("Gemini API key daalo pehle")
            log("Upar key wala box khaali hai - aistudio.google.com/apikey se free key lao aur paste karo")
            return
        }
        KeyVault.save(this, key)
        if (ScreenCaptureService.instance == null) {
            toast("Pehle Start screen capture dabao")
            log("Screen capture ON karo (upar wala button, permission OK) - Gemini bina screen ke kaam nahi karega")
            return
        }
        if (!privacyAck.isChecked) {
            toast("Pehle privacy wala tick-box tick karo")
            log("Privacy: task ke time screen ka screenshot Google Gemini ko jayega. Samajhkar upar wala privacy tick-box tick karo, tabhi task chalega")
            return
        }
        if (FreefallAccessibilityService.instance == null) {
            log("Warning: Accessibility service OFF hai - taps nahi chalenge. Accessibility settings button se ON karo")
        }
        val brain = gemini
        if (brain == null) {
            toast("Setup adhoora hai")
            return
        }
        val model = geminiModels[modelSpinner.selectedItemPosition.coerceIn(0, geminiModels.lastIndex)]
        log("Screenshot Gemini ko bhej raha hoon ($model) - password/bank app khula hai to pehle band karo")
        log("Task ($model): $task")
        brain.runAsync(key, model, task)
    }

    private fun startTalking() {
        if (!advancedBrain.isChecked) {
            // Local Gemini mode: on-device Hindi speech becomes the task.
            recognizeOnce { text -> if (text.isNotEmpty()) runGemini(text) }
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

    // ---- on-device speech fallback ------------------------------------------

    override fun onSpeechFallback() {
        // The brain's STT could not transcribe: recognize on the phone and
        // send the text as spoken (input.text.append with spoken: true).
        recognizeOnce { text -> SessionManager.sendText(text, spoken = true) }
    }

    /** One-shot on-device recognition (Hindi by default) into [onText]. */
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

    // ---- SessionManager.Listener --------------------------------------------

    override fun onLog(line: String) = log(line)

    override fun onConnected(session: String) {
        log("session $session")
        connectButton.text = getString(R.string.disconnect)
        captureButton.alpha = 1f
        refreshStatusDots()
        if (ScreenCaptureService.instance == null) {
            log("grant screen capture so the brain can see the phone")
        }
    }

    override fun onDisconnected(reason: String) {
        log("disconnected: $reason")
        connectButton.text = getString(R.string.connect)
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
        // The brain's own countdown: deny when it runs out.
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
        // The brain's status line: keep it visible at the top of the log.
        if (label.isNotEmpty()) log("status: $label")
    }

    override fun requestFrame() {
        ScreenCaptureService.instance?.sendFrame()
    }

    // ---- FreefallAccessibilityService.Listener -------------------------------

    override fun onFrontmostApp(pkg: String?, label: String?) {
        SessionManager.onA11yStateChanged()
    }

    override fun onFocusChanged(role: String?, title: String?) {
        SessionManager.onA11yStateChanged()
    }

    // ---- back = stop ---------------------------------------------------------

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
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

    // ---- helpers -------------------------------------------------------------

    // log()/toast() are also called from socket/capture threads: never touch
    // views off the main thread (CalledFromWrongThreadException = the app
    // exits straight back to the home screen).
    private fun log(line: String) {
        if (!::statusLog.isInitialized || !::statusScroll.isInitialized) return
        statusLog.post {
            runCatching {
                statusLog.append("\n$line")
                statusScroll.fullScroll(View.FOCUS_DOWN)
            }
        }
    }

    private fun toast(msg: String) {
        runOnUiThread { runCatching { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() } }
    }
}
