package technology.westberg.kotlinx.cbor

import com.sun.management.ThreadMXBean
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborTag
import technology.westberg.kotlinx.cbor.model.CborTextString
import technology.westberg.kotlinx.cbor.model.MultiSlabSlice
import java.io.ByteArrayOutputStream
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.management.ManagementFactory
import java.nio.ByteBuffer
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SegmentHashAndDeferredWrapperTest {
    private fun referencePolynomialHash(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size - offset,
        seed: Int = 1,
    ): Int {
        var result = seed
        for (i in 0 until length) {
            result = 31 * result + bytes[offset + i].toInt()
        }
        return result
    }

    private fun encodeDefiniteByteStringHeader(len: Int): ByteArray =
        when {
            len <= 23 -> byteArrayOf((0x40 or len).toByte())
            len <= 0xff -> byteArrayOf(0x58, len.toByte())
            else -> byteArrayOf(0x59, (len ushr 8).toByte(), len.toByte())
        }

    @Test
    fun `unrolled 8-byte polynomial hashing matches exact byte-by-byte polynomial across lengths alignments and signed bytes`() {
        val rng = Random(0x5EED_C0DE)
        Arena.ofConfined().use { arena ->
            val nativeBase = arena.allocate(256L)
            for (len in 0..129) {
                val payload =
                    ByteArray(len) { idx ->
                        when (idx % 5) {
                            0 -> 0x80.toByte()
                            1 -> 0xff.toByte()
                            2 -> 0x7f.toByte()
                            3 -> 0x00.toByte()
                            else -> rng.nextInt().toByte()
                        }
                    }
                for (seed in intArrayOf(0, 1, 2, -1, 0x1234_5678, -0x6543_210f)) {
                    val expected = referencePolynomialHash(payload, seed = seed)
                    for (misalign in 0..15) {
                        val padded = ByteArray(misalign + len + 7) { 0x5a }
                        payload.copyInto(padded, destinationOffset = misalign)
                        val heapSlice = MemorySegment.ofArray(padded).asSlice(misalign.toLong(), len.toLong())
                        assertEquals(
                            expected,
                            heapSlice.asLongByteBuffer().contentHashCode(seed),
                            "Heap LongByteBuffer mismatch at len=$len misalign=$misalign seed=$seed",
                        )

                        MemorySegment.copy(MemorySegment.ofArray(payload), 0L, nativeBase, misalign.toLong(), len.toLong())
                        val nativeSlice = nativeBase.asSlice(misalign.toLong(), len.toLong())
                        assertEquals(
                            expected,
                            nativeSlice.asLongByteBuffer().contentHashCode(seed),
                            "Native LongByteBuffer mismatch at len=$len misalign=$misalign seed=$seed",
                        )
                    }
                }

                // Also verify CborByteString.hashCode across ByteArray wire, MemorySegment wire, MultiSlabSlice, and owned buffer
                val hdr = encodeDefiniteByteStringHeader(len)
                val wire = hdr + payload
                val fromOwned = CborByteString(payload)
                val fromHeapWire = Cbor.decodeFull(wire) as CborByteString
                val nativeWire =
                    arena.allocate(wire.size.toLong()).also {
                        it.copyFrom(MemorySegment.ofArray(wire))
                    }
                val fromNativeWire = CborByteString.trusted(tag = null, cbor = nativeWire)
                val splitAt = (wire.size / 2).coerceAtLeast(1)
                val multiSlab =
                    MultiSlabSlice(
                        segments =
                            arrayOf(
                                MemorySegment.ofArray(wire.copyOfRange(0, splitAt)),
                                MemorySegment.ofArray(wire.copyOfRange(splitAt, wire.size)),
                            ),
                        byteLength = wire.size.toLong(),
                        firstByte = wire[0],
                    )
                val fromMultiSlab = CborByteString.trusted(tag = null, cbor = multiSlab)

                val expectedItemHash = referencePolynomialHash(payload, seed = 2)
                assertEquals(expectedItemHash, fromOwned.hashCode(), "Owned buffer hash mismatch at len=$len")
                assertEquals(expectedItemHash, fromHeapWire.hashCode(), "Heap wire hash mismatch at len=$len")
                assertEquals(expectedItemHash, fromNativeWire.hashCode(), "Native wire hash mismatch at len=$len")
                assertEquals(expectedItemHash, fromMultiSlab.hashCode(), "MultiSlabSlice hash mismatch at len=$len")
                assertTrue(fromHeapWire.hasCachedHash)
                assertTrue(fromNativeWire.hasCachedHash)
                assertTrue(fromMultiSlab.hasCachedHash)
                assertNull(fromHeapWire.cachedBufferOrNull(), "Hashing must not materialize LongByteBuffer")
                assertNull(fromNativeWire.cachedBufferOrNull(), "Hashing must not materialize LongByteBuffer")
                assertNull(fromMultiSlab.cachedBufferOrNull(), "Hashing must not materialize LongByteBuffer")
                assertTrue(fromMultiSlab.isMultiSlabRawWire(), "Hashing MultiSlabSlice must not coalesce rawWire")
            }
        }
    }

    @Test
    fun `CborByteString wrapper-free equals covers all backing combinations and mutable longByteBuffer escape clears cachedHash`() {
        Arena.ofConfined().use { arena ->
            val payloadA = ByteArray(37) { (it * 13 + 0x81).toByte() }
            val payloadB = payloadA.copyOf().also { it[36] = (it[36].toInt() xor 1).toByte() }

            fun variants(bytes: ByteArray): List<CborByteString> {
                val wire1 = encodeDefiniteByteStringHeader(bytes.size) + bytes
                // Non-preferred 2-byte header width for identical payload
                val wire2 = byteArrayOf(0x59, 0x00, bytes.size.toByte()) + bytes
                val padded = ByteArray(5 + wire1.size + 3) { 0x33 }
                wire1.copyInto(padded, destinationOffset = 5)

                val heapSliceItem = CborByteString.trustedSlice(null, padded, 5, wire1.size)
                val nativeSeg =
                    arena.allocate(wire2.size.toLong()).also {
                        it.copyFrom(MemorySegment.ofArray(wire2))
                    }
                val nativeItem = CborByteString.trusted(null, nativeSeg)
                val multi1 =
                    MultiSlabSlice(
                        segments =
                            arrayOf(
                                MemorySegment.ofArray(wire1.copyOfRange(0, 1)),
                                MemorySegment.ofArray(wire1.copyOfRange(1, 14)),
                                MemorySegment.ofArray(wire1.copyOfRange(14, wire1.size)),
                            ),
                        byteLength = wire1.size.toLong(),
                        firstByte = wire1[0],
                    )
                val multi2 =
                    MultiSlabSlice(
                        segments =
                            arrayOf(
                                MemorySegment.ofArray(wire2.copyOfRange(0, 2)),
                                MemorySegment.ofArray(wire2.copyOfRange(2, 21)),
                                MemorySegment.ofArray(wire2.copyOfRange(21, wire2.size)),
                            ),
                        byteLength = wire2.size.toLong(),
                        firstByte = wire2[0],
                    )
                val multiItem1 = CborByteString.trusted(null, multi1)
                val multiItem2 = CborByteString.trusted(null, multi2)
                val ownedItem = CborByteString(bytes)
                return listOf(heapSliceItem, nativeItem, multiItem1, multiItem2, ownedItem)
            }

            val groupA = variants(payloadA)
            val groupB = variants(payloadB)
            for (x in groupA) {
                for (y in groupA) {
                    assertEquals(x, y)
                    assertEquals(x.hashCode(), y.hashCode())
                }
                for (z in groupB) {
                    assertNotEquals(x, z)
                }
            }
            // None of the wire-backed variants materialized a LongByteBuffer or coalesced MultiSlabSlice
            for (i in 0..3) {
                assertNull(groupA[i].cachedBufferOrNull())
                assertNull(groupB[i].cachedBufferOrNull())
            }
            assertTrue(groupA[2].isMultiSlabRawWire())
            assertTrue(groupA[3].isMultiSlabRawWire())

            // Escaping mutable longByteBuffer clears cachedHash and reflects subsequent in-place byte mutations
            val mutableItem = CborByteString(byteArrayOf(10, 20, 30, 40))
            val initialHash = mutableItem.hashCode()
            assertTrue(mutableItem.hasCachedHash)
            val escapedBuf = mutableItem.longByteBuffer
            assertFalse(mutableItem.hasCachedHash, "Mutable longByteBuffer escape must clear cachedHash")
            escapedBuf.position = 2L
            escapedBuf.put(99.toByte())
            escapedBuf.position = 0L
            val mutatedHash = mutableItem.hashCode()
            assertNotEquals(initialHash, mutatedHash)
            assertFalse(mutableItem.hasCachedHash, "Escaped mutable buffer must not re-cache stale hash")
            assertEquals(CborByteString(byteArrayOf(10, 20, 99, 40)), mutableItem)
        }
    }

    @Test
    fun `10000-entry 32-byte CborByteString map hashes and compares with zero LongByteBuffer or wrapper allocations`() {
        val count = 10_000
        val wire =
            CborGenerator.toByteArray {
                writeStartMapBlocking(count.toLong())
                val buf = ByteArray(32)
                for (i in 0 until count) {
                    buf[0] = (i ushr 24).toByte()
                    buf[1] = (i ushr 16).toByte()
                    buf[2] = (i ushr 8).toByte()
                    buf[3] = i.toByte()
                    for (b in 4 until 32) {
                        buf[b] = (i * 31 + b).toByte()
                    }
                    writeByteStringBlocking(buf)
                    writeIntBlocking(i)
                }
                writeEndMapBlocking()
            }

        val keyArrayWire =
            CborGenerator.toByteArray {
                writeStartArrayBlocking(count.toLong())
                val buf = ByteArray(32)
                for (i in 0 until count) {
                    buf[0] = (i ushr 24).toByte()
                    buf[1] = (i ushr 16).toByte()
                    buf[2] = (i ushr 8).toByte()
                    buf[3] = i.toByte()
                    for (b in 4 until 32) {
                        buf[b] = (i * 31 + b).toByte()
                    }
                    writeByteStringBlocking(buf)
                }
                writeEndArrayBlocking()
            }

        val decoded = Cbor.decodeFull(wire) as CborMap
        assertEquals(count, decoded.size)

        // Decode lookup keys from an array so they are distinct CborByteString instances starting without cached hashes
        val lookupArray = Cbor.decodeFull(keyArrayWire) as CborArray
        val lookupKeys = lookupArray.map { it as CborByteString }
        for (k in lookupKeys) {
            assertFalse(k.hasCachedHash, "Lookup copy keys start without cached hash before first lookup")
            assertNull(k.cachedBufferOrNull())
        }

        val threadBean = ManagementFactory.getThreadMXBean() as? ThreadMXBean
        val allocSupported = threadBean != null && threadBean.isThreadAllocatedMemorySupported
        if (allocSupported) {
            threadBean.isThreadAllocatedMemoryEnabled = true
        }

        // Warm up JIT on lookup path using a small sample without touching all lookupKeys
        for (w in 0 until 200) {
            val probe =
                CborByteString.trustedSlice(
                    null,
                    keyArrayWire,
                    lookupKeys[w % 16].rawWireOffset(),
                    lookupKeys[w % 16].rawWireLength(),
                )
            assertNotNull(decoded[probe])
        }

        val tid = Thread.currentThread().threadId()
        val beforeBytes = if (allocSupported) threadBean.getThreadAllocatedBytes(tid) else 0L
        var sum = 0L
        for (i in 0 until count) {
            val k = lookupKeys[i]
            val v = decoded[k] as CborInteger
            sum += v.ulongValue.toLong()
        }
        val afterBytes = if (allocSupported) threadBean.getThreadAllocatedBytes(tid) else 0L
        assertEquals((count.toLong() * (count - 1)) / 2L, sum)

        for (k in lookupKeys) {
            assertTrue(k.hasCachedHash)
            assertNull(k.cachedBufferOrNull(), "Lookup must not allocate LongByteBuffer on CborByteString keys")
        }
        for (entryKey in decoded.keys) {
            val bs = entryKey as CborByteString
            assertTrue(bs.hasCachedHash)
            assertNull(bs.cachedBufferOrNull(), "Map decode must not allocate LongByteBuffer on CborByteString keys")
        }
        if (allocSupported) {
            val allocated = afterBytes - beforeBytes
            assertTrue(
                allocated <= 4096L,
                "Expected ~0 B allocated during 10,000 CborByteString hashCode+equals lookups, got $allocated B",
            )

            // Prove decoded's LinkedHashMap table has exact capacity 16,384 (threshold 12,288):
            // inserting 2,288 entries (10,000 -> 12,288) allocates only LinkedHashMap$Entry nodes (< 105 KiB),
            // while entry #12,289 triggers resize to Node[32768] (> 131 KiB in a single put).
            @Suppress("UNCHECKED_CAST")
            val backingMap = decoded.mapStorageOrNull() as LinkedHashMap<CborDataItem, CborDataItem>
            val extraKeys = Array<CborDataItem>(2_289) { idx -> CborInteger((count + idx).toLong()) }
            val fallbackVal = CborInteger(0L)
            val beforeFill = threadBean.getThreadAllocatedBytes(tid)
            for (idx in 0 until 2_288) {
                backingMap[extraKeys[idx]] = fallbackVal
            }
            val afterFill = threadBean.getThreadAllocatedBytes(tid)
            backingMap[extraKeys[2_288]] = fallbackVal
            val afterResizePut = threadBean.getThreadAllocatedBytes(tid)
            assertTrue(
                afterFill - beforeFill < 110_000L,
                "Expected zero table resize up to 12,288 entries, allocated ${afterFill - beforeFill} B",
            )
            assertTrue(
                afterResizePut - afterFill >= 131_072L,
                "Expected Node[32768] resize on entry 12,289, allocated ${afterResizePut - afterFill} B",
            )
        }
    }

    @Test
    fun `decoded CborMap CborArray and chunked CborByteString defer wrappers and propagate invalidation across ancestors`(): Unit =
        runBlocking {
            // Root map -> small 2-element array + nested map -> chunked byte string
            // Exercises direct MutableMap/MutableList storage, inline CborArray cachedHash, and TreeFrame parent links.
            val nestedWire =
                ByteArrayOutputStream().apply {
                    write(0xa2) // map(2)
                    write("647574786f".hexToByteArray()) // "utxo"
                    write(0x82) // array(2): small array fast path
                    write("4401020304".hexToByteArray()) // h'01020304'
                    write(0x00) // 0
                    write("646e657374".hexToByteArray()) // "nest"
                    write(0xa1) // map(1)
                    write("64626c6f62".hexToByteArray()) // "blob"
                    write("5f42aa1142bb22ff".hexToByteArray()) // (_ h'aa11', h'bb22')
                }.toByteArray()

            val root = Cbor.decodeFull(nestedWire) as CborMap
            val utxoArr = root[CborTextString("utxo")] as CborArray
            val innerMap = root[CborTextString("nest")] as CborMap
            val chunkedBlob = innerMap[CborTextString("blob")] as CborByteString

            // Prime cached hashes on all levels
            val rootHash0 = root.hashCode()
            val utxoHash0 = utxoArr.hashCode()
            val innerHash0 = innerMap.hashCode()
            val blobHash0 = chunkedBlob.hashCode()

            assertTrue(root.hasCachedHash && root.hasRawWire)
            assertTrue(utxoArr.hasCachedHash && utxoArr.hasRawWire)
            assertNull(utxoArr.parentStateOrNull().let { it as? List<*> }, "Small CborArray must cache hash inline without ArrayAux")
            assertTrue(innerMap.hasCachedHash && innerMap.hasRawWire)
            assertTrue(chunkedBlob.hasCachedHash && chunkedBlob.hasRawWire)

            // 1. Mutating chunked CborByteString clears rawWire and cachedHash on itself, innerMap, and root (leaving sibling utxoArr intact)
            chunkedBlob.chunks!!.add(CborByteString(byteArrayOf(0xcc.toByte())))
            assertFalse(chunkedBlob.hasRawWire)
            assertFalse(chunkedBlob.hasCachedHash)
            assertFalse(innerMap.hasRawWire)
            assertFalse(innerMap.hasCachedHash)
            assertFalse(root.hasRawWire)
            assertFalse(root.hasCachedHash)
            assertTrue(utxoArr.hasRawWire, "Unmodified sibling array keeps its rawWire")
            assertTrue(utxoArr.hasCachedHash, "Unmodified sibling array keeps its cachedHash")
            assertNotEquals(blobHash0, chunkedBlob.hashCode())
            assertNotEquals(innerHash0, innerMap.hashCode())
            assertNotEquals(rootHash0, root.hashCode())

            // 2. Re-decode and mutate small CborArray directly -> clears rawWire and cachedHash on utxoArr and root
            val root2 = Cbor.decodeFull(nestedWire) as CborMap
            val utxoArr2 = root2[CborTextString("utxo")] as CborArray
            assertEquals(rootHash0, root2.hashCode())
            assertTrue(root2.hasCachedHash && utxoArr2.hasCachedHash)
            utxoArr2[1] = CborInteger(7)
            assertFalse(utxoArr2.hasRawWire)
            assertFalse(utxoArr2.hasCachedHash)
            assertFalse(root2.hasRawWire)
            assertFalse(root2.hasCachedHash)
            assertNotEquals(utxoHash0, utxoArr2.hashCode())

            // 3. Re-decode and mutate inner CborMap directly -> clears rawWire and cachedHash on innerMap and root
            val root3 = Cbor.decodeFull(nestedWire) as CborMap
            val innerMap3 = root3[CborTextString("nest")] as CborMap
            assertEquals(rootHash0, root3.hashCode())
            assertTrue(root3.hasCachedHash && innerMap3.hasCachedHash)
            innerMap3[CborTextString("extra")] = CborInteger(42)
            assertFalse(innerMap3.hasRawWire)
            assertFalse(innerMap3.hasCachedHash)
            assertFalse(root3.hasRawWire)
            assertFalse(root3.hasCachedHash)
        }

    @Test
    fun `TreeFrame caps truncated oversized definite map and array headers within maxPreallocationBytes`(): Unit =
        runBlocking {
            val smallCapCfg =
                CborDecoderConfig(
                    streamConstraints = CborStreamConstraints(maxPreallocationBytes = 1024),
                )

            // Truncated definite map claiming 1,000,000,000 entries inside a 200 KiB buffer (larger than maxPreallocationBytes)
            val truncatedMapBytes = ByteArray(200_000)
            truncatedMapBytes[0] = 0xba.toByte() // map(4-byte uint: 0x3b9aca00 = 1_000_000_000)
            truncatedMapBytes[1] = 0x3b
            truncatedMapBytes[2] = 0x9a.toByte()
            truncatedMapBytes[3] = 0xca.toByte()
            truncatedMapBytes[4] = 0x00
            // Fill only 10 valid entries then hit 0x00/EOF mismatch or truncate right after 5 bytes
            val shortTruncatedMap = truncatedMapBytes.copyOfRange(0, 5)
            assertFailsWith<CborException> {
                Cbor.decodeFull(shortTruncatedMap, smallCapCfg)
            }

            // Truncated definite array claiming 1,000,000,000 items
            val shortTruncatedArr = byteArrayOf(0x9a.toByte(), 0x3b, 0x9a.toByte(), 0xca.toByte(), 0x00)
            assertFailsWith<CborException> {
                Cbor.decodeFull(shortTruncatedArr, smallCapCfg)
            }

            // Valid 500-entry map under maxPreallocationBytes = 1024 still decodes all 500 entries cleanly via resize
            val valid500 =
                CborGenerator.toByteArray {
                    writeStartMapBlocking(500)
                    for (i in 0 until 500) {
                        writeIntBlocking(i)
                        writeIntBlocking(i + 1)
                    }
                    writeEndMapBlocking()
                }
            val decoded500 = Cbor.decodeFull(valid500, smallCapCfg) as CborMap
            assertEquals(500, decoded500.size)

            // Also verify both Cbor.decodeFull and CborChannel avoid ~65 KiB of intermediate Node[] rehashes
            // on a 10,000-entry definite map under default maxPreallocationBytes (65,536) vs capped (512).
            val valid10k =
                CborGenerator.toByteArray {
                    writeStartMapBlocking(10_000)
                    for (i in 0 until 10_000) {
                        writeIntBlocking(i)
                        writeBooleanBlocking(true)
                    }
                    writeEndMapBlocking()
                }
            val tinyPreallocCfg =
                CborDecoderConfig(
                    streamConstraints = CborStreamConstraints(maxPreallocationBytes = 512),
                )

            suspend fun decodeViaChannel(cfg: CborDecoderConfig): CborMap =
                coroutineScope {
                    val channel = CborChannel(bufferSize = 4096L, decoderConfig = cfg)
                    val writer =
                        launch(start = CoroutineStart.UNDISPATCHED) {
                            var pos = 0
                            while (pos < valid10k.size) {
                                val step = minOf(1024, valid10k.size - pos)
                                channel.write(ByteBuffer.wrap(valid10k, pos, step))
                                pos += step
                            }
                            channel.close()
                        }
                    val res = channel.read() as CborMap
                    writer.join()
                    res
                }

            // Warm up both paths
            repeat(3) {
                assertEquals(10_000, (Cbor.decodeFull(valid10k) as CborMap).size)
                assertEquals(10_000, (Cbor.decodeFull(valid10k, tinyPreallocCfg) as CborMap).size)
                assertEquals(10_000, decodeViaChannel(CborDecoderConfig.DEFAULT).size)
                assertEquals(10_000, decodeViaChannel(tinyPreallocCfg).size)
            }

            val threadBean = ManagementFactory.getThreadMXBean() as? ThreadMXBean
            if (threadBean != null && threadBean.isThreadAllocatedMemorySupported) {
                threadBean.isThreadAllocatedMemoryEnabled = true
                val tid = Thread.currentThread().threadId()

                val b0 = threadBean.getThreadAllocatedBytes(tid)
                val fullDefault = Cbor.decodeFull(valid10k) as CborMap
                val b1 = threadBean.getThreadAllocatedBytes(tid)
                val fullTiny = Cbor.decodeFull(valid10k, tinyPreallocCfg) as CborMap
                val b2 = threadBean.getThreadAllocatedBytes(tid)
                assertEquals(10_000, fullDefault.size + fullTiny.size - 10_000)
                val sliceSaved = (b2 - b1) - (b1 - b0)
                assertTrue(
                    sliceSaved >= 50_000L,
                    "Expected default Cbor.decodeFull to save >=50 KiB of Node[] rehashes vs 512 B cap, saved $sliceSaved B",
                )

                val c0 = threadBean.getThreadAllocatedBytes(tid)
                val chanDefault = decodeViaChannel(CborDecoderConfig.DEFAULT)
                val c1 = threadBean.getThreadAllocatedBytes(tid)
                val chanTiny = decodeViaChannel(tinyPreallocCfg)
                val c2 = threadBean.getThreadAllocatedBytes(tid)
                assertEquals(10_000, chanDefault.size + chanTiny.size - 10_000)
                val chanSaved = (c2 - c1) - (c1 - c0)
                assertTrue(
                    chanSaved >= 50_000L,
                    "Expected default CborChannel to save >=50 KiB of Node[] rehashes vs 512 B cap, saved $chanSaved B",
                )
            }
        }

    @Test
    fun `CborParser MapKeyTracking FULL routes single-tag keys outside KEY_COMPLEX and pools composite slabs on pipes`(): Unit =
        runBlocking {
            // 1. Single-tag scalars and bignums (definite & indefinite) bypass complexStates and sharedComplexKeyPool,
            // while keeping Tag 2 / Tag 3 bignums distinct from plain integers and untagged byte strings!
            val distinctSingleTagMap =
                ByteArrayOutputStream().apply {
                    write(0xa7) // map(7)
                    // 1) plain integer 1
                    write(0x01)
                    write(0x01)
                    // 2) untagged byte string h'01'
                    write("4101".hexToByteArray())
                    write(0x02)
                    // 3) Tag 2 positive bignum 2(h'01')
                    write("c24101".hexToByteArray())
                    write(0x03)
                    // 4) Tag 3 negative bignum 3(h'01')
                    write("c34101".hexToByteArray())
                    write(0x04)
                    // 5) Plain negative integer -2 (encoded 0x21, mathematically equal to 3(h'01') only if normalized, distinct when normalizeBignums=false)
                    write(0x21)
                    write(0x05)
                    // 6) Indefinite-length Tag 2 bignum 2((_ h'01', h'02'))
                    write("c25f41014102ff".hexToByteArray())
                    write(0x06)
                    // 7) Single-tagged scalar 1(100)
                    write("c11864".hexToByteArray())
                    write(0x07)
                }.toByteArray()

            val sliceParser = CborParser.fromBytes(distinctSingleTagMap, CborDecoderConfig.DEFAULT)
            val seenKeyNames = ArrayList<String>()
            assertEquals(CborTokenType.START_MAP, sliceParser.nextTokenBlocking())
            while (true) {
                var keyTok = sliceParser.nextTokenBlocking() ?: break
                if (keyTok == CborTokenType.END_MAP) break
                while (keyTok == CborTokenType.TAG) {
                    keyTok = sliceParser.nextTokenBlocking()!!
                }
                if (keyTok.isStructureStart) {
                    sliceParser.skipChildrenBlocking()
                }
                assertEquals(CborTokenType.UNSIGNED_INTEGER, sliceParser.nextTokenBlocking())
                seenKeyNames.add(sliceParser.currentName ?: "")
            }
            assertNull(sliceParser.nextTokenBlocking())
            assertEquals(listOf("1", "h'01'", "2(h'01')", "3(h'01')", "-2", "2(h'0102')", "1(100)"), seenKeyNames)

            val framePoolField = CborParser::class.java.getDeclaredField("framePool").apply { isAccessible = true }
            val complexPoolField = CborParser::class.java.getDeclaredField("sharedComplexKeyPool").apply { isAccessible = true }
            val frame0 = (framePoolField.get(sliceParser) as List<*>)[0]!!
            val mapStateField = frame0.javaClass.getDeclaredField("mapState").apply { isAccessible = true }
            val mapState0 = mapStateField.get(frame0)!!
            val complexStatesField = mapState0.javaClass.getDeclaredField("complexStates").apply { isAccessible = true }
            assertNull(complexStatesField.get(mapState0), "Single-tag keys must bypass complexStates")
            assertNull(complexPoolField.get(sliceParser), "Single-tag keys must bypass sharedComplexKeyPool")

            // 2. Duplicate single-tag bignum with different definite vs indefinite chunking IS rejected as duplicate!
            val dupBignumWire = "a2c242010201c25f41014102ff02".hexToByteArray()
            assertFailsWith<CborException> {
                val p = CborParser.fromBytes(dupBignumWire, CborDecoderConfig.DEFAULT)
                while (p.nextTokenBlocking() != null) {
                    // must fail on duplicate 2(h'0102')
                }
            }

            // 3. Multi-tag chains (e.g. 99(2(h'01'))) and tagged containers (e.g. 99([1, 2])) promote cleanly to KEY_COMPLEX
            val multiTagDupWire = "a2d863c2410101d863c258010102".hexToByteArray()
            assertFailsWith<CborException> {
                val p = CborParser.fromBytes(multiTagDupWire, CborDecoderConfig.DEFAULT)
                while (p.nextTokenBlocking() != null) {
                    // must fail on duplicate 99(2(h'01'))
                }
            }
            val taggedContainerDupWire = "a2d8638201020ad863980201020b".hexToByteArray()
            assertFailsWith<CborException> {
                val p = CborParser.fromBytes(taggedContainerDupWire, CborDecoderConfig.DEFAULT)
                while (p.nextTokenBlocking() != null) {
                    // must fail on duplicate 99([1, 2])
                }
            }

            // 4. Streaming >600 composite [tx_id_32B, index] keys over a tiny 64-byte CborBytePipe exercises multiple 16 KiB slabs
            // in KeySlabPool (> 22 KiB of key bytes) and catches a late duplicate across slab boundaries!
            val compositeCount = 650
            val pipeCompositeWire =
                CborGenerator.toByteArray(CborEncoderConfig(allowDuplicateMapKeys = true)) {
                    writeStartMapBlocking((compositeCount + 1).toLong())
                    val tx = ByteArray(32)
                    for (i in 0 until compositeCount) {
                        tx[0] = (i ushr 8).toByte()
                        tx[1] = i.toByte()
                        for (b in 2 until 32) tx[b] = (i + b).toByte()
                        writeStartArrayBlocking(2)
                        writeByteStringBlocking(tx)
                        writeIntBlocking(i and 3)
                        writeEndArrayBlocking()
                        writeIntBlocking(i)
                    }
                    // Duplicate entry 0 at the very end (spanning > 16 KiB slab boundary from entry 0!)
                    tx[0] = 0
                    tx[1] = 0
                    for (b in 2 until 32) tx[b] = b.toByte()
                    writeStartArrayBlocking(2)
                    writeByteStringBlocking(tx)
                    writeIntBlocking(0)
                    writeEndArrayBlocking()
                    writeIntBlocking(9999)
                    writeEndMapBlocking()
                }

            assertFailsWith<CborException> {
                coroutineScope {
                    val pipe = CborBytePipe(capacity = 64L)
                    val writer =
                        launch {
                            var off = 0
                            while (off < pipeCompositeWire.size) {
                                val step = minOf(29, pipeCompositeWire.size - off)
                                pipe.write(pipeCompositeWire, off, step)
                                off += step
                            }
                            pipe.close()
                        }
                    try {
                        val pipeParser = CborParser(pipe, CborDecoderConfig.DEFAULT)
                        while (pipeParser.nextToken() != null) {
                            // drain until duplicate at entry 650 throws
                        }
                    } finally {
                        pipe.close()
                        writer.join()
                    }
                }
            }

            // 5. Verify mapOrderValidation still works on both tree builds and token streams with selective preview resets
            val unorderedCanonicalWire = "a262616101616202".hexToByteArray() // {"aa": 1, "b": 2} -> length 2 before length 1!
            val orderCfg = CborDecoderConfig(mapOrderValidation = CanonicalSortOrder.LENGTH_FIRST)
            assertFailsWith<CborException> {
                Cbor.decodeFull(unorderedCanonicalWire, orderCfg)
            }
            assertFailsWith<CborException> {
                val p = CborParser.fromBytes(unorderedCanonicalWire, orderCfg)
                while (p.nextTokenBlocking() != null) {
                    // must fail mapOrderValidation
                }
            }

            val orderedCanonicalWire = "a261620262616101".hexToByteArray() // {"b": 2, "aa": 1}
            val orderedMap = Cbor.decodeFull(orderedCanonicalWire, orderCfg) as CborMap
            assertEquals(2, orderedMap.size)
            assertContentEquals(
                byteArrayOf(0x01, 0x02),
                byteArrayOf(
                    (orderedMap[CborTextString("aa")] as CborInteger).value.toInt().toByte(),
                    (orderedMap[CborTextString("b")] as CborInteger).value.toInt().toByte(),
                ),
            )
        }
}
