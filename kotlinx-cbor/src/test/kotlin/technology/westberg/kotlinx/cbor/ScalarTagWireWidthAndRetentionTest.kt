package technology.westberg.kotlinx.cbor

import com.sun.management.HotSpotDiagnosticMXBean
import com.sun.management.ThreadMXBean
import technology.westberg.kotlinx.cbor.canonical.CanonicalMap
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborFloat
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMajorType
import technology.westberg.kotlinx.cbor.model.CborOtherType
import technology.westberg.kotlinx.cbor.model.CborSimpleValue
import technology.westberg.kotlinx.cbor.model.CborTag
import technology.westberg.kotlinx.cbor.model.CborTags
import technology.westberg.kotlinx.cbor.model.isRawSliceLocked
import technology.westberg.kotlinx.cbor.model.lockRawSlice
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.lang.foreign.MemorySegment
import java.lang.management.ManagementFactory
import java.lang.ref.WeakReference
import java.nio.ByteBuffer
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ScalarTagWireWidthAndRetentionTest {
    companion object {
        @Volatile
        private var blackhole: Any? = null
    }

    private fun threadAllocationBean(): ThreadMXBean {
        val bean = ManagementFactory.getThreadMXBean() as ThreadMXBean
        check(bean.isThreadAllocatedMemorySupported) { "ThreadAllocatedMemory not supported on this JVM" }
        if (!bean.isThreadAllocatedMemoryEnabled) {
            bean.isThreadAllocatedMemoryEnabled = true
        }
        return bean
    }

    private fun isCompressedOopsEnabled(): Boolean =
        runCatching {
            val hs = ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean::class.java)
            hs.getVMOption("UseCompressedOops").value.toBoolean()
        }.getOrDefault(Runtime.getRuntime().maxMemory() < 32L * 1024L * 1024L * 1024L)

    private fun interface IntObjFactory {
        fun create(i: Int): Any?
    }

    private fun measurePerInstanceBytes(
        count: Int = 20_000,
        factory: IntObjFactory,
    ): Long {
        val bean = threadAllocationBean()
        val tid = Thread.currentThread().threadId()
        val sink = arrayOfNulls<Any>(count)
        // Warm up JIT to eliminate one-time class init / compilation allocations
        for (round in 0 until 5) {
            for (i in 0 until count) {
                sink[i] = factory.create(i)
            }
            blackhole = sink[round]
        }
        var bestBytes = Long.MAX_VALUE
        for (round in 0 until 5) {
            val before = bean.getThreadAllocatedBytes(tid)
            for (i in 0 until count) {
                sink[i] = factory.create(i)
            }
            val after = bean.getThreadAllocatedBytes(tid)
            blackhole = sink[count - 1]
            val delta = after - before
            if (delta < bestBytes) {
                bestBytes = delta
            }
        }
        return (bestBytes + count / 2) / count
    }

    private fun awaitGarbageCollected(ref: WeakReference<*>): Boolean {
        for (attempt in 0 until 60) {
            if (ref.get() == null) return true
            // Trigger young + full GC cycles with modest allocation pressure
            val pressure = ByteArray(64 * 1024)
            blackhole = pressure
            System.gc()
            @Suppress("DEPRECATION")
            System.runFinalization()
            if (ref.get() == null) return true
            Thread.sleep(10L)
        }
        return ref.get() == null
    }

    private fun ByteArrayOutputStream.writeCborHeader(
        major: Int,
        value: Long,
    ) {
        val width =
            when {
                value < 24L -> 0
                value <= 0xffL -> 1
                value <= 0xffffL -> 2
                value <= 0xffffffffL -> 4
                else -> 8
            }
        val info =
            when (width) {
                0 -> value.toInt()
                1 -> 24
                2 -> 25
                4 -> 26
                else -> 27
            }
        write((major shl 5) or info)
        for (shift in (width - 1) * 8 downTo 0 step 8) {
            write((value ushr shift).toInt() and 0xff)
        }
    }

    private fun buildIntegerArrayWorkload(size: Int): ByteArray {
        val output = ByteArrayOutputStream()
        output.writeCborHeader(4, size.toLong())
        val values = longArrayOf(0, 23, 24, 255, 256, 65535, 65536, 0xffffffffL, 0x100000000L, Long.MAX_VALUE)
        repeat(size) { index ->
            output.writeCborHeader(if (index % 2 == 0) 0 else 1, values[index % values.size])
        }
        return output.toByteArray()
    }

    private fun buildNestedMapsTextBytesWorkload(size: Int): ByteArray {
        val output = ByteArrayOutputStream()
        output.writeCborHeader(4, size.toLong())
        val text = "CBOR benchmark: café λ 日本語".toByteArray(Charsets.UTF_8)
        val payload = ByteArray(128) { (it * 31).toByte() }
        repeat(size) { index ->
            output.writeCborHeader(5, 4)
            output.writeCborHeader(0, 0)
            output.writeCborHeader(0, index.toLong())
            output.writeCborHeader(0, 1)
            output.writeCborHeader(3, text.size.toLong())
            output.write(text)
            output.writeCborHeader(0, 2)
            output.writeCborHeader(2, payload.size.toLong())
            output.write(payload)
            output.writeCborHeader(0, 3)
            output.writeCborHeader(4, 2)
            output.writeCborHeader(4, 2)
            output.writeCborHeader(0, index.toLong())
            output.writeCborHeader(1, index.toLong())
            output.writeCborHeader(4, 0)
        }
        return output.toByteArray()
    }

    @Test
    fun `HotSpot compressed OOP layout packs scalars into at most 40B and tags and simple values into at most 32B`() {
        check(isCompressedOopsEnabled()) { "Expected Compressed OOPs on Java 21 test runner" }

        val intBytes =
            measurePerInstanceBytes { i ->
                CborInteger.trusted(i.toULong(), CborMajorType.POSITIVE_INTEGER, null, 5)
            }
        val floatBytes =
            measurePerInstanceBytes { i ->
                CborFloat.trusted(i * 0.5, CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT, null, 9)
            }
        val simpleBytes =
            measurePerInstanceBytes { i ->
                CborSimpleValue.trusted(((i and 0x7f) + 32).toByte(), CborOtherType.SIMPLE_VALUE, null, 2)
            }
        val uncachedTagBytes =
            measurePerInstanceBytes { i ->
                CborTag.trusted((70_000 + i).toULong(), null, 5)
            }
        val flyweightTagBytes =
            measurePerInstanceBytes { i ->
                CborTag.trusted((i and 63).toULong(), null, if ((i and 63) < 24) 1 else 2)
            }
        val ianaFlyweightBytes =
            measurePerInstanceBytes {
                CborTag.trusted(258uL, null, 3)
            }

        println(
            "Layout sizes (Compressed OOPs): CborInteger=${intBytes}B, CborFloat=${floatBytes}B, " +
                "CborSimpleValue=${simpleBytes}B, CborTag=${uncachedTagBytes}B, " +
                "flyweight0..63=${flyweightTagBytes}B, flyweightIANA=${ianaFlyweightBytes}B",
        )
        assertTrue(intBytes <= 40L, "Expected CborInteger <= 40 B without MemorySegment slice, got $intBytes B")
        assertTrue(floatBytes <= 40L, "Expected CborFloat <= 40 B without boxed Double or slice, got $floatBytes B")
        assertTrue(simpleBytes <= 32L, "Expected CborSimpleValue <= 32 B without slice, got $simpleBytes B")
        assertEquals(32L, uncachedTagBytes, "Expected non-flyweight CborTag == 32 B, got $uncachedTagBytes B")
        assertEquals(0L, flyweightTagBytes, "Expected canonical outer CborTag(0..63) flyweight to allocate 0 B")
        assertEquals(0L, ianaFlyweightBytes, "Expected standard IANA CborTag(258) flyweight to allocate 0 B")
    }

    private fun buildOneMegabyteScalarPayload(): ByteArray {
        val targetTotalSize = 1_048_584
        val prefix =
            ByteArrayOutputStream().apply {
                // Array of 9 items: 8 scalars/tagged-scalars + 1 large padding byte string
                write(0x89)
                // 0: overlong positive int 5 encoded with 2-byte width (19 00 05)
                write("190005".hexToByteArray())
                // 1: overlong negative int -10 encoded with 4-byte width (3a 00 00 00 09)
                write("3a00000009".hexToByteArray())
                // 2: half-precision float 1.5 (f9 3e 00)
                write("f93e00".hexToByteArray())
                // 3: double-precision float 3.141592653589793 (fb 400921fb54442d18)
                write("fb400921fb54442d18".hexToByteArray())
                // 4: simple(42) (f8 2a)
                write("f82a".hexToByteArray())
                // 5: canonical tag 258 wrapping overlong int 7 (d9 0102 18 07)
                write("d901021807".hexToByteArray())
                // 6: overlong tag 1_1 (d9 0001) wrapping canonical tag 24 (d8 18) wrapping true (f5)
                write("d90001d818f5".hexToByteArray())
                // 7: uncached tag 70000 (da 00011170) wrapping signaling NaN half-float (f9 7c01)
                write("da00011170f97c01".hexToByteArray())
            }.toByteArray()
        // Remaining bytes: 5-byte definite bstr header (5a + 4-byte length) + payload
        val padPayloadLen = targetTotalSize - prefix.size - 5
        check(padPayloadLen > 0)
        val full = ByteArray(targetTotalSize)
        System.arraycopy(prefix, 0, full, 0, prefix.size)
        var pos = prefix.size
        full[pos++] = 0x5a.toByte()
        full[pos++] = ((padPayloadLen ushr 24) and 0xff).toByte()
        full[pos++] = ((padPayloadLen ushr 16) and 0xff).toByte()
        full[pos++] = ((padPayloadLen ushr 8) and 0xff).toByte()
        full[pos] = (padPayloadLen and 0xff).toByte()
        check(full.size == targetTotalSize)
        return full
    }

    private fun decodeAndExtractFromOneMegabyteBuffer(mode: Int): Pair<WeakReference<ByteArray>, List<CborDataItem>> {
        val bigBuffer = buildOneMegabyteScalarPayload()
        val ref = WeakReference(bigBuffer)
        val retained: List<CborDataItem> =
            when (mode) {
                0 -> {
                    val arr = Cbor.decodeFull(bigBuffer) as CborArray
                    (0 until 8).map { arr[it] }
                }
                1 -> {
                    val parser = CborParser.fromBytes(bigBuffer)
                    val arr = parser.readDataItemBlocking() as CborArray
                    (0 until 8).map { arr[it] }
                }
                2 -> {
                    val parser = CborParser.fromBytes(bigBuffer)
                    assertEquals(CborTokenType.START_ARRAY, parser.nextTokenBlocking())
                    val list = ArrayList<CborDataItem>(8)
                    repeat(8) {
                        assertNotNull(parser.nextTokenBlocking())
                        list.add(parser.readCurrentDataItemBlocking())
                    }
                    list
                }
                else -> {
                    val parser = CborParser.fromBytes(bigBuffer)
                    assertEquals(CborTokenType.START_ARRAY, parser.nextTokenBlocking())
                    val list = ArrayList<CborDataItem>(8)
                    repeat(8) {
                        assertNotNull(parser.nextTokenBlocking())
                        list.add(parser.readCurrentDetachedDataItemBlocking())
                    }
                    list
                }
            }
        return ref to retained
    }

    @Test
    fun `retaining decoded scalars and tags pins zero bytes of a 1048584B input ByteArray`() {
        for (mode in 0..3) {
            val (weakBuffer, retained) = decodeAndExtractFromOneMegabyteBuffer(mode)
            assertTrue(
                awaitGarbageCollected(weakBuffer),
                "1,048,584 B input ByteArray remained pinned in decode mode $mode",
            )
            assertEquals("190005", Cbor.rawBytesOrNull(retained[0])!!.toHexString())
            assertEquals("3a00000009", Cbor.rawBytesOrNull(retained[1])!!.toHexString())
            assertEquals("f93e00", Cbor.rawBytesOrNull(retained[2])!!.toHexString())
            assertEquals("fb400921fb54442d18", Cbor.rawBytesOrNull(retained[3])!!.toHexString())
            assertEquals("f82a", Cbor.rawBytesOrNull(retained[4])!!.toHexString())
            assertEquals("d901021807", Cbor.rawBytesOrNull(retained[5])!!.toHexString())
            assertEquals("d90001d818f5", Cbor.rawBytesOrNull(retained[6])!!.toHexString())
            assertEquals("da00011170f97c01", Cbor.rawBytesOrNull(retained[7])!!.toHexString())
        }
    }

    private fun decodeFromPagedSlabAndExtractScalars(): Pair<WeakReference<ByteArray>, List<CborDataItem>> =
        runBlocking {
            val streamBytes =
                ByteArrayOutputStream().apply {
                    // Array of 5 items spanning > 16 KiB so WireSlabPager allocates a 65,536 B slab
                    write(0x85)
                    val bigBstr = ByteArray(40_000) { (it and 0xff).toByte() }
                    writeCborHeader(2, bigBstr.size.toLong())
                    write(bigBstr)
                    write("19002a".hexToByteArray())
                    write("fb3ff8000000000000".hexToByteArray())
                    write("d901021809".hexToByteArray())
                    write("da000186a0f820".hexToByteArray())
                }.toByteArray()

            val pipe = CborBytePipe(4096)
            val writer =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    var off = 0
                    while (off < streamBytes.size) {
                        val step = minOf(1024, streamBytes.size - off)
                        pipe.write(ByteBuffer.wrap(streamBytes, off, step))
                        off += step
                    }
                    pipe.close()
                }
            val parser = CborParser(pipe)
            val root = parser.readDataItem() as CborArray
            writer.join()

            val backingSlab = root.rawWireOrNull() as? ByteArray
            assertNotNull(backingSlab, "Expected root CborArray to be backed by a 65,536 B WireSlabPager slab")
            assertEquals(65_536, backingSlab.size)
            val slabRef = WeakReference(backingSlab)
            val scalars = listOf(root[1], root[2], root[3], root[4])
            parser.close()
            slabRef to scalars
        }

    @Test
    fun `retaining decoded scalars and tags pins zero bytes of a 65536B stream slab and standalone scalars skip slab copying`(): Unit =
        runBlocking {
            val (slabRef, retainedScalars) = decodeFromPagedSlabAndExtractScalars()
            assertTrue(
                awaitGarbageCollected(slabRef),
                "65,536 B WireSlabPager stream slab remained pinned by retained scalars/tags",
            )
            assertEquals("19002a", Cbor.rawBytesOrNull(retainedScalars[0])!!.toHexString())
            assertEquals("fb3ff8000000000000", Cbor.rawBytesOrNull(retainedScalars[1])!!.toHexString())
            assertEquals("d901021809", Cbor.rawBytesOrNull(retainedScalars[2])!!.toHexString())
            assertEquals("da000186a0f820", Cbor.rawBytesOrNull(retainedScalars[3])!!.toHexString())

            // Verify standalone scalars over bounded CborBytePipe never touch WireSlabPager slabs
            val standaloneWire = "182ad90102190005fb400921fb54442d18f821".hexToByteArray()
            val pipe = CborBytePipe(4096)
            pipe.write(ByteBuffer.wrap(standaloneWire))
            pipe.close()
            val parser = CborParser(pipe)

            // 1. nextToken() + readCurrentDataItem() on standalone integer (18 2a)
            assertEquals(CborTokenType.UNSIGNED_INTEGER, parser.nextToken())
            val first = parser.readCurrentDataItem()
            assertEquals("182a", Cbor.rawBytesOrNull(first)!!.toHexString())

            // 2. nextToken() + readCurrentDataItem() on standalone tagged integer (d9 0102 19 0005)
            assertEquals(CborTokenType.TAG, parser.nextToken())
            val second = parser.readCurrentDataItem()
            assertEquals("d90102190005", Cbor.rawBytesOrNull(second)!!.toHexString())

            // 3. readDataItem() on standalone float and simple value
            val third = parser.readDataItem()
            assertEquals("fb400921fb54442d18", Cbor.rawBytesOrNull(third)!!.toHexString())
            val fourth = parser.readDataItem()
            assertEquals("f821", Cbor.rawBytesOrNull(fourth)!!.toHexString())

            val pagerField = CborParser::class.java.getDeclaredField("pipeSlabPager").apply { isAccessible = true }
            val pager = pagerField.get(parser)!!
            val carryArrayField = pager.javaClass.getDeclaredField("carryArray").apply { isAccessible = true }
            val slabCountField = pager.javaClass.getDeclaredField("slabCount").apply { isAccessible = true }
            assertNull(carryArrayField.get(pager), "Standalone scalar materialization must skip WireSlabPager slab allocation")
            assertEquals(0, slabCountField.getInt(pager), "Standalone scalar materialization must leave slabCount == 0")
            parser.close()
        }

    @Test
    fun `canonical outer tags share flyweights while scalars stay distinct and programmatic constants report null slices`() {
        // Canonical outer tags 0..63 and standard IANA tags (e.g. 258, 55799) share immutable flyweight instances
        val first24 = Cbor.decodeFull("d81801".hexToByteArray())
        val second24 = Cbor.decodeFull("d81802".hexToByteArray())
        assertSame(first24.tag, second24.tag)
        assertEquals("d81801", Cbor.rawBytesOrNull(first24)!!.toHexString())

        val first258 = Cbor.decodeFull("d9010280".hexToByteArray())
        val second258 = Cbor.decodeFull("d901028101".hexToByteArray())
        assertSame(first258.tag, second258.tag)

        val firstSelfDescribe = Cbor.decodeFull("d9d9f7f5".hexToByteArray())
        val secondSelfDescribe = Cbor.decodeFull("d9d9f7f4".hexToByteArray())
        assertSame(firstSelfDescribe.tag, secondSelfDescribe.tag)

        // Overlong outer tag 24_1 (d9 0018) must NOT share canonical 24 (d8 18) flyweight
        val overlong24 = Cbor.decodeFull("d9001801".hexToByteArray())
        assertNotSame(first24.tag, overlong24.tag)
        assertEquals("d9001801", Cbor.rawBytesOrNull(overlong24)!!.toHexString())
        assertEquals("24_1(1)", overlong24.toDiagnosticString())

        // Programmatic CborTag reports null rawSliceOrNull
        val progTagged = CborInteger(1, CborTag(24uL))
        assertNull(Cbor.rawSliceOrNull(progTagged))
        assertNull(Cbor.rawBytesOrNull(progTagged))

        // Decoded scalar instances are never shared across decode calls so lockRawSlice never leaks
        val intA = Cbor.decodeFull("00".hexToByteArray())
        val intB = Cbor.decodeFull("00".hexToByteArray())
        assertNotSame(intA, intB)
        intA.lockRawSlice()
        assertTrue(intA.isRawSliceLocked)
        assertFalse(intB.isRawSliceLocked)

        val boolA = Cbor.decodeFull("f5".hexToByteArray())
        val boolB = Cbor.decodeFull("f5".hexToByteArray())
        assertNotSame(boolA, boolB)
        boolA.lockRawSlice()
        assertTrue(boolA.isRawSliceLocked)
        assertFalse(boolB.isRawSliceLocked)

        // Public constants on CborSimpleValue keep wireWidth = 0 and report null wire slices
        for (constant in listOf(
            CborSimpleValue.FALSE,
            CborSimpleValue.TRUE,
            CborSimpleValue.NULL,
            CborSimpleValue.UNDEFINED,
            CborSimpleValue.RESERVED,
        )) {
            assertNull(Cbor.rawSliceOrNull(constant))
            assertNull(Cbor.rawBytesOrNull(constant))
            assertFalse(constant.isRawSliceLocked)
            constant.lockRawSlice()
            assertFalse(constant.isRawSliceLocked)
        }
    }

    @Test
    fun `signaling NaN bit payloads and Tag 24 embedded parsedDepth and CanonicalMap normalization preserve contracts`() {
        // IEEE 754 signaling NaN payloads: half 0x7c01, single 0x7f800001, double 0x7ff0000000000001
        val snanVectors =
            listOf(
                "f97c01" to CborOtherType.IEEE_754_HALF_PRECISION_FLOAT,
                "fa7f800001" to CborOtherType.IEEE_754_SINGLE_PRECISION_FLOAT,
                "fb7ff0000000000001" to CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT,
            )
        for ((hex, floatType) in snanVectors) {
            val decoded = Cbor.decodeFull(hex.hexToByteArray()) as CborFloat
            assertEquals(hex, Cbor.rawBytesOrNull(decoded)!!.toHexString())
            assertEquals(hex, Cbor.encodeToByteArray(decoded).toHexString())

            val viaSliceFactory = CborFloat(value = null, type = floatType, cbor = MemorySegment.ofArray(hex.hexToByteArray()))
            assertEquals(decoded.value.toRawBits(), viaSliceFactory.value.toRawBits())
            assertEquals(hex, Cbor.rawBytesOrNull(viaSliceFactory)!!.toHexString())
        }

        // Tag 24 embedded CBOR: CborByteString owns parsedDepth and copies it across CborTags.untag / copyWithTag
        // Outer CBOR: [[24(h'818101')]] -> byteString parsedDepth == 2; untagging preserves parsedDepth == 2,
        // so embedded [[1]] (depth 2 + effectiveTag 1 + parsedDepth 2 = 5) exceeds maxNestingDepth = 4.
        val outerEmbeddedHex = "8181d81843818101"
        val restrictedCfg = CborDecoderConfig(maxNestingDepth = 4)
        val outerDecoded = Cbor.decodeFull(outerEmbeddedHex.hexToByteArray(), restrictedCfg) as CborArray
        val embeddedLeaf = (outerDecoded[0] as CborArray)[0]
        val untaggedLeaf = CborTags.untag(embeddedLeaf)
        assertTrue(untaggedLeaf is CborByteString)
        assertFailsWith<CborException> {
            Cbor.decodeEmbeddedCbor(untaggedLeaf, restrictedCfg, requireTag = false)
        }

        // CanonicalMap normalization clears wireWidth to 0 on unlocked scalars while locked scalars keep exact widths
        val overlongKeyUnlocked = Cbor.decodeFull("1805".hexToByteArray())
        val overlongValUnlocked = Cbor.decodeFull("fb3ff0000000000000".hexToByteArray()) // 1.0 as double -> canonical half f93c00
        val overlongKeyLocked = Cbor.decodeFull("190005".hexToByteArray()).also { it.lockRawSlice() }
        val overlongValLocked = Cbor.decodeFull("190009".hexToByteArray()).also { it.lockRawSlice() }
        val overlongTaggedKeyLocked = Cbor.decodeFull("d90018190005".hexToByteArray()).also { it.lockRawSlice() }

        val canonical = CanonicalMap()
        canonical[overlongTaggedKeyLocked] = CborInteger(99)
        canonical[overlongKeyUnlocked] = overlongValUnlocked
        canonical[overlongKeyLocked] = overlongValLocked
        assertEquals(3, canonical.size)
        val orderedKeys = canonical.keys.toList()
        // LENGTH_FIRST canonical order: canonical 5 (1 B: 05), locked 5_1 (3 B: 190005), locked 24_1(5_1) (6 B: d90018190005)
        assertNull(Cbor.rawBytesOrNull(orderedKeys[0]))
        assertEquals("190005", Cbor.rawBytesOrNull(orderedKeys[1])!!.toHexString())
        assertEquals("d90018190005", Cbor.rawBytesOrNull(orderedKeys[2])!!.toHexString())
        assertNull(Cbor.rawBytesOrNull(canonical[orderedKeys[0]]!!))
        assertEquals("190009", Cbor.rawBytesOrNull(canonical[orderedKeys[1]]!!)!!.toHexString())
    }

    private fun measureMedianAllocatedBytes(
        warmup: Int = 6,
        rounds: Int = 7,
        iterationsPerRound: Int = 5,
        op: (Int) -> Unit,
    ): Long {
        val bean = threadAllocationBean()
        val tid = Thread.currentThread().threadId()
        repeat(warmup) { op(iterationsPerRound) }
        val samples = LongArray(rounds)
        for (r in 0 until rounds) {
            val before = bean.getThreadAllocatedBytes(tid)
            op(iterationsPerRound)
            val after = bean.getThreadAllocatedBytes(tid)
            samples[r] = (after - before) / iterationsPerRound
        }
        samples.sort()
        return samples[rounds / 2]
    }

    @Test
    fun `decodeFull and CborChannel exceed allocation reduction targets on integer-array and nested-maps-text-bytes`(): Unit =
        runBlocking {
            check(isCompressedOopsEnabled()) { "Allocation targets assume Compressed OOPs (-Xmx2g equivalent)" }

            val intArrayBytes = buildIntegerArrayWorkload(10_000)
            val nestedMapsBytes = buildNestedMapsTextBytesWorkload(10_000)

            val intArrayDecodeFullAlloc =
                measureMedianAllocatedBytes(warmup = 8, rounds = 9, iterationsPerRound = 10) { iters ->
                    repeat(iters) {
                        blackhole = Cbor.decodeFull(intArrayBytes)
                    }
                }

            val nestedMapsDecodeFullAlloc =
                measureMedianAllocatedBytes(warmup = 6, rounds = 7, iterationsPerRound = 5) { iters ->
                    repeat(iters) {
                        blackhole = Cbor.decodeFull(nestedMapsBytes)
                    }
                }

            val channelIterations = 5
            val channel = CborChannel(nestedMapsBytes.size.toLong() * (channelIterations * 20L + 2L))
            val inputBuf = ByteBuffer.wrap(nestedMapsBytes)
            repeat(6) {
                repeat(channelIterations) {
                    inputBuf.rewind()
                    channel.write(inputBuf)
                    blackhole = channel.read()
                }
            }
            val bean = threadAllocationBean()
            val tid = Thread.currentThread().threadId()
            val channelSamples = LongArray(7)
            for (r in 0 until 7) {
                val before = bean.getThreadAllocatedBytes(tid)
                repeat(channelIterations) {
                    inputBuf.rewind()
                    channel.write(inputBuf)
                    blackhole = channel.read()
                }
                val after = bean.getThreadAllocatedBytes(tid)
                channelSamples[r] = (after - before) / channelIterations
            }
            channelSamples.sort()
            val nestedMapsChannelAlloc = channelSamples[channelSamples.size / 2]
            channel.close()

            println(
                "Allocations: integer-array(10000) decodeFull=${intArrayDecodeFullAlloc}B, " +
                    "nested-maps-text-bytes(10000) decodeFull=${nestedMapsDecodeFullAlloc}B, " +
                    "CborChannel=${nestedMapsChannelAlloc}B",
            )
            // Baseline integer-array(10000) = 1,109,480 B; required drop >= 550,000 B => <= 559,480 B
            val maxAllowedIntArrayAlloc = 1_109_480L - 550_000L
            assertTrue(
                intArrayDecodeFullAlloc <= maxAllowedIntArrayAlloc,
                "Expected integer-array(10000) decodeFull allocation <= $maxAllowedIntArrayAlloc B " +
                    "(>= 550,000 B drop from 1,109,480 B), got $intArrayDecodeFullAlloc B",
            )

            // Baseline nested-maps-text-bytes(10000) = 22,229,480 B; required drop >= 3,800,000 B => <= 18,429,480 B
            val maxAllowedNestedMapsAlloc = 22_229_480L - 3_800_000L
            assertTrue(
                nestedMapsDecodeFullAlloc <= maxAllowedNestedMapsAlloc,
                "Expected nested-maps-text-bytes(10000) decodeFull allocation <= $maxAllowedNestedMapsAlloc B " +
                    "(>= 3,800,000 B drop from 22,229,480 B), got $nestedMapsDecodeFullAlloc B",
            )
            assertTrue(
                nestedMapsChannelAlloc <= maxAllowedNestedMapsAlloc,
                "Expected nested-maps-text-bytes(10000) CborChannel allocation <= $maxAllowedNestedMapsAlloc B " +
                    "(>= 3,800,000 B drop from 22,229,480 B), got $nestedMapsChannelAlloc B",
            )

            // Sanity-check decoded tree roundtrip
            val decoded = Cbor.decodeFull(intArrayBytes)
            assertContentEquals(intArrayBytes, Cbor.encodeToByteArray(decoded))
        }
}
