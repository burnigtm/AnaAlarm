package com.anaalarm.alarm

import android.content.Context
import android.content.Intent
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AlarmReceiverTest {

    @Test
    fun `private scheduled action is accepted in release and debug builds`() {
        assertTrue(AlarmReceiver.accepts(AlarmReceiver.ACTION_SCHEDULED_ALARM, false))
        assertTrue(AlarmReceiver.accepts(AlarmReceiver.ACTION_SCHEDULED_ALARM, true))
    }

    @Test
    fun `adb fire action is accepted only in debug builds`() {
        assertFalse(AlarmReceiver.accepts(AlarmReceiver.ACTION_DEBUG_FIRE_ALARM, false))
        assertTrue(AlarmReceiver.accepts(AlarmReceiver.ACTION_DEBUG_FIRE_ALARM, true))
    }

    @Test
    fun `unknown or missing actions are rejected`() {
        assertFalse(AlarmReceiver.accepts(null, true))
        assertFalse(AlarmReceiver.accepts("com.anaalarm.action.UNKNOWN", true))
    }

    @Test
    fun `snooze delivery skips regular one-shot or repeat handling`() {
        assertFalse(AlarmReceiver.shouldHandleRegularScheduleAfterFire(isSnooze = true))
        assertTrue(AlarmReceiver.shouldHandleRegularScheduleAfterFire(isSnooze = false))
    }

    @Test
    fun `credential storage is never selected before first unlock`() {
        assertTrue(AlarmReceiver.shouldUseDirectBootState(userUnlocked = false))
        assertFalse(AlarmReceiver.shouldUseDirectBootState(userUnlocked = true))
    }

    @Test
    fun `startup reconcile waits only when an alarm delivery started the process`() {
        assertEquals(0L, AlarmReceiver.startupReconcileDelayMs(deliveredThisProcess = false))
        assertTrue(AlarmReceiver.startupReconcileDelayMs(deliveredThisProcess = true) >= 5_000L)
    }

    @Test
    fun `an accepted delivery marks the process before any storage work`() {
        val intent = mockk<Intent> {
            every { action } returns AlarmReceiver.ACTION_SCHEDULED_ALARM
            every { getLongExtra(AlarmReceiver.EXTRA_ALARM_ID, -1L) } returns 5L
        }
        AlarmReceiver.deliveredThisProcess = false
        try {
            // A non-app context returns right after marking, so no scheduler or service runs.
            AlarmReceiver().onReceive(mockk<Context>(relaxed = true), intent)
            assertTrue(AlarmReceiver.deliveredThisProcess)
        } finally {
            AlarmReceiver.deliveredThisProcess = false
        }
    }

    @Test
    fun `a rejected broadcast does not mark the process`() {
        val intent = mockk<Intent> { every { action } returns "com.example.OTHER" }
        AlarmReceiver.deliveredThisProcess = false
        AlarmReceiver().onReceive(mockk<Context>(relaxed = true), intent)
        assertFalse(AlarmReceiver.deliveredThisProcess)
    }
}
