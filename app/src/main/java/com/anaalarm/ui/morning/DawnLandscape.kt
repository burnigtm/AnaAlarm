package com.anaalarm.ui.morning

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import com.anaalarm.AnaAlarmApp
import com.anaalarm.R
import com.anaalarm.alarm.AlarmService
import com.anaalarm.alarm.Sunrise
import com.anaalarm.ui.avatar.AnimalAvatar
import com.anaalarm.ui.avatar.AvatarMood
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import kotlin.math.sin
import kotlin.random.Random

/** Drawing depends on the wall-clock fraction only. No continuous frame loop or bitmap assets. */
@Composable
internal fun DawnLandscape(progress: Float, ridge: Boolean, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val t = progress.coerceIn(0f, 1f)
        val w = size.width
        val h = size.height
        fun point(x: Float, y: Float) = Offset(x * w, y * h)
        val sky = lerp(Color(0xff0c1437), Color(0xff4758a4), t)
        val haze = lerp(Color(0xff493664), Color(0xffff9878), t)
        val light = lerp(Color(0xff605481), Color(0xffffda97), t)
        drawRect(Brush.verticalGradient(0f to sky, .39f to haze, .61f to light, 1f to sky))
        val random = Random(91)
        repeat(74) {
            val star = point(random.nextFloat(), random.nextFloat() * .46f)
            drawCircle(Color.White.copy(alpha = (.15f + random.nextFloat() * .7f) * (1f - t)),
                (.4f + random.nextFloat() * .85f).dp.toPx(), star)
        }
        val sun = point(.69f, .68f - .39f * t)
        val r = size.minDimension * .106f
        drawCircle(Brush.radialGradient(listOf(Color(0xffffefaf).copy(alpha = t), Color.Transparent), sun, r * 4), r * 4, sun)
        drawCircle(Color(0xfffff2bf), r, sun)
        repeat(7) { i ->
            drawOval(Color.White.copy(alpha = .08f + .09f * t), point((i * .37f) % 1f - .12f, .25f + i * .042f), Size(w * (.13f + i * .022f), h * .013f))
        }
        fun mountain(y: Float, amplitude: Float, shade: Color, phase: Float) {
            val path = Path()
            path.moveTo(0f, h)
            for (i in 0..100) {
                val x = i / 100f
                val wave = sin(x * 11 + phase) * .64f + sin(x * 25 + phase) * .24f + random.nextFloat() * .13f
                path.lineTo(w * x, h * (y + wave * amplitude))
            }
            path.lineTo(w, h)
            path.close()
            drawPath(path, shade)
        }
        mountain(.5f, if (ridge) .22f else .083f, lerp(sky, haze, .58f), 1.6f)
        mountain(.57f, .1f, lerp(Color(0xff2e2b52), haze, .28f), 3.6f)
        if (!ridge) {
            drawRect(Brush.verticalGradient(listOf(light, Color(0xff354773)), h * .61f, h), point(0f,.61f), Size(w,h*.39f))
            repeat(34) { i ->
                val x = .69f + random.nextFloat() * .13f - .065f
                drawLine(Color.White.copy(alpha = .45f * t), point(x, .61f + i * .007f),
                    point(x + random.nextFloat() * .12f, .61f + i * .007f), 1.dp.toPx())
            }
        } else {
            repeat(38) {
                drawOval(Color(0xffffd6c4).copy(alpha = .11f), point(random.nextFloat() * 1.23f - .33f, .54f + random.nextFloat() * .17f), Size(w*.48f,h*.14f))
            }
        }
        val pine = Color(0xff192641)
        mountain(.82f, .1f, pine, 4.5f)
        for (side in 0..1) repeat(22) { i ->
            val x = if (side == 0) i * .015f else 1f - i * .012f
            val height = (.34f - i * .011f) * (.5f + random.nextFloat() * .5f)
            tree(point(x, .87f), h * height, pine)
        }
        mountain(.91f, .04f, Color(0xff101b31), 2f)
    }
}

private fun DrawScope.tree(base: Offset, height: Float, shade: Color) {
    repeat(4) { layer ->
        val width = height * (.075f + layer * .032f)
        val y = base.y - height * (1f - layer * .2f)
        drawPath(Path().apply {
            moveTo(base.x, y)
            lineTo(base.x + width, y + height * .4f)
            lineTo(base.x - width, y + height * .4f)
            close()
        }, shade)
    }
}

class SunriseActivity : ComponentActivity() {
    private var ownedPreview: Sunrise.Preview? = null
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as AnaAlarmApp
        val id = intent.getLongExtra(Sunrise.ID, -1)
        val end = intent.getLongExtra(Sunrise.END, 0)
        val minutes = intent.getIntExtra(Sunrise.LEAD, 0)
        val start = Sunrise.start(end, minutes) ?: return finish()
        // API 26 reads the wake flags during the first window layout. Setting them
        // after a suspendable database read can leave the scene behind a dark screen.
        if (System.currentTimeMillis() !in start until end || AlarmService.isRinging) return finish()
        window.attributes = window.attributes.apply { screenBrightness = .015f }
        if (android.os.Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        @Suppress("DEPRECATION")
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
            WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        lifecycleScope.launch {
            try {
                if (!Sunrise.valid(app, id, end, minutes)) return@launch
                val day = Instant.ofEpochMilli(end).atZone(ZoneId.systemDefault()).toLocalDate()
                val ridge = app.memoryStore.mornings.scenery(day.toString())?.choice == 1
                val buddy = app.settingsStore.settings.first().avatar
                val preview = Sunrise.Preview(id)
                if (AlarmService.isRinging || !Sunrise.visible.compareAndSet(null, preview)) return@launch
                ownedPreview = preview
                val label = android.text.format.DateFormat.getTimeFormat(this@SunriseActivity).format(java.util.Date(end))
                var progress by mutableFloatStateOf(0f)
                // Older frameworks can dispatch a full-screen intent while still asleep.
                // Give the window one frame before checking that the display actually woke.
                if (android.os.Build.VERSION.SDK_INT == 26) {
                    window.decorView.postDelayed({
                        val power = getSystemService(android.os.PowerManager::class.java)
                        if (!isFinishing && !isDestroyed && Sunrise.visible.value === preview && power != null && !power.isInteractive) {
                            @Suppress("DEPRECATION")
                            val wake = power.newWakeLock(android.os.PowerManager.SCREEN_DIM_WAKE_LOCK or
                                android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP, "anaalarm:dawn")
                            runCatching { wake.acquire(1000L) }
                        }
                    }, 500L)
                }
                setContent {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        DawnLandscape(progress, ridge, Modifier.fillMaxSize())
                        Text(stringResource(R.string.sunrise_due, label), color = Color.White, fontSize = 22.sp,
                            modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(36.dp))
                        Column(Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(28.dp),
                            horizontalAlignment = Alignment.CenterHorizontally) {
                            AnimalAvatar(buddy, if (progress < .83f) AvatarMood.SLEEPY else AvatarMood.HAPPY, Modifier.size(128.dp))
                            Button(onClick = { finish() }) { Text(stringResource(R.string.close_sunrise)) }
                        }
                    }
                }
                while (Sunrise.visible.value === preview && !AlarmService.isRinging) {
                    val now = System.currentTimeMillis()
                    if (now !in start until end) break
                    progress = (now - start).toFloat() / (end - start)
                    window.attributes = window.attributes.apply { screenBrightness = .015f + .75f * progress * progress }
                    delay(minOf(1000L, end - now))
                }
            } catch (_: Exception) {
                // No preview dependency is required for normal alarm delivery.
            } finally {
                finish()
            }
        }
    }

    override fun onDestroy() {
        ownedPreview?.let { Sunrise.release(this, it) }
        super.onDestroy()
    }
}
