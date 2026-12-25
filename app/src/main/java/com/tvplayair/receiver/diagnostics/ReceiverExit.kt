package com.tvplayair.receiver.diagnostics

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.text.format.DateUtils
import androidx.annotation.RequiresApi
import com.tvplayair.receiver.R

/** Tells why Android last closed the receiver process, for TVs without access to their log. */
internal fun lastReceiverExit(context: Context): String? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
    val exit = runCatching {
        context.getSystemService(ActivityManager::class.java)
            ?.getHistoricalProcessExitReasons(null, 0, 20)
            ?.firstOrNull { it.processName.endsWith(":session") }
    }.getOrNull() ?: return null
    val time = DateUtils.formatDateTime(
        context, exit.timestamp,
        DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_NUMERIC_DATE
    )
    return context.getString(
        R.string.settings_last_exit_detail, context.getString(receiverExitText(exit.reason)), time,
        exit.reason, exit.status
    )
}

@RequiresApi(Build.VERSION_CODES.R)
internal fun receiverExitText(reason: Int): Int = when (reason) {
    ApplicationExitInfo.REASON_LOW_MEMORY -> R.string.exit_low_memory
    ApplicationExitInfo.REASON_CRASH,
    ApplicationExitInfo.REASON_CRASH_NATIVE,
    ApplicationExitInfo.REASON_ANR,
    ApplicationExitInfo.REASON_INITIALIZATION_FAILURE,
    ApplicationExitInfo.REASON_EXIT_SELF -> R.string.exit_failure
    ApplicationExitInfo.REASON_USER_REQUESTED,
    ApplicationExitInfo.REASON_USER_STOPPED -> R.string.exit_forced
    else -> R.string.exit_system
}
