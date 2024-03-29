package kotlinx.cbor.buffer

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.nio.ByteBuffer

/**
 * A circular byte buffer that will allow wrapping around to the beginning of the buffer instead of overflowing.
 * You can read and write from this buffer at the same time with having to flip it.
 */
class LongCircularByteBuffer(
    private var _readPos: Long = 0,
    private var _writePos: Long = 0,
    private var _currentSize: Long = 0,
    private val memorySegment: MemorySegment,
) {
    private val log by lazy { KotlinLogging.logger { } }

    private val readMutex = Mutex()
    private val writeMutex = Mutex()
    private val readWriteMutex = Mutex()
    private val readSemaphore = Semaphore(permits = 1, acquiredPermits = 1)
    private val writeSemaphore = Semaphore(permits = 1, acquiredPermits = 0)

    val capacity: Long by lazy { memorySegment.byteSize() }
    val readPos: Long get() = _readPos
    val writePos: Long get() = _writePos
    val currentSize: Long get() = _currentSize

    suspend fun putByte(byte: Byte) {
        writeMutex.withLock {
            awaitWriteBytes(1)
            readWriteMutex.withLock {
                if (_currentSize == capacity) {
                    throw IllegalStateException("Buffer is full")
                }
                memorySegment.set(ValueLayout.OfByte.JAVA_BYTE, _writePos, byte)
                _writePos = (_writePos + 1) % capacity
                _currentSize++
                releaseReadSemaphore()
            }
        }
    }

    suspend fun putShort(short: Short) {
        writeMutex.withLock {
            awaitWriteBytes(2)
            readWriteMutex.withLock {
                if (_currentSize + 2 > capacity) {
                    throw IllegalStateException("Buffer is full")
                }
                memorySegment.set(ValueLayout.OfByte.JAVA_BYTE, _writePos, (short.toInt() shr 8).toByte())
                _writePos = (_writePos + 1) % capacity
                memorySegment.set(ValueLayout.OfByte.JAVA_BYTE, _writePos, short.toByte())
                _writePos = (_writePos + 1) % capacity
                _currentSize += 2
                releaseReadSemaphore()
            }
        }
    }

    suspend fun putInt(int: Int) {
        writeMutex.withLock {
            awaitWriteBytes(4)
            readWriteMutex.withLock {
                if (_currentSize + 4 > capacity) {
                    throw IllegalStateException("Buffer is full")
                }
                memorySegment.set(ValueLayout.OfByte.JAVA_BYTE, _writePos, (int shr 24).toByte())
                _writePos = (_writePos + 1) % capacity
                memorySegment.set(ValueLayout.OfByte.JAVA_BYTE, _writePos, (int shr 16).toByte())
                _writePos = (_writePos + 1) % capacity
                memorySegment.set(ValueLayout.OfByte.JAVA_BYTE, _writePos, (int shr 8).toByte())
                _writePos = (_writePos + 1) % capacity
                memorySegment.set(ValueLayout.OfByte.JAVA_BYTE, _writePos, int.toByte())
                _writePos = (_writePos + 1) % capacity
                _currentSize += 4
                releaseReadSemaphore()
            }
        }
    }

    suspend fun putLong(long: Long) {
        writeMutex.withLock {
            awaitWriteBytes(8)
            readWriteMutex.withLock {
                if (_currentSize + 8 > capacity) {
                    throw IllegalStateException("Buffer is full")
                }
                memorySegment.set(ValueLayout.OfByte.JAVA_BYTE, _writePos, (long shr 56).toByte())
                _writePos = (_writePos + 1) % capacity
                memorySegment.set(ValueLayout.OfByte.JAVA_BYTE, _writePos, (long shr 48).toByte())
                _writePos = (_writePos + 1) % capacity
                memorySegment.set(ValueLayout.OfByte.JAVA_BYTE, _writePos, (long shr 40).toByte())
                _writePos = (_writePos + 1) % capacity
                memorySegment.set(ValueLayout.OfByte.JAVA_BYTE, _writePos, (long shr 32).toByte())
                _writePos = (_writePos + 1) % capacity
                memorySegment.set(ValueLayout.OfByte.JAVA_BYTE, _writePos, (long shr 24).toByte())
                _writePos = (_writePos + 1) % capacity
                memorySegment.set(ValueLayout.OfByte.JAVA_BYTE, _writePos, (long shr 16).toByte())
                _writePos = (_writePos + 1) % capacity
                memorySegment.set(ValueLayout.OfByte.JAVA_BYTE, _writePos, (long shr 8).toByte())
                _writePos = (_writePos + 1) % capacity
                memorySegment.set(ValueLayout.OfByte.JAVA_BYTE, _writePos, long.toByte())
                _writePos = (_writePos + 1) % capacity
                _currentSize += 8
                releaseReadSemaphore()
            }
        }
    }

    suspend fun put(buffer: ByteBuffer) {
        writeMutex.withLock {
            val remaining = buffer.remaining().toLong()
            awaitWriteBytes(remaining)
            readWriteMutex.withLock {
                if (_currentSize + remaining > capacity) {
                    throw IllegalStateException("Buffer is full")
                }
                if (_writePos + remaining > capacity) {
                    // write first part
                    val firstSize = capacity - _writePos
                    val slice = MemorySegment.ofBuffer(buffer)
                    val firstSlice = slice.asSlice(0, firstSize)
                    MemorySegment.copy(firstSlice, 0, memorySegment, _writePos, firstSize)
                    _writePos = (_writePos + firstSize) % capacity
                    _currentSize += firstSize
                    // write second part
                    val secondSize = remaining - firstSize
                    val secondSlice = slice.asSlice(firstSize, secondSize)
                    MemorySegment.copy(secondSlice, 0, memorySegment, _writePos, secondSize)
                    _writePos = (_writePos + secondSize) % capacity
                    _currentSize += secondSize
                } else {
                    val slice = MemorySegment.ofBuffer(buffer)
                    MemorySegment.copy(slice, 0, memorySegment, _writePos, remaining)
                    _writePos = (_writePos + remaining) % capacity
                    _currentSize += remaining
                }
                releaseReadSemaphore()
            }
        }
    }

    suspend fun put(buffer: LongByteBuffer) {
        writeMutex.withLock {
            val remaining = buffer.remaining()
            awaitWriteBytes(remaining)
            readWriteMutex.withLock {
                if (_currentSize + remaining > capacity) {
                    throw IllegalStateException("Buffer is full")
                }
                if (_writePos + remaining > capacity) {
                    // write first part
                    val firstSize = capacity - _writePos
                    val slice = buffer.asSlice()
                    val firstSlice = slice.asSlice(0, firstSize)
                    MemorySegment.copy(firstSlice, 0, memorySegment, _writePos, firstSize)
                    _writePos = (_writePos + firstSize) % capacity
                    _currentSize += firstSize
                    // write second part
                    val secondSize = remaining - firstSize
                    val secondSlice = slice.asSlice(firstSize, secondSize)
                    MemorySegment.copy(secondSlice, 0, memorySegment, _writePos, secondSize)
                    _writePos = (_writePos + secondSize) % capacity
                    _currentSize += secondSize
                } else {
                    val slice = buffer.asSlice()
                    MemorySegment.copy(slice, 0, memorySegment, _writePos, remaining)
                    _writePos = (_writePos + remaining) % capacity
                    _currentSize += remaining
                }
                releaseReadSemaphore()
            }
        }
    }

    suspend fun getByte(): Byte {
        readMutex.withLock {
            awaitReadBytes(1)
            return readWriteMutex.withLock {
                if (_currentSize == 0L) {
                    throw IllegalStateException("Buffer is empty")
                }
                val byte = memorySegment.get(ValueLayout.OfByte.JAVA_BYTE, _readPos)
                _readPos = (_readPos + 1) % capacity
                _currentSize--
                releaseWriteSemaphore()
                byte
            }
        }
    }

    suspend fun getShort(): Short {
        readMutex.withLock {
            awaitReadBytes(2)
            return readWriteMutex.withLock {
                if (_currentSize < 2) {
                    throw IllegalStateException("Buffer is empty")
                }
                val byte1 = memorySegment.get(ValueLayout.OfByte.JAVA_BYTE, _readPos).toUByte().toInt()
                _readPos = (_readPos + 1) % capacity
                val byte2 = memorySegment.get(ValueLayout.OfByte.JAVA_BYTE, _readPos).toUByte().toInt()
                _readPos = (_readPos + 1) % capacity
                _currentSize -= 2
                releaseWriteSemaphore()
                ((byte1 shl 8) or byte2).toShort()
            }
        }
    }

    suspend fun getInt(): Int {
        readMutex.withLock {
            awaitReadBytes(4)
            return readWriteMutex.withLock {
                if (_currentSize < 4) {
                    throw IllegalStateException("Buffer is empty")
                }
                val byte1 = memorySegment.get(ValueLayout.OfByte.JAVA_BYTE, _readPos).toUByte().toInt()
                _readPos = (_readPos + 1) % capacity
                val byte2 = memorySegment.get(ValueLayout.OfByte.JAVA_BYTE, _readPos).toUByte().toInt()
                _readPos = (_readPos + 1) % capacity
                val byte3 = memorySegment.get(ValueLayout.OfByte.JAVA_BYTE, _readPos).toUByte().toInt()
                _readPos = (_readPos + 1) % capacity
                val byte4 = memorySegment.get(ValueLayout.OfByte.JAVA_BYTE, _readPos).toUByte().toInt()
                _readPos = (_readPos + 1) % capacity
                _currentSize -= 4
                releaseWriteSemaphore()
                ((byte1 shl 24) or (byte2 shl 16) or (byte3 shl 8) or byte4)
            }
        }
    }

    suspend fun getLong(): Long {
        readMutex.withLock {
            awaitReadBytes(8)
            return readWriteMutex.withLock {
                if (_currentSize < 8) {
                    throw IllegalStateException("Buffer is empty")
                }
                val byte1 = memorySegment.get(ValueLayout.OfByte.JAVA_BYTE, _readPos).toUByte().toLong()
                _readPos = (_readPos + 1) % capacity
                val byte2 = memorySegment.get(ValueLayout.OfByte.JAVA_BYTE, _readPos).toUByte().toLong()
                _readPos = (_readPos + 1) % capacity
                val byte3 = memorySegment.get(ValueLayout.OfByte.JAVA_BYTE, _readPos).toUByte().toLong()
                _readPos = (_readPos + 1) % capacity
                val byte4 = memorySegment.get(ValueLayout.OfByte.JAVA_BYTE, _readPos).toUByte().toLong()
                _readPos = (_readPos + 1) % capacity
                val byte5 = memorySegment.get(ValueLayout.OfByte.JAVA_BYTE, _readPos).toUByte().toLong()
                _readPos = (_readPos + 1) % capacity
                val byte6 = memorySegment.get(ValueLayout.OfByte.JAVA_BYTE, _readPos).toUByte().toLong()
                _readPos = (_readPos + 1) % capacity
                val byte7 = memorySegment.get(ValueLayout.OfByte.JAVA_BYTE, _readPos).toUByte().toLong()
                _readPos = (_readPos + 1) % capacity
                val byte8 = memorySegment.get(ValueLayout.OfByte.JAVA_BYTE, _readPos).toUByte().toLong()
                _readPos = (_readPos + 1) % capacity
                _currentSize -= 8
                releaseWriteSemaphore()
                ((byte1 shl 56) or (byte2 shl 48) or (byte3 shl 40) or (byte4 shl 32) or (byte5 shl 24) or (byte6 shl 16) or (byte7 shl 8) or byte8)
            }
        }
    }

    fun asSlice(
        offset: Long,
        newSize: Long
    ): MemorySegment {
        return if (offset + newSize <= capacity) {
            // Item does not wrap around. Just return the slice.
            memorySegment.asSlice(offset, newSize)
        } else {
            // Item wraps around. allocate new memory segment and copy the data.
            val slice = Arena.ofAuto().allocate(newSize)
            val firstSize = capacity - offset
            MemorySegment.copy(memorySegment, offset, slice, 0, firstSize)
            MemorySegment.copy(memorySegment, 0, slice, firstSize, newSize - firstSize)
            slice
        }
    }

    private suspend fun awaitReadBytes(n: Long) {
        while (_currentSize < n) {
            // Not enough bytes available to read. Wait for more.
            log.trace { "Not enough bytes available to read ($n). Only ($_currentSize) available. Wait for more." }
            readSemaphore.acquire()
        }
    }

    private suspend fun awaitWriteBytes(n: Long) {
        while (capacity - _currentSize < n) {
            // Not enough space available to write. Wait for more.
            log.trace { "Not enough space available to write ($n). Only (${capacity - _currentSize}) available. Wait for more." }
            writeSemaphore.acquire()
        }
    }

    /**
     * Get the read position and add n to it. This will move the read position forward by n bytes.
     */
    suspend fun readSkip(n: Long): Long {
        awaitReadBytes(n)
        readWriteMutex.withLock {
            val pos = _readPos
            _readPos = (_readPos + n) % capacity
            _currentSize -= n
            releaseWriteSemaphore()
            return pos
        }
    }

    suspend fun clear() {
        readWriteMutex.withLock {
            _readPos = 0
            _writePos = 0
            _currentSize = 0
        }
    }

    private fun releaseReadSemaphore() {
        try {
            if (readSemaphore.availablePermits == 0) {
                readSemaphore.release()
            }
        } catch (e: IllegalStateException) {
            log.trace { "Read semaphore already released" }
        }
    }

    private fun releaseWriteSemaphore() {
        try {
            if (writeSemaphore.availablePermits == 0) {
                writeSemaphore.release()
            }
        } catch (e: IllegalStateException) {
            log.trace { "Write semaphore already released" }
        }
    }

    companion object {
        fun allocate(capacity: Long): LongCircularByteBuffer {
            val memorySegment = Arena.ofAuto().allocate(capacity)
            return LongCircularByteBuffer(memorySegment = memorySegment)
        }
    }
}
