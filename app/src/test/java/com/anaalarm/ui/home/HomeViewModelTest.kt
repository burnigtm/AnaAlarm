package com.anaalarm.ui.home

import com.anaalarm.alarm.AlarmScheduler
import com.anaalarm.alarm.AlarmScheduleResult
import com.anaalarm.data.AlarmEntity
import com.anaalarm.data.AppSettings
import com.anaalarm.data.MemoryStore
import com.anaalarm.data.SettingsStore
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.time.LocalDateTime

@OptIn(ExperimentalCoroutinesApi::class)
class HomeViewModelTest {
    @Test fun `priority card refreshes across midnight while Home remains visible`() = runTest {
        var date = java.time.LocalDate.parse("2026-10-10")
        coEvery { memory.priority(date) } returns com.anaalarm.data.DailyPriorityEntity(date.toString(), "Today's plan", 1)
        coEvery { memory.priority(date.plusDays(1)) } returns null
        vm = HomeViewModel(memory, scheduler, settingsStore, today = { date })
        val visible = backgroundScope.launch { vm.upcomingAlarm.collect {} }
        runCurrent()
        assertEquals("Today's plan", vm.priority.value)
        date = date.plusDays(1)
        advanceTimeBy(60_001)
        runCurrent()
        assertEquals(null, vm.priority.value)
        visible.cancel(); runCurrent()
        advanceTimeBy(5001); runCurrent()
    }

    private val dispatcher = StandardTestDispatcher()
    private lateinit var memory: MemoryStore
    private lateinit var scheduler: AlarmScheduler
    private lateinit var settingsStore: SettingsStore
    private lateinit var vm: HomeViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        memory = mockk(relaxed = true)
        scheduler = mockk(relaxed = true)
        settingsStore = mockk()
        every { settingsStore.settings } returns flowOf(AppSettings(habits = listOf("stretch")))
        coEvery { memory.todaySummary() } returns ""
        coEvery { memory.habitsForDate(any()) } returns emptyList()
        coEvery { memory.habitStreaks(any(), any()) } returns emptyMap()
        every { memory.dailyLogs } returns flowOf(emptyList())
        every { memory.priorities } returns flowOf(emptyList())
        everyAlarms()
        vm = HomeViewModel(memory, scheduler, settingsStore)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun everyAlarms() {
        every { memory.alarms } returns MutableStateFlow(emptyList())
    }

    @Test
    fun `backlogged snackbars do not block alarm writers`() = runTest {
        val hold = kotlinx.coroutines.CompletableDeferred<Unit>()
        val collector = backgroundScope.launch { vm.notices.collect { hold.await() } }
        runCurrent()
        val alarm = AlarmEntity(8, 6, 30, enabled = false)
        coEvery { memory.getAlarm(8) } returns alarm.copy(enabled = true)
        every { scheduler.schedule(any()) } returns AlarmScheduleResult.Failed(
            AlarmScheduleResult.Failed.Reason.EXACT_ALARM_PERMISSION_REQUIRED)
        // One notice is being displayed, one is buffered, and the third suspends.
        repeat(3) { vm.toggleAlarm(alarm); runCurrent() }
        var acquired = false
        launch { com.anaalarm.alarm.mutateAlarm { acquired = true } }
        runCurrent()
        val acquiredBeforeDismissal = acquired
        hold.complete(Unit)
        runCurrent()
        collector.cancel()
        assertEquals(true, acquiredBeforeDismissal)
        verify(exactly = 3) { scheduler.cancel(any()) }
    }

    @Test
    fun `failed database deletion leaves alarm registered`() = runTest {
        coEvery { memory.deleteAlarm(3L) } throws IllegalStateException("write failed")
        vm.deleteAlarm(AlarmEntity(id = 3, hour = 7, minute = 0))
        advanceUntilIdle()
        verify(exactly = 0) { scheduler.cancel(any()) }
    }

    @Test
    fun `deleteAlarm deletes from store and cancels scheduler`() = runTest {
        val alarm = AlarmEntity(id = 3, hour = 7, minute = 0, enabled = true)

        vm.deleteAlarm(alarm)
        advanceUntilIdle()

        verify { scheduler.cancel(alarm) }
        coVerify { memory.deleteAlarm(3) }
    }

    @Test
    fun `toggleAlarm off cancels pending alarm`() = runTest {
        val alarm = AlarmEntity(id = 5, hour = 8, minute = 15, enabled = true)
        coEvery { memory.getAlarm(5) } returns alarm.copy(enabled = false)

        vm.toggleAlarm(alarm)
        advanceUntilIdle()

        coVerify { memory.setAlarmEnabled(5, false) }
        verify { scheduler.cancel(any()) }
        verify(exactly = 0) { scheduler.schedule(any()) }
    }

    @Test
    fun `toggleAlarm on schedules alarm`() = runTest {
        val alarm = AlarmEntity(id = 5, hour = 8, minute = 15, enabled = false)
        val enabled = alarm.copy(enabled = true)
        coEvery { memory.getAlarm(5) } returns enabled
        every { scheduler.schedule(enabled) } returns AlarmScheduleResult.Scheduled(
            LocalDateTime.of(2026, 8, 3, 8, 15),
            1L
        )

        vm.toggleAlarm(alarm)
        advanceUntilIdle()

        coVerify { memory.setAlarmEnabled(5, true) }
        verify { scheduler.schedule(enabled) }
    }

    @Test
    fun `toggleAlarm rolls back enabled state when system scheduling fails`() = runTest {
        val alarm = AlarmEntity(id = 7, hour = 9, minute = 0, enabled = false)
        val enabled = alarm.copy(enabled = true)
        coEvery { memory.getAlarm(7) } returns enabled
        every { scheduler.schedule(enabled) } returns AlarmScheduleResult.Failed(
            AlarmScheduleResult.Failed.Reason.EXACT_ALARM_PERMISSION_REQUIRED
        )

        val collected = mutableListOf<HomeNotice>()
        val job = launch { vm.notices.collect { collected.add(it) } }

        vm.toggleAlarm(alarm)
        advanceUntilIdle()
        job.cancel()

        coVerify { memory.setAlarmEnabled(7, true) }
        coVerify { memory.setAlarmEnabled(7, false) }
        verify { scheduler.cancel(enabled) }
        assertEquals(
            listOf(
                HomeNotice.ScheduleFailed(
                    AlarmScheduleResult.Failed.Reason.EXACT_ALARM_PERMISSION_REQUIRED
                )
            ),
            collected
        )
    }

    @Test
    fun `upcoming picks the soonest enabled alarm`() {
        val now = LocalDateTime.of(2026, 8, 19, 10, 0)
        val laterToday = AlarmEntity(id = 1, hour = 18, minute = 0, enabled = true)
        val tomorrowMorning = AlarmEntity(id = 2, hour = 7, minute = 0, enabled = true)
        val disabledSoon = AlarmEntity(id = 3, hour = 10, minute = 5, enabled = false)

        val next = HomeViewModel.upcoming(listOf(laterToday, tomorrowMorning, disabledSoon), now)
        assertEquals(18, next!!.hour)
        assertEquals(0, next.minute)
        assertEquals(now.toLocalDate(), next.triggerAt.toLocalDate())
    }

    @Test
    fun `upcoming is null without alarms or when everything is disabled`() {
        val now = LocalDateTime.of(2026, 8, 19, 10, 0)

        assertEquals(null, HomeViewModel.upcoming(emptyList(), now))
        assertEquals(
            null,
            HomeViewModel.upcoming(
                listOf(AlarmEntity(id = 1, hour = 6, minute = 0, enabled = false)),
                now
            )
        )
    }

    @Test
    fun `buddy updates when settings emit a new species`() = runTest {
        val settings = MutableStateFlow(AppSettings(avatar = "cheetah"))
        every { settingsStore.settings } returns settings
        vm = HomeViewModel(memory, scheduler, settingsStore)
        advanceUntilIdle()
        assertEquals("cheetah", vm.buddy.value)

        settings.value = AppSettings(avatar = "zebra")
        advanceUntilIdle()
        assertEquals("zebra", vm.buddy.value)
    }

    @Test
    fun `buddy mirrors the avatar setting`() = runTest {
        every { settingsStore.settings } returns flowOf(AppSettings(avatar = "zebra"))
        vm = HomeViewModel(memory, scheduler, settingsStore)
        advanceUntilIdle()

        assertEquals("zebra", vm.buddy.value)
    }

    @Test
    fun `buddy falls back to the default for corrupt settings`() = runTest {
        every { settingsStore.settings } returns flowOf(AppSettings(avatar = "unicorn"))
        vm = HomeViewModel(memory, scheduler, settingsStore)
        advanceUntilIdle()

        assertEquals(com.anaalarm.model.Avatars.DEFAULT, vm.buddy.value)
    }
    @Test fun `recap refreshes when a completed session changes the daily log`() = runTest {
        val logs = MutableStateFlow(emptyList<com.anaalarm.data.DailyLogEntity>())
        every { memory.dailyLogs } returns logs
        vm = HomeViewModel(memory, scheduler, settingsStore)
        advanceUntilIdle()
        coEvery { memory.todaySummary() } returns "A fresh recap"
        logs.value = listOf(com.anaalarm.data.DailyLogEntity(date = "2026-10-09", summary = "A fresh recap"))
        advanceUntilIdle()
        assertEquals("A fresh recap", vm.recap.value)
    }


    @Test
    fun `delete failure is reported instead of crashing`() = runTest {
        val alarm = AlarmEntity(id = 3, hour = 7, minute = 0)
        every { scheduler.cancel(alarm) } throws IllegalStateException("mirror write failed")
        val collected = mutableListOf<HomeNotice>()
        val job = launch { vm.notices.collect { collected.add(it) } }

        vm.deleteAlarm(alarm)
        advanceUntilIdle()
        job.cancel()

        assertEquals(listOf(HomeNotice.AlarmUpdateFailed), collected)
    }

    @Test
    fun `toggle storage failure is reported instead of crashing`() = runTest {
        val alarm = AlarmEntity(id = 4, hour = 7, minute = 0, enabled = true)
        coEvery { memory.setAlarmEnabled(4, false) } throws IllegalStateException("db closed")
        val collected = mutableListOf<HomeNotice>()
        val job = launch { vm.notices.collect { collected.add(it) } }

        vm.toggleAlarm(alarm)
        advanceUntilIdle()
        job.cancel()

        assertEquals(listOf(HomeNotice.AlarmUpdateFailed), collected)
    }
}
