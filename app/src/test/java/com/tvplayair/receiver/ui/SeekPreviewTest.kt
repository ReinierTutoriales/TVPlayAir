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
}
