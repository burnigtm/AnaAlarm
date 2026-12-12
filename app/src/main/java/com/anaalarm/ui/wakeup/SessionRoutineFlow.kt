package com.anaalarm.ui.wakeup

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.anaalarm.AnaAlarmApp
import com.anaalarm.R
import com.anaalarm.ui.avatar.AvatarMood
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Offline morning-routine mode: habit check-ins, then one priority for the day, with no model
 * requests. [MorningRoutine] is the pure progression; this class persists each step before
 * advancing it and owns the routine's observable UI state.
 */
internal class SessionRoutineFlow(
    private val app: AnaAlarmApp,
    private val scope: CoroutineScope,
    private val timing: SessionTiming,
    private val host: Host
) {
    interface Host {
        fun isClosing(): Boolean
        fun hasActiveChallenge(): Boolean
        var status: SessionStatus
        var errorText: String?
        var aiText: String
        var lastUserText: String
        var textInputActive: Boolean
        fun localized(id: Int, vararg args: Any): String
        fun speak(text: String)
        fun activateSilentTtsFallback()
        fun cancelListenCycle(stopRecognizer: Boolean)
        fun react(mood: AvatarMood)
    }

    var active by mutableStateOf(false)
        private set
    var habit by mutableStateOf<String?>(null)
        private set
    var progress by mutableStateOf("")
        private set
    var finished by mutableStateOf(false)
        private set

    private var routine: MorningRoutine? = null
    private var job: Job? = null

    /** True when a spoken "done"/"skip" applies to the current habit. */
    val awaitingHabitAnswer: Boolean get() = active && habit != null

    /** Enters routine mode with today's not-yet-done habits. */
    suspend fun begin(habits: List<String>) {
        active = true
        val done = app.memoryStore.habitsForDate(timing.today()).filter { it.done }.map { it.name }.toSet()
        routine = MorningRoutine(habits, done)
    }

    fun showPrompt(ttsReady: Boolean = app.speechOutput.isReady) {
        val current = routine ?: return
        host.errorText = null
        habit = current.habit
        finished = current.finished
        progress = host.localized(R.string.routine_progress, current.index, current.total)
        val prompt = when {
            current.finished -> host.localized(R.string.routine_finished)
            current.habit != null -> host.localized(R.string.routine_habit_prompt, current.habit.orEmpty())
            else -> host.localized(R.string.routine_priority_prompt)
        }
        if (ttsReady) host.speak(prompt) else { host.aiText = prompt; host.activateSilentTtsFallback() }
    }

    fun advance(completed: Boolean) {
        val current = routine ?: return
        val pending = current.habit ?: return
        if (host.isClosing() || host.hasActiveChallenge() || host.status != SessionStatus.LISTENING ||
            job?.isActive == true
        ) return
        host.cancelListenCycle(true)
        host.status = SessionStatus.THINKING
        job = scope.launch {
            try {
                if (completed) {
                    val day = timing.today()
                    app.memoryStore.setHabitDone(pending, day, true)
                    // An optional adventure must never undo a successfully saved habit.
                    runCatching { app.memoryStore.mornings.unlock(day.toString()) }
                }
                if (host.isClosing() || host.hasActiveChallenge()) return@launch
                current.advance()
                host.react(if (completed) AvatarMood.HAPPY else AvatarMood.ACKNOWLEDGING)
                showPrompt()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { storageFailed() }
        }
    }

    /** Free speech in routine mode: a hint while a habit is pending, otherwise the day's priority. */
    fun onSpeech(text: String) {
        if (habit != null) {
            host.cancelListenCycle(true)
            host.speak(host.localized(R.string.routine_answer_hint))
        } else {
            savePriority(text)
        }
    }

    fun cancel() {
        job?.cancel()
        job = null
    }

    private fun savePriority(text: String) {
        if (text.isBlank() || job?.isActive == true) return
        host.cancelListenCycle(true)
        host.status = SessionStatus.THINKING
        host.lastUserText = text.trim()
        job = scope.launch {
            try {
                app.memoryStore.savePriority(text, timing.today())
                if (host.isClosing() || host.hasActiveChallenge()) return@launch
                routine?.finish()
                host.react(AvatarMood.HAPPY)
                showPrompt()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { storageFailed() }
        }
    }

    private fun storageFailed() {
        if (host.isClosing() || host.hasActiveChallenge()) return
        host.errorText = app.getString(R.string.routine_save_failed)
        host.status = SessionStatus.LISTENING
        host.textInputActive = true
        host.react(AvatarMood.REASSURING)
    }
}
