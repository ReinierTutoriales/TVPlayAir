package com.tvplayair.receiver.session

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MirrorControlEndTest {
    @Test
    fun closingControlWithoutVideoTeardownClearsOnlyTheOwningMirrorSetup() {
        val mirror = AirPlayMirrorStreamReceiver({ _, _, _, _, _, _, _ -> }, {})
        val oldOwner = AirPlayConnectionCrypto { ByteArray(32) }
        val replacement = AirPlayConnectionCrypto { ByteArray(32) }
        val server = RaopRtspServer(
            listener = object : AirPlayProtocolListener {
                override fun onVideoConfigChanged(
                    mimeType: String, width: Int, height: Int, generationId: Int,
                    codecConfig: ByteArray, opensProjection: Boolean
                ) = Unit
                override fun onDirectVideoUrl(url: String, startPosition: Double, playbackId: Long) = Unit
                override fun onDirectVideoCommand(command: String, value: Double, playbackId: Long) = Unit
                override fun onClientConnected(
                    clientName: String, dacpId: String, activeRemote: String, address: java.net.InetAddress?
                ) = Unit
                override fun onMirrorStreamEnded(generationId: Int) = Unit
            },
            configProvider = { AirPlayServerConfig() },
            mirrorReceiver = mirror,
            connectionCrypto = { oldOwner }
        )
        val key = ByteArray(16)
        mirror.configureStreamCipherCandidates(oldOwner, key, null, 1L)
        assertFalse(mirror.allowsAudio(replacement))
        server.endControlSession(oldOwner, "rtsp_peer_eof")
        assertTrue(mirror.allowsAudio(replacement))

        mirror.configureStreamCipherCandidates(replacement, key, null, 2L)
        server.endControlSession(oldOwner, "rtsp_peer_eof")
        assertFalse(mirror.allowsAudio(oldOwner))
        assertTrue(mirror.allowsAudio(replacement))
    }

    @Test
    fun companionAudioOnSeparateSocketMatchesMirrorBySessionId() {
        val mirror = AirPlayMirrorStreamReceiver({ _, _, _, _, _, _, _ -> }, {})
        val videoControl = AirPlayConnectionCrypto { ByteArray(32) }.apply { mediaSessionId = "session-a" }
        val companionAudio = AirPlayConnectionCrypto { ByteArray(32) }.apply { mediaSessionId = "session-a" }
        val otherAudio = AirPlayConnectionCrypto { ByteArray(32) }.apply { mediaSessionId = "session-b" }

        mirror.configureStreamCipherCandidates(videoControl, ByteArray(16), null, 10L)
        assertTrue(mirror.isMirrorAudio(videoControl))
        assertTrue(mirror.isMirrorAudio(companionAudio))
        assertFalse(mirror.isMirrorAudio(otherAudio))

        val nowPlaying = RaopNowPlayingSession(nowMs = { 1_000L }) {}
        nowPlaying.activate(companionAudio, null) {}
        assertTrue(nowPlaying.hasCompanionAudioFor(videoControl))
        assertFalse(nowPlaying.hasCompanionAudioFor(otherAudio))
    }

    @Test
    fun directVideoControlPathsIncludeFeedbackAndAudioMode() {
        assertTrue(RaopRtspServer.isDirectVideoControlRequest("POST /feedback HTTP/1.1"))
        assertTrue(RaopRtspServer.isDirectVideoControlRequest("POST /audioMode HTTP/1.1"))
        assertTrue(RaopRtspServer.isDirectVideoControlRequest("POST /play HTTP/1.1"))
        assertFalse(RaopRtspServer.isDirectVideoControlRequest("SETUP rtsp://10.0.0.2/1 RTSP/1.0"))
    }
}
