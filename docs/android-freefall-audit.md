# Freefall Android — parity audit (v0.4.0)

Status key: **Implemented** · **Partial** (works with Android limitations) ·
**Not implemented** · **Runtime required** (needs device testing).

Reference behaviour (desktop Freefall): voice/text → continuous screen
observation → decision model → planner → safety gate → executor →
fresh observation → next action. The Android loop in `BrainLoop.kt`
follows the same shape with one model call per step.

## P0 — Core AI brain

| ID | Status | Note |
|---|---|---|
| B01 Decision model | Partial | Single model decides done/ask/next per step; no separate decision+planner models. Done-claim after 0 actions is re-verified once. |
| B02 Planner/executor sync | Implemented | One worker thread, strictly sequential steps; Pause/Stop/confirm gates between steps. |
| B03 Streaming | Partial | One JSON action per call (no token streaming); invalid JSON retries as `parse_error` (max 3). |
| B04 Correct screen context | Implemented | Fresh screenshot + foreground package + accessibility element list in every prompt. |
| B05 Stale screenshot | Implemented | Capture timestamp (`lastJpegAtMs`); loop waits for a new encode before every call. |
| B06 Completion detection | Partial | Model verifies on the screenshot it was sent; zero-action "done" is challenged once. No independent verifier model. |
| B07 Multi-step continuation | Implemented | Loop continues until done/ask/stop/max-steps (configurable 10/20/30/50). |
| B08 Parsing failure | Partial | Fence/brace-tolerant JSON parsing + retry; executor exceptions become errors the model sees, never crashes. |
| B09 Hallucinated actions | Partial | Coords clamped 0..1000, real a11y element centres supplied, duplicate suppression, screen-change verification note. Model can still err — Stop/confirm mode exist. |
| B10 Decision timeout | Partial | OkHttp 30s connect / 90s read; failures retry then stop safely. |

## P1 — Screen observation & control

| ID | Status | Note |
|---|---|---|
| B11 Capture disconnect | Partial | Heartbeat + on-demand fresh frame; stop is logged. Auto-restart of MediaProjection requires user re-grant (Android rule). |
| B12 Frame delay | Implemented | Fresh-frame wait per step (see B05). |
| B13 Rotation | Partial | Geometry refreshed from current display metrics every step. The virtual display size is fixed at capture start (Android limitation). |
| B14 Resolutions | Implemented | Frame↔screen scaling uses actual frame/screen sizes per session. |
| B15 DPI scaling | Partial | Density refreshed per step; frame is encoded at start-time metrics. |
| B16 A11y node detection | Implemented | `queryElements` list (role/label/centre, cap 35) added to every prompt. |
| B17 Service killed | Partial | Chips/log show OFF immediately; re-enable is a manual Settings trip (Android rule). |
| B18 Swipe | Partial | `dispatchGesture` swipe exists; effectiveness verified via B54 screen-change note. |
| B19 Drag | Partial | Same as B18; duration scales with distance. |
| B20 Scroll direction | Implemented | Scroll action maps to opposite finger drag; verified on screen next step. |
| B21 Typing | Partial | ACTION_SET_TEXT on focused field, else Freefall IME commit; failure tells model to tap the field first. |
| B22 Keyboard visibility | Not implemented | No keyboard-state detection; model reads it from the screenshot. |
| B23 App switching | Partial | Prompt: `home` key then tap icon (`open` verb refused on Android). |
| B24 Dialogs/popups | Partial | Screenshot + a11y text usually expose the popup; model reacts next step. |

## P2 — Voice & live interaction

| ID | Status | Note |
|---|---|---|
| B25 Partial speech | Implemented* | `EXTRA_PARTIAL_RESULTS` + live "🎤 …" label. *Depends on device recognizer emitting partials. |
| B26 Voice interruption | Partial | Stop/Pause buttons interrupt the agent; there is no TTS to interrupt. |
| B27 Mic permission loss | Implemented | Permission requested before Bolo; recognizer errors surface as clear log lines. |
| B28 Hindi/English | Partial | Hindi (hi-IN) default, English selectable. On-device recognizer quality varies by OEM. |
| B29 Voice/screen sync | Partial | Voice text enters the same task pipeline; foreground package is in the prompt. |
| B30 Live disconnect | Partial | Local mode has no session to drop; advanced WS mode logs disconnects (no auto-reconnect). |
| B31 Background mic | Not implemented | Android blocks background mic without a foreground service; recognition is foreground-only. |

## P3 — Modes

| ID | Status | Note |
|---|---|---|
| B32 Drive | Implemented | Real tap/swipe/type via accessibility. |
| B33 Background | Partial | Android has one screen; Background maps to Drive and the UI says so honestly. |
| B34 Dry-run | Implemented | Executor acknowledges planned lines, posts nothing. |
| B35 Guide | Partial | Mutating lines refused; draw lines render on the overlay (needs SYSTEM_ALERT_WINDOW). |
| B36 Mode switching | Partial | Switch applies from the next task; a running loop keeps its start mode. |
| B37 Safety confirmation | Implemented | Optional Settings toggle: every action needs Approve/Deny (90s timeout = deny). |

## P4 — Safety, execution, recovery

| ID | Status | Note |
|---|---|---|
| B38 Stop | Implemented | Stop cancels the in-flight HTTP call + loop flag; an already-dispatched gesture cannot be recalled (OS). |
| B39 Pause on interaction | Partial | Manual Pause button; automatic pause on user touch is not detected. |
| B40 Password entry | Partial | Sensitive apps blocked; typing passwords is only gated in confirm mode. |
| B41 Payment/deletion | Partial | Bank/wallet apps blocked + prompt rule + confirm mode. |
| B42 Duplicate commands | Implemented | 3rd consecutive identical line is suppressed with a note to the model. |
| B43 Failed-action retry | Partial | Screen-change verification tells the model; loop retries happen via its next decision, bounded by max steps. |
| B44 Network disconnect | Partial | 429/network/5xx retried with backoff (2 attempts); auth/model errors stop immediately. |
| B45 Rate limit | Implemented | 429 → 3s/6s backoff, then safe stop with a clear log. |
| B46 Background killed | Partial | Chat history persists; a running task does not survive process death. |
| B47 App restart | Partial | Most recent chat reopens; task execution restarts cleanly on demand. |
| B48 Races | Implemented | Single brain worker + `runningLocal` guard; session commands stay ordered. |

## P5 — Advanced features

| ID | Status | Note |
|---|---|---|
| B49 Multi-provider | Implemented | Gemini / OpenAI / Anthropic / Custom (OpenAI-compatible) behind one adapter interface, per-provider keys + models + Auto. |
| B50 Fast decision backend | Not implemented | One model call per step for every provider. |
| B51 Local models | Implemented | Custom provider works against any OpenAI-compatible endpoint (LM Studio/Ollama-style LAN servers, OpenRouter, …). |
| B52 MCP integration | Not implemented | No MCP server/client in the app. |
| B53 Timing logs | Partial | Decision ms logged per step; no separate dispatch/feedback timers. |
| B54 Action verification | Implemented | Screenshot hash compared before/after each action; result fed back to the model. |
| B55 Per-app instructions | Partial | Foreground package is in the prompt; no per-app custom instruction settings. |
| B56 Privacy exclusions | Partial | Hardcoded sensitive-package block (bank/wallet/password managers); no custom exclusion list UI. |

## UI redesign notes (v0.4.0)

Bottom navigation: Home (AI orb, agent status, command box, suggestions,
quick actions) · Live (preview, timer, step line, Pause/Resume, chat
timeline) · Chats (searchable local history with status + Retry) ·
Modes (Drive/Dry-Run/Guide/Background cards) · Settings (providers,
behaviour, permissions, voice, advanced server mode, debug log).
Every control is wired to a real feature; Background mode is labelled
as Drive-equivalent because Android has a single screen.


## v0.4.1 fixes (device feedback)
- Advanced card: Connect button + URL/mode fields now only appear when the
  Advanced tick is ON; unticking it closes the brain socket.
- Debug log lines no longer become chat bubbles; user-facing messages go
  through notice() (bubble + log), diagnostics stay in the debug log only.
- Privacy tick is persisted across restarts and is checked before all
  provider checks in runBrain.
- Live top bar split into two rows (status chips / Pause-Stop-New chat) so
  Stop is always visible; permission buttons no longer dimmed.
- SessionManager: no more "disconnected: reconnecting" spam on first
  Connect, and no offline disconnect notifications.

## v0.4.2 fixes (device feedback: "Approve karne par home par phuch jata hai")
- Root cause: the v0.4.0 prompt told the model to press HOME and tap the
  app icon (because `open` was unavailable on Android), so every task
  started by leaving Freefall for the launcher.
- New `open_app` executor verb launches apps by label/package via
  PackageManager (exact/prefix/contains match); prompt now instructs
  open_app first, HOME only for widgets/shortcuts or after open_app fails.
- Press-home loop guard: a second consecutive `press home` is not
  executed; the model is told to use open_app or tap what is visible.
- Confirm dialog warns when the action is `press home`.
- Live preview height 150dp -> 210dp for readability.

## v0.5.0 (device feedback: apps/fuzzy names, slow steps, Jarvis + memory)
- App knowledge: the brain prompt now lists the phone's installed
  launchable apps, and `open_app` matches fuzzily (normalised +
  Levenshtein), so "watsapp" opens WhatsApp.
- Speed: capture frames capped at 800px (JPEG 68) instead of 1280/72 —
  much smaller uploads on 4G; default settle 900ms -> 700ms (options
  0.4/0.7/1.2s). Tap coordinates are relative, so accuracy is unchanged.
- Jarvis orb: optional floating draggable orb (TYPE_APPLICATION_OVERLAY)
  with a mini panel (live step, Pause/Stop, note box, mic). Mid-task
  notes (panel, mic, or typing while busy) are drained into the brain
  history at the next step via BrainLoop.postUserNote.
- Memory (filesDir/jarvis_memory.json via MemoryStore): task diary,
  favourite apps, learned name aliases, and user-taught notes/habits,
  fed back into the prompt each step and shown in a Settings card with
  add/clear controls. Self-improvement loop: finished tasks, successful
  app opens and mid-task corrections all write memory automatically.

## v0.5.1 fixes (device feedback: "Kya ye screen ko nahi dekh sakta?")
- Screenshots showed the AI tapping blindly for many steps on a black
  screen ("Screen poori kaali hai...") after the phone slept / capture
  died mid-task (Capture OFF chip). Root cause: awaitFreshFrame falls
  back to a stale frame, and nothing checked frame freshness/blackness
  before sending it to the model.
- BrainLoop now guards every step: stale timestamp (>7s), dead capture
  service, or a >=98% black frame triggers wait-and-retry (user gets a
  chat bubble to wake the phone); still bad after ~12s finishes with
  outcome screen_black/capture_off and a clear Hinglish instruction
  instead of blind taps.
- ScreenCaptureService holds a PARTIAL_WAKE_LOCK (30 min timeout)
  while capturing so the CPU/display pipeline stays alive during tasks.

## v0.5.2 fixes (device feedback: "Freefall se alag screen par Accessibility off ho jati hai")
- Root cause is usually the OEM battery killer: when Freefall is
  backgrounded the process is killed and the accessibility service is
  unbound/disabled. Code-side mitigations:
- Accessibility service clears its static instance on unbind/destroy,
  is declared stopWithTask=false, and the status chip now reflects
  enabled-AND-running instead of just the settings toggle.
- New Settings button requests battery-optimization exemption
  (ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS with fallback).
- BrainLoop stops cleanly (outcome a11y_off) after 2 consecutive
  "accessibility service is off" failures with a clear instruction,
  instead of flailing; task-start warning now points at the chip and
  the battery button.
