package kotlinx.cbor.model

import kotlinx.cbor.CborException
import kotlinx.cbor.formatHexByte
import kotlinx.cbor.ktx.readByte
import java.lang.foreign.MemorySegment

/**
 * Represents a CBOR simple value. Simple values are used to represent the values true, false, null, and undefined, as
 * well as a range of unassigned values.
 */
class CborSimpleValue private constructor(
    val value: Byte,
    type: CborOtherType,
    tag: CborTag?,
    cbor: MemorySegment?,
    trustedSlice: Boolean,
) : CborOther(type, tag, cbor, trustedSlice) {
    init {
        if (!trustedSlice) {
            val expected = value.toUByte().toInt()
            require(expected !in 24..31) { "Simple values 24 through 31 are reserved" }
            if (cbor != null) {
                val actual =
                    if (expected <= 23) {
                        cbor.readByte(0L).toInt() and 0x1f
                    } else {
                        cbor.readByte(1L).toInt() and 0xff
                    }
                if (actual != expected) {
                    val offendingOffset = if (expected <= 23) 0L else 1L
                    val offending = cbor.readByte(offendingOffset).toInt() and 0xff
                    throw CborException(
                        "CborSimpleValue ($expected) does not match CBOR slice value ($actual, ${formatHexByte(offending)})",
                        offset = offendingOffset,
                        offendingByte = offending,
                    )
                }
            }
        }
    }

    val unsignedValue: UByte get() = value.toUByte()

    internal constructor(
        value: Byte,
        tag: CborTag? = null,
        cbor: MemorySegment?,
    ) : this(
        value = value,
        type =
            if (value.toUByte() <= 23u) {
                CborOtherType.SIMPLE_VALUE
            } else {
                CborOtherType.SIMPLE_VALUE_NEXT_BYTE
            },
        tag = tag,
        cbor = cbor,
        trustedSlice = false,
    )

    internal constructor(
        trusted: TrustedSlice,
        value: Byte,
        type: CborOtherType,
        tag: CborTag?,
        cbor: MemorySegment?,
    ) : this(
        value = value,
        type = type,
        tag = tag,
        cbor = cbor,
        trustedSlice = trusted === TrustedSlice,
    )

    @JvmOverloads
    constructor(
        value: Byte,
        tag: CborTag? = null,
    ) : this(value, tag, null)

    @JvmOverloads
    constructor(
        cborSimpleValueType: CborSimpleValueType,
        tag: CborTag? = null,
    ) : this(cborSimpleValueType.value.toByte(), tag, null)

    internal constructor(
        cborSimpleValueType: CborSimpleValueType,
        tag: CborTag? = null,
        cbor: MemorySegment?,
    ) : this(cborSimpleValueType.value.toByte(), tag, cbor)

    val cborSimpleValueType: CborSimpleValueType = CborSimpleValueType.ofByte(value)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        if (!super.equals(other)) return false

        other as CborSimpleValue

        return value == other.value
    }

    override fun hashCode(): Int = 31 * super.hashCode() + unsignedValue.hashCode()

    override fun toString(): String {
        return "SimpleValue(value=$value, simpleValueType=$cborSimpleValueType, tag=$tag)"
    }

    companion object {
        val FALSE by lazy { CborSimpleValue(CborSimpleValueType.FALSE) }
        val TRUE by lazy { CborSimpleValue(CborSimpleValueType.TRUE) }
        val NULL by lazy { CborSimpleValue(CborSimpleValueType.NULL) }
        val UNDEFINED by lazy { CborSimpleValue(CborSimpleValueType.UNDEFINED) }
        val RESERVED by lazy { CborSimpleValue(CborSimpleValueType.RESERVED) }
    }
}
