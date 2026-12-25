package com.bytedump.app

import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicLong

/**
 * Lock-free single-producer / single-consumer circular byte buffer.
 *
 * Pre-allocates a single power-of-two ByteArray once per session so the USB
 * read loop and FileOutputStream writer never allocate per packet and trigger
 * minimal GC pauses.
 *
 * Producer (high-priority USB reader thread) calls [write].
 * Consumer (dedicated disk writer thread) calls [drainTo].
 */
class ByteRingBuffer(capacityPowerOfTwo: Int = DEFAULT_CAPACITY_BYTES) {
    init {
        require(capacityPowerOfTwo > 0 && (capacityPowerOfTwo and (capacityPowerOfTwo - 1)) == 0) {
            "Buffer capacity must be a power of two"
        }
    }

    val capacity: Int = capacityPowerOfTwo
    private val mask: Int = capacity - 1
    private val storage = ByteArray(capacity)

    // Monotonic byte counters; masked only when indexing into [storage].
    private val writePos = AtomicLong(0L)
    private val readPos = AtomicLong(0L)

    // Count of bytes that could not fit while disk I/O stalled completely.
    private val droppedCount = AtomicLong(0L)

    /**
     * Copies [length] raw bytes from [src] starting at [offset] without modifying them.
     * Never blocks; returns the exact number of bytes written (0..length).
     * Any excess bytes when completely full are counted in [droppedBytes].
     */
    fun write(src: ByteArray, offset: Int, length: Int): Int {
        if (length <= 0) return 0

        val w = writePos.get()
        val r = readPos.get()
        val available = capacity - (w - r).toInt()

        if (available <= 0) {
            droppedCount.addAndGet(length.toLong())
            return 0
        }

        val toCopy = if (length < available) length else available
        val startIdx = (w and mask.toLong()).toInt()
        val firstSpan = minOf(toCopy, capacity - startIdx)

        System.arraycopy(src, offset, storage, startIdx, firstSpan)
        val remainder = toCopy - firstSpan
        if (remainder > 0) {
            System.arraycopy(src, offset + firstSpan, storage, 0, remainder)
        }

        // Release store so the writer thread sees copied bytes before advancing writePos.
        writePos.set(w + toCopy)

        if (toCopy < length) {
            droppedCount.addAndGet((length - toCopy).toLong())
        }
        return toCopy
    }

    /**
     * Writes all currently buffered bytes straight from [storage] into [output]
     * using zero intermediate copies. Handles wraparound in at most two syscalls.
     * Returns the exact number of bytes flushed to the FileOutputStream.
     */
    fun drainTo(output: FileOutputStream, maxChunkBytes: Int = MAX_WRITE_SPAN_BYTES): Int {
        val w = writePos.get()
        val r = readPos.get()
        val readable = (w - r).toInt()
        if (readable <= 0) return 0

        var remaining = minOf(readable, maxChunkBytes)
        var cursor = r
        var totalWritten = 0

        while (remaining > 0) {
            val idx = (cursor and mask.toLong()).toInt()
            val contiguous = minOf(remaining, capacity - idx)
            output.write(storage, idx, contiguous)
            cursor += contiguous
            remaining -= contiguous
            totalWritten += contiguous
        }

        // Release store so the USB reader can immediately reclaim drained space.
        readPos.set(cursor)
        return totalWritten
    }

    fun usedBytes(): Int = (writePos.get() - readPos.get()).toInt().coerceIn(0, capacity)

    fun droppedBytes(): Long = droppedCount.get()

    fun reset() {
        writePos.set(0L)
        readPos.set(0L)
        droppedCount.set(0L)
    }

    companion object {
        // 16 MiB flat buffer absorbs ~1.4 seconds at 921,600 bps * 120 or UFS fsync stalls.
        const val DEFAULT_CAPACITY_BYTES = 16 * 1024 * 1024
        // Cap single write() syscall to 256 KiB for smooth disk scheduling and responsiveness.
        const val MAX_WRITE_SPAN_BYTES = 256 * 1024
    }
}
