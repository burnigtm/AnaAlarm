package com.anaalarm.alarm

import android.os.Looper
import android.os.Handler
import android.media.ToneGenerator
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.time.Duration
import androidx.test.core.app.ApplicationProvider
import com.anaalarm.AnaAlarmApp
import com.anaalarm.ui.wakeup.WakeUpActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AlarmServiceTest {

    private val app = ApplicationProvider.getApplicationContext<AnaAlarmApp>()
    private var service: ServiceController<AlarmService>? = null

    @After
    fun tearDown() {
        service?.destroy()
        AlarmService.challengeLookup = defaultLookup
    }

    private val defaultLookup = AlarmService.challengeLookup

    @Test
    fun `failed construction thrown beep and rejected beep retry without a ringtone callback`() {
        val looper = Looper.getMainLooper()
        val broken = mockk<ToneGenerator>(relaxed = true)
        val rejected = mockk<ToneGenerator>(relaxed = true)
        val working = mockk<ToneGenerator>(relaxed = true)
        every { broken.startTone(any(), any()) } throws IllegalStateException("audio unavailable")
        every { rejected.startTone(any(), any()) } returns false
        every { working.startTone(any(), any()) } returns true
        var attempts = 0
        var accepted = 0
        val tone = GeneratedAlarmTone(Handler(looper), { accepted++ }) {
            when (++attempts) {
                1 -> throw IllegalStateException("busy")
                2 -> broken
                3 -> rejected
                else -> working
            }
        }
        tone.start()
        tone.start()
        assertEquals(1, attempts)
        shadowOf(looper).idleFor(Duration.ofMillis(4500))
        assertEquals(4, attempts)
        assertEquals(1, accepted)
        verify(exactly = 1) { broken.release() }
        verify(exactly = 1) { rejected.release() }
        tone.stop()
        shadowOf(looper).idleFor(Duration.ofSeconds(3))
        assertEquals(1, accepted)
        verify(exactly = 1) { working.release() }
    }

    @Test
    fun `ringtone handoff or stop cancels pending construction retry`() {
        var attempts = 0
        val tone = GeneratedAlarmTone(Handler(Looper.getMainLooper()), {}) {
            attempts++
            throw IllegalStateException("busy")
        }
        tone.start()
        tone.stop()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
        assertEquals(1, attempts)
    }

    @Test
    fun `duplicate or obsolete sunrise cannot dismiss the current preview of the same alarm`() {
        val original = Sunrise.Preview(12L)
        val replacement = Sunrise.Preview(12L)
        try {
            assertTrue(Sunrise.visible.compareAndSet(null, original))
            assertFalse(Sunrise.visible.compareAndSet(null, replacement))
            Sunrise.release(app, replacement)
            assertEquals(original, Sunrise.visible.value)
            Sunrise.close(app, 12L)
            assertTrue(Sunrise.visible.compareAndSet(null, replacement))
            Sunrise.release(app, original)
            assertEquals(replacement, Sunrise.visible.value)
            Sunrise.release(app, replacement)
            assertEquals(null, Sunrise.visible.value)
        } finally {
            Sunrise.visible.value = null
        }
    }

    @Test
    fun `wake PendingIntent request codes never collide across alarms or kinds`() {
        val codes = mutableSetOf<Int>()
        for (id in 1L..20_000L) {
            assertTrue(codes.add(AlarmService.wakeRequestCode(id, AlarmService.WAKE_KIND_FULL_SCREEN)))
            assertTrue(codes.add(AlarmService.wakeRequestCode(id, AlarmService.WAKE_KIND_CONTENT)))
        }
    }

    @Test
    fun `stopping one alarm leaves a newer overlapping alarm ringing`() {
        val controller = ring(alarmId = 2L)

        controller.withIntent(AlarmService.stopIntent(app, alarmId = 1L)).startCommand(0, 2)
        assertTrue(AlarmService.isFallbackActiveForTest())

        controller.withIntent(AlarmService.stopIntent(app, alarmId = 2L)).startCommand(0, 3)
        assertFalse(AlarmService.isFallbackActiveForTest())
    }

    @Test
    fun `notification stop opens the challenge instead of silencing a challenge alarm`() {
        val alarmId = 31L
        challengeFor(alarmId, DismissalChallenges.Type.MATH.code)
        val controller = ring(alarmId)
        drainStartedActivities()

        controller.withIntent(AlarmService.userStopIntent(app)).startCommand(0, 2)
        awaitMainLooper { shadowOf(app).peekNextStartedActivity() != null }

        assertTrue(AlarmService.isFallbackActiveForTest())
        val opened = shadowOf(app).nextStartedActivity
        assertTrue(opened.getBooleanExtra(AlarmService.EXTRA_SHOW_CHALLENGE, false))
        assertEquals(WakeUpActivity::class.java.name, opened.component?.className)
        assertEquals(alarmId, opened.getLongExtra(AlarmReceiver.EXTRA_ALARM_ID, -1L))
    }

    @Test
    fun `notification stop silences an alarm without a challenge`() {
        val alarmId = 32L
        challengeFor(alarmId, DismissalChallenges.Type.NONE.code)
        val controller = ring(alarmId)

        controller.withIntent(AlarmService.userStopIntent(app)).startCommand(0, 2)
        awaitMainLooper { !AlarmService.isFallbackActiveForTest() }

        assertFalse(AlarmService.isFallbackActiveForTest())
    }

    private fun ring(alarmId: Long): ServiceController<AlarmService> =
        Robolectric.buildService(AlarmService::class.java, AlarmService.startIntent(app, alarmId, 1L))
            .create()
            .startCommand(0, 1)
            .also {
                service = it
                assertTrue(AlarmService.isFallbackActiveForTest())
            }

    /** Stands in for the Room row (the process-wide Room singleton is not test-isolated). */
    private fun challengeFor(alarmId: Long, code: Int) {
        AlarmService.challengeLookup = { _, id -> if (id == alarmId) code else 0 }
    }

    private fun drainStartedActivities() {
        while (shadowOf(app).nextStartedActivity != null) Unit
    }

    /** The challenge lookup runs on the ringtone worker and posts its decision to main. */
    private fun awaitMainLooper(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(10)
        }
        throw AssertionError("condition not reached on the main looper")
    }
}
