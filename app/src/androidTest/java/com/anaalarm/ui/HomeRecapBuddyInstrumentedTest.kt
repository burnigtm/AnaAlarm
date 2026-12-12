package com.anaalarm.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import androidx.test.rule.GrantPermissionRule
import com.anaalarm.R
import com.anaalarm.support.Screens
import com.anaalarm.support.TestEnv
import com.anaalarm.support.awaitText
import com.anaalarm.support.str
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate

/** The home recap card hosts a small idle buddy beside its title. */
@RunWith(AndroidJUnit4::class)
@LargeTest
class HomeRecapBuddyInstrumentedTest {

    @get:Rule
    val permissions: GrantPermissionRule = Screens.runtimePermissions()

    @get:Rule
    val compose = createEmptyComposeRule()

    private var scenario: androidx.test.core.app.ActivityScenario<com.anaalarm.MainActivity>? = null

    @Before
    fun setUp() {
        TestEnv.clearDatabase()
        TestEnv.resetSettings()
    }

    @After
    fun tearDown() {
        scenario?.close()
        scenario = null
        TestEnv.clearDatabase()
        TestEnv.resetSettings()
    }

    private fun seedRecap() = runBlocking {
        TestEnv.app.memoryStore.saveDailyLog(
            "assistant: Good morning! You said you slept well.",
            LocalDate.now()
        )
    }

    @Test
    fun recapCardShowsTheBuddyBesideItsTitle() {
        seedRecap()
        scenario = Screens.launchHome()

        compose.awaitText(str(R.string.recap_title))

        compose.onNodeWithTag("home_recap_buddy").assertIsDisplayed()
        compose.onNodeWithText(str(R.string.recap_title)).assertIsDisplayed()
    }

    @Test
    fun adventureWithoutHabitsPersistsSingleChoiceOffline() {
        scenario = Screens.launchHome()
        compose.awaitText(str(R.string.home_title))
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag("story_check"))
        compose.onNodeWithTag("story_check").performScrollTo().performClick()
        compose.waitUntil(6000) { compose.onAllNodes(hasTestTag("story_route_1")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("story_route_1").performScrollTo().performClick()
        compose.awaitText(str(R.string.story_return))
        val day = runBlocking { TestEnv.app.memoryStore.mornings.latest() }
        org.junit.Assert.assertEquals(1, day?.choice)
        org.junit.Assert.assertEquals(0, day?.chapter)
    }

    @Test
    fun closingSunriseLeavesTheRealAlarmArmed() {
        val app = TestEnv.app
        val target = java.time.LocalDateTime.now().plusMinutes(4).withSecond(0).withNano(0)
        val end = target.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val id = runBlocking {
            val key = app.memoryStore.upsertAlarm(0, target.hour, target.minute, 0, 5, true, sunriseMinutes = 5)
            app.alarmScheduler.schedule(app.memoryStore.getAlarm(key)!!)
            key
        }
        val intent = android.content.Intent(app, com.anaalarm.ui.morning.SunriseActivity::class.java)
            .putExtra(com.anaalarm.alarm.Sunrise.ID, id)
            .putExtra(com.anaalarm.alarm.Sunrise.END, end)
            .putExtra(com.anaalarm.alarm.Sunrise.LEAD, 5)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        androidx.test.core.app.ActivityScenario.launch<com.anaalarm.ui.morning.SunriseActivity>(intent).use {
            compose.awaitText(str(R.string.close_sunrise))
            compose.onNodeWithText(str(R.string.close_sunrise)).performClick()
        }
        org.junit.Assert.assertEquals(end, TestEnv.alarmManager.nextAlarmClock?.triggerTime)
        org.junit.Assert.assertEquals(0, app.alarmScheduler.directBootSnapshot(id)?.snoozeCount)
        org.junit.Assert.assertTrue(runBlocking { app.memoryStore.getAlarm(id)!!.enabled })
    }

    @Test
    fun noRecapMeansNoBuddyNode() {
        // Without a summary and without habits the recap card is skipped entirely.
        scenario = Screens.launchHome()
        compose.awaitText(str(R.string.app_name))
        compose.awaitText(str(R.string.home_title))

        compose.onNodeWithTag("home_recap_buddy").assertDoesNotExist()
    }
}
