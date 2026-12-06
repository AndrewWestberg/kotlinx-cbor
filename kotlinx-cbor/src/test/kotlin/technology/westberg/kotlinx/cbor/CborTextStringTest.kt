package technology.westberg.kotlinx.cbor

import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.model.CborTag
import technology.westberg.kotlinx.cbor.model.CborTextString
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
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CborTextStringTest {
    companion object {
        // share the same channel across all tests so we can test multiple reads and writes
        private val cborChannel = CborChannel(16384L)

        @JvmStatic
        fun provideHexAndExpectedValues() =
            listOf(
                "7fff" to CborTextString(chunked = true),
            )
    }

    @ParameterizedTest
    @MethodSource("provideHexAndExpectedValues")
    fun testDecodeCborTextString(arguments: Pair<String, CborTextString>): Unit =
        cborChannel.assertChannelDecode(arguments) { expectedValue, readerResult ->
            if (expectedValue.chunked) {
                assertTrue(readerResult.chunked, "Expected chunked to be true, got ${readerResult.chunked}")
                assertEquals(0, readerResult.chunks.size, "Expected 0 chunks, got ${readerResult.chunks.size}")
            } else {
                assertEquals(expectedValue.encodeCbor(), readerResult.encodeCbor(), "Expected $expectedValue, got $readerResult")
            }
        }

    @ParameterizedTest
    @MethodSource("provideHexAndExpectedValues")
    fun testEncodeCborTextString(arguments: Pair<String, CborTextString>): Unit =
        cborChannel.assertChannelEncode(arguments)

    @Test
    fun testStreamingTextStringWrite() =
        runBlocking {
            val readerAsync = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { cborChannel.asByteBufferFlow().first() }
            val readerAsync2 = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { cborChannel.asCborDataItemFlow().first() }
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

                    cborChannel.write(chunkedCborTextString)
                }

            val deferreds = awaitAll(readerAsync, writerAsync, readerAsync2)
            assertTrue(deferreds[0] is LongByteBuffer, "Expected LongByteBuffer, got ${deferreds[0]}")
            assertTrue(deferreds[1] is Unit, "Expected Unit, got ${deferreds[1]}")
            val encodedBuffer = deferreds[0] as LongByteBuffer
            val encodedHex = encodedBuffer.hex()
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

    @Test
    fun testInvalidChunksThrowCborExceptionAcrossModelDiagnosticAndEncoders(): Unit =
        runBlocking {
            assertFailsWith<IllegalArgumentException> {
                CborTextString("definite").unchunked()
            }

            fun invalidCandidates(): List<CborTextString> =
                listOf(
                    CborTextString(
                        chunked = true,
                        chunks = mutableListOf(CborTextString("hello", tag = CborTag(32uL))),
                    ),
                    CborTextString(
                        chunked = true,
                        chunks = mutableListOf(CborTextString(chunked = true, chunks = mutableListOf(CborTextString("hello")))),
                    ),
                    CborTextString(
                        chunked = true,
                        chunkWriterFlow = flow { emit(CborTextString("hello", tag = CborTag(32uL))) },
                    ),
                    CborTextString(
                        chunked = true,
                        chunkWriterFlow = flow { emit(CborTextString(chunked = true)) },
                    ),
                )

            for (item in invalidCandidates()) {
                assertFailsWith<CborException> { item.value }
            }
            for (item in invalidCandidates()) {
                assertFailsWith<CborException> { item.unchunked() }
            }
            for (item in invalidCandidates()) {
                assertFailsWith<CborException> { item.hashCode() }
            }
            for (item in invalidCandidates()) {
                assertFailsWith<CborException> { item == CborTextString("hello") }
            }
            for (item in invalidCandidates()) {
                assertFailsWith<CborException> { item.encodedSize() }
            }
            for (item in invalidCandidates()) {
                assertFailsWith<CborException> { item.encodeCbor() }
            }
            for (item in invalidCandidates()) {
                assertFailsWith<CborException> { item.encodeCbor(LongByteBuffer.allocate(64)) }
            }
            for (item in invalidCandidates()) {
                assertFailsWith<CborException> { item.toDiagnosticString() }
            }

            val listInvalidVariants =
                listOf(
                    CborTextString(
                        chunked = true,
                        chunks = mutableListOf(CborTextString("hello", tag = CborTag(32uL))),
                    ),
                    CborTextString(
                        chunked = true,
                        chunks = mutableListOf(CborTextString(chunked = true, chunks = mutableListOf(CborTextString("hello")))),
                    ),
                )
            for (bad in listInvalidVariants) {
                assertFailsWith<CborException> { Cbor.encodeToByteArray(bad) }
                assertFailsWith<CborException> { Cbor.CORE_DETERMINISTIC.encodeToByteArray(bad) }
                val outBuf = LongByteBuffer.allocate(64)
                assertFailsWith<CborException> { Cbor.DEFAULT.encode(bad, outBuf) }
                val detBuf = LongByteBuffer.allocate(64)
                assertFailsWith<CborException> { Cbor.CORE_DETERMINISTIC.encode(bad, detBuf) }
                CborGenerator().use { gen ->
                    assertFailsWith<CborException> { gen.writeDataItemBlocking(bad) }
                }
            }
        }
}
