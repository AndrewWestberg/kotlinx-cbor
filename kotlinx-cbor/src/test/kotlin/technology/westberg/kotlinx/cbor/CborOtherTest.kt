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

    @Test
    fun testNarrowFloatNormalizationRoundTripAndValidation(): Unit =
        runBlocking {
            val half = CborOtherType.IEEE_754_HALF_PRECISION_FLOAT
            val single = CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT
            val double = CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT

            // Inexact finite values round on construction to match wire decode, equals, and hashCode
            val roundedHalf = CborFloat(1.00048828125, half)
            assertEquals(1.0, roundedHalf.value)
            assertEquals(1.0f, roundedHalf.floatValue)
            assertEquals(CborFloat(1.0, half), roundedHalf)
            assertEquals(CborFloat(1.0, half).hashCode(), roundedHalf.hashCode())
            assertEquals(CborFloat(1.0, double), roundedHalf)
            assertEquals(CborFloat(1.0, double).hashCode(), roundedHalf.hashCode())
            val decodedRoundedHalf = Cbor.decodeFull(Cbor.encodeToByteArray(roundedHalf))
            assertEquals(roundedHalf, decodedRoundedHalf)
            assertEquals(roundedHalf.hashCode(), decodedRoundedHalf.hashCode())

            val roundedHalfFromFloat = CborFloat(1.0004883f, half)
            assertEquals(1.0, roundedHalfFromFloat.value)
            assertEquals(roundedHalf, roundedHalfFromFloat)

            val roundedSingle = CborFloat(0.1, single)
            assertEquals(0.1f.toDouble(), roundedSingle.value)
            val decodedRoundedSingle = Cbor.decodeFull(Cbor.encodeToByteArray(roundedSingle))
            assertEquals(roundedSingle, decodedRoundedSingle)
            assertEquals(roundedSingle.hashCode(), decodedRoundedSingle.hashCode())

            // Overflowing finite inputs narrow to +-Infinity on construction
            val overflowHalfPos = CborFloat(70000.0, half)
            val overflowHalfNeg = CborFloat(-70000.0f, half)
            assertEquals(Double.POSITIVE_INFINITY, overflowHalfPos.value)
            assertEquals(Double.NEGATIVE_INFINITY, overflowHalfNeg.value)
            assertEquals("Infinity_1", overflowHalfPos.toString())
            assertEquals("-Infinity_1", overflowHalfNeg.toString())
            assertEquals(overflowHalfPos, Cbor.decodeFull(Cbor.encodeToByteArray(overflowHalfPos)))
            assertEquals(overflowHalfPos.hashCode(), Cbor.decodeFull(Cbor.encodeToByteArray(overflowHalfPos)).hashCode())

            val overflowSinglePos = CborFloat(1e300, single)
            val overflowSingleNeg = CborFloat(-1e300, single)
            assertEquals(Double.POSITIVE_INFINITY, overflowSinglePos.value)
            assertEquals(Double.NEGATIVE_INFINITY, overflowSingleNeg.value)
            assertEquals("Infinity_2", overflowSinglePos.toString())
            assertEquals("-Infinity_2", overflowSingleNeg.toString())
            assertEquals(overflowSinglePos, Cbor.decodeFull(Cbor.encodeToByteArray(overflowSinglePos)))
            assertEquals(overflowSinglePos.hashCode(), Cbor.decodeFull(Cbor.encodeToByteArray(overflowSinglePos)).hashCode())

            // Narrowed NaN inputs preserve sign and upper payload bits while coercing zeroed payloads to 1
            val lowBitSignalingNan = Double.fromBits(0x7ff0000000000001L)
            val narrowedHalfNan = CborFloat(lowBitSignalingNan, half)
            val decodedHalfNan = Cbor.decodeFull("f97c01".hexToByteArray()) as CborFloat
            assertEquals(decodedHalfNan.value.toRawBits(), narrowedHalfNan.value.toRawBits())
            assertEquals(decodedHalfNan, narrowedHalfNan)
            assertEquals(decodedHalfNan.hashCode(), narrowedHalfNan.hashCode())
            assertEquals("float'7c01'", narrowedHalfNan.toString())

            val negLowBitNan = Double.fromBits(0xfff0000000000001uL.toLong())
            val narrowedSingleNan = CborFloat(negLowBitNan, single)
            val decodedSingleNan = Cbor.decodeFull("faff800001".hexToByteArray()) as CborFloat
            assertEquals(decodedSingleNan.value.toRawBits(), narrowedSingleNan.value.toRawBits())
            assertEquals(decodedSingleNan, narrowedSingleNan)
            assertEquals(decodedSingleNan.hashCode(), narrowedSingleNan.hashCode())
            assertEquals("float'ff800001'", narrowedSingleNan.toString())

            // Internal slice/value companion invoke normalizes explicit value too
            val invokedHalf =
                CborFloat(
                    value = 70000.0,
                    type = half,
                    tag = CborTag(42uL),
                    cbor = java.lang.foreign.MemorySegment.ofArray("f97c00".hexToByteArray()),
                )
            assertEquals(Double.POSITIVE_INFINITY, invokedHalf.value)
            assertEquals("42(Infinity_1)", invokedHalf.toString())

            // Invalid CborOtherType still throws IllegalArgumentException
            assertFailsWith<IllegalArgumentException> { CborFloat(1.0, CborOtherType.SIMPLE_VALUE) }
            assertFailsWith<IllegalArgumentException> { CborFloat(1.0f, CborOtherType.BREAK) }
        }
}
