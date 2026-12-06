package technology.westberg.kotlinx.cbor

import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborTag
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
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CborByteStringTest {
    private val cborChannel = CborChannel(16384L)

    companion object {
        @JvmStatic
        fun provideHexAndExpectedValues() =
            listOf(
                "4101" to CborByteString(LongByteBuffer.wrap("01".hexToByteArray())),
                "5fff" to CborByteString(chunked = true),
            )
    }

    @ParameterizedTest
    @MethodSource("provideHexAndExpectedValues")
    fun testDecodeCborByteString(arguments: Pair<String, CborByteString>): Unit =
        cborChannel.assertChannelDecode(arguments) { expectedValue, readerResult ->
            if (expectedValue.chunked) {
                assertTrue(readerResult.chunked, "Expected chunked to be true, got ${readerResult.chunked}")
                val chunks = assertNotNull(readerResult.chunks)
                assertEquals(0, chunks.size, "Expected 0 chunks, got ${chunks.size}")
            } else {
                assertEquals(expectedValue.encodeCbor(), readerResult.encodeCbor(), "Expected $expectedValue, got $readerResult")
            }
        }

    @ParameterizedTest
    @MethodSource("provideHexAndExpectedValues")
    fun testEncodeCborByteString(arguments: Pair<String, CborByteString>): Unit =
        cborChannel.assertChannelEncode(arguments)

    @Test
    fun testStreamingByteStringWrite() =
        runBlocking {
            val readerAsync = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { cborChannel.asByteBufferFlow().first() }
            val readerAsync2 = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { cborChannel.asCborDataItemFlow().first() }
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

                    cborChannel.write(chunkedCborByteString)
                }

            val deferreds = awaitAll(readerAsync, writerAsync, readerAsync2)
            assertTrue(deferreds[0] is LongByteBuffer, "Expected LongByteBuffer, got ${deferreds[0]}")
            assertTrue(deferreds[1] is Unit, "Expected Unit, got ${deferreds[1]}")
            val encodedHex = (deferreds[0] as LongByteBuffer).hex()
            assertEquals("5f410141024103ff", encodedHex, "Expected 5f410141024103ff, got $encodedHex")
            val readerResult = deferreds[2] as CborByteString
            assertTrue(readerResult.chunked, "Expected chunked to be true, got ${readerResult.chunked}")
            val chunks = assertNotNull(readerResult.chunks)
            assertEquals(3, chunks.size, "Expected 3 chunks, got ${chunks.size}")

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
            val chunks = assertNotNull(readerResult.chunks)
            assertEquals(3, chunks.size, "Expected 3 chunks, got ${chunks.size}")
            assertEquals(
                CborByteString(LongByteBuffer.wrap("01".hexToByteArray())).encodeCbor(),
                chunks[0].encodeCbor(),
                "Expected CborByteString, got ${chunks[0]}"
            )
            assertEquals(
                CborByteString(LongByteBuffer.wrap("02".hexToByteArray())).encodeCbor(),
                chunks[1].encodeCbor(),
                "Expected CborByteString, got ${chunks[1]}"
            )
            assertEquals(
                CborByteString(LongByteBuffer.wrap("03".hexToByteArray())).encodeCbor(),
                chunks[2].encodeCbor(),
                "Expected CborByteString, got ${chunks[2]}"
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

    @Test
    fun testChunkItemsMaterializesFlowAndRejectsTaggedOrChunkedSubchunks() {
        val definite = CborByteString(byteArrayOf(1, 2, 3))
        assertTrue(definite.chunkItems().isEmpty())

        val fromFlow =
            CborByteString(
                chunked = true,
                chunkWriterFlow =
                    flow {
                        emit(CborByteString(byteArrayOf(0x0a, 0x0b)))
                        emit(CborByteString(byteArrayOf(0x0c)))
                    },
            )
        assertEquals(listOf(2L, 1L), fromFlow.chunkItems().map { it.byteLength })
        assertEquals("0a0b0c", fromFlow.toByteArray().toHexString())

        val invalidNested =
            CborByteString(
                chunked = true,
                chunks = mutableListOf(CborByteString(byteArrayOf(1), tag = CborTag(24uL))),
            )
        assertFailsWith<CborException> {
            invalidNested.chunkItems()
        }
    }

    @Test
    fun testInvalidChunksThrowCborExceptionAcrossModelDiagnosticAndEncoders(): Unit =
        runBlocking {
            assertFailsWith<IllegalArgumentException> {
                CborByteString(byteArrayOf(1, 2)).unchunked()
            }

            fun invalidCandidates(): List<CborByteString> =
                listOf(
                    CborByteString(
                        chunked = true,
                        chunks = mutableListOf(CborByteString(byteArrayOf(1), tag = CborTag(24uL))),
                    ),
                    CborByteString(
                        chunked = true,
                        chunks = mutableListOf(CborByteString(chunked = true, chunks = mutableListOf(CborByteString(byteArrayOf(1))))),
                    ),
                    CborByteString(
                        chunked = true,
                        chunkWriterFlow = flow { emit(CborByteString(byteArrayOf(1), tag = CborTag(24uL))) },
                    ),
                    CborByteString(
                        chunked = true,
                        chunkWriterFlow = flow { emit(CborByteString(chunked = true)) },
                    ),
                    (Cbor.decodeFull("5f4101ff".hexToByteArray()) as CborByteString).also { parsed ->
                        parsed.chunks!!.add(CborByteString(byteArrayOf(2), tag = CborTag(24uL)))
                    },
                    (Cbor.decodeFull("5f4101ff".hexToByteArray()) as CborByteString).also { parsed ->
                        parsed.chunks!!.add(CborByteString(chunked = true))
                    },
                )

            for (item in invalidCandidates()) {
                assertFailsWith<CborException> { item.byteLength }
            }
            for (item in invalidCandidates()) {
                assertFailsWith<CborException> { item.toByteArray() }
            }
            for (item in invalidCandidates()) {
                assertFailsWith<CborException> { item.toLongByteBuffer() }
            }
            for (item in invalidCandidates()) {
                assertFailsWith<CborException> { item.unchunked() }
            }
            for (item in invalidCandidates()) {
                assertFailsWith<CborException> { item.chunkItems() }
            }
            for (item in invalidCandidates()) {
                assertFailsWith<CborException> { item.hashCode() }
            }
            for (item in invalidCandidates()) {
                assertFailsWith<CborException> { item == CborByteString(byteArrayOf(1)) }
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

            // Direct encoder paths (indefinite, definiteLengthsOnly, normalized bignum, canonical map key, segment target)
            val listInvalidVariants =
                listOf(
                    CborByteString(
                        chunked = true,
                        chunks = mutableListOf(CborByteString(byteArrayOf(1), tag = CborTag(24uL))),
                    ),
                    CborByteString(
                        chunked = true,
                        chunks = mutableListOf(CborByteString(chunked = true, chunks = mutableListOf(CborByteString(byteArrayOf(1))))),
                    ),
                )
            for (bad in listInvalidVariants) {
                assertFailsWith<CborException> { Cbor.encodeToByteArray(bad) }
                assertFailsWith<CborException> { Cbor.CORE_DETERMINISTIC.encodeToByteArray(bad) }
                val outBuf = LongByteBuffer.allocate(64)
                assertFailsWith<CborException> { Cbor.DEFAULT.encode(bad, outBuf) }
                val detBuf = LongByteBuffer.allocate(64)
                assertFailsWith<CborException> { Cbor.CORE_DETERMINISTIC.encode(bad, detBuf) }
                val bignumTagged =
                    CborByteString(
                        tag = CborTag(2uL),
                        chunked = true,
                        chunks = bad.chunks,
                    )
                assertFailsWith<CborException> { Cbor.CORE_DETERMINISTIC.encodeToByteArray(bignumTagged) }
                CborGenerator().use { gen ->
                    assertFailsWith<CborException> { gen.writeDataItemBlocking(bad) }
                }
            }
        }
}
