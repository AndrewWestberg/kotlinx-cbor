package technology.westberg.kotlinx.cbor

import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.canonical.CanonicalMap
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborFloat
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborOtherType
import technology.westberg.kotlinx.cbor.model.CborTag
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DeterministicRulesAndSliceLocksTest {
    private fun hex(s: String): ByteArray {
        val clean = s.replace(" ", "")
        require(clean.length % 2 == 0) { "Odd hex length: $s" }
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun decodeAcrossAllEntryPoints(
        bytes: ByteArray,
        config: CborDecoderConfig,
    ): CborDataItem {
        val fromArray = Cbor.decodeFull(bytes, config)
        val fromByteBuffer = Cbor.decodeFull(ByteBuffer.wrap(bytes.copyOf()), config)
        val fromLongBuffer = Cbor.decodeFull(LongByteBuffer.wrap(bytes.copyOf()), config)
        val fromPipe =
            runBlocking {
                CborBytePipe(capacity = 16L).use { pipe ->
                    val writer =
                        launch {
                            for (b in bytes) {
                                pipe.write(byteArrayOf(b), 0, 1)
                            }
                            pipe.close()
                        }
                    val parsed = CborParser(pipe, config).readDataItemFull()
                    writer.join()
                    parsed
                }
            }
        assertEquals(fromArray, fromByteBuffer)
        assertEquals(fromArray, fromLongBuffer)
        assertEquals(fromArray, fromPipe)
        return fromArray
    }

    private fun assertRejectedAcrossAllEntryPoints(
        bytes: ByteArray,
        config: CborDecoderConfig,
    ) {
        assertFailsWith<CborException> { Cbor.decodeFull(bytes, config) }
        assertFailsWith<CborException> { Cbor.decodeFull(ByteBuffer.wrap(bytes.copyOf()), config) }
        assertFailsWith<CborException> { Cbor.decodeFull(LongByteBuffer.wrap(bytes.copyOf()), config) }
        assertFailsWith<CborException> {
            runBlocking {
                CborBytePipe(capacity = 16L).use { pipe ->
                    val writer =
                        launch {
                            try {
                                for (b in bytes) {
                                    pipe.write(byteArrayOf(b), 0, 1)
                                }
                                pipe.close()
                            } catch (_: Throwable) {
                                // reader may reject invalid stream and close pipe early
                            }
                        }
                    try {
                        CborParser(pipe, config).readDataItemFull()
                    } finally {
                        writer.join()
                    }
                }
            }
        }
    }

    private suspend fun encodeViaChannelRoot(
        item: CborDataItem,
        cfg: CborEncoderConfig,
    ): ByteArray {
        val ch = CborChannel(bufferSize = 128L, encoderConfig = cfg)
        val collected = ByteArrayOutputStream()
        val collector =
            kotlinx.coroutines.coroutineScope {
                val job =
                    launch {
                        for (chunk in ch.asByteBufferFlow().toList()) {
                            collected.write(chunk.toByteArray())
                        }
                    }
                // Yield once so subscriber registers, then write root item (exercising tryWriteChannelRootItemNoFlush)
                kotlinx.coroutines.yield()
                ch.generator().use { gen ->
                    gen.writeDataItem(item)
                    gen.flush()
                }
                ch.close()
                job.join()
            }
        check(collector == Unit)
        return collected.toByteArray()
    }

    @Test
    fun `preferred serialization accepts shortest-width NaNs when requireCanonicalNaN is false and rejects over-wide NaNs`() {
        val defaultPreferred = CborDecoderConfig(requirePreferredSerialization = true)
        assertTrue(defaultPreferred.requireCanonicalNaN)
        for (nonCanonicalHex in listOf("f97e01", "f97c01", "fa7fc00001", "fb7ff8000000000001")) {
            assertRejectedAcrossAllEntryPoints(hex(nonCanonicalHex), defaultPreferred)
        }

        val configs =
            listOf(
                CborDecoderConfig(requirePreferredSerialization = true, requireCanonicalNaN = false),
                CborDecoderConfig.CORE_DETERMINISTIC.copy(requireCanonicalNaN = false),
                CborDecoderConfig.LENGTH_FIRST_CANONICAL.copy(requireCanonicalNaN = false),
            )

        val validShortestNaNs =
            listOf(
                "f97e00" to 0x7ff8000000000000L,
                "f97e01" to 0x7ff8040000000000L,
                "f97c01" to 0x7ff0040000000000L,
                "f9fe01" to -0x0007fc0000000000L,
                "fa7fc00001" to 0x7ff8000020000000L,
                "fa7fc00400" to 0x7ff8008000000000L,
                "fa7f800001" to 0x7ff0000020000000L,
                "fb7ff8000000000001" to 0x7ff8000000000001L,
                "fbfff8000000000001" to -0x0007ffffffffffffL,
            )

        for (cfg in configs) {
            for ((wireHex, expectedRawBits) in validShortestNaNs) {
                val decoded = decodeAcrossAllEntryPoints(hex(wireHex), cfg) as CborFloat
                assertTrue(decoded.value.isNaN())
                assertEquals(expectedRawBits, decoded.value.toRawBits(), "Unexpected bits for $wireHex")
            }

            // Over-wide NaNs whose sign + payload fit losslessly in a narrower IEEE 754 width must fail
            val overWideNaNs =
                listOf(
                    "fa7fc00000",
                    "fa7fc02000",
                    "fb7ff8000000000000",
                    "fb7ff8040000000000",
                    "fb7ff8000020000000",
                )
            for (badHex in overWideNaNs) {
                assertRejectedAcrossAllEntryPoints(hex(badHex), cfg)
            }
        }
    }

    @Test
    fun `canonicalizeNaN emits 0xf97e00 across tree and streaming fixed-width encoders when narrowFloats is false`() {
        val configs =
            listOf(
                CborEncoderConfig(canonicalizeNaN = true, narrowFloats = false),
                CborEncoderConfig.CORE_DETERMINISTIC.copy(narrowFloats = false, canonicalizeNaN = true),
                CborEncoderConfig.LENGTH_FIRST_CANONICAL.copy(narrowFloats = false, canonicalizeNaN = true),
            )
        val expected = hex("f97e00")

        val items =
            listOf(
                CborFloat(Double.NaN, CborOtherType.IEEE_754_HALF_PRECISION_FLOAT),
                CborFloat(Double.fromBits(0x7ff8040000000000L), CborOtherType.IEEE_754_HALF_PRECISION_FLOAT),
                CborFloat(Float.fromBits(0x7fc00001)),
                CborFloat(Double.fromBits(0x7ff8000000000001L)),
                CborFloat(Double.fromBits(-0x0007ffffffffffffL)),
            )

        for (cfg in configs) {
            for (item in items) {
                assertContentEquals(expected, Cbor.encodeToByteArray(item, cfg))
                val baos = ByteArrayOutputStream()
                CborGenerator(baos, cfg).use { gen -> gen.writeDataItemBlocking(item) }
                assertContentEquals(expected, baos.toByteArray())
                val dstBuf = LongByteBuffer.allocate(3L)
                Cbor.encode(item, cfg, dstBuf)
                assertContentEquals(expected, dstBuf.toByteArray())

                CborGenerator(cfg).use { gen ->
                    gen.writeDataItemBlocking(item)
                    assertContentEquals(expected, gen.toByteArray())
                }
                val suspendTreeBytes =
                    runBlocking {
                        CborGenerator(cfg).use { gen ->
                            gen.writeDataItem(item)
                            gen.toByteArray()
                        }
                    }
                assertContentEquals(expected, suspendTreeBytes)
            }

            // Blocking streaming scalar writers
            CborGenerator(cfg).use { gen ->
                gen.writeFloat16Blocking(Double.fromBits(0x7ff8040000000000L))
                assertContentEquals(expected, gen.toByteArray())
            }
            CborGenerator(cfg).use { gen ->
                gen.writeFloat32Blocking(Float.fromBits(0x7fc00001))
                assertContentEquals(expected, gen.toByteArray())
            }
            CborGenerator(cfg).use { gen ->
                gen.writeFloat64Blocking(Double.fromBits(0x7ff8000000000001L))
                assertContentEquals(expected, gen.toByteArray())
            }
            CborGenerator(cfg).use { gen ->
                gen.writeFloatBlocking(Double.fromBits(0x7ff8000000000001L))
                assertContentEquals(expected, gen.toByteArray())
            }

            // Suspend streaming scalar writers
            runBlocking {
                CborGenerator(cfg).use { gen ->
                    gen.writeFloat16(Double.fromBits(0x7ff8040000000000L))
                    assertContentEquals(expected, gen.toByteArray())
                }
                CborGenerator(cfg).use { gen ->
                    gen.writeFloat32(Float.fromBits(0x7fc00001))
                    assertContentEquals(expected, gen.toByteArray())
                }
                CborGenerator(cfg).use { gen ->
                    gen.writeFloat64(Double.fromBits(0x7ff8000000000001L))
                    assertContentEquals(expected, gen.toByteArray())
                }
                CborGenerator(cfg).use { gen ->
                    gen.writeFloat(Double.fromBits(0x7ff8000000000001L))
                    assertContentEquals(expected, gen.toByteArray())
                }
            }

            // copyCurrentEvent across 2-, 4-, and 8-byte NaNs
            for (rawNaNHex in listOf("f97e01", "fa7fc00001", "fb7ff8000000000001")) {
                CborGenerator(cfg).use { gen ->
                    val parser = CborParser.fromBuffer(ByteBuffer.wrap(hex(rawNaNHex)))
                    assertEquals(CborTokenType.FLOAT, parser.nextTokenBlocking())
                    gen.copyCurrentEventBlocking(parser)
                    assertContentEquals(expected, gen.toByteArray())
                }
                runBlocking {
                    CborGenerator(cfg).use { gen ->
                        val parser = CborParser.fromBuffer(ByteBuffer.wrap(hex(rawNaNHex)))
                        assertEquals(CborTokenType.FLOAT, parser.nextToken())
                        gen.copyCurrentEvent(parser)
                        assertContentEquals(expected, gen.toByteArray())
                    }
                }
            }

            // Finite floats still honor narrowFloats = false
            CborGenerator(cfg).use { gen ->
                gen.writeFloat32Blocking(1.0f)
                assertContentEquals(hex("fa3f800000"), gen.toByteArray())
            }
            CborGenerator(cfg).use { gen ->
                gen.writeFloat64Blocking(1.0)
                assertContentEquals(hex("fb3ff0000000000000"), gen.toByteArray())
            }
        }
    }

    @Test
    fun `canonicalizeNaN bypasses unlocked retained raw slices while preserving locked slices`() {
        val cfg = CborEncoderConfig(canonicalizeNaN = true)
        assertTrue(cfg.retainParsedSlices)

        // Standalone unlocked parsed NaNs
        for (wireHex in listOf("f97e01", "fa7fc00001", "fb7ff8000000000001")) {
            val parsed = Cbor.decodeFull(hex(wireHex))
            assertContentEquals(hex("f97e00"), Cbor.encodeToByteArray(parsed, cfg))
            assertContentEquals(hex("f97e00"), Cbor.encodeEmbeddedCborSequence(listOf(parsed), cfg).longByteBuffer.toByteArray())
            CborGenerator(cfg).use { gen ->
                gen.writeDataItemBlocking(parsed)
                assertContentEquals(hex("f97e00"), gen.toByteArray())
            }
            runBlocking {
                assertContentEquals(hex("f97e00"), encodeViaChannelRoot(parsed, cfg))
            }
        }

        // Tagged unlocked parsed NaN retains non-preferred tag wire slice (d801) while normalizing NaN body to f97e00
        val taggedNaN = Cbor.decodeFull(hex("d801fb7ff8000000000001"))
        assertContentEquals(hex("d801f97e00"), Cbor.encodeToByteArray(taggedNaN, cfg))
        CborGenerator(cfg).use { gen ->
            gen.writeDataItemBlocking(taggedNaN)
            assertContentEquals(hex("d801f97e00"), gen.toByteArray())
        }

        // Container with non-preferred integer sibling (1801) + unlocked NaN (fb7ff8000000000001):
        // container slice is bypassed, sibling slice 1801 is preserved, and NaN is normalized to f97e00
        val nestedArray = Cbor.decodeFull(hex("821801fb7ff8000000000001"))
        assertEquals("821801f97e00", Cbor.encodeToByteArray(nestedArray, cfg).toHex())
        CborGenerator(cfg).use { gen ->
            gen.writeDataItemBlocking(nestedArray)
            assertEquals("821801f97e00", gen.toByteArray().toHex())
        }
        runBlocking {
            CborGenerator(cfg).use { gen ->
                gen.writeDataItem(nestedArray)
                assertEquals("821801f97e00", gen.toByteArray().toHex())
            }
        }

        // Nested map containing unlocked NaN inside value array
        val nestedMap = Cbor.decodeFull(hex("a1180181fb7ff8000000000001"))
        assertEquals("a1180181f97e00", Cbor.encodeToByteArray(nestedMap, cfg).toHex())

        // Locked NaN item and locked container preserve exact raw wire slices
        val lockedNaN = Cbor.lockRawSlice(Cbor.decodeFull(hex("fb7ff8000000000001")))
        assertEquals("fb7ff8000000000001", Cbor.encodeToByteArray(lockedNaN, cfg).toHex())
        CborGenerator(cfg).use { gen ->
            gen.writeDataItemBlocking(lockedNaN)
            assertEquals("fb7ff8000000000001", gen.toByteArray().toHex())
        }
        runBlocking {
            assertEquals("fb7ff8000000000001", encodeViaChannelRoot(lockedNaN, cfg).toHex())
        }

        val lockedArray = Cbor.lockRawSlice(Cbor.decodeFull(hex("81fb7ff8000000000001")))
        assertEquals("81fb7ff8000000000001", Cbor.encodeToByteArray(lockedArray, cfg).toHex())

        // Colliding unlocked NaN keys in KEEP_ALL map fail duplicate-key check when canonicalizeNaN = true
        val collidingNaNMap =
            Cbor.decodeFull(
                hex("a2f97e0101fb7ff800000000000102"),
                CborDecoderConfig(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL),
            )
        assertFailsWith<CborException> { Cbor.encodeToByteArray(collidingNaNMap, cfg) }
        assertFailsWith<CborException> {
            CborGenerator(cfg).use { gen -> gen.writeDataItemBlocking(collidingNaNMap) }
        }
    }

    @Test
    fun `deterministic decoders reject negative zero anywhere inside map keys while permitting it in values and non-keys`() {
        val configs =
            listOf(
                CborDecoderConfig.CORE_DETERMINISTIC,
                CborDecoderConfig.LENGTH_FIRST_CANONICAL,
                CborDecoderConfig(
                    requirePreferredSerialization = true,
                    mapOrderValidation = CanonicalSortOrder.CORE_DETERMINISTIC,
                ),
            )

        val rejectedMapKeyPayloads =
            listOf(
                "a2f93c0001f9800002", // {1.0: 1, -0.0: 2}
                "a1f9800001", // {-0.0: 1}
                "a1fa8000000001", // {-0.0f: 1}
                "a1fb800000000000000001", // {-0.0d: 1}
                "a181f9800001", // {[-0.0]: 1}
                "a1a101f9800002", // {{1: -0.0}: 2}
                "a1c1f9800001", // {1(-0.0): 1}
            )

        val acceptedNonKeyPayloads =
            listOf(
                "f98000", // standalone -0.0
                "81f98000", // [-0.0]
                "a101f98000", // {1: -0.0}
                "a10181f98000", // {1: [-0.0]}
                "a1f9000001", // {+0.0: 1}
            )

        for (cfg in configs) {
            for (badHex in rejectedMapKeyPayloads) {
                assertRejectedAcrossAllEntryPoints(hex(badHex), cfg)
            }
            assertFailsWith<CborException> {
                Cbor.configured(cfg, CborEncoderConfig.CORE_DETERMINISTIC).parseDiagnostic("{-0.0_0: 1}")
            }
            for (goodHex in acceptedNonKeyPayloads) {
                assertNotNull(decodeAcrossAllEntryPoints(hex(goodHex), cfg))
            }
        }
    }

    @Test
    fun `standalone mapOrderValidation canonicalizes keys before comparing under both sort orders`() {
        for (order in listOf(CanonicalSortOrder.CORE_DETERMINISTIC, CanonicalSortOrder.LENGTH_FIRST)) {
            val cfg = CborDecoderConfig(mapOrderValidation = order)

            // Overlong integer keys: 1864 (100, canonical 1864) vs 190002 (2, canonical 02)
            assertRejectedAcrossAllEntryPoints(hex("a218640119000202"), cfg)
            val decodedOrdered = decodeAcrossAllEntryPoints(hex("a219000201186402"), cfg) as CborMap
            assertEquals(2, decodedOrdered.size)

            // Diagnostic entry point
            val codec = Cbor.configured(cfg, CborEncoderConfig.DEFAULT)
            assertFailsWith<CborException> { codec.parseDiagnostic("{100_1: 1, 2_2: 2}") }
            assertEquals(decodedOrdered, codec.parseDiagnostic("{2_2: 1, 100_1: 2}"))

            // Indefinite-length text string keys: (_ "a") canonicalizes to 6161 ("a"), "aa" to 626161 ("aa")
            assertNotNull(decodeAcrossAllEntryPoints(hex("a27f6161ff0162616102"), cfg))
            assertRejectedAcrossAllEntryPoints(hex("a2626161017f6161ff02"), cfg)

            // Overlong bignum tag 2 key: c24102 (2, canonical 02) vs 1864 (100, canonical 1864)
            assertNotNull(decodeAcrossAllEntryPoints(hex("a2c2410201186402"), cfg))
            assertRejectedAcrossAllEntryPoints(hex("a2186401c2410202"), cfg)

            // Non-preferred float key: fb3ff0000000000000 (1.0 -> f93c00) vs f94000 (2.0 -> f94000)
            assertNotNull(decodeAcrossAllEntryPoints(hex("a2fb3ff000000000000001f9400002"), cfg))
            assertRejectedAcrossAllEntryPoints(hex("a2f9400001fb3ff000000000000002"), cfg)

            // +0.0 and -0.0 both canonicalize to f90000 (equal canonical keys -> not strictly ascending)
            assertRejectedAcrossAllEntryPoints(hex("a2f9000001f9800002"), cfg)

            // Non-canonical NaN keys when requireCanonicalNaN = false
            val nonCanonicalNaNCfg = CborDecoderConfig(mapOrderValidation = order, requireCanonicalNaN = false)
            assertNotNull(decodeAcrossAllEntryPoints(hex("a20101fb7ff800000000000102"), nonCanonicalNaNCfg))
            assertRejectedAcrossAllEntryPoints(hex("a2fb7ff8000000000001010102"), nonCanonicalNaNCfg)
            assertRejectedAcrossAllEntryPoints(hex("a2f97e0101fb7ff800000000000102"), nonCanonicalNaNCfg)
        }

        // Verify CORE_DETERMINISTIC vs LENGTH_FIRST diverge properly after canonicalization:
        // key 100 (1864, 2 bytes) vs key -1 (20, 1 byte) encoded overlong as 390000 (-1) and 190064 (100)
        val coreCfg = CborDecoderConfig(mapOrderValidation = CanonicalSortOrder.CORE_DETERMINISTIC)
        val lenCfg = CborDecoderConfig(mapOrderValidation = CanonicalSortOrder.LENGTH_FIRST)
        // In CORE_DETERMINISTIC: 1864 < 20 (0x18 < 0x20)
        assertNotNull(decodeAcrossAllEntryPoints(hex("a21900640139000002"), coreCfg))
        assertRejectedAcrossAllEntryPoints(hex("a23900000119006402"), coreCfg)
        // In LENGTH_FIRST: 20 (1 byte) < 1864 (2 bytes)
        assertNotNull(decodeAcrossAllEntryPoints(hex("a23900000119006402"), lenCfg))
        assertRejectedAcrossAllEntryPoints(hex("a21900640139000002"), lenCfg)
    }

    @Test
    fun `CanonicalMap rejects non-canonical NaN keys and values while narrowing canonical quiet NaN`() {
        val nonCanonicalNaNItems =
            listOf(
                CborFloat(Double.fromBits(0x7ff8000000000001L)),
                CborFloat(Double.fromBits(0x7ff4000000000000L)),
                CborFloat(Double.fromBits(-0x0008000000000000L)),
                Cbor.decodeFull(hex("f97c01")),
                Cbor.decodeFull(hex("f97e01")),
                Cbor.decodeFull(hex("fa7fc00001")),
                Cbor.decodeFull(hex("fb7ff8000000000001")),
                CborArray(mutableListOf<CborDataItem>(CborFloat(Double.fromBits(0x7ff8000000000001L)))),
                CborFloat(Double.fromBits(0x7ff8000000000001L), CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT, CborTag(1uL)),
            )

        for (order in listOf(CanonicalSortOrder.CORE_DETERMINISTIC, CanonicalSortOrder.LENGTH_FIRST)) {
            val map = CanonicalMap(order)
            for (badNaN in nonCanonicalNaNItems) {
                assertFailsWith<CborException> { map[badNaN] = CborInteger(1L) }
                assertFailsWith<CborException> { map[CborInteger(1L)] = badNaN }
                assertFailsWith<CborException> { CanonicalMap(mapOf(badNaN to CborInteger(1L)), order) }
                assertFailsWith<CborException> { CanonicalMap(mapOf(CborInteger(1L) to badNaN), order) }
            }

            // Canonical quiet NaN is accepted and narrowed to half precision (0xf97e00)
            val quietNaNDouble = CborFloat(Double.fromBits(0x7ff8000000000000L), CborOtherType.IEEE_754_DOUBLE_PRECISION_FLOAT)
            map[quietNaNDouble] = quietNaNDouble
            val storedKey = map.firstKey() as CborFloat
            val storedVal = map[CborFloat(Double.NaN)] as CborFloat
            assertEquals(CborOtherType.IEEE_754_HALF_PRECISION_FLOAT, storedKey.type)
            assertEquals(CborOtherType.IEEE_754_HALF_PRECISION_FLOAT, storedVal.type)
            assertEquals("a1f97e00f97e00", Cbor.CORE_DETERMINISTIC.encodeToByteArray(CborMap(map)).toHex())
        }
    }

    @Test
    fun `CanonicalMap preserves raw-slice-locked keys and values consistently across lookup, order, and encoding`() {
        val lockedTwo = Cbor.lockRawSlice(Cbor.decodeFull(hex("190002"))) // 2 encoded in 3 bytes
        val plainHundred = CborInteger(100L) // 100 encoded in 2 bytes (1864)
        val lockedNonCanonicalNaNVal = Cbor.lockRawSlice(Cbor.decodeFull(hex("fb7ff8000000000001")))

        val lenMap = CanonicalMap(CanonicalSortOrder.LENGTH_FIRST)
        lenMap[lockedTwo] = lockedNonCanonicalNaNVal
        lenMap[plainHundred] = CborInteger(1L)

        // 1864 (2 bytes) sorts before locked 190002 (3 bytes) in LENGTH_FIRST
        assertEquals(plainHundred, lenMap.firstKey())
        assertEquals(lockedTwo, lenMap.lastKey())
        assertTrue(Cbor.isRawSliceLocked(lenMap.lastKey()))
        assertContentEquals(hex("190002"), Cbor.rawBytesOrNull(lenMap.lastKey()))

        // Lookup and containsKey agree with comparator
        assertTrue(lenMap.containsKey(lockedTwo))
        val retrievedVal = assertNotNull(lenMap[lockedTwo])
        assertTrue(Cbor.isRawSliceLocked(retrievedVal))
        assertContentEquals(hex("fb7ff8000000000001"), Cbor.rawBytesOrNull(retrievedVal))

        // Encoding preserves locked key and value slices verbatim
        val encodedHex = Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(CborMap(lenMap)).toHex()
        assertEquals("a2186401190002fb7ff8000000000001", encodedHex)
    }

    @Test
    fun `CborEncoderConfig and CborDecoderConfig copy recompute dependent defaults and preserve explicit overrides`() {
        // CborEncoderConfig.copy upstream transitions
        val coreCopied = CborEncoderConfig.DEFAULT.copy(canonicalMode = CanonicalMode.CORE_DETERMINISTIC)
        assertEquals(CborEncoderConfig.CORE_DETERMINISTIC, coreCopied)

        val lenCopied = CborEncoderConfig.DEFAULT.copy(canonicalMode = CanonicalMode.LENGTH_FIRST)
        assertEquals(CborEncoderConfig.LENGTH_FIRST_CANONICAL, lenCopied)

        val revertedDefault = CborEncoderConfig.CORE_DETERMINISTIC.copy(canonicalMode = CanonicalMode.NONE)
        assertEquals(CborEncoderConfig.DEFAULT, revertedDefault)

        assertFalse(CborEncoderConfig.DEFAULT.copy(narrowFloats = true).retainParsedSlices)
        assertFalse(CborEncoderConfig.DEFAULT.copy(definiteLengthsOnly = true).retainParsedSlices)
        assertFalse(CborEncoderConfig.DEFAULT.copy(normalizeBignums = true).retainParsedSlices)
        assertTrue(
            CborEncoderConfig(narrowFloats = true)
                .copy(narrowFloats = false)
                .retainParsedSlices,
        )

        // Unrelated field copies preserve explicit dependent overrides
        val customEncoder =
            CborEncoderConfig(
                canonicalMode = CanonicalMode.NONE,
                narrowFloats = true,
                retainParsedSlices = true,
            )
        val updatedUnrelated = customEncoder.copy(canonicalizeNaN = true)
        assertTrue(updatedUnrelated.narrowFloats)
        assertTrue(updatedUnrelated.retainParsedSlices)
        assertTrue(updatedUnrelated.canonicalizeNaN)

        val fixedWidthCanonical =
            CborEncoderConfig.CORE_DETERMINISTIC.copy(
                narrowFloats = false,
                canonicalizeNaN = true,
            )
        assertFalse(fixedWidthCanonical.narrowFloats)
        assertTrue(fixedWidthCanonical.definiteLengthsOnly)
        assertTrue(fixedWidthCanonical.normalizeBignums)
        assertFalse(fixedWidthCanonical.retainParsedSlices)
        assertTrue(fixedWidthCanonical.canonicalizeNaN)

        // CborDecoderConfig.copy upstream transitions
        val preferredCopied = CborDecoderConfig.DEFAULT.copy(requirePreferredSerialization = true)
        assertTrue(preferredCopied.requireCanonicalNaN)

        val orderCopied = CborDecoderConfig.DEFAULT.copy(mapOrderValidation = CanonicalSortOrder.CORE_DETERMINISTIC)
        assertTrue(orderCopied.requireCanonicalNaN)

        val relaxedFromCore =
            CborDecoderConfig.CORE_DETERMINISTIC.copy(
                requirePreferredSerialization = false,
                mapOrderValidation = null,
            )
        assertFalse(relaxedFromCore.requireCanonicalNaN)

        // Unrelated field copies preserve explicit requireCanonicalNaN override
        val nonCanonicalPreferred =
            CborDecoderConfig(
                requirePreferredSerialization = true,
                requireCanonicalNaN = false,
            )
        val nonCanonicalUpdated = nonCanonicalPreferred.copy(allowIndefiniteLength = false)
        assertTrue(nonCanonicalUpdated.requirePreferredSerialization)
        assertFalse(nonCanonicalUpdated.requireCanonicalNaN)
    }
}
