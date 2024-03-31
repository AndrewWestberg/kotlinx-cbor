package kotlinx.cbor

import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
import kotlinx.cbor.model.CborByteString
import kotlinx.cbor.model.CborTag
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.lang.foreign.Arena
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CborByteStringTest {
    companion object {
        // share the same channel across all tests so we can test multiple reads and writes
        private val cborChannel = CborChannel(16384L)

        @JvmStatic
        fun provideHexAndExpectedValues() =
            listOf(
                "40" to CborByteString(LongByteBuffer.wrap("".hexToByteArray())),
                "4101" to CborByteString(LongByteBuffer.wrap("01".hexToByteArray())),
                "4401020304" to CborByteString(LongByteBuffer.wrap("01020304".hexToByteArray())),
                "d74401020304" to CborByteString(LongByteBuffer.wrap("01020304".hexToByteArray()), tag = CborTag(23uL)),
                "d818456449455446" to
                    CborByteString(
                        LongByteBuffer.wrap("6449455446".hexToByteArray()),
                        tag = CborTag(24uL)
                    ),
                "5fff" to CborByteString(chunked = true),
            )
    }

    @ParameterizedTest
    @MethodSource("provideHexAndExpectedValues")
    fun testDecodeCborByteString(arguments: Pair<String, CborByteString>) =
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
            assertTrue(deferreds[0] is CborByteString, "Expected CborByteString, got ${deferreds[0]}")
            assertTrue(deferreds[1] is Unit, "Expected Unit, got ${deferreds[1]}")
            val readerResult = deferreds[0] as CborByteString
            if (expectedValue.chunked) {
                // test the one empty case chunked
                assertTrue(readerResult.chunked, "Expected chunked to be true, got ${readerResult.chunked}")
                assertEquals(0, readerResult.chunks.size, "Expected 0 chunks, got ${readerResult.chunks.size}")
            } else {
                assertEquals(expectedValue.encodeCbor(), readerResult.encodeCbor(), "Expected $expectedValue, got $readerResult")
            }
            assertEquals(cborChannel.readPos, cborChannel.writePos, "Expected readPos to equal writePos")
        }

    @ParameterizedTest
    @MethodSource("provideHexAndExpectedValues")
    fun testEncodeCborByteString(arguments: Pair<String, CborByteString>) =
        runBlocking {
            val (expectedHex, value) = arguments

            if (expectedHex.startsWith("5f", ignoreCase = true)) {
                // since we're not pre-allocating, we can skip this chunked test case
                return@runBlocking
            }

            val writerAsync = async { cborChannel.write(value) }
            val readerAsync = async { cborChannel.asByteBufferFlow().first() }
            val readerAsync2 = async { cborChannel.asCborDataItemFlow().first() }

            val deferreds = awaitAll(readerAsync, writerAsync, readerAsync2)
            assertTrue(deferreds[0] is LongByteBuffer, "Expected LongByteBuffer, got ${deferreds[0]}")
            assertTrue(deferreds[1] is Unit, "Expected Unit, got ${deferreds[1]}")
            val encodedBuffer = deferreds[0] as LongByteBuffer
            var encodedHex = ""
            while (encodedBuffer.hasRemaining()) {
                encodedHex += encodedBuffer.get().toHexString()
            }
            assertEquals(expectedHex, encodedHex, "Expected $expectedHex, got $encodedHex")
            assertEquals(cborChannel.readPos, cborChannel.writePos, "Expected readPos to equal writePos")
        }

    @ParameterizedTest
    @MethodSource("provideHexAndExpectedValues")
    fun testEncodeCborByteStringPreAllocate(arguments: Pair<String, CborByteString>) =
        runBlocking {
            val (expectedHex, value) = arguments
            val writerAsync = async { cborChannel.write(value, LongByteBuffer.allocate(128)) }
            val readerAsync = async { cborChannel.asByteBufferFlow().first() }
            val readerAsync2 = async { cborChannel.asCborDataItemFlow().first() }

            val deferreds = awaitAll(readerAsync, writerAsync, readerAsync2)
            assertTrue(deferreds[0] is LongByteBuffer, "Expected LongByteBuffer, got ${deferreds[0]}")
            assertTrue(deferreds[1] is Unit, "Expected Unit, got ${deferreds[1]}")
            val encodedBuffer = deferreds[0] as LongByteBuffer
            var encodedHex = ""
            while (encodedBuffer.hasRemaining()) {
                encodedHex += encodedBuffer.get().toHexString()
            }
            assertEquals(expectedHex, encodedHex, "Expected $expectedHex, got $encodedHex")
            assertEquals(cborChannel.readPos, cborChannel.writePos, "Expected readPos to equal writePos")
        }

    @Disabled("This test is disabled because it takes a ton of memory to run")
    @Test
    fun testHugeByteString() =
        runBlocking {
            val cborChannel = CborChannel(3000000000L)
            val memorySegment = Arena.ofAuto().allocate(2147483648L)
            memorySegment.fill(0xfe.toByte())

            val hugeByteString = CborByteString(memorySegment.asLongByteBuffer())
            val writerAsync = async { cborChannel.write(hugeByteString) }
            val readerAsync = async { cborChannel.asByteBufferFlow().first() }
            val readerAsync2 = async { cborChannel.asCborDataItemFlow().first() }

            val deferreds = awaitAll(readerAsync, writerAsync, readerAsync2)
            assertTrue(deferreds[0] is LongByteBuffer, "Expected LongByteBuffer, got ${deferreds[0]}")
            assertTrue(deferreds[1] is Unit, "Expected Unit, got ${deferreds[1]}")
            val encodedBuffer = deferreds[0] as LongByteBuffer
            assertEquals(
                2147483653L,
                encodedBuffer.remaining(),
                "Expected 2147483648, got ${encodedBuffer.remaining()}"
            )
            assertEquals(cborChannel.readPos, cborChannel.writePos, "Expected readPos to equal writePos")
        }

    @Test
    fun testStreamingByteStringWrite() =
        runBlocking {
            val writerAsync =
                async {
                    val chunkedCborByteString =
                        CborByteString(
                            chunked = true,
                            chunkWriterFlow =
                                flow {
                                    emit(CborByteString(LongByteBuffer.wrap("01".hexToByteArray())))
                                    emit(CborByteString(LongByteBuffer.wrap("02".hexToByteArray())))
                                    emit(CborByteString(LongByteBuffer.wrap("03".hexToByteArray())))
                                }
                        )

                    cborChannel.write(chunkedCborByteString, LongByteBuffer.allocate(128))
                }

            val readerAsync = async { cborChannel.asByteBufferFlow().first() }
            val readerAsync2 = async { cborChannel.asCborDataItemFlow().first() }

            val deferreds = awaitAll(readerAsync, writerAsync, readerAsync2)
            assertTrue(deferreds[0] is LongByteBuffer, "Expected LongByteBuffer, got ${deferreds[0]}")
            assertTrue(deferreds[1] is Unit, "Expected Unit, got ${deferreds[1]}")
            val encodedBuffer = deferreds[0] as LongByteBuffer
            var encodedHex = ""
            while (encodedBuffer.hasRemaining()) {
                encodedHex += encodedBuffer.get().toHexString()
            }
            assertEquals("5f410141024103ff", encodedHex, "Expected 5f410141024103ff, got $encodedHex")
            val readerResult = deferreds[2] as CborByteString
            assertTrue(readerResult.chunked, "Expected chunked to be true, got ${readerResult.chunked}")
            assertEquals(3, readerResult.chunks.size, "Expected 3 chunks, got ${readerResult.chunks.size}")

            assertEquals(cborChannel.readPos, cborChannel.writePos, "Expected readPos to equal writePos")
        }

    @Test
    fun testStreamingByteStringRead() =
        runBlocking {
            val writerAsync =
                async {
                    cborChannel.write(LongByteBuffer.wrap("5f410141024103ff".hexToByteArray()))
                }
            val readerAsync = async { cborChannel.asCborDataItemFlow().first() }

            val deferreds = awaitAll(readerAsync, writerAsync)
            assertTrue(deferreds[0] is CborByteString, "Expected CborByteString, got ${deferreds[0]}")
            assertTrue(deferreds[1] is Unit, "Expected Unit, got ${deferreds[1]}")
            val readerResult = deferreds[0] as CborByteString
            assertTrue(readerResult.chunked, "Expected chunked to be true, got ${readerResult.chunked}")
            assertEquals(3, readerResult.chunks.size, "Expected 3 chunks, got ${readerResult.chunks.size}")
            assertEquals(
                CborByteString(LongByteBuffer.wrap("01".hexToByteArray())).encodeCbor(),
                readerResult.chunks[0].encodeCbor(),
                "Expected CborByteString, got ${readerResult.chunks[0]}"
            )
            assertEquals(
                CborByteString(LongByteBuffer.wrap("02".hexToByteArray())).encodeCbor(),
                readerResult.chunks[1].encodeCbor(),
                "Expected CborByteString, got ${readerResult.chunks[1]}"
            )
            assertEquals(
                CborByteString(LongByteBuffer.wrap("03".hexToByteArray())).encodeCbor(),
                readerResult.chunks[2].encodeCbor(),
                "Expected CborByteString, got ${readerResult.chunks[2]}"
            )
            assertEquals(cborChannel.readPos, cborChannel.writePos, "Expected readPos to equal writePos")
        }

    @Test
    fun testStreamingByteStringReadUnchunked() =
        runBlocking {
            val writerAsync = async { cborChannel.write(LongByteBuffer.wrap("5f410141024103ff".hexToByteArray())) }
            val readerAsync = async { cborChannel.asCborDataItemFlow().first() }

            val deferreds = awaitAll(readerAsync, writerAsync)
            assertTrue(deferreds[0] is CborByteString, "Expected CborByteString, got ${deferreds[0]}")
            assertTrue(deferreds[1] is Unit, "Expected Unit, got ${deferreds[1]}")
            val readerResult = deferreds[0] as CborByteString
            assertTrue(readerResult.chunked, "Expected chunked to be true, got ${readerResult.chunked}")
            val unchunked = readerResult.unchunked()
            val expected = CborByteString(LongByteBuffer.wrap("010203".hexToByteArray()))
            assertEquals(expected, unchunked, "Expected $expected, got $unchunked")
            assertEquals(cborChannel.readPos, cborChannel.writePos, "Expected readPos to equal writePos")
        }

    @Test
    fun testStreamingByteStringReadUnconsumed() =
        runBlocking {
            val writerAsync =
                async { cborChannel.write(LongByteBuffer.wrap("5f410141024103ffd818456449455446".hexToByteArray())) }
            val readerAsync = async { cborChannel.asCborDataItemFlow().first() }
            val readerAsync2 = async(start = CoroutineStart.LAZY) { cborChannel.asCborDataItemFlow().first() }

            val deferreds = awaitAll(readerAsync, writerAsync)
            assertTrue(deferreds[0] is CborByteString, "Expected CborByteString, got ${deferreds[0]}")
            assertTrue(deferreds[1] is Unit, "Expected Unit, got ${deferreds[1]}")
            val readerResult = deferreds[0] as CborByteString
            assertTrue(readerResult.chunked, "Expected chunked to be true, got ${readerResult.chunked}")
            val unchunked = readerResult.unchunked()
            val expected = CborByteString(LongByteBuffer.wrap("010203".hexToByteArray()))
            assertEquals(expected, unchunked, "Expected $expected, got $unchunked")

            val secondByteString = readerAsync2.await() as CborByteString
            assertEquals(
                CborByteString(LongByteBuffer.wrap("6449455446".hexToByteArray()), tag = CborTag(24uL)).encodeCbor(),
                secondByteString.encodeCbor(),
                "Expected CborByteString, got $secondByteString"
            )
            assertEquals(cborChannel.readPos, cborChannel.writePos, "Expected readPos to equal writePos")
        }
}
