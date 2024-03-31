package kotlinx.cbor

import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.ktx.cborMap
import kotlinx.cbor.model.*
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CborMapTest {
    companion object {
        // share the same channel across all tests so we can test multiple reads and writes
        private val cborChannel = CborChannel(16384L)

        @JvmStatic
        fun provideHexAndExpectedValues() =
            listOf(
                "a0" to CborMap(),
                "a201020304" to
                    CborMap(
                        mutableMapOf(
                            CborInteger(1) to CborInteger(2),
                            CborInteger(3) to CborInteger(4),
                        )
                    ),
                "a201020304" to
                    cborMap(canonical = true) {
                        add(CborInteger(3) to CborInteger(4))
                        add(CborInteger(1) to CborInteger(2))
                    },
                "a26161016162820203" to
                    CborMap(
                        mutableMapOf(
                            CborTextString("a") to CborInteger(1),
                            CborTextString("b") to
                                CborArray(
                                    mutableListOf(
                                        CborInteger(2),
                                        CborInteger(3),
                                    )
                                )
                        ),
                    ),
                "a56161614161626142616361436164614461656145" to
                    CborMap(
                        mutableMapOf(
                            CborTextString("a") to CborTextString("A"),
                            CborTextString("b") to CborTextString("B"),
                            CborTextString("c") to CborTextString("C"),
                            CborTextString("d") to CborTextString("D"),
                            CborTextString("e") to CborTextString("E"),
                        )
                    ),
                "bf61610161629f0203ffff" to
                    CborMap(
                        mutableMapOf(
                            CborTextString("a") to CborInteger(1),
                            CborTextString("b") to
                                CborArray(
                                    mutableListOf(
                                        CborInteger(2),
                                        CborInteger(3),
                                    ),
                                    chunked = true
                                )
                        ),
                        chunked = true
                    ),
                "bf6346756ef563416d7421ff" to
                    CborMap(
                        mutableMapOf(
                            CborTextString("Fun") to CborSimpleValue.TRUE,
                            CborTextString("Amt") to CborInteger(-2),
                        ),
                        chunked = true
                    ),
                "bf6346756ef563416d7421ff" to
                    CborMap(
                        chunked = true,
                        chunkWriterFlow =
                            flow {
                                emit(CborTextString("Fun") to CborSimpleValue.TRUE)
                                emit(CborTextString("Amt") to CborInteger(-2))
                            }
                    ),
            )
    }

    @ParameterizedTest
    @MethodSource("provideHexAndExpectedValues")
    fun testDecodeCborMap(arguments: Pair<String, CborMap>) =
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
            assertTrue(deferreds[0] is CborMap, "Expected CborMap, got ${deferreds[0]}")
            assertTrue(deferreds[1] is Unit, "Expected Unit, got ${deferreds[1]}")
            val readerResult = deferreds[0] as CborMap
            if (hex.startsWith("bf", ignoreCase = true)) {
                assertTrue(readerResult.chunked, "Expected chunked map, got non-chunked map")
                val expectedBuf = LongByteBuffer.allocate(128)
                val readerResultBuf = LongByteBuffer.allocate(128)
                assertEquals(
                    expectedValue.encodeCbor(expectedBuf),
                    readerResult.encodeCbor(readerResultBuf),
                    "Expected $expectedValue, got $readerResult"
                )
            } else {
                assertEquals(
                    expectedValue.encodeCbor(),
                    readerResult.encodeCbor(),
                    "Expected $expectedValue, got $readerResult"
                )
            }
            assertEquals(cborChannel.readPos, cborChannel.writePos, "Expected readPos to equal writePos")
        }

    @ParameterizedTest
    @MethodSource("provideHexAndExpectedValues")
    fun testEncodeCborMap(arguments: Pair<String, CborMap>) =
        runBlocking {
            val (expectedHex, value) = arguments

            if (expectedHex.contains("bf", ignoreCase = true)) {
                // since we're not pre-allocating, we can skip this chunked test case
                println("Skipping chunked test case for $expectedHex when not pre-allocating")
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
    fun testEncodeCborMapPreAllocate(arguments: Pair<String, CborMap>) =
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
}
