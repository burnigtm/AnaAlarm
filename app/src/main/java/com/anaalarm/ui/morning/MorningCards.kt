package com.anaalarm.ui.morning

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.anaalarm.AnaAlarmApp
import com.anaalarm.R
import com.anaalarm.ai.ChatMessageItem
import com.anaalarm.data.*
import com.anaalarm.ui.avatar.AnimalAvatar
import com.anaalarm.ui.avatar.AvatarMood
import com.anaalarm.ui.avatar.avatarDisplayName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.LocalDate
import java.util.Locale

@Composable
internal fun MorningCards(app: AnaAlarmApp, alarms: List<AlarmEntity>, buddy: String) {
    val dao = app.memoryStore.mornings
    val day by remember(dao) { dao.observeDay() }.collectAsState(null)
    val wake by remember(dao) { dao.lastWake() }.collectAsState(null)
    val settings by app.settingsStore.settings.collectAsState(initial = null)
    val scope = rememberCoroutineScope()
    var error by remember { mutableStateOf(false) }
    var today by remember { mutableStateOf(LocalDate.now()) }
    LaunchedEffect(Unit) {
        while (true) { delay(60_000); today = LocalDate.now() }
    }
    fun save(action: suspend () -> Unit) {
        scope.launch {
            try {
                error = false
                action()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = true }
        }
    }
    val current = day
    val ready = current == null || current.date < today.toString() && current.choice != null
    val pending = current != null && current.choice == null
    val lines = stringArrayResource(R.array.morning_chapters)
    val index = ((current?.chapter ?: 0) % (lines.size / 6)) * 6
    val title = lines[index]
    val scene = lines[index + 1 + (current?.previousChoice ?: 0)]
    val name = avatarDisplayName(LocalContext.current, buddy)
    var showSettings by rememberSaveable { mutableStateOf(false) }
    val enabled = settings?.storyDialogue == true
    var extra by remember(current?.date, enabled, name, scene) { mutableStateOf<String?>(null) }
    val language = LocalContext.current.resources.configuration.locales[0].language
    // Lazy list items may be disposed and recreated while scrolling. Never spend
    // credits merely because a card returned to the viewport.
    var requested by remember(current?.date, enabled, scene, name) { mutableStateOf(false) }
    LaunchedEffect(current?.date, pending, enabled, scene, name, requested) {
        if (pending && enabled && requested) extra = optionalRemark(app, name, scene, language)
    }

    Card(Modifier.fillMaxWidth().testTag("daily_adventure")) {
        Box(Modifier.fillMaxWidth().heightIn(min = 132.dp)) {
            DawnLandscape(.94f, (current?.choice ?: current?.previousChoice) == 1, Modifier.matchParentSize())
            Box(Modifier.matchParentSize().background(Brush.horizontalGradient(
                listOf(Color(0xbb10142a), Color.Transparent))))
            AnimalAvatar(buddy, if (pending) AvatarMood.THINKING else AvatarMood.HAPPY,
                Modifier.align(Alignment.BottomEnd).padding(end = 14.dp).size(108.dp))
            Column(Modifier.align(Alignment.CenterStart).fillMaxWidth(.64f).padding(16.dp)) {
                Text(stringResource(R.string.story_title), color = Color.White, style = MaterialTheme.typography.labelLarge)
                Text(if (ready) name else title, color = Color.White, style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold)
            }
        }
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (ready) {
                Text(stringResource(R.string.story_intro))
                Button(onClick = { save { dao.unlock(LocalDate.now().toString()) } },
                    modifier = Modifier.testTag("story_check")) { Text(stringResource(R.string.story_check)) }
            } else if (current != null) {
                Text(stringResource(R.string.story_day, current.chapter + 1), style = MaterialTheme.typography.labelLarge)
                Text(scene)
                Text("$name  ·  “${extra ?: lines[index + 3]}”", color = MaterialTheme.colorScheme.primary)
                if (pending) {
                    if (enabled && !requested && settings?.apiKey?.isNotBlank() == true) {
                        TextButton(onClick = { requested = true }) { Text(stringResource(R.string.story_more, name)) }
                    }
                    repeat(2) { route ->
                        OutlinedButton(onClick = { save { dao.choose(current.date, route) } },
                            modifier = Modifier.fillMaxWidth().testTag("story_route_$route")) {
                            Text(lines[index + 4 + route])
                        }
                    }
                } else {
                    Text("✓  " + lines[index + 4 + (current.choice ?: 0)], fontWeight = FontWeight.Bold)
                    Text(stringResource(R.string.story_return))
                }
            }
            TextButton(onClick = { showSettings = !showSettings }) { Text(stringResource(R.string.story_settings)) }
            if (showSettings) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.story_ai), Modifier.weight(1f))
                    Switch(enabled, { value -> save { app.settingsStore.setStoryDialogue(value) } },
                        enabled = settings?.apiKey?.isNotBlank() == true || enabled)
                }
                Text(stringResource(R.string.story_cost), style = MaterialTheme.typography.bodySmall)
                if (settings?.apiKey.isNullOrBlank()) Text(stringResource(R.string.story_key))
            }
            if (error) Text(stringResource(R.string.story_error), color = MaterialTheme.colorScheme.error)
        }
    }
    wake?.let { row ->
        val alarm = alarms.firstOrNull { it.id == row.alarmId && it.learningMode != MorningStrategy.OFF }
        if (alarm != null && System.currentTimeMillis() - row.started in 0L..86_400_000L) {
            Spacer(Modifier.height(12.dp))
            RatingCard(dao, alarm, row, ::save)
        }
    }
}

@Composable
private fun RatingCard(dao: MorningDao, alarm: AlarmEntity, row: WakeOutcome, save: (suspend () -> Unit) -> Unit) {
    val history by produceState<List<WakeOutcome>>(emptyList(), row) { value = dao.ratings(row.alarmId) }
    val target = MorningStrategy.recommendation(history)
    if (row.helpful != null && target == null) return
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (row.helpful == null) {
                Text(stringResource(R.string.wake_rating, stringResource(if (row.brief) R.string.wake_short else R.string.wake_long),
                    String.format(Locale.ROOT, "%02d:%02d", alarm.hour, alarm.minute)))
                Row {
                    TextButton(onClick = { save { dao.rate(row, true) } }) { Text(stringResource(R.string.wake_yes)) }
                    TextButton(onClick = { save { dao.rate(row, false) } }) { Text(stringResource(R.string.wake_no)) }
                }
            } else if (target != null) {
                Text(stringResource(R.string.wake_why, history.size,
                    stringResource(if (target) R.string.wake_short else R.string.wake_long)))
                Text(stringResource(if (target) R.string.morning_short_sample else R.string.morning_long_sample))
                val applied = alarm.briefGreeting == target
                if (applied && row.brief != target && alarm.learningMode == MorningStrategy.AUTO) {
                    Text(stringResource(R.string.wake_automatic))
                }
                if (!applied || row.brief != target) {
                    TextButton(onClick = { save { dao.setBrief(alarm.id, if (applied) row.brief else target) } }) {
                        Text(stringResource(if (applied) R.string.wake_undo else R.string.wake_apply))
                    }
                }
            }
        }
    }
}

/** Never reuse the wake conversation, its transcript or its system prompt for a story. */
internal suspend fun optionalRemark(app: AnaAlarmApp, buddy: String, scene: String, language: String): String? {
    return try {
        val settings = app.settingsStore.settings.first()
        if (!settings.storyDialogue || settings.apiKey.isBlank()) return null
        val reply = withTimeoutOrNull(4000) {
            app.deepSeekClient.storyLine(
                "Write one playful remark as $buddy in " +
                    (if (language == "pt") "Brazilian Portuguese" else "English") +
                    ". Max 15 words. No choices, questions about the user, commands or new events.",
                listOf(ChatMessageItem("user", scene))
            )
        } ?: return null
        reply.usage?.let {
            app.memoryStore.recordUsage(LocalDate.now(), null, it.inputTokens ?: 0, it.outputTokens ?: 0,
                it.inputTokenDetails?.cachedTokens ?: 0, it.totalTokens ?: 0)
        }
        reply.text.trim().takeIf { it.length in 1..140 && '\n' !in it }
    } catch (e: CancellationException) { throw e }
    catch (_: Exception) { null }
}
