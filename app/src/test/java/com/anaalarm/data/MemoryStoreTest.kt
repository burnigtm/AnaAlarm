package com.anaalarm.data

import android.content.Context
import com.anaalarm.alarm.AlarmScheduler
import com.anaalarm.alarm.AlarmScheduleResult
import com.anaalarm.alarm.saveEditedAlarm
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class MemoryStoreTest {

    private lateinit var db: AnaDatabase
    private lateinit var memory: MemoryStore

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AnaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        memory = MemoryStore(db, SettingsStore(context))
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `simultaneous habit and home unlocks share a chapter and only one choice wins`() = runTest {
        val dao = memory.mornings
        val date = "2026-05-01"
        val results = List(6) { async { dao.unlock(date) } }.awaitAll()
        assertEquals(listOf(AdventureDay(date, 0, 0)), results.distinct())
        val updates = listOf(0, 1).map { async { dao.choose(date, it) } }.awaitAll()
        assertEquals(1, updates.sum())
        val winner = updates.indexOf(1)
        assertEquals(winner, dao.latest()?.choice)
        assertEquals(AdventureDay("2026-05-02", 1, winner), dao.unlock("2026-05-02"))
    }

    @Test
    fun `conflicting and absent ratings never endorse a greeting change`() {
        val row = WakeOutcome(1, 2, true, 2, null, "finished")
        val positive = row.copy(helpful = true)
        val negative = row.copy(helpful = false)
        assertNull(MorningStrategy.recommendation(listOf(row, row)))
        assertNull(MorningStrategy.recommendation(listOf(positive, row)))
        assertNull(MorningStrategy.recommendation(listOf(positive, negative)))
        assertNull(MorningStrategy.recommendation(listOf(negative, negative, positive)))
        assertEquals(true, MorningStrategy.recommendation(listOf(positive, positive, positive, negative)))
        assertEquals(false, MorningStrategy.recommendation(listOf(negative, row, negative)))
    }

    @Test
    fun `one adventure per day survives repeated taps skipped days and habit pruning`() = runTest {
        val dao = memory.mornings
        val first = dao.unlock("2026-05-01")
        assertEquals(first, dao.unlock("2026-05-02"))
        assertEquals(0, dao.choose(first.date, 4))
        assertEquals(1, dao.choose(first.date, 1))
        assertEquals(0, dao.choose(first.date, 0))
        memory.pruneHabitEvents(LocalDate.of(2026, 12, 1))
        assertEquals(1, dao.unlock(first.date).choice)
        assertNull(dao.scenery(first.date))
        assertEquals(1, dao.scenery("2026-05-02")?.choice)
        val next = dao.unlock("2026-12-01")
        assertEquals(1, next.chapter)
        assertEquals(1, next.previousChoice)
        assertEquals(next, dao.unlock("2026-04-01"))
    }

    @Test
    fun `only the opted in alarm adapts and reset forgets outcomes`() = runTest {
        val dao = memory.mornings
        val auto = memory.upsertAlarm(0, 6, 30, 1, 5, true, sunriseMinutes = 15, learningMode = 2)
        val ask = memory.upsertAlarm(0, 9, 0, 2, 10, true, learningMode = 1)
        val off = memory.upsertAlarm(0, 12, 0, 0, 10, true)
        listOf(auto, ask, off).forEach { id ->
            repeat(2) { i ->
                val row = WakeOutcome(id * 10 + i, id, false, 0, 600, "responded")
                dao.record(row)
                dao.rate(row, false)
                dao.rate(row, true)
            }
        }
        assertTrue(memory.getAlarm(auto)!!.briefGreeting)
        assertEquals(15, memory.getAlarm(auto)!!.sunriseMinutes)
        assertEquals(false, memory.getAlarm(ask)!!.briefGreeting)
        assertEquals(true, MorningStrategy.recommendation(dao.ratings(ask)))
        assertEquals(0, dao.ratings(off).size)
        dao.reset(auto)
        assertEquals(0, dao.ratings(auto).size)
        assertEquals(2, dao.ratings(ask).size)
    }

    @Test
    fun `alarm upsert update delete and enabled filter`() = runTest {
        val id = memory.upsertAlarm(
            id = 0,
            hour = 7,
            minute = 30,
            days = 2,
            snoozeMinutes = 5,
            enabled = true
        )
        assertTrue(id > 0)

        memory.upsertAlarm(id, 8, 0, 4, 10, true)
        val updated = memory.getAlarm(id)!!
        assertEquals(8, updated.hour)
        assertEquals(0, updated.minute)
        assertEquals(4, updated.days)

        memory.setAlarmEnabled(id, false)
        assertTrue(memory.getEnabledAlarms().isEmpty())

        memory.setAlarmEnabled(id, true)
        assertEquals(1, memory.getEnabledAlarms().size)

        memory.deleteAlarm(id)
        assertNull(memory.getAlarm(id))
        assertTrue(memory.alarms.first().isEmpty())
    }

    @Test
    fun `session history returns chronological limited messages`() = runTest {
        val sessionId = 42L
        memory.addMessage(sessionId, "assistant", "hi")
        memory.addMessage(sessionId, "user", "hello")
        memory.addMessage(sessionId, "assistant", "how are you")

        val history = memory.getSessionHistory(sessionId, limit = 2)
        assertEquals(
            listOf(
                ChatMessage("user", "hello"),
                ChatMessage("assistant", "how are you")
            ),
            history
        )
    }

    @Test
    fun `failed consent reset cannot leave a new alarm or mutate an existing alarm`() = runTest {
        val scheduler = mockk<AlarmScheduler>(relaxed = true)
        val original = AlarmEntity(42, 6, 0, learningMode = MorningStrategy.ASK)
        db.alarmDao().upsert(original)
        val row = WakeOutcome(100, original.id, false, 0, null, "finished", true)
        memory.mornings.record(row)
        // SQLite row triggers fire only if there is a row. Seed feedback for the next id too.
        db.openHelper.writableDatabase.execSQL(
            "INSERT INTO wake_outcomes SELECT 101, 43, brief, snoozes, responseMs, outcome, helpful FROM wake_outcomes WHERE started=100"
        )
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_reset BEFORE DELETE ON wake_outcomes BEGIN SELECT RAISE(ABORT, 'reset failed'); END"
        )
        for (id in listOf(0L, 42L)) {
            assertTrue(scheduler.saveEditedAlarm(memory, AlarmEntity(id, 9, 30)) is AlarmScheduleResult.Failed)
        }
        assertEquals(listOf(original), memory.getEnabledAlarms())
        assertEquals(listOf(row), memory.mornings.ratings(original.id))
        verify(exactly = 0) { scheduler.schedule(any()) }
    }

    @Test
    fun `registration exceptions cancel new alarms and restore prior edits before returning`() = runTest {
        val scheduler = mockk<AlarmScheduler>(relaxed = true)
        val old = AlarmEntity(7, 6, 30, learningMode = MorningStrategy.ASK)
        db.alarmDao().upsert(old)
        val row = WakeOutcome(100, old.id, false, 0, null, "finished", true)
        memory.mornings.record(row)
        every { scheduler.schedule(any()) } throws IllegalStateException("registration failed")
        every { scheduler.schedule(old) } returns AlarmScheduleResult.Scheduled(java.time.LocalDateTime.now(), 123L)
        assertTrue(scheduler.saveEditedAlarm(memory, AlarmEntity(0, 9, 0)) is AlarmScheduleResult.Failed)
        verify { scheduler.cancel(match { it.id > 0 && it.hour == 9 }) }
        val edit = AlarmEntity(old.id, 8, 0)
        val failure = AlarmScheduleResult.Failed(AlarmScheduleResult.Failed.Reason.EXACT_ALARM_PERMISSION_REQUIRED)
        every { scheduler.schedule(edit) } returns failure
        assertEquals(failure, scheduler.saveEditedAlarm(memory, edit))
        verify { scheduler.schedule(old) }
        assertEquals(listOf(old), memory.getEnabledAlarms())
        assertEquals(listOf(row), memory.mornings.ratings(old.id))
    }

    @Test
    fun `prompt trimming keeps a pending retry without orphan replies or superseded questions`() = runTest {
        val id = 55L
        for (i in 0..5) {
            memory.addMessage(id, "user", "u$i")
            memory.addMessage(id, "assistant", "a$i")
        }
        memory.addMessage(id, "user", "pending")
        assertEquals(listOf("u0", "a0", "u5", "a5", "pending"),
            memory.getPromptHistory(id, limit = 6).map { it.content })
        memory.addMessage(id, "user", "replacement")
        assertEquals(listOf("u0", "a0", "u5", "a5", "replacement"),
            memory.getPromptHistory(id, limit = 6).map { it.content })
    }

    @Test
    fun `prompt history pins the opening exchange and windows the newest rows`() = runTest {
        val sessionId = 43L
        memory.addMessage(sessionId, "user", "greeting prompt")
        memory.addMessage(sessionId, "assistant", "good morning")
        (1..12).forEach { turn ->
            memory.addMessage(sessionId, "user", "u$turn")
            memory.addMessage(sessionId, "assistant", "a$turn")
        }

        val history = memory.getPromptHistory(sessionId, limit = 6, pinned = 2)

        assertEquals(
            listOf("greeting prompt", "good morning", "u11", "a11", "u12", "a12"),
            history.map { it.content }
        )
    }

    @Test
    fun `short prompt history is returned whole without duplicating pinned rows`() = runTest {
        val sessionId = 44L
        memory.addMessage(sessionId, "user", "greeting prompt")
        memory.addMessage(sessionId, "assistant", "good morning")
        memory.addMessage(sessionId, "user", "hello")

        assertEquals(
            listOf("greeting prompt", "good morning", "hello"),
            memory.getPromptHistory(sessionId, limit = 6, pinned = 2).map { it.content }
        )
    }

    @Test
    fun `clear session removes raw transcript but leaves other sessions`() = runTest {
        memory.addMessage(41L, "user", "private morning detail")
        memory.addMessage(42L, "user", "keep until its session ends")

        memory.clearSession(41L)

        assertTrue(memory.getSessionHistory(41L).isEmpty())
        assertEquals(
            listOf(ChatMessage("user", "keep until its session ends")),
            memory.getSessionHistory(42L)
        )
    }

    @Test
    fun `prune removes only raw messages older than cutoff`() = runTest {
        val dao = db.messageDao()
        dao.insert(MessageEntity(sessionId = 1L, role = "user", content = "old", timestamp = 10L))
        dao.insert(MessageEntity(sessionId = 2L, role = "user", content = "new", timestamp = 30L))

        assertEquals(1, memory.pruneMessagesOlderThan(20L))
        assertTrue(memory.getSessionHistory(1L).isEmpty())
        assertEquals(listOf("new"), memory.getSessionHistory(2L).map { it.content })
    }

    @Test
    fun `rapid session allocation remains unique and monotonic`() = runTest {
        val ids = List(100) { memory.beginSession() }

        assertEquals(ids.size, ids.toSet().size)
        assertEquals(ids.sorted(), ids)
    }

    @Test
    fun `daily log upsert replaces same date instead of duplicating`() = runTest {
        val day = LocalDate.of(2026, 8, 1)
        memory.saveDailyLog("first summary", day)
        memory.saveDailyLog("second summary", day)

        val row = db.dailyLogDao().getByDate(day.toString())
        assertEquals("second summary", row?.summary)

        // Unique date index: still a single row for that day.
        memory.saveDailyLog("third", day)
        assertEquals("third", db.dailyLogDao().getByDate(day.toString())?.summary)
    }

    @Test
    fun `append daily log preserves multiple sessions on the same date`() = runTest {
        val day = LocalDate.of(2026, 8, 1)
        memory.appendDailyLog("first session", day)
        memory.appendDailyLog("second session", day)
        memory.appendDailyLog("   ", day)

        assertEquals(
            "first session\nsecond session",
            db.dailyLogDao().getByDate(day.toString())?.summary
        )
    }

    @Test
    fun `yesterdaySummary formats previous day entry`() = runTest {
        val yesterday = LocalDate.now().minusDays(1)
        memory.saveDailyLog("watered plants", yesterday)

        val summary = memory.yesterdaySummary()
        assertTrue(summary.startsWith(yesterday.toString()))
        assertTrue(summary.contains("watered plants"))
    }

    @Test
    fun `todaySummary reads saved log for today`() = runTest {
        memory.saveDailyLog("today plan")
        assertEquals("today plan", memory.todaySummary())
    }

    @Test
    fun `append daily log keeps the most recent tail when the cap is exceeded`() = runTest {
        val day = LocalDate.of(2026, 8, 1)
        val first = "x".repeat(1_500)
        val second = "y".repeat(600)

        memory.appendDailyLog(first, day)
        memory.appendDailyLog(second, day)

        val stored = db.dailyLogDao().getByDate(day.toString())?.summary.orEmpty()
        // Combined length exceeds MAX_DAILY_LOG_CHARS (1801): only the tail survives.
        assertEquals(1_801, stored.length)
        assertTrue(stored.endsWith(second))
        assertTrue(stored.startsWith("x"))
    }

    @Test
    fun `yesterdaySummary is empty without any earlier log`() = runTest {
        assertEquals("", memory.yesterdaySummary())
    }

    @Test
    fun `yesterdaySummary skips a blank stored summary`() = runTest {
        val twoDaysAgo = LocalDate.now().minusDays(2)
        memory.saveDailyLog("   ", twoDaysAgo)
        assertEquals("", memory.yesterdaySummary())
    }

    @Test
    fun `yesterdaySummary falls back to the raw date when it cannot be parsed`() = runTest {
        // Sorts before today's ISO date but is not a valid LocalDate.
        db.dailyLogDao().upsert(DailyLogEntity(date = "1999-99-99", summary = "kept as written"))

        val summary = memory.yesterdaySummary()
        assertTrue(summary.startsWith("1999-99-99"))
        assertTrue(summary.contains("kept as written"))
    }

    @Test
    fun `usage rows aggregate over date windows`() = runTest {
        val today = LocalDate.now()
        memory.recordUsage(today, 1L, inputTokens = 100, outputTokens = 20, cachedTokens = 60, totalTokens = 120)
        memory.recordUsage(today.minusDays(3), 1L, inputTokens = 50, outputTokens = 10, cachedTokens = 0, totalTokens = 60)
        memory.recordUsage(today.minusDays(10), 2L, inputTokens = 999, outputTokens = 999, cachedTokens = 0, totalTokens = 1998)

        val week = memory.usageSummary(daysBack = 6)
        assertEquals(150L, week.inputTokens)
        assertEquals(30L, week.outputTokens)
        assertEquals(60L, week.cachedTokens)
        assertEquals(180L, week.totalTokens)
        assertEquals(2, week.requests)

        val todayOnly = memory.usageSummary(daysBack = 0)
        assertEquals(100L, todayOnly.inputTokens)
        assertEquals(1, todayOnly.requests)

        assertEquals(3, memory.usageSummary(daysBack = 30).requests)
    }

    @Test
    fun `empty usage ledger aggregates to zeros without failing`() = runTest {
        val empty = memory.usageSummary(daysBack = 7)
        assertEquals(0L, empty.totalTokens)
        assertEquals(0, empty.requests)
    }

    @Test
    fun `session records persist their shape and read back newest first`() = runTest {
        memory.recordSession(startedAtMillis = 1_000L, endedAtMillis = 61_000L, turns = 5)
        memory.recordSession(startedAtMillis = 2_000L, endedAtMillis = 3_000L, turns = 1)
        // A degenerate record (no turns, no duration) is ignored entirely.
        memory.recordSession(startedAtMillis = 9_000L, endedAtMillis = 9_000L, turns = 0)

        val records = memory.recentSessionRecords(limit = 10)
        assertEquals(2, records.size)
        assertEquals(2_000L, records.first().startedAt)
        assertEquals(60_000L, records[1].durationMs)
        assertEquals(5, records[1].turns)
    }
    @Test fun `editing and forgetting memories preserves user choices during automatic extraction`() = runTest {
        memory.remember("Likes hiking", "fact")
        val id = memory.promptMemories().single().id
        memory.editMemory(id, "Likes swimming")
        memory.remember("Likes hiking", "fact")
        assertEquals("Likes swimming", memory.promptMemories().single().content)
        assertTrue(!memory.promptMemories().single().inferred)
        memory.forgetMemory(id)
        memory.remember("Likes hiking", "fact")
        assertTrue(memory.promptMemories().isEmpty())
    }

    @Test fun `reflection replaces only its recap preserving concurrent session recap`() = runTest {
        memory.appendDailyLog("First conversation")
        memory.appendDailyLog("Second conversation")
        memory.replaceRecapEntry("First conversation", "Readable first recap")
        assertEquals("Readable first recap\nSecond conversation", memory.todaySummary())
    }

}
