package com.anaalarm.ui.morning

import com.anaalarm.AnaAlarmApp
import com.anaalarm.ai.ChatMessageItem
import com.anaalarm.ai.DeepSeekClient
import com.anaalarm.ai.ModelReply
import com.anaalarm.ai.ResponseUsage
import com.anaalarm.data.AppSettings
import com.anaalarm.data.MemoryStore
import io.mockk.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class OptionalDialogueTest {
    @Test
    fun `dialogue is opt in uses fictional data only and preserves authored fallback`() = runTest {
        val app = mockk<AnaAlarmApp>()
        val client = mockk<DeepSeekClient>()
        val store = mockk<MemoryStore>(relaxed = true)
        val prefs = MutableStateFlow(AppSettings(apiKey = "fake", name = "PRIVATE", habits = listOf("SECRET")))
        every { app.settingsStore.settings } returns prefs
        every { app.memoryStore } returns store
        every { app.deepSeekClient } returns client
        suspend fun line() = optionalRemark(app, "Kiko", "A bell", "en")
        assertNull(line())
        coVerify(exactly = 0) { client.storyLine(any(), any()) }
        prefs.value = prefs.value.copy(storyDialogue = true)
        val prompt = slot<String>()
        val input = slot<List<ChatMessageItem>>()
        coEvery { client.storyLine(capture(prompt), capture(input)) } returns ModelReply("A chime!", ResponseUsage(totalTokens = 12))
        assertEquals("A chime!", line())
        assertEquals(listOf(ChatMessageItem("user", "A bell")), input.captured)
        assertFalse(prompt.captured.contains("PRIVATE") || prompt.captured.contains("SECRET"))
        coVerify { store.recordUsage(any(), null, 0, 0, 0, 12) }
        coEvery { client.storyLine(any(), any()) } coAnswers {
            kotlinx.coroutines.delay(5000)
            ModelReply("late", null)
        }
        assertNull(line())
        prefs.value = prefs.value.copy(apiKey = "")
        assertNull(line())
        coVerify(exactly = 2) { client.storyLine(any(), any()) }
    }
}
