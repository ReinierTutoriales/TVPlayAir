package com.tvplayair.receiver.video

import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build

internal val MediaCodecInfo.hardwareVideoDecoder: Boolean
    get() = if (Build.VERSION.SDK_INT >= 29) isHardwareAccelerated else legacyHardwareDecoder(name)

internal fun MediaFormat.integerOr(key: String, fallback: Int): Int =
    if (containsKey(key)) getInteger(key) else fallback
