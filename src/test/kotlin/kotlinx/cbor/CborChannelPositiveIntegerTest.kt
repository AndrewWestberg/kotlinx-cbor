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
import java.math.BigInteger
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
                Pair("00", PositiveInteger(BigInteger.ZERO)),
                Pair("01", PositiveInteger(BigInteger.ONE)),
                Pair("0a", PositiveInteger(BigInteger.TEN)),
                Pair("17", PositiveInteger(23.toBigInteger())),
                Pair("1818", PositiveInteger(24.toBigInteger())),
                Pair("1819", PositiveInteger(25.toBigInteger())),
                Pair("1864", PositiveInteger(100.toBigInteger())),
                Pair("1903e8", PositiveInteger(1000.toBigInteger())),
                Pair("1a000f4240", PositiveInteger(1000000.toBigInteger())),
                Pair("1b000000e8d4a51000", PositiveInteger(1000000000000.toBigInteger())),
                Pair("1b8ac7230489e80000", PositiveInteger("10000000000000000000".toBigInteger())),
                Pair("1bffffffffffffffff", PositiveInteger("18446744073709551615".toBigInteger())),
                Pair("c000", PositiveInteger(BigInteger.ZERO, CborTag(0uL))),
                Pair("c101", PositiveInteger(BigInteger.ONE, CborTag(1uL))),
                Pair(
                    "d98235d910e1da499602d21b595c05faa0542679",
                    PositiveInteger("6439028141222798969".toBigInteger(), CborTag(1234567890uL, CborTag(4321uL, CborTag(33333uL))))
                ),
                Pair(
                    "1b00000000001d15b9",
                    PositiveInteger(
                        1906105.toBigInteger(),
                        tag = null,
                        cbor = MemorySegment.ofArray("1b00000000001d15b9".hexToByteArray())
                    )
                ),
                Pair(
                    "db00000000001d15b91a001d15b9",
                    PositiveInteger(
                        1906105.toBigInteger(),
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
