package kotlinx.cbor

import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.model.*
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

class CborOtherTest {
    companion object {
        // share the same channel across all tests so we can test multiple reads and writes
        private val cborChannel = CborChannel(16384L)

        @JvmStatic
        fun provideHexAndExpectedValues() =
            listOf(
                "f0" to CborSimpleValue(16),
                "f1" to CborSimpleValue(17),
                "f2" to CborSimpleValue(18),
                "f3" to CborSimpleValue(19),
                "f4" to CborSimpleValue.FALSE,
                "f5" to CborSimpleValue.TRUE,
                "f6" to CborSimpleValue.NULL,
                "f7" to CborSimpleValue.UNDEFINED,
                "f8ff" to CborSimpleValue(0xff.toByte()),
                "d904d2f5" to CborSimpleValue(CborSimpleValueType.TRUE, tag = CborTag(1234u)),
                "f90000" to CborFloat(0.0, type = CborOtherType.IEEE_754_HALF_PRECISION_FLOAT),
                "f98000" to CborFloat(-0.0, type = CborOtherType.IEEE_754_HALF_PRECISION_FLOAT),
                "f93c00" to CborFloat(1.0, type = CborOtherType.IEEE_754_HALF_PRECISION_FLOAT),
                "f93e00" to CborFloat(1.5, type = CborOtherType.IEEE_754_HALF_PRECISION_FLOAT),
                "f97bff" to CborFloat(65504.0, type = CborOtherType.IEEE_754_HALF_PRECISION_FLOAT),
                "f90001" to CborFloat(5.9604644775390625e-8, type = CborOtherType.IEEE_754_HALF_PRECISION_FLOAT),
                "f90400" to CborFloat(0.00006103515625, type = CborOtherType.IEEE_754_HALF_PRECISION_FLOAT),
                "f9c400" to CborFloat(-4.0, type = CborOtherType.IEEE_754_HALF_PRECISION_FLOAT),
                "f97c00" to CborFloat(Double.POSITIVE_INFINITY, type = CborOtherType.IEEE_754_HALF_PRECISION_FLOAT),
                "f97e00" to CborFloat(Double.NaN, type = CborOtherType.IEEE_754_HALF_PRECISION_FLOAT),
                "f9fc00" to CborFloat(Double.NEGATIVE_INFINITY, type = CborOtherType.IEEE_754_HALF_PRECISION_FLOAT),
                "d904d2f97e00" to
                    CborFloat(
                        Double.NaN,
                        type = CborOtherType.IEEE_754_HALF_PRECISION_FLOAT,
                        tag = CborTag(1234u)
                    ),
                "fa47c35000" to CborFloat(100000.0, type = CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT),
                "fa7f7fffff" to CborFloat(3.4028234663852886e38, type = CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT),
                "fa7f800000" to
                    CborFloat(
                        Double.POSITIVE_INFINITY,
                        type = CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT
                    ),
                "fa7fc00000" to CborFloat(Double.NaN, type = CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT),
                "faff800000" to
                    CborFloat(
                        Double.NEGATIVE_INFINITY,
                        type = CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT
                    ),
                "d904d2fa7fc00000" to
                    CborFloat(
                        Double.NaN,
                        type = CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT,
                        tag = CborTag(1234u)
                    ),
                "fb3ff199999999999a" to CborFloat(1.1, type = CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT),
                "fb7e37e43c8800759c" to CborFloat(1.0e300, type = CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT),
                "fbc010666666666666" to CborFloat(-4.1, type = CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT),
                "fb7ff0000000000000" to
                    CborFloat(
                        Double.POSITIVE_INFINITY,
                        type = CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT
                    ),
                "fb7ff8000000000000" to CborFloat(Double.NaN, type = CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT),
                "fbfff0000000000000" to
                    CborFloat(
                        Double.NEGATIVE_INFINITY,
                        type = CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT
                    ),
                "d904d2fb7ff8000000000000" to
                    CborFloat(
                        Double.NaN,
                        type = CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT,
                        tag = CborTag(1234u)
                    ),
            )
    }

    @ParameterizedTest
    @MethodSource("provideHexAndExpectedValues")
    fun testDecodeCborOther(arguments: Pair<String, CborOther>) =
        cborChannel.assertChannelDecode(arguments) { expectedValue, readerResult ->
            assertEquals(expectedValue.encodeCbor(), readerResult.encodeCbor(), "Expected $expectedValue, got $readerResult")
        }

    @ParameterizedTest
    @MethodSource("provideHexAndExpectedValues")
    fun testEncodeCborOther(arguments: Pair<String, CborOther>) = cborChannel.assertChannelEncode(arguments)

    @ParameterizedTest
    @MethodSource("provideHexAndExpectedValues")
    fun testEncodeCborOtherPreAllocate(arguments: Pair<String, CborOther>) =
        cborChannel.assertChannelEncode(arguments, buffer = LongByteBuffer.allocate(128))

    @Test
    fun testDiagnosticToStringAndReservedSimpleValues(): Unit =
        runBlocking {
            assertEquals("simple(255)", CborSimpleValue(0xff.toByte()).toString())
            assertEquals("simple(255)", CborSimpleValue(255u.toUByte()).toString())
            assertEquals("1234(true)", CborSimpleValue(true, tag = CborTag(1234uL)).toString())
            assertEquals(CborOtherType.BREAK, CborOtherType.fromByte(0xff.toByte()))
            assertEquals("-0.0_1", CborFloat(-0.0, CborOtherType.IEEE_754_HALF_PRECISION_FLOAT).toString())
            assertEquals("1.5_2", CborFloat(1.5f).toString())
            assertEquals("Infinity_2", CborFloat(Double.POSITIVE_INFINITY, CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT).toString())
            assertEquals("-Infinity_3", CborFloat(Double.NEGATIVE_INFINITY, CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT).toString())
            assertEquals("NaN_1", CborFloat(Double.NaN, CborOtherType.IEEE_754_HALF_PRECISION_FLOAT).toString())

            assertEquals(CborSimpleValueType.UNALLOCATED, CborSimpleValueType.ofByte(0))
            assertEquals(24, CborSimpleValueType.RESERVED.value)
            assertEquals(CborSimpleValueType.RESERVED, CborSimpleValue.RESERVED.cborSimpleValueType)
            assertEquals(24.toUByte(), CborSimpleValue.RESERVED.unsignedValue)
            assertEquals("simple(24)", CborSimpleValue.RESERVED.toString())
            assertNotEquals(CborSimpleValue(0), CborSimpleValue.RESERVED)
            for (reserved in 24..31) {
                assertFailsWith<IllegalArgumentException> { CborSimpleValue(reserved.toByte()) }
            }
            assertFailsWith<CborException> { CborSimpleValue.RESERVED.encodeCbor() }
            assertFailsWith<CborException> { Cbor.encodeToByteArray(CborSimpleValue.RESERVED) }
            assertFailsWith<CborException> {
                CborBytePipe(64).use { pipe ->
                    CborGenerator(pipe).use { gen ->
                        gen.writeDataItem(CborSimpleValue.RESERVED)
                    }
                }
            }
            assertFailsWith<CborException> {
                val ch = CborChannel(64)
                ch.write(CborSimpleValue.RESERVED)
            }
        }
}
