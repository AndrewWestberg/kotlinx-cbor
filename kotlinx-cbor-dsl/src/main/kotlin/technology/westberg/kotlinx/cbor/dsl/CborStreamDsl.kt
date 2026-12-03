package technology.westberg.kotlinx.cbor.dsl

import technology.westberg.kotlinx.cbor.CborDecoderConfig
import technology.westberg.kotlinx.cbor.CborEncoderConfig
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.CborGenerator
import technology.westberg.kotlinx.cbor.CborParser
import technology.westberg.kotlinx.cbor.CborTokenType
import technology.westberg.kotlinx.cbor.DuplicateMapKeyPolicy
import technology.westberg.kotlinx.cbor.MapKeyTracking
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.model.CborDataItem
import java.math.BigInteger

private val STAGING_DECODER_CONFIG: CborDecoderConfig =
    CborDecoderConfig(
        duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL,
        mapKeyTracking = MapKeyTracking.NONE,
    )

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
 * Streams CBOR events directly into this writable [LongByteBuffer] at its current `position` via [CborGenerator] without materializing a [CborDataItem] AST.
 *
 * @param config Encoder configuration governing canonicalization, float narrowing, and duplicate map keys.
 * @param block Streaming DSL lambda writing CBOR items onto a [CborStreamWriter].
 * @return This [LongByteBuffer] with its `position` advanced past the written CBOR bytes.
 * @throws CborException If encoding fails or this buffer overflows.
 */
@JvmOverloads
@Throws(CborException::class)
public fun LongByteBuffer.writeCbor(
    config: CborEncoderConfig = CborEncoderConfig.DEFAULT,
    block: CborStreamWriter.() -> Unit,
): LongByteBuffer {
    CborGenerator.toBuffer(buffer = this, config = config).use { gen ->
        CborStreamWriter(gen).block()
    }
    return this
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
    private val onValueWritten: (() -> Unit)? = null,
) {
    /**
     * Streams a CBOR array (definite-length when [chunked] is `false`, or indefinite-length `0x9f ... 0xff` when `true`).
     *
     * When [chunked] is `false`, child events are staged into a compact byte buffer to count top-level elements
     * before writing the definite-length array header; for zero-staging definite-length streaming when the element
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
        if (chunked) {
            generator.writeStartIndefiniteArrayBlocking()
            CborStreamWriter(generator).block()
            generator.writeEndArrayBlocking()
            onValueWritten?.invoke()
            return
        }
        val stagingConfig =
            CborEncoderConfig(
                narrowFloats = generator.config.narrowFloats,
                definiteLengthsOnly = false,
                allowDuplicateMapKeys = true,
            )
        var elementCount = 0L
        val stagedBytes =
            CborGenerator.toByteArray(config = stagingConfig) {
                writeStartIndefiniteArrayBlocking()
                CborStreamWriter(this) { elementCount++ }.block()
                writeEndArrayBlocking()
            }
        generator.writeStartArrayBlocking(elementCount)
        if (elementCount > 0L) {
            CborParser.fromBytes(stagedBytes, config = STAGING_DECODER_CONFIG).use { parser ->
                check(parser.nextTokenBlocking() == CborTokenType.START_ARRAY)
                for (i in 0L until elementCount) {
                    parser.nextTokenBlocking() ?: throw CborException("Truncated staged CBOR array")
                    generator.copyCurrentStructureBlocking(parser)
                }
                check(parser.nextTokenBlocking() == CborTokenType.END_ARRAY)
            }
        }
        generator.writeEndArrayBlocking()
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
        generator.writeStartArrayBlocking(size)
        CborStreamWriter(generator).block()
        generator.writeEndArrayBlocking()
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
        if (chunked) {
            generator.writeStartIndefiniteMapBlocking()
            CborStreamMapWriter(generator).block()
            generator.writeEndMapBlocking()
            onValueWritten?.invoke()
            return
        }
        val stagingConfig =
            CborEncoderConfig(
                narrowFloats = generator.config.narrowFloats,
                definiteLengthsOnly = false,
                allowDuplicateMapKeys = true,
            )
        var entryCount = 0L
        val stagedBytes =
            CborGenerator.toByteArray(config = stagingConfig) {
                writeStartIndefiniteMapBlocking()
                CborStreamMapWriter(this) { entryCount++ }.block()
                writeEndMapBlocking()
            }
        generator.writeStartMapBlocking(entryCount)
        if (entryCount > 0L) {
            CborParser.fromBytes(stagedBytes, config = STAGING_DECODER_CONFIG).use { parser ->
                check(parser.nextTokenBlocking() == CborTokenType.START_MAP)
                for (i in 0L until entryCount) {
                    parser.nextTokenBlocking() ?: throw CborException("Truncated staged CBOR map key")
                    generator.copyCurrentStructureBlocking(parser)
                    parser.nextTokenBlocking() ?: throw CborException("Truncated staged CBOR map value")
                    generator.copyCurrentStructureBlocking(parser)
                }
                check(parser.nextTokenBlocking() == CborTokenType.END_MAP)
            }
        }
        generator.writeEndMapBlocking()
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
        generator.writeStartMapBlocking(size)
        CborStreamMapWriter(generator).block()
        generator.writeEndMapBlocking()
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
        generator.writeTagBlocking(tagNumber.toLong())
        var count = 0
        CborStreamWriter(generator) { count++ }.block()
        if (count != 1) {
            throw CborException("CBOR tag($tagNumber) block must emit exactly 1 enclosed value, but emitted $count")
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
        generator.writeIntBlocking(value.toInt())
        onValueWritten?.invoke()
    }

    /** Writes signed 16-bit integer [value]. */
    @Throws(CborException::class)
    public fun int(value: Short) {
        generator.writeIntBlocking(value.toInt())
        onValueWritten?.invoke()
    }

    /** Writes signed 32-bit integer [value]. */
    @Throws(CborException::class)
    public fun int(value: Int) {
        generator.writeIntBlocking(value)
        onValueWritten?.invoke()
    }

    /** Writes signed 64-bit integer [value]. */
    @Throws(CborException::class)
    public fun int(value: Long) {
        generator.writeLongBlocking(value)
        onValueWritten?.invoke()
    }

    /** Writes arbitrary-precision [value] as a basic integer or Tag `2` / Tag `3` bignum. */
    @Throws(CborException::class)
    public fun int(value: BigInteger) {
        generator.writeBigIntegerBlocking(value)
        onValueWritten?.invoke()
    }

    /** Writes unsigned 8-bit integer [value] as a Major Type 0 unsigned integer. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun uint(value: UByte) {
        generator.writeUnsignedLongBlocking(value.toLong())
        onValueWritten?.invoke()
    }

    /** Writes unsigned 16-bit integer [value] as a Major Type 0 unsigned integer. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun uint(value: UShort) {
        generator.writeUnsignedLongBlocking(value.toLong())
        onValueWritten?.invoke()
    }

    /** Writes unsigned 32-bit integer [value] as a Major Type 0 unsigned integer. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun uint(value: UInt) {
        generator.writeUnsignedLongBlocking(value.toLong())
        onValueWritten?.invoke()
    }

    /** Writes unsigned 64-bit integer [value] as a Major Type 0 unsigned integer. */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun uint(value: ULong) {
        generator.writeUnsignedLongBlocking(value.toLong())
        onValueWritten?.invoke()
    }

    /** Writes raw unsigned 64-bit [unsignedBits] as a Major Type 0 unsigned integer (convenient for Java callers). */
    @Throws(CborException::class)
    public fun uintBits(unsignedBits: Long) {
        generator.writeUnsignedLongBlocking(unsignedBits)
        onValueWritten?.invoke()
    }

    /** Writes UTF-8 text string [value]. */
    @Throws(CborException::class)
    public fun text(value: String) {
        generator.writeTextStringBlocking(value)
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
        generator.writeByteStringBlocking(value, offset, length)
        onValueWritten?.invoke()
    }

    /** Writes boolean simple value [value]. */
    @Throws(CborException::class)
    public fun bool(value: Boolean) {
        generator.writeBooleanBlocking(value)
        onValueWritten?.invoke()
    }

    /** Writes CBOR `null` (`0xf6`). */
    @Throws(CborException::class)
    public fun nullValue() {
        generator.writeNullBlocking()
        onValueWritten?.invoke()
    }

    /** Writes CBOR `undefined` (`0xf7`). */
    @Throws(CborException::class)
    public fun undefinedValue() {
        generator.writeUndefinedBlocking()
        onValueWritten?.invoke()
    }

    /** Writes 32-bit IEEE 754 floating-point [value] (narrowed to binary16 if lossless and enabled in [CborGenerator.config]). */
    @Throws(CborException::class)
    public fun float(value: Float) {
        if (generator.config.narrowFloats) {
            generator.writeFloatBlocking(value.toDouble())
        } else {
            generator.writeFloat32Blocking(value)
        }
        onValueWritten?.invoke()
    }

    /** Writes 64-bit IEEE 754 floating-point [value] (narrowed if lossless and enabled in [CborGenerator.config]). */
    @Throws(CborException::class)
    public fun float(value: Double) {
        generator.writeFloatBlocking(value)
        onValueWritten?.invoke()
    }

    /** Writes an explicit IEEE 754 half-precision (16-bit) floating-point [value]. */
    @Throws(CborException::class)
    public fun float16(value: Double) {
        generator.writeFloat16Blocking(value)
        onValueWritten?.invoke()
    }

    /** Writes an explicit IEEE 754 single-precision (32-bit) floating-point [value]. */
    @Throws(CborException::class)
    public fun float32(value: Float) {
        generator.writeFloat32Blocking(value)
        onValueWritten?.invoke()
    }

    /** Writes an explicit IEEE 754 double-precision (64-bit) floating-point [value]. */
    @Throws(CborException::class)
    public fun float64(value: Double) {
        generator.writeFloat64Blocking(value)
        onValueWritten?.invoke()
    }

    /** Writes a pre-constructed [CborDataItem] onto the stream. */
    @Throws(CborException::class)
    public fun item(value: CborDataItem) {
        generator.writeDataItemBlocking(value)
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
    private val onEntryWritten: (() -> Unit)? = null,
) {
    private val valueWriter: CborStreamWriter = CborStreamWriter(generator)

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

    private inline fun writeEntryWithStringKey(
        key: String,
        writeValue: () -> Unit,
    ) {
        generator.writeFieldNameBlocking(key)
        writeValue()
        onEntryWritten?.invoke()
    }

    private inline fun writeEntryWithLongKey(
        key: Long,
        writeValue: () -> Unit,
    ) {
        generator.writeFieldIdBlocking(key)
        writeValue()
        onEntryWritten?.invoke()
    }

    private inline fun writeEntryWithUnsignedKey(
        key: ULong,
        writeValue: () -> Unit,
    ) {
        generator.writeUnsignedLongBlocking(key.toLong())
        writeValue()
        onEntryWritten?.invoke()
    }

    private inline fun writeEntryWithItemKey(
        key: CborDataItem,
        writeValue: () -> Unit,
    ) {
        generator.writeDataItemBlocking(key)
        writeValue()
        onEntryWritten?.invoke()
    }

    // --- Explicit `entry(...)` overloads ---

    /** Writes a map entry with text [key] and a single value emitted by [valueBlock]. */
    @Throws(CborException::class)
    public fun entry(
        key: String,
        valueBlock: CborStreamWriter.() -> Unit,
    ) {
        generator.writeFieldNameBlocking(key)
        var count = 0
        CborStreamWriter(generator) { count++ }.valueBlock()
        if (count != 1) {
            throw CborException("CBOR map entry('$key') valueBlock must emit exactly 1 value, but emitted $count")
        }
        onEntryWritten?.invoke()
    }

    /** Writes a map entry with text [key] and [value] (mapping `null` to CBOR `null`). */
    @Throws(CborException::class)
    public fun entry(
        key: String,
        value: CborDataItem?,
    ): Unit =
        writeEntryWithStringKey(key) {
            if (value == null) generator.writeNullBlocking() else generator.writeDataItemBlocking(value)
        }

    /** Writes a map entry with text [key] and UTF-8 text [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: String,
        value: String,
    ): Unit = writeEntryWithStringKey(key) { generator.writeTextStringBlocking(value) }

    /** Writes a map entry with text [key] and signed 32-bit integer [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: String,
        value: Int,
    ): Unit = writeEntryWithStringKey(key) { generator.writeIntBlocking(value) }

    /** Writes a map entry with text [key] and signed 64-bit integer [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: String,
        value: Long,
    ): Unit = writeEntryWithStringKey(key) { generator.writeLongBlocking(value) }

    /** Writes a map entry with text [key] and boolean [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: String,
        value: Boolean,
    ): Unit = writeEntryWithStringKey(key) { generator.writeBooleanBlocking(value) }

    /** Writes a map entry with text [key] and byte string [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: String,
        value: ByteArray,
    ): Unit = writeEntryWithStringKey(key) { generator.writeByteStringBlocking(value) }

    /** Writes a map entry with text [key] and floating-point [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: String,
        value: Double,
    ): Unit = writeEntryWithStringKey(key) { generator.writeFloatBlocking(value) }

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
        generator.writeFieldIdBlocking(key)
        var count = 0
        CborStreamWriter(generator) { count++ }.valueBlock()
        if (count != 1) {
            throw CborException("CBOR map entry($key) valueBlock must emit exactly 1 value, but emitted $count")
        }
        onEntryWritten?.invoke()
    }

    /** Writes a map entry with signed 64-bit integer [key] and [value] (mapping `null` to CBOR `null`). */
    @Throws(CborException::class)
    public fun entry(
        key: Long,
        value: CborDataItem?,
    ): Unit =
        writeEntryWithLongKey(key) {
            if (value == null) generator.writeNullBlocking() else generator.writeDataItemBlocking(value)
        }

    /** Writes a map entry with signed 64-bit integer [key] and UTF-8 text [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: Long,
        value: String,
    ): Unit = writeEntryWithLongKey(key) { generator.writeTextStringBlocking(value) }

    /** Writes a map entry with signed 64-bit integer [key] and signed 64-bit integer [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: Long,
        value: Long,
    ): Unit = writeEntryWithLongKey(key) { generator.writeLongBlocking(value) }

    /** Writes a map entry with signed 64-bit integer [key] and boolean [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: Long,
        value: Boolean,
    ): Unit = writeEntryWithLongKey(key) { generator.writeBooleanBlocking(value) }

    /** Writes a map entry with signed 64-bit integer [key] and byte string [value]. */
    @Throws(CborException::class)
    public fun entry(
        key: Long,
        value: ByteArray,
    ): Unit = writeEntryWithLongKey(key) { generator.writeByteStringBlocking(value) }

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
        generator.writeDataItemBlocking(key)
        var count = 0
        CborStreamWriter(generator) { count++ }.valueBlock()
        if (count != 1) {
            throw CborException("CBOR map entry($key) valueBlock must emit exactly 1 value, but emitted $count")
        }
        onEntryWritten?.invoke()
    }

    /** Writes a map entry with [CborDataItem] [key] and [value] (mapping `null` to CBOR `null`). */
    @Throws(CborException::class)
    public fun entry(
        key: CborDataItem,
        value: CborDataItem?,
    ): Unit =
        writeEntryWithItemKey(key) {
            if (value == null) generator.writeNullBlocking() else generator.writeDataItemBlocking(value)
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
        writeEntryWithStringKey(this) { generator.writeUnsignedLongBlocking(value.toLong()) }

    /** Streams a map entry with this text key and unsigned 64-bit integer [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public infix fun String.to(value: ULong): Unit =
        writeEntryWithStringKey(this) { generator.writeUnsignedLongBlocking(value.toLong()) }

    /** Streams a map entry with this text key and arbitrary-precision integer [value]. */
    @Throws(CborException::class)
    public infix fun String.to(value: BigInteger): Unit =
        writeEntryWithStringKey(this) { generator.writeBigIntegerBlocking(value) }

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
        writeEntryWithUnsignedKey(this.toULong()) { generator.writeTextStringBlocking(value) }

    /** Streams a map entry with this unsigned 32-bit integer key and unsigned 64-bit integer [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public infix fun UInt.to(value: ULong): Unit =
        writeEntryWithUnsignedKey(this.toULong()) { generator.writeUnsignedLongBlocking(value.toLong()) }

    /** Streams a map entry with this unsigned 32-bit integer key and deferred nested [nested] container/tag. */
    @JvmSynthetic
    @Throws(CborException::class)
    public infix fun UInt.to(nested: CborStreamNestedValue): Unit =
        writeEntryWithUnsignedKey(this.toULong()) { nested.emit(valueWriter) }

    /** Streams a map entry with this unsigned 64-bit integer key and UTF-8 text [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public infix fun ULong.to(value: String): Unit =
        writeEntryWithUnsignedKey(this) { generator.writeTextStringBlocking(value) }

    /** Streams a map entry with this unsigned 64-bit integer key and unsigned 64-bit integer [value]. */
    @JvmSynthetic
    @Throws(CborException::class)
    public infix fun ULong.to(value: ULong): Unit =
        writeEntryWithUnsignedKey(this) { generator.writeUnsignedLongBlocking(value.toLong()) }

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
