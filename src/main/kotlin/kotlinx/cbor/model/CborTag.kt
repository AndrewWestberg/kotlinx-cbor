package kotlinx.cbor.model

data class CborTag(val value: ULong) : CborDataItem(CborMajorType.TAG) {
    companion object {
        fun fromByte(value: Byte): CborTag {
            return CborTag(getLength(value).first)
        }

        val CBOR_DATA_ITEM by lazy { CborTag(24uL) }
    }
}
