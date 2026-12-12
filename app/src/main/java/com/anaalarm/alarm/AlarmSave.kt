package com.anaalarm.alarm

import com.anaalarm.data.AlarmEntity
import com.anaalarm.data.MemoryStore
import kotlinx.coroutines.CancellationException

private class RegistrationRejected(val failure: AlarmScheduleResult.Failed) : Exception()

/** Room rolls back the row and ratings. AlarmManager and the boot mirror need compensation
 * under the same writer lock, including when committing the transaction itself fails. */
internal suspend fun AlarmScheduler.saveEditedAlarm(
    memory: MemoryStore,
    draft: AlarmEntity
): AlarmScheduleResult = mutateAlarm {
    var attempted: AlarmEntity? = null
    var previous: AlarmEntity? = null
    try {
        if (draft.id != 0L) {
            previous = memory.getAlarm(draft.id)
                ?: return@mutateAlarm AlarmScheduleResult.Failed(AlarmScheduleResult.Failed.Reason.ALARM_NOT_FOUND)
        }
        memory.saveAlarmAtomically(draft) { saved ->
            attempted = saved
            val result = schedule(saved)
            if (result is AlarmScheduleResult.Failed) throw RegistrationRejected(result)
            result
        }
    } catch (error: Exception) {
        attempted?.let { saved ->
            val old = previous
            if (old == null) {
                runCatching { cancel(saved) }.onFailure { rescheduleAll() }
            } else {
                val restored = runCatching { schedule(old) }.getOrNull()
                if (restored == null || restored is AlarmScheduleResult.Failed) {
                    // A failed restore must not leave the new time armed.
                    runCatching { cancelRegular(saved) }
                    rescheduleAll()
                }
            }
        }
        when (error) {
            is CancellationException -> throw error
            is RegistrationRejected -> error.failure
            else -> AlarmScheduleResult.Failed(AlarmScheduleResult.Failed.Reason.SYSTEM_ERROR, error)
        }
    }
}
