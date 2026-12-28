#include <jni.h>
#include <android/log.h>
#include <android/sharedmem.h>
#include <cerrno>
#include <unistd.h>

#include "oboe_consumer.hpp"
#include "session_producer.hpp"
#include "shared_ring_buffer.hpp"
#include "video_consumer_ring.hpp"

namespace {
tvplayair::SharedRingBuffer gProducerVideo;
tvplayair::SharedRingBuffer gProducerAudio;
tvplayair::VideoConsumerRing gConsumerVideo;
tvplayair::SharedRingBuffer gConsumerAudio;

int createProducerBuffer(int legacyFd, const char* name, size_t bytes, uint32_t capacity,
                         uint32_t payloadCapacity, tvplayair::SharedRingBuffer& ring) {
    int fd;
    if (__builtin_available(android 26, *)) {
        fd = ASharedMemory_create(name, bytes);
    } else {
        fd = ::dup(legacyFd);
    }
    if (fd < 0) return -1;
    const int mappingFd = ::dup(fd);
    if (mappingFd < 0 || !ring.mapFd(mappingFd, bytes, true, capacity, payloadCapacity)) {
        ::close(fd);
        return -1;
    }
    return fd; // caller adopts this descriptor; ring owns only its mmap
}
}

extern "C" JNIEXPORT jint JNICALL
Java_com_tvplayair_receiver_session_NativeSharedMemory_nativeCreateProducerBuffer(
    JNIEnv*, jobject, jint kind, jint legacyFd) {
    // NativeSharedMemory.kt holds the same sizes.
    if (kind == 0) return createProducerBuffer(legacyFd, "tvplayair-video", 32 * 1024 * 1024,
                                                8, tvplayair::kMaxVideoPacketBytes, gProducerVideo);
    if (kind == 1) return createProducerBuffer(legacyFd, "tvplayair-audio", 1280 * 1024,
                                                256, 4 * 1024, gProducerAudio);
    return -1;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_tvplayair_receiver_session_NativeSharedMemory_nativeMapConsumerBuffer(
    JNIEnv*, jobject, jint kind, jint fd, jlong bytes) {
    bool mapped = false;
    if (kind == 0) {
        mapped = gConsumerVideo.mapFd(fd, static_cast<size_t>(bytes));
    } else if (kind == 1) {
        tvplayair::oboeConsumer().stop();
        mapped = gConsumerAudio.mapFd(fd, static_cast<size_t>(bytes), false);
    } else {
        ::close(fd);
    }
    if (!mapped) {
        __android_log_print(
            ANDROID_LOG_ERROR,
            "TVPlayAirIPC",
            "nativeMapConsumerBuffer failed: kind=%d bytes=%lld errno=%d",
            kind,
            static_cast<long long>(bytes),
            errno);
    }
    return mapped ? JNI_TRUE : JNI_FALSE;
}

namespace tvplayair {
SharedRingBuffer& producerVideoRing() {
    return gProducerVideo;
}

SharedRingBuffer& producerAudioRing() {
    return gProducerAudio;
}

SharedRingBuffer& consumerAudioRing() {
    return gConsumerAudio;
}
} // namespace tvplayair

extern "C" JNIEXPORT void JNICALL
Java_com_tvplayair_receiver_session_NativeSharedMemory_nativeDetachConsumerBuffers(
    JNIEnv*, jobject) {
    tvplayair::oboeConsumer().stop();
    gConsumerVideo.detach();
    gConsumerAudio.detach();
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_tvplayair_receiver_session_NativeSharedMemory_nativeVideoConsumerEpoch(
    JNIEnv*, jobject) {
    return gConsumerVideo.epoch();
}

extern "C" JNIEXPORT jint JNICALL
Java_com_tvplayair_receiver_session_NativeSharedMemory_nativeReadVideoPacket(
    JNIEnv* env, jobject, jobject directBuffer, jint generationId, jlong epoch) {
    if (!directBuffer) return -2;
    void* dst = env->GetDirectBufferAddress(directBuffer);
    const jlong capacity = env->GetDirectBufferCapacity(directBuffer);
    if (!dst || capacity <= 0) return -2;

    uint32_t outSize = 0;
    const tvplayair::RingResult result = gConsumerVideo.readPacket(
        epoch, dst, static_cast<uint32_t>(capacity), &outSize, static_cast<uint32_t>(generationId));
    if (result == tvplayair::RingResult::Ok) return static_cast<jint>(outSize);
    if (result == tvplayair::RingResult::Empty) return 0;
    if (result == tvplayair::RingResult::StaleGeneration) return -1;
    return -2;
}

extern "C" JNIEXPORT void JNICALL
Java_com_tvplayair_receiver_session_NativeSharedMemory_nativeRequestVideoRestart(
    JNIEnv*, jobject, jlong epoch) {
    gConsumerVideo.requestRestart(epoch);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_tvplayair_receiver_session_NativeSharedMemory_nativeVideoRestartRequests(
    JNIEnv*, jobject) {
    return static_cast<jint>(gProducerVideo.restartRequests());
}

extern "C" JNIEXPORT void JNICALL
Java_com_tvplayair_receiver_session_NativeSharedMemory_nativeDestroyProducerBuffers(
    JNIEnv*, jobject) {
    gProducerVideo.detach();
    gProducerAudio.detach();
}
