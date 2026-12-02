package technology.westberg.kotlinx.cbor.model

import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.formatHexByte
import technology.westberg.kotlinx.cbor.ktx.readByte
import java.lang.foreign.MemorySegment

/**
 * Represents a CBOR simple value (major type 7, RFC 8949 Section 3.3).
 *
 * Simple values encode `false` (`20`), `true` (`21`), `null` (`22`), `undefined` (`23`), and
 * unassigned codes (`0` through `19` and `32` through `255`). Codes `24` through `31` are reserved
 * and not well-formed in CBOR; constructing a reserved value via [CborSimpleValueType.RESERVED] or
 * referencing [RESERVED] is permitted only as a sentinel and throws [CborException] if encoded.
 *
 * @property value Raw signed 8-bit simple value whose unsigned bit pattern (`0` through `255`) is
 * the CBOR simple value code; use [unsignedValue] or [intValue] for unsigned interpretation.
 */
public class CborSimpleValue private constructor(
    public val value: Byte,
    type: CborOtherType,
    tag: CborTag?,
    rawSlice: Any?,
    wireWidthCode: Int,
    trustedSlice: Boolean,
    allowReserved: Boolean,
) : CborOther(type, tag, rawSlice, trustedSlice) {
    init {
        if (wireWidthCode != 0) {
            flags = (flags and WIRE_WIDTH_MASK.inv()) or (wireWidthCode shl WIRE_WIDTH_SHIFT)
        }
        if (!trustedSlice) {
            val expected = value.toUByte().toInt()
            require(allowReserved || expected !in 24..31) { "Simple values 24 through 31 are reserved" }
            val slice = rawSlice as? MemorySegment
            if (slice != null) {
                val actual =
                    if (expected <= 23) {
                        slice.readByte(0L).toInt() and 0x1f
                    } else {
                        slice.readByte(1L).toInt() and 0xff
                    }
                if (actual != expected) {
                    val offendingOffset = if (expected <= 23) 0L else 1L
                    val offending = slice.readByte(offendingOffset).toInt() and 0xff
                    throw CborException(
                        "CborSimpleValue ($expected) does not match CBOR slice value ($actual, ${formatHexByte(offending)})",
                        offset = offendingOffset,
                        offendingByte = offending,
                    )
                }
            }
        }
    }

    @JvmSynthetic
    override fun rawFirstByteOrNull(): Byte? {
        val c = wireWidthCode
        if (c == 0) return null
        return if (c == 1) (0xe0 or (value.toInt() and 0x1f)).toByte() else 0xf8.toByte()
    }

    @get:JvmSynthetic
    override val cbor: MemorySegment?
        get() {
            val c = wireWidthCode
            if (c == 0) return null
            return synthesizeHeaderSegment(CborMajorType.OTHER.value, (value.toInt() and 0xff).toULong(), c)
        }

    @JvmSynthetic
    override fun writeRawWireToByteArray(
        dst: ByteArray,
        startPos: Int,
    ): Int =
        writeHeaderByWidthCodeToByteArray(
            CborMajorType.OTHER.value,
            (value.toInt() and 0xff).toULong(),
            wireWidthCode,
            dst,
            startPos,
        )

    @JvmSynthetic
    override fun writeRawWireToSegment(
        dst: MemorySegment,
        startPos: Long,
    ): Long =
        writeHeaderByWidthCodeToSegment(
            CborMajorType.OTHER.value,
            (value.toInt() and 0xff).toULong(),
            wireWidthCode,
            dst,
            startPos,
        )

    /**
     * Unsigned 8-bit CBOR simple value code from `0` through `255`.
     *
     * For Java callers, `getUnsignedValue()` returns the underlying signed `byte` whose bits
     * represent the unsigned code (`value & 0xff`); prefer [intValue] in Java.
     */
    @get:JvmName("getUnsignedValue")
    public val unsignedValue: UByte
        get() = value.toUByte()

    /** Unsigned simple value code from `0` through `255` as an [Int] for Java interoperability. */
    public val intValue: Int
        get() = value.toInt() and 0xff

    /**
     * Creates a CBOR boolean simple value ([CborSimpleValueType.TRUE] or [CborSimpleValueType.FALSE]).
     *
     * @param value Boolean value to represent.
     * @param tag Optional innermost semantic tag enclosing this simple value.
     */
    @JvmOverloads
    public constructor(
        value: Boolean,
        tag: CborTag? = null,
    ) : this(
        cborSimpleValueType = if (value) CborSimpleValueType.TRUE else CborSimpleValueType.FALSE,
        tag = tag,
    )

    /**
     * Creates a CBOR simple value from a raw byte interpreted as an unsigned code from `0` through `255`.
     *
     * Codes `0` through `23` use 1-byte [CborOtherType.SIMPLE_VALUE] encoding, while codes `32`
     * through `255` use 2-byte [CborOtherType.SIMPLE_VALUE_NEXT_BYTE] encoding.
     *
     * @param value Signed byte whose unsigned bit pattern (`value.toInt() and 0xff`) is the simple value code.
     * @param tag Optional innermost semantic tag enclosing this simple value.
     * @throws IllegalArgumentException If the unsigned code is in the reserved range `24` through `31`.
     */
    @JvmOverloads
    public constructor(
        value: Byte,
        tag: CborTag? = null,
    ) : this(
        value = value,
        type = otherTypeFor(value),
        tag = tag,
        rawSlice = null,
        wireWidthCode = 0,
        trustedSlice = false,
        allowReserved = false,
    )

    /**
     * Creates a CBOR simple value from a [CborSimpleValueType].
     *
     * Passing [CborSimpleValueType.RESERVED] creates a sentinel with code `24` that throws
     * [CborException] when encoded, because reserved codes `24` through `31` are not well-formed CBOR.
     *
     * @param cborSimpleValueType Simple value category to represent.
     * @param tag Optional innermost semantic tag enclosing this simple value.
     */
    @JvmOverloads
    public constructor(
        cborSimpleValueType: CborSimpleValueType,
        tag: CborTag? = null,
    ) : this(
        value = cborSimpleValueType.value.toByte(),
        type = otherTypeFor(cborSimpleValueType.value.toByte()),
        tag = tag,
        rawSlice = null,
        wireWidthCode = 0,
        trustedSlice = false,
        allowReserved = cborSimpleValueType == CborSimpleValueType.RESERVED,
    )

    /** Classified [CborSimpleValueType] corresponding to [value]. */
    public val cborSimpleValueType: CborSimpleValueType
        get() = CborSimpleValueType.ofByte(value)

    /** Returns `true` for [CborSimpleValueType.TRUE], `false` for [CborSimpleValueType.FALSE], or `null` otherwise. */
    public val booleanValueOrNull: Boolean?
        get() =
            when (cborSimpleValueType) {
                CborSimpleValueType.TRUE -> true
                CborSimpleValueType.FALSE -> false
                else -> null
            }

    /**
     * Returns the boolean value of this simple value.
     *
     * @throws CborException If this simple value is neither `false` (`20`) nor `true` (`21`).
     */
    @get:Throws(CborException::class)
    public val booleanValue: Boolean
        get() =
            booleanValueOrNull
                ?: throw CborException("Expected CBOR boolean simple value (false or true), got $this")

    @JvmSynthetic
    internal fun copyWithTag(newTag: CborTag?): CborSimpleValue {
        val code = wireWidthCode
        return CborSimpleValue(
            value = value,
            type = type,
            tag = newTag,
            rawSlice = null,
            wireWidthCode = code,
            trustedSlice = code != 0,
            allowReserved = cborSimpleValueType == CborSimpleValueType.RESERVED && code == 0,
        )
    }

    /**
     * Compares this simple value with [other] by [tag] chain and simple value code [value].
     *
     * @param other Object to compare against.
     * @return `true` if [other] is a [CborSimpleValue] with an equal [tag] chain and [value].
     */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        if (!super.equals(other)) return false

        other as CborSimpleValue

        return value == other.value
    }

    /**
     * Computes a hash code from this item's [tag] chain and [unsignedValue].
     *
     * @return Hash code consistent with [equals].
     */
    override fun hashCode(): Int = 31 * super.hashCode() + unsignedValue.hashCode()

    /** Factory methods and pre-allocated singleton instances for well-known CBOR simple values. */
    public companion object {
        /**
         * Creates a [CborSimpleValue] from an unsigned 8-bit [value].
         *
         * @param value Unsigned simple value code from `0` through `255`.
         * @param tag Optional innermost semantic tag enclosing this simple value.
         * @return A [CborSimpleValue] wrapping [value].
         * @throws IllegalArgumentException If [value] is in the reserved range `24` through `31`.
         */
        @JvmSynthetic
        public operator fun invoke(
            value: UByte,
            tag: CborTag? = null,
        ): CborSimpleValue = CborSimpleValue(value.toByte(), tag)

        /**
         * Creates a [CborSimpleValue] from an unsigned integer code in `0` through `255`.
         *
         * Unlike the [Byte] constructor and [UByte] `invoke` factory (which throw [IllegalArgumentException]),
         * this factory throws [CborException] for out-of-range or reserved codes.
         *
         * @param value Unsigned simple value code from `0` through `255`.
         * @param tag Optional innermost semantic tag enclosing this simple value.
         * @return A [CborSimpleValue] wrapping [value].
         * @throws CborException If [value] is outside `0` through `255` or lies in the reserved range `24` through `31`.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun ofUnsigned(
            value: Int,
            tag: CborTag? = null,
        ): CborSimpleValue {
            if (value !in 0..255) {
                throw CborException("CBOR simple value $value out of range 0..255")
            }
            if (value in 24..31) {
                throw CborException("Simple values 24 through 31 are reserved (got $value)")
            }
            return CborSimpleValue(value.toByte(), tag)
        }

        @JvmSynthetic
        internal operator fun invoke(
            value: Byte,
            tag: CborTag? = null,
            cbor: MemorySegment?,
        ): CborSimpleValue =
            CborSimpleValue(
                value = value,
                type = otherTypeFor(value),
                tag = tag,
                rawSlice = cbor,
                wireWidthCode = 0,
                trustedSlice = false,
                allowReserved = false,
            )

        @JvmSynthetic
        internal operator fun invoke(
            cborSimpleValueType: CborSimpleValueType,
            tag: CborTag? = null,
            cbor: MemorySegment?,
        ): CborSimpleValue =
            CborSimpleValue(
                value = cborSimpleValueType.value.toByte(),
                type = otherTypeFor(cborSimpleValueType.value.toByte()),
                tag = tag,
                rawSlice = cbor,
                wireWidthCode = 0,
                trustedSlice = false,
                allowReserved = cborSimpleValueType == CborSimpleValueType.RESERVED && cbor == null,
            )

        @JvmSynthetic
        internal fun trusted(
            value: Byte,
            type: CborOtherType,
            tag: CborTag?,
            cbor: Any?,
        ): CborSimpleValue =
            CborSimpleValue(
                value = value,
                type = type,
                tag = tag,
                rawSlice = cbor,
                wireWidthCode = 0,
                trustedSlice = true,
                allowReserved = false,
            )

        @JvmSynthetic
        internal fun trusted(
            value: Byte,
            type: CborOtherType,
            tag: CborTag?,
            wireLen: Int,
        ): CborSimpleValue =
            CborSimpleValue(
                value = value,
                type = type,
                tag = tag,
                rawSlice = null,
                wireWidthCode = wireWidthCodeFromLen(wireLen),
                trustedSlice = true,
                allowReserved = false,
            )

        @JvmSynthetic
        internal fun trustedWithWidthCode(
            value: Byte,
            type: CborOtherType,
            tag: CborTag?,
            widthCode: Int,
        ): CborSimpleValue =
            CborSimpleValue(
                value = value,
                type = type,
                tag = tag,
                rawSlice = null,
                wireWidthCode = widthCode,
                trustedSlice = true,
                allowReserved = false,
            )

        private fun otherTypeFor(value: Byte): CborOtherType =
            if (value.toUByte() <= 23u) {
                CborOtherType.SIMPLE_VALUE
            } else {
                CborOtherType.SIMPLE_VALUE_NEXT_BYTE
            }

        /** Untagged singleton instance representing CBOR boolean `false` (simple value `20`). */
        @JvmField
        public val FALSE: CborSimpleValue = CborSimpleValue(CborSimpleValueType.FALSE)

        /** Untagged singleton instance representing CBOR boolean `true` (simple value `21`). */
        @JvmField
        public val TRUE: CborSimpleValue = CborSimpleValue(CborSimpleValueType.TRUE)

        /** Untagged singleton instance representing CBOR `null` (simple value `22`). */
        @JvmField
        public val NULL: CborSimpleValue = CborSimpleValue(CborSimpleValueType.NULL)

        /** Untagged singleton instance representing CBOR `undefined` (simple value `23`). */
        @JvmField
        public val UNDEFINED: CborSimpleValue = CborSimpleValue(CborSimpleValueType.UNDEFINED)

        /**
         * Untagged sentinel instance representing reserved simple value `24`.
         *
         * Encoding this sentinel fails with [CborException] because reserved simple values `24`
         * through `31` are not well-formed in CBOR.
         */
        @JvmField
        public val RESERVED: CborSimpleValue =
            CborSimpleValue(
                value = CborSimpleValueType.RESERVED.value.toByte(),
                type = CborOtherType.SIMPLE_VALUE_NEXT_BYTE,
                tag = null,
                rawSlice = null,
                wireWidthCode = 0,
                trustedSlice = false,
                allowReserved = true,
            )
    }
}
