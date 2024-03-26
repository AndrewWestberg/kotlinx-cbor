package kotlinx.cbor

import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.ktx.cborArray
import kotlinx.cbor.model.CborArray
import kotlinx.cbor.model.CborByteString
import kotlinx.cbor.model.CborInteger
import kotlinx.cbor.model.CborMap
import kotlinx.cbor.model.CborTag
import kotlinx.cbor.model.CborTextString
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CborArrayTest {
    companion object {
        // share the same channel across all tests so we can test multiple reads and writes
        private val cborChannel = CborChannel(16384L)

        @JvmStatic
        fun provideHexAndExpectedValues() =
            listOf(
                "80" to CborArray(),
                "83010203" to
                    cborArray {
                        add(CborInteger(1))
                        add(CborInteger(2))
                        add(CborInteger(3))
                    },
                "8301820203820405" to
                    cborArray {
                        add(CborInteger(1))
                        add(
                            cborArray {
                                add(CborInteger(2))
                                add(CborInteger(3))
                            }
                        )
                        add(
                            cborArray {
                                add(CborInteger(4))
                                add(CborInteger(5))
                            }
                        )
                    },
                "98190102030405060708090a0b0c0d0e0f101112131415161718181819" to
                    CborArray(
                        mutableListOf(
                            CborInteger(1),
                            CborInteger(2),
                            CborInteger(3),
                            CborInteger(4),
                            CborInteger(5),
                            CborInteger(6),
                            CborInteger(7),
                            CborInteger(8),
                            CborInteger(9),
                            CborInteger(10),
                            CborInteger(11),
                            CborInteger(12),
                            CborInteger(13),
                            CborInteger(14),
                            CborInteger(15),
                            CborInteger(16),
                            CborInteger(17),
                            CborInteger(18),
                            CborInteger(19),
                            CborInteger(20),
                            CborInteger(21),
                            CborInteger(22),
                            CborInteger(23),
                            CborInteger(24),
                            CborInteger(25),
                        )
                    ),
                "9fff" to CborArray(chunked = true),
                "9f0102030405060708090a0b0c0d0e0f101112131415161718181819ff" to
                    CborArray(
                        chunked = true,
                        chunkWriterFlow =
                            flow {
                                emit(CborInteger(1))
                                emit(CborInteger(2))
                                emit(CborInteger(3))
                                emit(CborInteger(4))
                                emit(CborInteger(5))
                                emit(CborInteger(6))
                                emit(CborInteger(7))
                                emit(CborInteger(8))
                                emit(CborInteger(9))
                                emit(CborInteger(10))
                                emit(CborInteger(11))
                                emit(CborInteger(12))
                                emit(CborInteger(13))
                                emit(CborInteger(14))
                                emit(CborInteger(15))
                                emit(CborInteger(16))
                                emit(CborInteger(17))
                                emit(CborInteger(18))
                                emit(CborInteger(19))
                                emit(CborInteger(20))
                                emit(CborInteger(21))
                                emit(CborInteger(22))
                                emit(CborInteger(23))
                                emit(CborInteger(24))
                                emit(CborInteger(25))
                            }
                    ),
                "9f018202039f0405ffff" to
                    CborArray(
                        chunked = true,
                        chunkWriterFlow =
                            flow {
                                emit(CborInteger(1))
                                emit(
                                    CborArray(
                                        mutableListOf(
                                            CborInteger(2),
                                            CborInteger(3),
                                        )
                                    )
                                )
                                emit(
                                    CborArray(
                                        chunked = true,
                                        chunkWriterFlow =
                                            flow {
                                                emit(CborInteger(4))
                                                emit(CborInteger(5))
                                            }
                                    )
                                )
                            }
                    ),
                "9f01820203820405ff" to
                    CborArray(
                        chunked = true,
                        chunkWriterFlow =
                            flow {
                                emit(CborInteger(1))
                                emit(
                                    CborArray(
                                        mutableListOf(
                                            CborInteger(2),
                                            CborInteger(3),
                                        )
                                    )
                                )
                                emit(
                                    CborArray(
                                        mutableListOf(
                                            CborInteger(4),
                                            CborInteger(5),
                                        )
                                    )
                                )
                            }
                    ),
                "83018202039f0405ff" to
                    CborArray(
                        mutableListOf(
                            CborInteger(1),
                            CborArray(
                                mutableListOf(
                                    CborInteger(2),
                                    CborInteger(3),
                                )
                            ),
                            CborArray(
                                chunked = true,
                                chunkWriterFlow =
                                    flow {
                                        emit(CborInteger(4))
                                        emit(CborInteger(5))
                                    }
                            )
                        )
                    ),
                "83019f0203ff820405" to
                    CborArray(
                        mutableListOf(
                            CborInteger(1),
                            CborArray(
                                chunked = true,
                                chunkWriterFlow =
                                    flow {
                                        emit(CborInteger(2))
                                        emit(CborInteger(3))
                                    }
                            ),
                            CborArray(
                                mutableListOf(
                                    CborInteger(4),
                                    CborInteger(5),
                                )
                            )
                        )
                    ),
                "d8aa8141aa" to
                    CborArray(
                        mutableListOf(CborByteString(LongByteBuffer.wrap(byteArrayOf(0xaa.toByte())))),
                        tag = CborTag(0xaauL)
                    ),
                "826161a161626163" to
                    CborArray(
                        mutableListOf(
                            CborTextString("a"),
                            CborMap(
                                mutableMapOf(
                                    CborTextString("b") to CborTextString("c")
                                )
                            )
                        )
                    ),
                "826161bf61626163ff" to
                    CborArray(
                        mutableListOf(
                            CborTextString("a"),
                            CborMap(
                                mutableMapOf(
                                    CborTextString("b") to CborTextString("c")
                                ),
                                chunked = true
                            )
                        )
                    ),
            )
    }

    @ParameterizedTest
    @MethodSource("provideHexAndExpectedValues")
    fun testDecodeCborArray(arguments: Pair<String, CborArray>) =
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
            assertTrue(deferreds[0] is CborArray, "Expected CborArray, got ${deferreds[0]}")
            assertTrue(deferreds[1] is Unit, "Expected Unit, got ${deferreds[1]}")
            val readerResult = deferreds[0] as CborArray
            println("Expected: $expectedValue")
            println("Actual: $readerResult")
            assertEquals(expectedValue, readerResult, "Expected $expectedValue, got $readerResult")
            assertEquals(expectedValue.hashCode(), readerResult.hashCode(), "Expected hash codes to match")
            assertEquals(cborChannel.readPos.get(), cborChannel.writePos.get(), "Expected readPos to equal writePos")
        }

    @ParameterizedTest
    @MethodSource("provideHexAndExpectedValues")
    fun testEncodeCborArray(arguments: Pair<String, CborArray>) =
        runBlocking {
            val (expectedHex, value) = arguments

            if (expectedHex.contains("9f", ignoreCase = true)) {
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
            assertEquals(cborChannel.readPos.get(), cborChannel.writePos.get(), "Expected readPos to equal writePos")
        }

    @ParameterizedTest
    @MethodSource("provideHexAndExpectedValues")
    fun testEncodeCborArrayPreAllocate(arguments: Pair<String, CborArray>) =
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
            assertEquals(cborChannel.readPos.get(), cborChannel.writePos.get(), "Expected readPos to equal writePos")
        }
}
