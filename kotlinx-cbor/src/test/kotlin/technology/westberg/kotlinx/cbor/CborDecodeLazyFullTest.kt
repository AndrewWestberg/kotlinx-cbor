package technology.westberg.kotlinx.cbor

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborEmbedded
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborSimpleValue
import technology.westberg.kotlinx.cbor.model.CborTag
import technology.westberg.kotlinx.cbor.model.CborTextString
import technology.westberg.kotlinx.cbor.model.decodeEmbeddedCbor
import technology.westberg.kotlinx.cbor.model.decodeEmbeddedCborSequence
import technology.westberg.kotlinx.cbor.model.isRawSliceLocked
import technology.westberg.kotlinx.cbor.model.untag
import java.lang.foreign.Arena
import java.nio.ByteBuffer
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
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

        // Truncated definite and indefinite maps with string keys throw CborException and roll back cursors
        for ((truncHex, expectedPath) in listOf(
            "a165616c706861" to "$.alpha",
            "bf65616c706861016462657461" to "$.beta",
        )) {
            val truncBytes = truncHex.hexToByteArray()
            val pad = byteArrayOf(0xde.toByte(), 0xad.toByte())
            val paddedTrunc = pad + truncBytes + byteArrayOf(0xbe.toByte())

            val exArr = assertFailsWith<CborException> { Cbor.decodeLazyFull(truncBytes) }
            assertEquals(expectedPath, exArr.containerPath)

            val exAst = assertFailsWith<CborException> { Cbor.decodeLazyFull(truncBytes, CborDecoderConfig.DEFAULT, true) }
            assertEquals(expectedPath, exAst.containerPath)

            val exSlice = assertFailsWith<CborException> { Cbor.decodeLazyFull(paddedTrunc, 2, truncBytes.size) }
            assertEquals(expectedPath, exSlice.containerPath)

            val truncLongBuf =
                LongByteBuffer.wrap(paddedTrunc).apply {
                    position(2L)
                    limit(2L + truncBytes.size.toLong())
                }
            val exLong = assertFailsWith<CborException> { Cbor.decodeLazyFull(truncLongBuf) }
            assertEquals(expectedPath, exLong.containerPath)
            assertEquals(2L, truncLongBuf.position())

            val truncNio = ByteBuffer.wrap(paddedTrunc, 2, truncBytes.size)
            val exNio = assertFailsWith<CborException> { Cbor.decodeLazyFull(truncNio) }
            assertEquals(expectedPath, exNio.containerPath)
            assertEquals(2, truncNio.position())

            val truncDirect =
                ByteBuffer.allocateDirect(paddedTrunc.size).apply {
                    put(paddedTrunc)
                    position(2)
                    limit(2 + truncBytes.size)
                }
            val exDirect = assertFailsWith<CborException> { Cbor.decodeLazyFull(truncDirect) }
            assertEquals(expectedPath, exDirect.containerPath)
            assertEquals(2, truncDirect.position())
        }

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

    private fun decodeAcrossAllFourLazyFullOverloads(
        bytes: ByteArray,
        config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
    ): List<CborDataItem> {
        val padPrefix = byteArrayOf(0xde.toByte(), 0xad.toByte(), 0xbe.toByte())
        val padSuffix = byteArrayOf(0xef.toByte(), 0x01)
        val padded = padPrefix + bytes + padSuffix

        // 1. decodeLazyFull(ByteArray, config) + CborCodec delegate
        val fromByteArray = Cbor.decodeLazyFull(bytes, config)
        val fromCodecByteArray = Cbor.configured(config, CborEncoderConfig.DEFAULT).decodeLazyFull(bytes)
        assertEquals(fromByteArray, fromCodecByteArray)

        // 2. decodeLazyFull(ByteArray, offset, length, config) + CborCodec delegate
        val fromSlice = Cbor.decodeLazyFull(padded, padPrefix.size, bytes.size, config)
        val fromCodecSlice =
            Cbor.configured(config, CborEncoderConfig.DEFAULT).decodeLazyFull(padded, padPrefix.size, bytes.size)
        assertEquals(fromSlice, fromCodecSlice)

        // 3. decodeLazyFull(LongByteBuffer, config) across heap and direct buffers
        val heapLbb =
            LongByteBuffer.wrap(padded.copyOf()).apply {
                position(padPrefix.size.toLong())
                limit((padPrefix.size + bytes.size).toLong())
            }
        val fromHeapLbb = Cbor.decodeLazyFull(heapLbb, config)
        assertEquals((padPrefix.size + bytes.size).toLong(), heapLbb.position())
        assertFalse(heapLbb.hasRemaining())

        val directSegment =
            Arena.ofAuto().allocate(padded.size.toLong()).apply {
                asByteBuffer().put(padded)
            }
        val directLbb =
            LongByteBuffer(
                position = padPrefix.size.toLong(),
                limit = (padPrefix.size + bytes.size).toLong(),
                capacity = padded.size.toLong(),
                memorySegment = directSegment,
            )
        val fromDirectLbb = Cbor.configured(config, CborEncoderConfig.DEFAULT).decodeLazyFull(directLbb)
        assertEquals((padPrefix.size + bytes.size).toLong(), directLbb.position())
        assertEquals(fromHeapLbb, fromDirectLbb)

        // 4. decodeLazyFull(ByteBuffer, config) across heap, read-only, and direct buffers
        val heapBb = ByteBuffer.wrap(padded.copyOf(), padPrefix.size, bytes.size)
        val fromHeapBb = Cbor.decodeLazyFull(heapBb, config)
        assertEquals(padPrefix.size + bytes.size, heapBb.position())

        val readOnlyBb = ByteBuffer.wrap(padded, padPrefix.size, bytes.size).asReadOnlyBuffer()
        val fromReadOnlyBb = Cbor.decodeLazyFull(readOnlyBb, config)
        assertEquals(padPrefix.size + bytes.size, readOnlyBb.position())

        val directBb =
            ByteBuffer.allocateDirect(padded.size).apply {
                put(padded)
                position(padPrefix.size)
                limit(padPrefix.size + bytes.size)
            }
        val fromDirectBb = Cbor.configured(config, CborEncoderConfig.DEFAULT).decodeLazyFull(directBb)
        assertEquals(padPrefix.size + bytes.size, directBb.position())

        val all = listOf(fromByteArray, fromSlice, fromHeapLbb, fromDirectLbb, fromHeapBb, fromReadOnlyBb, fromDirectBb)
        for (item in all) {
            assertTrue(item.isRawSliceLocked)
            assertEquals(fromByteArray, item)
        }
        return all
    }

    @Test
    fun `all four decodeLazyFull overloads validate slice bounds and unwrap definite chunked and nested Tag 24 payloads`() {
        // Slice bounds check on decodeLazyFull(ByteArray, offset, length)
        val sample = "01".hexToByteArray()
        assertFailsWith<IllegalArgumentException> { Cbor.decodeLazyFull(sample, -1, 1) }
        assertFailsWith<IllegalArgumentException> { Cbor.decodeLazyFull(sample, 0, -1) }
        assertFailsWith<IllegalArgumentException> { Cbor.decodeLazyFull(sample, 1, 1) }

        // 1. Standalone definite Tag 24 payload: 24(h'a262626201616102') -> {"bb": 1, "a": 2}
        val innerUnsortedBytes = "a262626201616102".hexToByteArray()
        val definiteTag24Wire = Cbor.encodeToByteArray(CborEmbedded.encodeBytes(innerUnsortedBytes))
        val expectedInnerMap =
            CborMap(
                linkedMapOf(
                    CborTextString("bb") to CborInteger(1L),
                    CborTextString("a") to CborInteger(2L),
                ),
            )
        for (lazyTag24 in decodeAcrossAllFourLazyFullOverloads(definiteTag24Wire)) {
            assertEquals(expectedInnerMap, lazyTag24.decodeEmbeddedCbor())
            assertFailsWith<CborException> {
                lazyTag24.decodeEmbeddedCbor(CborDecoderConfig.CORE_DETERMINISTIC)
            }
            assertContentEquals(definiteTag24Wire, Cbor.CORE_DETERMINISTIC.encodeToByteArray(lazyTag24))
        }

        // 2. Standalone chunked Tag 24 sequence payload: 24((_ h'0162', h'6869f5')) -> [1, "hi", true]
        val chunkedTag24SeqWire = "d8185f420162436869f5ff".hexToByteArray()
        val expectedSeq = listOf(CborInteger(1L), CborTextString("hi"), CborSimpleValue.TRUE)
        for (lazyChunkedTag24 in decodeAcrossAllFourLazyFullOverloads(chunkedTag24SeqWire)) {
            assertEquals(expectedSeq, lazyChunkedTag24.decodeEmbeddedCborSequence())
            assertFailsWith<CborException> { lazyChunkedTag24.decodeEmbeddedCbor() }
            assertContentEquals(chunkedTag24SeqWire, Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(lazyChunkedTag24))
        }

        // 3. Nested Tag 24 inside lazy containers across all 4 overloads:
        // Outer array (depth 1) -> map (depth 2) -> "emb" -> 55799(24(h'818107')) (tags add depth 3 & 4; inner [[7]] adds 2 => total 6)
        val innerNested = "818107".hexToByteArray()
        val doubleTaggedEmbedded =
            CborByteString(
                innerNested,
                tag = CborTag(CborTag.ENCODED_CBOR, CborTag(CborTag.SELF_DESCRIBED_CBOR)),
            )
        val outerEnvelope =
            CborArray(
                mutableListOf(
                    CborMap(
                        linkedMapOf(
                            CborTextString("emb") to doubleTaggedEmbedded,
                            CborTextString("peer") to CborInteger(99L),
                        ),
                    ),
                ),
            )
        val envelopeWire = Cbor.encodeToByteArray(outerEnvelope)

        val tightDepthCfg = CborDecoderConfig(streamConstraints = CborStreamConstraints(maxNestingDepth = 5))
        val sufficientDepthCfg = CborDecoderConfig(streamConstraints = CborStreamConstraints(maxNestingDepth = 6))

        for (lazyRoot in decodeAcrossAllFourLazyFullOverloads(envelopeWire, tightDepthCfg)) {
            val lazyMap = (lazyRoot as CborArray)[0] as CborMap
            val lazyEmbedded = lazyMap[CborTextString("emb")] as CborByteString
            assertTrue(lazyEmbedded.isRawSliceLocked)
            // Outer depth (array=1 + map=1 + 2 tags = 4) + inner [[7]] (depth=2) = 6 > maxNestingDepth=5
            assertFailsWith<CborException> {
                lazyEmbedded.decodeEmbeddedCbor(tightDepthCfg, ignoreOuterTags = true)
            }
            // Untagging outer 55799 preserves remaining parsedDepth (array=1 + map=1 + tag24=1 = 3; + inner 2 = 5 <= 5 -> succeeds,
            // while maxNestingDepth = 4 rejects!)
            val untaggedOnce = lazyEmbedded.untag()
            assertEquals(
                CborArray(mutableListOf(CborArray(mutableListOf(CborInteger(7L))))),
                untaggedOnce.decodeEmbeddedCbor(tightDepthCfg),
            )
            assertFailsWith<CborException> {
                untaggedOnce.decodeEmbeddedCbor(
                    CborDecoderConfig(streamConstraints = CborStreamConstraints(maxNestingDepth = 4)),
                )
            }

            // Mutating sibling unlocks root & map while keeping Tag 24 child slice-locked
            lazyMap[CborTextString("peer")] = CborInteger(100L)
            assertFalse(lazyRoot.isRawSliceLocked)
            assertFalse(lazyMap.isRawSliceLocked)
            assertTrue(lazyEmbedded.isRawSliceLocked)
        }

        for (lazyRoot in decodeAcrossAllFourLazyFullOverloads(envelopeWire, sufficientDepthCfg)) {
            val lazyMap = (lazyRoot as CborArray)[0] as CborMap
            val lazyEmbedded = lazyMap[CborTextString("emb")] as CborByteString
            assertEquals(
                CborArray(mutableListOf(CborArray(mutableListOf(CborInteger(7L))))),
                lazyEmbedded.decodeEmbeddedCbor(sufficientDepthCfg, ignoreOuterTags = true),
            )
        }
    }

    @Test
    fun `truncated maps with string byte-string and tagged keys preserve containerPath and post-EOF currentName under FULL tracking`(): Unit =
        runBlocking {
            data class TruncatedMapCase(
                val keyHex: String,
                val expectedPathPrefix: String,
                val expectedCurrentName: String,
            )

            val cases =
                listOf(
                    // ASCII identifier key: "alpha"
                    TruncatedMapCase(
                        keyHex = "65616c706861",
                        expectedPathPrefix = "$.alpha",
                        expectedCurrentName = "alpha",
                    ),
                    // Non-identifier ASCII key: "a-b"
                    TruncatedMapCase(
                        keyHex = "63612d62",
                        expectedPathPrefix = "$[\"a-b\"]",
                        expectedCurrentName = "a-b",
                    ),
                    // Non-identifier UTF-8 key: "\u00fc"
                    TruncatedMapCase(
                        keyHex = "62c3bc",
                        expectedPathPrefix = "$[\"\u00fc\"]",
                        expectedCurrentName = "\u00fc",
                    ),
                    // Byte-string key: h'cafe'
                    TruncatedMapCase(
                        keyHex = "42cafe",
                        expectedPathPrefix = "$[h'cafe']",
                        expectedCurrentName = "h'cafe'",
                    ),
                    // Single-tagged text key: 32("https://example.com")
                    TruncatedMapCase(
                        keyHex = "d8207368747470733a2f2f6578616d706c652e636f6d",
                        expectedPathPrefix = "$[32(\"https://example.com\")]",
                        expectedCurrentName = "32(\"https://example.com\")",
                    ),
                    // Single-tagged byte-string key: 23(h'0102')
                    TruncatedMapCase(
                        keyHex = "d7420102",
                        expectedPathPrefix = "$[23(h'0102')]",
                        expectedCurrentName = "23(h'0102')",
                    ),
                )

            val fullConfig = CborDecoderConfig(mapKeyTracking = MapKeyTracking.FULL)
            val fullDeterministicConfig = CborDecoderConfig.CORE_DETERMINISTIC.copy(mapKeyTracking = MapKeyTracking.FULL)
            val pad = byteArrayOf(0x11, 0x22)
            val suffix = byteArrayOf(0x33)

            for (case in cases) {
                // 1. Missing value right after map key (definite a1 + key, indefinite bf + key)
                for (mapHeader in listOf("a1", "bf")) {
                    val truncBytes = (mapHeader + case.keyHex).hexToByteArray()
                    val padded = pad + truncBytes + suffix

                    val exLazy = assertFailsWith<CborException> { Cbor.decodeLazyFull(truncBytes) }
                    assertEquals(case.expectedPathPrefix, exLazy.containerPath)

                    val exLazySlice = assertFailsWith<CborException> { Cbor.decodeLazyFull(padded, 2, truncBytes.size) }
                    assertEquals(case.expectedPathPrefix, exLazySlice.containerPath)

                    val lbb =
                        LongByteBuffer.wrap(padded).apply {
                            position(2L)
                            limit(2L + truncBytes.size.toLong())
                        }
                    val exLazyLbb = assertFailsWith<CborException> { Cbor.decodeLazyFull(lbb) }
                    assertEquals(case.expectedPathPrefix, exLazyLbb.containerPath)
                    assertEquals(2L, lbb.position())

                    val directBb =
                        ByteBuffer.allocateDirect(padded.size).apply {
                            put(padded)
                            position(2)
                            limit(2 + truncBytes.size)
                        }
                    val exLazyDirect = assertFailsWith<CborException> { Cbor.decodeLazyFull(directBb) }
                    assertEquals(case.expectedPathPrefix, exLazyDirect.containerPath)
                    assertEquals(2, directBb.position())

                    if (mapHeader == "a1") {
                        val exDetFull = assertFailsWith<CborException> { Cbor.decodeFull(truncBytes, fullDeterministicConfig) }
                        assertEquals(case.expectedPathPrefix, exDetFull.containerPath)
                    }

                    // Blocking slice CborParser: lazy token advance without readText/readBytes + post-EOF currentName
                    val sliceParser = CborParser.fromBytes(padded, 2, truncBytes.size, fullConfig)
                    assertEquals(CborTokenType.START_MAP, sliceParser.nextTokenBlocking())
                    val firstKeyTok = sliceParser.nextTokenBlocking()
                    if (firstKeyTok == CborTokenType.TAG) {
                        sliceParser.nextTokenBlocking()
                    }
                    val exStreamBlocking = assertFailsWith<CborException> { sliceParser.nextTokenBlocking() }
                    assertEquals(case.expectedPathPrefix, exStreamBlocking.containerPath)
                    assertEquals(case.expectedPathPrefix, sliceParser.containerPath())
                    assertEquals(case.expectedCurrentName, sliceParser.currentName)
                    assertEquals(case.expectedCurrentName, sliceParser.readContext.currentName)
                    assertEquals(truncBytes.size.toLong(), sliceParser.streamOffset)
                    sliceParser.close()
                    assertNull(sliceParser.currentName)
                    assertEquals("$", sliceParser.containerPath())
                    assertEquals(truncBytes.size.toLong(), sliceParser.streamOffset)

                    // Resetting closed slice parser rewinds cleanly to offset 0
                    sliceParser.reset()
                    assertEquals(CborTokenType.START_MAP, sliceParser.nextToken())
                    val exSkipSuspend = assertFailsWith<CborException> { sliceParser.skipChildren() }
                    assertEquals(case.expectedPathPrefix, exSkipSuspend.containerPath)
                    assertEquals(case.expectedCurrentName, sliceParser.currentName)
                    sliceParser.close()
                }

                // 2. Nested readCurrentDataItem* inside an enclosing FULL-tracked slice map with truncated nested array [1, <EOF>
                val nestedArrayTrunc = ("a1" + case.keyHex + "8201").hexToByteArray()
                val expectedNestedArrayPath = "${case.expectedPathPrefix}[1]"

                for (mode in 0..3) {
                    val buf =
                        LongByteBuffer.wrap(pad + nestedArrayTrunc + suffix).apply {
                            position(2L)
                            limit(2L + nestedArrayTrunc.size.toLong())
                        }
                    CborParser.fromBuffer(buf, fullConfig).use { parser ->
                        assertEquals(CborTokenType.START_MAP, parser.nextTokenBlocking())
                        val keyTok = parser.nextTokenBlocking()
                        if (keyTok == CborTokenType.TAG) {
                            parser.nextTokenBlocking()
                        }
                        assertEquals(CborTokenType.START_ARRAY, parser.nextTokenBlocking())
                        assertEquals(case.expectedCurrentName, parser.currentName)
                        val exNested =
                            assertFailsWith<CborException> {
                                when (mode) {
                                    0 -> parser.readCurrentDataItemBlocking()
                                    1 -> parser.readCurrentDetachedDataItemBlocking()
                                    2 -> parser.readCurrentDataItem()
                                    else -> parser.readCurrentDetachedDataItem()
                                }
                            }
                        assertEquals(expectedNestedArrayPath, exNested.containerPath)
                    }
                }

                // 3. Nested readCurrentDataItemBlocking / readCurrentDetachedDataItemBlocking with truncated inner map {"inner": <EOF>}
                val nestedMapTrunc = ("a1" + case.keyHex + "a165696e6e6572").hexToByteArray()
                val expectedNestedMapPath = "${case.expectedPathPrefix}.inner"
                for (detached in listOf(false, true)) {
                    CborParser.fromBytes(nestedMapTrunc, fullConfig).use { parser ->
                        assertEquals(CborTokenType.START_MAP, parser.nextTokenBlocking())
                        val keyTok = parser.nextTokenBlocking()
                        if (keyTok == CborTokenType.TAG) {
                            parser.nextTokenBlocking()
                        }
                        assertEquals(CborTokenType.START_MAP, parser.nextTokenBlocking())
                        val exInnerMap =
                            assertFailsWith<CborException> {
                                if (detached) {
                                    parser.readCurrentDetachedDataItemBlocking()
                                } else {
                                    parser.readCurrentDataItemBlocking()
                                }
                            }
                        assertEquals(expectedNestedMapPath, exInnerMap.containerPath)
                    }
                }
            }

            // 4. Suppressed string-key errors under FULL tracking: truncated incremental key and non-preferred bignum key
            val truncKeyPayload = "a1646162".hexToByteArray() // {"ab<EOF>, declared 4 bytes
            CborParser.fromBytes(truncKeyPayload, fullConfig).use { parser ->
                assertEquals(CborTokenType.START_MAP, parser.nextTokenBlocking())
                assertEquals(CborTokenType.TEXT_STRING, parser.nextTokenBlocking())
                val dst = ByteArray(4)
                assertEquals(2, parser.readPayloadBytesBlocking(dst, 0, 4))
                val exKey = assertFailsWith<CborException> { parser.readPayloadBytesBlocking(dst, 2, 2) }
                assertEquals("$[key@1(0B)]", exKey.containerPath)
                assertNull(parser.currentName)
            }

            val nonPreferredBignumKeyMap = "a1c242000101".hexToByteArray() // {2(h'0001'): 1}
            val strictFullCfg = CborDecoderConfig(requirePreferredSerialization = true, mapKeyTracking = MapKeyTracking.FULL)
            CborParser.fromBytes(nonPreferredBignumKeyMap, strictFullCfg).use { parser ->
                assertEquals(CborTokenType.START_MAP, parser.nextTokenBlocking())
                assertEquals(CborTokenType.TAG, parser.nextTokenBlocking())
                assertFailsWith<CborException> { parser.nextTokenBlocking() }
                // Advancing past suppressed bignum payload triggers finalizeStringKey(suppressError = true)
                assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextTokenBlocking())
                assertNull(parser.currentName)
            }
        }
}
