package kotlinx.cbor

import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.ktx.cborArray
import kotlinx.cbor.model.*
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.io.ByteArrayOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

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
        cborChannel.assertChannelDecode(arguments) { expectedValue, readerResult ->
            assertEquals(
                expectedValue.encodeCbor(),
                readerResult.encodeCbor(),
                "Expected $expectedValue, got $readerResult",
            )
        }

    @ParameterizedTest
    @MethodSource("provideHexAndExpectedValues")
    fun testEncodeCborArray(arguments: Pair<String, CborArray>) =
        cborChannel.assertChannelEncode(arguments)

    @ParameterizedTest
    @MethodSource("provideHexAndExpectedValues")
    fun testEncodeCborArrayPreAllocate(arguments: Pair<String, CborArray>) =
        cborChannel.assertChannelEncode(arguments, buffer = LongByteBuffer.allocate(128))

    @Test
    fun mutatingDecodedArrayInvalidatesAncestorsAndPreservesUntouchedSiblings(): Unit =
        runBlocking {
            // Outer non-preferred header (9802), first child [1801, 1802], second untouched sibling [1803, 1804]
            val wireHex = "980282180118028218031804"
            val root = Cbor.decodeFull(wireHex.hexToByteArray()) as CborArray
            val firstChild = root.getArray(0)
            val siblingChild = root.getArray(1)

            assertNotNull(Cbor.rawBytesOrNull(root))
            assertNotNull(Cbor.rawBytesOrNull(firstChild))
            assertNotNull(Cbor.rawBytesOrNull(siblingChild))

            // Nested mutation invalidates firstChild and root while keeping siblingChild's raw wire slice intact
            firstChild.add(5)
            assertNull(Cbor.rawBytesOrNull(firstChild))
            assertNull(Cbor.rawBytesOrNull(root))
            assertEquals("8218031804", Cbor.rawBytesOrNull(siblingChild)?.toHexString())

            // Expected: definite 2-element root (82), 3-element firstChild (83 1801 1802 05), untouched sibling (82 1803 1804)
            val expectedAfterNestedAdd = "828318011802058218031804"
            assertEquals(expectedAfterNestedAdd, root.encodeCbor().toByteArray().toHexString())
            assertEquals(expectedAfterNestedAdd, Cbor.encodeToByteArray(root).toHexString())
            assertEquals(
                "8283010205820304",
                Cbor.encodeToByteArray(root, CborEncoderConfig(retainParsedSlices = false)).toHexString(),
            )

            val syncOut = ByteArrayOutputStream()
            val gen = CborGenerator(syncOut)
            gen.writeDataItemBlocking(root)
            gen.flushBlocking()
            assertEquals(expectedAfterNestedAdd, syncOut.toByteArray().toHexString())

            val ch = CborChannel(256L)
            ch.write(root)
            val redecoded = ch.read() as CborArray
            assertEquals(listOf(1, 2, 5), redecoded.getArray(0).map { (it as CborInteger).intValueExact() })
            assertEquals("8218031804", Cbor.rawBytesOrNull(redecoded.getArray(1))?.toHexString())

            // Iterator, listIterator, and subList mutations on decoded arrays also invalidate slices
            val viaSubList = Cbor.decodeFull("9803180118021803".hexToByteArray()) as CborArray
            viaSubList.subList(1, 3).clear()
            assertNull(Cbor.rawBytesOrNull(viaSubList))
            assertEquals("811801", Cbor.encodeToByteArray(viaSubList).toHexString())

            val viaIterator = Cbor.decodeFull("980218011802".hexToByteArray()) as CborArray
            val it = viaIterator.iterator()
            it.next()
            it.remove()
            assertNull(Cbor.rawBytesOrNull(viaIterator))
            assertEquals("811802", viaIterator.encodeCbor().toByteArray().toHexString())

            val viaListIter = Cbor.decodeFull("980218011802".hexToByteArray()) as CborArray
            val listIt = viaListIter.listIterator()
            listIt.next()
            listIt.set(CborInteger(9))
            listIt.add(CborInteger(10))
            assertNull(Cbor.rawBytesOrNull(viaListIter))
            assertEquals("83090a1802", Cbor.encodeToByteArray(viaListIter).toHexString())
        }
}
