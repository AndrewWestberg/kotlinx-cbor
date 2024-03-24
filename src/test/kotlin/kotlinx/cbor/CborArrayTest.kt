package kotlinx.cbor

import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.model.CborArray
import kotlinx.cbor.model.CborByteString
import kotlinx.cbor.model.CborInteger
import kotlinx.cbor.model.CborTag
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
                    CborArray(
                        mutableListOf(
                            CborInteger(1.toBigInteger()),
                            CborInteger(2.toBigInteger()),
                            CborInteger(3.toBigInteger())
                        )
                    ),
                "8301820203820405" to
                    CborArray(
                        mutableListOf(
                            CborInteger(1.toBigInteger()),
                            CborArray(
                                mutableListOf(
                                    CborInteger(2.toBigInteger()),
                                    CborInteger(3.toBigInteger())
                                )
                            ),
                            CborArray(
                                mutableListOf(
                                    CborInteger(4.toBigInteger()),
                                    CborInteger(5.toBigInteger())
                                )
                            )
                        )
                    ),
                "98190102030405060708090a0b0c0d0e0f101112131415161718181819" to
                    CborArray(
                        mutableListOf(
                            CborInteger(1.toBigInteger()),
                            CborInteger(2.toBigInteger()),
                            CborInteger(3.toBigInteger()),
                            CborInteger(4.toBigInteger()),
                            CborInteger(5.toBigInteger()),
                            CborInteger(6.toBigInteger()),
                            CborInteger(7.toBigInteger()),
                            CborInteger(8.toBigInteger()),
                            CborInteger(9.toBigInteger()),
                            CborInteger(10.toBigInteger()),
                            CborInteger(11.toBigInteger()),
                            CborInteger(12.toBigInteger()),
                            CborInteger(13.toBigInteger()),
                            CborInteger(14.toBigInteger()),
                            CborInteger(15.toBigInteger()),
                            CborInteger(16.toBigInteger()),
                            CborInteger(17.toBigInteger()),
                            CborInteger(18.toBigInteger()),
                            CborInteger(19.toBigInteger()),
                            CborInteger(20.toBigInteger()),
                            CborInteger(21.toBigInteger()),
                            CborInteger(22.toBigInteger()),
                            CborInteger(23.toBigInteger()),
                            CborInteger(24.toBigInteger()),
                            CborInteger(25.toBigInteger()),
                        )
                    ),
                "9fff" to CborArray(chunked = true),
                "9f0102030405060708090a0b0c0d0e0f101112131415161718181819ff" to
                    CborArray(
                        chunked = true,
                        chunkWriterFlow =
                            flow {
                                emit(CborInteger(1.toBigInteger()))
                                emit(CborInteger(2.toBigInteger()))
                                emit(CborInteger(3.toBigInteger()))
                                emit(CborInteger(4.toBigInteger()))
                                emit(CborInteger(5.toBigInteger()))
                                emit(CborInteger(6.toBigInteger()))
                                emit(CborInteger(7.toBigInteger()))
                                emit(CborInteger(8.toBigInteger()))
                                emit(CborInteger(9.toBigInteger()))
                                emit(CborInteger(10.toBigInteger()))
                                emit(CborInteger(11.toBigInteger()))
                                emit(CborInteger(12.toBigInteger()))
                                emit(CborInteger(13.toBigInteger()))
                                emit(CborInteger(14.toBigInteger()))
                                emit(CborInteger(15.toBigInteger()))
                                emit(CborInteger(16.toBigInteger()))
                                emit(CborInteger(17.toBigInteger()))
                                emit(CborInteger(18.toBigInteger()))
                                emit(CborInteger(19.toBigInteger()))
                                emit(CborInteger(20.toBigInteger()))
                                emit(CborInteger(21.toBigInteger()))
                                emit(CborInteger(22.toBigInteger()))
                                emit(CborInteger(23.toBigInteger()))
                                emit(CborInteger(24.toBigInteger()))
                                emit(CborInteger(25.toBigInteger()))
                            }
                    ),
                "9f018202039f0405ffff" to
                    CborArray(
                        chunked = true,
                        chunkWriterFlow =
                            flow {
                                emit(CborInteger(1.toBigInteger()))
                                emit(
                                    CborArray(
                                        mutableListOf(
                                            CborInteger(2.toBigInteger()),
                                            CborInteger(3.toBigInteger()),
                                        )
                                    )
                                )
                                emit(
                                    CborArray(
                                        chunked = true,
                                        chunkWriterFlow =
                                            flow {
                                                emit(CborInteger(4.toBigInteger()))
                                                emit(CborInteger(5.toBigInteger()))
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
                                emit(CborInteger(1.toBigInteger()))
                                emit(
                                    CborArray(
                                        mutableListOf(
                                            CborInteger(2.toBigInteger()),
                                            CborInteger(3.toBigInteger()),
                                        )
                                    )
                                )
                                emit(
                                    CborArray(
                                        mutableListOf(
                                            CborInteger(4.toBigInteger()),
                                            CborInteger(5.toBigInteger()),
                                        )
                                    )
                                )
                            }
                    ),
                "83018202039f0405ff" to
                    CborArray(
                        mutableListOf(
                            CborInteger(1.toBigInteger()),
                            CborArray(
                                mutableListOf(
                                    CborInteger(2.toBigInteger()),
                                    CborInteger(3.toBigInteger()),
                                )
                            ),
                            CborArray(
                                chunked = true,
                                chunkWriterFlow =
                                    flow {
                                        emit(CborInteger(4.toBigInteger()))
                                        emit(CborInteger(5.toBigInteger()))
                                    }
                            )
                        )
                    ),
                "83019f0203ff820405" to
                    CborArray(
                        mutableListOf(
                            CborInteger(1.toBigInteger()),
                            CborArray(
                                chunked = true,
                                chunkWriterFlow =
                                    flow {
                                        emit(CborInteger(2.toBigInteger()))
                                        emit(CborInteger(3.toBigInteger()))
                                    }
                            ),
                            CborArray(
                                mutableListOf(
                                    CborInteger(4.toBigInteger()),
                                    CborInteger(5.toBigInteger()),
                                )
                            )
                        )
                    ),
                "d8aa8141aa" to
                    CborArray(
                        mutableListOf(CborByteString(LongByteBuffer.wrap(byteArrayOf(0xaa.toByte())))),
                        tag = CborTag(0xaauL)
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
            assertEquals(expectedValue, readerResult, "Expected $expectedValue, got $readerResult")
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
