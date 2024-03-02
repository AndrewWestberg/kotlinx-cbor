package kotlinx.cbor.encoder

import kotlinx.cbor.model.CborTag
import kotlinx.cbor.model.PositiveInteger
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer
import kotlin.test.junit5.JUnit5Asserter.assertEquals

@OptIn(ExperimentalStdlibApi::class)
class CborEncoderPositiveIntegerTest {
    @Test
    fun testEncodeZero() {
        val bytes = ByteArray(1) { 0xff.toByte() }
        val buffer = ByteBuffer.wrap(bytes)

        val zero = PositiveInteger(0uL)
        CborEncoder.writeCborDataItem(zero, buffer)
        assertEquals("should encode zero properly", "00", bytes.toHexString())
    }

    @Test
    fun testEncodeZeroWithZeroTag() {
        val bytes = ByteArray(2) { 0xff.toByte() }
        val buffer = ByteBuffer.wrap(bytes)

        val zero = PositiveInteger(0uL, CborTag(0uL))
        CborEncoder.writeCborDataItem(zero, buffer)
        assertEquals("should encode zero with zero tag properly", "c000", bytes.toHexString())
    }

    @Test
    fun testEncodeOne() {
        val bytes = ByteArray(1) { 0xff.toByte() }
        val buffer = ByteBuffer.wrap(bytes)

        val one = PositiveInteger(1uL)
        CborEncoder.writeCborDataItem(one, buffer)
        assertEquals("should encode one properly", "01", bytes.toHexString())
    }

    @Test
    fun testEncodeOneWithOneTag() {
        val bytes = ByteArray(2) { 0xff.toByte() }
        val buffer = ByteBuffer.wrap(bytes)

        val one = PositiveInteger(1uL, CborTag(1uL))
        CborEncoder.writeCborDataItem(one, buffer)
        assertEquals("should encode one with one tag properly", "c101", bytes.toHexString())
    }

    @Test
    fun testEncodeTwoBytePositiveInteger() {
        val bytes = ByteArray(2) { 0xff.toByte() }
        val buffer = ByteBuffer.wrap(bytes)

        val twoBytePositiveInteger = PositiveInteger(24uL)
        CborEncoder.writeCborDataItem(twoBytePositiveInteger, buffer)
        assertEquals("should encode two byte positive integer properly", "1818", bytes.toHexString())
    }

    @Test
    fun testEncodeTwoBytePositiveInteger2() {
        val bytes = ByteArray(2) { 0xff.toByte() }
        val buffer = ByteBuffer.wrap(bytes)

        val threeBytePositiveInteger = PositiveInteger(100uL)
        CborEncoder.writeCborDataItem(threeBytePositiveInteger, buffer)
        assertEquals("should encode two byte positive integer properly", "1864", bytes.toHexString())
    }

    @Test
    fun testEncodeThreeBytePositiveInteger() {
        val bytes = ByteArray(3) { 0xff.toByte() }
        val buffer = ByteBuffer.wrap(bytes)

        val threeBytePositiveInteger = PositiveInteger(1000uL)
        CborEncoder.writeCborDataItem(threeBytePositiveInteger, buffer)
        assertEquals("should encode three byte positive integer properly", "1903e8", bytes.toHexString())
    }

    @Test
    fun testEncodeFourBytePositiveInteger() {
        val bytes = ByteArray(5) { 0xff.toByte() }
        val buffer = ByteBuffer.wrap(bytes)

        val fourBytePositiveInteger = PositiveInteger(1000000uL)
        CborEncoder.writeCborDataItem(fourBytePositiveInteger, buffer)
        assertEquals("should encode four byte positive integer properly", "1a000f4240", bytes.toHexString())
    }

    @Test
    fun testEncodeEightBytePositiveInteger() {
        val bytes = ByteArray(9) { 0xff.toByte() }
        val buffer = ByteBuffer.wrap(bytes)

        val eightBytePositiveInteger = PositiveInteger(1000000000000uL)
        CborEncoder.writeCborDataItem(eightBytePositiveInteger, buffer)
        assertEquals("should encode eight byte positive integer properly", "1b000000e8d4a51000", bytes.toHexString())
    }

    @Test
    fun testEncodePositiveIntegerWithLongOverflow() {
        val bytes = ByteArray(9) { 0xff.toByte() }
        val buffer = ByteBuffer.wrap(bytes)

        val eightBytePositiveInteger = PositiveInteger(10000000000000000000uL)
        CborEncoder.writeCborDataItem(eightBytePositiveInteger, buffer)
        assertEquals("should encode eight byte positive integer properly", "1b8ac7230489e80000", bytes.toHexString())
    }

    @Test
    fun testEncodePositiveIntegerWithMaxValue() {
        val bytes = ByteArray(9) { 0xff.toByte() }
        val buffer = ByteBuffer.wrap(bytes)

        val eightBytePositiveInteger = PositiveInteger(18446744073709551615uL)
        CborEncoder.writeCborDataItem(eightBytePositiveInteger, buffer)
        assertEquals("should encode eight byte positive integer properly", "1bffffffffffffffff", bytes.toHexString())
    }
}
