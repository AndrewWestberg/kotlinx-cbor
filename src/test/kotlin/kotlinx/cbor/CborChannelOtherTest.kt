package kotlinx.cbor

import kotlinx.cbor.model.CborFloat
import kotlinx.cbor.model.CborOther
import kotlinx.cbor.model.CborOtherType
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.nio.ByteBuffer
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CborChannelOtherTest {
    companion object {
        // share the same channel across all tests so we can test multiple reads and writes
        private val cborChannel = CborChannel(16384L)

        @JvmStatic
        fun provideHexAndExpectedValues() =
            listOf(
//                Pair("f0", CborSimpleValue(16u)),
//                Pair("f1", CborSimpleValue(17u)),
//                Pair("f2", CborSimpleValue(18u)),
//                Pair("f3", CborSimpleValue(19u)),
//                Pair("f4", CborSimpleValue.FALSE),
//                Pair("f5", CborSimpleValue.TRUE),
//                Pair("f6", CborSimpleValue.NULL),
//                Pair("f7", CborSimpleValue.UNDEFINED),
//                Pair("f818", CborSimpleValue(24u)),
//                Pair("f819", CborSimpleValue(25u)),
//                Pair("f8ff", CborSimpleValue(0xffu)),
//                Pair("d904d2f5", CborSimpleValue(CborSimpleValueType.TRUE, tag = CborTag(1234u))),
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
            )
    }

//    @ParameterizedTest
//    @MethodSource("provideHexAndExpectedValues")
//    fun testDecodeCborOther(arguments: Pair<String, CborOther>) =
//        runBlocking {
//            val (hex, expectedValue) = arguments
//            val writerAsync =
//                async {
//                    val bytes = hex.hexToByteArray()
//                    val buffer = ByteBuffer.wrap(bytes)
//                    cborChannel.write(buffer)
//                }
//            val readerAsync = async { cborChannel.asCborDataItemFlow().first() }
//
//            val deferreds = awaitAll(readerAsync, writerAsync)
//            assertTrue(deferreds[0] is CborOther, "Expected CborOther, got ${deferreds[0]}")
//            assertTrue(deferreds[1] is Unit, "Expected Unit, got ${deferreds[1]}")
//            val readerResult = deferreds[0] as CborSimpleValue
//            assertEquals(expectedValue, readerResult, "Expected $expectedValue, got $readerResult")
//            println("readerResult: $readerResult, expectedValue: $expectedValue")
//        }

    @ParameterizedTest
    @MethodSource("provideHexAndExpectedValues")
    fun testEncodeCborOther(arguments: Pair<String, CborOther>) =
        runBlocking {
            val (expectedHex, value) = arguments
            val writerAsync = async { cborChannel.write(value) }
            val readerAsync = async { cborChannel.asByteBufferFlow().first() }

            val deferreds = awaitAll(readerAsync, writerAsync)
            assertTrue(deferreds[0] is ByteBuffer, "Expected ByteBuffer, got ${deferreds[0]}")
            assertTrue(deferreds[1] is Unit, "Expected Unit, got ${deferreds[1]}")
            val encodedBuffer = deferreds[0] as ByteBuffer
            var encodedHex = ""
            while (encodedBuffer.hasRemaining()) {
                encodedHex += encodedBuffer.get().toHexString()
            }
            assertEquals(expectedHex, encodedHex, "Expected $expectedHex, got $encodedHex")
        }

//    @ParameterizedTest
//    @MethodSource("provideHexAndExpectedValues")
//    fun testEncodeCborOtherPreAllocate(arguments: Pair<String, CborOther>) =
//        runBlocking {
//            val (expectedHex, value) = arguments
//            val writerAsync = async { cborChannel.write(value, ByteBuffer.allocate(128)) }
//            val readerAsync = async { cborChannel.asByteBufferFlow().first() }
//
//            val deferreds = awaitAll(readerAsync, writerAsync)
//            assertTrue(deferreds[0] is ByteBuffer, "Expected ByteBuffer, got ${deferreds[0]}")
//            assertTrue(deferreds[1] is Unit, "Expected Unit, got ${deferreds[1]}")
//            val encodedBuffer = deferreds[0] as ByteBuffer
//            var encodedHex = ""
//            while (encodedBuffer.hasRemaining()) {
//                encodedHex += encodedBuffer.get().toHexString()
//            }
//            assertEquals(expectedHex, encodedHex, "Expected $expectedHex, got $encodedHex")
//        }
}
