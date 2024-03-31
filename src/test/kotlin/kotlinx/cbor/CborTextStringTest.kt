package kotlinx.cbor

import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.model.CborTag
import kotlinx.cbor.model.CborTextString
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CborTextStringTest {
    companion object {
        // share the same channel across all tests so we can test multiple reads and writes
        private val cborChannel = CborChannel(16384L)

        @JvmStatic
        fun provideHexAndExpectedValues() =
            listOf(
                "c074323031332d30332d32315432303a30343a30305a" to CborTextString("2013-03-21T20:04:00Z", CborTag(0uL)),
                "d82076687474703a2f2f7777772e6578616d706c652e636f6d" to
                    CborTextString(
                        "http://www.example.com",
                        CborTag(32uL)
                    ),
                "60" to CborTextString(""),
                "6161" to CborTextString("a"),
                "6449455446" to CborTextString("IETF"),
                "62225c" to CborTextString("\"\\"),
                "62c3bc" to CborTextString("\u00fc"),
                "62c3bc" to CborTextString("ü"),
                "63e6b0b4" to CborTextString("\u6c34"),
                "63e6b0b4" to CborTextString("水"),
                "64f0908591" to CborTextString("\ud800\udd51"),
                "64f0908591" to CborTextString("𐅑"),
                "7fff" to CborTextString(chunked = true),
            )
    }

    @ParameterizedTest
    @MethodSource("provideHexAndExpectedValues")
    fun testDecodeCborTextString(arguments: Pair<String, CborTextString>) =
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
            assertTrue(deferreds[0] is CborTextString, "Expected CborTextString, got ${deferreds[0]}")
            assertTrue(deferreds[1] is Unit, "Expected Unit, got ${deferreds[1]}")
            val readerResult = deferreds[0] as CborTextString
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
    fun testEncodeCborTextString(arguments: Pair<String, CborTextString>) =
        runBlocking {
            val (expectedHex, value) = arguments

            if (expectedHex.startsWith("7f", ignoreCase = true)) {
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
    fun testEncodeCborTextStringPreAllocate(arguments: Pair<String, CborTextString>) =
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

    @Test
    fun testStreamingTextStringWrite() =
        runBlocking {
            val writerAsync =
                async {
                    val chunkedCborTextString =
                        CborTextString(
                            chunked = true,
                            chunkWriterFlow =
                                flow {
                                    emit(CborTextString("stream"))
                                    emit(CborTextString("ing"))
                                }
                        )

                    cborChannel.write(chunkedCborTextString, LongByteBuffer.allocate(128))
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
            assertEquals(
                "7f6673747265616d63696e67ff",
                encodedHex,
                "Expected 7f6673747265616d63696e67ff, got $encodedHex"
            )
            val readerResult = deferreds[2] as CborTextString
            assertTrue(readerResult.chunked, "Expected chunked to be true, got ${readerResult.chunked}")
            assertEquals(2, readerResult.chunks.size, "Expected 2 chunks, got ${readerResult.chunks.size}")

            assertEquals(cborChannel.readPos, cborChannel.writePos, "Expected readPos to equal writePos")
        }

    @Test
    fun testStreamingTextStringRead() =
        runBlocking {
            val writerAsync =
                async {
                    cborChannel.write(LongByteBuffer.wrap("7f6673747265616d63696e67ff".hexToByteArray()))
                }
            val readerAsync = async { cborChannel.asCborDataItemFlow().first() }

            val deferreds = awaitAll(readerAsync, writerAsync)
            assertTrue(deferreds[0] is CborTextString, "Expected CborTextString, got ${deferreds[0]}")
            assertTrue(deferreds[1] is Unit, "Expected Unit, got ${deferreds[1]}")
            val readerResult = deferreds[0] as CborTextString
            println("readerResult: $readerResult")
            assertTrue(readerResult.chunked, "Expected chunked to be true, got ${readerResult.chunked}")
            assertEquals(2, readerResult.chunks.size, "Expected 2 chunks, got ${readerResult.chunks.size}")
            assertEquals(
                CborTextString("stream").encodeCbor(),
                readerResult.chunks[0].encodeCbor(),
                "Expected CborTextString, got ${readerResult.chunks[0]}"
            )
            assertEquals(
                CborTextString("ing").encodeCbor(),
                readerResult.chunks[1].encodeCbor(),
                "Expected CborTextString, got ${readerResult.chunks[1]}"
            )
            assertEquals(cborChannel.readPos, cborChannel.writePos, "Expected readPos to equal writePos")
        }

    @Test
    fun testStreamingTextStringReadUnchunked() =
        runBlocking {
            val writerAsync =
                async { cborChannel.write(LongByteBuffer.wrap("7f6673747265616d63696e67ff".hexToByteArray())) }
            val readerAsync = async { cborChannel.asCborDataItemFlow().first() }

            val deferreds = awaitAll(readerAsync, writerAsync)
            assertTrue(deferreds[0] is CborTextString, "Expected CborTextString, got ${deferreds[0]}")
            assertTrue(deferreds[1] is Unit, "Expected Unit, got ${deferreds[1]}")
            val readerResult = deferreds[0] as CborTextString
            assertTrue(readerResult.chunked, "Expected chunked to be true, got ${readerResult.chunked}")
            val unchunked = readerResult.unchunked()
            val expected = CborTextString("streaming")
            assertEquals(expected, unchunked, "Expected $expected, got $unchunked")
            assertEquals(cborChannel.readPos, cborChannel.writePos, "Expected readPos to equal writePos")
        }

    @Test
    fun testStreamingTextStringReadUnconsumed() =
        runBlocking {
            val writerAsync =
                async {
                    cborChannel.write(
                        LongByteBuffer.wrap("7f6673747265616d63696e67ffd82076687474703a2f2f7777772e6578616d706c652e636f6d".hexToByteArray())
                    )
                }
            val readerAsync = async { cborChannel.asCborDataItemFlow().first() }
            val readerAsync2 = async(start = CoroutineStart.LAZY) { cborChannel.asCborDataItemFlow().first() }

            val deferreds = awaitAll(readerAsync, writerAsync)
            assertTrue(deferreds[0] is CborTextString, "Expected CborTextString, got ${deferreds[0]}")
            assertTrue(deferreds[1] is Unit, "Expected Unit, got ${deferreds[1]}")
            val readerResult = deferreds[0] as CborTextString
            assertTrue(readerResult.chunked, "Expected chunked to be true, got ${readerResult.chunked}")
            val unchunked = readerResult.unchunked()
            val expected = CborTextString("streaming")
            assertEquals(expected, unchunked, "Expected $expected, got $unchunked")

            val secondTextString = readerAsync2.await() as CborTextString
            assertEquals(
                CborTextString("http://www.example.com", CborTag(32uL)).encodeCbor(),
                secondTextString.encodeCbor(),
                "Expected CborTextString, got $secondTextString"
            )
            assertEquals(cborChannel.readPos, cborChannel.writePos, "Expected readPos to equal writePos")
        }
}
