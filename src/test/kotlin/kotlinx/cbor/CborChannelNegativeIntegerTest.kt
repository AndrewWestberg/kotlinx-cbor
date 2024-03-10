package kotlinx.cbor

import kotlinx.cbor.model.NegativeInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.nio.ByteBuffer
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CborChannelNegativeIntegerTest {
    companion object {
        // share the same channel across all tests so we can test multiple reads and writes
        private val cborChannel = CborChannel(16384L)

        @JvmStatic
        fun provideHexAndExpectedValues() =
            listOf(
                Pair("20", NegativeInteger("-1".toBigInteger())),
                Pair("29", NegativeInteger("-10".toBigInteger())),
                Pair("36", NegativeInteger("-23".toBigInteger())),
                Pair("37", NegativeInteger("-24".toBigInteger())),
                Pair("3818", NegativeInteger("-25".toBigInteger())),
                Pair("3863", NegativeInteger("-100".toBigInteger())),
                Pair("3903e7", NegativeInteger("-1000".toBigInteger())),
                Pair("3a0001869f", NegativeInteger("-100000".toBigInteger())),
                Pair("3b000000e8d4a50fff", NegativeInteger("-1000000000000".toBigInteger())),
                Pair("3b8ac7230489e7ffff", NegativeInteger("-10000000000000000000".toBigInteger())),
                Pair("3bfffffffffffffffe", NegativeInteger("-18446744073709551615".toBigInteger())),
                Pair("3bffffffffffffffff", NegativeInteger("-18446744073709551616".toBigInteger())),
            )
    }

    @ParameterizedTest
    @MethodSource("provideHexAndExpectedValues")
    fun testDecodeNegativeInteger(arguments: Pair<String, NegativeInteger>) =
        runBlocking {
            val (hex, expectedValue) = arguments
            val writerAsync =
                async {
                    val bytes = hex.hexToByteArray()
                    val buffer = ByteBuffer.wrap(bytes)
                    cborChannel.write(buffer)
                }
            val readerAsync = async { cborChannel.asCborDataItemFlow().first() }

            val deferreds = awaitAll(readerAsync, writerAsync)
            assertTrue(deferreds[0] is NegativeInteger, "Expected NegativeInteger, got ${deferreds[0]}")
            assertTrue(deferreds[1] is Unit, "Expected Unit, got ${deferreds[1]}")
            val readerResult = deferreds[0] as NegativeInteger
            assertEquals(expectedValue, readerResult, "Expected $expectedValue, got $readerResult")
        }

    @ParameterizedTest
    @MethodSource("provideHexAndExpectedValues")
    fun testEncodeNegativeInteger(arguments: Pair<String, NegativeInteger>) =
        runBlocking {
            val (expectedHex, value) = arguments
            val encodedBuffer = value.encodeCbor()
            var encodedHex = ""
            while (encodedBuffer.hasRemaining()) {
                encodedHex += encodedBuffer.get().toHexString()
            }
            assertEquals(expectedHex, encodedHex, "Expected $expectedHex, got $encodedHex")
        }

    @ParameterizedTest
    @MethodSource("provideHexAndExpectedValues")
    fun testEncodeNegativeIntegerPreAllocate(arguments: Pair<String, NegativeInteger>) =
        runBlocking {
            val (expectedHex, value) = arguments
            val writerAsync = async { cborChannel.write(value, ByteBuffer.allocate(128)) }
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
}
