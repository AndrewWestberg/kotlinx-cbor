package kotlinx.cbor.model

import java.lang.foreign.MemorySegment

class PositiveInteger(
    value: ULong? = null,
    tag: CborTag? = null,
    cbor: MemorySegment? = null,
) : DiscreteNumber(value, CborMajorType.POSITIVE_INTEGER, tag, cbor)
