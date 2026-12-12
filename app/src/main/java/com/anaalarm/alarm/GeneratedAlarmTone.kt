package com.anaalarm.alarm

import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import com.anaalarm.sentinel.EventCode
import com.anaalarm.sentinel.EventOutcome
import com.anaalarm.sentinel.SentinelEvents

/** Main-thread fallback. A missing generator still owns a retry until playback is stopped. */
internal class GeneratedAlarmTone(
    private val handler: Handler,
    private val onAccepted: () -> Unit,
    private val create: () -> ToneGenerator = { ToneGenerator(AudioManager.STREAM_ALARM, 100) }
) : Runnable {
    private var generator: ToneGenerator? = null
    private var failureReported = false
    var active = false
        private set

    fun start() {
        if (active) return
        active = true
        run()
    }

    override fun run() {
        if (!active) return
        val accepted = runCatching {
            val tone = generator ?: create().also { generator = it }
            tone.startTone(ToneGenerator.TONE_PROP_BEEP2, 1_000)
        }.getOrDefault(false)
        // Schedule both repeats and retries independently of ringtone preparation.
        handler.postDelayed(this, 1_500)
        if (accepted) {
            failureReported = false
            onAccepted()
        } else {
            release()
            if (!failureReported) {
                failureReported = true
                SentinelEvents.record(EventCode.ALARM_PLAYBACK_FAILED, EventOutcome.FAILED)
            }
        }
    }

    fun stop() {
        active = false
        failureReported = false
        handler.removeCallbacks(this)
        release()
    }

    private fun release() {
        generator?.let {
            runCatching { it.stopTone() }
            runCatching { it.release() }
        }
        generator = null
    }
}
