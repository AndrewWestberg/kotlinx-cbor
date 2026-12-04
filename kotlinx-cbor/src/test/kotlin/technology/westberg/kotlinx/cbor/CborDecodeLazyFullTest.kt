package technology.westberg.kotlinx.cbor

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborTag
import technology.westberg.kotlinx.cbor.model.CborTextString
import technology.westberg.kotlinx.cbor.model.isRawSliceLocked
import java.nio.ByteBuffer
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CborDecodeLazyFullTest {
    @Test
    fun `decodeLazyFull returns slice-locked root across ByteArray slice LongByteBuffer and ByteBuffer`(): Unit =
        runBlocking {
            // Indefinite array containing overlong uint, unsorted map, and chunked byte string
            val rawHex = "9f1805a2020a01145f42cafe42babeff" + "ff"
            val rawBytes = rawHex.hexToByteArray()

            // 1. ByteArray
            val fromArray = Cbor.decodeLazyFull(rawBytes)
            assertTrue(Cbor.isRawSliceLocked(fromArray))
            assertTrue(fromArray.isRawSliceLocked)
            assertContentEquals(rawBytes, Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(fromArray))

            // 2. ByteArray slice (offset, length)
            val padded = byteArrayOf(0xde.toByte(), 0xad.toByte()) + rawBytes + byteArrayOf(0x00)
            val fromSlice = Cbor.decodeLazyFull(padded, 2, rawBytes.size)
            assertTrue(Cbor.isRawSliceLocked(fromSlice))
            assertContentEquals(rawBytes, Cbor.CORE_DETERMINISTIC.encodeToByteArray(fromSlice))
            assertEquals(fromArray, fromSlice)

            // 3. LongByteBuffer with shifted cursor and limit
            val longBuf = LongByteBuffer.wrap(padded)
            longBuf.position(2L)
            longBuf.limit((2 + rawBytes.size).toLong())
            val fromLongBuf = Cbor.DEFAULT.decodeLazyFull(longBuf)
            assertFalse(longBuf.hasRemaining())
            assertTrue(Cbor.isRawSliceLocked(fromLongBuf))
            assertContentEquals(rawBytes, Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(fromLongBuf))

            // 4. Heap and Direct ByteBuffer with shifted cursor and limit
            val heapNio = ByteBuffer.wrap(padded, 2, rawBytes.size)
            val fromHeapNio = Cbor.decodeLazyFull(heapNio)
            assertFalse(heapNio.hasRemaining())
            assertTrue(Cbor.isRawSliceLocked(fromHeapNio))
            assertContentEquals(rawBytes, Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(fromHeapNio))

            val directNio = ByteBuffer.allocateDirect(padded.size)
            directNio.put(padded)
            directNio.position(2)
            directNio.limit(2 + rawBytes.size)
            val fromDirectNio = Cbor.DEFAULT.decodeLazyFull(directNio)
            assertFalse(directNio.hasRemaining())
            assertTrue(Cbor.isRawSliceLocked(fromDirectNio))
            assertContentEquals(rawBytes, Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(fromDirectNio))

            // 5. CborGenerator blocking and suspending passthrough under canonical mode
            val genBlocking = CborGenerator(CborEncoderConfig.LENGTH_FIRST_CANONICAL)
            genBlocking.writeDataItemBlocking(fromArray)
            genBlocking.close()
            assertContentEquals(rawBytes, genBlocking.toByteArray())

            val genSuspend = CborGenerator(CborEncoderConfig.CORE_DETERMINISTIC)
            genSuspend.writeDataItem(fromDirectNio)
            genSuspend.close()
            assertContentEquals(rawBytes, genSuspend.toByteArray())
        }

    @Test
    fun `decodeLazyFull enforces validation rules and rolls back buffer cursors on failure`() {
        // Empty input
        assertFailsWith<CborException> { Cbor.decodeLazyFull(ByteArray(0)) }

        // Trailing bytes rejected and cursors rolled back
        val withTrailing = "82010200".hexToByteArray()
        assertFailsWith<CborException> { Cbor.decodeLazyFull(withTrailing) }

        val longBuf = LongByteBuffer.wrap(withTrailing).apply { position(0L) }
        assertFailsWith<CborException> { Cbor.decodeLazyFull(longBuf) }
        assertEquals(0L, longBuf.position())

        val nioBuf = ByteBuffer.wrap(withTrailing).apply { position(0) }
        assertFailsWith<CborException> { Cbor.decodeLazyFull(nioBuf) }
        assertEquals(0, nioBuf.position())

        // Disallowing indefinite lengths rejects indefinite array
        val indef = "9f0102ff".hexToByteArray()
        assertFailsWith<CborException> {
            Cbor.decodeLazyFull(indef, CborDecoderConfig(allowIndefiniteLength = false))
        }

        // Preferred serialization rejects overlong integer
        val overlong = "1805".hexToByteArray()
        assertFailsWith<CborException> {
            Cbor.decodeLazyFull(overlong, CborDecoderConfig(requirePreferredSerialization = true))
        }

        // Duplicate map key policy REJECT vs KEEP_ALL
        val dupMapBytes = "a2010a0114".hexToByteArray()
        assertFailsWith<CborException> {
            Cbor.decodeLazyFull(dupMapBytes, CborDecoderConfig(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT))
        }
        val keptAll =
            Cbor.decodeLazyFull(
                dupMapBytes,
                CborDecoderConfig(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL),
            ) as CborMap
        assertTrue(Cbor.isRawSliceLocked(keptAll))
        assertEquals(
            listOf(
                CborInteger(1) to CborInteger(10),
                CborInteger(1) to CborInteger(20),
            ),
            keptAll.entryPairs,
        )

        // Stream constraints (maxDocumentBytes and maxNestingDepth)
        assertFailsWith<CborException> {
            Cbor.decodeLazyFull(
                dupMapBytes,
                CborDecoderConfig(streamConstraints = CborStreamConstraints(maxDocumentBytes = 3L)),
            )
        }
        val nested = "81818101".hexToByteArray()
        assertFailsWith<CborException> {
            Cbor.decodeLazyFull(
                nested,
                CborDecoderConfig(streamConstraints = CborStreamConstraints(maxNestingDepth = 2)),
            )
        }
    }

    @Test
    fun `lazy containers lock untouched child slices and unlock only mutated ancestor path without cross-call aliasing`() {
        // Outer indefinite array:
        // [0] = unsorted map {2: 10, 1: 20} (a2020a0114)
        // [1] = indefinite array [overlong 5 (1805), unsorted map {"bb": 1, "a": 2} (a262626201616102)] (9f1805a262626201616102ff)
        val wireHex = "9fa2020a01149f1805a262626201616102ffff"
        val wireBytes = wireHex.hexToByteArray()

        val treeA = Cbor.decodeLazyFull(wireBytes) as CborArray
        val treeB = Cbor.decodeLazyFull(wireBytes) as CborArray

        assertEquals(2, treeA.size)
        assertTrue(treeA.isRawSliceLocked)

        // Reading direct children keeps both children and root slice-locked
        val sibling0 = treeA[0] as CborMap
        val branch1 = treeA[1] as CborArray
        assertTrue(treeA.isRawSliceLocked)
        assertTrue(sibling0.isRawSliceLocked)
        assertTrue(branch1.isRawSliceLocked)

        val leaf0 = branch1[0]
        val innerMap = branch1[1] as CborMap
        assertTrue(leaf0.isRawSliceLocked)
        assertTrue(innerMap.isRawSliceLocked)

        // Mutating innerMap unlocks innerMap -> branch1 -> treeA, while keeping sibling0 and leaf0 slice-locked!
        innerMap[CborTextString("c")] = CborInteger(3)
        assertFalse(innerMap.isRawSliceLocked)
        assertFalse(branch1.isRawSliceLocked)
        assertFalse(treeA.isRawSliceLocked)
        assertTrue(sibling0.isRawSliceLocked)
        assertTrue(leaf0.isRawSliceLocked)

        // Canonical encode of mutated treeA:
        // - treeA definite 82
        // - sibling0 untouched locked slice: a2020a0114
        // - branch1 definite 82:
        //     - leaf0 untouched locked slice: 1805
        //     - innerMap canonicalized {"a": 2, "c": 3, "bb": 1}: a3 6161 02 6163 03 626262 01
        val expectedMutatedHex = "82" + "a2020a0114" + "82" + "1805" + "a361610261630362626201"
        assertEquals(expectedMutatedHex, Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(treeA).toHexString())

        // Separate decodeLazyFull caller treeB is completely unaliased and still emits original wireHex
        assertTrue(treeB.isRawSliceLocked)
        assertEquals(wireHex, Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(treeB).toHexString())

        // Detaching a lazy slice-locked item preserves its slice lock on a compact backing array
        val padded = byteArrayOf(0x11, 0x22) + wireBytes + byteArrayOf(0x33)
        val slicedLazy = Cbor.decodeLazyFull(padded, 2, wireBytes.size)
        val detachedLazy = Cbor.detachRawSlice(slicedLazy)
        assertTrue(Cbor.isRawSliceLocked(detachedLazy))
        assertEquals(wireHex, Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(detachedLazy).toHexString())
    }

    @Test
    fun `decodeLazyFull handles tagged scalars chunked strings and equality with eager decodeFull`() {
        val samples =
            listOf(
                "d818456449455446", // 24(h'6449455446')
                "5f42010243030405ff", // chunked byte string
                "7f62686963202121ff", // chunked text string
                "c249010000000000000000", // positive bignum 2^64
                "fb3ff199999999999a", // float64 1.1
            )
        for (hex in samples) {
            val bytes = hex.hexToByteArray()
            val eager = Cbor.decodeFull(bytes)
            val lazyItem = Cbor.decodeLazyFull(bytes)
            assertTrue(Cbor.isRawSliceLocked(lazyItem), "Expected locked slice for $hex")
            assertEquals(eager, lazyItem, "Equality mismatch for $hex")
            assertEquals(eager.hashCode(), lazyItem.hashCode(), "HashCode mismatch for $hex")
            assertEquals(hex, Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(lazyItem).toHexString())
        }

        // Verify chunked byte string chunks and tag preservation
        val taggedChunked = Cbor.decodeLazyFull("d8185f42cafe4101ff".hexToByteArray()) as CborByteString
        assertEquals(CborTag(24uL), taggedChunked.tag)
        assertTrue(taggedChunked.chunked)
        assertContentEquals("cafe01".hexToByteArray(), taggedChunked.toByteArray())
    }
}
