package kotlinx.cbor.buffer

import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout

class LongByteBuffer internal constructor(
    var mark: Long = -1,
    var position: Long = 0,
    var limit: Long = 0,
    var capacity: Long = 0,
    private val memorySegment: MemorySegment,
) {
    fun flip(): LongByteBuffer {
        limit = position
        position = 0
        mark = -1
        return this
    }

    fun rewind(): LongByteBuffer {
        position = 0
        mark = -1
        return this
    }

    fun clear(): LongByteBuffer {
        position = 0
        limit = capacity
        mark = -1
        return this
    }

    fun remaining(): Long = limit - position

    fun hasRemaining(): Boolean = position < limit

    fun position(newPosition: Long): Long {
        val oldPosition = position
        position = newPosition
        return oldPosition
    }

    fun limit(newLimit: Long): Long {
        val oldLimit = limit
        limit = newLimit
        return oldLimit
    }

    fun position(): Long = position

    fun limit(): Long = limit

    fun capacity(): Long = capacity

    fun mark(): Long {
        mark = position
        return mark
    }

    fun put(b: Byte): LongByteBuffer {
        memorySegment.set(ValueLayout.OfByte.JAVA_BYTE, position, b)
        position++
        return this
    }

    fun putShort(s: Short): LongByteBuffer {
        memorySegment.set(ValueLayout.OfByte.JAVA_BYTE, position, ((s.toInt() shr 8) and 0xFF).toByte())
        memorySegment.set(ValueLayout.OfByte.JAVA_BYTE, position + 1, (s.toInt() and 0xFF).toByte())
        position += 2
        return this
    }

    fun putInt(i: Int): LongByteBuffer {
        memorySegment.set(ValueLayout.OfByte.JAVA_BYTE, position, ((i shr 24) and 0xFF).toByte())
        memorySegment.set(ValueLayout.OfByte.JAVA_BYTE, position + 1, ((i shr 16) and 0xFF).toByte())
        memorySegment.set(ValueLayout.OfByte.JAVA_BYTE, position + 2, ((i shr 8) and 0xFF).toByte())
        memorySegment.set(ValueLayout.OfByte.JAVA_BYTE, position + 3, (i and 0xFF).toByte())
        position += 4
        return this
    }

    fun putLong(l: Long): LongByteBuffer {
        memorySegment.set(ValueLayout.OfByte.JAVA_BYTE, position, ((l shr 56) and 0xFF).toByte())
        memorySegment.set(ValueLayout.OfByte.JAVA_BYTE, position + 1, ((l shr 48) and 0xFF).toByte())
        memorySegment.set(ValueLayout.OfByte.JAVA_BYTE, position + 2, ((l shr 40) and 0xFF).toByte())
        memorySegment.set(ValueLayout.OfByte.JAVA_BYTE, position + 3, ((l shr 32) and 0xFF).toByte())
        memorySegment.set(ValueLayout.OfByte.JAVA_BYTE, position + 4, ((l shr 24) and 0xFF).toByte())
        memorySegment.set(ValueLayout.OfByte.JAVA_BYTE, position + 5, ((l shr 16) and 0xFF).toByte())
        memorySegment.set(ValueLayout.OfByte.JAVA_BYTE, position + 6, ((l shr 8) and 0xFF).toByte())
        memorySegment.set(ValueLayout.OfByte.JAVA_BYTE, position + 7, (l and 0xFF).toByte())
        position += 8
        return this
    }

    fun put(src: LongByteBuffer): LongByteBuffer {
        MemorySegment.copy(src.memorySegment, src.position, memorySegment, position, src.remaining())
        position += src.remaining()
        src.position = src.limit
        return this
    }

    fun get(): Byte {
        val b = memorySegment.get(ValueLayout.OfByte.JAVA_BYTE, position)
        position++
        return b
    }

    fun getShort(): Short {
        val byte1 = memorySegment.get(ValueLayout.OfByte.JAVA_BYTE, position)
        val byte2 = memorySegment.get(ValueLayout.OfByte.JAVA_BYTE, position + 1)
        position += 2
        return (((byte1.toInt() and 0xff) shl 8) or (byte2.toInt() and 0xff)).toShort()
    }

    fun getInt(): Int {
        val byte1 = memorySegment.get(ValueLayout.OfByte.JAVA_BYTE, position)
        val byte2 = memorySegment.get(ValueLayout.OfByte.JAVA_BYTE, position + 1)
        val byte3 = memorySegment.get(ValueLayout.OfByte.JAVA_BYTE, position + 2)
        val byte4 = memorySegment.get(ValueLayout.OfByte.JAVA_BYTE, position + 3)
        position += 4
        return (((byte1.toInt() and 0xff) shl 24) or ((byte2.toInt() and 0xff) shl 16) or ((byte3.toInt() and 0xff) shl 8) or (byte4.toInt() and 0xff))
    }

    fun getLong(): Long {
        val byte1 = memorySegment.get(ValueLayout.OfByte.JAVA_BYTE, position)
        val byte2 = memorySegment.get(ValueLayout.OfByte.JAVA_BYTE, position + 1)
        val byte3 = memorySegment.get(ValueLayout.OfByte.JAVA_BYTE, position + 2)
        val byte4 = memorySegment.get(ValueLayout.OfByte.JAVA_BYTE, position + 3)
        val byte5 = memorySegment.get(ValueLayout.OfByte.JAVA_BYTE, position + 4)
        val byte6 = memorySegment.get(ValueLayout.OfByte.JAVA_BYTE, position + 5)
        val byte7 = memorySegment.get(ValueLayout.OfByte.JAVA_BYTE, position + 6)
        val byte8 = memorySegment.get(ValueLayout.OfByte.JAVA_BYTE, position + 7)
        position += 8
        return (((byte1.toLong() and 0xff) shl 56) or ((byte2.toLong() and 0xff) shl 48) or ((byte3.toLong() and 0xff) shl 40) or ((byte4.toLong() and 0xff) shl 32) or ((byte5.toLong() and 0xff) shl 24) or ((byte6.toLong() and 0xff) shl 16) or ((byte7.toLong() and 0xff) shl 8) or (byte8.toLong() and 0xff))
    }

    @JvmSynthetic
    internal fun asSlice(): MemorySegment {
        return memorySegment.asSlice(position, remaining())
    }

    fun toByteArray(): ByteArray {
        require(remaining() <= Int.MAX_VALUE) { "The buffer is too large" }
        return asSlice().toArray(ValueLayout.JAVA_BYTE)
    }

    internal fun contentSlice(): MemorySegment = memorySegment.asSlice(0, limit)

    internal fun contentEquals(other: LongByteBuffer): Boolean =
        limit == other.limit && MemorySegment.mismatch(memorySegment, 0, limit, other.memorySegment, 0, other.limit) < 0

    internal fun contentHashCode(seed: Int): Int {
        var result = seed
        var offset = 0L
        while (offset < limit) result = 31 * result + memorySegment.get(ValueLayout.JAVA_BYTE, offset++).toInt()
        return result
    }

    fun asString(): String {
        val oldPosition = position
        require(remaining() <= Int.MAX_VALUE) { "The buffer is too large" }
        val byteArray = ByteArray(remaining().toInt())
        for (i in 0 until remaining().toInt()) {
            byteArray[i] = get()
        }
        position = oldPosition
        return String(byteArray, Charsets.UTF_8)
    }

    override fun toString(): String {
        val sb = StringBuilder()
        for (i in 0 until capacity) {
            sb.append(memorySegment.get(ValueLayout.OfByte.JAVA_BYTE, i).toHexString())
            if (i == 15L) {
                sb.append("...")
                break
            }
        }
        return "LongByteBuffer(position=$position, limit=$limit, capacity=$capacity, memorySegment=$sb)"
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LongByteBuffer) return false

        if (mark != other.mark) return false
        if (position != other.position) return false
        if (limit != other.limit) return false
        if (capacity != other.capacity) return false
        if (memorySegment.byteSize() != other.memorySegment.byteSize()) return false
        return MemorySegment.mismatch(
            memorySegment,
            0,
            memorySegment.byteSize(),
            other.memorySegment,
            0,
            other.memorySegment.byteSize()
        ) < 0L
    }

    override fun hashCode(): Int {
        var result = mark.hashCode()
        result = 31 * result + position.hashCode()
        result = 31 * result + limit.hashCode()
        result = 31 * result + capacity.hashCode()
        var i = 0L
        while (i < memorySegment.byteSize()) {
            result = 31 * result + memorySegment.get(ValueLayout.OfByte.JAVA_BYTE, i).toInt()
            i++
        }
        return result
    }

    companion object {
        @JvmStatic
        fun allocate(capacity: Long): LongByteBuffer {
            require(capacity in 0..Int.MAX_VALUE.toLong()) { "Capacity must fit a JVM byte array" }
            val memorySegment = MemorySegment.ofArray(ByteArray(capacity.toInt()))
            // Arena.ofAuto().allocate(capacity)
            return LongByteBuffer(limit = capacity, capacity = capacity, memorySegment = memorySegment)
        }

        @JvmStatic
        fun wrap(array: ByteArray): LongByteBuffer {
            val memorySegment = MemorySegment.ofArray(array)
            return LongByteBuffer(limit = array.size.toLong(), capacity = array.size.toLong(), memorySegment = memorySegment)
        }

        @JvmSynthetic
        internal fun MemorySegment.asLongByteBuffer(): LongByteBuffer {
            return LongByteBuffer(limit = this.byteSize(), capacity = this.byteSize(), memorySegment = this)
        }
    }
}
