package com.tvplayair.receiver.video

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LegacyDecoderTest {
    @Test
    fun vendorVideoDecodersCanBeConsideredForLargeScreens() {
        assertTrue(legacyHardwareDecoder("OMX.MTK.VIDEO.DECODER.AVC"))
        assertTrue(legacyHardwareDecoder("OMX.amlogic.hevc.decoder.awesome"))
        assertTrue(legacyHardwareDecoder("c2.qti.avc.decoder"))
    }

    @Test
    fun softwareAndUnknownCodecsDoNotAdvertiseHardwareSupport() {
        for (codec in listOf("OMX.google.h264.decoder", "c2.android.hevc.decoder",
            "OMX.SEC.AVC.SW.Decoder", "OMX.qcom.video.decoder.hevcswvdec", "unknown")) {
            assertFalse(codec, legacyHardwareDecoder(codec))
        }
    }
}
