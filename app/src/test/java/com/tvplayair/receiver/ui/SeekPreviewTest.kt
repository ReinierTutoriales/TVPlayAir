package com.tvplayair.receiver.ui

import androidx.compose.runtime.mutableStateOf
import com.tvplayair.receiver.video.DirectPlaybackTelemetry
import org.junit.Assert.assertEquals
import org.junit.Test

class SeekPreviewTest {
    @Test
    fun quickPressesAddUpBeforeTheScreenIsDrawnAgain() {
        val telemetry = DirectPlaybackTelemetry(
            durationSec = 600.0, positionSec = 100.0, rate = 1f, isPlaying = true, isBuffering = false, canSeek = true
        )
        val preview = SeekPreview(telemetry, mutableStateOf(null))
        repeat(3) { preview.step(-1, repeatCount = 0) }
        assertEquals(70.0, preview.positionSec, 0.001)
    }

    @Test
    fun releaseCommitsTheLatestStepOnlyOnceEvenIfTheFallbackAlsoRuns() {
        val video = DirectPlaybackTelemetry(600.0, 100.0, 1f, true, false, canSeek = true)
        val sent = mutableListOf<Double>()
        val preview = SeekPreview(video, mutableStateOf(null), send = { sent += it })
        preview.step(1, 0)
        preview.step(1, 0)
        assertEquals(emptyList<Double>(), sent)
        preview.commit()
        preview.commit()
        assertEquals(listOf(120.0), sent)
        preview.step(-1, 0)
        preview.commit()
        assertEquals(listOf(120.0, 110.0), sent)
    }

    @Test
    fun liveWindowShortensBeforeRelease() {
        val pending = mutableStateOf<Double?>(590.0)
        val video = DirectPlaybackTelemetry(480.0, 420.0, 1f, true, false, canSeek = true)
        val sent = mutableListOf<Double>()
        val preview = SeekPreview(video, pending, send = { sent += it })
        assertEquals(480.0, preview.positionSec, 0.001)
        preview.commit()
        assertEquals(listOf(480.0), sent)
        preview.step(-1, 0)
        preview.commit()
        assertEquals(listOf(480.0, 470.0), sent)
    }

    @Test
    fun invalidPositionsAndUnavailableWindowNeverReachPlayer() {
        val video = DirectPlaybackTelemetry(600.0, 100.0, 1f, true, false, canSeek = true)
        val sent = mutableListOf<Double>()
        val preview = SeekPreview(video, mutableStateOf(null), send = { sent += it })
        preview.seekTo(Double.NaN)
        preview.commit()
        SeekPreview(video.copy(durationSec = 0.0), mutableStateOf(20.0), send = { sent += it }).commit()
        assertEquals(emptyList<Double>(), sent)
    }
}
