package kotlinx.cbor.buffer

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.nio.ByteBuffer

/** A bounded ring. Callers serialize access; published slices survive subsequent writes. */
class LongCircularByteBuffer internal constructor(
    private var _readPos: Long = 0,
    private var _writePos: Long = 0,
    private var _currentSize: Long = 0,
    private var memorySegment: MemorySegment,
) {
    val capacity: Long = memorySegment.byteSize()
    val readPos: Long get() = _readPos
    val writePos: Long get() = _writePos
    val currentSize: Long get() = _currentSize
    private var exposedStart = capacity
    private var exposedEnd = 0L

    init {
        require(capacity > 0) { "Capacity must be positive" }
    }

    private fun advance(
        pos: Long,
        n: Long
    ): Long = if (n >= capacity - pos) n - (capacity - pos) else pos + n

    private fun prepareWrite(n: Long) {
        require(n >= 0) { "LongCircularByteBuffer negative write length: $n" }
        check(n <= capacity - _currentSize) {
            "LongCircularByteBuffer is full: needed $n bytes, available=${capacity - _currentSize}, unread=$_currentSize, capacity=$capacity"
        }
        val first = minOf(n, capacity - _writePos)
        val overlaps =
            (_writePos < exposedEnd && _writePos + first > exposedStart) ||
                (n > first && n - first > exposedStart && exposedEnd > 0)
        if (overlaps) {
            // ponytail: allocates capacity on slice reuse; segmented storage if frequent wraps dominate.
            val replacement = allocateSegment(capacity)
            if (_currentSize > 0) {
                val unreadFirst = minOf(_currentSize, capacity - _readPos)
                MemorySegment.copy(memorySegment, _readPos, replacement, _readPos, unreadFirst)
                if (unreadFirst < _currentSize) {
                    MemorySegment.copy(memorySegment, 0, replacement, 0, _currentSize - unreadFirst)
                }
            }
            memorySegment = replacement
            exposedStart = capacity
            exposedEnd = 0
        }
    }

    fun putByte(byte: Byte) {
        prepareWrite(1)
        memorySegment.set(ValueLayout.JAVA_BYTE, _writePos, byte)
        _writePos = advance(_writePos, 1)
        _currentSize++
    }

    private fun putNumber(
        value: Long,
        size: Int
    ) {
        prepareWrite(size.toLong())
        for (shift in (size - 1) * 8 downTo 0 step 8) {
            memorySegment.set(ValueLayout.JAVA_BYTE, _writePos, (value ushr shift).toByte())
            _writePos = advance(_writePos, 1)
        }
        _currentSize += size
    }

    fun putShort(short: Short) = putNumber(short.toLong(), 2)

    fun putInt(int: Int) = putNumber(int.toLong(), 4)

    fun putLong(long: Long) = putNumber(long, 8)

    private fun putSegment(source: MemorySegment) {
        val size = source.byteSize()
        prepareWrite(size)
        val first = minOf(size, capacity - _writePos)
        MemorySegment.copy(source, 0, memorySegment, _writePos, first)
        if (first < size) MemorySegment.copy(source, first, memorySegment, 0, size - first)
        _writePos = advance(_writePos, size)
        _currentSize += size
    }

    fun put(buffer: ByteBuffer) = putSegment(MemorySegment.ofBuffer(buffer))

    fun put(buffer: LongByteBuffer) = putSegment(buffer.asSlice())

    fun getByte(): Byte {
        check(_currentSize > 0) { "LongCircularByteBuffer is empty (needed 1 byte, unread=0, capacity=$capacity)" }
        val value = memorySegment.get(ValueLayout.JAVA_BYTE, _readPos)
        _readPos = advance(_readPos, 1)
        _currentSize--
        return value
    }

    private fun getNumber(size: Int): Long {
        check(_currentSize >= size) {
            if (_currentSize == 0L) {
                "LongCircularByteBuffer is empty (needed $size bytes, unread=0, capacity=$capacity)"
            } else {
                "LongCircularByteBuffer underflow: needed $size bytes, unread=$_currentSize, capacity=$capacity"
            }
        }
        var value = 0L
        repeat(size) { value = (value shl 8) or (getByte().toLong() and 255) }
        return value
    }

    fun getShort(): Short = getNumber(2).toShort()

    fun getInt(): Int = getNumber(4).toInt()

    fun getLong(): Long = getNumber(8)

    @JvmSynthetic
    internal fun asSlice(
        offset: Long,
        newSize: Long
    ): MemorySegment {
        require(offset in 0 until capacity && newSize in 0..capacity) {
            "LongCircularByteBuffer slice (offset=$offset, size=$newSize) exceeds capacity=$capacity (unread=$_currentSize)"
        }
        if (newSize <= capacity - offset) {
            if (newSize > 0) {
                exposedStart = minOf(exposedStart, offset)
                exposedEnd = maxOf(exposedEnd, offset + newSize)
            }
            return memorySegment.asSlice(offset, newSize)
        }
        val result = allocateSegment(newSize)
        val first = capacity - offset
        MemorySegment.copy(memorySegment, offset, result, 0, first)
        MemorySegment.copy(memorySegment, 0, result, first, newSize - first)
        return result
    }

    fun readSkip(n: Long): Long {
        require(n >= 0) { "LongCircularByteBuffer negative read length: $n" }
        check(n <= _currentSize) {
            if (_currentSize == 0L) {
                "LongCircularByteBuffer is empty (needed $n bytes, unread=0, capacity=$capacity)"
            } else {
                "LongCircularByteBuffer underflow: needed $n bytes, unread=$_currentSize, capacity=$capacity"
            }
        }
        val previous = _readPos
        _readPos = advance(_readPos, n)
        _currentSize -= n
        return previous
    }

    fun clear() {
        _readPos = 0
        _writePos = 0
        _currentSize = 0
    }

    companion object {
        private fun allocateSegment(size: Long): MemorySegment =
            if (size <= Int.MAX_VALUE) MemorySegment.ofArray(ByteArray(size.toInt())) else Arena.ofAuto().allocate(size)

        @JvmStatic
        fun allocate(capacity: Long): LongCircularByteBuffer {
            require(capacity > 0) { "Capacity must be positive" }
            return LongCircularByteBuffer(memorySegment = allocateSegment(capacity))
        }
    }
}
