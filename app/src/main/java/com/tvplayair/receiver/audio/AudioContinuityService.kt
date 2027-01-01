package com.tvplayair.receiver.audio

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.tvplayair.receiver.MainActivity
import com.tvplayair.receiver.R
import com.tvplayair.receiver.control.DacpCommand
import com.tvplayair.receiver.session.RaopNowPlaying
import com.tvplayair.receiver.session.SessionConnection
import com.tvplayair.receiver.session.SessionEventListener

/**
 * Keeps the RAOP consumer and its mapped IPC connection alive when the TV Activity
 * leaves the foreground, and plays audio that arrives while there is no Activity.
 * This service runs in the presentation process because the native consumer mapping
 * is process-local. The receiver binds to it so that Android does not freeze the process.
 */
class AudioContinuityService : Service() {
    private var ownsHandoff = false
    private var ownedHandoffId = 0L
    private var inForeground = false
    private val binder = Binder()
    private val handler = Handler(Looper.getMainLooper())
    private var musicSession: BackgroundMusicSession? = null

    private val listener = object : SessionEventListener {
        override fun onSharedMemoryReady(generationId: Int, activeDirectPlaybackId: Long) {
            if (!ownsCurrentHandoff()) return
            consumer?.setGeneration(generationId)
            val activeGeneration = audioGeneration
            if (activeGeneration != null && activeDirectPlaybackId == 0L) {
                consumer?.start(activeGeneration)
            }
            // The audio can end before this connection opens. Do not keep it for nothing.
            handler.postDelayed({
                if (ownsCurrentHandoff() && audioGeneration == null) {
                    endHandoff()
                    leaveForeground()
                    stopSelf()
                }
            }, 3_000L)
        }

        override fun onAudioStreamStarted(generationId: Int) {
            if (!ownsCurrentHandoff()) return
            audioGeneration = generationId
            consumer?.setGeneration(generationId)
            consumer?.start(generationId)
        }

        override fun onAudioStreamStopped(generationId: Int) {
            if (!ownsCurrentHandoff()) return
            if (generationId != 0 && audioGeneration != null && audioGeneration != generationId) return
            endHandoff()
            leaveForeground()
            stopSelf()
        }

        override fun onNowPlaying(metadata: RaopNowPlaying?, generationId: Int) {
            if (!ownsCurrentHandoff() || audioGeneration == null) return
            if (generationId != 0 && audioGeneration != generationId) return
            val session = musicSession ?: BackgroundMusicSession(applicationContext, openScreen(), ::sendCommand)
                .also { musicSession = it }
            session.show(metadata)
        }

        override fun onSharedMemoryDetached() {
            if (!ownsCurrentHandoff()) return
            audioGeneration = null
            releaseMusicSession()
            consumer?.stop()
        }
    }

    private fun sendCommand(command: DacpCommand) {
        if (ownsCurrentHandoff()) connection?.sendDacpCommand(audioGeneration ?: return, command.wirePath)
    }

    private fun releaseMusicSession() {
        musicSession?.release()
        musicSession = null
    }

    private fun ownsCurrentHandoff(): Boolean =
        ownsHandoff && ownedHandoffId != 0L && ownedHandoffId == handoffId

    override fun onCreate() {
        super.onCreate()
        running = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android kills the app if a service started with startForegroundService() stops
        // before calling startForeground(), even when the handoff is already obsolete.
        // The binding from the receiver keeps the process active if Android denies this.
        runCatching { promoteToForeground() }
            .onFailure { Log.w(TAG, "Background audio runs without its own foreground service", it) }
        if (intent?.action == ACTION_PLAY_WITHOUT_SCREEN) {
            openWithoutScreen()
            if (!ownsCurrentHandoff()) {
                leaveForeground()
                stopSelf(startId)
            }
            return START_NOT_STICKY
        }
        val requestedHandoffId = intent?.getLongExtra(EXTRA_HANDOFF_ID, 0L) ?: 0L
        if (intent?.action != ACTION_HOST || requestedHandoffId == 0L ||
            requestedHandoffId != handoffId || connection == null || consumer == null
        ) {
            if (!ownsCurrentHandoff()) leaveForeground()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        ownedHandoffId = requestedHandoffId
        ownsHandoff = true
        // Let SessionService replay confirm whether the audio stream is still active.
        audioGeneration = null
        connection?.replaceListener(listener, replay = true)
        return START_NOT_STICKY
    }

    private fun openWithoutScreen() {
        // Two connections in one process would replace each other's media buffers.
        if (ownsCurrentHandoff() || connection != null || SessionConnection.openConnections > 0) return
        val session = SessionConnection(applicationContext, listener)
        handoffId++
        connection = session
        consumer = OboeAudioConsumer(applicationContext)
        audioGeneration = null
        ownedHandoffId = handoffId
        ownsHandoff = true
        session.connect()
    }

    private fun leaveForeground() {
        if (!inForeground) return
        stopForeground(STOP_FOREGROUND_REMOVE)
        inForeground = false
    }

    private fun promoteToForeground() {
        if (inForeground) return
        val channelId = "tvplayair_audio_continuity"
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(channelId, getString(R.string.audio_airplay), NotificationManager.IMPORTANCE_LOW)
            )
        }
        val notification = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_receiver_notification)
            .setContentTitle("TVPlayAir")
            .setContentText(getString(R.string.audio_airplay))
            .setContentIntent(openScreen())
            .setOngoing(true)
            .build()
        ServiceCompat.startForeground(this, 1002, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        inForeground = true
    }

    private fun openScreen(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        if (running === this) running = null
        endHandoff()
        super.onDestroy()
    }

    private fun endHandoff() {
        ownsHandoff = false
        releaseMusicSession()
        // Activity reclaim removes ownership first; otherwise tear down resources.
        // A reclaimed or superseded handoff belongs to the Activity/new service.
        if (ownedHandoffId != 0L && ownedHandoffId == handoffId) {
            consumer?.stop()
            connection?.close()
            connection = null
            consumer = null
            audioGeneration = null
            handoffId++
        }
    }

    companion object {
        private const val TAG = "AudioContinuityService"
        private const val ACTION_PLAY_WITHOUT_SCREEN = "com.tvplayair.receiver.PLAY_WITHOUT_SCREEN"
        private const val ACTION_HOST = "com.tvplayair.receiver.HOST_RAOP_AUDIO"
        private const val EXTRA_HANDOFF_ID = "handoff_id"
        private var running: AudioContinuityService? = null
        private var connection: SessionConnection? = null
        private var consumer: OboeAudioConsumer? = null
        private var audioGeneration: Int? = null
        private var handoffId = 0L

        /** Call from the receiver process, which runs a foreground service. */
        fun playWithoutScreen(context: Context) {
            runCatching {
                context.startService(
                    Intent(context, AudioContinuityService::class.java).setAction(ACTION_PLAY_WITHOUT_SCREEN)
                )
            }.onFailure { Log.w(TAG, "Unable to play audio without the screen", it) }
        }

        fun retain(context: Context, session: SessionConnection, audio: OboeAudioConsumer, generation: Int?): Boolean {
            if (generation == null) return false
            if (connection === session && consumer === audio && running?.ownsCurrentHandoff() == true) return true
            // A new owner invalidates callbacks and destruction from the previous handoff.
            handoffId++
            connection = session
            consumer = audio
            audioGeneration = generation
            return runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, AudioContinuityService::class.java)
                        .setAction(ACTION_HOST)
                        .putExtra(EXTRA_HANDOFF_ID, handoffId)
                )
                true
            }.getOrElse {
                Log.w(TAG, "Background audio handoff denied", it)
                handoffId++
                connection = null
                consumer = null
                audioGeneration = null
                false
            }
        }

        fun claim(): Pair<SessionConnection, OboeAudioConsumer>? {
            val session = connection ?: return null
            val audio = consumer ?: return null
            handoffId++
            running?.ownsHandoff = false
            running?.releaseMusicSession()
            // Before startForeground(), leave the stop to the pending onStartCommand().
            running?.takeIf { it.inForeground }?.run {
                leaveForeground()
                stopSelf()
            }
            connection = null
            consumer = null
            audioGeneration = null
            return session to audio
        }
    }
}
