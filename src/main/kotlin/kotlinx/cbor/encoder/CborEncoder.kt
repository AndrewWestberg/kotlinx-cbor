package kotlinx.cbor.encoder

import kotlinx.cbor.CborException
import kotlinx.cbor.model.AdditionalInfo
import kotlinx.cbor.model.CborDataItem
import kotlinx.cbor.model.CborMajorType
import kotlinx.cbor.model.CborTag
import kotlinx.cbor.model.PositiveInteger
import java.nio.ByteBuffer

object CborEncoder {
    fun writeCborDataItem(
        cborDataItem: CborDataItem,
        buffer: ByteBuffer,
    ) {
        // Encode the tag if it exists
        cborDataItem.tag?.let { writeTag(it, buffer) }

        when (cborDataItem) {
            is PositiveInteger -> {
                writePositiveInteger(cborDataItem, buffer)
            }
            else -> TODO()
        }
    }

    private fun writePositiveInteger(
        positiveInteger: PositiveInteger,
        buffer: ByteBuffer,
    ) {
        writeType(positiveInteger.majorType, positiveInteger.value, buffer, positiveInteger.additionalInfo)
    }

    private fun writeTag(
        cborTag: CborTag,
        buffer: ByteBuffer,
    ) = writeType(cborTag.majorType, cborTag.value, buffer)

    private fun writeType(
        majorType: CborMajorType,
        length: ULong,
        buffer: ByteBuffer,
        additionalInfo: AdditionalInfo? = null,
    ) {
        var symbol = majorType.value shl 5
        val addtlInfo =
            additionalInfo ?: when {
                length <= 23uL -> AdditionalInfo.DIRECT
                length <= 255uL -> AdditionalInfo.ONE_BYTE
                length <= 65535uL -> AdditionalInfo.TWO_BYTES
                length <= 4294967295uL -> AdditionalInfo.FOUR_BYTES
                else -> AdditionalInfo.EIGHT_BYTES
            }
        when (addtlInfo) {
            AdditionalInfo.DIRECT -> buffer.put((symbol or length).toByte())
            AdditionalInfo.ONE_BYTE -> {
                symbol = symbol or AdditionalInfo.ONE_BYTE.value
                buffer.put(symbol.toByte())
                buffer.put(length.toByte())
            }
            AdditionalInfo.TWO_BYTES -> {
                symbol = symbol or AdditionalInfo.TWO_BYTES.value
                buffer.put(symbol.toByte())
                buffer.putShort(length.toShort())
            }
            AdditionalInfo.FOUR_BYTES -> {
                symbol = symbol or AdditionalInfo.FOUR_BYTES.value
                buffer.put(symbol.toByte())
                buffer.putInt(length.toInt())
            }
            AdditionalInfo.EIGHT_BYTES -> {
                symbol = symbol or AdditionalInfo.EIGHT_BYTES.value
                buffer.put(symbol.toByte())
                buffer.putLong(length.toLong())
            }
            else -> throw CborException("Invalid additional information for type: $addtlInfo")
        }
    }
}
