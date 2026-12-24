package com.tvplayair.receiver.session

import android.os.SharedMemory
import android.system.OsConstants

/**
 * Covers cross the process boundary outside Binder. Its buffer is small and shared by every pending
 * call, so a few covers in a row could make it drop the one that replaces the previous song's.
 */
internal fun ByteArray.toArtworkMemory(): SharedMemory {
    val memory = SharedMemory.create("artwork", size)
    try {
        val buffer = memory.mapReadWrite()
        try {
            buffer.put(this)
        } finally {
            SharedMemory.unmap(buffer)
        }
        memory.setProtect(OsConstants.PROT_READ)
        return memory
    } catch (error: Exception) {
        memory.close()
        throw error
    }
}

internal fun SharedMemory.readArtwork(): ByteArray = use {
    val buffer = mapReadOnly()
    try {
        ByteArray(size).also { bytes -> buffer.get(bytes) }
    } finally {
        SharedMemory.unmap(buffer)
    }
}
