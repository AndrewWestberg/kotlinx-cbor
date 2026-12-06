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
 * An [AutoCloseable] read-only memory-mapped [LongByteBuffer] backed by a file channel mapping.
 *
 * Supports payloads larger than 2 GiB without exposing `java.lang.foreign` types.
 *
 * @property buffer Read-only [LongByteBuffer] view over the mapped file contents.
 */
public class MappedLongByteBuffer private constructor(
    public val buffer: LongByteBuffer,
    rawArena: Any,
) : AutoCloseable {
    private val arena: Arena = rawArena as Arena

    /**
     * Releases the underlying memory-mapped file arena.
     *
     * After closing, accessing [buffer] or any zero-copy slices derived from it is invalid.
     */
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

/**
 * A 64-bit indexed byte buffer supporting both heap arrays and off-heap memory mappings larger than 2 GiB.
 *
 * Exposes `ByteBuffer`-style cursor fields ([mark], [position], [limit], [capacity]) with big-endian multi-byte
 * reads and writes while encapsulating the underlying Foreign Function & Memory storage.
 *
 * @property mark Saved buffer cursor position set by [mark], or `-1L` when unset.
 * @property position Current read or write byte offset within the buffer.
 * @property limit Exclusive upper bound of readable or writable bytes within the buffer.
 * @property capacity Total byte capacity of the underlying buffer segment.
 */
public class LongByteBuffer private constructor(
    public var mark: Long,
    public var position: Long,
    public var limit: Long,
    public var capacity: Long,
    rawSegment: Any,
) {
    private val memorySegment: MemorySegment = rawSegment as MemorySegment

    @JvmSynthetic
    internal fun effectiveCapacity(): Long {
        val segSize = memorySegment.byteSize()
        val cap = capacity
        if (cap < 0L || cap > segSize) {
            throw CborException(
                "Invalid LongByteBuffer capacity: capacity=$cap (segmentSize=$segSize)",
            )
        }
        return cap
    }

    /**
     * Validates that `0 <= position <= limit <= capacity <= segmentSize`.
     *
     * @throws CborException If [capacity] is negative or exceeds the backing segment size,
     *   [position] is negative, [limit] is less than [position], or [limit] exceeds [capacity].
     */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun validateCursorBounds() {
        val cap = effectiveCapacity()
        val pos = position
        val lim = limit
        if (pos < 0L || lim < pos || lim > cap) {
            throw CborException(
                "Invalid LongByteBuffer cursor bounds: position=$pos, limit=$lim, capacity=$cap (segmentSize=${memorySegment.byteSize()})",
            )
        }
    }

    /**
     * Whether the underlying memory segment is read-only.
     *
     * Calling mutating methods such as [put], [putShort], [putInt], or [putLong] on a read-only
     * buffer throws [UnsupportedOperationException].
     */
    public val isReadOnly: Boolean
        get() = memorySegment.isReadOnly

    /**
     * Returns a read-only [LongByteBuffer] view sharing the same backing memory and cursor state
     * (`mark`, `position`, `limit`, `capacity`).
     *
     * Mutating the returned buffer throws [UnsupportedOperationException].
     *
     * @return a read-only view backed by the same bytes
     */
    public fun asReadOnly(): LongByteBuffer =
        LongByteBuffer(
            mark = mark,
            position = position,
            limit = limit,
            capacity = capacity,
            rawSegment = if (memorySegment.isReadOnly) memorySegment else memorySegment.asReadOnly(),
        )

    /**
     * Flips this buffer from writing to reading by setting [limit] to [position], resetting [position] to `0L`, and clearing [mark].
     *
     * @return This buffer instance.
     */
    public fun flip(): LongByteBuffer {
        limit = position
        position = 0
        mark = -1
        return this
    }

    /**
     * Rewinds this buffer by resetting [position] to `0L` and clearing [mark] without changing [limit].
     *
     * @return This buffer instance.
     */
    public fun rewind(): LongByteBuffer {
        position = 0
        mark = -1
        return this
    }

    /**
     * Clears this buffer by setting [position] to `0L`, [limit] to [capacity], and [mark] to `-1L`.
     *
     * @return This buffer instance.
     */
    public fun clear(): LongByteBuffer {
        position = 0
        limit = capacity
        mark = -1
        return this
    }

    /**
     * Returns the number of bytes between [position] and [limit].
     *
     * @return Remaining byte count (`limit - position`).
     */
    public fun remaining(): Long = limit - position

    /**
     * Returns whether at least one byte remains between [position] and [limit].
     *
     * @return `true` if `position < limit`.
     */
    public fun hasRemaining(): Boolean = position < limit

    /**
     * Sets [position] to [newPosition] and returns the previous [position] value.
     *
     * @param newPosition New byte offset for [position].
     * @return The previous [position] value before this update.
     */
    public fun position(newPosition: Long): Long {
        val oldPosition = position
        position = newPosition
        return oldPosition
    }

    /**
     * Sets [limit] to [newLimit] and returns the previous [limit] value.
     *
     * @param newLimit New exclusive upper bound for [limit].
     * @return The previous [limit] value before this update.
     */
    public fun limit(newLimit: Long): Long {
        val oldLimit = limit
        limit = newLimit
        return oldLimit
    }

    /**
     * Returns the current [position] cursor.
     *
     * @return Current byte offset.
     */
    public fun position(): Long = position

    /**
     * Returns the current [limit] cursor.
     *
     * @return Current exclusive upper bound.
     */
    public fun limit(): Long = limit

    /**
     * Returns the total byte [capacity] of this buffer.
     *
     * @return Total capacity in bytes.
     */
    public fun capacity(): Long = capacity

    /**
     * Records the current [position] in [mark] and returns the saved mark offset.
     *
     * @return The saved [mark] value (equal to [position]).
     */
    public fun mark(): Long {
        mark = position
        return mark
    }

    /**
     * Writes a single byte [b] at [position] and advances [position] by `1`.
     *
     * @param b Byte value to write.
     * @return This buffer instance.
     * @throws UnsupportedOperationException If [isReadOnly] is `true`.
     * @throws IndexOutOfBoundsException If [position] is outside the backing segment bounds.
     */
    public fun put(b: Byte): LongByteBuffer {
        memorySegment.set(ValueLayout.JAVA_BYTE, position, b)
        position++
        return this
    }

    /**
     * Writes a 16-bit big-endian [Short] at [position] and advances [position] by `2`.
     *
     * @param s Short value to write in big-endian byte order.
     * @return This buffer instance.
     * @throws UnsupportedOperationException If [isReadOnly] is `true`.
     * @throws IndexOutOfBoundsException If `[position, position + 2)` exceeds the backing segment bounds.
     */
    public fun putShort(s: Short): LongByteBuffer {
        memorySegment.set(SHORT_BE_UNALIGNED, position, s)
        position += 2
        return this
    }

    /**
     * Writes a 32-bit big-endian [Int] at [position] and advances [position] by `4`.
     *
     * @param i Int value to write in big-endian byte order.
     * @return This buffer instance.
     * @throws UnsupportedOperationException If [isReadOnly] is `true`.
     * @throws IndexOutOfBoundsException If `[position, position + 4)` exceeds the backing segment bounds.
     */
    public fun putInt(i: Int): LongByteBuffer {
        memorySegment.set(INT_BE_UNALIGNED, position, i)
        position += 4
        return this
    }

    /**
     * Writes a 64-bit big-endian [Long] at [position] and advances [position] by `8`.
     *
     * @param l Long value to write in big-endian byte order.
     * @return This buffer instance.
     * @throws UnsupportedOperationException If [isReadOnly] is `true`.
     * @throws IndexOutOfBoundsException If `[position, position + 8)` exceeds the backing segment bounds.
     */
    public fun putLong(l: Long): LongByteBuffer {
        memorySegment.set(LONG_BE_UNALIGNED, position, l)
        position += 8
        return this
    }

    /**
     * Copies all remaining bytes from [src] into this buffer starting at [position].
     *
     * Advances this buffer's [position] by `src.remaining()` and advances `src.position` to `src.limit`.
     *
     * @param src Source buffer whose remaining bytes are copied.
     * @return This buffer instance.
     * @throws UnsupportedOperationException If [isReadOnly] is `true`.
     * @throws CborException If this buffer or [src] has invalid cursor bounds, or if [remaining] is less than `src.remaining()`.
     */
    @Throws(CborException::class)
    public fun put(src: LongByteBuffer): LongByteBuffer {
        if (memorySegment.isReadOnly) {
            throw UnsupportedOperationException("LongByteBuffer is read-only")
        }
        validateCursorBounds()
        src.validateCursorBounds()
        val srcPos = src.position
        val srcLim = src.limit
        val srcRem = srcLim - srcPos
        val dstPos = position
        val dstRem = remaining()
        if (dstRem < srcRem) {
            throw CborException(
                "LongByteBuffer overflow: attempted to write $srcRem byte(s) with $dstRem byte(s) remaining (position=$dstPos, limit=$limit)",
            )
        }
        if (srcRem == 0L) return this
        MemorySegment.copy(src.memorySegment, srcPos, memorySegment, dstPos, srcRem)
        position = dstPos + srcRem
        src.position = srcLim
        return this
    }

    /**
     * Copies [length] bytes from [src] starting at [offset] into this buffer starting at [position],
     * advancing [position] by [length].
     *
     * @param src Source byte array.
     * @param offset Starting index in [src] (defaults to `0`).
     * @param length Number of bytes to copy from [src] (defaults to `src.size - offset`).
     * @return This buffer instance.
     * @throws IllegalArgumentException If `[offset, offset + length)` is out of bounds for [src].
     * @throws UnsupportedOperationException If [isReadOnly] is `true`.
     * @throws CborException If this buffer has invalid cursor bounds or [remaining] is less than [length].
     */
    @JvmOverloads
    @Throws(CborException::class)
    public fun put(
        src: ByteArray,
        offset: Int = 0,
        length: Int = src.size - offset,
    ): LongByteBuffer {
        if (memorySegment.isReadOnly) {
            throw UnsupportedOperationException("LongByteBuffer is read-only")
        }
        require(offset >= 0 && length >= 0 && offset <= src.size - length) {
            "Slice (offset=$offset, length=$length) out of bounds for array of size ${src.size}"
        }
        validateCursorBounds()
        val pos = position
        val rem = remaining()
        if (rem < length.toLong()) {
            throw CborException(
                "LongByteBuffer overflow: attempted to write $length byte(s) with $rem byte(s) remaining (position=$pos, limit=$limit)",
            )
        }
        if (length == 0) return this
        MemorySegment.copy(src, offset, memorySegment, ValueLayout.JAVA_BYTE, pos, length)
        position = pos + length
        return this
    }

    /**
     * Reads the single byte at [position] and advances [position] by `1`.
     *
     * @return The byte read at the previous [position].
     * @throws IndexOutOfBoundsException If [position] is outside the backing segment bounds.
     */
    public fun get(): Byte {
        val b = memorySegment.get(ValueLayout.JAVA_BYTE, position)
        position++
        return b
    }

    /**
     * Reads the byte at absolute [index] without modifying [position], [limit], or [mark].
     *
     * Requires `0 <= index < limit`.
     *
     * @param index Zero-based absolute byte offset to read.
     * @return The byte stored at [index].
     * @throws IndexOutOfBoundsException If [index] is negative or greater than or equal to [limit].
     */
    public fun get(index: Long): Byte {
        if (index < 0L || index >= limit) {
            throw IndexOutOfBoundsException("Index $index out of bounds for limit $limit")
        }
        return memorySegment.get(ValueLayout.JAVA_BYTE, index)
    }

    /**
     * Copies [length] bytes starting at absolute [offset] into a newly allocated [ByteArray] without modifying cursors.
     *
     * Requires `0 <= offset <= limit - length` and leaves [position], [limit], and [mark] unchanged.
     *
     * @param offset Zero-based inclusive starting byte offset.
     * @param length Number of bytes to copy.
     * @return A newly allocated [ByteArray] containing the copied bytes.
     * @throws IndexOutOfBoundsException If [offset] or [length] is negative or exceeds [limit].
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

    /**
     * Reads a 16-bit big-endian [Short] at [position] and advances [position] by `2`.
     *
     * @return The big-endian [Short] value read.
     * @throws IndexOutOfBoundsException If `[position, position + 2)` exceeds the backing segment bounds.
     */
    public fun getShort(): Short {
        val s = memorySegment.get(SHORT_BE_UNALIGNED, position)
        position += 2
        return s
    }

    /**
     * Reads a 32-bit big-endian [Int] at [position] and advances [position] by `4`.
     *
     * @return The big-endian [Int] value read.
     * @throws IndexOutOfBoundsException If `[position, position + 4)` exceeds the backing segment bounds.
     */
    public fun getInt(): Int {
        val i = memorySegment.get(INT_BE_UNALIGNED, position)
        position += 4
        return i
    }

    /**
     * Reads a 64-bit big-endian [Long] at [position] and advances [position] by `8`.
     *
     * @return The big-endian [Long] value read.
     * @throws IndexOutOfBoundsException If `[position, position + 8)` exceeds the backing segment bounds.
     */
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
    internal fun checkedSlice(): MemorySegment {
        validateCursorBounds()
        return asSlice()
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

    /**
     * Copies the remaining bytes (`position` to `limit`) into a newly allocated [ByteArray] without advancing [position].
     *
     * @return A newly allocated [ByteArray] containing the remaining bytes.
     * @throws IllegalArgumentException If [remaining] exceeds [Int.MAX_VALUE].
     */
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
    internal fun contentHashCode(seed: Int): Int = hashSegmentPolynomial(memorySegment, 0L, limit, seed)

    /**
     * Decodes the remaining bytes (`position` to `limit`) as UTF-8 into a [String] without advancing [position].
     *
     * When [throwOnInvalidSequence] is `true` (the default), strictly validates UTF-8 and throws [CborException]
     * with offset and offending-byte diagnostics on malformed or unmappable sequences. When `false`, invalid sequences
     * are replaced with U+FFFD using standard UTF-8 replacement decoding.
     *
     * @param throwOnInvalidSequence Whether malformed UTF-8 sequences throw [CborException] instead of substituting replacement characters.
     * @return The decoded UTF-8 string.
     * @throws IllegalArgumentException If [remaining] exceeds [Int.MAX_VALUE].
     * @throws CborException If [throwOnInvalidSequence] is `true` and the remaining bytes contain invalid UTF-8.
     */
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

    /**
     * Returns a diagnostic string showing [position], [limit], [capacity], and a hexadecimal preview of up to 16 remaining bytes.
     *
     * @return Diagnostic summary of this buffer.
     */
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

    /**
     * Compares this buffer to [other] for equality across cursor state and the full backing segment contents.
     *
     * Two [LongByteBuffer] instances are equal if and only if their [mark], [position], [limit], [capacity],
     * backing segment byte sizes, and every byte of their full backing segments match.
     *
     * @param other Object to compare against.
     * @return `true` if [other] is a [LongByteBuffer] with identical cursors and full backing segment bytes.
     */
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

    /**
     * Computes a hash code from [mark], [position], [limit], [capacity], and every byte of the full backing segment.
     *
     * Consistent with [equals].
     *
     * @return Hash code for this buffer.
     */
    override fun hashCode(): Int {
        var result = mark.hashCode()
        result = 31 * result + position.hashCode()
        result = 31 * result + limit.hashCode()
        result = 31 * result + capacity.hashCode()
        return hashSegmentPolynomial(memorySegment, 0L, memorySegment.byteSize(), result)
    }

    /** Factory methods for allocating, wrapping, and memory-mapping [LongByteBuffer] instances. */
    public companion object {
        private val SHORT_BE_UNALIGNED: ValueLayout.OfShort =
            ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN)
        private val INT_BE_UNALIGNED: ValueLayout.OfInt =
            ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN)
        private val LONG_BE_UNALIGNED: ValueLayout.OfLong =
            ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN)

        @JvmSynthetic
        internal fun hashSegmentPolynomial(
            segment: MemorySegment,
            startOffset: Long,
            endOffset: Long,
            seed: Int,
        ): Int {
            var result = seed
            var pos = startOffset
            val fastLimit = endOffset - 8L
            while (pos <= fastLimit) {
                val word = segment.get(LONG_BE_UNALIGNED, pos)
                result =
                    -1_807_454_463 * result +
                    1_742_810_335 * (word shr 56).toInt() +
                    887_503_681 * word.shr(48).toByte().toInt() +
                    28_629_151 * word.shr(40).toByte().toInt() +
                    923_521 * word.shr(32).toByte().toInt() +
                    29_791 * word.shr(24).toByte().toInt() +
                    961 * word.shr(16).toByte().toInt() +
                    31 * word.shr(8).toByte().toInt() +
                    word.toByte().toInt()
                pos += 8L
            }
            while (pos < endOffset) {
                result = 31 * result + segment.get(ValueLayout.JAVA_BYTE, pos).toInt()
                pos++
            }
            return result
        }

        @JvmSynthetic
        internal operator fun invoke(
            mark: Long = -1,
            position: Long = 0,
            limit: Long = 0,
            capacity: Long = 0,
            memorySegment: MemorySegment,
        ): LongByteBuffer = LongByteBuffer(mark, position, limit, capacity, memorySegment)

        /**
         * Allocates a zero-initialized, heap-backed writable [LongByteBuffer] of the requested [capacity].
         *
         * Because storage is backed by a JVM [ByteArray], [capacity] must be between `0` and [Int.MAX_VALUE] inclusive;
         * use [mapReadOnly] for file-backed buffers larger than 2 GiB.
         *
         * @param capacity Requested buffer size in bytes (`0` to [Int.MAX_VALUE]).
         * @return A newly allocated writable [LongByteBuffer] with `position == 0` and `limit == capacity`.
         * @throws IllegalArgumentException If [capacity] is negative or exceeds [Int.MAX_VALUE].
         */
        @JvmStatic
        public fun allocate(capacity: Long): LongByteBuffer {
            require(capacity in 0..Int.MAX_VALUE.toLong()) { "Capacity must fit a JVM byte array" }
            val memorySegment = MemorySegment.ofArray(ByteArray(capacity.toInt()))
            // Arena.ofAuto().allocate(capacity)
            return LongByteBuffer(-1, 0, capacity, capacity, memorySegment)
        }

        /**
         * Wraps [array] directly into a writable [LongByteBuffer] without copying.
         *
         * Mutations to [array] or the returned buffer are mutually visible.
         *
         * @param array Backing byte array to wrap.
         * @return A writable [LongByteBuffer] with `position == 0` and `limit == capacity == array.size`.
         */
        @JvmStatic
        public fun wrap(array: ByteArray): LongByteBuffer {
            val memorySegment = MemorySegment.ofArray(array)
            return LongByteBuffer(-1, 0, array.size.toLong(), array.size.toLong(), memorySegment)
        }

        /**
         * Memory-maps the file at [path] in read-only mode into an [AutoCloseable] [MappedLongByteBuffer].
         *
         * Supports files larger than 2 GiB. Callers must close the returned [MappedLongByteBuffer] when finished.
         *
         * @param path Filesystem path of the file to map read-only.
         * @return A [MappedLongByteBuffer] owning the shared mapping arena and exposing its read-only [LongByteBuffer].
         * @throws IOException If opening or memory-mapping [path] fails.
         */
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
