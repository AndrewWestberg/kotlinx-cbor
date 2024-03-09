package kotlinx.cbor

import kotlinx.cbor.model.CborTag
import kotlinx.cbor.model.PositiveInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.lang.foreign.MemorySegment
import java.nio.ByteBuffer
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CborChannelPositiveIntegerTest {
    companion object {
        // share the same channel across all tests so we can test multiple reads and writes
        private val cborChannel = CborChannel(16384L)

        @JvmStatic
        fun provideHexAndExpectedValues() =
            listOf(
                // direct positive integer
                Pair("00", PositiveInteger(0uL)),
                // direct positive integer
                Pair("01", PositiveInteger(1uL)),
                // direct positive integer
                Pair("0a", PositiveInteger(10uL)),
                // direct positive integer
                Pair("17", PositiveInteger(23uL)),
                // 1-byte positive integer
                Pair("1818", PositiveInteger(24uL)),
                // 1-byte positive integer
                Pair("1819", PositiveInteger(25uL)),
                // 1-byte positive integer
                Pair("1864", PositiveInteger(100uL)),
                // 2-byte positive integer
                Pair("1903e8", PositiveInteger(1000uL)),
                // 4-byte positive integer
                Pair("1a000f4240", PositiveInteger(1000000uL)),
                // 8-byte positive integer
                Pair("1b000000e8d4a51000", PositiveInteger(1000000000000uL)),
                // 8-byte positive integer with long overflow
                Pair("1b8ac7230489e80000", PositiveInteger(10000000000000000000uL)),
                // 8-byte positive integer with max value minus 1
                Pair("1bffffffffffffffff", PositiveInteger(18446744073709551615uL)),
                // 1-byte positive integer with a tag
                Pair("c000", PositiveInteger(0uL, CborTag(0uL))),
                // 1-byte positive integer with a tag
                Pair("c101", PositiveInteger(1uL, CborTag(1uL))),
                // nested tags
                Pair(
                    "d98235d910e1da499602d21b595c05faa0542679",
                    PositiveInteger(6439028141222798969uL, CborTag(1234567890uL, CborTag(4321uL, CborTag(33333uL))))
                ),
                // 8-byte positive integer that could have been encoded as a 4-byte positive integer
                Pair(
                    "1b00000000001d15b9",
                    PositiveInteger(
                        1906105uL,
                        tag = null,
                        cbor = MemorySegment.ofArray("1b00000000001d15b9".hexToByteArray())
                    )
                ),
                // 8-byte positive integer that has a tag that could have been encoded as a 4-byte positive integer
                Pair(
                    "db00000000001d15b91a001d15b9",
                    PositiveInteger(
                        1906105uL,
                        tag = CborTag(1906105uL, tag = null, cbor = MemorySegment.ofArray("db00000000001d15b9".hexToByteArray()))
                    )
                )
            )
    }

    @ParameterizedTest
    @MethodSource("provideHexAndExpectedValues")
    fun testDecodePositiveInteger(arguments: Pair<String, PositiveInteger>) =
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
            assertTrue(deferreds[0] is PositiveInteger, "Expected PositiveInteger, got ${deferreds[0]}")
            assertTrue(deferreds[1] is Unit, "Expected Unit, got ${deferreds[1]}")
            val readerResult = deferreds[0] as PositiveInteger
            assertEquals(expectedValue, readerResult, "Expected $expectedValue, got $readerResult")
        }

    @ParameterizedTest
    @MethodSource("provideHexAndExpectedValues")
    fun testEncodePositiveInteger(arguments: Pair<String, PositiveInteger>) =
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
    fun testEncodePositiveIntegerPreAllocate(arguments: Pair<String, PositiveInteger>) =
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
