package kotlinx.cbor.model

abstract class DiscreteNumber(
    val value: ULong,
    majorType: CborMajorType,
    tag: CborTag? = null,
    additionalInfo: AdditionalInfo? = null,
) : CborDataItem(majorType, tag, additionalInfo)
