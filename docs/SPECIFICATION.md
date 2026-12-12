# AnaAlarm — System Specification

> Reverse-engineered from the source at commit `09ec85e` (2026-12-06). Where this document and
> the code disagree, the code is authoritative. Claims are marked **[V]** (verified in source,
> with a `file:line` reference) or **[I]** (inferred from naming, docs or the Graphify map).
> The companion audit with bugs and optimizations is [AUDIT_2026-12.md](AUDIT_2026-12.md).
> The architecture graphs (§4) were updated for the audit's A-/O- changes; `file:line` references
> elsewhere still point at `09ec85e` and may have shifted.

## 1. Purpose and scope

AnaAlarm is a single-module Android app (Kotlin, Jetpack Compose) that wakes the user with a local
alarm and then holds a short spoken conversation with an AI companion ("Ana") until the user is
awake. The local alarm is always the source of truth; the AI layer is an enhancement that may fail
without silencing a wake-up.

| Item | Value |
|---|---|
| Package / applicationId | `com.anaalarm` (+ `.internal` for the internal build type) **[V]** `app/build.gradle.kts` |
| minSdk / target / compile | 26 / 36 / 36 **[V]** |
| Language / UI | Kotlin 2.x, JVM 17, Compose BOM 2024.12.01, Material 3 **[V]** |
| Persistence | Room 2.6.1 (schema v10), DataStore Preferences, device-protected SharedPreferences **[V]** |
| Network | Retrofit 2.11 + OkHttp 4.12 + kotlinx.serialization → DeepSeek Responses API **[V]** |
| DI | Manual, via `AnaAlarmApp` lazy singletons **[V]** `AnaAlarmApp.kt:24` |
| Locales | `en`, `pt-BR` **[V]** `res/values*`, `SessionController.kt:334` |

## 2. Functional requirements

### FR-1 Alarm management
- FR-1.1 The user creates, edits, enables/disables and deletes alarms with hour, minute, repeat
  mask (bit 0 = Sunday … bit 6 = Saturday; `0` = one-shot), snooze minutes, max snoozes
  (`0` = unlimited), dismissal challenge and optional ringtone URI. **[V]** `data/Entities.kt`, `alarm/AlarmTriggerCalculator.kt:169`
- FR-1.2 Alarms are registered with `AlarmManager.setAlarmClock` (exact, idle-exempt). Scheduling
  never throws; it returns `Scheduled | Cancelled | Failed(reason)`. **[V]** `alarm/AlarmScheduler.kt:72`
- FR-1.3 Enabling an alarm the OS refuses (e.g. exact-alarm permission missing) reverts the switch
  to off and shows a notice. **[V]** `ui/home/HomeViewModel.kt:138`
- FR-1.4 A one-shot alarm disables itself after it fires; a repeating alarm re-arms for its next
  selected weekday. **[V]** `AlarmScheduler.kt:327`
- FR-1.5 Alarms are reconciled (Room ⇄ device-protected mirror ⇄ AlarmManager) on process start,
  boot, locked boot, user unlock, package replace, time/time-zone change and exact-alarm
  permission change. **[V]** `alarm/BootReceiver.kt:151`, `AnaAlarmApp.kt:91`
- FR-1.6 A home-screen widget shows the next alarm clock. **[V]** `alarm/NextAlarmWidgetProvider.kt`

### FR-2 Alarm delivery
- FR-2.1 On delivery `AlarmReceiver` retires/re-arms using only device-protected state, starts the
  foreground `AlarmService`, then (if unlocked) asynchronously updates Room. **[V]** `alarm/AlarmReceiver.kt:30-100`
- FR-2.2 `AlarmService` starts foreground first (type `systemExempted` on API 34+), wakes the
  screen, posts a full-screen notification, launches `WakeUpActivity`, vibrates and plays a
  generated tone immediately; the configured ringtone is prepared off the main thread and replaces
  the tone when ready. **[V]** `alarm/AlarmService.kt:73-212`
- FR-2.3 Duplicate deliveries for the already-ringing alarm do not start a second sound loop or
  activity. **[V]** `AlarmService.kt:119-154`
- FR-2.4 Before first unlock after reboot (Direct Boot) a minimal wake screen offers Snooze and
  Stop without touching credential-protected storage. **[V]** `ui/wakeup/WakeUpActivity.kt:109`

### FR-3 Wake-up session (conversation mode)
- FR-3.1 The session greets the user via `ConversationEngine.startSession()` while TTS initialises
  in parallel; the first audible TTS output silences the local alarm. **[V]** `SessionController.kt:351-375`, `:543-549`
- FR-3.2 Turn loop: speak → settle → listen (on-device recognition preferred) → user text →
  model reply (non-streaming, or streaming with phrase-level TTS when enabled) → speak. **[V]** `SessionListenCycle.kt`, `SessionTurnPipeline.kt`
- FR-3.3 Voice commands: stop, snooze, repeat, type, cancel, complete, skip. **[V]** `SessionController.kt:570-580`
- FR-3.4 Text input fallback when the microphone is unavailable, unproductive, or while the
  alarm is still ringing. **[V]** `SessionController.kt:497`, `:699`
- FR-3.5 The session has a soft length (`sessionMinutes`, default 10) and a hard deadline of soft
  length + 90 s, after which it wraps up with a farewell. **[V]** `SessionController.kt:391`, `SessionTiming.kt:14`
- FR-3.6 If the AI fails before anything was spoken, the alarm keeps ringing and Stop/Snooze/Retry
  remain available; if it fails after speech, an offline farewell is spoken. **[V]** `SessionController.kt:829-857`

### FR-4 Routine mode
- FR-4.1 When `sessionMode == ROUTINE`, the session walks the user's configured habits one by one
  (done / skip), then asks for a daily priority; no network calls. **[V]** `SessionController.kt:341-349`, `:623-656`

### FR-5 Dismissal
- FR-5.1 Stop on an alarm with a challenge (MATH or MEMORY) requires a correct answer; test
  sessions and ended sessions stop immediately. **[V]** `ui/wakeup/SessionDismissal.kt:267`
- FR-5.2 Snooze schedules a new exact alarm `now + snoozeMinutes`, respecting the per-firing
  snooze cap stored in the device-protected mirror. **[V]** `AlarmScheduler.kt:150-193`, `:233`
- FR-5.3 Stop completes the wake sequence (cancels pending snooze, clears mirror flags). **[V]** `SessionDismissal.kt:426`, `AlarmScheduler.kt:245`

### FR-6 Memory and recap
- FR-6.1 At session end a local recap is appended to the day's `daily_logs` row (≤ 1 801 chars);
  raw message rows are deleted only after the recap is persisted. **[V]** `ai/ConversationEngine.kt:340-409`, `data/MemoryStore.kt:157`
- FR-6.2 If memory is enabled, a bounded (12 s) reflection call extracts ≤ 3 facts/goals backed by
  exact user quotes; memories are editable/forgettable in the Memory screen. **[V]** `ConversationEngine.kt:373-400`
- FR-6.3 Up to 20 non-deleted memories are appended to every request's instructions. **[V]** `ConversationEngine.kt:411`, `data/Daos.kt:29`
- FR-6.4 ⚠ "Prior-day context" in the prompt is currently always `none` (see audit B-4). **[V]** `ConversationEngine.kt:48`

### FR-7 Settings, stats, export
- FR-7.1 Settings (DataStore `anaalarm_settings`): API key (AES-GCM, Android Keystore), name,
  language, pronouns, tone, voice pitch/rate, avatar, habits, interests, session length, session
  mode, streaming toggle, memory toggle. **[V]** `data/SettingsStore.kt:20-46`, `data/KeystoreSecretCipher.kt`
- FR-7.2 Stats screen aggregates sessions and token usage. **[V]** `ui/stats/StatsScreen.kt`
- FR-7.3 Device-bound encrypted export/import of settings, logs, sessions, habits, priorities,
  memories — never the API key. **[I]** `data/DataExport.kt`, `docs/ARCHITECTURE.md`
- FR-7.4 Sentinel: local diagnostics event log (`files/sentinel/events.json`) and health screen. **[V]** `AnaAlarmApp.kt:122`, `sentinel/`

## 3. Non-functional requirements and invariants

| ID | Requirement | Evidence |
|---|---|---|
| NFR-1 | The local alarm must be audible without network, Room, TTS or AI. Generated tone starts before any provider I/O. | **[V]** `AlarmService.kt:179-212` |
| NFR-2 | Only audible TTS or an explicit user Stop/Snooze may silence a ringing alarm. | **[V]** `SessionController.kt:543-549`, `:853-856` |
| NFR-3 | Direct-boot paths must not touch Room, DataStore, Keystore or the AI/voice stack. | **[V]** `BootReceiver.kt:121`, `AnaAlarmApp.kt:114` |
| NFR-4 | Model requests: 20 s whole-operation deadline, ≤ 2 attempts, 400 ms backoff, no retry on TLS errors; streaming has a 45 s deadline and no retry. | **[V]** `DeepSeekClient.kt:184-230`, `:466-470` |
| NFR-5 | Replies are short: `max_output_tokens = 96`, `reasoning.effort = none`, temperature 0.9. | **[V]** `DeepSeekClient.kt:50-58`, `:467` |
| NFR-6 | API key is never logged (`maskKey` reports length only); HTTP logging is debug-only at BASIC. | **[V]** `DeepSeekClient.kt:496-518` |
| NFR-7 | `allowBackup=false`; all production components are `exported=false` except the launcher activity. | **[V]** `AndroidManifest.xml:35-101` |
| NFR-8 | Compose state is mutated on the main thread; TTS/speech callbacks are posted to main and filtered by generation id. | **[V]** `voice/TtsManager.kt:428-480`, `SessionController.kt:539-551` |
| NFR-9 | Voice-related classes keep ≥ 90 % line and ≥ 85 % branch coverage (Gradle `verifyVoiceCoverage`). | **[V]** `app/build.gradle.kts` |

## 4. Architecture

### 4.1 Package dependency graph (verified from imports)

Edge labels are import counts. Red edges are the remaining upward or cyclic references: the
alarm layer must name `WakeUpActivity` to launch it, Sentinel reads the alarm notification
channel, and `ai.stream` shares `ApiException`/`ResponseUsage` with `ai`. The former
`data → ui.avatar`, `ai → ui.avatar` and `voice → ui.wakeup` edges were removed by moving
`Avatars` to `model` and `SessionPhrases` to `voice` (audit A-1).

```mermaid
flowchart TD
    root[AnaAlarmApp / MainActivity]
    uiw[ui.wakeup]
    uih[ui.home]
    uis[ui.settings]
    uia[ui.alarm / stats / memory / sentinel]
    ava[ui.avatar]
    voice[voice]
    ai[ai]
    stream[ai.stream]
    data[data]
    alarm[alarm]
    sent[sentinel]
    tel[telemetry]
    model[model]

    root --> data & alarm & ai & voice & sent
    uiw -->|23| ava
    uiw -->|16| voice
    uiw -->|12| alarm
    uiw -->|4| ai
    uiw --> stream
    uih --> alarm & data & ava
    uis -->|26| data
    uis --> voice & sent
    uia --> data & alarm & sent
    ai -->|8| data
    ai --> stream & tel
    stream --> voice
    alarm -->|12| sent
    alarm --> tel
    sent --> data & tel
    voice --> tel
    data -->|5| model
    ai -->|3| model
    ava --> model
    uiw --> model

    alarm -. "2 (WakeUpActivity)" .-> uiw
    sent -. "1" .-> alarm
    stream -. "2" .-> ai

    linkStyle 32,33,34 stroke:#d33,stroke-width:2px
```

Graphify hubs (most connected nodes): `SessionController` (83 edges), `AlarmEntity` (74),
`MemoryStore` (66), `AppSettings` (60), `AnaAlarmApp` (56), `TtsManager` (53), `AlarmScheduler`
(49), `SettingsStore` (47). Interactive map: `graphify-out/graph.html`; report:
`graphify-out/GRAPH_REPORT.md`.

### 4.2 Alarm delivery (cold process, user unlocked)

```mermaid
sequenceDiagram
    participant AM as AlarmManager
    participant App as AnaAlarmApp.onCreate
    participant R as AlarmReceiver
    participant DB as DirectBootAlarmStore
    participant S as AlarmService
    participant W as WakeUpActivity
    participant Room as Room (MemoryStore)

    AM->>App: process start
    App->>App: post reconcile to main looper
    AM->>R: ACTION_SCHEDULED_ALARM(id)
    R->>R: deliveredThisProcess = true
    R->>DB: handleDirectBootFiredAlarm (one write: reset budget + retire one-shot / re-arm repeat)
    R->>S: startForegroundService
    S->>S: startForeground, wake screen, notify (full-screen)
    S->>W: PendingIntent.send (BAL allowed)
    S->>S: vibrate + generated tone; ringtone prepared on worker
    R-->>Room: goAsync: handleFiredAlarm(prepared=true)
    W->>W: SessionController.start()
    App-->>Room: rescheduleAll(10 s delay) (async reconcile)
    Note over App,Room: reconcile and handleFiredAlarm are serialized by a mutex (B-1); the cold-start reconcile waits 10 s (O-3)
```

### 4.3 Wake session state machine

```mermaid
stateDiagram-v2
    [*] --> STARTING
    STARTING --> THINKING: greeting ready, speak()
    THINKING --> SPEAKING: TTS onStart (alarm silenced)
    SPEAKING --> LISTENING: utterance done + settle
    THINKING --> LISTENING: TTS silent → text fallback
    LISTENING --> THINKING: user speech / typed text
    LISTENING --> LISTENING: soft recognizer error → retry
    STARTING --> ENDED: AI failure before speech (alarm keeps ringing)
    THINKING --> ENDED: AI failure after speech (offline farewell)
    LISTENING --> Challenge: Stop with challenge
    Challenge --> LISTENING: cancel
    Challenge --> ENDED: correct answer
    LISTENING --> ENDED: Stop / Snooze / wrap-up farewell done
    ENDED --> [*]
```

### 4.4 Device-protected alarm mirror (per alarm id)

```mermaid
stateDiagram-v2
    [*] --> Enabled: schedule() / replaceEnabled()
    Enabled --> Enabled: repeat fires (re-arm, snoozeCount=0)
    Enabled --> Retired: one-shot fires (retireOneShot)
    Retired --> RetiredAck: Room disabled (acknowledgeRetirement)
    RetiredAck --> [*]: wake sequence complete (finishWakeSequence)
    Retired --> Enabled: ⚠ concurrent reconcile upsert (audit B-1)
    Enabled --> [*]: cancel / alarm deleted / not in Room on unlock
```

Stored as `v3|id|hour|minute|days|snoozeMinutes|enabled/retired|snoozeCount|maxSnoozes|ringtoneUri|pendingSnoozeAtMillis|wakeSequenceComplete|retirementAcknowledged`
in `direct_boot_alarms` (device-protected SharedPreferences). **[V]** `alarm/DirectBootAlarmStore.kt:435`

## 5. Data model (Room v10)

| Table | Key fields | Notes |
|---|---|---|
| `alarms` | id, hour, minute, days, snoozeMinutes, enabled, challengeType, maxSnoozes, ringtoneUri, sunriseMinutes, learningMode, briefGreeting | Source of truth after unlock |
| `messages` | id, sessionId, role, content, timestamp | Transient; idx (sessionId,timestamp), (timestamp) |
| `daily_logs` | id, date (unique), summary | Recap text, ≤ 1 801 chars |
| `daily_priorities` | date (PK), content, updatedAt | |
| `companion_memories` | id, content, normalized (unique), kind, inferred, deleted | Soft delete |
| `usage` | id, date, sessionId, input/output/cached/total tokens, timestamp | One row per model call |
| `session_records` | id, startedAt, endedAt, durationMs, turns | |
| `habit_events` | id, name, date, done | unique (name, date) |
| `adventure_days` | date, chapter, previousChoice, choice | One unlock per local date. A pending choice stays open through missed days. |
| `wake_outcomes` | started, alarmId, brief, snoozes, responseMs, outcome, helpful | Local only. Null feedback has no vote. |

Schemas 2–10 are exported under `app/schemas/`. **[V]**

## 6. External interface — DeepSeek Responses API

`POST https://api.deepseek.com/responses`, `Authorization: Bearer <key>`, body
`{model:"deepseek-v4-flash", instructions, input:[{role,content}], temperature:0.9,
reasoning:{effort:"none"}, stream, max_output_tokens}`. Non-streaming replies are taken from
`output_text`/`output[].content[]`; streaming consumes SSE `response.output_text.delta` until
`response.completed` (`incomplete`/`failed` are typed errors). Error strings mapped to UI:
`no api key`, `invalid api key`, `ssl error`, `network error`, `rate limited`. **[V]** `ai/DeepSeekClient.kt`, `ai/ApiErrorMapper.kt`

## 7. Build and test

- Variants: `debug` (coverage, adb test hooks, scripted TTS/STT services), `release` (R8),
  `internal` (release + `.internal` suffix, CI version code). **[V]**
- JVM tests: `./gradlew testDebugUnitTest` (Robolectric, MockK, MockWebServer).
- Device tests: `./gradlew connectedDebugAndroidTest`; CI scripts in `scripts/ci/`.
- Coverage gate: `./gradlew verifyVoiceCoverage`.
