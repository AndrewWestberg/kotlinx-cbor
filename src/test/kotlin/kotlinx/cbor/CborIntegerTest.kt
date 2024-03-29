package kotlinx.cbor

import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.model.CborInteger
import kotlinx.cbor.model.CborTag
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.lang.foreign.MemorySegment
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CborIntegerTest {
    companion object {
        // share the same channel across all tests so we can test multiple reads and writes
        private val cborChannel = CborChannel(16384L)

        @JvmStatic
        fun provideHexAndExpectedValues() =
            listOf(
                // positive integer tests
                Pair("00", CborInteger(0)),
                Pair("01", CborInteger(1)),
                Pair("0a", CborInteger(10)),
                Pair("17", CborInteger(23)),
                Pair("1818", CborInteger(24)),
                Pair("1819", CborInteger(25)),
                Pair("1864", CborInteger(100)),
                Pair("1903e8", CborInteger(1000)),
                Pair("1a000f4240", CborInteger(1000000)),
                Pair("1b000000e8d4a51000", CborInteger(1000000000000)),
                Pair("1b8ac7230489e80000", CborInteger("10000000000000000000")),
                Pair("1bffffffffffffffff", CborInteger("18446744073709551615")),
                Pair("c000", CborInteger(0, CborTag(0uL))),
                Pair("c101", CborInteger(1, CborTag(1uL))),
                Pair(
                    "d98235d910e1da499602d21b595c05faa0542679",
                    CborInteger("6439028141222798969", CborTag(1234567890uL, CborTag(4321uL, CborTag(33333uL))))
                ),
                Pair(
                    "1b00000000001d15b9",
                    CborInteger(
                        1906105,
                        tag = null,
                        cbor = MemorySegment.ofArray("1b00000000001d15b9".hexToByteArray())
                    )
                ),
                Pair(
                    "db00000000001d15b91a001d15b9",
                    CborInteger(
                        1906105,
                        tag =
                            CborTag(
                                1906105uL,
                                tag = null,
                                cbor = MemorySegment.ofArray("db00000000001d15b9".hexToByteArray())
                            )
                    )
                ),
                // negative integer tests
                Pair("20", CborInteger("-1")),
                Pair("29", CborInteger("-10")),
                Pair("36", CborInteger("-23")),
                Pair("37", CborInteger("-24")),
                Pair("3818", CborInteger("-25")),
                Pair("3863", CborInteger("-100")),
                Pair("3903e7", CborInteger("-1000")),
                Pair("3a0001869f", CborInteger("-100000")),
                Pair("3b000000e8d4a50fff", CborInteger("-1000000000000")),
                Pair("3b8ac7230489e7ffff", CborInteger("-10000000000000000000")),
                Pair("3bfffffffffffffffe", CborInteger("-18446744073709551615")),
                Pair("3bffffffffffffffff", CborInteger("-18446744073709551616")),
            )
    }

    @ParameterizedTest
    @MethodSource("provideHexAndExpectedValues")
    fun testDecodeInteger(arguments: Pair<String, CborInteger>) =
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
            assertTrue(deferreds[0] is CborInteger, "Expected CborInteger, got ${deferreds[0]}")
            assertTrue(deferreds[1] is Unit, "Expected Unit, got ${deferreds[1]}")
            val readerResult = deferreds[0] as CborInteger
            assertTrue(expectedValue.contentEquals(readerResult), "Expected $expectedValue, got $readerResult")
        }

    @ParameterizedTest
    @MethodSource("provideHexAndExpectedValues")
    fun testEncodeInteger(arguments: Pair<String, CborInteger>) =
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
    fun testEncodeIntegerPreAllocate(arguments: Pair<String, CborInteger>) =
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
