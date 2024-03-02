package kotlinx.cbor.model

class PositiveInteger(
    value: ULong,
    tag: CborTag? = null,
    additionalInfo: AdditionalInfo? = null,
) : DiscreteNumber(value, CborMajorType.POSITIVE_INTEGER, tag, additionalInfo)
