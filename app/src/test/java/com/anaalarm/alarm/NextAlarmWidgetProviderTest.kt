package com.anaalarm.alarm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NextAlarmWidgetProviderTest {

    private val own = "com.anaalarm"

    @Test
    fun `no system alarm clock means no alarm`() {
        assertNull(NextAlarmWidgetProvider.ownNextTriggerMillis(null, null, own) { 5L })
    }

    @Test
    fun `system next alarm created by this app is shown directly`() {
        assertEquals(100L, NextAlarmWidgetProvider.ownNextTriggerMillis(100L, own, own) { 999L })
    }

    @Test
    fun `another app's earlier alarm is replaced by this app's own next alarm`() {
        assertEquals(500L, NextAlarmWidgetProvider.ownNextTriggerMillis(100L, "com.other.clock", own) { 500L })
    }

    @Test
    fun `another app's alarm is never shown when this app has none`() {
        assertNull(NextAlarmWidgetProvider.ownNextTriggerMillis(100L, "com.other.clock", own) { null })
    }
}
