package com.tvplayair.receiver.session

import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SharedMemory
import android.system.Os
import android.system.OsConstants
import androidx.annotation.RequiresApi
import java.io.File
import java.io.RandomAccessFile

/** Keep only the open descriptor. Reserve space before mmap so a full cache cannot cause SIGBUS. */
internal fun anonymousBuffer(directory: File, bytes: Long): ParcelFileDescriptor {
    val file = File.createTempFile("tvplayair-", null, directory)
    try {
        return RandomAccessFile(file, "rw").use { buffer ->
            check(file.delete()) { "Unable to unlink temporary buffer" }
            Os.posix_fallocate(buffer.fd, 0, bytes)
            ParcelFileDescriptor.dup(buffer.fd)
        }
    } finally {
        file.delete()
    }
}

private const val COVER = "cover"

/** The Binder call duplicates the descriptor, never the pixels. */
internal fun ByteArray.withArtwork(directory: File, send: (Bundle) -> Unit) {
    if (Build.VERSION.SDK_INT >= 27) {
        toArtworkMemory().use { memory -> send(Bundle().apply { putParcelable(COVER, memory) }) }
    } else {
        anonymousBuffer(directory, size.toLong()).use { file ->
            var offset = 0
            while (offset < size) {
                val written = Os.pwrite(file.fileDescriptor, this, offset, size - offset, offset.toLong())
                check(written > 0)
                offset += written
            }
            send(Bundle().apply { putParcelable(COVER, file) })
        }
    }
}

@RequiresApi(27)
internal fun ByteArray.toArtworkMemory(): SharedMemory {
    val memory = SharedMemory.create("artwork", size)
    try {
        val buffer = memory.mapReadWrite()
        try {
            buffer.put(this)
        } finally {
            SharedMemory.unmap(buffer)
        }
        check(memory.setProtect(OsConstants.PROT_READ))
        return memory
    } catch (error: Exception) {
        memory.close()
        throw error
    }
}

@Suppress("DEPRECATION")
internal fun Bundle.readArtwork(): ByteArray? {
    if (Build.VERSION.SDK_INT >= 27) {
        return getParcelable<SharedMemory>(COVER)?.use { memory ->
            val buffer = memory.mapReadOnly()
            try {
                ByteArray(memory.size).also { buffer.get(it) }
            } finally {
                SharedMemory.unmap(buffer)
            }
        }
    }
    val file = getParcelable<ParcelFileDescriptor>(COVER) ?: return null
    return ParcelFileDescriptor.AutoCloseInputStream(file).use { it.readBytes() }
}
