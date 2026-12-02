package technology.westberg.kotlinx.cbor.buffer

import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.formatHexByte
import technology.westberg.kotlinx.cbor.model.validateUtf8Slice
import java.io.IOException
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * An [AutoCloseable] read-only memory-mapped [LongByteBuffer] backed by a file channel mapping
 * supporting payloads larger than 2 GiB without exposing `java.lang.foreign` preview types.
 */
public class MappedLongByteBuffer private constructor(
    public val buffer: LongByteBuffer,
    rawArena: Any,
) : AutoCloseable {
    private val arena: Arena = rawArena as Arena

    override fun close() {
        arena.close()
    }

    internal companion object {
        @JvmSynthetic
        internal fun create(
            buffer: LongByteBuffer,
            arena: Arena,
        ): MappedLongByteBuffer = MappedLongByteBuffer(buffer, arena)
    }
}

public class LongByteBuffer private constructor(
    public var mark: Long,
    public var position: Long,
    public var limit: Long,
    public var capacity: Long,
    rawSegment: Any,
) {
    private val memorySegment: MemorySegment = rawSegment as MemorySegment

    public fun flip(): LongByteBuffer {
        limit = position
        position = 0
        mark = -1
        return this
    }

    public fun rewind(): LongByteBuffer {
        position = 0
        mark = -1
        return this
    }

    public fun clear(): LongByteBuffer {
        position = 0
        limit = capacity
        mark = -1
        return this
    }

    public fun remaining(): Long = limit - position

    public fun hasRemaining(): Boolean = position < limit

    public fun position(newPosition: Long): Long {
        val oldPosition = position
        position = newPosition
        return oldPosition
    }

    public fun limit(newLimit: Long): Long {
        val oldLimit = limit
        limit = newLimit
        return oldLimit
    }

    public fun position(): Long = position

    public fun limit(): Long = limit

    public fun capacity(): Long = capacity

    public fun mark(): Long {
        mark = position
        return mark
    }

    public fun put(b: Byte): LongByteBuffer {
        memorySegment.set(ValueLayout.JAVA_BYTE, position, b)
        position++
        return this
    }

    public fun putShort(s: Short): LongByteBuffer {
        memorySegment.set(SHORT_BE_UNALIGNED, position, s)
        position += 2
        return this
    }

    public fun putInt(i: Int): LongByteBuffer {
        memorySegment.set(INT_BE_UNALIGNED, position, i)
        position += 4
        return this
    }

    public fun putLong(l: Long): LongByteBuffer {
        memorySegment.set(LONG_BE_UNALIGNED, position, l)
        position += 8
        return this
    }

    public fun put(src: LongByteBuffer): LongByteBuffer {
        MemorySegment.copy(src.memorySegment, src.position, memorySegment, position, src.remaining())
        position += src.remaining()
        src.position = src.limit
        return this
    }

    @JvmSynthetic
    internal fun put(
        src: ByteArray,
        offset: Int,
        length: Int,
    ): LongByteBuffer {
        require(offset >= 0 && length >= 0 && offset <= src.size - length) {
            "Slice (offset=$offset, length=$length) out of bounds for array of size ${src.size}"
        }
        if (length == 0) return this
        if (remaining() < length.toLong()) {
            throw CborException(
                "LongByteBuffer overflow: attempted to write $length byte(s) with ${remaining()} byte(s) remaining (position=$position, limit=$limit)",
            )
        }
        MemorySegment.copy(src, offset, memorySegment, ValueLayout.JAVA_BYTE, position, length)
        position += length
        return this
    }

    public fun get(): Byte {
        val b = memorySegment.get(ValueLayout.JAVA_BYTE, position)
        position++
        return b
    }

    /**
     * Reads the byte at absolute [index] (`0 <= index < limit`) without modifying [position], [limit], or [mark].
     */
    public fun get(index: Long): Byte {
        if (index < 0L || index >= limit) {
            throw IndexOutOfBoundsException("Index $index out of bounds for limit $limit")
        }
        return memorySegment.get(ValueLayout.JAVA_BYTE, index)
    }

    /**
     * Copies [length] bytes starting at absolute [offset] (`0 <= offset <= limit - length`) into a newly
     * allocated [ByteArray] without modifying [position], [limit], or [mark].
     */
    public fun copyRange(
        offset: Long,
        length: Int,
    ): ByteArray {
        if (offset < 0L || length < 0 || offset > limit - length.toLong()) {
            throw IndexOutOfBoundsException("Range [offset=$offset, length=$length) out of bounds for limit $limit")
        }
        if (length == 0) return ByteArray(0)
        val out = ByteArray(length)
        MemorySegment.copy(memorySegment, ValueLayout.JAVA_BYTE, offset, out, 0, length)
        return out
    }

    public fun getShort(): Short {
        val s = memorySegment.get(SHORT_BE_UNALIGNED, position)
        position += 2
        return s
    }

    public fun getInt(): Int {
        val i = memorySegment.get(INT_BE_UNALIGNED, position)
        position += 4
        return i
    }

    public fun getLong(): Long {
        val l = memorySegment.get(LONG_BE_UNALIGNED, position)
        position += 8
        return l
    }

    @JvmSynthetic
    internal fun writableHeapArrayOrNull(): ByteArray? {
        if (memorySegment.isReadOnly || memorySegment.address() != 0L) return null
        val arr = memorySegment.heapBase().orElse(null) as? ByteArray ?: return null
        return if (memorySegment.byteSize() == arr.size.toLong()) arr else null
    }

    @JvmSynthetic
    internal fun rawMemorySegment(): MemorySegment = memorySegment

    @JvmSynthetic
    internal fun asSlice(): MemorySegment {
        val rem = remaining()
        return if (position == 0L && rem == memorySegment.byteSize()) memorySegment else memorySegment.asSlice(position, rem)
    }

    @JvmSynthetic
    internal fun normalizedSliceOrSelf(): LongByteBuffer {
        val rem = remaining()
        if (position == 0L && rem == memorySegment.byteSize()) return this
        return if (position >= 0L && rem >= 0L && position <= memorySegment.byteSize() - rem) {
            memorySegment.asSlice(position, rem).asLongByteBuffer()
        } else {
            this
        }
    }

    public fun toByteArray(): ByteArray {
        require(remaining() <= Int.MAX_VALUE) { "The buffer is too large" }
        return asSlice().toArray(ValueLayout.JAVA_BYTE)
    }

    @JvmSynthetic
    internal fun contentSlice(): MemorySegment =
        if (limit == memorySegment.byteSize()) memorySegment else memorySegment.asSlice(0, limit)

    @JvmSynthetic
    internal fun internalSegment(): MemorySegment = memorySegment

    @JvmSynthetic
    internal fun contentEquals(other: LongByteBuffer): Boolean =
        limit == other.limit && MemorySegment.mismatch(memorySegment, 0, limit, other.memorySegment, 0, other.limit) < 0

    @JvmSynthetic
    internal fun contentHashCode(seed: Int): Int {
        var result = seed
        var offset = 0L
        while (offset < limit) result = 31 * result + memorySegment.get(ValueLayout.JAVA_BYTE, offset++).toInt()
        return result
    }

    @JvmOverloads
    @Throws(CborException::class)
    public fun asString(throwOnInvalidSequence: Boolean = true): String {
        val rem = remaining()
        require(rem <= Int.MAX_VALUE) { "The buffer is too large" }
        if (rem == 0L) return ""
        val bytes = asSlice().toArray(ValueLayout.JAVA_BYTE)
        if (!throwOnInvalidSequence) {
            return String(bytes, Charsets.UTF_8)
        }
        val decoder =
            Charsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (e: CharacterCodingException) {
            validateUtf8Slice(memorySegment, position, limit) { reason, localOffset, offendingByte ->
                throw CborException(
                    message = "$reason in LongByteBuffer at offset $localOffset (${formatHexByte(offendingByte)})",
                    cause = e,
                    offset = localOffset,
                    offendingByte = offendingByte,
                )
            }
            throw CborException("Invalid UTF-8 in LongByteBuffer", cause = e, offset = position)
        }
    }

    override fun toString(): String {
        val sb = StringBuilder()
        val maxPreviewBytes = 16L
        val end = minOf(limit, position + maxPreviewBytes)
        for (i in position until end) {
            sb.append(memorySegment.get(ValueLayout.JAVA_BYTE, i).toHexString())
        }
        if (limit - position > maxPreviewBytes) {
            sb.append("...")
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
            result = 31 * result + memorySegment.get(ValueLayout.JAVA_BYTE, i).toInt()
            i++
        }
        return result
    }

    public companion object {
        private val SHORT_BE_UNALIGNED: ValueLayout.OfShort =
            ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN)
        private val INT_BE_UNALIGNED: ValueLayout.OfInt =
            ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN)
        private val LONG_BE_UNALIGNED: ValueLayout.OfLong =
            ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN)

        @JvmSynthetic
        internal operator fun invoke(
            mark: Long = -1,
            position: Long = 0,
            limit: Long = 0,
            capacity: Long = 0,
            memorySegment: MemorySegment,
        ): LongByteBuffer = LongByteBuffer(mark, position, limit, capacity, memorySegment)

        @JvmStatic
        public fun allocate(capacity: Long): LongByteBuffer {
            require(capacity in 0..Int.MAX_VALUE.toLong()) { "Capacity must fit a JVM byte array" }
            val memorySegment = MemorySegment.ofArray(ByteArray(capacity.toInt()))
            // Arena.ofAuto().allocate(capacity)
            return LongByteBuffer(-1, 0, capacity, capacity, memorySegment)
        }

        @JvmStatic
        public fun wrap(array: ByteArray): LongByteBuffer {
            val memorySegment = MemorySegment.ofArray(array)
            return LongByteBuffer(-1, 0, array.size.toLong(), array.size.toLong(), memorySegment)
        }

        @JvmStatic
        @Throws(IOException::class)
        public fun mapReadOnly(path: Path): MappedLongByteBuffer {
            val arena = Arena.ofShared()
            try {
                FileChannel.open(path, StandardOpenOption.READ).use { file ->
                    val size = file.size()
                    val segment = file.map(FileChannel.MapMode.READ_ONLY, 0, size, arena)
                    return MappedLongByteBuffer.create(segment.asLongByteBuffer(), arena)
                }
            } catch (t: Throwable) {
                try {
                    arena.close()
                } catch (closeErr: Throwable) {
                    t.addSuppressed(closeErr)
                }
                throw t
            }
        }

        @JvmSynthetic
        internal fun MemorySegment.asLongByteBuffer(): LongByteBuffer {
            return LongByteBuffer(-1, 0, this.byteSize(), this.byteSize(), this)
        }
    }
}
