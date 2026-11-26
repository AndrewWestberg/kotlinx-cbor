package kotlinx.cbor

import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.canonical.CanonicalMap
import kotlinx.cbor.ktx.cborMap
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
        cborChannel.assertChannelDecode(arguments) { expectedValue, readerResult ->
            if (arguments.first.startsWith("bf", ignoreCase = true)) {
                assertTrue(readerResult.chunked, "Expected chunked map, got non-chunked map")
            }
            assertEquals(
                expectedValue.encodeCbor(),
                readerResult.encodeCbor(),
                "Expected $expectedValue, got $readerResult",
            )
        }

    @ParameterizedTest
    @MethodSource("provideHexAndExpectedValues")
    fun testEncodeCborMap(arguments: Pair<String, CborMap>) =
        cborChannel.assertChannelEncode(arguments)

    @ParameterizedTest
    @MethodSource("provideHexAndExpectedValues")
    fun testEncodeCborMapPreAllocate(arguments: Pair<String, CborMap>) =
        cborChannel.assertChannelEncode(arguments, buffer = LongByteBuffer.allocate(128))

    @Test
    fun mutatingDecodedMapViewsKeysAndCanonicalMapsInvalidatesSlices(): Unit =
        runBlocking {
            // Non-preferred outer map header b802 with {"a": [1801], "b": [1802]}
            val wireHex = "b80261618118016162811802"
            val root = Cbor.decodeFull(wireHex.hexToByteArray()) as CborMap
            val firstList = root.getArray("a")
            val untouchedList = root.getArray("b")

            firstList.add(9)
            root["c"] = 7
            assertNull(Cbor.rawBytesOrNull(firstList))
            assertNull(Cbor.rawBytesOrNull(root))
            assertEquals("811802", Cbor.rawBytesOrNull(untouchedList)?.toHexString())

            val expectedHex = "a36161821801096162811802616307"
            assertEquals(expectedHex, root.encodeCbor().toByteArray().toHexString())
            assertEquals(expectedHex, Cbor.encodeToByteArray(root).toHexString())

            val out = ByteArrayOutputStream()
            val gen = CborGenerator(out)
            gen.writeDataItemBlocking(root)
            gen.flushBlocking()
            assertEquals(expectedHex, out.toByteArray().toHexString())

            val ch = CborChannel(256L)
            ch.write(root)
            val roundTripped = ch.read() as CborMap
            assertEquals(7, roundTripped.getInt("c"))
            assertEquals("811802", Cbor.rawBytesOrNull(roundTripped.getArray("b"))?.toHexString())

            // MutableEntry.setValue via entries iterator and forEach invalidates cached map slice
            val entryMutated = Cbor.decodeFull("b802616101616202".hexToByteArray()) as CborMap
            for (entry in entryMutated.entries) {
                if (entry.key == CborTextString("a")) {
                    entry.setValue(CborInteger(42))
                }
            }
            assertNull(Cbor.rawBytesOrNull(entryMutated))
            assertEquals("a26161182a616202", Cbor.encodeToByteArray(entryMutated).toHexString())

            val forEachMutated = Cbor.decodeFull("b801616101".hexToByteArray()) as CborMap
            forEachMutated.entries.forEach { it.setValue(CborInteger(5)) }
            assertNull(Cbor.rawBytesOrNull(forEachMutated))
            assertEquals("a1616105", forEachMutated.encodeCbor().toByteArray().toHexString())

            // keys and values collection views invalidate cached map slice
            val keyRemoved = Cbor.decodeFull("b802616101616202".hexToByteArray()) as CborMap
            assertTrue(keyRemoved.keys.remove(CborTextString("a")))
            assertNull(Cbor.rawBytesOrNull(keyRemoved))
            assertEquals("a1616202", Cbor.encodeToByteArray(keyRemoved).toHexString())

            val valueRemoved = Cbor.decodeFull("b802616101616202".hexToByteArray()) as CborMap
            assertTrue(valueRemoved.values.removeIf { it == CborInteger(2) })
            assertNull(Cbor.rawBytesOrNull(valueRemoved))
            assertEquals("a1616101", valueRemoved.encodeCbor().toByteArray().toHexString())

            // Mutating a mutable CborArray map key invalidates the enclosing map slice
            val mapWithMutableKey = Cbor.decodeFull("b80181016176".hexToByteArray()) as CborMap
            val keyArray = mapWithMutableKey.keys.single() as CborArray
            keyArray.add(2)
            assertNull(Cbor.rawBytesOrNull(keyArray))
            assertNull(Cbor.rawBytesOrNull(mapWithMutableKey))
            assertEquals("a18201026176", Cbor.encodeToByteArray(mapWithMutableKey).toHexString())

            // CanonicalMap backing order is preserved across InvalidatingMutableMap mutations
            val canonicalBacking =
                CanonicalMap().apply {
                    put(CborTextString("bb"), CborInteger(1))
                }
            val canonicalCborMap =
                CborMap(
                    items = canonicalBacking,
                    cbor = java.lang.foreign.MemorySegment.ofArray("b80162626201".hexToByteArray()),
                )
            canonicalCborMap["a"] = 2
            canonicalCborMap["ccc"] = 3
            assertNull(Cbor.rawBytesOrNull(canonicalCborMap))
            assertEquals(
                listOf(CborTextString("a"), CborTextString("bb"), CborTextString("ccc")),
                canonicalCborMap.keys.toList(),
            )
            assertEquals("a3616102626262016363636303", canonicalCborMap.encodeCbor().toByteArray().toHexString())
        }
}
