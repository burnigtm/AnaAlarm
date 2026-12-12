package com.anaalarm.ai

import com.anaalarm.data.AppSettings
import com.anaalarm.data.ChatMessage
import com.anaalarm.data.MemoryStore
import com.anaalarm.data.SettingsStore
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.LocalDateTime

class ConversationEngineTest {

    private lateinit var client: DeepSeekClient
    private lateinit var memory: MemoryStore
    private lateinit var settingsStore: SettingsStore
    private lateinit var engine: ConversationEngine

    private val now = LocalDateTime.of(2026, 8, 1, 7, 0)

    @Before
    fun setUp() {
        client = mockk()
        memory = mockk(relaxed = true)
        settingsStore = mockk()
        every { settingsStore.settings } returns flowOf(
            AppSettings(apiKey = "key", name = "Alex", language = "en", sessionMinutes = 10)
        )
        coEvery { memory.beginSession() } returns 1001L
        coEvery { memory.yesterdaySummary() } returns "called mom"
        engine = ConversationEngine(client, memory, settingsStore)
    }

    private fun reply(text: String, usage: ResponseUsage? = null) = ModelReply(text, usage)

    @Test
    fun `startSession greets and persists assistant message`() = runTest {
        val startInput = slot<List<ChatMessageItem>>()
        coEvery { client.respond(any(), capture(startInput)) } returns reply("Good morning Alex!")

        val reply = engine.startSession(now)

        assertEquals("Good morning Alex!", reply)
        assertTrue(engine.sessionStarted)
        assertEquals("user", startInput.captured.single().role)
        assertTrue(startInput.captured.single().content.isNotBlank())
        coVerify {
            memory.addMessage(1001L, "user", "Please begin the wake-up greeting now.")
        }
        coVerify { memory.addMessage(1001L, "assistant", "Good morning Alex!") }
    }

    @Test
    fun `startSession instructions carry the prior-day summary`() = runTest {
        val instructions = slot<String>()
        coEvery { client.respond(capture(instructions), any()) } returns reply("Morning!")

        engine.startSession(now)

        assertTrue(instructions.captured.contains("called mom"))
    }

    @Test
    fun `startSession still greets when the prior-day summary cannot be read`() = runTest {
        coEvery { memory.yesterdaySummary() } throws IllegalStateException("db closed")
        coEvery { client.respond(any(), any()) } returns reply("Morning!")

        assertEquals("Morning!", engine.startSession(now))
    }

    @Test
    fun `respond sends history plus new user turn`() = runTest {
        coEvery { client.respond(any(), any()) } returns reply("Hi!")
        engine.startSession(now)

        coEvery { memory.getPromptHistory(1001L) } returns listOf(
            ChatMessage("user", "Please begin the wake-up greeting now."),
            ChatMessage("assistant", "Hi!")
        )
        val inputSlot = slot<List<ChatMessageItem>>()
        coEvery { client.respond(any(), capture(inputSlot)) } returns reply("Nice!")

        val reply = engine.respond("I slept well")

        assertEquals("Nice!", reply)
        assertEquals(
            listOf(
                ChatMessageItem("user", "Please begin the wake-up greeting now."),
                ChatMessageItem("assistant", "Hi!"),
                ChatMessageItem("user", "I slept well")
            ),
            inputSlot.captured
        )
        coVerify { memory.addMessage(1001L, "user", "I slept well") }
        coVerify { memory.addMessage(1001L, "assistant", "Nice!") }
    }

    @Test
    fun `wrapUp asks for farewell and endSession saves daily log`() = runTest {
        coEvery { client.respond(any(), any()) } returns reply("Hi!")
        engine.startSession(now)

        coEvery {
            client.respond(any(), match { it.size == 1 && it[0].role == "user" })
        } returns reply("Bye!")
        assertEquals("Bye!", engine.wrapUp())

        coEvery { memory.getSessionHistory(1001L, 40) } returns listOf(
            ChatMessage("assistant", "Hi!"),
            ChatMessage("user", "I will call mom today"),
            ChatMessage("assistant", "Bye!")
        )

        engine.endSession()

        assertFalse(engine.sessionStarted)
        coVerifyOrder {
            memory.appendDailyLog("I will call mom today")
            memory.clearSession(1001L)
        }
    }

    @Test
    fun `wrapUp sends bounded history plus the end prompt`() = runTest {
        coEvery { client.respond(any(), any()) } returns reply("Hi!")
        engine.startSession(now)

        coEvery { memory.getPromptHistory(1001L) } returns listOf(
            ChatMessage("user", "Please begin the wake-up greeting now."),
            ChatMessage("assistant", "Hi!"),
            ChatMessage("user", "I will call mom today")
        )
        val inputSlot = slot<List<ChatMessageItem>>()
        coEvery { client.respond(any(), capture(inputSlot)) } returns reply("Bye!")

        assertEquals("Bye!", engine.wrapUp())

        // The farewell must reference the same conversation the user just had.
        assertEquals(
            listOf(
                ChatMessageItem("user", "Please begin the wake-up greeting now."),
                ChatMessageItem("assistant", "Hi!"),
                ChatMessageItem("user", "I will call mom today\n\n" + PromptBuilder.buildEndPrompt())
            ),
            inputSlot.captured
        )
        coVerify { memory.addMessage(1001L, "assistant", "Bye!") }
    }

    @Test
    fun `respondStreaming persists the assistant turn and forwards deltas in order`() = runTest {
        coEvery { client.respond(any(), any()) } returns reply("Hi!")
        engine.startSession(now)

        coEvery { memory.getPromptHistory(1001L) } returns listOf(
            ChatMessage("user", "Please begin the wake-up greeting now."),
            ChatMessage("assistant", "Hi!")
        )
        val inputSlot = slot<List<ChatMessageItem>>()
        coEvery { client.streamRespond(any(), capture(inputSlot), any(), any()) } answers {
            val onDelta = thirdArg<suspend (String) -> Unit>()
            kotlinx.coroutines.runBlocking {
                onDelta("Good ")
                onDelta("morning!")
            }
            reply("Good morning!")
        }

        val seen = mutableListOf<String>()
        val reply = engine.respondStreaming("I am barely awake") { seen += it }

        assertEquals("Good morning!", reply)
        assertEquals(listOf("Good ", "morning!"), seen)
        coVerify { memory.addMessage(1001L, "user", "I am barely awake") }
        coVerify { memory.addMessage(1001L, "assistant", "Good morning!") }
        // The streamed request carries the same bounded history contract as a normal turn.
        assertEquals(
            listOf(
                ChatMessageItem("user", "Please begin the wake-up greeting now."),
                ChatMessageItem("assistant", "Hi!"),
                ChatMessageItem("user", "I am barely awake")
            ),
            inputSlot.captured
        )
    }

    @Test
    fun `failed stream persists no assistant row but keeps the user turn`() = runTest {
        coEvery { client.respond(any(), any()) } returns reply("Hi!")
        engine.startSession(now)

        coEvery { memory.getPromptHistory(1001L) } returns emptyList()
        coEvery {
            client.streamRespond(any(), any(), any(), any())
        } throws StreamIncompleteException("max_output_tokens")

        try {
            engine.respondStreaming("hello") { }
            throw AssertionError("expected StreamIncompleteException")
        } catch (_: StreamIncompleteException) {
            // Expected.
        }

        // The user row stays for recovery; no assistant row may fake a completed turn.
        // (The single assistant call is the session greeting, not the streamed turn.)
        coVerify { memory.addMessage(1001L, "user", "hello") }
        coVerify(exactly = 1) { memory.addMessage(1001L, "assistant", "Hi!") }
    }

    @Test
    fun `fallback respond can skip re-inserting the user turn`() = runTest {
        coEvery { client.respond(any(), any()) } returns reply("Hi!")
        engine.startSession(now)

        // History already ends with the user turn persisted by the failed streaming attempt.
        coEvery { memory.getPromptHistory(1001L) } returns listOf(
            ChatMessage("user", "hello")
        )
        val inputSlot = slot<List<ChatMessageItem>>()
        coEvery { client.respond(any(), capture(inputSlot)) } returns reply("Recovered")

        engine.respond("hello", insertUserMessage = false)

        // Exactly one user turn reaches the network, and nothing is re-persisted.
        assertEquals(
            listOf(ChatMessageItem("user", "hello")),
            inputSlot.captured
        )
        coVerify(exactly = 0) { memory.addMessage(1001L, "user", "hello") }
        coVerify { memory.addMessage(1001L, "assistant", "Recovered") }
    }

    @Test
    fun `fallback flag without a persisted user turn fails fast`() = runTest {
        coEvery { client.respond(any(), any()) } returns reply("Hi!")
        engine.startSession(now)
        coEvery { memory.getPromptHistory(1001L) } returns emptyList()

        try {
            engine.respond("hello", insertUserMessage = false)
            throw AssertionError("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("persisted"))
        }
    }

    @Test
    fun `respond persists provider-reported token usage`() = runTest {
        coEvery { client.respond(any(), any()) } returns reply("Hi!")
        engine.startSession(now)

        coEvery { memory.getPromptHistory(1001L) } returns emptyList()
        val inputSlot = slot<List<ChatMessageItem>>()
        coEvery { client.respond(any(), capture(inputSlot)) } returns ModelReply(
            "Nice!",
            ResponseUsage(
                inputTokens = 120,
                outputTokens = 18,
                totalTokens = 138,
                inputTokenDetails = InputTokenDetails(cachedTokens = 90)
            )
        )

        engine.respond("I slept well")

        coVerify {
            memory.recordUsage(
                date = any(),
                sessionId = 1001L,
                inputTokens = 120,
                outputTokens = 18,
                cachedTokens = 90,
                totalTokens = 138
            )
        }
    }

    @Test
    fun `turns without a provider usage report store nothing`() = runTest {
        coEvery { client.respond(any(), any()) } returns reply("Hi!")
        engine.startSession(now)
        coEvery { memory.getPromptHistory(1001L) } returns emptyList()

        engine.respond("hello")

        coVerify(exactly = 0) {
            memory.recordUsage(any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `endSession records the completed session shape for statistics`() = runTest {
        coEvery { client.respond(any(), any()) } returns reply("Hi!")
        engine.startSession(now)

        // One real conversational turn so the session has a nonzero turn count.
        coEvery { memory.getPromptHistory(1001L) } returns listOf(
            ChatMessage("user", "Please begin the wake-up greeting now."),
            ChatMessage("assistant", "Hi!")
        )
        val inputSlot = slot<List<ChatMessageItem>>()
        coEvery { client.respond(any(), capture(inputSlot)) } returns reply("Nice!")
        engine.respond("I slept well")

        coEvery { memory.getSessionHistory(1001L, 40) } returns listOf(
            ChatMessage("assistant", "Hi!"),
            ChatMessage("user", "I slept well")
        )

        engine.endSession()

        val startedAt = slot<Long>()
        val endedAt = slot<Long>()
        coVerify {
            memory.recordSession(capture(startedAt), capture(endedAt), 1)
        }
        assertTrue(endedAt.captured >= startedAt.captured)
        assertTrue(startedAt.captured > 0)
    }

    @Test
    fun `failed greeting sessions write no statistics record`() = runTest {
        coEvery { client.respond(any(), any()) } throws ApiException(com.anaalarm.ai.ApiError.Network)
        coEvery { memory.getSessionHistory(1001L, 40) } returns emptyList()

        try {
            engine.startSession(now)
            throw AssertionError("expected ApiException")
        } catch (_: ApiException) {
            // Expected.
        }
        engine.endSession()

        coVerify(exactly = 0) { memory.recordSession(any(), any(), any()) }
    }

    @Test
    fun `endSession retains message rows when daily log persistence fails`() = runTest {
        coEvery { client.respond(any(), any()) } returns reply("Hi!")
        engine.startSession(now)
        coEvery { memory.getSessionHistory(1001L, 40) } returns listOf(
            ChatMessage("assistant", "Hi!")
        )
        coEvery { memory.appendDailyLog(any()) } throws IllegalStateException("disk full")

        engine.endSession()

        assertFalse(engine.sessionStarted)
        coVerify(exactly = 0) { memory.clearSession(any()) }
    }

    @Test
    fun `failed greeting finalization never writes an empty daily log`() = runTest {
        coEvery { client.respond(any(), any()) } throws ApiException(com.anaalarm.ai.ApiError.Network)
        coEvery { memory.getSessionHistory(1001L, 40) } returns emptyList()

        try {
            engine.startSession(now)
            throw AssertionError("expected ApiException")
        } catch (_: ApiException) {
            // Expected.
        }
        engine.endSession()

        assertFalse(engine.sessionStarted)
        coVerify(exactly = 0) { memory.appendDailyLog(any()) }
        coVerify { memory.clearSession(1001L) }
    }

    @Test
    fun `endSession resets state but preserves cancellation`() = runTest {
        coEvery { client.respond(any(), any()) } returns reply("Hi!")
        engine.startSession(now)
        coEvery { memory.getSessionHistory(1001L, 40) } throws CancellationException("stopped")

        try {
            engine.endSession()
            throw AssertionError("expected CancellationException")
        } catch (_: CancellationException) {
            // Expected.
        }

        assertFalse(engine.sessionStarted)
        coVerify(exactly = 0) { memory.appendDailyLog(any()) }
        coVerify(exactly = 0) { memory.clearSession(any()) }
    }

    @Test
    fun `respond before start throws`() = runTest {
        try {
            engine.respond("hello")
            throw AssertionError("expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("Session not started"))
        }
    }
    @Test
    fun `retry resends failed turn without duplicating persisted user message`() = runTest {
        coEvery { client.respond(any(), any()) } returns reply("Hi!")
        engine.startSession(now)
        coEvery { memory.getPromptHistory(1001L) } returns emptyList()
        coEvery { client.respond(any(), any()) } throws ApiException(com.anaalarm.ai.ApiError.Network)
        try { engine.respond("I will call mom") } catch (_: ApiException) { }
        coEvery { memory.getPromptHistory(1001L) } returns listOf(ChatMessage("user", "I will call mom"))
        coEvery { client.respond(any(), any()) } returns reply("Sounds good")
        assertEquals("Sounds good", engine.respond("I will call mom"))
        coVerify(exactly = 1) { memory.addMessage(1001L, "user", "I will call mom") }
    }

    @Test
    fun `memories are loaded once per session and reloaded only after they change`() = runTest {
        var revision = 0L
        every { memory.promptMemoryRevision } answers { revision }
        coEvery { memory.promptMemories() } returns listOf(
            com.anaalarm.data.CompanionMemoryEntity(content = "likes tea", normalized = "likes tea", kind = "fact")
        )
        val sentInstructions = mutableListOf<String>()
        coEvery { client.respond(capture(sentInstructions), any()) } returns reply("ok")

        engine.startSession(now)
        engine.respond("one")
        engine.respond("two")
        coVerify(exactly = 1) { memory.promptMemories() }

        revision = 1L
        engine.respond("three")
        coVerify(exactly = 2) { memory.promptMemories() }
        assertEquals(4, sentInstructions.size)
        assertTrue(sentInstructions.all { it.contains("fact: likes tea") })
    }

    @Test
    fun `a new session reloads memories even without an edit`() = runTest {
        every { memory.promptMemoryRevision } returns 0L
        coEvery { client.respond(any(), any()) } returns reply("ok")

        engine.startSession(now)
        engine.endSession()
        engine.startSession(now)

        coVerify(exactly = 2) { memory.promptMemories() }
    }

    @Test
    fun `turning memory off mid session stops sending memories at once`() = runTest {
        val settings = kotlinx.coroutines.flow.MutableStateFlow(
            AppSettings(apiKey = "key", name = "Alex", language = "en", sessionMinutes = 10, memoryEnabled = true)
        )
        every { settingsStore.settings } returns settings
        every { memory.promptMemoryRevision } returns 0L
        coEvery { memory.promptMemories() } returns listOf(
            com.anaalarm.data.CompanionMemoryEntity(content = "likes tea", normalized = "likes tea", kind = "fact")
        )
        val sentInstructions = mutableListOf<String>()
        coEvery { client.respond(capture(sentInstructions), any()) } returns reply("ok")

        engine.startSession(now)
        settings.value = settings.value.copy(memoryEnabled = false)
        engine.respond("one")

        assertTrue(sentInstructions.first().contains("likes tea"))
        assertFalse(sentInstructions.last().contains("likes tea"))
        assertFalse(sentInstructions.last().contains("called mom"))
    }

    @Test
    fun `revoking consent while loading a recap discards the result before sending`() = runTest {
        val prefs = kotlinx.coroutines.flow.MutableStateFlow(AppSettings(memoryEnabled = true))
        every { settingsStore.settings } returns prefs
        coEvery { memory.yesterdaySummary() } coAnswers {
            prefs.value = prefs.value.copy(memoryEnabled = false)
            "discard me"
        }
        val sent = slot<String>()
        coEvery { client.respond(capture(sent), any()) } returns reply("hello")
        engine.startSession(now)
        assertFalse("discard me" in sent.captured)
    }

    @Test
    fun `restoring consent reloads yesterday from storage even if the session began opted out`() = runTest {
        val prefs = kotlinx.coroutines.flow.MutableStateFlow(AppSettings(memoryEnabled = false))
        every { settingsStore.settings } returns prefs
        val sent = mutableListOf<String>()
        coEvery { client.respond(capture(sent), any()) } returns reply("hello")
        engine.startSession(now)
        coVerify(exactly = 0) { memory.yesterdaySummary() }
        prefs.value = prefs.value.copy(memoryEnabled = true)
        engine.respond("one")
        prefs.value = prefs.value.copy(memoryEnabled = false)
        engine.respond("two")
        coEvery { memory.yesterdaySummary() } returns "new recap"
        prefs.value = prefs.value.copy(memoryEnabled = true)
        engine.respond("three")
        assertTrue("called mom" in sent[1])
        assertFalse("called mom" in sent[2])
        assertTrue("new recap" in sent[3] && "called mom" !in sent[3])
        coVerify(exactly = 2) { memory.yesterdaySummary() }
    }

    @Test
    fun `a new question replaces an unanswered one in streaming and normal prompts`() = runTest {
        val sent = mutableListOf<List<ChatMessageItem>>()
        coEvery { client.respond(any(), capture(sent)) } returns reply("ok")
        coEvery { client.streamRespond(any(), capture(sent), any(), any()) } returns reply("ok")
        engine.startSession(now)
        coEvery { memory.getPromptHistory(any()) } returns listOf(ChatMessage("user", "stale"))
        engine.respond("new")
        engine.respondStreaming("other") {}
        assertEquals(listOf(ChatMessageItem("user", "new")), sent[1])
        assertEquals(listOf(ChatMessageItem("user", "other")), sent[2])
    }

    @Test
    fun `stream and farewell drop previous recap after opting out`() = runTest {
        val prefs = kotlinx.coroutines.flow.MutableStateFlow(AppSettings(memoryEnabled = true))
        every { settingsStore.settings } returns prefs
        val sent = mutableListOf<String>()
        coEvery { client.respond(capture(sent), any()) } returns reply("hello")
        coEvery { client.streamRespond(capture(sent), any(), any(), any()) } returns reply("hi")
        coEvery { memory.getPromptHistory(any()) } returns emptyList()
        engine.startSession(now)
        prefs.value = prefs.value.copy(memoryEnabled = false)
        engine.respondStreaming("hello") {}
        engine.wrapUp()
        assertEquals(3, sent.size)
        assertTrue(sent.first().contains("called mom"))
        assertTrue(sent.drop(1).none { "called mom" in it })
    }

    @Test
    fun `disabled memory neither loads memories nor extracts new ones`() = runTest {
        every { settingsStore.settings } returns flowOf(AppSettings(memoryEnabled = false))
        coEvery { client.respond(any(), any()) } returns reply("Hi!")
        engine.startSession(now)
        coEvery { memory.getSessionHistory(1001L, 40) } returns listOf(ChatMessage("user", "I like hiking"))
        engine.endSession()
        coVerify(exactly = 0) { memory.yesterdaySummary() }
        coVerify(exactly = 0) { memory.promptMemories() }
        coVerify(exactly = 0) { client.reflect(any(), any()) }
        coVerify { memory.appendDailyLog("I like hiking") }
    }

}

