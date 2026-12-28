package com.tvplayair.receiver.session

import java.nio.ByteBuffer

object NativeSharedMemory {
    // Native RingResult values.
    const val VIDEO_WRITE_OK = 0
    const val VIDEO_WRITE_FULL = 2

    const val MAX_VIDEO_PACKET_BYTES = 4 * 1024 * 1024 - 4096

    // The app maps each buffer with the size that nativeCreateProducerBuffer gives it.
    const val VIDEO_BUFFER_BYTES = 32L * 1024 * 1024
    const val AUDIO_BUFFER_BYTES = 1_280L * 1024

    init {
        System.loadLibrary("tvplayair_native")
    }

    external fun nativeCreateProducerBuffer(kind: Int, legacyFd: Int): Int
    external fun nativeMapConsumerBuffer(kind: Int, fd: Int, bytes: Long): Boolean
    external fun nativeVideoConsumerEpoch(): Long
    external fun nativeRequestVideoRestart(epoch: Long)
    external fun nativeVideoRestartRequests(): Int
    external fun nativeReadVideoPacket(directBuffer: ByteBuffer, generationId: Int, epoch: Long): Int
    external fun nativeWriteVideoFrame(
        directBuffer: ByteBuffer,
        size: Int,
        ptsUs: Long,
        isHevc: Boolean,
        isLengthPrefixed: Boolean,
        generationId: Int,
        extraFlags: Int,
        arrivalUs: Long
    ): Int
    external fun nativeConvertMirrorCodecConfig(
        directBuffer: ByteBuffer,
        size: Int,
        isHevc: Boolean
    ): ByteArray?
    external fun nativeWriteAudioPcm(
        directBuffer: ByteBuffer,
        byteCount: Int,
        generationId: Int,
        senderTimeUs: Long
    ): Int
    external fun nativeGetAudioRingFillPercent(): Int
    external fun nativeConfigureAlac(samplesPerFrame: Int, sampleRate: Int): Boolean
    external fun nativeDecodeAlacToPcm(
        alacPacket: ByteArray,
        offset: Int,
        length: Int,
        outPcmShorts: ShortArray
    ): Int
    external fun nativeDetachConsumerBuffers()
    external fun nativeDestroyProducerBuffers()
}
