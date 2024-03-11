package kotlinx.cbor

import kotlinx.cbor.model.SimpleValue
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
                Pair("f0", SimpleValue(16u)),
                Pair("f1", SimpleValue(17u)),
                Pair("f2", SimpleValue(18u)),
                Pair("f3", SimpleValue(19u)),
                Pair("f4", SimpleValue.FALSE),
                Pair("f5", SimpleValue.TRUE),
                Pair("f6", SimpleValue.NULL),
                Pair("f7", SimpleValue.UNDEFINED),
                Pair("f818", SimpleValue(24u)),
                Pair("f819", SimpleValue(25u)),
                Pair("f8ff", SimpleValue(0xffu)),
            )
    }

    @ParameterizedTest
    @MethodSource("provideHexAndExpectedValues")
    fun testDecodeSimpleValue(arguments: Pair<String, SimpleValue>) =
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
            assertTrue(deferreds[0] is SimpleValue, "Expected SimpleValue, got ${deferreds[0]}")
            assertTrue(deferreds[1] is Unit, "Expected Unit, got ${deferreds[1]}")
            val readerResult = deferreds[0] as SimpleValue
            assertEquals(expectedValue, readerResult, "Expected $expectedValue, got $readerResult")
            println("readerResult: $readerResult, expectedValue: $expectedValue")
        }
}
