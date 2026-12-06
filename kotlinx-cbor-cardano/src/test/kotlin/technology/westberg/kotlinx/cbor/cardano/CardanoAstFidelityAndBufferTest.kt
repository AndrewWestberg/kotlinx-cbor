package technology.westberg.kotlinx.cbor.cardano

import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborDecoderConfig
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.CborGenerator
import technology.westberg.kotlinx.cbor.CborStreamConstraints
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborTag
import technology.westberg.kotlinx.cbor.model.CborTextString
import technology.westberg.kotlinx.cbor.model.isRawSliceLocked
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.math.BigDecimal
import java.math.BigInteger
import java.math.MathContext
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.math.nextDown
import kotlin.math.nextUp
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class CardanoAstFidelityAndBufferTest {
    @Test
    fun `KeepRaw toDataItem preserves non-canonical wire bytes across all eight CardanoEra presets and Cbor canonical encoders`() {
        // Non-canonical historical payload: indefinite array [overlong uint 5 (1805), unsorted map {2: 10, 1: 20} (a2020a0114)]
        val rawBodyHex = "9f1805a2020a0114ff"
        val rawBodyBytes = rawBodyHex.hexToByteArray()
        val keepRaw = KeepRaw.decodeFull(rawBodyBytes, CardanoEra.SHELLEY) { it }
        assertContentEquals(rawBodyBytes, keepRaw.rawBytes())

        for (era in CardanoEra.entries) {
            val codec = CardanoCbor.of(era)
            val lockedItem = keepRaw.toDataItem()
            assertTrue(lockedItem.isRawSliceLocked)

            // Direct encode via CardanoCbor, Cbor.LENGTH_FIRST_CANONICAL, and CborGenerator
            assertEquals(rawBodyHex, codec.encodeToByteArray(lockedItem).toHexString(), "Direct mismatch in $era")
            assertEquals(rawBodyHex, Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(lockedItem).toHexString())

            val gen = CborGenerator(era.encoderConfig)
            gen.writeDataItemBlocking(lockedItem)
            gen.close()
            assertEquals(rawBodyHex, gen.toByteArray().toHexString(), "Generator mismatch in $era")

            // Embedded inside parent CborMap alongside an unlocked unsorted sibling CborMap
            val unlockedSibling =
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborTextString("zz") to Cbor.decodeFull("1809".hexToByteArray()),
                        CborTextString("a") to CborInteger(1),
                    ),
                )
            val parent =
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0) to lockedItem,
                        CborInteger(1) to unlockedSibling,
                    ),
                )
            val encodedParentHex = codec.encodeToByteArray(parent).toHexString()
            if (era == CardanoEra.BYRON) {
                // Byron era has canonicalMode = NONE, retainParsedSlices = true (sibling in-memory map preserves insertion order, 1809 retained)
                assertEquals("a200${rawBodyHex}01a2627a7a1809616101", encodedParentHex)
            } else {
                // Seven canonical eras (SHELLEY..DIJKSTRA) sort sibling map {"a": 1, "zz": 9} while keeping lockedItem verbatim!
                assertEquals("a200${rawBodyHex}01a2616101627a7a09", encodedParentHex, "Parent mismatch in $era")
            }
        }

        // Mutating the container returned by KeepRaw.toDataItem() unlocks only the mutated ancestor path
        // while keeping untouched child slices (1805 and a2020a0114) locked
        val mutableItem = keepRaw.toDataItem() as CborArray
        assertTrue(mutableItem.isRawSliceLocked)
        mutableItem.add(CborInteger(99))
        assertFalse(mutableItem.isRawSliceLocked)
        assertTrue(mutableItem[0].isRawSliceLocked)
        assertTrue(mutableItem[1].isRawSliceLocked)
        assertEquals("831805a2020a01141863", CardanoCbor.CONWAY.encodeToByteArray(mutableItem).toHexString())

        // Mutating the child map unlocks that child map so Conway canonicalizes its keys while keeping sibling 1805 locked
        val childMap = mutableItem[1] as CborMap
        childMap[CborInteger(3)] = CborInteger(30)
        assertFalse(childMap.isRawSliceLocked)
        assertTrue(mutableItem[0].isRawSliceLocked)
        assertEquals("831805a30114020a03181e1863", CardanoCbor.CONWAY.encodeToByteArray(mutableItem).toHexString())

        // Separate toDataItem() callers remain unaliased and slice-locked
        assertEquals(rawBodyHex, CardanoCbor.CONWAY.encodeToByteArray(keepRaw.toDataItem()).toHexString())
    }

    @Test
    fun `KeepRaw decodeEmbeddedTag24 and LongByteBuffer Tag24 overloads decode shifted cursors cleanly`() {
        val innerBytes = PlutusData.constrOf(0L, PlutusData.I(42L)).encodeToByteArray()
        val backing = byteArrayOf(0xde.toByte(), 0xad.toByte(), 0xbe.toByte()) + innerBytes + byteArrayOf(0xff.toByte())
        val shiftedSlice = LongByteBuffer.wrap(backing)
        shiftedSlice.position(3L)
        shiftedSlice.limit((3 + innerBytes.size).toLong())

        val tag24ByteStr = CborByteString(shiftedSlice, tag = CborTag(CborTag.ENCODED_CBOR))
        assertEquals(3L, shiftedSlice.position)

        val decodedEmbedded =
            KeepRaw.decodeEmbeddedTag24(tag24ByteStr, CardanoEra.CONWAY) { item ->
                PlutusData.fromDataItem(item, CardanoEra.CONWAY)
            }
        assertContentEquals(innerBytes, decodedEmbedded.rawBytes())
        assertEquals(PlutusData.constrOf(0L, PlutusData.I(42L)), decodedEmbedded.value)

        // Back-to-back Tag 24 items inside a LongByteBuffer starting at non-zero position
        val innerBytes2 = PlutusData.bytesOf("cafe".hexToByteArray()).encodeToByteArray()
        val streamBuf = LongByteBuffer.allocate(256)
        streamBuf.put(0xaa.toByte()).put(0xbb.toByte()) // 2-byte prefix
        CardanoCbor.CONWAY.encodeTag24(innerBytes, streamBuf)
        CardanoCbor.CONWAY.encodeTag24(innerBytes2, streamBuf)
        streamBuf.flip()
        streamBuf.position(2L) // start after prefix

        val firstTag24 =
            CardanoCbor.CONWAY.decodeFirstTag24(streamBuf) { item ->
                PlutusData.fromDataItem(item, CardanoEra.CONWAY)
            }
        assertContentEquals(innerBytes, firstTag24.rawBytes())

        val secondTag24 =
            KeepRaw.decodeTag24(streamBuf, CardanoEra.CONWAY) { item ->
                PlutusData.fromDataItem(item, CardanoEra.CONWAY)
            }
        assertContentEquals(innerBytes2, secondTag24.rawBytes())
        assertFalse(streamBuf.hasRemaining())
    }

    @Test
    fun `CborOrderedMap preserves outer order sorts nested maps compares sequence equality and rejects duplicate wire keys in all eras`() {
        val nested1 =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborTextString("zz") to CborInteger(1),
                    CborTextString("a") to CborInteger(2),
                ),
            )
        val nested2 =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(100) to CborInteger(3),
                    CborInteger(1) to CborInteger(4),
                ),
            )
        val ordered =
            CborOrderedMap.of(
                listOf(
                    "longer" to nested1,
                    "x" to nested2,
                ),
            )

        for (era in CardanoEra.entries) {
            val codec = CardanoCbor.of(era)
            val ast = ordered.toDataItem({ CborTextString(it) }, { it })
            assertTrue(ast.preserveEntryOrder)

            val viaCodec = codec.encodeOrderedMapToByteArray(ordered, { CborTextString(it) }, { it }).toHexString()
            val viaDirect = ordered.encodeToByteArray(era, { CborTextString(it) }, { it }).toHexString()
            assertEquals(viaDirect, viaCodec)

            // Outer keys MUST keep "longer" (666c6f6e676572) before "x" (6178) in every era!
            assertTrue(viaDirect.startsWith("a2666c6f6e676572"), "Outer key order lost in $era: $viaDirect")
            if (era != CardanoEra.BYRON) {
                // Seven canonical eras (SHELLEY..DIJKSTRA) MUST sort nested regular maps!
                assertEquals(
                    "a2" +
                        "666c6f6e676572" + "a2616102627a7a01" +
                        "6178" + "a20104186403",
                    viaDirect,
                    "Nested map canonicalization mismatch in $era",
                )
            }
            assertEquals(
                "a2666c6f6e676572a2616102627a7a016178a20104186403",
                Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(ast).toHexString(),
            )
        }

        // Sequence-sensitive equals and hashCode
        val omapAB = CborOrderedMap.of(listOf("a" to 1, "b" to 2))
        val omapABCopy = CborOrderedMap.of(listOf("a" to 1, "b" to 2))
        val omapBA = CborOrderedMap.of(listOf("b" to 2, "a" to 1))
        assertEquals(omapAB, omapABCopy)
        assertEquals(omapAB.hashCode(), omapABCopy.hashCode())
        assertNotEquals(omapAB, omapBA)
        assertFalse(omapAB.equals(mapOf("a" to 1, "b" to 2)))

        // Duplicate wire keys MUST be rejected across ALL 8 CardanoEra presets (including BYRON..BABBAGE where general maps overwrite)
        val duplicateWireMap = "a2010a0114".hexToByteArray() // {1: 10, 1: 20}
        for (era in CardanoEra.entries) {
            val codec = CardanoCbor.of(era)
            assertFailsWith<CborException>("Expected decodeOrderedMap to reject duplicate wire keys in $era") {
                codec.decodeOrderedMap(
                    duplicateWireMap,
                    keyDecoder = { (it as CborInteger).longValueExact() },
                    valueDecoder = { (it as CborInteger).longValueExact() },
                )
            }
            if (era.decoderConfig.duplicateMapKeyPolicy != technology.westberg.kotlinx.cbor.DuplicateMapKeyPolicy.REJECT) {
                // Even when decoded via codec.decodeFull(...) first, CborOrderedMap.fromDataItem re-checks rawSliceOrNull!
                val parsedItem = codec.decodeFull(duplicateWireMap)
                assertFailsWith<CborException>("Expected CborOrderedMap.fromDataItem to reject duplicate wire keys in $era") {
                    CborOrderedMap.fromDataItem(
                        parsedItem,
                        keyDecoder = { (it as CborInteger).longValueExact() },
                        valueDecoder = { (it as CborInteger).longValueExact() },
                    )
                }
            }
        }
    }

    @Test
    fun `CborSet enforces Byron Tag 258 ascending order emits 0x9f above 23 elements in Shelley through Dijkstra and compares tag and order`() {
        assertTrue(CardanoEra.BYRON.requireSetTag258)
        assertTrue(CardanoEra.BYRON.encodeSetTag258)
        assertTrue(CardanoEra.BYRON.rejectDuplicateSetElements)

        // Byron requires Tag 258
        assertFailsWith<CborException> {
            CardanoCbor.BYRON.decodeSet("820102".hexToByteArray()) { (it as CborInteger).longValueExact() }
        }
        // Byron rejects duplicates
        assertFailsWith<CborException> {
            CardanoCbor.BYRON.decodeSet("d90102820101".hexToByteArray()) { (it as CborInteger).longValueExact() }
        }
        // Byron rejects descending / non-canonical order (2 before 1, and "aa" (len 3) before "z" (len 2))
        assertFailsWith<CborException> {
            CardanoCbor.BYRON.decodeSet("d90102820201".hexToByteArray()) { (it as CborInteger).longValueExact() }
        }
        assertFailsWith<CborException> {
            CardanoCbor.BYRON.decodeSet("d9010282626161617a".hexToByteArray()) { (it as CborTextString).value }
        }
        // Byron accepts strictly ascending Tag 258 set
        val validByronSet = CardanoCbor.BYRON.decodeSet("d901028301021818".hexToByteArray()) { (it as CborInteger).longValueExact() }
        assertEquals(listOf(1L, 2L, 24L), validByronSet.toList())
        assertTrue(validByronSet.hasTag258)

        // Encoding <= 23 vs >= 24 elements across all eras
        val set23 = CborSet.of((1L..23L).toList())
        val set24 = CborSet.of((1L..24L).toList())

        for (era in CardanoEra.entries) {
            val hex23 = CardanoCbor.of(era).encodeSetToByteArray(set23) { CborInteger(it) }.toHexString()
            val hex24 = CardanoCbor.of(era).encodeSetToByteArray(set24) { CborInteger(it) }.toHexString()
            when (era) {
                CardanoEra.BYRON -> {
                    assertTrue(hex23.startsWith("d9010297"), "Expected Byron Tag 258 + definite 23: $hex23")
                    assertTrue(hex24.startsWith("d901029818"), "Expected Byron Tag 258 + definite 24: $hex24")
                }
                CardanoEra.CONWAY, CardanoEra.DIJKSTRA -> {
                    assertTrue(hex23.startsWith("d9010297"), "Expected $era Tag 258 + definite 23: $hex23")
                    assertTrue(hex24.startsWith("d901029f") && hex24.endsWith("ff"), "Expected $era d901029f...ff for 24 elements: $hex24")
                }
                else -> {
                    assertTrue(hex23.startsWith("97"), "Expected $era untagged definite 23: $hex23")
                    assertTrue(hex24.startsWith("9f") && hex24.endsWith("ff"), "Expected $era 9f...ff for 24 elements: $hex24")
                }
            }
            // Round-trip decode in the same era
            val roundTripped = CardanoCbor.of(era).decodeSet(hex24.hexToByteArray()) { (it as CborInteger).longValueExact() }
            assertEquals((1L..24L).toList(), roundTripped.toList())
        }

        // Sequence and hasTag258 sensitivity in equals & hashCode
        val setTagged12 = CborSet.of(listOf(1, 2), hasTag258 = true)
        val setTagged12Copy = CborSet.of(listOf(1, 2), hasTag258 = true)
        val setTagged21 = CborSet.of(listOf(2, 1), hasTag258 = true)
        val setUntagged12 = CborSet.of(listOf(1, 2), hasTag258 = false)

        assertEquals(setTagged12, setTagged12Copy)
        assertEquals(setTagged12.hashCode(), setTagged12Copy.hashCode())
        assertNotEquals(setTagged12, setTagged21)
        assertNotEquals(setTagged12, setUntagged12)
        assertFalse(setTagged12.equals(setOf(1, 2)))
    }

    @Test
    fun `CardanoIntervals reduce by gcd implement Comparable clamp toDouble via BigDecimal and enforce era tag and bound rules`() {
        // GCD reduction and 0/d -> 0/1 canonicalization
        val zeroUnit = UnitInterval.of(0L, 500L)
        assertEquals(BigInteger.ZERO, zeroUnit.numerator)
        assertEquals(BigInteger.ONE, zeroUnit.denominator)

        val reducedUnit = UnitInterval.of(6L, 8L)
        assertEquals(BigInteger.valueOf(3L), reducedUnit.numerator)
        assertEquals(BigInteger.valueOf(4L), reducedUnit.denominator)
        assertEquals(UnitInterval.of(3L, 4L), reducedUnit)
        assertEquals(UnitInterval.of(3L, 4L).hashCode(), reducedUnit.hashCode())

        val zeroNonNeg = NonNegativeInterval.of(0L, 999L)
        assertEquals(BigInteger.ZERO, zeroNonNeg.numerator)
        assertEquals(BigInteger.ONE, zeroNonNeg.denominator)
        assertEquals(NonNegativeInterval.of(3L, 2L), NonNegativeInterval.of(15L, 10L))
        assertEquals(PositiveInterval.of(6L, 5L), PositiveInterval.of(12L, 10L))

        // Comparable ordering (including >64-bit numerators/denominators)
        val u13 = UnitInterval.of(1L, 3L)
        val u12 = UnitInterval.of(1L, 2L)
        val u23 = UnitInterval.of(2L, 3L)
        assertTrue(u13 < u12 && u12 < u23)
        assertEquals(0, u12.compareTo(UnitInterval.of(50L, 100L)))

        val twoPow64 = BigInteger.ONE.shiftLeft(64)
        val highA = UnitInterval.of(twoPow64 - BigInteger.valueOf(3L), twoPow64 - BigInteger.ONE)
        val highB = UnitInterval.of(twoPow64 - BigInteger.TWO, twoPow64 - BigInteger.ONE)
        assertTrue(highA < highB)

        // toDouble clamping: UnitInterval(2^64 - 2, 2^64 - 1).toDouble() MUST be strictly < 1.0!
        assertTrue(highB.toDouble() < 1.0, "Expected < 1.0 for (2^64 - 2)/(2^64 - 1), got ${highB.toDouble()}")
        assertEquals(1.0.nextDown(), highB.toDouble())
        assertEquals(0.0, UnitInterval.of(0L, 1L).toDouble())
        assertEquals(1.0, UnitInterval.of(1L, 1L).toDouble())
        assertEquals(BigDecimal("0.5"), u12.toBigDecimal(MathContext.DECIMAL128).stripTrailingZeros())

        val justAboveOne = NonNegativeInterval.of(twoPow64 - BigInteger.ONE, twoPow64 - BigInteger.TWO)
        assertTrue(justAboveOne.toDouble() > 1.0)
        assertEquals(1.0.nextUp(), justAboveOne.toDouble())
        assertEquals(PositiveInterval.of(twoPow64 - BigInteger.ONE, twoPow64 - BigInteger.TWO).toDouble(), justAboveOne.toDouble())

        // Untagged 2-element rational pairs: accepted in BYRON..BABBAGE, rejected in CONWAY & DIJKSTRA
        val untaggedHalf = "820102".hexToByteArray()
        for (era in CardanoEra.entries) {
            val codec = CardanoCbor.of(era)
            if (era == CardanoEra.CONWAY || era == CardanoEra.DIJKSTRA) {
                assertFailsWith<CborException> { codec.decodeUnitInterval(untaggedHalf) }
                assertFailsWith<CborException> { codec.decodeNonNegativeInterval(untaggedHalf) }
                assertFailsWith<CborException> { codec.decodePositiveInterval(untaggedHalf) }
            } else {
                assertEquals(UnitInterval.of(1L, 2L), codec.decodeUnitInterval(untaggedHalf))
                assertEquals(NonNegativeInterval.of(1L, 2L), codec.decodeNonNegativeInterval(untaggedHalf))
                assertEquals(PositiveInterval.of(1L, 2L), codec.decodePositiveInterval(untaggedHalf))
            }
        }

        // Improper UnitInterval (numerator > denominator): accepted in BYRON..BABBAGE, rejected in CONWAY & DIJKSTRA
        val improperTagged = "d81e820302".hexToByteArray() // 30([3, 2])
        assertFailsWith<CborException> { UnitInterval.of(3L, 2L) }
        val nonStrictThreeHalves = UnitInterval.of(3L, 2L, CardanoEra.BABBAGE)
        assertEquals(1.5, nonStrictThreeHalves.toDouble())

        for (era in CardanoEra.entries) {
            val codec = CardanoCbor.of(era)
            if (era.enforceStrictUnitInterval) {
                assertFailsWith<CborException> { codec.decodeUnitInterval(improperTagged) }
            } else {
                assertEquals(nonStrictThreeHalves, codec.decodeUnitInterval(improperTagged))
            }
        }
    }

    @Test
    fun `CardanoCbor exposes symmetric ByteArray and LongByteBuffer decode decodeFirst decodeSequence and encode helpers`() {
        val codec = CardanoCbor.DIJKSTRA
        val plutus = PlutusData.constrOf(1L, PlutusData.I(77L))
        val keepRaw = KeepRaw.decodeFull(plutus.encodeToByteArray(), CardanoEra.DIJKSTRA) { PlutusData.fromDataItem(it, CardanoEra.DIJKSTRA) }
        val set = CborSet.of(listOf(10L, 20L))
        val omap = CborOrderedMap.ofNonEmpty(listOf("z" to 1L, "a" to 2L))
        val unitInt = UnitInterval.of(2L, 6L) // reduced to 1/3
        val nonNegInt = NonNegativeInterval.of(0L, 5L) // reduced to 0/1
        val posInt = PositiveInterval.of(15L, 10L) // reduced to 3/2
        val rational = unitInt.toRational()

        // Encode all primitives sequentially into a single pre-allocated LongByteBuffer after a 4-byte prefix
        val stream = LongByteBuffer.allocate(2048)
        stream.putInt(0x12345678) // 4-byte non-CBOR header prefix
        codec.encode(CborTextString("head"), stream)
        codec.encodePlutusData(plutus, stream)
        codec.encodeKeepRaw(keepRaw, stream)
        codec.encodeTag24(keepRaw, stream)
        codec.encodeSet(set, stream) { CborInteger(it) }
        codec.encodeOrderedMap(omap, stream, { CborTextString(it) }, { CborInteger(it) })
        codec.encodeRational(rational, stream)
        codec.encodeUnitInterval(unitInt, stream)
        codec.encodeNonNegativeInterval(nonNegInt, stream)
        codec.encodePositiveInterval(posInt, stream)
        stream.flip()
        stream.position(4L) // start at offset 4

        // Decode each primitive sequentially with decodeFirst*, verifying exact cursor advancement
        assertEquals(CborTextString("head"), codec.decodeFirst(stream))
        assertEquals(plutus, codec.decodeFirstPlutusData(stream))
        val krDecoded = codec.decodeFirstKeepRaw(stream) { PlutusData.fromDataItem(it, CardanoEra.DIJKSTRA) }
        assertContentEquals(keepRaw.rawBytes(), krDecoded.rawBytes())
        val krTag24Decoded = codec.decodeFirstTag24(stream) { PlutusData.fromDataItem(it, CardanoEra.DIJKSTRA) }
        assertContentEquals(keepRaw.rawBytes(), krTag24Decoded.rawBytes())
        assertEquals(set, codec.decodeFirstNonEmptySet(stream) { (it as CborInteger).longValueExact() })
        assertEquals(
            omap,
            codec.decodeFirstNonEmptyOrderedMap(
                stream,
                { (it as CborTextString).value },
                { (it as CborInteger).longValueExact() },
            ),
        )
        assertEquals(rational, codec.decodeFirstRational(stream))
        assertEquals(unitInt, codec.decodeFirstUnitInterval(stream))
        assertEquals(nonNegInt, codec.decodeFirstNonNegativeInterval(stream))
        assertEquals(posInt, codec.decodeFirstPositiveInterval(stream))
        assertFalse(stream.hasRemaining())

        // Also verify decodeSequence(LongByteBuffer) from non-zero position
        stream.position(4L)
        assertEquals(10, codec.decodeSequence(stream).size)

        // Verify standalone LongByteBuffer decode* (full-buffer consumption) and encode*ToByteArray parity
        assertContentEquals(
            plutus.encodeToByteArray(),
            codec.encodePlutusDataToByteArray(plutus),
        )
        assertContentEquals(
            codec.encodePlutusDataToByteArray(plutus),
            codec.encodePlutusData(plutus).toByteArray(),
        )
        val definitePlutusBytes = "d87a81184d".hexToByteArray()
        assertContentEquals(
            definitePlutusBytes,
            codec.encodePlutusDataToByteArray(codec.decodePlutusData(definitePlutusBytes)),
        )
        assertEquals(plutus, codec.decodePlutusData(LongByteBuffer.wrap(codec.encodePlutusDataToByteArray(plutus))))
        assertEquals(
            set,
            codec.decodeSet(LongByteBuffer.wrap(codec.encodeSetToByteArray(set) { CborInteger(it) })) {
                (it as CborInteger).longValueExact()
            },
        )
        assertEquals(
            omap,
            codec.decodeOrderedMap(
                LongByteBuffer.wrap(codec.encodeOrderedMapToByteArray(omap, { CborTextString(it) }, { CborInteger(it) })),
                keyDecoder = { (it as CborTextString).value },
                valueDecoder = { (it as CborInteger).longValueExact() },
            ),
        )
        assertEquals(rational, codec.decodeRational(LongByteBuffer.wrap(codec.encodeRationalToByteArray(rational))))
        assertEquals(unitInt, codec.decodeUnitInterval(LongByteBuffer.wrap(codec.encodeUnitIntervalToByteArray(unitInt))))
        assertEquals(nonNegInt, codec.decodeNonNegativeInterval(LongByteBuffer.wrap(codec.encodeNonNegativeIntervalToByteArray(nonNegInt))))
        assertEquals(posInt, codec.decodePositiveInterval(LongByteBuffer.wrap(codec.encodePositiveIntervalToByteArray(posInt))))
    }

    @Test
    fun `KeepRaw rejects above 2 GiB embedded Tag 24 slices upfront before inner decode and rolls back buffer cursors on failure`(
        @TempDir tempDir: Path,
    ) {
        val innerLen = Int.MAX_VALUE.toLong() + 32L
        val prefixPad = 4L
        val totalSize = prefixPad + 11L + innerLen + 1L // 4B pad + d8 18 5b <8B len> + innerLen + 1B trailing
        val sparsePath = tempDir.resolve("sparse-keepraw-over-2gib.cbor")
        FileChannel.open(
            sparsePath,
            StandardOpenOption.CREATE_NEW,
            StandardOpenOption.WRITE,
            StandardOpenOption.READ,
        ).use { ch ->
            val header =
                ByteBuffer.allocate(16).apply {
                    putInt(0x11223344) // 4-byte prefix
                    put(0xd8.toByte())
                    put(0x18.toByte())
                    put(0x5b.toByte())
                    putLong(innerLen)
                    put(0xff.toByte()) // invalid inner break byte to prove upfront length check runs BEFORE CborEmbedded.decode!
                    flip()
                }
            ch.write(header, 0L)
            ch.write(ByteBuffer.wrap(byteArrayOf(0x01)), totalSize - 1L)
        }

        val unboundedCfg = CborDecoderConfig(streamConstraints = CborStreamConstraints.UNBOUNDED)
        LongByteBuffer.mapReadOnly(sparsePath).use { mapped ->
            val buf = mapped.buffer

            // 1. KeepRaw.decodeFirstTag24 rejects >2 GiB inner payload upfront and restores cursor to prefixPad
            buf.position(prefixPad)
            val firstTag24Ex =
                assertFailsWith<CborException> {
                    KeepRaw.decodeFirstTag24(buf, unboundedCfg, CardanoEra.CONWAY, Long.MAX_VALUE) { it }
                }
            assertTrue(
                firstTag24Ex.message!!.contains("exceeds ByteArray capacity"),
                "Expected upfront ByteArray capacity error before inner decode, got: ${firstTag24Ex.message}",
            )
            assertEquals(prefixPad, buf.position())

            // 2. Direct KeepRaw.decodeEmbeddedTag24 on parsed >2 GiB Tag 24 item fails upfront before CborEmbedded.decode
            val outerItem = Cbor.decodeFirst(buf, unboundedCfg)
            assertEquals(totalSize - 1L, buf.position())
            val embeddedEx =
                assertFailsWith<CborException> {
                    KeepRaw.decodeEmbeddedTag24(outerItem, unboundedCfg, CardanoEra.CONWAY, Long.MAX_VALUE) { it }
                }
            assertTrue(
                embeddedEx.message!!.contains("exceeds ByteArray capacity"),
                "Expected upfront ByteArray capacity error before inner decode, got: ${embeddedEx.message}",
            )

            // 3. KeepRaw.decodeTag24 on exact [prefixPad .. totalSize - 1) slice rolls back position & limit on failure
            buf.position(prefixPad)
            buf.limit(totalSize - 1L)
            val fullTag24Ex =
                assertFailsWith<CborException> {
                    KeepRaw.decodeTag24(buf, unboundedCfg, CardanoEra.CONWAY, Long.MAX_VALUE) { it }
                }
            assertTrue(fullTag24Ex.message!!.contains("exceeds ByteArray capacity"))
            assertEquals(prefixPad, buf.position())
            assertEquals(totalSize - 1L, buf.limit())

            // 4. KeepRaw.decodeFirst on >2 GiB outer item rolls back position & limit on failure
            val firstRawEx =
                assertFailsWith<CborException> {
                    KeepRaw.decodeFirst(buf, unboundedCfg, Long.MAX_VALUE) { it }
                }
            assertTrue(firstRawEx.message!!.contains("exceeds ByteArray capacity"))
            assertEquals(prefixPad, buf.position())
            assertEquals(totalSize - 1L, buf.limit())
        }

        // 5. Post-parse decoder / tag failures on KeepRaw and CardanoCbor buffer methods roll back cursor
        val wrongTagWire = byteArrayOf(0xaa.toByte(), 0xc1.toByte(), 0x00, 0x01) // pad + 1(0) + trailing 1
        val wrongBuf = LongByteBuffer.wrap(wrongTagWire).apply { position(1L) }
        assertFailsWith<CborException> {
            KeepRaw.decodeFirstTag24(wrongBuf, CardanoEra.CONWAY) { it }
        }
        assertEquals(1L, wrongBuf.position())

        val emptyMapWire = byteArrayOf(0xaa.toByte(), 0xa0.toByte(), 0x01) // pad + {} + trailing 1
        val emptyMapBuf = LongByteBuffer.wrap(emptyMapWire).apply { position(1L) }
        assertFailsWith<CborException> {
            CardanoCbor.DIJKSTRA.decodeFirstNonEmptyOrderedMap(
                emptyMapBuf,
                { (it as CborTextString).value },
                { (it as CborInteger).longValueExact() },
            )
        }
        assertEquals(1L, emptyMapBuf.position())
    }

    @Test
    fun `KeepRaw fromDataItem preserves exact wire widths for decoded scalars and tags and encodes programmatic items canonically`() {
        val overlongTaggedScalarHex = "d9001ed818190005"
        val decoded = Cbor.decodeFull(overlongTaggedScalarHex.hexToByteArray())
        val keepRawDecoded = KeepRaw.fromDataItem(decoded, CardanoEra.CONWAY) { (it as CborInteger).longValueExact() }
        assertEquals(5L, keepRawDecoded.value)
        assertEquals(overlongTaggedScalarHex, keepRawDecoded.rawBytes().toHexString())
        assertEquals(overlongTaggedScalarHex, CardanoCbor.CONWAY.encodeToByteArray(keepRawDecoded.toDataItem()).toHexString())

        val programmatic = CborInteger(5L, CborTag(24uL, CborTag(30uL)))
        val keepRawProgrammatic = KeepRaw.fromDataItem(programmatic, CardanoEra.CONWAY) { (it as CborInteger).longValueExact() }
        assertEquals(5L, keepRawProgrammatic.value)
        assertEquals("d81ed81805", keepRawProgrammatic.rawBytes().toHexString())
    }

    @Test
    fun `Cardano buffer encoders honor bounded slice limits without mutating sentinels and reject invalid cursors with CborException`() {
        val codec = CardanoCbor.DIJKSTRA
        val datum = PlutusData.constrOf(0L, PlutusData.I(42L), PlutusData.bytesOf(byteArrayOf(1, 2, 3)))
        val keepRawDatum = KeepRaw.of(datum, CardanoEra.DIJKSTRA, PlutusData.CODEC)
        val intSet = CborSet.of(listOf(1L, 2L))
        val orderedMap = CborOrderedMap.ofNonEmpty(listOf("a" to 1L, "b" to 2L))
        val rational = technology.westberg.kotlinx.cbor.model.CborRational.of(1L, 3L)
        val unitInt = UnitInterval.of(1L, 2L)
        val nonNegInt = NonNegativeInterval.of(0L, 1L)
        val posInt = PositiveInterval.of(3L, 2L)
        val item = CborArray(mutableListOf<CborDataItem>(CborInteger(10L), CborInteger(20L)))

        data class EncoderCase(
            val name: String,
            val expectedBytes: ByteArray,
            val encodeToBuffer: (LongByteBuffer) -> LongByteBuffer,
        )

        val encoderCases =
            listOf(
                EncoderCase("CardanoCbor.encode", codec.encodeToByteArray(item)) { codec.encode(item, it) },
                EncoderCase("CardanoCbor.encodePlutusData(default)", codec.encodePlutusDataToByteArray(datum)) {
                    codec.encodePlutusData(datum, it)
                },
                EncoderCase("CardanoCbor.encodePlutusData(canonical)", codec.encodePlutusDataToByteArray(datum, true)) {
                    codec.encodePlutusData(datum, it, true)
                },
                EncoderCase("CardanoCbor.encodeKeepRaw", codec.encodeKeepRawToByteArray(keepRawDatum)) {
                    codec.encodeKeepRaw(keepRawDatum, it)
                },
                EncoderCase("CardanoCbor.encodeTag24(KeepRaw)", codec.encodeTag24ToByteArray(keepRawDatum)) {
                    codec.encodeTag24(keepRawDatum, it)
                },
                EncoderCase("CardanoCbor.encodeTag24(ByteArray)", codec.encodeTag24ToByteArray(keepRawDatum.rawBytes())) {
                    codec.encodeTag24(keepRawDatum.rawBytes(), it)
                },
                EncoderCase("CardanoCbor.encodeSet", codec.encodeSetToByteArray(intSet) { v -> CborInteger(v) }) { buf ->
                    codec.encodeSet(intSet, buf) { v -> CborInteger(v) }
                },
                EncoderCase(
                    "CardanoCbor.encodeOrderedMap",
                    codec.encodeOrderedMapToByteArray(orderedMap, { k -> CborTextString(k) }, { v -> CborInteger(v) }),
                ) { buf ->
                    codec.encodeOrderedMap(orderedMap, buf, { k -> CborTextString(k) }, { v -> CborInteger(v) })
                },
                EncoderCase("CardanoCbor.encodeRational", codec.encodeRationalToByteArray(rational)) {
                    codec.encodeRational(rational, it)
                },
                EncoderCase("CardanoCbor.encodeUnitInterval", codec.encodeUnitIntervalToByteArray(unitInt)) {
                    codec.encodeUnitInterval(unitInt, it)
                },
                EncoderCase("CardanoCbor.encodeNonNegativeInterval", codec.encodeNonNegativeIntervalToByteArray(nonNegInt)) {
                    codec.encodeNonNegativeInterval(nonNegInt, it)
                },
                EncoderCase("CardanoCbor.encodePositiveInterval", codec.encodePositiveIntervalToByteArray(posInt)) {
                    codec.encodePositiveInterval(posInt, it)
                },
                EncoderCase("CborSet.encode", intSet.encodeToByteArray { v -> CborInteger(v) }) { buf ->
                    intSet.encode(buf) { v -> CborInteger(v) }
                },
                EncoderCase(
                    "CborOrderedMap.encode",
                    orderedMap.encodeToByteArray({ k -> CborTextString(k) }, { v -> CborInteger(v) }),
                ) { buf ->
                    orderedMap.encode(buf, { k -> CborTextString(k) }, { v -> CborInteger(v) })
                },
                EncoderCase(
                    "CborOrderedMap.encode(era)",
                    orderedMap.encodeToByteArray(CardanoEra.DIJKSTRA, { k -> CborTextString(k) }, { v -> CborInteger(v) }),
                ) { buf ->
                    orderedMap.encode(buf, CardanoEra.DIJKSTRA, { k -> CborTextString(k) }, { v -> CborInteger(v) })
                },
                EncoderCase("UnitInterval.encode", unitInt.encodeToByteArray()) { unitInt.encode(it) },
                EncoderCase("NonNegativeInterval.encode", nonNegInt.encodeToByteArray()) { nonNegInt.encode(it) },
                EncoderCase("PositiveInterval.encode", posInt.encodeToByteArray()) { posInt.encode(it) },
                EncoderCase("KeepRaw.encode", keepRawDatum.rawBytes()) { keepRawDatum.encode(it) },
                EncoderCase("PlutusData.encode", datum.encodeToByteArray()) { datum.encode(it) },
                EncoderCase("PlutusData.encode(canonical)", datum.encodeCanonicalToByteArray()) { datum.encode(it, true) },
            )

        val sentinel = 0x7a.toByte()
        for (case in encoderCases) {
            val len = case.expectedBytes.size
            assertTrue(len >= 2, "Expected multi-byte payload for ${case.name}")

            // 1. Exact fit inside [position=3, limit=3+len) on a larger backing buffer (capacity=3+len+5)
            val backingOk = ByteArray(3 + len + 5) { sentinel }
            val sliceOk =
                LongByteBuffer.wrap(backingOk).apply {
                    position(3L)
                    limit((3 + len).toLong())
                }
            val returned = case.encodeToBuffer(sliceOk)
            assertEquals(sliceOk, returned, case.name)
            assertEquals((3 + len).toLong(), sliceOk.position, case.name)
            assertEquals((3 + len).toLong(), sliceOk.limit, case.name)
            assertContentEquals(ByteArray(3) { sentinel }, backingOk.copyOfRange(0, 3), case.name)
            assertContentEquals(case.expectedBytes, backingOk.copyOfRange(3, 3 + len), case.name)
            assertContentEquals(ByteArray(5) { sentinel }, backingOk.copyOfRange(3 + len, backingOk.size), case.name)

            // 2. Overflow against limit (limit = 3 + len - 1, while capacity = 3 + len + 5 has plenty of room!)
            val backingTight = ByteArray(3 + len + 5) { sentinel }
            val sliceTight =
                LongByteBuffer.wrap(backingTight).apply {
                    position(3L)
                    limit((3 + len - 1).toLong())
                }
            assertFailsWith<CborException>("${case.name} limit overflow") {
                case.encodeToBuffer(sliceTight)
            }
            assertEquals(3L, sliceTight.position, "${case.name} position preserved")
            assertEquals((3 + len - 1).toLong(), sliceTight.limit, "${case.name} limit preserved")
            assertEquals(sentinel, backingTight[3 + len - 1], "${case.name} byte at limit untouched")
            assertEquals(sentinel, backingTight[0], "${case.name} prefix sentinel untouched")

            // 3. Read-only buffer throws UnsupportedOperationException
            val readOnly = LongByteBuffer.allocate((len + 4).toLong()).asReadOnly()
            assertFailsWith<UnsupportedOperationException>("${case.name} read-only") {
                case.encodeToBuffer(readOnly)
            }

            // 4. Invalid cursors throw CborException
            val invalidStates =
                listOf(
                    LongByteBuffer.allocate((len + 4).toLong()).apply { position = -1L },
                    LongByteBuffer.allocate((len + 4).toLong()).apply {
                        position = 4L
                        limit = 2L
                    },
                    LongByteBuffer.allocate((len + 4).toLong()).apply { limit = (len + 5).toLong() },
                    LongByteBuffer.allocate((len + 4).toLong()).apply {
                        capacity = -1L
                        position = 0L
                        limit = 0L
                    },
                    LongByteBuffer.allocate((len + 4).toLong()).apply { capacity = (len + 8).toLong() },
                )
            for ((idx, invalidBuf) in invalidStates.withIndex()) {
                assertFailsWith<CborException>("${case.name} invalidCursor#$idx") {
                    case.encodeToBuffer(invalidBuf)
                }
            }
        }
    }

    @Test
    fun `Cardano LongByteBuffer decoders reject invalid cursor and capacity bounds with CborException`() {
        val codec = CardanoCbor.DIJKSTRA
        val sampleWire = byteArrayOf(0x01, 0x02, 0x03, 0x04)

        fun invalidStates(): List<Pair<String, LongByteBuffer>> =
            listOf(
                "position < 0" to LongByteBuffer.wrap(sampleWire.copyOf()).apply { position = -1L },
                "position > limit" to
                    LongByteBuffer.wrap(sampleWire.copyOf()).apply {
                        position = 3L
                        limit = 1L
                    },
                "limit > capacity" to LongByteBuffer.wrap(sampleWire.copyOf()).apply { limit = 5L },
                "capacity < 0" to
                    LongByteBuffer.wrap(sampleWire.copyOf()).apply {
                        capacity = -1L
                        position = 0L
                        limit = 0L
                    },
                "capacity > segmentSize" to LongByteBuffer.wrap(sampleWire.copyOf()).apply { capacity = 6L },
            )

        val decoderOps: List<Pair<String, (LongByteBuffer) -> Any?>> =
            listOf(
                "CardanoCbor.decodeFull" to { codec.decodeFull(it) },
                "CardanoCbor.decodeFirst" to { codec.decodeFirst(it) },
                "CardanoCbor.decodeSequence" to { codec.decodeSequence(it) },
                "CardanoCbor.decodePlutusData" to { codec.decodePlutusData(it) },
                "CardanoCbor.decodeFirstPlutusData" to { codec.decodeFirstPlutusData(it) },
                "CardanoCbor.decodeKeepRaw" to { codec.decodeKeepRaw(it) { x -> x } },
                "CardanoCbor.decodeFirstKeepRaw" to { codec.decodeFirstKeepRaw(it) { x -> x } },
                "CardanoCbor.decodeTag24" to { codec.decodeTag24(it) { x -> x } },
                "CardanoCbor.decodeFirstTag24" to { codec.decodeFirstTag24(it) { x -> x } },
                "CardanoCbor.decodeSet" to { codec.decodeSet(it) { x -> x } },
                "CardanoCbor.decodeFirstSet" to { codec.decodeFirstSet(it) { x -> x } },
                "CardanoCbor.decodeOrderedMap" to { codec.decodeOrderedMap(it, false, { x -> x }, { x -> x }) },
                "CardanoCbor.decodeFirstOrderedMap" to { codec.decodeFirstOrderedMap(it, false, { x -> x }, { x -> x }) },
                "CardanoCbor.decodeRational" to { codec.decodeRational(it) },
                "CardanoCbor.decodeFirstRational" to { codec.decodeFirstRational(it) },
                "CardanoCbor.decodeUnitInterval" to { codec.decodeUnitInterval(it) },
                "CardanoCbor.decodeFirstUnitInterval" to { codec.decodeFirstUnitInterval(it) },
                "CardanoCbor.decodeNonNegativeInterval" to { codec.decodeNonNegativeInterval(it) },
                "CardanoCbor.decodeFirstNonNegativeInterval" to { codec.decodeFirstNonNegativeInterval(it) },
                "CardanoCbor.decodePositiveInterval" to { codec.decodePositiveInterval(it) },
                "CardanoCbor.decodeFirstPositiveInterval" to { codec.decodeFirstPositiveInterval(it) },
                "KeepRaw.decodeFull" to { KeepRaw.decodeFull(it, CardanoEra.DIJKSTRA) { x -> x } },
                "KeepRaw.decodeFirst" to { KeepRaw.decodeFirst(it, CardanoEra.DIJKSTRA) { x -> x } },
                "KeepRaw.decodeTag24" to { KeepRaw.decodeTag24(it, CardanoEra.DIJKSTRA) { x -> x } },
                "KeepRaw.decodeFirstTag24" to { KeepRaw.decodeFirstTag24(it, CardanoEra.DIJKSTRA) { x -> x } },
                "CborSet.decode" to { CborSet.decode(it, CardanoEra.DIJKSTRA, false) { x -> x } },
                "CborSet.decodeFirst" to { CborSet.decodeFirst(it, CardanoEra.DIJKSTRA, false) { x -> x } },
                "CborOrderedMap.decode" to { CborOrderedMap.decode(it, CardanoEra.DIJKSTRA, false, { x -> x }, { x -> x }) },
                "CborOrderedMap.decodeFirst" to { CborOrderedMap.decodeFirst(it, CardanoEra.DIJKSTRA, false, { x -> x }, { x -> x }) },
                "PlutusData.decode" to { PlutusData.decode(it, CardanoEra.DIJKSTRA) },
                "PlutusData.decodeFirst" to { PlutusData.decodeFirst(it, CardanoEra.DIJKSTRA) },
                "PlutusData.decodeTag24" to { PlutusData.decodeTag24(it, CardanoEra.DIJKSTRA) },
                "PlutusData.decodeFirstTag24" to { PlutusData.decodeFirstTag24(it, CardanoEra.DIJKSTRA) },
            )

        for ((opName, op) in decoderOps) {
            for ((stateName, buf) in invalidStates()) {
                val posBefore = buf.position
                val limBefore = buf.limit
                val capBefore = buf.capacity
                val ex = assertFailsWith<CborException>("$opName [$stateName]") { op(buf) }
                assertTrue(ex.message!!.contains("LongByteBuffer"), "$opName [$stateName]: ${ex.message}")
                assertEquals(posBefore, buf.position, "$opName [$stateName] position")
                assertEquals(limBefore, buf.limit, "$opName [$stateName] limit")
                assertEquals(capBefore, buf.capacity, "$opName [$stateName] capacity")
            }
        }
    }
}
