package technology.westberg.kotlinx.cbor

import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.model.*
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
                "d8aa8141aa" to
                    CborArray(
                        mutableListOf(CborByteString(LongByteBuffer.wrap(byteArrayOf(0xaa.toByte())))),
                        tag = CborTag(0xaauL),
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
    fun testEncodeCborArray(arguments: Pair<String, CborArray>): Unit = cborChannel.assertChannelEncode(arguments)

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
            assertEquals(CborInteger(1), it.next())
            it.remove()
            assertNull(Cbor.rawBytesOrNull(viaIterator))
            assertEquals("811802", viaIterator.encodeCbor().toByteArray().toHexString())

            val viaListIter = Cbor.decodeFull("980218011802".hexToByteArray()) as CborArray
            val listIt = viaListIter.listIterator()
            assertEquals(CborInteger(1), listIt.next())
            listIt.set(CborInteger(9))
            listIt.add(CborInteger(10))
            assertNull(Cbor.rawBytesOrNull(viaListIter))
            assertEquals("83090a1802", Cbor.encodeToByteArray(viaListIter).toHexString())
        }
}
