package com.tvplayair.receiver.session

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.util.Log
import com.tvplayair.receiver.diagnostics.PLAYBACK_DIAGNOSTICS_TAG

/**
 * Starts the receiver again when a TV closed it to free memory.
 * Since Android 12 the system can deny this unless the app is exempt from battery optimization.
 */
class ReceiverWatchdog : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        runCatching { SessionService.startInBackground(this) }.onFailure {
            Log.w(PLAYBACK_DIAGNOSTICS_TAG, "route=startup event=watchdog_denied reason=${it.javaClass.simpleName}")
        }
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean = false

    companion object {
        private const val JOB_ID = 1
        // The shortest period that Android accepts.
        private const val PERIOD_MS = 15 * 60 * 1_000L

        fun schedule(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            if (scheduler.getPendingJob(JOB_ID) != null) return
            val job = JobInfo.Builder(JOB_ID, ComponentName(context, ReceiverWatchdog::class.java))
                .setPeriodic(PERIOD_MS)
                .setPersisted(true)
                .build()
            runCatching { scheduler.schedule(job) }
                .onFailure { Log.w(PLAYBACK_DIAGNOSTICS_TAG, "Unable to schedule the receiver watchdog", it) }
        }

        fun cancel(context: Context) {
            context.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID)
        }
    }
}
