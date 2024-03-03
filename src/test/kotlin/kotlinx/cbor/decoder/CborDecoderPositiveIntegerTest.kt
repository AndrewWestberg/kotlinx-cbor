package kotlinx.cbor.decoder

import kotlinx.cbor.model.PositiveInteger
import org.junit.jupiter.api.Test
import java.lang.foreign.Arena
import java.nio.ByteBuffer
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

@OptIn(ExperimentalStdlibApi::class)
class CborDecoderPositiveIntegerTest {
    @Test
    fun testDecodeZero() {
        val cbor = Arena.ofAuto().allocate(1)
        val bytes = "00".hexToByteArray()
        val buffer = ByteBuffer.wrap(bytes)
        val result = CborDecoder.readCborDataItem(buffer)
        assertIs<PositiveInteger>(result, "Expected PositiveInteger, got $result")
        assertNull(result.tag, "Expected null, got ${result.tag}")
        assertEquals(0uL, result.value, "Expected 0, got ${result.value}")
    }

//    @Test
//    fun testDecodeZeroWithZeroTag() {
//        val bytes = "c000".hexToByteArray()
//        val buffer = ByteBuffer.wrap(bytes)
//        val result = CborDecoder.readCborDataItem(buffer)
//        assertIs<PositiveInteger>(result, "Expected PositiveInteger, got $result")
//        assertEquals(0uL, result.value, "Expected 0, got ${result.value}")
//        assertNotNull(result.tag, "Expected not null, got ${result.tag}")
//        assertEquals(0uL, result.tag!!.value, "Expected 0, got ${result.tag!!.value}")
//    }
//
//    @Test
//    fun testDecodeOne() {
//        val bytes = "01".hexToByteArray()
//        val buffer = ByteBuffer.wrap(bytes)
//        val result = CborDecoder.readCborDataItem(buffer)
//        assertIs<PositiveInteger>(result, "Expected PositiveInteger, got $result")
//        assertNull(result.tag, "Expected null, got ${result.tag}")
//        assertEquals(1uL, result.value, "Expected 1, got ${result.value}")
//    }
//
//    @Test
//    fun testDecodeOneWithOneTag() {
//        val bytes = "c101".hexToByteArray()
//        val buffer = ByteBuffer.wrap(bytes)
//        val result = CborDecoder.readCborDataItem(buffer)
//        assertIs<PositiveInteger>(result, "Expected PositiveInteger, got $result")
//        assertEquals(1uL, result.value, "Expected 1, got ${result.value}")
//        assertNotNull(result.tag, "Expected not null, got ${result.tag}")
//        assertEquals(1uL, result.tag!!.value, "Expected 1, got ${result.tag!!.value}")
//    }
//
//    @Test
//    fun testDecodeTwoBytePositiveInteger() {
//        val bytes = "1818".hexToByteArray()
//        val buffer = ByteBuffer.wrap(bytes)
//        val result = CborDecoder.readCborDataItem(buffer)
//        assertIs<PositiveInteger>(result, "Expected PositiveInteger, got $result")
//        assertNull(result.tag, "Expected null, got ${result.tag}")
//        assertEquals(24uL, result.value, "Expected 24, got ${result.value}")
//    }
//
//    @Test
//    fun testDecodeTwoBytePositiveInteger2() {
//        val bytes = "1864".hexToByteArray()
//        val buffer = ByteBuffer.wrap(bytes)
//        val result = CborDecoder.readCborDataItem(buffer)
//        assertIs<PositiveInteger>(result, "Expected PositiveInteger, got $result")
//        assertNull(result.tag, "Expected null, got ${result.tag}")
//        assertEquals(100uL, result.value, "Expected 100, got ${result.value}")
//    }
//
//    @Test
//    fun testDecodeThreeBytePositiveInteger() {
//        val bytes = "1903e8".hexToByteArray()
//        val buffer = ByteBuffer.wrap(bytes)
//        val result = CborDecoder.readCborDataItem(buffer)
//        assertIs<PositiveInteger>(result, "Expected PositiveInteger, got $result")
//        assertNull(result.tag, "Expected null, got ${result.tag}")
//        assertEquals(1000uL, result.value, "Expected 1000, got ${result.value}")
//    }
//
//    @Test
//    fun testDecodeFourBytePositiveInteger() {
//        val bytes = "1a000f4240".hexToByteArray()
//        val buffer = ByteBuffer.wrap(bytes)
//        val result = CborDecoder.readCborDataItem(buffer)
//        assertIs<PositiveInteger>(result, "Expected PositiveInteger, got $result")
//        assertNull(result.tag, "Expected null, got ${result.tag}")
//        assertEquals(1000000uL, result.value, "Expected 1000000, got ${result.value}")
//    }
//
//    @Test
//    fun testDecodeEightBytePositiveInteger() {
//        val bytes = "1b000000e8d4a51000".hexToByteArray()
//        val buffer = ByteBuffer.wrap(bytes)
//        val result = CborDecoder.readCborDataItem(buffer)
//        assertIs<PositiveInteger>(result, "Expected PositiveInteger, got $result")
//        assertNull(result.tag, "Expected null, got ${result.tag}")
//        assertEquals(1000000000000uL, result.value, "Expected 1000000000000, got ${result.value}")
//    }
//
//    @Test
//    fun testDecodePositiveIntegerWithLongOverflow() {
//        val bytes = "1b8ac7230489e80000".hexToByteArray()
//        val buffer = ByteBuffer.wrap(bytes)
//        val result = CborDecoder.readCborDataItem(buffer)
//        assertIs<PositiveInteger>(result, "Expected PositiveInteger, got $result")
//        assertNull(result.tag, "Expected null, got ${result.tag}")
//        assertEquals(10000000000000000000uL, result.value, "Expected 10000000000000000000, got ${result.value}")
//    }
//
//    @Test
//    fun testDecodePositiveIntegerWithMaxValue() {
//        val bytes = "1bffffffffffffffff".hexToByteArray()
//        val buffer = ByteBuffer.wrap(bytes)
//        val result = CborDecoder.readCborDataItem(buffer)
//        assertIs<PositiveInteger>(result, "Expected PositiveInteger, got $result")
//        assertNull(result.tag, "Expected null, got ${result.tag}")
//        assertEquals(18446744073709551615uL, result.value, "Expected 18446744073709551615, got ${result.value}")
//    }
//
//    @Test
//    fun testDecodeEncodePositiveIntegerWithExtraBytes() {
//        val bytes = "1b00000000001d15b9"
//        val buffer = ByteBuffer.wrap(bytes.hexToByteArray())
//        val result = CborDecoder.readCborDataItem(buffer)
//        assertIs<PositiveInteger>(result, "Expected PositiveInteger, got $result")
//        assertNull(result.tag, "Expected null, got ${result.tag}")
//        assertEquals(1906105uL, result.value, "Expected 1906105, got ${result.value}")
//
//        val encodedBytes = ByteArray(9) { 0xff.toByte() }
//        val encodedBuffer = ByteBuffer.wrap(encodedBytes)
//        CborEncoder.writeCborDataItem(result, encodedBuffer)
//        assertEquals("1b00000000001d15b9", encodedBytes.toHexString(), "should encode eight byte positive integer same as original")
//    }
}
