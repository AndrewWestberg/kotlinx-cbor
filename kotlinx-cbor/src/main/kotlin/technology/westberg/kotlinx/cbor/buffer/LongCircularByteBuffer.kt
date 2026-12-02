package technology.westberg.kotlinx.cbor.buffer

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.nio.ByteBuffer

/** A bounded ring. Callers serialize access; published slices survive subsequent writes. */
public class LongCircularByteBuffer private constructor(
    private var _readPos: Long,
    private var _writePos: Long,
    private var _currentSize: Long,
    public val capacity: Long,
    rawSegment: Any,
) {
    private var memorySegment: MemorySegment = rawSegment as MemorySegment
    private var backingSize: Long = memorySegment.byteSize()
    public val readPos: Long get() = _readPos
    public val writePos: Long get() = _writePos
    public val currentSize: Long get() = _currentSize
    public val availableSpace: Long get() = capacity - _currentSize
    private var exposedStart = backingSize
    private var exposedEnd = 0L

    @get:JvmSynthetic
    internal var arrayReplacementCount: Int = 0
        private set

    init {
        require(capacity > 0) { "Capacity must be positive" }
    }

    private fun advance(
        pos: Long,
        n: Long
    ): Long =
        if (backingSize == 0L) {
            0L
        } else if (n >= backingSize - pos) {
            n - (backingSize - pos)
        } else {
            pos + n
        }

    private fun prepareWrite(n: Long) {
        require(n >= 0) { "LongCircularByteBuffer negative write length: $n" }
        check(n <= capacity - _currentSize) {
            "LongCircularByteBuffer is full: needed $n bytes, available=${capacity - _currentSize}, unread=$_currentSize, capacity=$capacity"
        }
        if (n == 0L) return
        if (_currentSize + n > backingSize) {
            val targetSize =
                if (backingSize == 0L) {
                    minOf(capacity, maxOf(n, LAZY_BACKING_THRESHOLD))
                } else {
                    val doubled = if (backingSize <= Long.MAX_VALUE / 2L) backingSize * 2L else capacity
                    minOf(capacity, maxOf(_currentSize + n, doubled))
                }
            val nextSeg = allocateSegment(targetSize)
            if (_currentSize > 0L) {
                val unreadFirst = minOf(_currentSize, backingSize - _readPos)
                MemorySegment.copy(memorySegment, _readPos, nextSeg, 0L, unreadFirst)
                if (unreadFirst < _currentSize) {
                    MemorySegment.copy(memorySegment, 0L, nextSeg, unreadFirst, _currentSize - unreadFirst)
                }
                _readPos = 0L
                _writePos = _currentSize
            } else {
                _readPos = 0L
                _writePos = 0L
            }
            memorySegment = nextSeg
            backingSize = targetSize
            exposedStart = targetSize
            exposedEnd = 0L
            return
        }
        val first = minOf(n, backingSize - _writePos)
        val overlaps =
            (_writePos < exposedEnd && _writePos + first > exposedStart) ||
                (n > first && n - first > exposedStart && exposedEnd > 0)
        if (overlaps) {
            // ponytail: allocates backingSize on slice reuse; segmented storage if frequent wraps dominate.
            arrayReplacementCount++
            val replacement = allocateSegment(backingSize)
            if (_currentSize > 0) {
                val unreadFirst = minOf(_currentSize, backingSize - _readPos)
                MemorySegment.copy(memorySegment, _readPos, replacement, _readPos, unreadFirst)
                if (unreadFirst < _currentSize) {
                    MemorySegment.copy(memorySegment, 0, replacement, 0, _currentSize - unreadFirst)
                }
            }
            memorySegment = replacement
            exposedStart = backingSize
            exposedEnd = 0
        }
    }

    public fun putByte(byte: Byte) {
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

    public fun putShort(short: Short): Unit = putNumber(short.toLong(), 2)

    public fun putInt(int: Int): Unit = putNumber(int.toLong(), 4)

    public fun putLong(long: Long): Unit = putNumber(long, 8)

    private fun putSegment(
        source: MemorySegment,
        offset: Long = 0L,
        size: Long = source.byteSize() - offset,
    ) {
        prepareWrite(size)
        if (size == 0L) return
        val first = minOf(size, backingSize - _writePos)
        MemorySegment.copy(source, offset, memorySegment, _writePos, first)
        if (first < size) MemorySegment.copy(source, offset + first, memorySegment, 0, size - first)
        _writePos = advance(_writePos, size)
        _currentSize += size
    }

    public fun put(buffer: ByteBuffer) {
        if (!buffer.hasRemaining()) return
        if (buffer.hasArray()) {
            val len = buffer.remaining()
            val seg = MemorySegment.ofArray(buffer.array())
            putSegment(seg, (buffer.arrayOffset() + buffer.position()).toLong(), len.toLong())
            buffer.position(buffer.limit())
        } else {
            putSegment(MemorySegment.ofBuffer(buffer))
            buffer.position(buffer.limit())
        }
    }

    public fun put(buffer: LongByteBuffer) {
        val rem = buffer.remaining()
        if (rem == 0L) return
        putSegment(buffer.asSlice(), 0L, rem)
        buffer.position(buffer.limit())
    }

    public fun putAvailable(buffer: ByteBuffer): Int {
        val rem = buffer.remaining()
        if (rem == 0 || _currentSize == capacity) return 0
        val count = minOf(rem.toLong(), capacity - _currentSize).toInt()
        if (buffer.hasArray()) {
            val seg = MemorySegment.ofArray(buffer.array())
            putSegment(seg, (buffer.arrayOffset() + buffer.position()).toLong(), count.toLong())
        } else {
            val slice = buffer.duplicate().apply { limit(position() + count) }
            putSegment(MemorySegment.ofBuffer(slice), 0L, count.toLong())
        }
        buffer.position(buffer.position() + count)
        return count
    }

    public fun putAvailable(buffer: LongByteBuffer): Long {
        val rem = buffer.remaining()
        if (rem == 0L || _currentSize == capacity) return 0L
        val count = minOf(rem, capacity - _currentSize)
        putSegment(buffer.asSlice(), 0L, count)
        buffer.position(buffer.position() + count)
        return count
    }

    @JvmOverloads
    public fun putAvailable(
        source: ByteArray,
        offset: Int = 0,
        length: Int = source.size - offset,
    ): Int {
        require(offset >= 0 && length >= 0 && offset <= source.size - length) {
            "Slice (offset=$offset, length=$length) out of bounds for array of size ${source.size}"
        }
        if (length == 0 || _currentSize == capacity) return 0
        val count = minOf(length.toLong(), capacity - _currentSize).toInt()
        putSegment(MemorySegment.ofArray(source), offset.toLong(), count.toLong())
        return count
    }

    @JvmOverloads
    public fun readAvailable(
        dst: ByteArray,
        offset: Int = 0,
        maxLength: Int = dst.size - offset,
    ): Int {
        require(offset >= 0 && maxLength >= 0 && offset <= dst.size - maxLength) {
            "Slice (offset=$offset, length=$maxLength) out of bounds for array of size ${dst.size}"
        }
        if (maxLength == 0 || _currentSize == 0L) return 0
        val count = minOf(maxLength.toLong(), _currentSize)
        val dstSeg = MemorySegment.ofArray(dst)
        val first = minOf(count, backingSize - _readPos)
        MemorySegment.copy(memorySegment, _readPos, dstSeg, offset.toLong(), first)
        if (first < count) {
            MemorySegment.copy(memorySegment, 0L, dstSeg, offset.toLong() + first, count - first)
        }
        _readPos = advance(_readPos, count)
        _currentSize -= count
        return count.toInt()
    }

    public fun readAvailable(dst: ByteBuffer): Int {
        val rem = dst.remaining()
        if (rem == 0 || _currentSize == 0L) return 0
        val count = minOf(rem.toLong(), _currentSize)
        val dstSeg =
            if (dst.hasArray()) {
                MemorySegment.ofArray(dst.array()).asSlice((dst.arrayOffset() + dst.position()).toLong(), count)
            } else {
                MemorySegment.ofBuffer(dst.duplicate().apply { limit(position() + count.toInt()) })
            }
        val first = minOf(count, backingSize - _readPos)
        MemorySegment.copy(memorySegment, _readPos, dstSeg, 0L, first)
        if (first < count) {
            MemorySegment.copy(memorySegment, 0L, dstSeg, first, count - first)
        }
        _readPos = advance(_readPos, count)
        _currentSize -= count
        dst.position(dst.position() + count.toInt())
        return count.toInt()
    }

    public fun readAvailable(dst: LongByteBuffer): Long {
        val rem = dst.remaining()
        if (rem == 0L || _currentSize == 0L) return 0L
        val count = minOf(rem, _currentSize)
        val dstSeg = dst.asSlice()
        val first = minOf(count, backingSize - _readPos)
        MemorySegment.copy(memorySegment, _readPos, dstSeg, 0L, first)
        if (first < count) {
            MemorySegment.copy(memorySegment, 0L, dstSeg, first, count - first)
        }
        _readPos = advance(_readPos, count)
        _currentSize -= count
        dst.position(dst.position() + count)
        return count
    }

    @JvmSynthetic
    internal fun peekContiguousUnread(retainSlice: Boolean): MemorySegment {
        val count = minOf(_currentSize, backingSize - _readPos)
        if (retainSlice && count > 0L) {
            exposedStart = minOf(exposedStart, _readPos)
            exposedEnd = maxOf(exposedEnd, _readPos + count)
        }
        return memorySegment.asSlice(_readPos, count)
    }

    @JvmSynthetic
    internal fun retainAndReadSkip(count: Long) {
        if (count == 0L) return
        require(count > 0L && count <= minOf(_currentSize, backingSize - _readPos)) {
            "Cannot retain contiguous range of $count bytes at readPos=$_readPos (unread=$_currentSize, capacity=$capacity)"
        }
        exposedStart = minOf(exposedStart, _readPos)
        exposedEnd = maxOf(exposedEnd, _readPos + count)
        _readPos = advance(_readPos, count)
        _currentSize -= count
    }

    @JvmSynthetic
    internal fun consumeAndDetachOrRetain(count: Long): Boolean {
        if (count == 0L) return false
        require(count > 0L && count <= minOf(_currentSize, backingSize - _readPos)) {
            "Cannot consume contiguous range of $count bytes at readPos=$_readPos (unread=$_currentSize, capacity=$capacity)"
        }
        val prevReadPos = _readPos
        _readPos = advance(_readPos, count)
        _currentSize -= count
        if (_currentSize == 0L && exposedEnd == 0L && capacity > LAZY_BACKING_THRESHOLD) {
            memorySegment = EMPTY_RING_SEGMENT
            backingSize = 0L
            _readPos = 0L
            _writePos = 0L
            exposedStart = 0L
            exposedEnd = 0L
            return true
        }
        exposedStart = minOf(exposedStart, prevReadPos)
        exposedEnd = maxOf(exposedEnd, prevReadPos + count)
        return false
    }

    public fun getByte(): Byte {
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

    public fun getShort(): Short = getNumber(2).toShort()

    public fun getInt(): Int = getNumber(4).toInt()

    public fun getLong(): Long = getNumber(8)

    @JvmSynthetic
    internal fun asSlice(
        offset: Long,
        newSize: Long
    ): MemorySegment {
        require(offset in 0 until backingSize && newSize in 0..backingSize) {
            "LongCircularByteBuffer slice (offset=$offset, size=$newSize) exceeds capacity=$capacity (unread=$_currentSize)"
        }
        if (newSize <= backingSize - offset) {
            if (newSize > 0) {
                exposedStart = minOf(exposedStart, offset)
                exposedEnd = maxOf(exposedEnd, offset + newSize)
            }
            return memorySegment.asSlice(offset, newSize)
        }
        val result = allocateSegment(newSize)
        val first = backingSize - offset
        MemorySegment.copy(memorySegment, offset, result, 0, first)
        MemorySegment.copy(memorySegment, 0, result, first, newSize - first)
        return result
    }

    public fun readSkip(n: Long): Long {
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

    public fun clear() {
        _readPos = 0
        _writePos = 0
        _currentSize = 0
    }

    public companion object {
        private const val LAZY_BACKING_THRESHOLD: Long = 65_536L
        private val EMPTY_RING_SEGMENT: MemorySegment = MemorySegment.ofArray(ByteArray(0))

        private fun allocateSegment(size: Long): MemorySegment =
            if (size <= Int.MAX_VALUE) MemorySegment.ofArray(ByteArray(size.toInt())) else Arena.ofAuto().allocate(size)

        @JvmSynthetic
        internal operator fun invoke(
            readPos: Long = 0,
            writePos: Long = 0,
            currentSize: Long = 0,
            memorySegment: MemorySegment,
        ): LongCircularByteBuffer = LongCircularByteBuffer(readPos, writePos, currentSize, memorySegment.byteSize(), memorySegment)

        @JvmStatic
        public fun allocate(capacity: Long): LongCircularByteBuffer {
            require(capacity > 0) { "Capacity must be positive" }
            val initialSeg = if (capacity <= LAZY_BACKING_THRESHOLD) allocateSegment(capacity) else EMPTY_RING_SEGMENT
            return LongCircularByteBuffer(0, 0, 0, capacity, initialSeg)
        }
    }
}
