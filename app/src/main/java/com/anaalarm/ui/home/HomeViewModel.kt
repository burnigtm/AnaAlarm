package com.anaalarm.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.anaalarm.alarm.AlarmScheduleResult
import com.anaalarm.alarm.AlarmScheduler
import com.anaalarm.alarm.AlarmTriggerCalculator
import com.anaalarm.data.AlarmEntity
import com.anaalarm.data.MemoryStore
import com.anaalarm.data.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.LocalDateTime

sealed interface HomeNotice {
    data object PrioritySaveFailed : HomeNotice
    /** Toggling or deleting an alarm failed in storage; the list keeps its last real state. */
    data object AlarmUpdateFailed : HomeNotice
    data class ScheduleFailed(val reason: AlarmScheduleResult.Failed.Reason) : HomeNotice
}

data class UpcomingAlarm(
    val hour: Int,
    val minute: Int,
    val triggerAt: LocalDateTime
)

class HomeViewModel(
    private val memory: MemoryStore,
    private val scheduler: AlarmScheduler,
    private val settingsStore: SettingsStore,
    private val today: () -> LocalDate = { LocalDate.now() }
) : ViewModel() {

    val alarms: StateFlow<List<AlarmEntity>> = memory.alarms
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private var recapDate: LocalDate? = null
    val upcomingAlarm: StateFlow<UpcomingAlarm?> = alarms
        .combine(minuteTicker()) { list, _ ->
            if (recapDate != today()) refreshRecap()
            upcoming(list, LocalDateTime.now())
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    private val _notices = MutableSharedFlow<HomeNotice>(extraBufferCapacity = 1)
    val notices = _notices.asSharedFlow()

    /** Today's durable conversation summary; null while there is nothing to recap yet. */
    private val _recap = MutableStateFlow<String?>(null)
    val recap: StateFlow<String?> = _recap.asStateFlow()
    private val _priority = MutableStateFlow<String?>(null)
    val priority: StateFlow<String?> = _priority.asStateFlow()

    /** Habit names already marked done today. */
    private val _habitsDone = MutableStateFlow<Set<String>>(emptySet())
    val habitsDone: StateFlow<Set<String>> = _habitsDone.asStateFlow()

    private val _streaks = MutableStateFlow<Map<String, Int>>(emptyMap())
    val streaks: StateFlow<Map<String, Int>> = _streaks.asStateFlow()

    private val _habitNames = MutableStateFlow<List<String>>(emptyList())
    val habitNames: StateFlow<List<String>> = _habitNames.asStateFlow()

    /** Species id of the user's wake-up buddy, shown beside the recap. */
    private val _buddy = MutableStateFlow(com.anaalarm.model.Avatars.DEFAULT)
    val buddy: StateFlow<String> = _buddy.asStateFlow()

    private var recapJob: kotlinx.coroutines.Job? = null

    init {
        // Settings outlive this screen: the Activity-scoped ViewModel stays alive while the
        // user edits Settings, so we collect the flow instead of snapshotting once in init.
        viewModelScope.launch {
            settingsStore.settings.collect { stored ->
                applyBuddyAndHabits(stored)
            }
        }
        // Wait for both Room snapshots before loading the recap. Subsequent changes
        // cancel an older refresh so stale reads cannot overwrite the newest result.
        viewModelScope.launch {
            memory.dailyLogs.combine(memory.priorities) { _, _ -> Unit }.collect { refreshRecap() }
        }
    }

    private fun applyBuddyAndHabits(stored: com.anaalarm.data.AppSettings) {
        _habitNames.value = stored.habits
        _buddy.value = com.anaalarm.model.Avatars.from(stored.avatar)
    }

    /** Reloads the recap card's inputs; cheap local queries, no network involved. */
    fun refreshRecap() {
        recapJob?.cancel()
        recapJob = viewModelScope.launch {
            val today = today()
            recapDate = today
            _priority.value = memory.priority(today)?.content
            _recap.value = memory.todaySummary().trim().ifBlank { null }
            _habitsDone.value = memory.habitsForDate(today)
                .filter { it.done }
                .map { it.name }
                .toSet()
            val stored = runCatching { settingsStore.settings.first() }.getOrNull()
            if (stored != null) applyBuddyAndHabits(stored)
            val names = _habitNames.value
            _streaks.value = runCatching {
                memory.habitStreaks(names, today)
            }.getOrDefault(emptyMap())
        }
    }

    fun savePriority(content: String) {
        viewModelScope.launch {
            runCatching { memory.savePriority(content, today()) }.onFailure { _notices.tryEmit(HomeNotice.PrioritySaveFailed) }
            refreshRecap()
        }
    }

    fun toggleHabit(name: String) {
        viewModelScope.launch {
            val nowDone = name !in _habitsDone.value
            runCatching {
                val day = today()
                memory.setHabitDone(name, day, nowDone)
                if (nowDone) memory.mornings.unlock(day.toString())
            }
            refreshRecap()
        }
    }

    fun deleteAlarm(alarm: AlarmEntity) {
        viewModelScope.launch {
            // Mirror commits and Room writes can throw; an uncaught failure here would crash
            // the app from viewModelScope instead of telling the user.
            try {
                com.anaalarm.alarm.mutateAlarm {
                    // If the database rejects deletion the current registration is still valid.
                    memory.deleteAlarm(alarm.id)
                    scheduler.cancel(alarm)
                    memory.mornings.reset(alarm.id)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                scheduler.rescheduleAll()
                _notices.emit(HomeNotice.AlarmUpdateFailed)
            }
        }
    }

    fun toggleAlarm(alarm: AlarmEntity) {
        viewModelScope.launch {
            try {
                val failure = com.anaalarm.alarm.mutateAlarm { applyToggle(alarm) }
                if (failure != null) _notices.emit(failure)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                scheduler.rescheduleAll()
                _notices.emit(HomeNotice.AlarmUpdateFailed)
            }
        }
    }

    private suspend fun applyToggle(alarm: AlarmEntity): HomeNotice? {
        val enabled = !alarm.enabled
        memory.setAlarmEnabled(alarm.id, enabled)
        val updated = memory.getAlarm(alarm.id) ?: alarm.copy(enabled = enabled)
        if (enabled) {
            val result = scheduler.schedule(updated)
            if (result is AlarmScheduleResult.Failed) {
                // The switch must represent reality: an alarm that the OS rejected is not
                // enabled. Keeping it disabled also prevents a misleading boot re-arm.
                memory.setAlarmEnabled(alarm.id, false)
                scheduler.cancel(updated)
                return HomeNotice.ScheduleFailed(result.reason)
            }
        } else {
            scheduler.cancel(updated)
        }
        return null
    }

    companion object {
        /**
         * Emits immediately and then once a minute so time-relative labels ("today", "tomorrow")
         * stay correct across midnight without waiting for an unrelated alarms-table change.
         */
        private fun minuteTicker() = flow {
            while (true) {
                emit(Unit)
                delay(60_000L)
            }
        }

        fun upcoming(alarms: List<AlarmEntity>, now: LocalDateTime): UpcomingAlarm? {
            return alarms
                .filter { it.enabled }
                .map { alarm ->
                    alarm to AlarmTriggerCalculator.nextTriggerTime(
                        alarm.hour,
                        alarm.minute,
                        alarm.days,
                        now
                    )
                }
                .minByOrNull { it.second }
                ?.let { (alarm, triggerAt) ->
                    UpcomingAlarm(hour = alarm.hour, minute = alarm.minute, triggerAt = triggerAt)
                }
        }
    }
}
