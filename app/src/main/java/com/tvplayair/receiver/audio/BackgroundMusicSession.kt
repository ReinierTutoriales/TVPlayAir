package com.tvplayair.receiver.audio

import android.app.PendingIntent
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import com.tvplayair.receiver.R
import com.tvplayair.receiver.control.DacpCommand
import com.tvplayair.receiver.session.RaopNowPlaying

/**
 * Shows the music of the phone on the home screen of the TV while another app is in front, and lets the
 * media keys of the remote control reach the phone. With the app in front its own screen does both.
 */
internal class BackgroundMusicSession(
    private val context: Context,
    screen: PendingIntent,
    private val onCommand: (DacpCommand) -> Unit
) {
    private var coverBytes: ByteArray? = null
    private var cover: Bitmap? = null

    private val session = MediaSession(context, "TVPlayAir").apply {
        setSessionActivity(screen)
        setCallback(object : MediaSession.Callback() {
            override fun onPlay() = onCommand(DacpCommand.PLAY)
            override fun onPause() = onCommand(DacpCommand.PAUSE)
            override fun onStop() = onCommand(DacpCommand.PAUSE)
            override fun onSkipToNext() = onCommand(DacpCommand.NEXT)
            override fun onSkipToPrevious() = onCommand(DacpCommand.PREVIOUS)
        })
    }

    fun show(music: RaopNowPlaying?) {
        val track = music?.track
        val progress = music?.progress
        val bytes = music?.artwork
        if (!bytes.contentEquals(coverBytes)) {
            coverBytes = bytes
            cover = bytes?.let { runCatching { BitmapFactory.decodeByteArray(it, 0, it.size) }.getOrNull() }
        }
        session.setMetadata(
            MediaMetadata.Builder()
                .putString(
                    MediaMetadata.METADATA_KEY_TITLE, track?.title ?: context.getString(R.string.audio_airplay)
                )
                .putString(MediaMetadata.METADATA_KEY_ARTIST, track?.artist ?: "AirPlay")
                .putString(MediaMetadata.METADATA_KEY_ALBUM, track?.album)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, progress?.durationMs ?: -1L)
                .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, cover)
                .build()
        )
        // Without progress the phone did not say that it stopped.
        val playing = progress?.running != false
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                        PlaybackState.ACTION_STOP or PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS
                )
                .run {
                    val state = if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
                    val speed = if (playing) 1f else 0f
                    if (progress == null) setState(state, PlaybackState.PLAYBACK_POSITION_UNKNOWN, speed)
                    else setState(state, progress.positionMs, speed, progress.updatedAtMs)
                }
                .build()
        )
        session.isActive = true
    }

    fun release() = session.release()
}
