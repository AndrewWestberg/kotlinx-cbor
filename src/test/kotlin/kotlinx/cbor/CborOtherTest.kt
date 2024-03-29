package kotlinx.cbor

import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.model.CborFloat
import kotlinx.cbor.model.CborOther
import kotlinx.cbor.model.CborOtherType
import kotlinx.cbor.model.CborSimpleValue
import kotlinx.cbor.model.CborSimpleValueType
import kotlinx.cbor.model.CborTag
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import kotlin.test.assertEquals
import kotlin.test.assertTrue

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
                "f818" to CborSimpleValue(24),
                "f819" to CborSimpleValue(25),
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
        runBlocking {
            val (hex, expectedValue) = arguments
            val writerAsync =
                async {
                    val bytes = hex.hexToByteArray()
                    val buffer = LongByteBuffer.wrap(bytes)
                    cborChannel.write(buffer)
                }
            val readerAsync = async { cborChannel.asCborDataItemFlow().first() }

            val deferreds = awaitAll(readerAsync, writerAsync)
            assertTrue(deferreds[0] is CborOther, "Expected CborOther, got ${deferreds[0]}")
            assertTrue(deferreds[1] is Unit, "Expected Unit, got ${deferreds[1]}")
            val readerResult = deferreds[0] as CborOther
            assertTrue(expectedValue.contentEquals(readerResult), "Expected $expectedValue, got $readerResult")
            println("readerResult: $readerResult, expectedValue: $expectedValue")
        }

    @ParameterizedTest
    @MethodSource("provideHexAndExpectedValues")
    fun testEncodeCborOther(arguments: Pair<String, CborOther>) =
        runBlocking {
            val (expectedHex, value) = arguments
            val writerAsync = async { cborChannel.write(value) }
            val readerAsync = async { cborChannel.asByteBufferFlow().first() }

            val deferreds = awaitAll(readerAsync, writerAsync)
            assertTrue(deferreds[0] is LongByteBuffer, "Expected LongByteBuffer, got ${deferreds[0]}")
            assertTrue(deferreds[1] is Unit, "Expected Unit, got ${deferreds[1]}")
            val encodedBuffer = deferreds[0] as LongByteBuffer
            var encodedHex = ""
            while (encodedBuffer.hasRemaining()) {
                encodedHex += encodedBuffer.get().toHexString()
            }
            assertEquals(expectedHex, encodedHex, "Expected $expectedHex, got $encodedHex")
        }

    @ParameterizedTest
    @MethodSource("provideHexAndExpectedValues")
    fun testEncodeCborOtherPreAllocate(arguments: Pair<String, CborOther>) =
        runBlocking {
            val (expectedHex, value) = arguments
            val writerAsync = async { cborChannel.write(value, LongByteBuffer.allocate(128)) }
            val readerAsync = async { cborChannel.asByteBufferFlow().first() }

            val deferreds = awaitAll(readerAsync, writerAsync)
            assertTrue(deferreds[0] is LongByteBuffer, "Expected LongByteBuffer, got ${deferreds[0]}")
            assertTrue(deferreds[1] is Unit, "Expected Unit, got ${deferreds[1]}")
            val encodedBuffer = deferreds[0] as LongByteBuffer
            var encodedHex = ""
            while (encodedBuffer.hasRemaining()) {
                encodedHex += encodedBuffer.get().toHexString()
            }
            assertEquals(expectedHex, encodedHex, "Expected $expectedHex, got $encodedHex")
        }
}
