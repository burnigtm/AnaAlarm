# Morning features validation

Test date 12 December 2026. The starting point was `refactor/audit-arch-opt` at `e6d4514` plus the existing working tree. The baseline includes the local refactor. All device tests used disposable Android emulators and synthetic data.

## Preview

| Per-alarm controls | Silent sunrise | First chapter | Saved choice after restart |
| --- | --- | --- | --- |
| ![Alarm editor with five minutes selected](screenshots/alarm-morning-options.png) | ![Kiko sleeping by the lake](screenshots/sunrise-preview.png) | ![The brass bell and two routes](screenshots/morning-trails.png) | ![Climb the ridge saved after relaunch](screenshots/morning-route.png) |

## What changed and how to check it

| Case | Evidence | Expected result after the change |
| --- | --- | --- |
| Clock changes | `AlarmSchedulerTest` initially failed during the autumn overlap. It exercises both occurrences of 01:00 and the spring jump in New York. | A five-minute snooze advances the instant by exactly 300,000 ms. Reboot recovery uses the stored instant. |
| Memory consent | Two `ConversationEngineTest` cases initially failed with the previous recap. Tests use distinct fake facts and recap text. | Disabling memory removes both from subsequent prompt construction, including when changed mid-session. |
| Startup and edits | `AlarmSchedulerTest` suspends a startup read while the user disables the same alarm. `HomeViewModelTest` injects a failed deletion. | A stale startup read cannot restore the disabled alarm. A failed database delete leaves the alarm armed. |
| Stop challenge | `WakeUpBuddyInstrumentedTest` delivers notification Stop on an existing session. | The configured challenge appears and must be completed. |
| Sunrise | The API 26 emulator initially opened the activity with its display asleep. After moving the wake flags before the first layout, an alarm for 14:17 woke the sleeping screen at 14:12. | Closing the scene restored the brightness override from 7 to the system default of −1. The same 14:17 alarm stayed registered. |
| Local progress | `MemoryStoreTest` covers concurrent unlocks, repeated choices, skipped days and conflicting ratings. `DataExportTest` imports a habit twice. | One choice wins. Imported habits grant no chapter or consent. Inconsistent ratings make no recommendation. |
| Optional dialogue | `OptionalDialogueTest` uses a fake client, a timeout and synthetic personal data. | No request before consent. An extra line uses fictional context, separate usage accounting and a local fallback. |

## Automated checks

- All 484 JVM tests passed with zero skips.
- API 26, 31 and 36 each passed all 239 instrumented tests with zero skips. The API 36 emulator exited during an earlier repeat at test 163. The complete rerun used a fresh boot. One concurrent API 31 run timed out locating the wake screen in the snooze test. The log showed playback at 1,405 ms and a wake activity display time of 6,276 ms. The isolated rerun used the same APK, assertions and timeouts. The snooze test recorded 61 ms to playback. Only the three complete final runs contributed device coverage.
- The completed runs are in `artifacts/device-api-26/20261212-142800`, `artifacts/device-api-31/20261212-143629` and `artifacts/device-api-36/20261212-142738` on the test machine.
- Lint reported zero errors and 38 debug, 37 release and 37 internal warnings. The two 16-second Vorbis assets were present byte-for-byte in all three APKs.
- Voice coverage passed the 90% line and 85% branch requirements at 97.39% and 86.83% respectively. Whole-app coverage measured 89.69% of lines and 74.71% of branches.
- The minified release and internal APKs each started on API 36 using temporary local signing keys. No production signing keys were used. The debug APK SHA-256 begins with `b8797ea2e035ff8b`.

## Playback timing

Each row uses six fresh runs of the five alarm firing tests on the same API 36 virtual device profile, with the app in the foreground. Each test produced one successful generated-tone start. The measurement ends when Android accepts playback. It excludes booting the app and physical sound propagation. The p95 is the 29th sorted observation. Skipped frames are the total from Choreographer warnings during the tests, including setup.

| Debug build and host workload | Starts | Median | p95 | Reported skipped frames |
| --- | ---: | ---: | ---: | ---: |
| Starting working tree | 30 | 54 ms | 168 ms | 968 |
| Updated build amid other work | 30 | 113 ms | 209 ms | 1,610 |
| Before changing playback order, other emulators stopped | 30 | 77.5 ms | 224 ms | 1,096 |
| Immediate first tone, other emulators stopped | 30 | 39 ms | 125 ms | 1,155 |

The service now starts the generated tone after publishing the full-screen notification and before sending the additional activity launch request. Only repeat tones wait on the handler. The ringtone provider still runs off the main thread. The last two rows give the closest comparison. Host conditions varied between runs. These are emulator measurements, and the initial debug alarm tests bring Home to the foreground.

**Rendering still needs work.** In the starting and final runs Android reported 528 and 1,089 skipped frames respectively before alarm delivery, then 440 and 66 afterward. Median first Home display across six batches rose from 1,443 to 2,504.5 ms. The wake screen median across 30 launches rose from 235 to 284.5 ms. The playback change improved both display medians relative to the preceding build, which measured 2,609.5 and 315.5 ms. The original display times remain a target. Profile Home composition and avatar drawing on the same phone before drawing conclusions about user-facing startup.

Reproduce these measurements with [the timing instructions](TESTING.md#compare-alarm-start-timings). The local API 36 evidence folders for the baseline end in 103915 through 104251. The three follow-up batches span 140638–140924, 142106–142331 and 142433–142701 respectively.

In a separate minified release check on API 36, six force-stopped launches with microphone and notification permissions pre-granted reported 757–934 ms to display Home, with a median of 808.5 ms. That screen included the exact alarm permission prompt. There is no matched release baseline. A single memory sample after the sixth launch showed 38,682 KiB total PSS. With no key or habits configured, the first chapter opened from **I’m up** and the ridge choice survived a force-stop and relaunch.

The final API 36 suite logged 27 successful recognizer results with a median of 55 ms, 53 completed mock model requests with a median of 43 ms and nine speech synthesis starts with a median of 46 ms. These are separate test events. They cannot be added to estimate a live conversation delay.

## What still needs a phone

Before rollout, check physical speaker output and vibration, a secure reboot before first unlock, overlapping alarms, and a 30-minute sunrise under normal battery restrictions. Check TalkBack and large text on the new controls. Compare battery, peak memory, Home query counts, Stop and Snooze response, and speech-end to audible reply on matched hardware with streaming on and off. The automated voice tests use scripted inputs and mock responses. No live provider credentials were used.

No store upload or rollout was performed. Existing alarms start with sunrise and learning disabled. An opted-in alarm can change only its greeting length. The seven-chapter story loops and extra dialogue requires separate consent and a tap. Keep schema 10 when disabling the features.
