package com.tvplayair.receiver.diagnostics

import android.app.ApplicationExitInfo
import com.tvplayair.receiver.R
import org.junit.Assert.assertEquals
import org.junit.Test

class ReceiverExitTest {
    @Test
    fun separatesAppFailuresFromClosuresByTheTv() {
        assertEquals(R.string.exit_low_memory, receiverExitText(ApplicationExitInfo.REASON_LOW_MEMORY))
        assertEquals(R.string.exit_failure, receiverExitText(ApplicationExitInfo.REASON_CRASH_NATIVE))
        assertEquals(R.string.exit_forced, receiverExitText(ApplicationExitInfo.REASON_USER_REQUESTED))
        assertEquals(R.string.exit_system, receiverExitText(ApplicationExitInfo.REASON_SIGNALED))
        assertEquals(R.string.exit_system, receiverExitText(-1))
    }
}
