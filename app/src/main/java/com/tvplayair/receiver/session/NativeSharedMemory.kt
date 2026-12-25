package com.tvplayair.receiver.session

import java.nio.ByteBuffer

object NativeSharedMemory {
    const val VIDEO_WRITE_OK = 0 // Native RingResult::Ok.

    // The app maps each buffer with the size that nativeCreateProducerBuffer gives it.
    const val VIDEO_BUFFER_BYTES = 16L * 1024 * 1024
    const val AUDIO_BUFFER_BYTES = 1_280L * 1024

    init {
        System.loadLibrary("tvplayair_native")
    }

    external fun nativeCreateProducerBuffer(kind: Int): Int
    external fun nativeMapConsumerBuffer(kind: Int, fd: Int, bytes: Long): Boolean
    external fun nativeVideoConsumerEpoch(): Long
    external fun nativeDiscardPendingVideoPackets(epoch: Long)
    external fun nativeReadVideoPacket(directBuffer: ByteBuffer, generationId: Int, epoch: Long): Int
    external fun nativeWriteVideoFrame(
        directBuffer: ByteBuffer,
        size: Int,
        ptsUs: Long,
        isHevc: Boolean,
        isLengthPrefixed: Boolean,
        generationId: Int,
        extraFlags: Int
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
