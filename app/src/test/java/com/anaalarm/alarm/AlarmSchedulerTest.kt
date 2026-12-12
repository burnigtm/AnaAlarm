package com.anaalarm.alarm

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.anaalarm.data.AlarmEntity
import com.anaalarm.data.AlarmSource
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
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
    private val rows = FakeAlarmSource()
    private var widgetRefreshes = 0

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        alarmManager = mockk(relaxed = true)
        scheduler = AlarmScheduler(
            context = context,
            alarmManager = alarmManager,
            directBootPreferencesName = TEST_DIRECT_BOOT_PREFERENCES,
            alarmSource = { rows },
            scope = CoroutineScope(Dispatchers.Unconfined),
            refreshWidgets = { widgetRefreshes++ }
        )
        scheduler.clearDirectBootStoreForTest()
    }

    @Test
    fun `five minute snooze crossing autumn clock change is five elapsed minutes`() {
        val previous = java.util.TimeZone.getDefault()
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("America/New_York"))
            every { alarmManager.canScheduleExactAlarms() } returns true
            val alarm = AlarmEntity(id = 456, hour = 1, minute = 58, snoozeMinutes = 5)
            scheduler.schedule(alarm)
            val first = LocalDateTime.of(2026, 11, 1, 1, 58)
            val expected = java.time.Instant.parse("2026-11-01T06:03:00Z").toEpochMilli()
            val standard = scheduler.scheduleSnooze(alarm, first.atZone(java.time.ZoneId.systemDefault()).toInstant()) as AlarmScheduleResult.Scheduled
            val locked = scheduler.scheduleDirectBootSnooze(alarm.id, first.atZone(java.time.ZoneId.systemDefault()).toInstant()) as AlarmScheduleResult.Scheduled
            assertEquals(expected, standard.triggerAtMillis)
            assertEquals(expected, locked.triggerAtMillis)
            for (stamp in listOf("2026-11-01T06:01:00Z", "2026-03-08T06:58:00Z")) {
                val instant = java.time.Instant.parse(stamp)
                val result = scheduler.scheduleSnooze(alarm, instant) as AlarmScheduleResult.Scheduled
                assertEquals(300_000L, result.triggerAtMillis - instant.toEpochMilli())
            }
        } finally {
            java.util.TimeZone.setDefault(previous)
        }
    }

    @Test
    fun `sunrise has a separate operation and never changes alarm clock registration`() {
        every { alarmManager.canScheduleExactAlarms() } returns true
        assertEquals(null, Sunrise.start(50000L, 0))
        assertEquals(null, Sunrise.start(50000L, 11))
        for (minutes in listOf(5, 10, 15, 30)) {
            assertEquals((5L - minutes) * 60_000L, Sunrise.start(300_000L, minutes))
        }
        val then = LocalDateTime.now().plusHours(2)
        val alarm = AlarmEntity(723, then.hour, then.minute, sunriseMinutes = 15)
        val real = scheduler.schedule(alarm) as AlarmScheduleResult.Scheduled
        val preview = slot<PendingIntent>()
        verify(exactly = 1) { alarmManager.setAlarmClock(any(), any()) }
        verify { alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, real.triggerAtMillis - 900000, capture(preview)) }
        assertEquals(SunriseReceiver::class.java.name, shadowOf(preview.captured).savedIntent.component?.className)
        scheduler.cancel(alarm)
        verify { alarmManager.cancel(preview.captured) }
    }

    @Test
    fun `preview registration failure preserves real alarm and snooze skips sunrise`() {
        every { alarmManager.canScheduleExactAlarms() } returns true
        every { alarmManager.setExactAndAllowWhileIdle(any(), any(), any()) } throws SecurityException()
        val then = LocalDateTime.now().plusHours(2)
        val alarm = AlarmEntity(724, then.hour, then.minute, sunriseMinutes = 30)
        val real = scheduler.schedule(alarm)
        assertTrue(real is AlarmScheduleResult.Scheduled)
        assertTrue(scheduler.scheduleSnooze(alarm) is AlarmScheduleResult.Scheduled)
        verify(exactly = 2) { alarmManager.setAlarmClock(any(), any()) }
        verify(exactly = 1) { alarmManager.setExactAndAllowWhileIdle(any(), any(), any()) }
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
        val result = scheduler.scheduleSnooze(alarm, now.atZone(java.time.ZoneId.systemDefault()).toInstant())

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

        val first = scheduler.scheduleDirectBootSnooze(71, now.atZone(java.time.ZoneId.systemDefault()).toInstant())
        val second = scheduler.scheduleDirectBootSnooze(71, now.plusMinutes(12).atZone(java.time.ZoneId.systemDefault()).toInstant())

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
            scheduler.scheduleSnooze(capped, now.atZone(java.time.ZoneId.systemDefault()).toInstant())::class
        )
        assertTrue(scheduler.canSnooze(80))
        assertEquals(
            AlarmScheduleResult.Scheduled::class,
            scheduler.scheduleSnooze(capped, now.atZone(java.time.ZoneId.systemDefault()).toInstant())::class
        )
        assertFalse(scheduler.canSnooze(80))

        val third = scheduler.scheduleSnooze(capped, now.atZone(java.time.ZoneId.systemDefault()).toInstant())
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
            val result = scheduler.scheduleSnooze(unlimited, now.plusMinutes(index * 5L).atZone(java.time.ZoneId.systemDefault()).toInstant())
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

    @Test
    fun `unlock reconcile retires a one shot that fired while locked and does not rearm it`() = runBlocking {
        every { alarmManager.canScheduleExactAlarms() } returns true
        val oneShot = AlarmEntity(id = 74, hour = 7, minute = 15, days = 0)
        rows.put(oneShot)
        scheduler.schedule(oneShot)
        scheduler.handleDirectBootFiredAlarm(74)

        scheduler.reconcileUnlockedNow()

        assertFalse(rows.get(74)!!.enabled)
        assertTrue(scheduler.directBootSnapshot(74)!!.retirementAcknowledged)
        verify(exactly = 1) { alarmManager.setAlarmClock(any(), any()) }
    }

    @Test
    fun `unlocked delivery disables a one shot in storage and rearms a repeating alarm`() = runBlocking {
        every { alarmManager.canScheduleExactAlarms() } returns true
        rows.put(AlarmEntity(id = 75, hour = 7, minute = 0, days = 0))
        rows.put(AlarmEntity(id = 76, hour = 7, minute = 0, days = 0b0111110))

        assertEquals(FiredAlarmResult.OneShotDisabled, scheduler.handleFiredAlarm(75))
        val repeating = scheduler.handleFiredAlarm(76)

        assertFalse(rows.get(75)!!.enabled)
        assertTrue((repeating as FiredAlarmResult.RepeatingRearmed).result is AlarmScheduleResult.Scheduled)
        assertEquals(FiredAlarmResult.AlarmNotFound, scheduler.handleFiredAlarm(404))
    }

    @Test
    fun `reconcile cancels alarms that disappeared from storage`() = runBlocking {
        every { alarmManager.canScheduleExactAlarms() } returns true
        val kept = AlarmEntity(id = 77, hour = 6, minute = 0, days = 0b0111110)
        val deleted = AlarmEntity(id = 78, hour = 6, minute = 30, days = 0b0111110)
        rows.put(kept)
        scheduler.schedule(kept)
        scheduler.schedule(deleted)

        val results = scheduler.reconcileUnlockedNow()

        assertEquals(1, results.size)
        assertEquals(null, scheduler.directBootSnapshot(78))
        assertTrue(scheduler.directBootSnapshot(77)!!.enabledForRearm)
    }

    @Test
    fun `a schedule change refreshes the widget`() {
        every { alarmManager.canScheduleExactAlarms() } returns true
        widgetRefreshes = 0
        scheduler.schedule(AlarmEntity(id = 83, hour = 7, minute = 0, days = 0b0111110))
        assertEquals(1, widgetRefreshes)
        scheduler.cancel(AlarmEntity(id = 83, hour = 7, minute = 0, days = 0b0111110))
        assertEquals(2, widgetRefreshes)
    }

    @Test
    fun `reconcile refreshes the widget once however many alarms change`() = runBlocking {
        every { alarmManager.canScheduleExactAlarms() } returns true
        (84L..88L).forEach { rows.put(AlarmEntity(id = it, hour = 6, minute = (it - 80).toInt(), days = 0b0111110)) }
        scheduler.schedule(AlarmEntity(id = 89, hour = 6, minute = 0, days = 0b0111110))
        widgetRefreshes = 0

        scheduler.reconcileUnlockedNow()

        assertEquals(1, widgetRefreshes)
        verify(exactly = 6) { alarmManager.setAlarmClock(any(), any()) }
    }

    @Test
    fun `locked boot re-arm refreshes the widget once`() {
        every { alarmManager.canScheduleExactAlarms() } returns true
        (90L..92L).forEach { scheduler.schedule(AlarmEntity(id = it, hour = 6, minute = 0, days = 0b0111110)) }
        widgetRefreshes = 0

        assertEquals(3, scheduler.rescheduleDirectBootNow().size)
        assertEquals(1, widgetRefreshes)
    }

    @Test
    fun `disabling while startup reads cannot rearm a stale copy`() = runBlocking {
        every { alarmManager.canScheduleExactAlarms() } returns true
        val enabled = AlarmEntity(491, 7, 20, days = 127)
        rows.put(enabled)
        val captured = kotlinx.coroutines.CompletableDeferred<Unit>()
        val resume = kotlinx.coroutines.CompletableDeferred<Unit>()
        rows.onRead = { captured.complete(Unit); resume.await() }
        val startup = scheduler.rescheduleAll()
        captured.await()
        val disable = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            mutateAlarm {
                rows.setAlarmEnabled(enabled.id, false)
                scheduler.cancel(enabled)
            }
        }
        assertFalse(disable.isCompleted)
        resume.complete(Unit)
        startup.join()
        disable.join()
        assertFalse(rows.get(enabled.id)!!.enabled)
        assertEquals(null, scheduler.directBootSnapshot(enabled.id))
    }

    private class FakeAlarmSource : AlarmSource {
        private val alarms = linkedMapOf<Long, AlarmEntity>()
        fun put(alarm: AlarmEntity) { alarms[alarm.id] = alarm }
        fun get(id: Long) = alarms[id]
        override suspend fun getAlarm(id: Long) = alarms[id]
        override suspend fun setAlarmEnabled(id: Long, enabled: Boolean) {
            alarms[id]?.let { alarms[id] = it.copy(enabled = enabled) }
        }
        var onRead: suspend () -> Unit = {}
        override suspend fun getEnabledAlarms() = alarms.values.filter { it.enabled }.also { onRead() }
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
