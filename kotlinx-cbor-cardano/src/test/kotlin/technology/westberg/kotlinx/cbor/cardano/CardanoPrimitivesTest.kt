package technology.westberg.kotlinx.cbor.cardano

import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.model.*
import org.junit.jupiter.api.Test
import java.math.BigInteger
import kotlin.test.*

class CardanoPrimitivesTest {
    @Test
    fun `KeepRaw preserves non-canonical wire slices across eras and Tag 24 embedded CBOR`() {
        // Non-preferred integer width + indefinite-length array + non-sorted map (valid historical Alonzo/Babbage wire payload)
        val nonCanonicalHex = "9f1801a218026162016161ff"
        val rawBytes = nonCanonicalHex.hexToByteArray()

        val wrapped =
            KeepRaw.decodeFull(rawBytes, CardanoEra.BABBAGE) { item ->
                val arr = item as CborArray
                val first = (arr[0] as CborInteger).value.toLong()
                val map = arr[1] as CborMap
                first to map.size
            }
        assertEquals(1L to 2, wrapped.value)
        assertEquals(nonCanonicalHex, wrapped.rawHex())
        assertContentEquals(rawBytes, wrapped.rawBytes())
        assertEquals(rawBytes.size.toLong(), wrapped.byteLength)

        // Re-encoding KeepRaw via Cbor.CORE_DETERMINISTIC would normalize AST if unwrapped,
        // whereas KeepRaw.rawBytes() preserves exact wire bytes for transaction/header hashing!
        val tag24Item = KeepRaw.encodeTag24(rawBytes)
        val tag24Wire = Cbor.encodeToByteArray(tag24Item)
        assertEquals("d8184c$nonCanonicalHex", tag24Wire.toHexString())

        val decodedTag24 =
            KeepRaw.decodeTag24(tag24Wire, CardanoEra.BABBAGE) { inner ->
                (inner as CborArray).size
            }
        assertEquals(2, decodedTag24.value)
        assertEquals(nonCanonicalHex, decodedTag24.rawHex())

        // Wrong tag on decodeTag24 fails cleanly
        assertFailsWith<CborException> {
            KeepRaw.decodeTag24("c14100".hexToByteArray(), CardanoEra.CONWAY) { it }
        }

        // KeepRaw retains independent wire bytes while KeepRaw.fromDataItem re-encodes mutated containers
        val decodedArr = Cbor.decodeFull(rawBytes) as CborArray
        val snapshotBeforeEdit = KeepRaw.fromDataItem(decodedArr, CardanoEra.BABBAGE) { (it as CborArray).size }
        assertEquals(2, snapshotBeforeEdit.value)
        assertEquals(nonCanonicalHex, snapshotBeforeEdit.rawHex())
        decodedArr.add(9)
        assertEquals(nonCanonicalHex, snapshotBeforeEdit.rawHex())
        val snapshotAfterEdit = KeepRaw.fromDataItem(decodedArr, CardanoEra.BABBAGE) { (it as CborArray).size }
        assertEquals(3, snapshotAfterEdit.value)
        assertEquals(
            Cbor.encodeToByteArray(decodedArr, CardanoEra.BABBAGE.encoderConfig).toHexString(),
            snapshotAfterEdit.rawHex(),
        )
        assertNotEquals(nonCanonicalHex, snapshotAfterEdit.rawHex())
    }

    @Test
    fun `CborSet enforces cardano-ledger-binary set rules across Shelley Babbage and Conway`() {
        // Valid Conway Tag 258 set: 258([1, 2, 3]) -> d90102 83 01 02 03
        val set = CborSet.of(listOf(1L, 2L, 3L))
        val encoded = set.encodeToByteArray(CardanoEra.CONWAY) { CborInteger(it) }
        assertEquals("d9010283010203", encoded.toHexString())

        // Shelley..Babbage omit Tag 258 by default on encode and forbid Tag 258 on decode
        val shelleyEncoded = set.encodeToByteArray(CardanoEra.SHELLEY) { CborInteger(it) }
        assertEquals("83010203", shelleyEncoded.toHexString())
        assertEquals("83010203", set.encodeToByteArray(CardanoEra.BABBAGE) { CborInteger(it) }.toHexString())
        assertFailsWith<CborException> {
            CborSet.decode(encoded, CardanoEra.SHELLEY, nonEmpty = false) { (it as CborInteger).value.toLong() }
        }
        assertFailsWith<CborException> {
            CborSet.decode(encoded, CardanoEra.BABBAGE, nonEmpty = false) { (it as CborInteger).value.toLong() }
        }

        val conwaySet = CborSet.decodeNonEmpty(encoded, CardanoEra.CONWAY) { (it as CborInteger).value.toLong() }
        assertEquals(listOf(1L, 2L, 3L), conwaySet.toList())
        assertTrue(2L in conwaySet)

        // Empty Tag 258 set (d9010280) and untagged empty set (80): allowed when nonEmpty = false, rejected by decodeNonEmpty
        for (emptyBytes in listOf("d9010280".hexToByteArray(), "80".hexToByteArray())) {
            val allowedEmpty = CborSet.decode(emptyBytes, CardanoEra.CONWAY, nonEmpty = false) { (it as CborInteger).value.toLong() }
            assertTrue(allowedEmpty.isEmpty())
            assertFailsWith<CborException> {
                CborSet.decodeNonEmpty(emptyBytes, CardanoEra.CONWAY) { (it as CborInteger).value.toLong() }
            }
        }

        // Duplicate elements in Conway (both Tag 258 and untagged, including non-preferred CBOR duplicate 1 and 0x18 0x01) are rejected
        val taggedDupSet = "d9010282011801".hexToByteArray()
        val untaggedDupSet = "82011801".hexToByteArray()
        assertFailsWith<CborException> {
            CborSet.decode(taggedDupSet, CardanoEra.CONWAY, nonEmpty = false) { (it as CborInteger).value.toLong() }
        }
        assertFailsWith<CborException> {
            CborSet.decode(untaggedDupSet, CardanoEra.CONWAY, nonEmpty = false) { (it as CborInteger).value.toLong() }
        }
        // Shelley and Babbage permissive mode deduplicates untagged arrays while preserving first-seen order
        val shelleyDedup = CborSet.decode(untaggedDupSet, CardanoEra.SHELLEY, nonEmpty = false) { (it as CborInteger).value.toLong() }
        assertEquals(listOf(1L), shelleyDedup.toList())
        val babbageDedup = CborSet.decode(untaggedDupSet, CardanoEra.BABBAGE, nonEmpty = false) { (it as CborInteger).value.toLong() }
        assertEquals(listOf(1L), babbageDedup.toList())

        // Untagged plain CBOR array [10, 20]: accepted in Shelley, Babbage, AND Conway (set<a0> = #6.258([* a0]) / [* a0])
        val untaggedArray = "820a14".hexToByteArray()
        assertEquals(
            listOf(10L, 20L),
            CborSet.decode(untaggedArray, CardanoEra.SHELLEY, nonEmpty = true) { (it as CborInteger).value.toLong() }.toList(),
        )
        assertEquals(
            listOf(10L, 20L),
            CborSet.decode(untaggedArray, CardanoEra.BABBAGE, nonEmpty = true) { (it as CborInteger).value.toLong() }.toList(),
        )
        assertEquals(
            listOf(10L, 20L),
            CborSet.decode(untaggedArray, CardanoEra.CONWAY, nonEmpty = true) { (it as CborInteger).value.toLong() }.toList(),
        )
    }

    @Test
    fun `CborRational and UnitInterval enforce Tag 30 invariants across protocol parameters`() {
        // UnitInterval 3/4 -> 30([3, 4]) -> d81e 82 03 04
        val interval = UnitInterval.of(3L, 4L)
        val wire = interval.encodeToByteArray()
        assertEquals("d81e820304", wire.toHexString())
        val decoded = UnitInterval.decode(wire, CardanoEra.CONWAY)
        assertEquals(interval, decoded)
        assertEquals(0L, UnitInterval.ZERO.numerator.toLong())
        assertEquals(1L, UnitInterval.ONE.numerator.toLong())

        // Boundary 0/1 and 5/5 are valid UnitIntervals, whereas 6/5, -1/2, and 1/0 are rejected
        assertEquals(UnitInterval.of(5L, 5L), UnitInterval.decode("d81e820505".hexToByteArray()))
        assertFailsWith<CborException> { UnitInterval.of(6L, 5L) }
        assertFailsWith<CborException> { UnitInterval.of(-1L, 2L) }
        assertFailsWith<CborException> { UnitInterval.of(0L, 0L) }
        assertFailsWith<CborException> { UnitInterval.decode("d81e820605".hexToByteArray()) }
        assertFailsWith<CborException> { UnitInterval.decode("d81e820100".hexToByteArray()) }

        // CardanoCbor.decodeRational returns core CborRational and preserves Cardano definite-array and era rules
        val decodedRational: technology.westberg.kotlinx.cbor.model.CborRational =
            CardanoCbor.CONWAY.decodeRational("d81e820304".hexToByteArray())
        assertEquals(UnitInterval.of(3L, 4L).toRational(), decodedRational)

        assertFailsWith<CborException> {
            CardanoCbor.CONWAY.decodeRational("d81e9f0102ff".hexToByteArray())
        }
        val untaggedIndefiniteError =
            assertFailsWith<CborException> {
                CardanoCbor.CONWAY.decodeRational("9f0102ff".hexToByteArray())
            }
        assertTrue(
            untaggedIndefiniteError.message?.contains("Tag 30") == true,
            "Expected Tag 30 error message, got: ${untaggedIndefiniteError.message}",
        )

        // Non-preferred bignum 30([2(h'01'), 2]) is accepted in Shelley and rejected in Conway
        val nonPreferredRational = "d81e82c2410102".hexToByteArray()
        assertEquals(
            technology.westberg.kotlinx.cbor.model.CborRational.of(1L, 2L),
            CardanoCbor.SHELLEY.decodeRational(nonPreferredRational),
        )
        assertFailsWith<CborException> {
            CardanoCbor.CONWAY.decodeRational(nonPreferredRational)
        }
    }

    @Test
    fun `CardanoEra presets differentiate Shelley permissive historical rules from Conway strictness`() {
        // Historical Shelley map with duplicate key { 0: 10, 0: 20 }
        val duplicateMapBytes = "a2000a0014".hexToByteArray()
        val shelleyMap = CardanoCbor.SHELLEY.decodeFull(duplicateMapBytes) as CborMap
        assertEquals(BigInteger.valueOf(20), (shelleyMap[CborInteger(0)] as CborInteger).value)

        // Conway rejects duplicate map keys
        assertFailsWith<CborException> {
            CardanoCbor.CONWAY.decodeFull(duplicateMapBytes)
        }

        // Conway and Dijkstra accept valid 0..64-byte Tag 2 / Tag 3 bounded_bytes bignums per conway.cddl
        // (including <= 8-byte payloads, empty h'', and leading zero bytes), while decodeRational still enforces minimal bignums
        for (bignumHex in listOf("c24101", "c240", "c24100", "c34100", "c249000000000000000001")) {
            val bytes = bignumHex.hexToByteArray()
            assertNotNull(CardanoCbor.SHELLEY.decodeFull(bytes))
            assertNotNull(CardanoCbor.CONWAY.decodeFull(bytes))
            assertNotNull(CardanoCbor.DIJKSTRA.decodeFull(bytes))
        }
        assertFailsWith<CborException> {
            CardanoCbor.DIJKSTRA.decodeRational("d81e82c2410102".hexToByteArray())
        }
    }
}
