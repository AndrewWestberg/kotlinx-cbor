package technology.westberg.kotlinx.cbor.dsl

import technology.westberg.kotlinx.cbor.CborEncoderConfig
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.CborGenerator
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborDateTime
import technology.westberg.kotlinx.cbor.model.CborRational
import technology.westberg.kotlinx.cbor.model.CborTag
import technology.westberg.kotlinx.cbor.model.CborUri
import java.math.BigInteger
import java.net.URI
import java.time.Instant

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
 * Imperative `@CborDsl`-scoped streaming CBOR map writer supporting `put`, `entry`, `putNull`,
 * `putUndefined`, `putArray`, `putMap`, and `putTag` across `String`, `Int`, `Long`, `UInt`, `ULong`,
 * and [CborDataItem] keys without intermediate [CborDataItem] allocations on scalar paths.
 */
@CborDsl
public class CborStreamMapWriter internal constructor(
    private val generator: CborGenerator,
    private val tape: CborStagingTape? = null,
    private val onEntryWritten: (() -> Unit)? = null,
) {
    private val valueWriter: CborStreamWriter =
        CborStreamWriter(generator = generator, tape = tape, onValueWritten = null)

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

    private inline fun writeEntryWithIntKey(
        key: Int,
        writeValue: () -> Unit,
    ) {
        writeEntryWithRollback {
            valueWriter.int(key)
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

    private fun writeSingleValueBlock(
        keyDescription: String,
        valueBlock: CborStreamWriter.() -> Unit,
    ) {
        var count = 0
        CborStreamWriter(generator = generator, tape = tape) { count++ }.valueBlock()
        if (count != 1) {
            throw CborException("CBOR map entry($keyDescription) valueBlock must emit exactly 1 value, but emitted $count")
        }
    }

    // =========================================================================
    // String keys: entry / put / putNull / putUndefined / putArray / putMap / putTag
    // =========================================================================

    /** Writes a map entry with text key [key] and a single value emitted by [valueBlock]. */
    @Throws(CborException::class)
    public fun entry(
        key: String,
        valueBlock: CborStreamWriter.() -> Unit,
    ): Unit =
        writeEntryWithStringKey(key) {
            writeSingleValueBlock("'$key'", valueBlock)
        }

    /** Writes a map entry with text key [key] and [value] (mapping `null` to CBOR `null`). */
    @Throws(CborException::class)
    public fun entry(
        key: String,
        value: CborDataItem?,
    ): Unit =
        writeEntryWithStringKey(key) {
            if (value == null) valueWriter.nullValue() else valueWriter.item(value)
        }

    /** Writes a map entry with text key [key] and [value] (mapping `null` to CBOR `null`). */
    @Throws(CborException::class)
    public fun put(
        key: String,
        value: CborDataItem?,
    ): Unit = entry(key, value)

    /** Writes a map entry with text key [key] and boolean value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: String,
        value: Boolean,
    ): Unit = writeEntryWithStringKey(key) { valueWriter.bool(value) }

    /** Writes a map entry with text key [key] and boolean value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: String,
        value: Boolean,
    ): Unit = entry(key, value)

    /** Writes a map entry with text key [key] and signed 8-bit integer value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: String,
        value: Byte,
    ): Unit = writeEntryWithStringKey(key) { valueWriter.int(value) }

    /** Writes a map entry with text key [key] and signed 8-bit integer value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: String,
        value: Byte,
    ): Unit = entry(key, value)

    /** Writes a map entry with text key [key] and signed 16-bit integer value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: String,
        value: Short,
    ): Unit = writeEntryWithStringKey(key) { valueWriter.int(value) }

    /** Writes a map entry with text key [key] and signed 16-bit integer value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: String,
        value: Short,
    ): Unit = entry(key, value)

    /** Writes a map entry with text key [key] and signed 32-bit integer value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: String,
        value: Int,
    ): Unit = writeEntryWithStringKey(key) { valueWriter.int(value) }

    /** Writes a map entry with text key [key] and signed 32-bit integer value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: String,
        value: Int,
    ): Unit = entry(key, value)

    /** Writes a map entry with text key [key] and signed 64-bit integer value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: String,
        value: Long,
    ): Unit = writeEntryWithStringKey(key) { valueWriter.int(value) }

    /** Writes a map entry with text key [key] and signed 64-bit integer value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: String,
        value: Long,
    ): Unit = entry(key, value)

    /** Writes a map entry with text key [key] and unsigned 8-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: String,
        value: UByte,
    ): Unit = writeEntryWithStringKey(key) { valueWriter.uint(value) }

    /** Writes a map entry with text key [key] and unsigned 8-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: String,
        value: UByte,
    ): Unit = entry(key, value)

    /** Writes a map entry with text key [key] and unsigned 16-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: String,
        value: UShort,
    ): Unit = writeEntryWithStringKey(key) { valueWriter.uint(value) }

    /** Writes a map entry with text key [key] and unsigned 16-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: String,
        value: UShort,
    ): Unit = entry(key, value)

    /** Writes a map entry with text key [key] and unsigned 32-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: String,
        value: UInt,
    ): Unit = writeEntryWithStringKey(key) { valueWriter.uint(value) }

    /** Writes a map entry with text key [key] and unsigned 32-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: String,
        value: UInt,
    ): Unit = entry(key, value)

    /** Writes a map entry with text key [key] and unsigned 64-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: String,
        value: ULong,
    ): Unit = writeEntryWithStringKey(key) { valueWriter.uint(value) }

    /** Writes a map entry with text key [key] and unsigned 64-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: String,
        value: ULong,
    ): Unit = entry(key, value)

    /** Writes a map entry with text key [key] and 32-bit floating-point value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: String,
        value: Float,
    ): Unit = writeEntryWithStringKey(key) { valueWriter.float(value) }

    /** Writes a map entry with text key [key] and 32-bit floating-point value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: String,
        value: Float,
    ): Unit = entry(key, value)

    /** Writes a map entry with text key [key] and 64-bit floating-point value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: String,
        value: Double,
    ): Unit = writeEntryWithStringKey(key) { valueWriter.float(value) }

    /** Writes a map entry with text key [key] and 64-bit floating-point value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: String,
        value: Double,
    ): Unit = entry(key, value)

    /** Writes a map entry with text key [key] and arbitrary-precision integer value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: String,
        value: BigInteger,
    ): Unit = writeEntryWithStringKey(key) { valueWriter.int(value) }

    /** Writes a map entry with text key [key] and arbitrary-precision integer value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: String,
        value: BigInteger,
    ): Unit = entry(key, value)

    /** Writes a map entry with text key [key] and UTF-8 text value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: String,
        value: String,
    ): Unit = writeEntryWithStringKey(key) { valueWriter.text(value) }

    /** Writes a map entry with text key [key] and UTF-8 text value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: String,
        value: String,
    ): Unit = entry(key, value)

    /** Writes a map entry with text key [key] and byte string value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: String,
        value: ByteArray,
    ): Unit = writeEntryWithStringKey(key) { valueWriter.bytes(value) }

    /** Writes a map entry with text key [key] and byte string value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: String,
        value: ByteArray,
    ): Unit = entry(key, value)

    /** Writes a map entry with text key [key] and Tag `0` RFC 3339 timestamp value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: String,
        value: Instant,
    ): Unit = writeEntryWithStringKey(key) { valueWriter.item(CborDateTime.encodeStandardDateTime(value)) }

    /** Writes a map entry with text key [key] and Tag `0` RFC 3339 timestamp value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: String,
        value: Instant,
    ): Unit = entry(key, value)

    /** Writes a map entry with text key [key] and Tag `32` URI value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: String,
        value: URI,
    ): Unit = writeEntryWithStringKey(key) { valueWriter.item(CborUri.encode(value)) }

    /** Writes a map entry with text key [key] and Tag `32` URI value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: String,
        value: URI,
    ): Unit = entry(key, value)

    /** Writes a map entry with text key [key] and Tag `30` rational value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: String,
        value: CborRational,
    ): Unit =
        writeEntryWithStringKey(key) {
            valueWriter.tag(CborTag.RATIONAL) {
                array(2) {
                    int(value.numerator)
                    int(value.denominator)
                }
            }
        }

    /** Writes a map entry with text key [key] and Tag `30` rational value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: String,
        value: CborRational,
    ): Unit = entry(key, value)

    /** Writes a map entry with text key [key] and CBOR `null`. */
    @Throws(CborException::class)
    public fun putNull(key: String): Unit = writeEntryWithStringKey(key) { valueWriter.nullValue() }

    /** Writes a map entry with text key [key] and CBOR `undefined`. */
    @Throws(CborException::class)
    public fun putUndefined(key: String): Unit = writeEntryWithStringKey(key) { valueWriter.undefinedValue() }

    /** Writes a map entry with text key [key] and a streamed CBOR array built by [block]. */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putArray(
        key: String,
        chunked: Boolean = false,
        block: CborStreamWriter.() -> Unit,
    ): Unit = writeEntryWithStringKey(key) { valueWriter.array(chunked = chunked, block = block) }

    /** Writes a map entry with text key [key] and a definite-length streamed CBOR array of [size] elements. */
    @Throws(CborException::class)
    public fun putArray(
        key: String,
        size: Int,
        block: CborStreamWriter.() -> Unit,
    ): Unit = writeEntryWithStringKey(key) { valueWriter.array(size = size, block = block) }

    /** Writes a map entry with text key [key] and a definite-length streamed CBOR array of [size] elements. */
    @Throws(CborException::class)
    public fun putArray(
        key: String,
        size: Long,
        block: CborStreamWriter.() -> Unit,
    ): Unit = writeEntryWithStringKey(key) { valueWriter.array(size = size, block = block) }

    /** Writes a map entry with text key [key] and a streamed CBOR map built by [block]. */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putMap(
        key: String,
        chunked: Boolean = false,
        block: CborStreamMapWriter.() -> Unit,
    ): Unit = writeEntryWithStringKey(key) { valueWriter.map(chunked = chunked, block = block) }

    /** Writes a map entry with text key [key] and a definite-length streamed CBOR map of [size] entries. */
    @Throws(CborException::class)
    public fun putMap(
        key: String,
        size: Int,
        block: CborStreamMapWriter.() -> Unit,
    ): Unit = writeEntryWithStringKey(key) { valueWriter.map(size = size, block = block) }

    /** Writes a map entry with text key [key] and a definite-length streamed CBOR map of [size] entries. */
    @Throws(CborException::class)
    public fun putMap(
        key: String,
        size: Long,
        block: CborStreamMapWriter.() -> Unit,
    ): Unit = writeEntryWithStringKey(key) { valueWriter.map(size = size, block = block) }

    /** Writes a map entry with text key [key] and a streamed tagged CBOR value under non-negative [tagNumber]. */
    @Throws(CborException::class)
    public fun putTag(
        key: String,
        tagNumber: Long,
        block: CborStreamWriter.() -> Unit,
    ): Unit = writeEntryWithStringKey(key) { valueWriter.tag(tagNumber = tagNumber, block = block) }

    /** Writes a map entry with text key [key] and a streamed tagged CBOR value under unsigned 64-bit [tagNumber]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun putTag(
        key: String,
        tagNumber: ULong,
        block: CborStreamWriter.() -> Unit,
    ): Unit = writeEntryWithStringKey(key) { valueWriter.tag(tagNumber = tagNumber, block = block) }

    // =========================================================================
    // Int keys: entry / put / putNull / putUndefined / putArray / putMap / putTag
    // =========================================================================

    /** Writes a map entry with signed 32-bit integer key [key] and a single value emitted by [valueBlock]. */
    @Throws(CborException::class)
    public fun entry(
        key: Int,
        valueBlock: CborStreamWriter.() -> Unit,
    ): Unit =
        writeEntryWithIntKey(key) {
            writeSingleValueBlock("$key", valueBlock)
        }

    /** Writes a map entry with signed 32-bit integer key [key] and [value] (mapping `null` to CBOR `null`). */
    @Throws(CborException::class)
    public fun entry(
        key: Int,
        value: CborDataItem?,
    ): Unit =
        writeEntryWithIntKey(key) {
            if (value == null) valueWriter.nullValue() else valueWriter.item(value)
        }

    /** Writes a map entry with signed 32-bit integer key [key] and [value] (mapping `null` to CBOR `null`). */
    @Throws(CborException::class)
    public fun put(
        key: Int,
        value: CborDataItem?,
    ): Unit = entry(key, value)

    /** Writes a map entry with signed 32-bit integer key [key] and boolean value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: Int,
        value: Boolean,
    ): Unit = writeEntryWithIntKey(key) { valueWriter.bool(value) }

    /** Writes a map entry with signed 32-bit integer key [key] and boolean value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: Int,
        value: Boolean,
    ): Unit = entry(key, value)

    /** Writes a map entry with signed 32-bit integer key [key] and signed 8-bit integer value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: Int,
        value: Byte,
    ): Unit = writeEntryWithIntKey(key) { valueWriter.int(value) }

    /** Writes a map entry with signed 32-bit integer key [key] and signed 8-bit integer value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: Int,
        value: Byte,
    ): Unit = entry(key, value)

    /** Writes a map entry with signed 32-bit integer key [key] and signed 16-bit integer value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: Int,
        value: Short,
    ): Unit = writeEntryWithIntKey(key) { valueWriter.int(value) }

    /** Writes a map entry with signed 32-bit integer key [key] and signed 16-bit integer value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: Int,
        value: Short,
    ): Unit = entry(key, value)

    /** Writes a map entry with signed 32-bit integer key [key] and signed 32-bit integer value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: Int,
        value: Int,
    ): Unit = writeEntryWithIntKey(key) { valueWriter.int(value) }

    /** Writes a map entry with signed 32-bit integer key [key] and signed 32-bit integer value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: Int,
        value: Int,
    ): Unit = entry(key, value)

    /** Writes a map entry with signed 32-bit integer key [key] and signed 64-bit integer value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: Int,
        value: Long,
    ): Unit = writeEntryWithIntKey(key) { valueWriter.int(value) }

    /** Writes a map entry with signed 32-bit integer key [key] and signed 64-bit integer value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: Int,
        value: Long,
    ): Unit = entry(key, value)

    /** Writes a map entry with signed 32-bit integer key [key] and unsigned 8-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: Int,
        value: UByte,
    ): Unit = writeEntryWithIntKey(key) { valueWriter.uint(value) }

    /** Writes a map entry with signed 32-bit integer key [key] and unsigned 8-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: Int,
        value: UByte,
    ): Unit = entry(key, value)

    /** Writes a map entry with signed 32-bit integer key [key] and unsigned 16-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: Int,
        value: UShort,
    ): Unit = writeEntryWithIntKey(key) { valueWriter.uint(value) }

    /** Writes a map entry with signed 32-bit integer key [key] and unsigned 16-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: Int,
        value: UShort,
    ): Unit = entry(key, value)

    /** Writes a map entry with signed 32-bit integer key [key] and unsigned 32-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: Int,
        value: UInt,
    ): Unit = writeEntryWithIntKey(key) { valueWriter.uint(value) }

    /** Writes a map entry with signed 32-bit integer key [key] and unsigned 32-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: Int,
        value: UInt,
    ): Unit = entry(key, value)

    /** Writes a map entry with signed 32-bit integer key [key] and unsigned 64-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: Int,
        value: ULong,
    ): Unit = writeEntryWithIntKey(key) { valueWriter.uint(value) }

    /** Writes a map entry with signed 32-bit integer key [key] and unsigned 64-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: Int,
        value: ULong,
    ): Unit = entry(key, value)

    /** Writes a map entry with signed 32-bit integer key [key] and 32-bit floating-point value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: Int,
        value: Float,
    ): Unit = writeEntryWithIntKey(key) { valueWriter.float(value) }

    /** Writes a map entry with signed 32-bit integer key [key] and 32-bit floating-point value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: Int,
        value: Float,
    ): Unit = entry(key, value)

    /** Writes a map entry with signed 32-bit integer key [key] and 64-bit floating-point value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: Int,
        value: Double,
    ): Unit = writeEntryWithIntKey(key) { valueWriter.float(value) }

    /** Writes a map entry with signed 32-bit integer key [key] and 64-bit floating-point value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: Int,
        value: Double,
    ): Unit = entry(key, value)

    /** Writes a map entry with signed 32-bit integer key [key] and arbitrary-precision integer value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: Int,
        value: BigInteger,
    ): Unit = writeEntryWithIntKey(key) { valueWriter.int(value) }

    /** Writes a map entry with signed 32-bit integer key [key] and arbitrary-precision integer value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: Int,
        value: BigInteger,
    ): Unit = entry(key, value)

    /** Writes a map entry with signed 32-bit integer key [key] and UTF-8 text value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: Int,
        value: String,
    ): Unit = writeEntryWithIntKey(key) { valueWriter.text(value) }

    /** Writes a map entry with signed 32-bit integer key [key] and UTF-8 text value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: Int,
        value: String,
    ): Unit = entry(key, value)

    /** Writes a map entry with signed 32-bit integer key [key] and byte string value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: Int,
        value: ByteArray,
    ): Unit = writeEntryWithIntKey(key) { valueWriter.bytes(value) }

    /** Writes a map entry with signed 32-bit integer key [key] and byte string value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: Int,
        value: ByteArray,
    ): Unit = entry(key, value)

    /** Writes a map entry with signed 32-bit integer key [key] and Tag `0` RFC 3339 timestamp value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: Int,
        value: Instant,
    ): Unit = writeEntryWithIntKey(key) { valueWriter.item(CborDateTime.encodeStandardDateTime(value)) }

    /** Writes a map entry with signed 32-bit integer key [key] and Tag `0` RFC 3339 timestamp value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: Int,
        value: Instant,
    ): Unit = entry(key, value)

    /** Writes a map entry with signed 32-bit integer key [key] and Tag `32` URI value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: Int,
        value: URI,
    ): Unit = writeEntryWithIntKey(key) { valueWriter.item(CborUri.encode(value)) }

    /** Writes a map entry with signed 32-bit integer key [key] and Tag `32` URI value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: Int,
        value: URI,
    ): Unit = entry(key, value)

    /** Writes a map entry with signed 32-bit integer key [key] and Tag `30` rational value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: Int,
        value: CborRational,
    ): Unit =
        writeEntryWithIntKey(key) {
            valueWriter.tag(CborTag.RATIONAL) {
                array(2) {
                    int(value.numerator)
                    int(value.denominator)
                }
            }
        }

    /** Writes a map entry with signed 32-bit integer key [key] and Tag `30` rational value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: Int,
        value: CborRational,
    ): Unit = entry(key, value)

    /** Writes a map entry with signed 32-bit integer key [key] and CBOR `null`. */
    @Throws(CborException::class)
    public fun putNull(key: Int): Unit = writeEntryWithIntKey(key) { valueWriter.nullValue() }

    /** Writes a map entry with signed 32-bit integer key [key] and CBOR `undefined`. */
    @Throws(CborException::class)
    public fun putUndefined(key: Int): Unit = writeEntryWithIntKey(key) { valueWriter.undefinedValue() }

    /** Writes a map entry with signed 32-bit integer key [key] and a streamed CBOR array built by [block]. */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putArray(
        key: Int,
        chunked: Boolean = false,
        block: CborStreamWriter.() -> Unit,
    ): Unit = writeEntryWithIntKey(key) { valueWriter.array(chunked = chunked, block = block) }

    /** Writes a map entry with signed 32-bit integer key [key] and a definite-length streamed CBOR array of [size] elements. */
    @Throws(CborException::class)
    public fun putArray(
        key: Int,
        size: Int,
        block: CborStreamWriter.() -> Unit,
    ): Unit = writeEntryWithIntKey(key) { valueWriter.array(size = size, block = block) }

    /** Writes a map entry with signed 32-bit integer key [key] and a definite-length streamed CBOR array of [size] elements. */
    @Throws(CborException::class)
    public fun putArray(
        key: Int,
        size: Long,
        block: CborStreamWriter.() -> Unit,
    ): Unit = writeEntryWithIntKey(key) { valueWriter.array(size = size, block = block) }

    /** Writes a map entry with signed 32-bit integer key [key] and a streamed CBOR map built by [block]. */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putMap(
        key: Int,
        chunked: Boolean = false,
        block: CborStreamMapWriter.() -> Unit,
    ): Unit = writeEntryWithIntKey(key) { valueWriter.map(chunked = chunked, block = block) }

    /** Writes a map entry with signed 32-bit integer key [key] and a definite-length streamed CBOR map of [size] entries. */
    @Throws(CborException::class)
    public fun putMap(
        key: Int,
        size: Int,
        block: CborStreamMapWriter.() -> Unit,
    ): Unit = writeEntryWithIntKey(key) { valueWriter.map(size = size, block = block) }

    /** Writes a map entry with signed 32-bit integer key [key] and a definite-length streamed CBOR map of [size] entries. */
    @Throws(CborException::class)
    public fun putMap(
        key: Int,
        size: Long,
        block: CborStreamMapWriter.() -> Unit,
    ): Unit = writeEntryWithIntKey(key) { valueWriter.map(size = size, block = block) }

    /** Writes a map entry with signed 32-bit integer key [key] and a streamed tagged CBOR value under non-negative [tagNumber]. */
    @Throws(CborException::class)
    public fun putTag(
        key: Int,
        tagNumber: Long,
        block: CborStreamWriter.() -> Unit,
    ): Unit = writeEntryWithIntKey(key) { valueWriter.tag(tagNumber = tagNumber, block = block) }

    /** Writes a map entry with signed 32-bit integer key [key] and a streamed tagged CBOR value under unsigned 64-bit [tagNumber]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun putTag(
        key: Int,
        tagNumber: ULong,
        block: CborStreamWriter.() -> Unit,
    ): Unit = writeEntryWithIntKey(key) { valueWriter.tag(tagNumber = tagNumber, block = block) }

    // =========================================================================
    // Long keys: entry / put / putNull / putUndefined / putArray / putMap / putTag
    // =========================================================================

    /** Writes a map entry with signed 64-bit integer key [key] and a single value emitted by [valueBlock]. */
    @Throws(CborException::class)
    public fun entry(
        key: Long,
        valueBlock: CborStreamWriter.() -> Unit,
    ): Unit =
        writeEntryWithLongKey(key) {
            writeSingleValueBlock("$key", valueBlock)
        }

    /** Writes a map entry with signed 64-bit integer key [key] and [value] (mapping `null` to CBOR `null`). */
    @Throws(CborException::class)
    public fun entry(
        key: Long,
        value: CborDataItem?,
    ): Unit =
        writeEntryWithLongKey(key) {
            if (value == null) valueWriter.nullValue() else valueWriter.item(value)
        }

    /** Writes a map entry with signed 64-bit integer key [key] and [value] (mapping `null` to CBOR `null`). */
    @Throws(CborException::class)
    public fun put(
        key: Long,
        value: CborDataItem?,
    ): Unit = entry(key, value)

    /** Writes a map entry with signed 64-bit integer key [key] and boolean value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: Long,
        value: Boolean,
    ): Unit = writeEntryWithLongKey(key) { valueWriter.bool(value) }

    /** Writes a map entry with signed 64-bit integer key [key] and boolean value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: Long,
        value: Boolean,
    ): Unit = entry(key, value)

    /** Writes a map entry with signed 64-bit integer key [key] and signed 8-bit integer value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: Long,
        value: Byte,
    ): Unit = writeEntryWithLongKey(key) { valueWriter.int(value) }

    /** Writes a map entry with signed 64-bit integer key [key] and signed 8-bit integer value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: Long,
        value: Byte,
    ): Unit = entry(key, value)

    /** Writes a map entry with signed 64-bit integer key [key] and signed 16-bit integer value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: Long,
        value: Short,
    ): Unit = writeEntryWithLongKey(key) { valueWriter.int(value) }

    /** Writes a map entry with signed 64-bit integer key [key] and signed 16-bit integer value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: Long,
        value: Short,
    ): Unit = entry(key, value)

    /** Writes a map entry with signed 64-bit integer key [key] and signed 32-bit integer value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: Long,
        value: Int,
    ): Unit = writeEntryWithLongKey(key) { valueWriter.int(value) }

    /** Writes a map entry with signed 64-bit integer key [key] and signed 32-bit integer value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: Long,
        value: Int,
    ): Unit = entry(key, value)

    /** Writes a map entry with signed 64-bit integer key [key] and signed 64-bit integer value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: Long,
        value: Long,
    ): Unit = writeEntryWithLongKey(key) { valueWriter.int(value) }

    /** Writes a map entry with signed 64-bit integer key [key] and signed 64-bit integer value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: Long,
        value: Long,
    ): Unit = entry(key, value)

    /** Writes a map entry with signed 64-bit integer key [key] and unsigned 8-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: Long,
        value: UByte,
    ): Unit = writeEntryWithLongKey(key) { valueWriter.uint(value) }

    /** Writes a map entry with signed 64-bit integer key [key] and unsigned 8-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: Long,
        value: UByte,
    ): Unit = entry(key, value)

    /** Writes a map entry with signed 64-bit integer key [key] and unsigned 16-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: Long,
        value: UShort,
    ): Unit = writeEntryWithLongKey(key) { valueWriter.uint(value) }

    /** Writes a map entry with signed 64-bit integer key [key] and unsigned 16-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: Long,
        value: UShort,
    ): Unit = entry(key, value)

    /** Writes a map entry with signed 64-bit integer key [key] and unsigned 32-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: Long,
        value: UInt,
    ): Unit = writeEntryWithLongKey(key) { valueWriter.uint(value) }

    /** Writes a map entry with signed 64-bit integer key [key] and unsigned 32-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: Long,
        value: UInt,
    ): Unit = entry(key, value)

    /** Writes a map entry with signed 64-bit integer key [key] and unsigned 64-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: Long,
        value: ULong,
    ): Unit = writeEntryWithLongKey(key) { valueWriter.uint(value) }

    /** Writes a map entry with signed 64-bit integer key [key] and unsigned 64-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: Long,
        value: ULong,
    ): Unit = entry(key, value)

    /** Writes a map entry with signed 64-bit integer key [key] and 32-bit floating-point value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: Long,
        value: Float,
    ): Unit = writeEntryWithLongKey(key) { valueWriter.float(value) }

    /** Writes a map entry with signed 64-bit integer key [key] and 32-bit floating-point value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: Long,
        value: Float,
    ): Unit = entry(key, value)

    /** Writes a map entry with signed 64-bit integer key [key] and 64-bit floating-point value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: Long,
        value: Double,
    ): Unit = writeEntryWithLongKey(key) { valueWriter.float(value) }

    /** Writes a map entry with signed 64-bit integer key [key] and 64-bit floating-point value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: Long,
        value: Double,
    ): Unit = entry(key, value)

    /** Writes a map entry with signed 64-bit integer key [key] and arbitrary-precision integer value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: Long,
        value: BigInteger,
    ): Unit = writeEntryWithLongKey(key) { valueWriter.int(value) }

    /** Writes a map entry with signed 64-bit integer key [key] and arbitrary-precision integer value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: Long,
        value: BigInteger,
    ): Unit = entry(key, value)

    /** Writes a map entry with signed 64-bit integer key [key] and UTF-8 text value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: Long,
        value: String,
    ): Unit = writeEntryWithLongKey(key) { valueWriter.text(value) }

    /** Writes a map entry with signed 64-bit integer key [key] and UTF-8 text value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: Long,
        value: String,
    ): Unit = entry(key, value)

    /** Writes a map entry with signed 64-bit integer key [key] and byte string value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: Long,
        value: ByteArray,
    ): Unit = writeEntryWithLongKey(key) { valueWriter.bytes(value) }

    /** Writes a map entry with signed 64-bit integer key [key] and byte string value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: Long,
        value: ByteArray,
    ): Unit = entry(key, value)

    /** Writes a map entry with signed 64-bit integer key [key] and Tag `0` RFC 3339 timestamp value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: Long,
        value: Instant,
    ): Unit = writeEntryWithLongKey(key) { valueWriter.item(CborDateTime.encodeStandardDateTime(value)) }

    /** Writes a map entry with signed 64-bit integer key [key] and Tag `0` RFC 3339 timestamp value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: Long,
        value: Instant,
    ): Unit = entry(key, value)

    /** Writes a map entry with signed 64-bit integer key [key] and Tag `32` URI value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: Long,
        value: URI,
    ): Unit = writeEntryWithLongKey(key) { valueWriter.item(CborUri.encode(value)) }

    /** Writes a map entry with signed 64-bit integer key [key] and Tag `32` URI value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: Long,
        value: URI,
    ): Unit = entry(key, value)

    /** Writes a map entry with signed 64-bit integer key [key] and Tag `30` rational value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: Long,
        value: CborRational,
    ): Unit =
        writeEntryWithLongKey(key) {
            valueWriter.tag(CborTag.RATIONAL) {
                array(2) {
                    int(value.numerator)
                    int(value.denominator)
                }
            }
        }

    /** Writes a map entry with signed 64-bit integer key [key] and Tag `30` rational value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: Long,
        value: CborRational,
    ): Unit = entry(key, value)

    /** Writes a map entry with signed 64-bit integer key [key] and CBOR `null`. */
    @Throws(CborException::class)
    public fun putNull(key: Long): Unit = writeEntryWithLongKey(key) { valueWriter.nullValue() }

    /** Writes a map entry with signed 64-bit integer key [key] and CBOR `undefined`. */
    @Throws(CborException::class)
    public fun putUndefined(key: Long): Unit = writeEntryWithLongKey(key) { valueWriter.undefinedValue() }

    /** Writes a map entry with signed 64-bit integer key [key] and a streamed CBOR array built by [block]. */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putArray(
        key: Long,
        chunked: Boolean = false,
        block: CborStreamWriter.() -> Unit,
    ): Unit = writeEntryWithLongKey(key) { valueWriter.array(chunked = chunked, block = block) }

    /** Writes a map entry with signed 64-bit integer key [key] and a definite-length streamed CBOR array of [size] elements. */
    @Throws(CborException::class)
    public fun putArray(
        key: Long,
        size: Int,
        block: CborStreamWriter.() -> Unit,
    ): Unit = writeEntryWithLongKey(key) { valueWriter.array(size = size, block = block) }

    /** Writes a map entry with signed 64-bit integer key [key] and a definite-length streamed CBOR array of [size] elements. */
    @Throws(CborException::class)
    public fun putArray(
        key: Long,
        size: Long,
        block: CborStreamWriter.() -> Unit,
    ): Unit = writeEntryWithLongKey(key) { valueWriter.array(size = size, block = block) }

    /** Writes a map entry with signed 64-bit integer key [key] and a streamed CBOR map built by [block]. */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putMap(
        key: Long,
        chunked: Boolean = false,
        block: CborStreamMapWriter.() -> Unit,
    ): Unit = writeEntryWithLongKey(key) { valueWriter.map(chunked = chunked, block = block) }

    /** Writes a map entry with signed 64-bit integer key [key] and a definite-length streamed CBOR map of [size] entries. */
    @Throws(CborException::class)
    public fun putMap(
        key: Long,
        size: Int,
        block: CborStreamMapWriter.() -> Unit,
    ): Unit = writeEntryWithLongKey(key) { valueWriter.map(size = size, block = block) }

    /** Writes a map entry with signed 64-bit integer key [key] and a definite-length streamed CBOR map of [size] entries. */
    @Throws(CborException::class)
    public fun putMap(
        key: Long,
        size: Long,
        block: CborStreamMapWriter.() -> Unit,
    ): Unit = writeEntryWithLongKey(key) { valueWriter.map(size = size, block = block) }

    /** Writes a map entry with signed 64-bit integer key [key] and a streamed tagged CBOR value under non-negative [tagNumber]. */
    @Throws(CborException::class)
    public fun putTag(
        key: Long,
        tagNumber: Long,
        block: CborStreamWriter.() -> Unit,
    ): Unit = writeEntryWithLongKey(key) { valueWriter.tag(tagNumber = tagNumber, block = block) }

    /** Writes a map entry with signed 64-bit integer key [key] and a streamed tagged CBOR value under unsigned 64-bit [tagNumber]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun putTag(
        key: Long,
        tagNumber: ULong,
        block: CborStreamWriter.() -> Unit,
    ): Unit = writeEntryWithLongKey(key) { valueWriter.tag(tagNumber = tagNumber, block = block) }

    // =========================================================================
    // UInt keys: entry / put / putNull / putUndefined / putArray / putMap / putTag
    // =========================================================================

    /** Writes a map entry with unsigned 32-bit integer key [key] and a single value emitted by [valueBlock]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: UInt,
        valueBlock: CborStreamWriter.() -> Unit,
    ): Unit =
        writeEntryWithUnsignedKey(key.toULong()) {
            writeSingleValueBlock("$key", valueBlock)
        }

    /** Writes a map entry with unsigned 32-bit integer key [key] and [value] (mapping `null` to CBOR `null`). */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: UInt,
        value: CborDataItem?,
    ): Unit =
        writeEntryWithUnsignedKey(key.toULong()) {
            if (value == null) valueWriter.nullValue() else valueWriter.item(value)
        }

    /** Writes a map entry with unsigned 32-bit integer key [key] and [value] (mapping `null` to CBOR `null`). */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: UInt,
        value: CborDataItem?,
    ): Unit = entry(key, value)

    /** Writes a map entry with unsigned 32-bit integer key [key] and boolean value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: UInt,
        value: Boolean,
    ): Unit = writeEntryWithUnsignedKey(key.toULong()) { valueWriter.bool(value) }

    /** Writes a map entry with unsigned 32-bit integer key [key] and boolean value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: UInt,
        value: Boolean,
    ): Unit = entry(key, value)

    /** Writes a map entry with unsigned 32-bit integer key [key] and signed 8-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: UInt,
        value: Byte,
    ): Unit = writeEntryWithUnsignedKey(key.toULong()) { valueWriter.int(value) }

    /** Writes a map entry with unsigned 32-bit integer key [key] and signed 8-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: UInt,
        value: Byte,
    ): Unit = entry(key, value)

    /** Writes a map entry with unsigned 32-bit integer key [key] and signed 16-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: UInt,
        value: Short,
    ): Unit = writeEntryWithUnsignedKey(key.toULong()) { valueWriter.int(value) }

    /** Writes a map entry with unsigned 32-bit integer key [key] and signed 16-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: UInt,
        value: Short,
    ): Unit = entry(key, value)

    /** Writes a map entry with unsigned 32-bit integer key [key] and signed 32-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: UInt,
        value: Int,
    ): Unit = writeEntryWithUnsignedKey(key.toULong()) { valueWriter.int(value) }

    /** Writes a map entry with unsigned 32-bit integer key [key] and signed 32-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: UInt,
        value: Int,
    ): Unit = entry(key, value)

    /** Writes a map entry with unsigned 32-bit integer key [key] and signed 64-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: UInt,
        value: Long,
    ): Unit = writeEntryWithUnsignedKey(key.toULong()) { valueWriter.int(value) }

    /** Writes a map entry with unsigned 32-bit integer key [key] and signed 64-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: UInt,
        value: Long,
    ): Unit = entry(key, value)

    /** Writes a map entry with unsigned 32-bit integer key [key] and unsigned 8-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: UInt,
        value: UByte,
    ): Unit = writeEntryWithUnsignedKey(key.toULong()) { valueWriter.uint(value) }

    /** Writes a map entry with unsigned 32-bit integer key [key] and unsigned 8-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: UInt,
        value: UByte,
    ): Unit = entry(key, value)

    /** Writes a map entry with unsigned 32-bit integer key [key] and unsigned 16-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: UInt,
        value: UShort,
    ): Unit = writeEntryWithUnsignedKey(key.toULong()) { valueWriter.uint(value) }

    /** Writes a map entry with unsigned 32-bit integer key [key] and unsigned 16-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: UInt,
        value: UShort,
    ): Unit = entry(key, value)

    /** Writes a map entry with unsigned 32-bit integer key [key] and unsigned 32-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: UInt,
        value: UInt,
    ): Unit = writeEntryWithUnsignedKey(key.toULong()) { valueWriter.uint(value) }

    /** Writes a map entry with unsigned 32-bit integer key [key] and unsigned 32-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: UInt,
        value: UInt,
    ): Unit = entry(key, value)

    /** Writes a map entry with unsigned 32-bit integer key [key] and unsigned 64-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: UInt,
        value: ULong,
    ): Unit = writeEntryWithUnsignedKey(key.toULong()) { valueWriter.uint(value) }

    /** Writes a map entry with unsigned 32-bit integer key [key] and unsigned 64-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: UInt,
        value: ULong,
    ): Unit = entry(key, value)

    /** Writes a map entry with unsigned 32-bit integer key [key] and 32-bit floating-point value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: UInt,
        value: Float,
    ): Unit = writeEntryWithUnsignedKey(key.toULong()) { valueWriter.float(value) }

    /** Writes a map entry with unsigned 32-bit integer key [key] and 32-bit floating-point value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: UInt,
        value: Float,
    ): Unit = entry(key, value)

    /** Writes a map entry with unsigned 32-bit integer key [key] and 64-bit floating-point value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: UInt,
        value: Double,
    ): Unit = writeEntryWithUnsignedKey(key.toULong()) { valueWriter.float(value) }

    /** Writes a map entry with unsigned 32-bit integer key [key] and 64-bit floating-point value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: UInt,
        value: Double,
    ): Unit = entry(key, value)

    /** Writes a map entry with unsigned 32-bit integer key [key] and arbitrary-precision integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: UInt,
        value: BigInteger,
    ): Unit = writeEntryWithUnsignedKey(key.toULong()) { valueWriter.int(value) }

    /** Writes a map entry with unsigned 32-bit integer key [key] and arbitrary-precision integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: UInt,
        value: BigInteger,
    ): Unit = entry(key, value)

    /** Writes a map entry with unsigned 32-bit integer key [key] and UTF-8 text value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: UInt,
        value: String,
    ): Unit = writeEntryWithUnsignedKey(key.toULong()) { valueWriter.text(value) }

    /** Writes a map entry with unsigned 32-bit integer key [key] and UTF-8 text value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: UInt,
        value: String,
    ): Unit = entry(key, value)

    /** Writes a map entry with unsigned 32-bit integer key [key] and byte string value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: UInt,
        value: ByteArray,
    ): Unit = writeEntryWithUnsignedKey(key.toULong()) { valueWriter.bytes(value) }

    /** Writes a map entry with unsigned 32-bit integer key [key] and byte string value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: UInt,
        value: ByteArray,
    ): Unit = entry(key, value)

    /** Writes a map entry with unsigned 32-bit integer key [key] and Tag `0` RFC 3339 timestamp value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: UInt,
        value: Instant,
    ): Unit = writeEntryWithUnsignedKey(key.toULong()) { valueWriter.item(CborDateTime.encodeStandardDateTime(value)) }

    /** Writes a map entry with unsigned 32-bit integer key [key] and Tag `0` RFC 3339 timestamp value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: UInt,
        value: Instant,
    ): Unit = entry(key, value)

    /** Writes a map entry with unsigned 32-bit integer key [key] and Tag `32` URI value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: UInt,
        value: URI,
    ): Unit = writeEntryWithUnsignedKey(key.toULong()) { valueWriter.item(CborUri.encode(value)) }

    /** Writes a map entry with unsigned 32-bit integer key [key] and Tag `32` URI value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: UInt,
        value: URI,
    ): Unit = entry(key, value)

    /** Writes a map entry with unsigned 32-bit integer key [key] and Tag `30` rational value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: UInt,
        value: CborRational,
    ): Unit =
        writeEntryWithUnsignedKey(key.toULong()) {
            valueWriter.tag(CborTag.RATIONAL) {
                array(2) {
                    int(value.numerator)
                    int(value.denominator)
                }
            }
        }

    /** Writes a map entry with unsigned 32-bit integer key [key] and Tag `30` rational value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: UInt,
        value: CborRational,
    ): Unit = entry(key, value)

    /** Writes a map entry with unsigned 32-bit integer key [key] and CBOR `null`. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun putNull(key: UInt): Unit = writeEntryWithUnsignedKey(key.toULong()) { valueWriter.nullValue() }

    /** Writes a map entry with unsigned 32-bit integer key [key] and CBOR `undefined`. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun putUndefined(key: UInt): Unit = writeEntryWithUnsignedKey(key.toULong()) { valueWriter.undefinedValue() }

    /** Writes a map entry with unsigned 32-bit integer key [key] and a streamed CBOR array built by [block]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun putArray(
        key: UInt,
        chunked: Boolean = false,
        block: CborStreamWriter.() -> Unit,
    ): Unit = writeEntryWithUnsignedKey(key.toULong()) { valueWriter.array(chunked = chunked, block = block) }

    /** Writes a map entry with unsigned 32-bit integer key [key] and a definite-length streamed CBOR array of [size] elements. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun putArray(
        key: UInt,
        size: Int,
        block: CborStreamWriter.() -> Unit,
    ): Unit = writeEntryWithUnsignedKey(key.toULong()) { valueWriter.array(size = size, block = block) }

    /** Writes a map entry with unsigned 32-bit integer key [key] and a definite-length streamed CBOR array of [size] elements. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun putArray(
        key: UInt,
        size: Long,
        block: CborStreamWriter.() -> Unit,
    ): Unit = writeEntryWithUnsignedKey(key.toULong()) { valueWriter.array(size = size, block = block) }

    /** Writes a map entry with unsigned 32-bit integer key [key] and a streamed CBOR map built by [block]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun putMap(
        key: UInt,
        chunked: Boolean = false,
        block: CborStreamMapWriter.() -> Unit,
    ): Unit = writeEntryWithUnsignedKey(key.toULong()) { valueWriter.map(chunked = chunked, block = block) }

    /** Writes a map entry with unsigned 32-bit integer key [key] and a definite-length streamed CBOR map of [size] entries. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun putMap(
        key: UInt,
        size: Int,
        block: CborStreamMapWriter.() -> Unit,
    ): Unit = writeEntryWithUnsignedKey(key.toULong()) { valueWriter.map(size = size, block = block) }

    /** Writes a map entry with unsigned 32-bit integer key [key] and a definite-length streamed CBOR map of [size] entries. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun putMap(
        key: UInt,
        size: Long,
        block: CborStreamMapWriter.() -> Unit,
    ): Unit = writeEntryWithUnsignedKey(key.toULong()) { valueWriter.map(size = size, block = block) }

    /** Writes a map entry with unsigned 32-bit integer key [key] and a streamed tagged CBOR value under non-negative [tagNumber]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun putTag(
        key: UInt,
        tagNumber: Long,
        block: CborStreamWriter.() -> Unit,
    ): Unit = writeEntryWithUnsignedKey(key.toULong()) { valueWriter.tag(tagNumber = tagNumber, block = block) }

    /** Writes a map entry with unsigned 32-bit integer key [key] and a streamed tagged CBOR value under unsigned 64-bit [tagNumber]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun putTag(
        key: UInt,
        tagNumber: ULong,
        block: CborStreamWriter.() -> Unit,
    ): Unit = writeEntryWithUnsignedKey(key.toULong()) { valueWriter.tag(tagNumber = tagNumber, block = block) }

    // =========================================================================
    // ULong keys: entry / put / putNull / putUndefined / putArray / putMap / putTag
    // =========================================================================

    /** Writes a map entry with unsigned 64-bit integer key [key] and a single value emitted by [valueBlock]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: ULong,
        valueBlock: CborStreamWriter.() -> Unit,
    ): Unit =
        writeEntryWithUnsignedKey(key) {
            writeSingleValueBlock("$key", valueBlock)
        }

    /** Writes a map entry with unsigned 64-bit integer key [key] and [value] (mapping `null` to CBOR `null`). */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: ULong,
        value: CborDataItem?,
    ): Unit =
        writeEntryWithUnsignedKey(key) {
            if (value == null) valueWriter.nullValue() else valueWriter.item(value)
        }

    /** Writes a map entry with unsigned 64-bit integer key [key] and [value] (mapping `null` to CBOR `null`). */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: ULong,
        value: CborDataItem?,
    ): Unit = entry(key, value)

    /** Writes a map entry with unsigned 64-bit integer key [key] and boolean value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: ULong,
        value: Boolean,
    ): Unit = writeEntryWithUnsignedKey(key) { valueWriter.bool(value) }

    /** Writes a map entry with unsigned 64-bit integer key [key] and boolean value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: ULong,
        value: Boolean,
    ): Unit = entry(key, value)

    /** Writes a map entry with unsigned 64-bit integer key [key] and signed 8-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: ULong,
        value: Byte,
    ): Unit = writeEntryWithUnsignedKey(key) { valueWriter.int(value) }

    /** Writes a map entry with unsigned 64-bit integer key [key] and signed 8-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: ULong,
        value: Byte,
    ): Unit = entry(key, value)

    /** Writes a map entry with unsigned 64-bit integer key [key] and signed 16-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: ULong,
        value: Short,
    ): Unit = writeEntryWithUnsignedKey(key) { valueWriter.int(value) }

    /** Writes a map entry with unsigned 64-bit integer key [key] and signed 16-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: ULong,
        value: Short,
    ): Unit = entry(key, value)

    /** Writes a map entry with unsigned 64-bit integer key [key] and signed 32-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: ULong,
        value: Int,
    ): Unit = writeEntryWithUnsignedKey(key) { valueWriter.int(value) }

    /** Writes a map entry with unsigned 64-bit integer key [key] and signed 32-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: ULong,
        value: Int,
    ): Unit = entry(key, value)

    /** Writes a map entry with unsigned 64-bit integer key [key] and signed 64-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: ULong,
        value: Long,
    ): Unit = writeEntryWithUnsignedKey(key) { valueWriter.int(value) }

    /** Writes a map entry with unsigned 64-bit integer key [key] and signed 64-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: ULong,
        value: Long,
    ): Unit = entry(key, value)

    /** Writes a map entry with unsigned 64-bit integer key [key] and unsigned 8-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: ULong,
        value: UByte,
    ): Unit = writeEntryWithUnsignedKey(key) { valueWriter.uint(value) }

    /** Writes a map entry with unsigned 64-bit integer key [key] and unsigned 8-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: ULong,
        value: UByte,
    ): Unit = entry(key, value)

    /** Writes a map entry with unsigned 64-bit integer key [key] and unsigned 16-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: ULong,
        value: UShort,
    ): Unit = writeEntryWithUnsignedKey(key) { valueWriter.uint(value) }

    /** Writes a map entry with unsigned 64-bit integer key [key] and unsigned 16-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: ULong,
        value: UShort,
    ): Unit = entry(key, value)

    /** Writes a map entry with unsigned 64-bit integer key [key] and unsigned 32-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: ULong,
        value: UInt,
    ): Unit = writeEntryWithUnsignedKey(key) { valueWriter.uint(value) }

    /** Writes a map entry with unsigned 64-bit integer key [key] and unsigned 32-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: ULong,
        value: UInt,
    ): Unit = entry(key, value)

    /** Writes a map entry with unsigned 64-bit integer key [key] and unsigned 64-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: ULong,
        value: ULong,
    ): Unit = writeEntryWithUnsignedKey(key) { valueWriter.uint(value) }

    /** Writes a map entry with unsigned 64-bit integer key [key] and unsigned 64-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: ULong,
        value: ULong,
    ): Unit = entry(key, value)

    /** Writes a map entry with unsigned 64-bit integer key [key] and 32-bit floating-point value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: ULong,
        value: Float,
    ): Unit = writeEntryWithUnsignedKey(key) { valueWriter.float(value) }

    /** Writes a map entry with unsigned 64-bit integer key [key] and 32-bit floating-point value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: ULong,
        value: Float,
    ): Unit = entry(key, value)

    /** Writes a map entry with unsigned 64-bit integer key [key] and 64-bit floating-point value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: ULong,
        value: Double,
    ): Unit = writeEntryWithUnsignedKey(key) { valueWriter.float(value) }

    /** Writes a map entry with unsigned 64-bit integer key [key] and 64-bit floating-point value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: ULong,
        value: Double,
    ): Unit = entry(key, value)

    /** Writes a map entry with unsigned 64-bit integer key [key] and arbitrary-precision integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: ULong,
        value: BigInteger,
    ): Unit = writeEntryWithUnsignedKey(key) { valueWriter.int(value) }

    /** Writes a map entry with unsigned 64-bit integer key [key] and arbitrary-precision integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: ULong,
        value: BigInteger,
    ): Unit = entry(key, value)

    /** Writes a map entry with unsigned 64-bit integer key [key] and UTF-8 text value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: ULong,
        value: String,
    ): Unit = writeEntryWithUnsignedKey(key) { valueWriter.text(value) }

    /** Writes a map entry with unsigned 64-bit integer key [key] and UTF-8 text value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: ULong,
        value: String,
    ): Unit = entry(key, value)

    /** Writes a map entry with unsigned 64-bit integer key [key] and byte string value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: ULong,
        value: ByteArray,
    ): Unit = writeEntryWithUnsignedKey(key) { valueWriter.bytes(value) }

    /** Writes a map entry with unsigned 64-bit integer key [key] and byte string value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: ULong,
        value: ByteArray,
    ): Unit = entry(key, value)

    /** Writes a map entry with unsigned 64-bit integer key [key] and Tag `0` RFC 3339 timestamp value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: ULong,
        value: Instant,
    ): Unit = writeEntryWithUnsignedKey(key) { valueWriter.item(CborDateTime.encodeStandardDateTime(value)) }

    /** Writes a map entry with unsigned 64-bit integer key [key] and Tag `0` RFC 3339 timestamp value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: ULong,
        value: Instant,
    ): Unit = entry(key, value)

    /** Writes a map entry with unsigned 64-bit integer key [key] and Tag `32` URI value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: ULong,
        value: URI,
    ): Unit = writeEntryWithUnsignedKey(key) { valueWriter.item(CborUri.encode(value)) }

    /** Writes a map entry with unsigned 64-bit integer key [key] and Tag `32` URI value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: ULong,
        value: URI,
    ): Unit = entry(key, value)

    /** Writes a map entry with unsigned 64-bit integer key [key] and Tag `30` rational value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: ULong,
        value: CborRational,
    ): Unit =
        writeEntryWithUnsignedKey(key) {
            valueWriter.tag(CborTag.RATIONAL) {
                array(2) {
                    int(value.numerator)
                    int(value.denominator)
                }
            }
        }

    /** Writes a map entry with unsigned 64-bit integer key [key] and Tag `30` rational value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: ULong,
        value: CborRational,
    ): Unit = entry(key, value)

    /** Writes a map entry with unsigned 64-bit integer key [key] and CBOR `null`. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun putNull(key: ULong): Unit = writeEntryWithUnsignedKey(key) { valueWriter.nullValue() }

    /** Writes a map entry with unsigned 64-bit integer key [key] and CBOR `undefined`. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun putUndefined(key: ULong): Unit = writeEntryWithUnsignedKey(key) { valueWriter.undefinedValue() }

    /** Writes a map entry with unsigned 64-bit integer key [key] and a streamed CBOR array built by [block]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun putArray(
        key: ULong,
        chunked: Boolean = false,
        block: CborStreamWriter.() -> Unit,
    ): Unit = writeEntryWithUnsignedKey(key) { valueWriter.array(chunked = chunked, block = block) }

    /** Writes a map entry with unsigned 64-bit integer key [key] and a definite-length streamed CBOR array of [size] elements. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun putArray(
        key: ULong,
        size: Int,
        block: CborStreamWriter.() -> Unit,
    ): Unit = writeEntryWithUnsignedKey(key) { valueWriter.array(size = size, block = block) }

    /** Writes a map entry with unsigned 64-bit integer key [key] and a definite-length streamed CBOR array of [size] elements. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun putArray(
        key: ULong,
        size: Long,
        block: CborStreamWriter.() -> Unit,
    ): Unit = writeEntryWithUnsignedKey(key) { valueWriter.array(size = size, block = block) }

    /** Writes a map entry with unsigned 64-bit integer key [key] and a streamed CBOR map built by [block]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun putMap(
        key: ULong,
        chunked: Boolean = false,
        block: CborStreamMapWriter.() -> Unit,
    ): Unit = writeEntryWithUnsignedKey(key) { valueWriter.map(chunked = chunked, block = block) }

    /** Writes a map entry with unsigned 64-bit integer key [key] and a definite-length streamed CBOR map of [size] entries. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun putMap(
        key: ULong,
        size: Int,
        block: CborStreamMapWriter.() -> Unit,
    ): Unit = writeEntryWithUnsignedKey(key) { valueWriter.map(size = size, block = block) }

    /** Writes a map entry with unsigned 64-bit integer key [key] and a definite-length streamed CBOR map of [size] entries. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun putMap(
        key: ULong,
        size: Long,
        block: CborStreamMapWriter.() -> Unit,
    ): Unit = writeEntryWithUnsignedKey(key) { valueWriter.map(size = size, block = block) }

    /** Writes a map entry with unsigned 64-bit integer key [key] and a streamed tagged CBOR value under non-negative [tagNumber]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun putTag(
        key: ULong,
        tagNumber: Long,
        block: CborStreamWriter.() -> Unit,
    ): Unit = writeEntryWithUnsignedKey(key) { valueWriter.tag(tagNumber = tagNumber, block = block) }

    /** Writes a map entry with unsigned 64-bit integer key [key] and a streamed tagged CBOR value under unsigned 64-bit [tagNumber]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun putTag(
        key: ULong,
        tagNumber: ULong,
        block: CborStreamWriter.() -> Unit,
    ): Unit = writeEntryWithUnsignedKey(key) { valueWriter.tag(tagNumber = tagNumber, block = block) }

    // =========================================================================
    // CborDataItem keys: entry / put / putNull / putUndefined / putArray / putMap / putTag
    // =========================================================================

    /** Writes a map entry with [CborDataItem] key [key] and a single value emitted by [valueBlock]. */
    @Throws(CborException::class)
    public fun entry(
        key: CborDataItem,
        valueBlock: CborStreamWriter.() -> Unit,
    ): Unit =
        writeEntryWithItemKey(key) {
            writeSingleValueBlock("$key", valueBlock)
        }

    /** Writes a map entry with [CborDataItem] key [key] and [value] (mapping `null` to CBOR `null`). */
    @Throws(CborException::class)
    public fun entry(
        key: CborDataItem,
        value: CborDataItem?,
    ): Unit =
        writeEntryWithItemKey(key) {
            if (value == null) valueWriter.nullValue() else valueWriter.item(value)
        }

    /** Writes a map entry with [CborDataItem] key [key] and [value] (mapping `null` to CBOR `null`). */
    @Throws(CborException::class)
    public fun put(
        key: CborDataItem,
        value: CborDataItem?,
    ): Unit = entry(key, value)

    /** Writes a map entry with [CborDataItem] key [key] and boolean value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: CborDataItem,
        value: Boolean,
    ): Unit = writeEntryWithItemKey(key) { valueWriter.bool(value) }

    /** Writes a map entry with [CborDataItem] key [key] and boolean value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: CborDataItem,
        value: Boolean,
    ): Unit = entry(key, value)

    /** Writes a map entry with [CborDataItem] key [key] and signed 8-bit integer value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: CborDataItem,
        value: Byte,
    ): Unit = writeEntryWithItemKey(key) { valueWriter.int(value) }

    /** Writes a map entry with [CborDataItem] key [key] and signed 8-bit integer value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: CborDataItem,
        value: Byte,
    ): Unit = entry(key, value)

    /** Writes a map entry with [CborDataItem] key [key] and signed 16-bit integer value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: CborDataItem,
        value: Short,
    ): Unit = writeEntryWithItemKey(key) { valueWriter.int(value) }

    /** Writes a map entry with [CborDataItem] key [key] and signed 16-bit integer value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: CborDataItem,
        value: Short,
    ): Unit = entry(key, value)

    /** Writes a map entry with [CborDataItem] key [key] and signed 32-bit integer value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: CborDataItem,
        value: Int,
    ): Unit = writeEntryWithItemKey(key) { valueWriter.int(value) }

    /** Writes a map entry with [CborDataItem] key [key] and signed 32-bit integer value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: CborDataItem,
        value: Int,
    ): Unit = entry(key, value)

    /** Writes a map entry with [CborDataItem] key [key] and signed 64-bit integer value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: CborDataItem,
        value: Long,
    ): Unit = writeEntryWithItemKey(key) { valueWriter.int(value) }

    /** Writes a map entry with [CborDataItem] key [key] and signed 64-bit integer value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: CborDataItem,
        value: Long,
    ): Unit = entry(key, value)

    /** Writes a map entry with [CborDataItem] key [key] and unsigned 8-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: CborDataItem,
        value: UByte,
    ): Unit = writeEntryWithItemKey(key) { valueWriter.uint(value) }

    /** Writes a map entry with [CborDataItem] key [key] and unsigned 8-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: CborDataItem,
        value: UByte,
    ): Unit = entry(key, value)

    /** Writes a map entry with [CborDataItem] key [key] and unsigned 16-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: CborDataItem,
        value: UShort,
    ): Unit = writeEntryWithItemKey(key) { valueWriter.uint(value) }

    /** Writes a map entry with [CborDataItem] key [key] and unsigned 16-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: CborDataItem,
        value: UShort,
    ): Unit = entry(key, value)

    /** Writes a map entry with [CborDataItem] key [key] and unsigned 32-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: CborDataItem,
        value: UInt,
    ): Unit = writeEntryWithItemKey(key) { valueWriter.uint(value) }

    /** Writes a map entry with [CborDataItem] key [key] and unsigned 32-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: CborDataItem,
        value: UInt,
    ): Unit = entry(key, value)

    /** Writes a map entry with [CborDataItem] key [key] and unsigned 64-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun entry(
        key: CborDataItem,
        value: ULong,
    ): Unit = writeEntryWithItemKey(key) { valueWriter.uint(value) }

    /** Writes a map entry with [CborDataItem] key [key] and unsigned 64-bit integer value [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun put(
        key: CborDataItem,
        value: ULong,
    ): Unit = entry(key, value)

    /** Writes a map entry with [CborDataItem] key [key] and 32-bit floating-point value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: CborDataItem,
        value: Float,
    ): Unit = writeEntryWithItemKey(key) { valueWriter.float(value) }

    /** Writes a map entry with [CborDataItem] key [key] and 32-bit floating-point value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: CborDataItem,
        value: Float,
    ): Unit = entry(key, value)

    /** Writes a map entry with [CborDataItem] key [key] and 64-bit floating-point value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: CborDataItem,
        value: Double,
    ): Unit = writeEntryWithItemKey(key) { valueWriter.float(value) }

    /** Writes a map entry with [CborDataItem] key [key] and 64-bit floating-point value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: CborDataItem,
        value: Double,
    ): Unit = entry(key, value)

    /** Writes a map entry with [CborDataItem] key [key] and arbitrary-precision integer value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: CborDataItem,
        value: BigInteger,
    ): Unit = writeEntryWithItemKey(key) { valueWriter.int(value) }

    /** Writes a map entry with [CborDataItem] key [key] and arbitrary-precision integer value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: CborDataItem,
        value: BigInteger,
    ): Unit = entry(key, value)

    /** Writes a map entry with [CborDataItem] key [key] and UTF-8 text value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: CborDataItem,
        value: String,
    ): Unit = writeEntryWithItemKey(key) { valueWriter.text(value) }

    /** Writes a map entry with [CborDataItem] key [key] and UTF-8 text value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: CborDataItem,
        value: String,
    ): Unit = entry(key, value)

    /** Writes a map entry with [CborDataItem] key [key] and byte string value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: CborDataItem,
        value: ByteArray,
    ): Unit = writeEntryWithItemKey(key) { valueWriter.bytes(value) }

    /** Writes a map entry with [CborDataItem] key [key] and byte string value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: CborDataItem,
        value: ByteArray,
    ): Unit = entry(key, value)

    /** Writes a map entry with [CborDataItem] key [key] and Tag `0` RFC 3339 timestamp value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: CborDataItem,
        value: Instant,
    ): Unit = writeEntryWithItemKey(key) { valueWriter.item(CborDateTime.encodeStandardDateTime(value)) }

    /** Writes a map entry with [CborDataItem] key [key] and Tag `0` RFC 3339 timestamp value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: CborDataItem,
        value: Instant,
    ): Unit = entry(key, value)

    /** Writes a map entry with [CborDataItem] key [key] and Tag `32` URI value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: CborDataItem,
        value: URI,
    ): Unit = writeEntryWithItemKey(key) { valueWriter.item(CborUri.encode(value)) }

    /** Writes a map entry with [CborDataItem] key [key] and Tag `32` URI value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: CborDataItem,
        value: URI,
    ): Unit = entry(key, value)

    /** Writes a map entry with [CborDataItem] key [key] and Tag `30` rational value [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: CborDataItem,
        value: CborRational,
    ): Unit =
        writeEntryWithItemKey(key) {
            valueWriter.tag(CborTag.RATIONAL) {
                array(2) {
                    int(value.numerator)
                    int(value.denominator)
                }
            }
        }

    /** Writes a map entry with [CborDataItem] key [key] and Tag `30` rational value [value]. */
    @Throws(CborException::class)
    public fun put(
        key: CborDataItem,
        value: CborRational,
    ): Unit = entry(key, value)

    /** Writes a map entry with [CborDataItem] key [key] and CBOR `null`. */
    @Throws(CborException::class)
    public fun putNull(key: CborDataItem): Unit = writeEntryWithItemKey(key) { valueWriter.nullValue() }

    /** Writes a map entry with [CborDataItem] key [key] and CBOR `undefined`. */
    @Throws(CborException::class)
    public fun putUndefined(key: CborDataItem): Unit = writeEntryWithItemKey(key) { valueWriter.undefinedValue() }

    /** Writes a map entry with [CborDataItem] key [key] and a streamed CBOR array built by [block]. */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putArray(
        key: CborDataItem,
        chunked: Boolean = false,
        block: CborStreamWriter.() -> Unit,
    ): Unit = writeEntryWithItemKey(key) { valueWriter.array(chunked = chunked, block = block) }

    /** Writes a map entry with [CborDataItem] key [key] and a definite-length streamed CBOR array of [size] elements. */
    @Throws(CborException::class)
    public fun putArray(
        key: CborDataItem,
        size: Int,
        block: CborStreamWriter.() -> Unit,
    ): Unit = writeEntryWithItemKey(key) { valueWriter.array(size = size, block = block) }

    /** Writes a map entry with [CborDataItem] key [key] and a definite-length streamed CBOR array of [size] elements. */
    @Throws(CborException::class)
    public fun putArray(
        key: CborDataItem,
        size: Long,
        block: CborStreamWriter.() -> Unit,
    ): Unit = writeEntryWithItemKey(key) { valueWriter.array(size = size, block = block) }

    /** Writes a map entry with [CborDataItem] key [key] and a streamed CBOR map built by [block]. */
    @JvmOverloads
    @Throws(CborException::class)
    public fun putMap(
        key: CborDataItem,
        chunked: Boolean = false,
        block: CborStreamMapWriter.() -> Unit,
    ): Unit = writeEntryWithItemKey(key) { valueWriter.map(chunked = chunked, block = block) }

    /** Writes a map entry with [CborDataItem] key [key] and a definite-length streamed CBOR map of [size] entries. */
    @Throws(CborException::class)
    public fun putMap(
        key: CborDataItem,
        size: Int,
        block: CborStreamMapWriter.() -> Unit,
    ): Unit = writeEntryWithItemKey(key) { valueWriter.map(size = size, block = block) }

    /** Writes a map entry with [CborDataItem] key [key] and a definite-length streamed CBOR map of [size] entries. */
    @Throws(CborException::class)
    public fun putMap(
        key: CborDataItem,
        size: Long,
        block: CborStreamMapWriter.() -> Unit,
    ): Unit = writeEntryWithItemKey(key) { valueWriter.map(size = size, block = block) }

    /** Writes a map entry with [CborDataItem] key [key] and a streamed tagged CBOR value under non-negative [tagNumber]. */
    @Throws(CborException::class)
    public fun putTag(
        key: CborDataItem,
        tagNumber: Long,
        block: CborStreamWriter.() -> Unit,
    ): Unit = writeEntryWithItemKey(key) { valueWriter.tag(tagNumber = tagNumber, block = block) }

    /** Writes a map entry with [CborDataItem] key [key] and a streamed tagged CBOR value under unsigned 64-bit [tagNumber]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun putTag(
        key: CborDataItem,
        tagNumber: ULong,
        block: CborStreamWriter.() -> Unit,
    ): Unit = writeEntryWithItemKey(key) { valueWriter.tag(tagNumber = tagNumber, block = block) }

    /**
     * Disallows infix `to` inside [CborStreamMapWriter] so stray `key to value` statements fail compilation
     * instead of silently creating and discarding `kotlin.Pair` instances.
     *
     * @param K Key type.
     * @param V Value type.
     * @param value Unused right-hand value.
     * @return Never returns.
     */
    @Deprecated(
        message = "Infix 'to' is not supported inside CborStreamMapWriter; use put(key, value), entry(key, value), putArray, putMap, or putTag instead.",
        level = DeprecationLevel.ERROR,
    )
    @JvmSynthetic
    public infix fun <K, V> K.to(value: V): Nothing =
        throw UnsupportedOperationException("Use put(key, value) or entry(key, value) instead of infix 'to'")
}
