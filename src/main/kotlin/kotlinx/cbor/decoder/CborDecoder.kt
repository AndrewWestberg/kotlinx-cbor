package kotlinx.cbor.decoder

import kotlinx.cbor.model.CborDataItem
import kotlinx.cbor.model.CborMajorType
import kotlinx.cbor.model.CborTag
import kotlinx.cbor.model.PositiveInteger
import java.nio.ByteBuffer

object CborDecoder {
    fun readCborDataItem(buffer: ByteBuffer): CborDataItem? {
        val symbol = buffer.get()
        if (symbol == (-1).toByte()) {
            return null
        }
        val majorType = CborMajorType.fromByte(symbol)
        return when (majorType) {
            CborMajorType.TAG -> {
                val tag = CborTag.fromByte(symbol)
                val next = requireNotNull(readCborDataItem(buffer)) { "Expected data item after tag" }
                var dataItemToTag = next
                while (dataItemToTag.tag != null) {
                    dataItemToTag = dataItemToTag.tag!!
                }
                dataItemToTag.tag = tag
                next
            }
            CborMajorType.POSITIVE_INTEGER -> readPositiveInteger(symbol, buffer)
            else -> TODO()
        }
    }

    private fun readPositiveInteger(
        symbol: Byte,
        buffer: ByteBuffer,
    ): CborDataItem = CborDataItem.getLength(symbol, buffer).let { (value, additionalInfo) -> PositiveInteger(value, null, additionalInfo) }
}
