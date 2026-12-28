package com.tvplayair.receiver.video

/** Before API 29 the codec name is the only hardware hint. Size and frame rate still need checking. */
internal fun legacyHardwareDecoder(name: String): Boolean {
    val codec = name.lowercase()
    if (codec.startsWith("arc.")) return true
    if (!codec.startsWith("omx.") && !codec.startsWith("c2.")) return false
    return !codec.startsWith("omx.google.") && !codec.startsWith("omx.ffmpeg.") &&
        !codec.startsWith("c2.android.") && !codec.startsWith("c2.google.") &&
        !codec.contains(".sw.") && codec != "omx.qcom.video.decoder.hevcswvdec"
}
