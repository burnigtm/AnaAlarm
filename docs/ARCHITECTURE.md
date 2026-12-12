# Architecture

This document describes how AnaAlarm is structured, how the pieces fit together, and the runtime lifecycle of the app.

## 1. Overview

```
┌──────────────────────────────────────────────────────────────────────┐
│                         UI layer (Compose)                            │
│  Home │ AlarmEdit │ Settings │ Stats │ WakeUp │ widget / DirectBoot │
└──────────┬──────────────┬───────────────────┬────────────────────────┘
           │ MVVM         │ direct store       │ SessionController
           ▼              ▼                    ▼
   ┌──────────────┐ ┌────────────┐   ┌────────────────────┐
   │ Home/        │ │ Settings / │   │ ConversationEngine │
   │ AlarmEdit    │ │ Stats      │   │  + Tts / Speech    │
   │ ViewModels   │ │ writes     │   └─────────┬──────────┘
   └──────┬───────┘ └────────────┘             │
          ▼                                    ▼
   ┌──────────────┐                  ┌──────────────────┐
   │ MemoryStore  │                  │   DeepSeekClient │
   │ (Room v10 +   │                  │  Retrofit/OkHttp │
   │  settings)   │                  │  + optional SSE  │
   └──────────────┘                  └────────┬─────────┘
                                              ▼
                                https://api.deepseek.com/responses
                                     model: deepseek-v4-flash
```

## 2. Modules and responsibilities

### `data/` — persistence
| File | Responsibility |
|---|---|
| `Entities.kt` | Room entities: `AlarmEntity` (incl. challenge/ringtone), `MessageEntity`, `DailyLogEntity`, `UsageEntity`, `SessionRecordEntity`, `HabitEventEntity` |
| `Daos.kt` | Room DAOs with Flow-based observation for alarms and stats queries |
| `AnaDatabase.kt` | Singleton Room database (`anaalarm.db`), **version 10**, migrations 1→10, exported schemas (2–10), open-time retention callbacks (messages 7 d, usage 90 d, habit events 60 d) |
| `AlarmSource.kt` | The three alarm-row operations `AlarmScheduler` needs; implemented by `MemoryStore`, faked in JVM tests |
| `SettingsStore.kt` | DataStore preferences (`anaalarm_settings`); `Flow<AppSettings>`, atomic updates, legacy-key migration |
| `KeystoreSecretCipher.kt` | AES-GCM credential encryption backed by an app-private Android Keystore key |
| `DataExport.kt` | Device-bound encrypted export/import of settings/logs/sessions/habits (never the API key) |
| `MemoryStore.kt` | Alarms CRUD, session/message management (including the pinned prompt-history window), readable recaps, editable memories with a write revision, usage, habits, retention pruning |

### `ai/` — the brain
| File | Responsibility |
|---|---|
| `DeepSeekClient.kt` | Retrofit Responses API client; 20-second operation deadline, bounded retry, structured status/usage parsing, redacted telemetry; separate streaming transport without a call timeout; HTTP logging **debug-only** |
| `ApiError.kt` | Sealed `ApiError` carried by `ApiException`; UI copy, retry policy and telemetry branch on the type, never on the message |
| `PromptBuilder.kt` | Builds the `instructions` system prompt from profile + date/time + prior-day context + persona |
| `ConversationEngine.kt` | Orchestrates a session: starts it, sends user turns (complete or streaming), wraps up, persists the daily log; memories are loaded once per session and reloaded only after a memory write |
| `ai/stream/*` | SSE parser/decoder, phrase segmenter, `StreamingTurnCoordinator` for phrase-level TTS overlap |

### `voice/` — spoken conversation
| File | Responsibility |
|---|---|
| `TtsManager.kt` | Bounded TTS initialization plus utterance-ID-scoped start/completion/error/watchdog callbacks; one audio-focus request is held across consecutive utterances and released 1 s after the last one |
| `SpeechListener.kt` | Generation-scoped Android recognition; on-device preference, default fallback, partial/final/error callbacks |
| `VoiceCommand.kt` / `SessionPhrases.kt` | Spoken command parsing and the English/Portuguese stop phrases |

### `alarm/` — waking you up
| File | Responsibility |
|---|---|
| `AlarmScheduler.kt` | Typed `setAlarmClock` scheduling results, regular/snooze cancellation, one-shot disable, repeat computation and reconciliation; alarm rows (`AlarmSource`) and scope are injected; widget refreshes are batched per reconcile |
| `DirectBootAlarmStore.kt` | Device-protected minimal alarm mirror (format v3) used before first unlock; unchanged snapshots skip the blocking commit |
| `NextAlarmWidgetProvider.kt` | Home-screen widget showing this app's next alarm only |
| `AlarmReceiver.kt` | Private scheduled-delivery receiver; starts the service and keeps async post-fire persistence alive; marks the process so a cold-start reconcile waits 10 s |
| `AlarmService.kt` | Foreground delivery, immediate local sound/vibration (generated tone first; custom URI resolved on ringtone executor), screen wake and full-screen activity launch |
| `BootReceiver.kt` | Reconciles enabled alarms after boot, update, clock/time-zone change and exact-alarm permission grant |
| `Notifications.kt` | Notification channel creation |
| `DismissalChallenges.kt` | Local math/memory challenges before Stop |

### `ui/` — screens
| File | Responsibility |
|---|---|
| `AppRoot.kt` | Screen navigation state (Home / AlarmEdit / Settings / Stats) with system `BackHandler` → Home |
| `AppLocales.kt` | Per-app `LocaleManager` apply on Settings save and `applyIfUnset` at process start |
| `home/` | Home screen + `HomeViewModel` (alarms list, delete/toggle, test-session button, permission warning, stats entry, buddy recap) |
| `alarm/AlarmEditScreen.kt` | Time picker, repeat-day chips, snooze slider, dismissal challenge, custom ringtone, save/cancel |
| `settings/SettingsScreen.kt` | API key, name, language, pronouns, tone, voice pitch/rate, wake-up buddy, habits, interests, session length, AI usage, experimental streaming toggle, device-bound export/import |
| `stats/StatsScreen.kt` | Session/token habit dashboard from Room aggregates |
| `avatar/` | Procedural animal rig (`AnimalAvatar`), mood and per-species palette (species ids live in `model/Avatars`) |
| `memory/MemoryScreen.kt` | View, edit, forget and disable companion memories |
| `sentinel/SentinelScreen.kt` | Local reliability diagnostics (Sentinel) |
| `wakeup/` | `WakeUpActivity` (full-screen), `SessionController` façade + `SessionListenCycle` / `SessionTurnPipeline` / `SessionDismissal` / `SessionRoutineFlow`, `SessionFailure` (error → message/retry), `WakeUpScreen` |
| `theme/Theme.kt` | Material 3 color scheme (light + dark), warm morning palette |

### `model/` — shared value types
`Avatars` holds the persisted buddy-species ids. It has no Android or Compose dependency, so `data`
and `ai` can use it without depending on `ui`.

### `sentinel/` and `telemetry/` — local diagnostics
`SentinelEvents` / `SentinelHealth` / `SentinelReport` record and summarise on-device reliability
events (see [SENTINEL.md](SENTINEL.md)); `LatencyMetrics` measures alarm-to-audio and model latency.

### `AnaAlarmApp.kt` — manual DI
The `Application` eagerly creates only the storage/scheduler path needed for alarm reconciliation
and reapplies the stored UI language via `AppLocales.applyIfUnset`.
Retrofit/OkHttp, TTS, speech recognition, and the shared test `ConversationEngine` are initialized
lazily so a killed-process alarm can reach `AlarmService` without paying those cold-start costs.
Each live wake controller receives its own `ConversationEngine`; network and storage dependencies
remain shared. `AlarmScheduler` receives `{ memoryStore }` and `applicationScope` through its
constructor. The process-start reconcile is posted to the main looper and deferred by 10 s when an
alarm delivery started the process, so it does not compete with the path to first audio. `applicationScope` (IO dispatcher + SupervisorJob) serves receivers and durable
finalization.

## 3. Thread model

- **Compose state** must be mutated on the **main thread**.
- **TTS callbacks** are posted to the main thread and matched to the active utterance id.
- **Speech callbacks** are posted to the main thread and accepted only for the active recognition generation.
- **Network + Room calls** run on `Dispatchers.IO` (Retrofit suspend + Room suspend are safe from any dispatcher; `applicationScope` is IO).
- **Alarm ringtone resolution** (Room + `MediaPlayer.setDataSource`) runs on `AnaAlarm-ringtone`, never the service main path; the generated tone starts first.
- `SessionController` runs in `WakeUpSessionViewModel.viewModelScope`; the controller therefore
  survives rotation/fold/large-screen configuration changes.
- `SettingsStore` maps DataStore on IO and caches the decrypted credential in memory, atomically
  refreshing it after a settings save.

`SessionController` owns cancellable startup jobs and delegates listen / turn / dismissal to
dedicated collaborators. Atomic one-shot guards make activity finish, alarm-stop, and conversation
finalization idempotent. `WakeUpSessionViewModel` replaces the controller explicitly for a
different overlapping alarm id; final persistence moves to the application scope and uses the
retired controller's isolated engine.

## 4. Wake-up session lifecycle

```
WakeUpActivity.onCreate
        │
        ▼
SessionController.start()
  ├─ read settings (language, session minutes, streamingEnabled, avatar, challenge)
  ├─ wire SpeechListener generation-scoped callbacks
  ├─ prepare recognizer (prefer on-device)
  ├─ configure/await TTS ─────────────────┐
  └─ beginSession() concurrently:          │
        ConversationEngine.startSession()
          ├─ sessionId = now (ms)
          ├─ instructions = PromptBuilder.build(...)
          ├─ persist synthetic greeting input
          └─ POST /responses ──► greeting text
                                           │
      speak(greeting) ◄─────────────────────┘
        ├─ onStart ──► stop local alarm fallback
        └─ onDone ──► SessionListenCycle settle ──► LISTENING
        │
        ├── user speaks ──► SessionTurnPipeline.onUserSpeech(text)
        │     ├─ stop phrase? ──► requestStop() ──► same challenge policy as Stop
        │     └─ else ──► legacy ConversationEngine.respond
        │                 OR streaming respondStreaming + StreamingTurnCoordinator
        │                   └─ speak / afterSpeaking ──► listen again
        │
        ├── recognizer partial / soft error ──► SessionListenCycle retry / text fallback
        ├── hard error ──────────► typed fallback immediately
        │
        ├── Stop ──► SessionDismissal.requestStop()
        │              ├─ challenge (math/memory)? ──► prove awake ──► stopNow
        │              └─ else stopNow → terminate + AlarmService.stop
        ├── Snooze ──► scheduleSnooze then terminate
        │
        └── time up / hard deadline ──► SessionDismissal.wrapUp()
              └─ farewell = POST /responses ("wrap up" prompt)
                 speak(farewell) ──► endSession()
                     ├─ activity finish (once)
                     └─ application-scope finalization
                         ├─ save readable recap and optional fact/goal reflection
                         └─ delete raw session rows after success
```

**End conditions (all paths):**
1. Stop phrase spoken (see `stopPhrases` in `voice/SessionPhrases`).
2. Session time elapses → AI wraps up with a farewell.
3. Stop button pressed (after optional dismissal challenge) → immediate stop, log saved.
4. Snooze button → exact one-off schedule succeeds, then current session stops.
5. Unrecoverable AI error → conversation ends and an actionable error remains visible, but the
   independent local alarm continues until explicit Stop or successful Snooze.

## 5. Data model

```
alarms(id PK, hour, minute, days bitmask, snoozeMinutes, enabled,
       challengeType, maxSnoozes, ringtoneUri)
messages(id PK, sessionId, role "user"|"assistant", content, timestamp)
daily_logs(id PK, date "yyyy-MM-dd", summary)
companion_memories(id PK, content, normalized UNIQUE, kind "fact"|"goal",
                   inferred, deleted, updatedAt)
usage(id PK, date, sessionId?, input/output/cached/total tokens, timestamp)
session_records(id PK, startedAt, endedAt, durationMs, turns)
habit_events(id PK, name, date, done)  -- unique (name, date)

DataStore keys: api_key_encrypted, name, language, habits, interests,
                session_minutes, snooze_minutes, pronouns, streaming_enabled,
                tone, voice_pitch, voice_rate, avatar, memory_enabled
                (+ legacy api_key cleared on migration)
```

- `days` bitmask: bit 0 = Sunday … bit 6 = Saturday.
- `sessionId` is a process-monotonic millisecond value; an atomic increment prevents overlapping
  sessions created in the same clock tick from sharing message rows.
- Daily log: readable session recaps append to today's bounded log. Daily logs are not prompt
  memory. Active companion facts/goals are loaded once per session (and again after any memory
  write) when memory is enabled; edit, forget, and disable controls are documented in
  [COMPANION_UPGRADE.md](COMPANION_UPGRADE.md).
- Model input history is the opening greeting exchange plus the newest rows (20 in total), so the
  request prefix stays stable for prompt caching in long sessions.
- Raw session messages are deleted after a successful daily log and startup-pruned after seven days.
- Room **version 10** ships explicit migrations `1→2→…→10`, exported schemas (2–10), a
  `(sessionId, timestamp)` history index, and a timestamp-only retention index.
- `DataExport` encrypts with Keystore alias `anaalarm.export.v1` — restore works on the same
  device only.

### Optional morning features

- `AlarmScheduler` keeps recurring wall times and absolute snooze deadlines separate. UI edits, unlock reconciliation and post-fire updates share a mutex. A distinct `SunriseReceiver` handles the optional silent preview. Its notification and activity cannot retire an alarm or consume a snooze. The activity sets only its own window brightness.
- `MorningDao` records local feedback when a real conversation ends. It checks consent again inside a Room transaction. Only an alarm with automatic adaptation enabled can apply a rating-based change without a tap. The only field it changes is `briefGreeting`.
- Habit completion on Home or in the offline routine and the Home check-in share the same transactional daily unlock. Imports write habits directly. Adventure progress survives the regular 60-day habit cleanup. The saved choice selects the next chapter opening and the river or ridge landscape.
- `MorningCards` reads localized story assets. Optional dialogue uses a short, separate DeepSeek request with fictional context, no conversation history and no wake session ID. Story progress, ratings and the opt-in stay out of version 1 exports. After reboot all three features wait for first unlock.

## 6. Error handling strategy

| Failure | Where | Handling |
|---|---|---|
| No API key | `DeepSeekClient` | Throws `ApiException(ApiError.NoApiKey)` → `SessionFailure` picks the localized message and hides Retry |
| Slow model/network | `DeepSeekClient` | Whole logical operation ends at 20 seconds with a localized network error |
| Quick retryable I/O failure | `DeepSeekClient` | One retry within the same deadline; TLS/timeouts/cancellation are not retried |
| HTTP/API error | `DeepSeekClient` | Structured `failed`/`incomplete`/HTTP state becomes `ApiException` |
| Empty response | `DeepSeekClient` | `ApiException("empty response")` |
| Speech error / silence | `SpeechListener` + `SessionListenCycle` | Generation-safe retry for soft failures; hard/repeated failure switches to text |
| Mic permission missing | `WakeUpActivity` | `voiceAvailable=false` → text input fallback on screen |
| Schedule failure | `AlarmEditScreen` | Typed failure result; UI never shows the scheduled-success message |
| TTS unavailable | `TtsManager` + `SessionController` | Bounded failure state and typed fallback; local alarm remains audible |
| Export from another device | `DataExport` | Decrypt fail-closed; Settings copy explains device-bound exports |
