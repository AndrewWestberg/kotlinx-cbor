package technology.westberg.kotlinx.cbor.dsl

import technology.westberg.kotlinx.cbor.CborEncoderConfig
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.CborGenerator
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.model.CborDataItem
import java.math.BigInteger

private const val OP_START_ARRAY: Byte = 1
private const val OP_START_INDEFINITE_ARRAY: Byte = 2
private const val OP_END_ARRAY: Byte = 3
private const val OP_START_MAP: Byte = 4
private const val OP_START_INDEFINITE_MAP: Byte = 5
private const val OP_END_MAP: Byte = 6
private const val OP_TAG: Byte = 7
private const val OP_INT: Byte = 8
private const val OP_LONG: Byte = 9
private const val OP_UNSIGNED_LONG: Byte = 10
private const val OP_BIG_INTEGER: Byte = 11
private const val OP_TEXT: Byte = 12
private const val OP_BYTES: Byte = 13
private const val OP_TRUE: Byte = 14
private const val OP_FALSE: Byte = 15
private const val OP_NULL: Byte = 16
private const val OP_UNDEFINED: Byte = 17
private const val OP_FLOAT: Byte = 18
private const val OP_FLOAT16: Byte = 19
private const val OP_FLOAT32: Byte = 20
private const val OP_FLOAT64: Byte = 21
private const val OP_ITEM: Byte = 22

private val EMPTY_STAGED_BYTES: ByteArray = ByteArray(0)

internal class CborStagingTape {
    var opLen: Int = 0
        private set
    var longLen: Int = 0
        private set
    var refLen: Int = 0
        private set

    private var ops: ByteArray = ByteArray(32)
    private var longs: LongArray = LongArray(16)
    private var refs: Array<Any?> = arrayOfNulls(8)

    fun recordOp(op: Byte) {
        val idx = opLen
        if (idx == ops.size) {
            ops = ops.copyOf(ops.size shl 1)
        }
        ops[idx] = op
        opLen = idx + 1
    }

    fun recordLong(
        op: Byte,
        value: Long,
    ): Int {
        recordOp(op)
        val slot = longLen
        if (slot == longs.size) {
            longs = longs.copyOf(longs.size shl 1)
        }
        longs[slot] = value
        longLen = slot + 1
        return slot
    }

    fun patchLong(
        slot: Int,
        value: Long,
    ) {
        longs[slot] = value
    }

    fun recordRef(
        op: Byte,
        value: Any,
    ) {
        recordOp(op)
        val slot = refLen
        if (slot == refs.size) {
            refs = refs.copyOf(refs.size shl 1)
        }
        refs[slot] = value
        refLen = slot + 1
    }

    fun recordBytes(
        value: ByteArray,
        offset: Int,
        length: Int,
    ) {
        require(offset >= 0 && length >= 0 && offset <= value.size - length) {
            "Slice (offset=$offset, length=$length) out of bounds for array of size ${value.size}"
        }
        val copied = if (length == 0) EMPTY_STAGED_BYTES else value.copyOfRange(offset, offset + length)
        recordRef(OP_BYTES, copied)
    }

    fun rollback(
        savedOpLen: Int,
        savedLongLen: Int,
        savedRefLen: Int,
    ) {
        if (savedRefLen < refLen) {
            refs.fill(null, savedRefLen, refLen)
        }
        opLen = savedOpLen
        longLen = savedLongLen
        refLen = savedRefLen
    }

    fun replay(generator: CborGenerator) {
        val opBuf = ops
        val longBuf = longs
        val refBuf = refs
        val totalOps = opLen
        var lIdx = 0
        var rIdx = 0
        for (i in 0 until totalOps) {
            when (opBuf[i]) {
                OP_START_ARRAY -> generator.writeStartArrayBlocking(longBuf[lIdx++])
                OP_START_INDEFINITE_ARRAY -> generator.writeStartIndefiniteArrayBlocking()
                OP_END_ARRAY -> generator.writeEndArrayBlocking()
                OP_START_MAP -> generator.writeStartMapBlocking(longBuf[lIdx++])
                OP_START_INDEFINITE_MAP -> generator.writeStartIndefiniteMapBlocking()
                OP_END_MAP -> generator.writeEndMapBlocking()
                OP_TAG -> generator.writeTagBlocking(longBuf[lIdx++])
                OP_INT -> generator.writeIntBlocking(longBuf[lIdx++].toInt())
                OP_LONG -> generator.writeLongBlocking(longBuf[lIdx++])
                OP_UNSIGNED_LONG -> generator.writeUnsignedLongBlocking(longBuf[lIdx++])
                OP_BIG_INTEGER -> generator.writeBigIntegerBlocking(refBuf[rIdx++] as BigInteger)
                OP_TEXT -> generator.writeTextStringBlocking(refBuf[rIdx++] as String)
                OP_BYTES -> generator.writeByteStringBlocking(refBuf[rIdx++] as ByteArray)
                OP_TRUE -> generator.writeBooleanBlocking(true)
                OP_FALSE -> generator.writeBooleanBlocking(false)
                OP_NULL -> generator.writeNullBlocking()
                OP_UNDEFINED -> generator.writeUndefinedBlocking()
                OP_FLOAT -> generator.writeFloatBlocking(Double.fromBits(longBuf[lIdx++]))
                OP_FLOAT16 -> generator.writeFloat16Blocking(Double.fromBits(longBuf[lIdx++]))
                OP_FLOAT32 -> generator.writeFloat32Blocking(Float.fromBits(longBuf[lIdx++].toInt()))
                OP_FLOAT64 -> generator.writeFloat64Blocking(Double.fromBits(longBuf[lIdx++]))
                OP_ITEM -> generator.writeDataItemBlocking(refBuf[rIdx++] as CborDataItem)
                else -> throw CborException("Unknown staged CBOR opcode: ${opBuf[i]}")
            }
        }
    }
}

/**
 * Streams CBOR events directly into a newly allocated [ByteArray] via [CborGenerator] without materializing a [CborDataItem] AST.
 *
 * @param config Encoder configuration governing canonicalization, float narrowing, and duplicate map keys.
 * @param block Streaming DSL lambda writing CBOR items onto a [CborStreamWriter].
 * @return Newly allocated [ByteArray] containing the encoded CBOR bytes.
 * @throws CborException If encoding fails or an open container/tag remains unfinished.
 */
@JvmOverloads
@Throws(CborException::class)
public fun cborBytes(
    config: CborEncoderConfig = CborEncoderConfig.DEFAULT,
    block: CborStreamWriter.() -> Unit,
): ByteArray =
    CborGenerator.toByteArray(config = config) {
        CborStreamWriter(this).block()
    }

/**
 * Streams CBOR events directly into this writable [LongByteBuffer] starting at `position` up to `limit` via [CborGenerator] without materializing a [CborDataItem] AST, and invokes [LongByteBuffer.flip] before returning.
 *
 * On failure or overflow, `position` and `mark` are restored to their initial values.
 *
 * @param config Encoder configuration governing canonicalization, float narrowing, and duplicate map keys.
 * @param block Streaming DSL lambda writing CBOR items onto a [CborStreamWriter].
 * @return This [LongByteBuffer] flipped for reading (`position == 0`, `limit` at the end of the written CBOR bytes).
 * @throws CborException If encoding fails or this buffer overflows.
 */
@JvmOverloads
@Throws(CborException::class)
public fun LongByteBuffer.writeCbor(
    config: CborEncoderConfig = CborEncoderConfig.DEFAULT,
    block: CborStreamWriter.() -> Unit,
): LongByteBuffer {
    if (isReadOnly) {
        throw UnsupportedOperationException("LongByteBuffer is read-only")
    }
    validateCursorBounds()
    val startPosition = position
    val startMark = mark
    try {
        CborGenerator.toBuffer(buffer = this, config = config).use { gen ->
            CborStreamWriter(gen).block()
        }
        return flip()
    } catch (t: Throwable) {
        position = startPosition
        mark = startMark
        throw t
    }
}

/**
 * Deferred nested container token returned by [CborStreamMapWriter.array] and [CborStreamMapWriter.map]
 * so `key to array { ... }` and `key to map { ... }` emit the map key before streaming the nested container.
 */
public class CborStreamNestedValue internal constructor(
    internal val emit: (CborStreamWriter) -> Unit,
)

/**
 * `@CborDsl`-scoped streaming CBOR writer backed by a synchronous [CborGenerator].
 *
 * Supports definite-length and indefinite-length (`chunked = true`) arrays and maps, semantic tags,
 * scalar primitives, strings, byte slices, and pre-built [CborDataItem] values.
 */
@CborDsl
public class CborStreamWriter internal constructor(
    internal val generator: CborGenerator,
    private val tape: CborStagingTape? = null,
    private val onValueWritten: (() -> Unit)? = null,
) {
    /**
     * Streams a CBOR array (definite-length when [chunked] is `false`, or indefinite-length `0x9f ... 0xff` when `true`).
     *
     * When [chunked] is `false`, child events are staged in memory to count top-level elements
     * before replaying onto the target [CborGenerator]; for zero-staging definite-length streaming when the element
     * count is known up front, use the `array(size) { ... }` overload.
     *
     * @param chunked Whether to emit an indefinite-length CBOR array (`0x9f ... 0xff`).
     * @param block Streaming DSL lambda emitting array elements.
     * @throws CborException If encoding fails or [chunked] is forbidden by [CborGenerator.config].
     */
    @JvmOverloads
    @Throws(CborException::class)
    public fun array(
        chunked: Boolean = false,
        block: CborStreamWriter.() -> Unit,
    ) {
        val currentTape = tape
        if (chunked) {
            if (currentTape == null) {
                generator.writeStartIndefiniteArrayBlocking()
                CborStreamWriter(generator = generator, tape = null, onValueWritten = null).block()
                generator.writeEndArrayBlocking()
            } else {
                if (generator.config.definiteLengthsOnly) {
                    throw CborException(
                        "Indefinite-length encoding is disabled for array by CborEncoderConfig.definiteLengthsOnly",
                    )
                }
                val opMark = currentTape.opLen
                val longMark = currentTape.longLen
                val refMark = currentTape.refLen
                try {
                    currentTape.recordOp(OP_START_INDEFINITE_ARRAY)
                    CborStreamWriter(generator = generator, tape = currentTape, onValueWritten = null).block()
                    currentTape.recordOp(OP_END_ARRAY)
                } catch (t: Throwable) {
                    currentTape.rollback(opMark, longMark, refMark)
                    throw t
                }
            }
            onValueWritten?.invoke()
            return
        }
        if (currentTape == null) {
            val stagingTape = CborStagingTape()
            val countSlot = stagingTape.recordLong(OP_START_ARRAY, 0L)
            var elementCount = 0L
            CborStreamWriter(generator = generator, tape = stagingTape) { elementCount++ }.block()
            stagingTape.patchLong(countSlot, elementCount)
            stagingTape.recordOp(OP_END_ARRAY)
            stagingTape.replay(generator)
        } else {
            val opMark = currentTape.opLen
            val longMark = currentTape.longLen
            val refMark = currentTape.refLen
            try {
                val countSlot = currentTape.recordLong(OP_START_ARRAY, 0L)
                var elementCount = 0L
                CborStreamWriter(generator = generator, tape = currentTape) { elementCount++ }.block()
                currentTape.patchLong(countSlot, elementCount)
                currentTape.recordOp(OP_END_ARRAY)
            } catch (t: Throwable) {
                currentTape.rollback(opMark, longMark, refMark)
                throw t
            }
        }
        onValueWritten?.invoke()
    }

    /**
     * Streams a definite-length CBOR array of exact [size] directly onto the underlying [CborGenerator] without intermediate staging.
     *
     * @param size Exact number of elements that [block] will emit (`>= 0`).
     * @param block Streaming DSL lambda emitting [size] elements.
     * @throws CborException If [size] is negative or [block] emits fewer or more than [size] elements.
     */
    @Throws(CborException::class)
    public fun array(
        size: Long,
        block: CborStreamWriter.() -> Unit,
    ) {
        val currentTape = tape
        if (currentTape == null) {
            generator.writeStartArrayBlocking(size)
            CborStreamWriter(generator = generator, tape = null, onValueWritten = null).block()
            generator.writeEndArrayBlocking()
        } else {
            require(size >= 0L) { "Array size must be non-negative, got $size" }
            val opMark = currentTape.opLen
            val longMark = currentTape.longLen
            val refMark = currentTape.refLen
            try {
                currentTape.recordLong(OP_START_ARRAY, size)
                var count = 0L
                CborStreamWriter(generator = generator, tape = currentTape) { count++ }.block()
                if (count != size) {
                    throw CborException("CBOR array(size=$size) block emitted $count element(s)")
                }
                currentTape.recordOp(OP_END_ARRAY)
            } catch (t: Throwable) {
                currentTape.rollback(opMark, longMark, refMark)
                throw t
            }
        }
        onValueWritten?.invoke()
    }

    /**
     * Streams a definite-length CBOR array of exact [size] directly onto the underlying [CborGenerator] without intermediate staging.
     *
     * @param size Exact number of elements that [block] will emit (`>= 0`).
     * @param block Streaming DSL lambda emitting [size] elements.
     * @throws CborException If [size] is negative or [block] emits fewer or more than [size] elements.
     */
    @Throws(CborException::class)
    public fun array(
        size: Int,
        block: CborStreamWriter.() -> Unit,
    ): Unit = array(size.toLong(), block)

    /**
     * Streams a CBOR map (definite-length when [chunked] is `false`, or indefinite-length `0xbf ... 0xff` when `true`).
     *
     * When [chunked] is `false`, map entries are staged to count entry pairs and then replayed through the target
     * [CborGenerator] so canonical sorting and duplicate-key policies in [CborGenerator.config] are honored cleanly.
     * For zero-staging definite-length streaming when the entry count is known up front, use `map(size) { ... }`.
     *
     * @param chunked Whether to emit an indefinite-length CBOR map (`0xbf ... 0xff`).
     * @param block Streaming map DSL lambda emitting key-value entries.
     * @throws CborException If encoding fails, duplicate keys are rejected, or [chunked] is forbidden by [CborGenerator.config].
     */
    @JvmOverloads
    @Throws(CborException::class)
    public fun map(
        chunked: Boolean = false,
        block: CborStreamMapWriter.() -> Unit,
    ) {
        val currentTape = tape
        if (chunked) {
            if (currentTape == null) {
                generator.writeStartIndefiniteMapBlocking()
                CborStreamMapWriter(generator = generator, tape = null, onEntryWritten = null).block()
                generator.writeEndMapBlocking()
            } else {
                if (generator.config.definiteLengthsOnly) {
                    throw CborException(
                        "Indefinite-length encoding is disabled for map by CborEncoderConfig.definiteLengthsOnly",
                    )
                }
                val opMark = currentTape.opLen
                val longMark = currentTape.longLen
                val refMark = currentTape.refLen
                try {
                    currentTape.recordOp(OP_START_INDEFINITE_MAP)
                    CborStreamMapWriter(generator = generator, tape = currentTape, onEntryWritten = null).block()
                    currentTape.recordOp(OP_END_MAP)
                } catch (t: Throwable) {
                    currentTape.rollback(opMark, longMark, refMark)
                    throw t
                }
            }
            onValueWritten?.invoke()
            return
        }
        if (currentTape == null) {
            val stagingTape = CborStagingTape()
            val countSlot = stagingTape.recordLong(OP_START_MAP, 0L)
            var entryCount = 0L
            CborStreamMapWriter(generator = generator, tape = stagingTape) { entryCount++ }.block()
            stagingTape.patchLong(countSlot, entryCount)
            stagingTape.recordOp(OP_END_MAP)
            stagingTape.replay(generator)
        } else {
            val opMark = currentTape.opLen
            val longMark = currentTape.longLen
            val refMark = currentTape.refLen
            try {
                val countSlot = currentTape.recordLong(OP_START_MAP, 0L)
                var entryCount = 0L
                CborStreamMapWriter(generator = generator, tape = currentTape) { entryCount++ }.block()
                currentTape.patchLong(countSlot, entryCount)
                currentTape.recordOp(OP_END_MAP)
            } catch (t: Throwable) {
                currentTape.rollback(opMark, longMark, refMark)
                throw t
            }
        }
        onValueWritten?.invoke()
    }

    /**
     * Streams a definite-length CBOR map of exact [size] entry pairs directly onto the underlying [CborGenerator] without intermediate staging.
     *
     * @param size Exact number of key-value pairs that [block] will emit (`>= 0`).
     * @param block Streaming map DSL lambda emitting [size] key-value pairs.
     * @throws CborException If [size] is negative or [block] emits fewer or more than [size] pairs.
     */
    @Throws(CborException::class)
    public fun map(
        size: Long,
        block: CborStreamMapWriter.() -> Unit,
    ) {
        val currentTape = tape
        if (currentTape == null) {
            generator.writeStartMapBlocking(size)
            CborStreamMapWriter(generator = generator, tape = null, onEntryWritten = null).block()
            generator.writeEndMapBlocking()
        } else {
            require(size >= 0L) { "Map size must be non-negative, got $size" }
            val opMark = currentTape.opLen
            val longMark = currentTape.longLen
            val refMark = currentTape.refLen
            try {
                currentTape.recordLong(OP_START_MAP, size)
                var count = 0L
                CborStreamMapWriter(generator = generator, tape = currentTape) { count++ }.block()
                if (count != size) {
                    throw CborException("CBOR map(size=$size) block emitted $count entry pair(s)")
                }
                currentTape.recordOp(OP_END_MAP)
            } catch (t: Throwable) {
                currentTape.rollback(opMark, longMark, refMark)
                throw t
            }
        }
        onValueWritten?.invoke()
    }

    /**
     * Streams a definite-length CBOR map of exact [size] entry pairs directly onto the underlying [CborGenerator] without intermediate staging.
     *
     * @param size Exact number of key-value pairs that [block] will emit (`>= 0`).
     * @param block Streaming map DSL lambda emitting [size] key-value pairs.
     * @throws CborException If [size] is negative or [block] emits fewer or more than [size] pairs.
     */
    @Throws(CborException::class)
    public fun map(
        size: Int,
        block: CborStreamMapWriter.() -> Unit,
    ): Unit = map(size.toLong(), block)

    /**
     * Emits unsigned 64-bit CBOR semantic [tagNumber] enclosing the single value written by [block].
     *
     * @param tagNumber Unsigned 64-bit CBOR tag number.
     * @param block Streaming DSL lambda that must emit exactly one CBOR value.
     * @throws CborException If [block] emits zero or more than one top-level CBOR value, or if encoding fails.
     */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun tag(
        tagNumber: ULong,
        block: CborStreamWriter.() -> Unit,
    ) {
        val currentTape = tape
        if (currentTape == null) {
            generator.writeTagBlocking(tagNumber.toLong())
            var count = 0
            CborStreamWriter(generator = generator, tape = null) { count++ }.block()
            if (count != 1) {
                throw CborException("CBOR tag($tagNumber) block must emit exactly 1 enclosed value, but emitted $count")
            }
        } else {
            val opMark = currentTape.opLen
            val longMark = currentTape.longLen
            val refMark = currentTape.refLen
            try {
                currentTape.recordLong(OP_TAG, tagNumber.toLong())
                var count = 0
                CborStreamWriter(generator = generator, tape = currentTape) { count++ }.block()
                if (count != 1) {
                    throw CborException(
                        "CBOR tag($tagNumber) block must emit exactly 1 enclosed value, but emitted $count",
                    )
                }
            } catch (t: Throwable) {
                currentTape.rollback(opMark, longMark, refMark)
                throw t
            }
        }
        onValueWritten?.invoke()
    }

    /**
     * Emits non-negative 64-bit CBOR semantic [tagNumber] enclosing the single value written by [block].
     *
     * @param tagNumber Non-negative 64-bit CBOR tag number (`0` through `Long.MAX_VALUE`).
     * @param block Streaming DSL lambda that must emit exactly one CBOR value.
     * @throws IllegalArgumentException If [tagNumber] is negative.
     * @throws CborException If [block] emits zero or more than one top-level CBOR value, or if encoding fails.
     */
    @Throws(CborException::class)
    public fun tag(
        tagNumber: Long,
        block: CborStreamWriter.() -> Unit,
    ) {
        require(tagNumber >= 0L) { "CBOR tag number must be non-negative, got $tagNumber" }
        tag(tagNumber.toULong(), block)
    }

    /** Writes signed 8-bit integer [value]. */
    @Throws(CborException::class)
    public fun int(value: Byte) {
        val currentTape = tape
        if (currentTape == null) {
            generator.writeIntBlocking(value.toInt())
        } else {
            currentTape.recordLong(OP_INT, value.toLong())
        }
        onValueWritten?.invoke()
    }

    /** Writes signed 16-bit integer [value]. */
    @Throws(CborException::class)
    public fun int(value: Short) {
        val currentTape = tape
        if (currentTape == null) {
            generator.writeIntBlocking(value.toInt())
        } else {
            currentTape.recordLong(OP_INT, value.toLong())
        }
        onValueWritten?.invoke()
    }

    /** Writes signed 32-bit integer [value]. */
    @Throws(CborException::class)
    public fun int(value: Int) {
        val currentTape = tape
        if (currentTape == null) {
            generator.writeIntBlocking(value)
        } else {
            currentTape.recordLong(OP_INT, value.toLong())
        }
        onValueWritten?.invoke()
    }

    /** Writes signed 64-bit integer [value]. */
    @Throws(CborException::class)
    public fun int(value: Long) {
        val currentTape = tape
        if (currentTape == null) {
            generator.writeLongBlocking(value)
        } else {
            currentTape.recordLong(OP_LONG, value)
        }
        onValueWritten?.invoke()
    }

    /** Writes arbitrary-precision [value] as a basic integer or Tag `2` / Tag `3` bignum. */
    @Throws(CborException::class)
    public fun int(value: BigInteger) {
        val currentTape = tape
        if (currentTape == null) {
            generator.writeBigIntegerBlocking(value)
        } else {
            currentTape.recordRef(OP_BIG_INTEGER, value)
        }
        onValueWritten?.invoke()
    }

    /** Writes unsigned 8-bit integer [value] as a Major Type 0 unsigned integer. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun uint(value: UByte) {
        val currentTape = tape
        if (currentTape == null) {
            generator.writeUnsignedLongBlocking(value.toLong())
        } else {
            currentTape.recordLong(OP_UNSIGNED_LONG, value.toLong())
        }
        onValueWritten?.invoke()
    }

    /** Writes unsigned 16-bit integer [value] as a Major Type 0 unsigned integer. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun uint(value: UShort) {
        val currentTape = tape
        if (currentTape == null) {
            generator.writeUnsignedLongBlocking(value.toLong())
        } else {
            currentTape.recordLong(OP_UNSIGNED_LONG, value.toLong())
        }
        onValueWritten?.invoke()
    }

    /** Writes unsigned 32-bit integer [value] as a Major Type 0 unsigned integer. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun uint(value: UInt) {
        val currentTape = tape
        if (currentTape == null) {
            generator.writeUnsignedLongBlocking(value.toLong())
        } else {
            currentTape.recordLong(OP_UNSIGNED_LONG, value.toLong())
        }
        onValueWritten?.invoke()
    }

    /** Writes unsigned 64-bit integer [value] as a Major Type 0 unsigned integer. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun uint(value: ULong) {
        val currentTape = tape
        if (currentTape == null) {
            generator.writeUnsignedLongBlocking(value.toLong())
        } else {
            currentTape.recordLong(OP_UNSIGNED_LONG, value.toLong())
        }
        onValueWritten?.invoke()
    }

    /** Writes raw unsigned 64-bit [unsignedBits] as a Major Type 0 unsigned integer (convenient for Java callers). */
    @Throws(CborException::class)
    public fun uintBits(unsignedBits: Long) {
        val currentTape = tape
        if (currentTape == null) {
            generator.writeUnsignedLongBlocking(unsignedBits)
        } else {
            currentTape.recordLong(OP_UNSIGNED_LONG, unsignedBits)
        }
        onValueWritten?.invoke()
    }

    /** Writes UTF-8 text string [value]. */
    @Throws(CborException::class)
    public fun text(value: String) {
        val currentTape = tape
        if (currentTape == null) {
            generator.writeTextStringBlocking(value)
        } else {
            currentTape.recordRef(OP_TEXT, value)
        }
        onValueWritten?.invoke()
    }

    /** Writes definite-length byte string [value] (or slice `[offset, offset + length)`). */
    @JvmOverloads
    @Throws(CborException::class)
    public fun bytes(
        value: ByteArray,
        offset: Int = 0,
        length: Int = value.size - offset,
    ) {
        val currentTape = tape
        if (currentTape == null) {
            generator.writeByteStringBlocking(value, offset, length)
        } else {
            currentTape.recordBytes(value, offset, length)
        }
        onValueWritten?.invoke()
    }

    /** Writes boolean simple value [value]. */
    @Throws(CborException::class)
    public fun bool(value: Boolean) {
        val currentTape = tape
        if (currentTape == null) {
            generator.writeBooleanBlocking(value)
        } else {
            currentTape.recordOp(if (value) OP_TRUE else OP_FALSE)
        }
        onValueWritten?.invoke()
    }

    /** Writes CBOR `null` (`0xf6`). */
    @Throws(CborException::class)
    public fun nullValue() {
        val currentTape = tape
        if (currentTape == null) {
            generator.writeNullBlocking()
        } else {
            currentTape.recordOp(OP_NULL)
        }
        onValueWritten?.invoke()
    }

    /** Writes CBOR `undefined` (`0xf7`). */
    @Throws(CborException::class)
    public fun undefinedValue() {
        val currentTape = tape
        if (currentTape == null) {
            generator.writeUndefinedBlocking()
        } else {
            currentTape.recordOp(OP_UNDEFINED)
        }
        onValueWritten?.invoke()
    }

    /** Writes 32-bit IEEE 754 floating-point [value] (narrowed to binary16 if lossless and enabled in [CborGenerator.config]). */
    @Throws(CborException::class)
    public fun float(value: Float) {
        val currentTape = tape
        if (currentTape == null) {
            generator.writeFloat32Blocking(value)
        } else {
            currentTape.recordLong(OP_FLOAT32, value.toRawBits().toLong())
        }
        onValueWritten?.invoke()
    }

    /** Writes 64-bit IEEE 754 floating-point [value] (narrowed if lossless and enabled in [CborGenerator.config]). */
    @Throws(CborException::class)
    public fun float(value: Double) {
        val currentTape = tape
        if (currentTape == null) {
            generator.writeFloatBlocking(value)
        } else {
            currentTape.recordLong(OP_FLOAT, value.toRawBits())
        }
        onValueWritten?.invoke()
    }

    /** Writes an explicit IEEE 754 half-precision (16-bit) floating-point [value]. */
    @Throws(CborException::class)
    public fun float16(value: Double) {
        val currentTape = tape
        if (currentTape == null) {
            generator.writeFloat16Blocking(value)
        } else {
            currentTape.recordLong(OP_FLOAT16, value.toRawBits())
        }
        onValueWritten?.invoke()
    }

    /** Writes an explicit IEEE 754 single-precision (32-bit) floating-point [value]. */
    @Throws(CborException::class)
    public fun float32(value: Float) {
        val currentTape = tape
        if (currentTape == null) {
            generator.writeFloat32Blocking(value)
        } else {
            currentTape.recordLong(OP_FLOAT32, value.toRawBits().toLong())
        }
        onValueWritten?.invoke()
    }

    /** Writes an explicit IEEE 754 double-precision (64-bit) floating-point [value]. */
    @Throws(CborException::class)
    public fun float64(value: Double) {
        val currentTape = tape
        if (currentTape == null) {
            generator.writeFloat64Blocking(value)
        } else {
            currentTape.recordLong(OP_FLOAT64, value.toRawBits())
        }
        onValueWritten?.invoke()
    }

    /** Writes a pre-constructed [CborDataItem] onto the stream. */
    @Throws(CborException::class)
    public fun item(value: CborDataItem) {
        val currentTape = tape
        if (currentTape == null) {
            generator.writeDataItemBlocking(value)
        } else {
            currentTape.recordRef(OP_ITEM, value)
        }
        onValueWritten?.invoke()
    }
}

/**
 * `@CborDsl`-scoped streaming CBOR map writer supporting `key to value`, `key to array { ... }`,
 * `key to map { ... }`, and `entry(key, ...)` calls without AST allocation.
 */
@CborDsl
public class CborStreamMapWriter internal constructor(
    private val generator: CborGenerator,
    private val tape: CborStagingTape? = null,
    private val onEntryWritten: (() -> Unit)? = null,
) {
    private val valueWriter: CborStreamWriter =
        CborStreamWriter(generator = generator, tape = tape, onValueWritten = null)

    /**
     * Creates a deferred nested array value for use on the right-hand side of `to` or inside [entry]
     * (e.g., `"items" to array { int(1); int(2) }`).
     *
     * @param chunked Whether to emit an indefinite-length CBOR array (`0x9f ... 0xff`).
     * @param block Streaming DSL lambda emitting array elements.
     * @return Deferred [CborStreamNestedValue] emitted immediately after its map key.
     */
    @JvmOverloads
    public fun array(
        chunked: Boolean = false,
        block: CborStreamWriter.() -> Unit,
    ): CborStreamNestedValue = CborStreamNestedValue { writer -> writer.array(chunked = chunked, block = block) }

    /**
     * Creates a definite-length deferred nested array of [size] elements for use with `to` or [entry].
     *
     * @param size Exact number of elements that [block] will emit (`>= 0`).
     * @param block Streaming DSL lambda emitting [size] elements.
     * @return Deferred [CborStreamNestedValue] emitted immediately after its map key.
     */
    public fun array(
        size: Int,
        block: CborStreamWriter.() -> Unit,
    ): CborStreamNestedValue = CborStreamNestedValue { writer -> writer.array(size = size, block = block) }

    /**
     * Creates a deferred nested map value for use on the right-hand side of `to` or inside [entry]
     * (e.g., `"nested" to map { "ok" to true }`).
     *
     * @param chunked Whether to emit an indefinite-length CBOR map (`0xbf ... 0xff`).
     * @param block Streaming map DSL lambda emitting nested map entries.
     * @return Deferred [CborStreamNestedValue] emitted immediately after its map key.
     */
    @JvmOverloads
    public fun map(
        chunked: Boolean = false,
        block: CborStreamMapWriter.() -> Unit,
    ): CborStreamNestedValue = CborStreamNestedValue { writer -> writer.map(chunked = chunked, block = block) }

    /**
     * Creates a definite-length deferred nested map of [size] entries for use with `to` or [entry].
     *
     * @param size Exact number of key-value pairs that [block] will emit (`>= 0`).
     * @param block Streaming map DSL lambda emitting [size] key-value pairs.
     * @return Deferred [CborStreamNestedValue] emitted immediately after its map key.
     */
    public fun map(
        size: Int,
        block: CborStreamMapWriter.() -> Unit,
    ): CborStreamNestedValue = CborStreamNestedValue { writer -> writer.map(size = size, block = block) }

    /**
     * Creates a deferred tagged value for use on the right-hand side of `to` or inside [entry]
     * (e.g., `"created" to tag(0uL) { text("2026-01-01T00:00:00Z") }`).
     *
     * @param tagNumber Unsigned 64-bit CBOR semantic tag number.
     * @param block Streaming DSL lambda emitting the single tagged value.
     * @return Deferred [CborStreamNestedValue] emitted immediately after its map key.
     */
    @JvmSynthetic
    public fun tag(
        tagNumber: ULong,
        block: CborStreamWriter.() -> Unit,
    ): CborStreamNestedValue = CborStreamNestedValue { writer -> writer.tag(tagNumber = tagNumber, block = block) }

    /**
     * Creates a deferred tagged value for use on the right-hand side of `to` or inside [entry].
     *
     * @param tagNumber Non-negative 64-bit CBOR semantic tag number.
     * @param block Streaming DSL lambda emitting the single tagged value.
     * @return Deferred [CborStreamNestedValue] emitted immediately after its map key.
     */
    public fun tag(
        tagNumber: Long,
        block: CborStreamWriter.() -> Unit,
    ): CborStreamNestedValue = CborStreamNestedValue { writer -> writer.tag(tagNumber = tagNumber, block = block) }

    private inline fun writeEntryWithRollback(writePair: () -> Unit) {
        val currentTape = tape
        if (currentTape == null) {
            writePair()
        } else {
            val opMark = currentTape.opLen
            val longMark = currentTape.longLen
            val refMark = currentTape.refLen
            try {
                writePair()
            } catch (t: Throwable) {
                currentTape.rollback(opMark, longMark, refMark)
                throw t
            }
        }
        onEntryWritten?.invoke()
    }

    private inline fun writeEntryWithStringKey(
        key: String,
        writeValue: () -> Unit,
    ) {
        writeEntryWithRollback {
            valueWriter.text(key)
            writeValue()
        }
    }

    private inline fun writeEntryWithLongKey(
        key: Long,
        writeValue: () -> Unit,
    ) {
        writeEntryWithRollback {
            valueWriter.int(key)
            writeValue()
        }
    }

    private inline fun writeEntryWithUnsignedKey(
        key: ULong,
        writeValue: () -> Unit,
    ) {
        writeEntryWithRollback {
            valueWriter.uint(key)
            writeValue()
        }
    }

    private inline fun writeEntryWithItemKey(
        key: CborDataItem,
        writeValue: () -> Unit,
    ) {
        writeEntryWithRollback {
            valueWriter.item(key)
            writeValue()
        }
    }

    // --- Explicit `entry(...)` overloads ---

    /** Writes a map entry with text [key] and a single value emitted by [valueBlock]. */
    @Throws(CborException::class)
    public fun entry(
        key: String,
        valueBlock: CborStreamWriter.() -> Unit,
    ) {
        writeEntryWithRollback {
            valueWriter.text(key)
            var count = 0
            CborStreamWriter(generator = generator, tape = tape) { count++ }.valueBlock()
            if (count != 1) {
                throw CborException("CBOR map entry('$key') valueBlock must emit exactly 1 value, but emitted $count")
            }
        }
    }

    /** Writes a map entry with text [key] and [value] (mapping `null` to CBOR `null`). */
    @Throws(CborException::class)
    public fun entry(
        key: String,
        value: CborDataItem?,
    ): Unit =
        writeEntryWithStringKey(key) {
            if (value == null) valueWriter.nullValue() else valueWriter.item(value)
        }

    /** Writes a map entry with text [key] and UTF-8 text [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: String,
        value: String,
    ): Unit = writeEntryWithStringKey(key) { valueWriter.text(value) }

    /** Writes a map entry with text [key] and signed 32-bit integer [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: String,
        value: Int,
    ): Unit = writeEntryWithStringKey(key) { valueWriter.int(value) }

    /** Writes a map entry with text [key] and signed 64-bit integer [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: String,
        value: Long,
    ): Unit = writeEntryWithStringKey(key) { valueWriter.int(value) }

    /** Writes a map entry with text [key] and boolean [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: String,
        value: Boolean,
    ): Unit = writeEntryWithStringKey(key) { valueWriter.bool(value) }

    /** Writes a map entry with text [key] and byte string [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: String,
        value: ByteArray,
    ): Unit = writeEntryWithStringKey(key) { valueWriter.bytes(value) }

    /** Writes a map entry with text [key] and floating-point [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: String,
        value: Double,
    ): Unit = writeEntryWithStringKey(key) { valueWriter.float(value) }

    /** Writes a map entry with text [key] and deferred nested container/tag [nested]. */
    @Throws(CborException::class)
    public fun entry(
        key: String,
        nested: CborStreamNestedValue,
    ): Unit = writeEntryWithStringKey(key) { nested.emit(valueWriter) }

    /** Writes a map entry with signed 64-bit integer [key] and a single value emitted by [valueBlock]. */
    @Throws(CborException::class)
    public fun entry(
        key: Long,
        valueBlock: CborStreamWriter.() -> Unit,
    ) {
        writeEntryWithRollback {
            valueWriter.int(key)
            var count = 0
            CborStreamWriter(generator = generator, tape = tape) { count++ }.valueBlock()
            if (count != 1) {
                throw CborException("CBOR map entry($key) valueBlock must emit exactly 1 value, but emitted $count")
            }
        }
    }

    /** Writes a map entry with signed 64-bit integer [key] and [value] (mapping `null` to CBOR `null`). */
    @Throws(CborException::class)
    public fun entry(
        key: Long,
        value: CborDataItem?,
    ): Unit =
        writeEntryWithLongKey(key) {
            if (value == null) valueWriter.nullValue() else valueWriter.item(value)
        }

    /** Writes a map entry with signed 64-bit integer [key] and UTF-8 text [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: Long,
        value: String,
    ): Unit = writeEntryWithLongKey(key) { valueWriter.text(value) }

    /** Writes a map entry with signed 64-bit integer [key] and signed 64-bit integer [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: Long,
        value: Long,
    ): Unit = writeEntryWithLongKey(key) { valueWriter.int(value) }

    /** Writes a map entry with signed 64-bit integer [key] and boolean [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: Long,
        value: Boolean,
    ): Unit = writeEntryWithLongKey(key) { valueWriter.bool(value) }

    /** Writes a map entry with signed 64-bit integer [key] and byte string [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: Long,
        value: ByteArray,
    ): Unit = writeEntryWithLongKey(key) { valueWriter.bytes(value) }

    /** Writes a map entry with signed 64-bit integer [key] and deferred nested container/tag [nested]. */
    @Throws(CborException::class)
    public fun entry(
        key: Long,
        nested: CborStreamNestedValue,
    ): Unit = writeEntryWithLongKey(key) { nested.emit(valueWriter) }

    /** Writes a map entry with [CborDataItem] [key] and a single value emitted by [valueBlock]. */
    @Throws(CborException::class)
    public fun entry(
        key: CborDataItem,
        valueBlock: CborStreamWriter.() -> Unit,
    ) {
        writeEntryWithRollback {
            valueWriter.item(key)
            var count = 0
            CborStreamWriter(generator = generator, tape = tape) { count++ }.valueBlock()
            if (count != 1) {
                throw CborException("CBOR map entry($key) valueBlock must emit exactly 1 value, but emitted $count")
            }
        }
    }

    /** Writes a map entry with [CborDataItem] [key] and [value] (mapping `null` to CBOR `null`). */
    @Throws(CborException::class)
    public fun entry(
        key: CborDataItem,
        value: CborDataItem?,
    ): Unit =
        writeEntryWithItemKey(key) {
            if (value == null) valueWriter.nullValue() else valueWriter.item(value)
        }

    // --- `String.to(...)` infix operators ---

    /** Streams a map entry with this text key and [value] (mapping `null` to CBOR `null`). */
    @Throws(CborException::class)
    public infix fun String.to(value: CborDataItem?): Unit = entry(this, value)

    /** Streams a map entry with this text key and deferred nested [nested] container/tag. */
    @Throws(CborException::class)
    public infix fun String.to(nested: CborStreamNestedValue): Unit = entry(this, nested)

    /** Streams a map entry with this text key and UTF-8 text [value]. */
    @Throws(CborException::class)
    public infix fun String.to(value: String): Unit = entry(this, value)

    /** Streams a map entry with this text key and boolean [value]. */
    @Throws(CborException::class)
    public infix fun String.to(value: Boolean): Unit = entry(this, value)

    /** Streams a map entry with this text key and signed 8-bit integer [value]. */
    @Throws(CborException::class)
    public infix fun String.to(value: Byte): Unit = entry(this, value.toInt())

    /** Streams a map entry with this text key and signed 16-bit integer [value]. */
    @Throws(CborException::class)
    public infix fun String.to(value: Short): Unit = entry(this, value.toInt())

    /** Streams a map entry with this text key and signed 32-bit integer [value]. */
    @Throws(CborException::class)
    public infix fun String.to(value: Int): Unit = entry(this, value)

    /** Streams a map entry with this text key and signed 64-bit integer [value]. */
    @Throws(CborException::class)
    public infix fun String.to(value: Long): Unit = entry(this, value)

    /** Streams a map entry with this text key and unsigned 32-bit integer [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public infix fun String.to(value: UInt): Unit =
        writeEntryWithStringKey(this) { valueWriter.uint(value) }

    /** Streams a map entry with this text key and unsigned 64-bit integer [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public infix fun String.to(value: ULong): Unit =
        writeEntryWithStringKey(this) { valueWriter.uint(value) }

    /** Streams a map entry with this text key and arbitrary-precision integer [value]. */
    @Throws(CborException::class)
    public infix fun String.to(value: BigInteger): Unit =
        writeEntryWithStringKey(this) { valueWriter.int(value) }

    /** Streams a map entry with this text key and 32-bit floating-point [value]. */
    @Throws(CborException::class)
    public infix fun String.to(value: Float): Unit =
        writeEntryWithStringKey(this) { valueWriter.float(value) }

    /** Streams a map entry with this text key and 64-bit floating-point [value]. */
    @Throws(CborException::class)
    public infix fun String.to(value: Double): Unit = entry(this, value)

    /** Streams a map entry with this text key and byte string [value]. */
    @Throws(CborException::class)
    public infix fun String.to(value: ByteArray): Unit = entry(this, value)

    // --- `Int.to(...)` & `Long.to(...)` & `UInt.to(...)` & `ULong.to(...)` & `CborDataItem.to(...)` ---

    /** Streams a map entry with this signed 32-bit integer key and [value] (mapping `null` to CBOR `null`). */
    @Throws(CborException::class)
    public infix fun Int.to(value: CborDataItem?): Unit = entry(this.toLong(), value)

    /** Streams a map entry with this signed 32-bit integer key and deferred nested [nested] container/tag. */
    @Throws(CborException::class)
    public infix fun Int.to(nested: CborStreamNestedValue): Unit = entry(this.toLong(), nested)

    /** Streams a map entry with this signed 32-bit integer key and UTF-8 text [value]. */
    @Throws(CborException::class)
    public infix fun Int.to(value: String): Unit = entry(this.toLong(), value)

    /** Streams a map entry with this signed 32-bit integer key and signed 32-bit integer [value]. */
    @Throws(CborException::class)
    public infix fun Int.to(value: Int): Unit = entry(this.toLong(), value.toLong())

    /** Streams a map entry with this signed 32-bit integer key and signed 64-bit integer [value]. */
    @Throws(CborException::class)
    public infix fun Int.to(value: Long): Unit = entry(this.toLong(), value)

    /** Streams a map entry with this signed 32-bit integer key and boolean [value]. */
    @Throws(CborException::class)
    public infix fun Int.to(value: Boolean): Unit = entry(this.toLong(), value)

    /** Streams a map entry with this signed 32-bit integer key and byte string [value]. */
    @Throws(CborException::class)
    public infix fun Int.to(value: ByteArray): Unit = entry(this.toLong(), value)

    /** Streams a map entry with this signed 64-bit integer key and [value] (mapping `null` to CBOR `null`). */
    @Throws(CborException::class)
    public infix fun Long.to(value: CborDataItem?): Unit = entry(this, value)

    /** Streams a map entry with this signed 64-bit integer key and deferred nested [nested] container/tag. */
    @Throws(CborException::class)
    public infix fun Long.to(nested: CborStreamNestedValue): Unit = entry(this, nested)

    /** Streams a map entry with this signed 64-bit integer key and UTF-8 text [value]. */
    @Throws(CborException::class)
    public infix fun Long.to(value: String): Unit = entry(this, value)

    /** Streams a map entry with this signed 64-bit integer key and signed 32-bit integer [value]. */
    @Throws(CborException::class)
    public infix fun Long.to(value: Int): Unit = entry(this, value.toLong())

    /** Streams a map entry with this signed 64-bit integer key and signed 64-bit integer [value]. */
    @Throws(CborException::class)
    public infix fun Long.to(value: Long): Unit = entry(this, value)

    /** Streams a map entry with this signed 64-bit integer key and boolean [value]. */
    @Throws(CborException::class)
    public infix fun Long.to(value: Boolean): Unit = entry(this, value)

    /** Streams a map entry with this signed 64-bit integer key and byte string [value]. */
    @Throws(CborException::class)
    public infix fun Long.to(value: ByteArray): Unit = entry(this, value)

    /** Streams a map entry with this unsigned 32-bit integer key and UTF-8 text [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public infix fun UInt.to(value: String): Unit =
        writeEntryWithUnsignedKey(this.toULong()) { valueWriter.text(value) }

    /** Streams a map entry with this unsigned 32-bit integer key and unsigned 64-bit integer [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public infix fun UInt.to(value: ULong): Unit =
        writeEntryWithUnsignedKey(this.toULong()) { valueWriter.uint(value) }

    /** Streams a map entry with this unsigned 32-bit integer key and deferred nested [nested] container/tag. */
    @JvmSynthetic
    @Throws(CborException::class)
    public infix fun UInt.to(nested: CborStreamNestedValue): Unit =
        writeEntryWithUnsignedKey(this.toULong()) { nested.emit(valueWriter) }

    /** Streams a map entry with this unsigned 64-bit integer key and UTF-8 text [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public infix fun ULong.to(value: String): Unit =
        writeEntryWithUnsignedKey(this) { valueWriter.text(value) }

    /** Streams a map entry with this unsigned 64-bit integer key and unsigned 64-bit integer [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public infix fun ULong.to(value: ULong): Unit =
        writeEntryWithUnsignedKey(this) { valueWriter.uint(value) }

    /** Streams a map entry with this unsigned 64-bit integer key and deferred nested [nested] container/tag. */
    @JvmSynthetic
    @Throws(CborException::class)
    public infix fun ULong.to(nested: CborStreamNestedValue): Unit =
        writeEntryWithUnsignedKey(this) { nested.emit(valueWriter) }

    /** Streams a map entry with this [CborDataItem] key and [value] (mapping `null` to CBOR `null`). */
    @Throws(CborException::class)
    public infix fun CborDataItem.to(value: CborDataItem?): Unit = entry(this, value)

    /** Streams a map entry with this [CborDataItem] key and deferred nested [nested] container/tag. */
    @Throws(CborException::class)
    public infix fun CborDataItem.to(nested: CborStreamNestedValue): Unit =
        writeEntryWithItemKey(this) { nested.emit(valueWriter) }
}
