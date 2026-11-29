package kotlinx.cbor.model

import kotlinx.cbor.CborException
import kotlinx.cbor.formatHexByte
import kotlinx.cbor.ktx.readByte
import java.lang.foreign.MemorySegment

/**
 * Represents a CBOR simple value. Simple values are used to represent the values true, false, null, and undefined, as
 * well as a range of unassigned values.
 */
public class CborSimpleValue private constructor(
    public val value: Byte,
    type: CborOtherType,
    tag: CborTag?,
    rawSlice: Any?,
    trustedSlice: Boolean,
    allowReserved: Boolean,
) : CborOther(type, tag, rawSlice, trustedSlice) {
    init {
        if (!trustedSlice) {
            val expected = value.toUByte().toInt()
            require(allowReserved || expected !in 24..31) { "Simple values 24 through 31 are reserved" }
            val slice = cbor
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

    @get:JvmName("getUnsignedValue")
    public val unsignedValue: UByte
        get() = value.toUByte()

    /** Unsigned simple value in the range `0..255` for Java interoperability. */
    public val intValue: Int
        get() = value.toInt() and 0xff

    @JvmOverloads
    public constructor(
        value: Boolean,
        tag: CborTag? = null,
    ) : this(
        cborSimpleValueType = if (value) CborSimpleValueType.TRUE else CborSimpleValueType.FALSE,
        tag = tag,
    )

    @JvmOverloads
    public constructor(
        value: Byte,
        tag: CborTag? = null,
    ) : this(
        value = value,
        type = otherTypeFor(value),
        tag = tag,
        rawSlice = null,
        trustedSlice = false,
        allowReserved = false,
    )

    @JvmOverloads
    public constructor(
        cborSimpleValueType: CborSimpleValueType,
        tag: CborTag? = null,
    ) : this(
        value = cborSimpleValueType.value.toByte(),
        type = otherTypeFor(cborSimpleValueType.value.toByte()),
        tag = tag,
        rawSlice = null,
        trustedSlice = false,
        allowReserved = cborSimpleValueType == CborSimpleValueType.RESERVED,
    )

    public val cborSimpleValueType: CborSimpleValueType = CborSimpleValueType.ofByte(value)

    /** Returns `true` for [CborSimpleValueType.TRUE], `false` for [CborSimpleValueType.FALSE], or `null` otherwise. */
    public val booleanValueOrNull: Boolean?
        get() =
            when (cborSimpleValueType) {
                CborSimpleValueType.TRUE -> true
                CborSimpleValueType.FALSE -> false
                else -> null
            }

    /** Returns the boolean value of this simple value, or throws [CborException] if not `false` (20) or `true` (21). */
    @get:Throws(CborException::class)
    public val booleanValue: Boolean
        get() =
            booleanValueOrNull
                ?: throw CborException("Expected CBOR boolean simple value (false or true), got $this")

    @JvmSynthetic
    internal fun copyWithTag(newTag: CborTag?): CborSimpleValue {
        val wire = rawWireOrNull()
        return CborSimpleValue(
            value = value,
            type = type,
            tag = newTag,
            rawSlice = wire,
            trustedSlice = wire != null,
            allowReserved = cborSimpleValueType == CborSimpleValueType.RESERVED && wire == null,
        )
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        if (!super.equals(other)) return false

        other as CborSimpleValue

        return value == other.value
    }

    override fun hashCode(): Int = 31 * super.hashCode() + unsignedValue.hashCode()

    public companion object {
        @JvmSynthetic
        public operator fun invoke(
            value: UByte,
            tag: CborTag? = null,
        ): CborSimpleValue = CborSimpleValue(value.toByte(), tag)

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
                trustedSlice = true,
                allowReserved = false,
            )

        private fun otherTypeFor(value: Byte): CborOtherType =
            if (value.toUByte() <= 23u) {
                CborOtherType.SIMPLE_VALUE
            } else {
                CborOtherType.SIMPLE_VALUE_NEXT_BYTE
            }

        @JvmField
        public val FALSE: CborSimpleValue = CborSimpleValue(CborSimpleValueType.FALSE)

        @JvmField
        public val TRUE: CborSimpleValue = CborSimpleValue(CborSimpleValueType.TRUE)

        @JvmField
        public val NULL: CborSimpleValue = CborSimpleValue(CborSimpleValueType.NULL)

        @JvmField
        public val UNDEFINED: CborSimpleValue = CborSimpleValue(CborSimpleValueType.UNDEFINED)

        @JvmField
        public val RESERVED: CborSimpleValue =
            CborSimpleValue(
                value = CborSimpleValueType.RESERVED.value.toByte(),
                type = CborOtherType.SIMPLE_VALUE_NEXT_BYTE,
                tag = null,
                rawSlice = null,
                trustedSlice = false,
                allowReserved = true,
            )
    }
}
