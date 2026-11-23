package kotlinx.cbor.cardano

import kotlinx.cbor.Cbor
import kotlinx.cbor.CborException
import kotlinx.cbor.model.CborByteString
import org.junit.jupiter.api.Test
import java.math.BigInteger
import kotlin.test.*

class PlutusDataConformanceTest {
    @Test
    fun `Constr maps compact tags 121_127 extended tags 1280_1400 and general tag 102 including u64 max`() {
        // Compact constructors 0..6 -> tags 121..127 (d879..d87f)
        for (alt in 0L..6L) {
            val data = PlutusData.constrOf(alt, PlutusData.I(alt + 10L))
            val bytes = data.encodeToByteArray()
            val expectedTagHex = "d8" + (121 + alt.toInt()).toByte().toHexString()
            assertTrue(bytes.toHexString().startsWith("${expectedTagHex}81"), "Unexpected tag prefix for alt=$alt: ${bytes.toHexString()}")
            assertEquals(data, PlutusData.decode(bytes))
        }

        // Extended constructors 7..127 -> tags 1280..1400 (d90500..d90578)
        for (alt in listOf(7L, 8L, 64L, 126L, 127L)) {
            val data = PlutusData.constrOf(alt, PlutusData.bytesFromHex("deadbeef"))
            val bytes = data.encodeToByteArray()
            val tagVal = 1280 + (alt.toInt() - 7)
            val expectedPrefix = "d9" + "%04x".format(tagVal) + "81"
            assertTrue(bytes.toHexString().startsWith(expectedPrefix), "Unexpected tag prefix for alt=$alt: ${bytes.toHexString()}")
            assertEquals(data, PlutusData.decode(bytes))
        }

        // General constructor tag 102 -> d866 82 <disc> <fields>
        val general128 = PlutusData.constrOf(128L, PlutusData.I(1L), PlutusData.I(2L))
        val general128Hex = general128.encodeToByteArray().toHexString()
        assertEquals("d866821880820102", general128Hex)
        assertEquals(general128, PlutusData.decode(general128Hex.hexToByteArray()))

        // Tag 102 also decodes non-canonical compact alternatives when produced via general encoding (e.g., 102([0, []]))
        val generalZero = PlutusData.decode("d866820080".hexToByteArray()) as PlutusData.Constr
        assertEquals(0L, generalZero.alternative)
        assertTrue(generalZero.fields.isEmpty())

        // Unsigned 64-bit max alternative (18446744073709551615) via Tag 102
        val maxU64Constr = PlutusData.constrUnsigned("18446744073709551615", listOf(PlutusData.I(0L)))
        val maxU64Hex = maxU64Constr.encodeToByteArray().toHexString()
        assertEquals("d866821bffffffffffffffff8100", maxU64Hex)
        val decodedMaxU64 = PlutusData.decode(maxU64Hex.hexToByteArray()) as PlutusData.Constr
        assertEquals("18446744073709551615", decodedMaxU64.alternativeDecimal())
        assertEquals(maxU64Constr, decodedMaxU64)

        // Malformed Tag 102 shapes must fail cleanly
        for (badHex in listOf(
            "d8668100", // 1-element array instead of [disc, fields]
            "d86683008000", // 3-element array
            "d8669f0080ff", // indefinite outer Tag 102 pair
            "d866822080", // negative discriminator (-1)
            "d86682616180", // text discriminator
            "d866820000", // non-array fields
            "d8668200d87980", // tagged fields list
            "d87900", // Tag 121 wrapping integer instead of array
            "d9057980", // Tag 1401 (outside 1280..1400 range)
        )) {
            assertFailsWith<CborException>("Expected Constr failure for $badHex") {
                PlutusData.decode(badHex.hexToByteArray())
            }
        }
    }

    @Test
    fun `Bytes enforces 64-byte chunking on encode and rejects definite or chunked payloads over 64 bytes`() {
        val empty = PlutusData.Bytes(ByteArray(0))
        assertEquals("40", empty.encodeToByteArray().toHexString())
        assertEquals(empty, PlutusData.decode("40".hexToByteArray()))

        val exact64 = ByteArray(64) { (it + 1).toByte() }
        val bytes64 = PlutusData.Bytes(exact64)
        val encoded64 = bytes64.encodeToByteArray()
        assertEquals("5840" + exact64.toHexString(), encoded64.toHexString())
        assertEquals(bytes64, PlutusData.decode(encoded64))

        // 65 bytes -> indefinite-length 0x5f + 64-byte chunk + 1-byte chunk + 0xff
        val payload65 = ByteArray(65) { (0xa0 + (it % 16)).toByte() }
        val bytes65 = PlutusData.Bytes(payload65)
        val encoded65 = bytes65.encodeToByteArray()
        assertEquals(
            "5f5840" + payload65.copyOfRange(0, 64).toHexString() + "41" + payload65.copyOfRange(64, 65).toHexString() + "ff",
            encoded65.toHexString(),
        )
        assertEquals(bytes65, PlutusData.decode(encoded65))

        // 150 bytes -> 64 + 64 + 22 chunks
        val payload150 = ByteArray(150) { it.toByte() }
        val bytes150 = PlutusData.Bytes(payload150)
        val encoded150 = bytes150.encodeToByteArray()
        val rawItem150 = Cbor.decodeFull(encoded150) as CborByteString
        assertTrue(rawItem150.chunked)
        assertEquals(listOf(64L, 64L, 22L), rawItem150.chunks!!.map { it.longByteBuffer.remaining() })
        assertEquals(bytes150, PlutusData.decode(encoded150))

        // Definite 65-byte string must be rejected by Plutus bounded_bytes rule across ALL eras
        val definite65Hex = "5841" + "11".repeat(65)
        for (era in CardanoEra.entries) {
            assertFailsWith<CborException>("Definite 65-byte Plutus Bytes must fail in $era") {
                PlutusData.decode(definite65Hex.hexToByteArray(), era)
            }
        }

        // Indefinite byte string containing a 65-byte chunk must also be rejected
        val chunk65Hex = "5f5841" + "22".repeat(65) + "ff"
        assertFailsWith<CborException> {
            PlutusData.decode(chunk65Hex.hexToByteArray())
        }
    }

    @Test
    fun `Int supports 64-bit integers definite bignums up to 64 bytes and 64-byte chunked bignums over 64 bytes`() {
        val maxU64 = BigInteger("18446744073709551615")
        val minN64 = BigInteger("-18446744073709551616")
        assertEquals("1bffffffffffffffff", PlutusData.I(maxU64).encodeToByteArray().toHexString())
        assertEquals("3bffffffffffffffff", PlutusData.I(minN64).encodeToByteArray().toHexString())

        // 9-byte positive & negative bignums (<= 64 bytes -> definite byte string under Tag 2 / Tag 3)
        val posBig9 = maxU64.add(BigInteger.ONE)
        val negBig9 = minN64.subtract(BigInteger.ONE)
        assertEquals("c249010000000000000000", PlutusData.I(posBig9).encodeToByteArray().toHexString())
        assertEquals("c349010000000000000000", PlutusData.I(negBig9).encodeToByteArray().toHexString())
        assertEquals(PlutusData.I(posBig9), PlutusData.decode("c249010000000000000000".hexToByteArray()))
        assertEquals(PlutusData.I(negBig9), PlutusData.decode("c349010000000000000000".hexToByteArray()))

        // 70-byte magnitude positive & negative bignums (> 64 bytes -> Tag 2 / Tag 3 over 64-byte chunked byte string)
        val posBig70 = BigInteger.ONE.shiftLeft(70 * 8 - 1).add(BigInteger("999999999999999999999"))
        val negBig70 = posBig70.negate().subtract(BigInteger.ONE)

        val posEncoded = PlutusData.I(posBig70).encodeToByteArray()
        assertTrue(posEncoded.toHexString().startsWith("c25f5840"), "Expected Tag 2 + indefinite 64B chunk: ${posEncoded.toHexString()}")
        assertEquals(PlutusData.I(posBig70), PlutusData.decode(posEncoded))

        val negEncoded = PlutusData.I(negBig70).encodeToByteArray()
        assertTrue(negEncoded.toHexString().startsWith("c35f5840"), "Expected Tag 3 + indefinite 64B chunk: ${negEncoded.toHexString()}")
        assertEquals(PlutusData.I(negBig70), PlutusData.decode(negEncoded))

        // Unchunked 65-byte bignum payload must be rejected by Plutus bounded_bytes rule
        val unchunked65Bignum = ("c2584101" + "00".repeat(64)).hexToByteArray()
        assertFailsWith<CborException> {
            PlutusData.decode(unchunked65Bignum)
        }
    }

    @Test
    fun `Plutus Core golden Constr List Map and indefinite non-empty list vectors round-trip with KeepRaw`() {
        // Golden Plutus V2/V3 ScriptPurpose / Redeemer style structure:
        // Constr 0 [Constr 1 [B h'cafe...', I 0], Map [(B h'746f6b656e', I 1000000)], List [I -42, Constr 7 []]]
        val txHash = ByteArray(32) { (0x10 + it).toByte() }
        val golden =
            PlutusData.constrOf(
                0L,
                PlutusData.constrOf(1L, PlutusData.B(txHash), PlutusData.I(0L)),
                PlutusData.mapOf(PlutusData.B("token".encodeToByteArray()) to PlutusData.I(1_000_000L)),
                PlutusData.listOf(PlutusData.I(-42L), PlutusData.constrOf(7L)),
            )

        // Haskell plutus-core serialiseData convention uses indefinite-length arrays for non-empty lists and definite [] for empty lists
        val plutusCoreWire = golden.encodeToByteArray(indefiniteNonEmptyLists = true)
        assertTrue(plutusCoreWire.toHexString().startsWith("d8799fd87a9f5820"))
        assertTrue(plutusCoreWire.toHexString().endsWith("d9050080ffff"))

        // Decode with KeepRaw to preserve exact Plutus Core wire bytes for script_data_hash while inspecting AST
        val keepRaw = KeepRaw.decodeFull(plutusCoreWire, CardanoEra.CONWAY) { PlutusData.fromDataItem(it, CardanoEra.CONWAY) }
        assertEquals(golden, keepRaw.value)
        assertContentEquals(plutusCoreWire, keepRaw.rawBytes())

        // Definite-list encoding also decodes to the identical semantic PlutusData AST
        val definiteWire = golden.encodeToByteArray(indefiniteNonEmptyLists = false)
        assertNotEquals(definiteWire.toHexString(), plutusCoreWire.toHexString())
        assertEquals(golden, PlutusData.decode(definiteWire, CardanoEra.CONWAY))

        // Text strings, floats, and booleans are forbidden in PlutusData
        for (invalidHex in listOf("63616263", "f5", "f6", "f93c00")) {
            assertFailsWith<CborException> {
                PlutusData.decode(invalidHex.hexToByteArray())
            }
        }
    }
}
