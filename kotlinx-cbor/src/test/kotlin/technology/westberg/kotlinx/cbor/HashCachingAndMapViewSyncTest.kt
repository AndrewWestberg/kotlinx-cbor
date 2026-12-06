package technology.westberg.kotlinx.cbor

import kotlinx.coroutines.runBlocking
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
import technology.westberg.kotlinx.cbor.canonical.CanonicalMap
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborTag
import technology.westberg.kotlinx.cbor.model.CborTags
import technology.westberg.kotlinx.cbor.model.CborTextString
import java.lang.foreign.MemorySegment
import java.util.AbstractMap.SimpleImmutableEntry
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HashCachingAndMapViewSyncTest {
    private val keepAllDecode =
        CborDecoderConfig(
            duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL,
        )

    private val preserveEncode =
        CborEncoderConfig(
            canonicalMode = CanonicalMode.NONE,
        )

    private val allowDupEncode =
        CborEncoderConfig(
            canonicalMode = CanonicalMode.NONE,
            allowDuplicateMapKeys = true,
        )

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.filterNot { it.isWhitespace() }
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    @Test
    fun `escaping writable CborByteString longByteBuffer invalidates ancestor hashes and CanonicalMap keys`() {
        // 1. Small decoded CborArray (<= 4 fast path)
        val smallWire = Cbor.encodeToByteArray(CborArray().apply { add(CborByteString(byteArrayOf(1, 2, 3))) })
        val smallArr = Cbor.decodeFull(smallWire) as CborArray
        val hBeforeSmall = smallArr.hashCode()
        assertTrue(smallArr.hasCachedHash)

        val smallBs = smallArr[0] as CborByteString
        val smallBuf = smallBs.longByteBuffer
        assertFalse(smallArr.hasCachedHash, "Escaping writable longByteBuffer must clear enclosing CborArray cachedHash")
        smallBuf.position = 0L
        smallBuf.put(0x7f.toByte())
        smallBuf.position = 0L

        val expectedSmall = CborArray().apply { add(CborByteString(byteArrayOf(0x7f, 2, 3))) }
        assertEquals(expectedSmall, smallArr)
        assertEquals(expectedSmall.hashCode(), smallArr.hashCode())
        assertFalse(smallArr.hasCachedHash, "Container holding escaped writable byte string must not re-cache hash")
        assertTrue(hBeforeSmall != smallArr.hashCode())

        // 2. Nested CborMap + >4 element CborArray
        val largeArr = CborArray()
        for (i in 0 until 6) {
            largeArr.add(CborByteString(byteArrayOf(i.toByte(), 10)))
        }
        val outerMap =
            CborMap().apply {
                put(CborTextString("arr"), largeArr)
            }
        assertEquals(outerMap.hashCode(), outerMap.hashCode())
        assertTrue(largeArr.hasCachedHash)
        assertTrue(outerMap.hasCachedHash)

        val targetBuf = (largeArr[4] as CborByteString).longByteBuffer
        assertFalse(largeArr.hasCachedHash)
        assertFalse(outerMap.hasCachedHash)
        targetBuf.position = 1L
        targetBuf.put(99.toByte())
        targetBuf.position = 0L

        val expectedLarge = CborArray()
        for (i in 0 until 6) {
            expectedLarge.add(CborByteString(byteArrayOf(i.toByte(), if (i == 4) 99 else 10)))
        }
        val expectedOuter = CborMap().apply { put(CborTextString("arr"), expectedLarge) }
        assertEquals(expectedOuter, outerMap)
        assertEquals(expectedOuter.hashCode(), outerMap.hashCode())

        // 3. Escaping via CborTags peer invalidates original peer and its enclosing container
        val taggedWire = hexToBytes("d81843010203")
        val taggedBs = Cbor.decodeFull(taggedWire) as CborByteString
        val peerUntagged = CborTags.untag(taggedBs) as CborByteString
        val holder = CborArray().apply { add(taggedBs) }
        assertEquals(holder.hashCode(), holder.hashCode())
        assertTrue(holder.hasCachedHash)

        val peerBuf = peerUntagged.longByteBuffer
        assertFalse(holder.hasCachedHash, "Escaping peer longByteBuffer must invalidate enclosing container hash")
        peerBuf.position = 0L
        peerBuf.put(0x42.toByte())
        peerBuf.position = 0L

        val expectedHolder = CborArray().apply { add(CborByteString(byteArrayOf(0x42, 2, 3), tag = CborTag(24u))) }
        assertEquals(expectedHolder, holder)
        assertEquals(expectedHolder.hashCode(), holder.hashCode())

        // 4. Escaping chunk of a decoded chunked CborByteString invalidates enclosing container hash
        val chunkedBsArr = Cbor.decodeFull(hexToBytes("815f420102420304ff")) as CborArray
        assertEquals(chunkedBsArr.hashCode(), chunkedBsArr.hashCode())
        assertTrue(chunkedBsArr.hasCachedHash)
        val firstChunkBuf = ((chunkedBsArr[0] as CborByteString).chunks!![0]).longByteBuffer
        assertFalse(chunkedBsArr.hasCachedHash)
        firstChunkBuf.position = 0L
        firstChunkBuf.put(0x55.toByte())
        firstChunkBuf.position = 0L
        val expectedChunkedArr = CborArray().apply { add(CborByteString(byteArrayOf(0x55, 2, 3, 4))) }
        assertEquals(expectedChunkedArr, chunkedBsArr)
        assertEquals(expectedChunkedArr.hashCode(), chunkedBsArr.hashCode())

        // 5. CanonicalMap direct and nested CborByteString key mutation via longByteBuffer escape
        val directKey = CborByteString(byteArrayOf(0x50, 0x51))
        val otherKey = CborByteString(byteArrayOf(0x10, 0x00))
        val cmap = CanonicalMap()
        cmap[directKey] = CborInteger(1)
        cmap[otherKey] = CborInteger(2)
        val cborCanonical = CborMap(cmap)
        assertEquals(cborCanonical.hashCode(), cborCanonical.hashCode())
        assertTrue(cborCanonical.hasCachedHash)

        val dkBuf = directKey.longByteBuffer
        assertFalse(cborCanonical.hasCachedHash, "Escaping direct CanonicalMap CborByteString key must invalidate wrapper hash")
        dkBuf.position = 0L
        dkBuf.put(0x00.toByte())
        dkBuf.put(0x05.toByte())
        dkBuf.position = 0L

        val expectedDirectRef =
            CborMap().apply {
                put(CborByteString(byteArrayOf(0x00, 0x05)), CborInteger(1))
                put(CborByteString(byteArrayOf(0x10, 0x00)), CborInteger(2))
            }
        assertContentEquals(
            Cbor.CORE_DETERMINISTIC.encodeToByteArray(expectedDirectRef),
            Cbor.CORE_DETERMINISTIC.encodeToByteArray(cborCanonical),
        )
        assertEquals(expectedDirectRef.hashCode(), cborCanonical.hashCode())

        // Mutate directKey to collide with otherKey -> canonical encoder must reject duplicate key
        dkBuf.position = 0L
        dkBuf.put(0x10.toByte())
        dkBuf.put(0x00.toByte())
        dkBuf.position = 0L
        assertFailsWith<CborException> {
            Cbor.CORE_DETERMINISTIC.encodeToByteArray(cborCanonical)
        }

        val compositeChild = CborByteString(byteArrayOf(0x60))
        val compositeKey = CborArray().apply { add(compositeChild) }
        val cmapComposite = CanonicalMap()
        cmapComposite[compositeKey] = CborInteger(10)
        cmapComposite[CborArray().apply { add(CborByteString(byteArrayOf(0x20))) }] = CborInteger(20)
        val cborComposite = CborMap(cmapComposite)
        assertEquals(cborComposite.hashCode(), cborComposite.hashCode())
        assertTrue(cborComposite.hasCachedHash)

        val compBuf = compositeChild.longByteBuffer
        assertFalse(cborComposite.hasCachedHash, "Escaping nested CanonicalMap CborByteString key must invalidate wrapper hash")
        compBuf.position = 0L
        compBuf.put(0x05.toByte())
        compBuf.position = 0L

        val expectedCompositeRef =
            CborMap().apply {
                put(CborArray().apply { add(CborByteString(byteArrayOf(0x05))) }, CborInteger(10))
                put(CborArray().apply { add(CborByteString(byteArrayOf(0x20))) }, CborInteger(20))
            }
        assertContentEquals(
            Cbor.CORE_DETERMINISTIC.encodeToByteArray(expectedCompositeRef),
            Cbor.CORE_DETERMINISTIC.encodeToByteArray(cborComposite),
        )
        assertEquals(expectedCompositeRef.hashCode(), cborComposite.hashCode())
    }

    @Test
    fun `containers skip hash caching for escaped buffers, mutable chunked text strings, and caller collections`() {
        // 1. LongByteBuffer.wrap backing array mutated directly after container hashCode
        val backingBytes = byteArrayOf(10, 20, 30)
        val wrappedBs = CborByteString(LongByteBuffer.wrap(backingBytes))
        val arrWithWrapped = CborArray().apply { add(wrappedBs) }
        val mapWithWrapped = CborMap().apply { put(CborTextString("b"), arrWithWrapped) }
        assertEquals(mapWithWrapped.hashCode(), mapWithWrapped.hashCode())
        assertFalse(arrWithWrapped.hasCachedHash)
        assertFalse(mapWithWrapped.hasCachedHash)

        backingBytes[1] = 99
        val expectedMapWrapped =
            CborMap().apply {
                put(CborTextString("b"), CborArray().apply { add(CborByteString(byteArrayOf(10, 99, 30))) })
            }
        assertEquals(expectedMapWrapped, mapWithWrapped)
        assertEquals(expectedMapWrapped.hashCode(), mapWithWrapped.hashCode())

        // Read-only LongByteBuffer DOES allow hash caching
        val roBs = CborByteString(MemorySegment.ofArray(byteArrayOf(1, 2)).asReadOnly().asLongByteBuffer())
        val roArr = CborArray().apply { add(roBs) }
        assertEquals(roArr.hashCode(), roArr.hashCode())
        assertTrue(roArr.hasCachedHash)

        // 2. Mutable chunked CborTextString mutated via caller chunk list after container hashCode
        val textChunks = mutableListOf(CborTextString("foo"), CborTextString("bar"))
        val chunkedText = CborTextString(chunked = true, chunks = textChunks)
        val arrWithText = CborArray().apply { add(chunkedText) }
        val mapWithText = CborMap().apply { put(chunkedText, CborInteger(7)) }
        assertEquals(arrWithText.hashCode(), arrWithText.hashCode())
        assertEquals(mapWithText.hashCode(), mapWithText.hashCode())
        assertFalse(arrWithText.hasCachedHash)
        assertFalse(mapWithText.hasCachedHash)

        textChunks.add(CborTextString("baz"))
        val expectedArrText = CborArray().apply { add(CborTextString("foobarbaz")) }
        val expectedMapText = CborMap().apply { put(CborTextString("foobarbaz"), CborInteger(7)) }
        assertEquals(expectedArrText, arrWithText)
        assertEquals(expectedArrText.hashCode(), arrWithText.hashCode())
        assertEquals(expectedMapText, mapWithText)
        assertEquals(expectedMapText.hashCode(), mapWithText.hashCode())

        // Decoded chunked CborTextString (trustedSlice) DOES allow hash caching
        val decodedChunkedText = Cbor.decodeFull(hexToBytes("817f63666f6f63626172ff")) as CborArray
        assertEquals(decodedChunkedText.hashCode(), decodedChunkedText.hashCode())
        assertTrue(decodedChunkedText.hasCachedHash)

        // 3. Caller-supplied MutableList in CborArray and caller-supplied MutableMap in CborMap
        val callerList = mutableListOf<CborDataItem>(CborInteger(1), CborInteger(2))
        val callerArr = CborArray(callerList)
        val taggedCallerArr = CborTags.withOuterTag(callerArr, 42L) as CborArray
        val enclosingOwnedArr = CborArray().apply { add(callerArr) }
        assertEquals(callerArr.hashCode(), callerArr.hashCode())
        assertEquals(taggedCallerArr.hashCode(), taggedCallerArr.hashCode())
        assertEquals(enclosingOwnedArr.hashCode(), enclosingOwnedArr.hashCode())
        assertFalse(callerArr.hasCachedHash)
        assertFalse(taggedCallerArr.hasCachedHash)
        assertFalse(enclosingOwnedArr.hasCachedHash)

        callerList.add(CborInteger(3))
        val expectedCallerArr =
            CborArray().apply {
                add(CborInteger(1))
                add(CborInteger(2))
                add(CborInteger(3))
            }
        assertEquals(expectedCallerArr, callerArr)
        assertEquals(expectedCallerArr.hashCode(), callerArr.hashCode())
        assertEquals(CborTags.withOuterTag(expectedCallerArr, 42L), taggedCallerArr)
        assertEquals(CborTags.withOuterTag(expectedCallerArr, 42L).hashCode(), taggedCallerArr.hashCode())
        assertEquals(CborArray().apply { add(expectedCallerArr) }, enclosingOwnedArr)
        assertEquals(CborArray().apply { add(expectedCallerArr) }.hashCode(), enclosingOwnedArr.hashCode())

        val callerBackingMap =
            LinkedHashMap<CborDataItem, CborDataItem>().apply {
                put(CborTextString("x"), CborInteger(10))
            }
        val callerMap = CborMap(callerBackingMap)
        val taggedCallerMap = CborTags.withOuterTag(callerMap, 99L) as CborMap
        val enclosingOwnedMap = CborMap().apply { put(CborTextString("nested"), callerMap) }
        assertEquals(callerMap.hashCode(), callerMap.hashCode())
        assertEquals(taggedCallerMap.hashCode(), taggedCallerMap.hashCode())
        assertEquals(enclosingOwnedMap.hashCode(), enclosingOwnedMap.hashCode())
        assertFalse(callerMap.hasCachedHash)
        assertFalse(taggedCallerMap.hasCachedHash)
        assertFalse(enclosingOwnedMap.hasCachedHash)

        callerBackingMap[CborTextString("y")] = CborInteger(20)
        val expectedCallerMap =
            CborMap().apply {
                put(CborTextString("x"), CborInteger(10))
                put(CborTextString("y"), CborInteger(20))
            }
        assertEquals(expectedCallerMap, callerMap)
        assertEquals(expectedCallerMap.hashCode(), callerMap.hashCode())
        assertEquals(CborTags.withOuterTag(expectedCallerMap, 99L), taggedCallerMap)
        assertEquals(CborTags.withOuterTag(expectedCallerMap, 99L).hashCode(), taggedCallerMap.hashCode())
        assertEquals(CborMap().apply { put(CborTextString("nested"), expectedCallerMap) }, enclosingOwnedMap)
        assertEquals(CborMap().apply { put(CborTextString("nested"), expectedCallerMap) }.hashCode(), enclosingOwnedMap.hashCode())

        // Owned containers and their CborTags peers DO cache hashes
        val ownedArr = CborArray().apply { add(CborInteger(5)) }
        val taggedOwnedArr = CborTags.withOuterTag(ownedArr, 10L) as CborArray
        assertEquals(ownedArr.hashCode(), ownedArr.hashCode())
        assertEquals(taggedOwnedArr.hashCode(), taggedOwnedArr.hashCode())
        assertTrue(ownedArr.hasCachedHash)
        assertTrue(taggedOwnedArr.hasCachedHash)

        val ownedMap = CborMap().apply { put(CborTextString("k"), CborInteger(5)) }
        val taggedOwnedMap = CborTags.withOuterTag(ownedMap, 10L) as CborMap
        assertEquals(ownedMap.hashCode(), ownedMap.hashCode())
        assertEquals(taggedOwnedMap.hashCode(), taggedOwnedMap.hashCode())
        assertTrue(ownedMap.hasCachedHash)
        assertTrue(taggedOwnedMap.hasCachedHash)
    }

    @Test
    fun `CborTags untag untagAll and withOuterTag preserve full 0_to_limit payload when longByteBuffer cursor is advanced`() {
        val expectedBytes = byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55)

        // 1. Wire-decoded double-tagged definite byte string: 28(24(h'1122334455'))
        val wire = hexToBytes("d81cd818451122334455")
        val decoded = Cbor.decodeFull(wire) as CborByteString
        val view = decoded.longByteBuffer
        assertEquals(0x11.toByte(), view.get())
        assertEquals(0x22.toByte(), view.get())
        assertEquals(2L, view.position())
        assertEquals(5L, view.limit())

        val untaggedOnce = CborTags.untag(decoded) as CborByteString
        val untaggedAll = CborTags.untagAll(decoded) as CborByteString
        val retagged = CborTags.withOuterTag(decoded, 55799L) as CborByteString

        for (copy in listOf(untaggedOnce, untaggedAll, retagged)) {
            assertEquals(5L, copy.byteLength)
            assertContentEquals(expectedBytes, copy.toByteArray())
            assertContentEquals(expectedBytes, copy.toLongByteBuffer().toByteArray())
            val roundTrip = CborTags.untagAll(Cbor.decodeFull(Cbor.encodeToByteArray(copy))) as CborByteString
            assertContentEquals(expectedBytes, roundTrip.toByteArray())
        }

        // 2. Buffer-backed byte string with non-zero initial slice offset and advanced cursor
        val backing = byteArrayOf(0x00, 0x01, 0x11, 0x22, 0x33, 0x44, 0x55, 0x7f)
        val sliced = MemorySegment.ofArray(backing).asSlice(2L, 5L).asLongByteBuffer()
        val constructed = CborByteString(sliced, tag = CborTag(24u))
        val cView = constructed.longByteBuffer
        cView.position(3L)

        val cUntagged = CborTags.untag(constructed) as CborByteString
        val cRetagged = CborTags.withOuterTag(cUntagged, 32L) as CborByteString
        for (copy in listOf(cUntagged, cRetagged)) {
            assertEquals(5L, copy.byteLength)
            assertContentEquals(expectedBytes, copy.toByteArray())
            assertContentEquals(expectedBytes, copy.toLongByteBuffer().toByteArray())
            val roundTrip = CborTags.untagAll(Cbor.decodeFull(Cbor.encodeToByteArray(copy))) as CborByteString
            assertContentEquals(expectedBytes, roundTrip.toByteArray())
        }
    }

    @Test
    fun `CborTags untag on KEEP_ALL CborMap keeps duplicate entryPairs size get hashCode equals and encodeCbor synchronized`() {
        // Tagged map 259({1: "a", 2: "x", 1: "b", 2: "y"})
        val initialEntries =
            listOf<Pair<CborDataItem, CborDataItem>>(
                CborInteger(1) to CborTextString("a"),
                CborInteger(2) to CborTextString("x"),
                CborInteger(1) to CborTextString("b"),
                CborInteger(2) to CborTextString("y"),
            )
        val taggedModel =
            CborMap.fromEntries(
                entries = initialEntries,
                tag = CborTag(259u),
                preserveEntryOrder = true,
                allowDuplicateKeys = true,
            )
        val wire = Cbor.encodeToByteArray(taggedModel, preserveEncode)

        val factories: List<() -> CborMap> =
            listOf(
                { Cbor.decodeFull(wire, keepAllDecode) as CborMap },
                { Cbor.decodeLazyFull(wire, keepAllDecode, preserveAstFidelity = true) as CborMap },
                {
                    CborMap.fromEntries(
                        entries = initialEntries,
                        tag = CborTag(259u),
                        preserveEntryOrder = true,
                        allowDuplicateKeys = true,
                    )
                },
            )

        for (build in factories) {
            val tagged = build()
            val untagged = CborTags.untag(tagged) as CborMap
            val retagged = CborTags.withOuterTag(untagged, 259L) as CborMap

            fun assertPeersSynced() {
                assertEquals(untagged.size, tagged.size)
                assertEquals(untagged.isEmpty(), tagged.isEmpty())
                assertEquals(untagged[CborInteger(1)], tagged[CborInteger(1)])
                assertEquals(untagged[CborInteger(2)], tagged[CborInteger(2)])
                assertEquals(untagged.entryPairs, tagged.entryPairs)
                assertEquals(tagged, retagged)
                assertEquals(tagged.hashCode(), retagged.hashCode())

                val encodedTagged = Cbor.decodeFull(Cbor.encodeToByteArray(tagged, allowDupEncode), keepAllDecode) as CborMap
                val encodedUntagged = Cbor.decodeFull(Cbor.encodeToByteArray(untagged, allowDupEncode), keepAllDecode) as CborMap
                val modelTagged =
                    Cbor.decodeFull(runBlocking { tagged.encodeCbor().toByteArray() }, keepAllDecode) as CborMap
                val modelUntagged =
                    Cbor.decodeFull(runBlocking { untagged.encodeCbor().toByteArray() }, keepAllDecode) as CborMap
                assertEquals(untagged.entryPairs, encodedTagged.entryPairs)
                assertEquals(untagged.entryPairs, encodedUntagged.entryPairs)
                assertEquals(untagged.entryPairs, modelTagged.entryPairs)
                assertEquals(untagged.entryPairs, modelUntagged.entryPairs)
            }

            assertPeersSynced()

            // Update active duplicate via Entry.setValue on untagged peer
            for (e in untagged.entries) {
                if (e.key == CborInteger(1)) {
                    e.setValue(CborTextString("b_updated"))
                }
            }
            assertEquals(
                listOf<Pair<CborDataItem, CborDataItem>>(
                    CborInteger(1) to CborTextString("a"),
                    CborInteger(2) to CborTextString("x"),
                    CborInteger(1) to CborTextString("b_updated"),
                    CborInteger(2) to CborTextString("y"),
                ),
                tagged.entryPairs,
            )
            assertPeersSynced()

            // Remove key 1 via tagged.keys.remove -> key 2 duplicates remain on all peers
            assertTrue(tagged.keys.remove(CborInteger(1)))
            assertEquals(
                listOf<Pair<CborDataItem, CborDataItem>>(
                    CborInteger(2) to CborTextString("x"),
                    CborInteger(2) to CborTextString("y"),
                ),
                untagged.entryPairs,
            )
            assertPeersSynced()

            // Collapse remaining duplicate via put on retagged peer
            retagged[CborInteger(2)] = CborTextString("final")
            assertNull(tagged.internalEntryPairs())
            assertNull(untagged.internalEntryPairs())
            assertEquals(listOf<Pair<CborDataItem, CborDataItem>>(CborInteger(2) to CborTextString("final")), tagged.entryPairs)
            assertPeersSynced()

            // Clear on untagged peer empties all peers
            val tagged2 = build()
            val untagged2 = CborTags.untag(tagged2) as CborMap
            untagged2.clear()
            assertTrue(tagged2.isEmpty())
            assertEquals(0, tagged2.size)
            assertEquals(emptyList(), tagged2.entryPairs)
            val clearedDecoded = Cbor.decodeFull(Cbor.encodeToByteArray(tagged2, allowDupEncode), keepAllDecode) as CborMap
            assertTrue(clearedDecoded.isEmpty())
            assertEquals(emptyList(), clearedDecoded.entryPairs)
        }
    }

    @Test
    fun `CborMap views Entry_setValue and replaceAll preserve unrelated duplicate pairs across small and large maps and decoders`() {
        for (uniqueKeyCount in listOf(4, 10)) {
            // Keys 1 and 2 have duplicate pairs; keys 3..uniqueKeyCount appear once
            val sourceEntries = ArrayList<Pair<CborDataItem, CborDataItem>>()
            sourceEntries.add(CborInteger(1) to CborTextString("k1_first"))
            sourceEntries.add(CborInteger(2) to CborTextString("k2_first"))
            for (k in 3..uniqueKeyCount) {
                sourceEntries.add(CborInteger(k.toLong()) to CborTextString("v$k"))
            }
            sourceEntries.add(CborInteger(1) to CborTextString("k1_active"))
            sourceEntries.add(CborInteger(2) to CborTextString("k2_active"))

            val wire =
                Cbor.encodeToByteArray(
                    CborMap.fromEntries(sourceEntries, preserveEntryOrder = true, allowDuplicateKeys = true),
                    preserveEncode,
                )

            fun runAcrossAllModes(mutate: (CborMap) -> Unit): List<Pair<CborDataItem, CborDataItem>> {
                val full = Cbor.decodeFull(wire, keepAllDecode) as CborMap
                val lazyFidelity = Cbor.decodeLazyFull(wire, keepAllDecode, preserveAstFidelity = true) as CborMap
                val lazy = Cbor.decodeLazyFull(wire, keepAllDecode) as CborMap
                val fromEntries = CborMap.fromEntries(sourceEntries, preserveEntryOrder = true, allowDuplicateKeys = true)

                mutate(full)
                mutate(lazyFidelity)
                mutate(lazy)
                mutate(fromEntries)

                assertEquals(full.size, lazyFidelity.size)
                assertEquals(full.size, lazy.size)
                assertEquals(full.size, fromEntries.size)
                assertEquals(full.entryPairs, lazyFidelity.entryPairs)
                assertEquals(full.entryPairs, lazy.entryPairs)
                assertEquals(full.entryPairs, fromEntries.entryPairs)
                assertEquals(full, lazyFidelity)
                assertEquals(full, lazy)
                assertEquals(full, fromEntries)
                assertEquals(full.hashCode(), lazyFidelity.hashCode())
                assertEquals(full.hashCode(), lazy.hashCode())
                assertEquals(full.hashCode(), fromEntries.hashCode())

                val fullBytes = Cbor.encodeToByteArray(full, allowDupEncode)
                val lazyFidelityBytes = Cbor.encodeToByteArray(lazyFidelity, preserveEncode)
                val lazyBytes = Cbor.encodeToByteArray(lazy, allowDupEncode)
                val fromEntriesBytes = Cbor.encodeToByteArray(fromEntries, preserveEncode)
                assertContentEquals(fullBytes, lazyFidelityBytes)
                assertContentEquals(fullBytes, lazyBytes)
                assertContentEquals(fullBytes, fromEntriesBytes)
                return full.entryPairs
            }

            // 1. Entry.setValue replaces only the active last pair for key 1 in place
            val afterSetValue =
                runAcrossAllModes { map ->
                    for (entry in map.entries) {
                        if (entry.key == CborInteger(1)) {
                            assertEquals(CborTextString("k1_active"), entry.setValue(CborTextString("k1_replaced")))
                        }
                    }
                }
            assertEquals(CborInteger(1) to CborTextString("k1_first"), afterSetValue[0])
            assertEquals(CborInteger(2) to CborTextString("k2_first"), afterSetValue[1])
            assertEquals(CborInteger(1) to CborTextString("k1_replaced"), afterSetValue[afterSetValue.size - 2])
            assertEquals(CborInteger(2) to CborTextString("k2_active"), afterSetValue[afterSetValue.size - 1])

            // 2. Map.replaceAll updates active values for all keys while preserving shadowed duplicates
            val afterReplaceAll =
                runAcrossAllModes { map ->
                    map.replaceAll { _, v -> CborTextString("${(v as CborTextString).value}!") }
                }
            assertEquals(CborInteger(1) to CborTextString("k1_first"), afterReplaceAll[0])
            assertEquals(CborInteger(2) to CborTextString("k2_first"), afterReplaceAll[1])
            assertEquals(CborInteger(1) to CborTextString("k1_active!"), afterReplaceAll[afterReplaceAll.size - 2])
            assertEquals(CborInteger(2) to CborTextString("k2_active!"), afterReplaceAll[afterReplaceAll.size - 1])

            // 3. keySet.remove on non-duplicate key preserves all duplicate pairs
            val afterKeyRemove =
                runAcrossAllModes { map ->
                    assertTrue(map.keys.remove(CborInteger(3)))
                }
            assertFalse(afterKeyRemove.any { it.first == CborInteger(3) })
            assertEquals(2, afterKeyRemove.count { it.first == CborInteger(1) })
            assertEquals(2, afterKeyRemove.count { it.first == CborInteger(2) })

            // 4. keySet.retainAll keeping key 1 and key 4 prunes key 2 duplicates while keeping key 1 duplicates
            val afterKeyRetain =
                runAcrossAllModes { map ->
                    assertTrue(map.keys.retainAll(setOf(CborInteger(1), CborInteger(4))))
                }
            assertEquals(
                listOf<Pair<CborDataItem, CborDataItem>>(
                    CborInteger(1) to CborTextString("k1_first"),
                    CborInteger(4) to CborTextString("v4"),
                    CborInteger(1) to CborTextString("k1_active"),
                ),
                afterKeyRetain,
            )

            // 5. values.remove on active value of key 2 removes all pairs for key 2 and preserves key 1 duplicates
            val afterValueRemove =
                runAcrossAllModes { map ->
                    assertTrue(map.values.remove(CborTextString("k2_active")))
                }
            assertFalse(afterValueRemove.any { it.first == CborInteger(2) })
            assertEquals(2, afterValueRemove.count { it.first == CborInteger(1) })

            // 6. entries.remove, removeAll, removeIf, and iterator.remove across views preserve unrelated duplicate pairs
            val afterEntryOps =
                runAcrossAllModes { map ->
                    assertTrue(map.entries.remove(SimpleImmutableEntry(CborInteger(3), CborTextString("v3"))))
                    val it = map.keys.iterator()
                    while (it.hasNext()) {
                        if (it.next() == CborInteger(4)) {
                            it.remove()
                        }
                    }
                }
            assertFalse(afterEntryOps.any { it.first == CborInteger(3) || it.first == CborInteger(4) })
            assertEquals(2, afterEntryOps.count { it.first == CborInteger(1) })
            assertEquals(2, afterEntryOps.count { it.first == CborInteger(2) })

            val afterBulkAndIterRemove =
                runAcrossAllModes { map ->
                    assertTrue(map.keys.removeAll(setOf(CborInteger(3))))
                    assertTrue(map.values.removeIf { it == CborTextString("k2_active") })
                    val entryIt = map.entries.iterator()
                    while (entryIt.hasNext()) {
                        if (entryIt.next().key == CborInteger(4)) {
                            entryIt.remove()
                        }
                    }
                }
            assertFalse(afterBulkAndIterRemove.any { it.first == CborInteger(2) || it.first == CborInteger(3) || it.first == CborInteger(4) })
            assertEquals(2, afterBulkAndIterRemove.count { it.first == CborInteger(1) })
        }
    }
}
