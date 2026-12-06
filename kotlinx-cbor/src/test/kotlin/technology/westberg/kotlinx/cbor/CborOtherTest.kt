package technology.westberg.kotlinx.cbor

import technology.westberg.kotlinx.cbor.model.*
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
                "f1" to CborSimpleValue(17),
                "f2" to CborSimpleValue(18),
                "f3" to CborSimpleValue(19),
                "d904d2f5" to CborSimpleValue(CborSimpleValueType.TRUE, tag = CborTag(1234u)),
                "d904d2f97e00" to
                    CborFloat(
                        Double.NaN,
                        type = CborOtherType.IEEE_754_HALF_PRECISION_FLOAT,
                        tag = CborTag(1234u)
                    ),
                "d904d2fa7fc00000" to
                    CborFloat(
                        Double.NaN,
                        type = CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT,
                        tag = CborTag(1234u)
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
    fun testEncodeCborOther(arguments: Pair<String, CborOther>): Unit = cborChannel.assertChannelEncode(arguments)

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
