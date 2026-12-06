package com.anaalarm.alarm

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.anaalarm.data.AlarmEntity
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.LocalDateTime

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AlarmSchedulerTest {

    private lateinit var alarmManager: AlarmManager
    private lateinit var scheduler: AlarmScheduler

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        alarmManager = mockk(relaxed = true)
        scheduler = AlarmScheduler(
            context = context,
            alarmManager = alarmManager,
            directBootPreferencesName = TEST_DIRECT_BOOT_PREFERENCES
        )
        scheduler.clearDirectBootStoreForTest()
    }

    @Test
    fun `permission denial is returned and no alarm is registered`() {
        every { alarmManager.canScheduleExactAlarms() } returns false

        val result = scheduler.schedule(AlarmEntity(id = 1, hour = 7, minute = 30))

        assertEquals(
            AlarmScheduleResult.Failed.Reason.EXACT_ALARM_PERMISSION_REQUIRED,
            (result as AlarmScheduleResult.Failed).reason
        )
        verify(exactly = 0) { alarmManager.setAlarmClock(any(), any()) }
    }

    @Test
    fun `invalid alarm data is reported without touching AlarmManager`() {
        every { alarmManager.canScheduleExactAlarms() } returns true

        val result = scheduler.schedule(AlarmEntity(id = 2, hour = 25, minute = 0))

        assertEquals(
            AlarmScheduleResult.Failed.Reason.INVALID_ALARM,
            (result as AlarmScheduleResult.Failed).reason
        )
        verify(exactly = 0) { alarmManager.setAlarmClock(any(), any()) }
    }

    @Test
    fun `disabled alarm cancels pending intents and reports cancelled`() {
        val result = scheduler.schedule(
            AlarmEntity(id = 3, hour = 8, minute = 0, enabled = false)
        )

        assertEquals(AlarmScheduleResult.Cancelled, result)
        verify(exactly = 3) { alarmManager.cancel(any<PendingIntent>()) }
    }

    @Test
    fun `post-fire regular cleanup preserves a newly scheduled snooze`() {
        val cancelled = mutableListOf<PendingIntent>()
        val alarm = AlarmEntity(id = 31, hour = 8, minute = 0)

        scheduler.cancelRegular(alarm)

        verify(exactly = 2) { alarmManager.cancel(capture(cancelled)) }
        assertTrue(
            cancelled.none {
                shadowOf(it).savedIntent.getBooleanExtra(AlarmReceiver.EXTRA_IS_SNOOZE, false)
            }
        )
    }

    @Test
    fun `scheduled PendingIntent uses the private production action`() {
        every { alarmManager.canScheduleExactAlarms() } returns true
        val operation = slot<PendingIntent>()

        val result = scheduler.schedule(AlarmEntity(id = 4, hour = 9, minute = 15))

        assertTrue(result is AlarmScheduleResult.Scheduled)
        verify { alarmManager.setAlarmClock(any(), capture(operation)) }
        val savedIntent = shadowOf(operation.captured).savedIntent
        assertEquals(AlarmReceiver.ACTION_SCHEDULED_ALARM, savedIntent.action)
        assertEquals(AlarmReceiver::class.java.name, savedIntent.component?.className)
    }

    @Test
    fun `snooze uses its own exact PendingIntent and persisted duration`() {
        every { alarmManager.canScheduleExactAlarms() } returns true
        val operations = mutableListOf<PendingIntent>()
        val alarm = AlarmEntity(id = 5, hour = 9, minute = 15, snoozeMinutes = 12)
        val now = LocalDateTime.of(2026, 8, 2, 7, 30, 45)

        scheduler.schedule(alarm)
        val result = scheduler.scheduleSnooze(alarm, now)

        verify(exactly = 2) { alarmManager.setAlarmClock(any(), capture(operations)) }
        val regularShadow = shadowOf(operations[0])
        val snoozeShadow = shadowOf(operations[1])
        assertTrue(result is AlarmScheduleResult.Scheduled)
        assertEquals(now.plusMinutes(12), (result as AlarmScheduleResult.Scheduled).triggerAt)
        assertTrue(snoozeShadow.savedIntent.getBooleanExtra(AlarmReceiver.EXTRA_IS_SNOOZE, false))
        assertEquals(AlarmReceiver.ACTION_SCHEDULED_ALARM, snoozeShadow.savedIntent.action)
        assertTrue(regularShadow.requestCode != snoozeShadow.requestCode)
    }

    @Test
    fun `invalid snooze duration is rejected`() {
        every { alarmManager.canScheduleExactAlarms() } returns true
        val alarm = AlarmEntity(id = 6, hour = 10, minute = 0, snoozeMinutes = 0)

        val result = scheduler.scheduleSnooze(alarm)

        assertEquals(
            AlarmScheduleResult.Failed.Reason.INVALID_ALARM,
            (result as AlarmScheduleResult.Failed).reason
        )
        verify(exactly = 0) { alarmManager.setAlarmClock(any(), any()) }
    }

    @Test
    fun `enabled schedules are mirrored and cancellation removes the mirror`() {
        every { alarmManager.canScheduleExactAlarms() } returns true
        val alarm = AlarmEntity(id = 70, hour = 6, minute = 40, days = 2, snoozeMinutes = 13)

        scheduler.schedule(alarm)

        assertEquals(
            DirectBootAlarm(70, 6, 40, 2, 13),
            scheduler.directBootSnapshot(70)
        )

        scheduler.cancel(alarm)
        assertEquals(null, scheduler.directBootSnapshot(70))
    }

    @Test
    fun `locked one shot retires without rearming and can be snoozed repeatedly`() {
        every { alarmManager.canScheduleExactAlarms() } returns true
        val alarm = AlarmEntity(id = 71, hour = 7, minute = 15, days = 0, snoozeMinutes = 12)
        val now = LocalDateTime.of(2026, 8, 2, 6, 0)
        scheduler.schedule(alarm)

        assertEquals(FiredAlarmResult.OneShotDisabled, scheduler.handleDirectBootFiredAlarm(71))
        assertFalse(scheduler.directBootSnapshot(71)!!.enabledForRearm)
        scheduler.rescheduleDirectBootNow()
        verify(exactly = 1) { alarmManager.setAlarmClock(any(), any()) }

        val first = scheduler.scheduleDirectBootSnooze(71, now)
        val second = scheduler.scheduleDirectBootSnooze(71, now.plusMinutes(12))

        assertEquals(now.plusMinutes(12), (first as AlarmScheduleResult.Scheduled).triggerAt)
        assertEquals(now.plusMinutes(24), (second as AlarmScheduleResult.Scheduled).triggerAt)
        verify(exactly = 3) { alarmManager.setAlarmClock(any(), any()) }
    }

    @Test
    fun `stale reconcile schedule does not rearm a one shot that just fired`() {
        every { alarmManager.canScheduleExactAlarms() } returns true
        val oneShot = AlarmEntity(id = 73, hour = 7, minute = 15, days = 0)
        scheduler.schedule(oneShot)
        scheduler.handleDirectBootFiredAlarm(73)

        // Startup reconcile read Room before AlarmReceiver's async disable and re-schedules it.
        val result = scheduler.schedule(oneShot)

        assertFalse(result is AlarmScheduleResult.Scheduled)
        assertFalse(scheduler.directBootSnapshot(73)!!.enabledForRearm)
        verify(exactly = 1) { alarmManager.setAlarmClock(any(), any()) }
    }

    @Test
    fun `locked repeating alarm is rearmed from the device snapshot`() {
        every { alarmManager.canScheduleExactAlarms() } returns true
        val alarm = AlarmEntity(id = 72, hour = 8, minute = 5, days = 0b0111110)
        scheduler.schedule(alarm)

        val result = scheduler.handleDirectBootFiredAlarm(72)

        assertTrue(result is FiredAlarmResult.RepeatingRearmed)
        assertTrue(scheduler.directBootSnapshot(72)!!.enabledForRearm)
        verify(exactly = 2) { alarmManager.setAlarmClock(any(), any()) }
    }

    @Test
    fun `snooze cap blocks further snoozes and reports a typed reason`() {
        every { alarmManager.canScheduleExactAlarms() } returns true
        val now = LocalDateTime.of(2026, 8, 2, 6, 0)
        val capped = AlarmEntity(
            id = 80, hour = 7, minute = 0, days = 0,
            snoozeMinutes = 5, maxSnoozes = 2
        )
        scheduler.schedule(capped)

        assertTrue(scheduler.canSnooze(80))
        assertEquals(
            AlarmScheduleResult.Scheduled::class,
            scheduler.scheduleSnooze(capped, now)::class
        )
        assertTrue(scheduler.canSnooze(80))
        assertEquals(
            AlarmScheduleResult.Scheduled::class,
            scheduler.scheduleSnooze(capped, now)::class
        )
        assertFalse(scheduler.canSnooze(80))

        val third = scheduler.scheduleSnooze(capped, now)
        assertEquals(
            AlarmScheduleResult.Failed.Reason.SNOOZE_LIMIT_REACHED,
            (third as AlarmScheduleResult.Failed).reason
        )
        // The rejected attempt must not register another system alarm.
        verify(exactly = 3) { alarmManager.setAlarmClock(any(), any()) }
    }

    @Test
    fun `unlimited alarms never hit the snooze cap`() {
        every { alarmManager.canScheduleExactAlarms() } returns true
        val now = LocalDateTime.of(2026, 8, 2, 6, 0)
        val unlimited = AlarmEntity(
            id = 81, hour = 7, minute = 0, days = 0,
            snoozeMinutes = 5, maxSnoozes = 0
        )
        scheduler.schedule(unlimited)

        repeat(4) { index ->
            val result = scheduler.scheduleSnooze(unlimited, now.plusMinutes(index * 5L))
            assertTrue(result is AlarmScheduleResult.Scheduled)
            assertTrue(scheduler.canSnooze(81))
        }
    }

    @Test
    fun `a fresh delivery resets the snooze budget`() {
        every { alarmManager.canScheduleExactAlarms() } returns true
        val repeating = AlarmEntity(
            id = 82, hour = 7, minute = 0, days = 0b0111110,
            snoozeMinutes = 5, maxSnoozes = 1
        )
        scheduler.schedule(repeating)
        scheduler.scheduleSnooze(repeating)
        assertFalse(scheduler.canSnooze(82))

        // The next regular firing (direct-boot path; same reset runs unlocked) starts a new budget.
        val result = scheduler.handleDirectBootFiredAlarm(82)
        assertTrue(result is FiredAlarmResult.RepeatingRearmed)
        assertTrue(scheduler.canSnooze(82))
    }

    private companion object {
        const val TEST_DIRECT_BOOT_PREFERENCES = "alarm_scheduler_test"
    }

    @Test fun `retired one shot enforces cap and pending snooze is rearmed after reboot`() {
        every { alarmManager.canScheduleExactAlarms() } returns true
        val alarm = AlarmEntity(id = 95, hour = 7, minute = 0, maxSnoozes = 1)
        scheduler.schedule(alarm)
        scheduler.handleDirectBootFiredAlarm(95)
        assertTrue(scheduler.scheduleSnooze(alarm) is AlarmScheduleResult.Scheduled)
        assertFalse(scheduler.canSnooze(95))
        assertTrue(scheduler.rescheduleDirectBootNow().single() is AlarmScheduleResult.Scheduled)
        scheduler.snoozeDelivered(95)
        assertFalse(scheduler.canSnooze(95))
        scheduler.completeWakeSequence(95)
        assertTrue(scheduler.directBootSnapshot(95)!!.wakeSequenceComplete)
        assertFalse(scheduler.directBootSnapshot(95)!!.enabledForRearm)
    }

    @Test fun `system alarm details intent targets MainActivity instead of wake session`() {
        every { alarmManager.canScheduleExactAlarms() } returns true
        val clock = slot<AlarmManager.AlarmClockInfo>()
        every { alarmManager.setAlarmClock(capture(clock), any()) } returns Unit
        scheduler.schedule(AlarmEntity(id = 96, hour = 7, minute = 0))
        val intent = shadowOf(clock.captured.showIntent).savedIntent
        assertEquals(com.anaalarm.MainActivity::class.java.name, intent.component!!.className)
        assertEquals(96L, intent.getLongExtra(com.anaalarm.MainActivity.EXTRA_EDIT_ALARM_ID, -1L))
    }
}
