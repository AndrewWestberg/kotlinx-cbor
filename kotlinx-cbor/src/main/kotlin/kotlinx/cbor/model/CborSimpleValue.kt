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
    allowReserved: Boolean,
) : CborOther(type, tag, cbor, trustedSlice) {
    init {
        if (!trustedSlice) {
            val expected = value.toUByte().toInt()
            require(allowReserved || expected !in 24..31) { "Simple values 24 through 31 are reserved" }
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
        type = otherTypeFor(value),
        tag = tag,
        cbor = cbor,
        trustedSlice = false,
        allowReserved = false,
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
        allowReserved = false,
    )

    @JvmOverloads
    constructor(
        value: Boolean,
        tag: CborTag? = null,
    ) : this(
        cborSimpleValueType = if (value) CborSimpleValueType.TRUE else CborSimpleValueType.FALSE,
        tag = tag,
    )

    @JvmOverloads
    constructor(
        value: Byte,
        tag: CborTag? = null,
    ) : this(
        value = value,
        type = otherTypeFor(value),
        tag = tag,
        cbor = null,
        trustedSlice = false,
        allowReserved = false,
    )

    @JvmOverloads
    constructor(
        cborSimpleValueType: CborSimpleValueType,
        tag: CborTag? = null,
    ) : this(
        value = cborSimpleValueType.value.toByte(),
        type = otherTypeFor(cborSimpleValueType.value.toByte()),
        tag = tag,
        cbor = null,
        trustedSlice = false,
        allowReserved = cborSimpleValueType == CborSimpleValueType.RESERVED,
    )

    internal constructor(
        cborSimpleValueType: CborSimpleValueType,
        tag: CborTag? = null,
        cbor: MemorySegment?,
    ) : this(
        value = cborSimpleValueType.value.toByte(),
        type = otherTypeFor(cborSimpleValueType.value.toByte()),
        tag = tag,
        cbor = cbor,
        trustedSlice = false,
        allowReserved = cborSimpleValueType == CborSimpleValueType.RESERVED && cbor == null,
    )

    val cborSimpleValueType: CborSimpleValueType = CborSimpleValueType.ofByte(value)

    /** Returns `true` for [CborSimpleValueType.TRUE], `false` for [CborSimpleValueType.FALSE], or `null` otherwise. */
    val booleanValueOrNull: Boolean?
        get() =
            when (cborSimpleValueType) {
                CborSimpleValueType.TRUE -> true
                CborSimpleValueType.FALSE -> false
                else -> null
            }

    /** Returns the boolean value of this simple value, or throws [CborException] if not `false` (20) or `true` (21). */
    val booleanValue: Boolean
        get() =
            booleanValueOrNull
                ?: throw CborException("Expected CBOR boolean simple value (false or true), got $this")

    internal fun copyWithTag(newTag: CborTag?): CborSimpleValue =
        CborSimpleValue(
            value = value,
            type = type,
            tag = newTag,
            cbor = cbor,
            trustedSlice = cbor != null,
            allowReserved = cborSimpleValueType == CborSimpleValueType.RESERVED && cbor == null,
        )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        if (!super.equals(other)) return false

        other as CborSimpleValue

        return value == other.value
    }

    override fun hashCode(): Int = 31 * super.hashCode() + unsignedValue.hashCode()

    companion object {
        operator fun invoke(
            value: UByte,
            tag: CborTag? = null,
        ): CborSimpleValue = CborSimpleValue(value.toByte(), tag)

        private fun otherTypeFor(value: Byte): CborOtherType =
            if (value.toUByte() <= 23u) {
                CborOtherType.SIMPLE_VALUE
            } else {
                CborOtherType.SIMPLE_VALUE_NEXT_BYTE
            }

        val FALSE by lazy { CborSimpleValue(CborSimpleValueType.FALSE) }
        val TRUE by lazy { CborSimpleValue(CborSimpleValueType.TRUE) }
        val NULL by lazy { CborSimpleValue(CborSimpleValueType.NULL) }
        val UNDEFINED by lazy { CborSimpleValue(CborSimpleValueType.UNDEFINED) }
        val RESERVED by lazy {
            CborSimpleValue(
                value = CborSimpleValueType.RESERVED.value.toByte(),
                type = CborOtherType.SIMPLE_VALUE_NEXT_BYTE,
                tag = null,
                cbor = null,
                trustedSlice = false,
                allowReserved = true,
            )
        }
    }
}
