package technology.westberg.kotlinx.cbor.cardano

import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborDecoderConfig
import technology.westberg.kotlinx.cbor.CborEncoderConfig
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.CborGenerator
import technology.westberg.kotlinx.cbor.CborParser
import technology.westberg.kotlinx.cbor.CborStreamConstraints
import technology.westberg.kotlinx.cbor.DuplicateMapKeyPolicy
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoRedeemer
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoTxInput
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoWitnessSet
import technology.westberg.kotlinx.cbor.cardano.ledger.DatumOption
import technology.westberg.kotlinx.cbor.cardano.ledger.DijkstraTransaction
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborBignum
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborSimpleValue
import technology.westberg.kotlinx.cbor.model.CborSimpleValueType
import technology.westberg.kotlinx.cbor.model.CborTag
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.math.BigInteger
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

class PlutusDataConformanceTest {
    @Test
    fun `Constr maps compact tags 121_127 extended tags 1280_1400 and general tag 102 including u64 max`() {
        // Compact constructors 0..6 -> tags 121..127 (d879..d87f) with canonical 0x9f..0xff non-empty fields
        for (alt in 0L..6L) {
            val data = PlutusData.constrOf(alt, PlutusData.I(alt + 10L))
            val bytes = data.encodeToByteArray()
            val expectedTagHex = "d8" + (121 + alt.toInt()).toByte().toHexString()
            assertTrue(
                bytes.toHexString().startsWith("${expectedTagHex}9f") && bytes.toHexString().endsWith("ff"),
                "Unexpected canonical tag prefix/suffix for alt=$alt: ${bytes.toHexString()}",
            )
            assertTrue(
                data.encodeToByteArray(indefiniteNonEmptyLists = false).toHexString().startsWith("${expectedTagHex}81"),
                "Expected definite 0x81 array when indefiniteNonEmptyLists=false",
            )
            assertEquals(data, PlutusData.decode(bytes))
        }

        // Extended constructors 7..127 -> tags 1280..1400 (d90500..d90578) with canonical 0x9f..0xff non-empty fields
        for (alt in listOf(7L, 8L, 64L, 126L, 127L)) {
            val data = PlutusData.constrOf(alt, PlutusData.bytesFromHex("deadbeef"))
            val bytes = data.encodeToByteArray()
            val tagVal = 1280 + (alt.toInt() - 7)
            val expectedPrefix = "d9" + "%04x".format(tagVal) + "9f"
            assertTrue(
                bytes.toHexString().startsWith(expectedPrefix) && bytes.toHexString().endsWith("ff"),
                "Unexpected canonical tag prefix/suffix for alt=$alt: ${bytes.toHexString()}",
            )
            assertEquals(data, PlutusData.decode(bytes))
        }

        // General constructor tag 102 -> d866 82 <disc> 9f <fields> ff by default
        val general128 = PlutusData.constrOf(128L, PlutusData.I(1L), PlutusData.I(2L))
        val general128Hex = general128.encodeToByteArray().toHexString()
        assertEquals("d8668218809f0102ff", general128Hex)
        assertEquals("d866821880820102", general128.encodeToByteArray(indefiniteNonEmptyLists = false).toHexString())
        assertEquals(general128, PlutusData.decode(general128Hex.hexToByteArray()))

        // Tag 102 decodes and preserves non-canonical compact alternatives and indefinite outer 2-element pairs
        val generalZero = PlutusData.decode("d866820080".hexToByteArray()) as PlutusData.Constr
        assertEquals(0L, generalZero.alternative)
        assertTrue(generalZero.fields.isEmpty())
        assertEquals("d866820080", generalZero.encodeToByteArray().toHexString())
        assertEquals("d87980", generalZero.encodeCanonicalToByteArray().toHexString())

        for (indefTag102Hex in listOf("d8669f0080ff", "d8669f18808101ff")) {
            for (era in CardanoEra.entries) {
                if (era.supportsPlutus) {
                    val decoded = PlutusData.decode(indefTag102Hex.hexToByteArray(), era)
                    assertEquals(indefTag102Hex, decoded.encodeToByteArray().toHexString(), "Expected wire preservation in $era")
                } else {
                    assertFailsWith<CborException>("Expected pre-Alonzo rejection in $era") {
                        PlutusData.decode(indefTag102Hex.hexToByteArray(), era)
                    }
                }
            }
        }

        // Unsigned 64-bit max alternative (18446744073709551615) via Tag 102
        val maxU64Constr = PlutusData.constrUnsigned("18446744073709551615", listOf(PlutusData.I(0L)))
        val maxU64Hex = maxU64Constr.encodeToByteArray().toHexString()
        assertEquals("d866821bffffffffffffffff9f00ff", maxU64Hex)
        assertEquals("d866821bffffffffffffffff8100", maxU64Constr.encodeToByteArray(indefiniteNonEmptyLists = false).toHexString())
        val decodedMaxU64 = PlutusData.decode(maxU64Hex.hexToByteArray()) as PlutusData.Constr
        assertEquals("18446744073709551615", decodedMaxU64.alternativeDecimal())
        assertEquals(maxU64Constr, decodedMaxU64)

        // Malformed Tag 102 shapes must fail cleanly across both streaming decode and fromDataItem
        for (badHex in listOf(
            "d86680", // definite 0-element outer array
            "d8668100", // definite 1-element outer array instead of [disc, fields]
            "d86683008000", // definite 3-element outer array
            "d8669fff", // indefinite 0-element outer array
            "d8669f00ff", // indefinite 1-element outer array
            "d8669f008000ff", // indefinite 3-element outer array
            "d866822080", // negative discriminator (-1)
            "d86682c2410080", // tagged bignum discriminator
            "d86682616180", // text discriminator
            "d866820000", // non-array fields
            "d8668200d87980", // tagged fields list
            "d87900", // Tag 121 wrapping integer instead of array
            "d9057980", // Tag 1401 (outside 1280..1400 range)
        )) {
            assertFailsWith<CborException>("Expected Constr decode failure for $badHex") {
                PlutusData.decode(badHex.hexToByteArray())
            }
            val parsedItem = Cbor.decodeFull(badHex.hexToByteArray(), CborDecoderConfig(validateBignumTags = false))
            assertFailsWith<CborException>("Expected Constr fromDataItem failure for $badHex") {
                PlutusData.fromDataItem(parsedItem)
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
        assertEquals(listOf(64L, 64L, 22L), rawItem150.chunkItems().map { it.byteLength })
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

        // Default encoding on newly built PlutusData emits canonical Plutus Core wire format (0x80 empty, 0x9f..0xff non-empty)
        val plutusCoreWire = golden.encodeToByteArray()
        assertContentEquals(golden.encodeToByteArray(indefiniteNonEmptyLists = true), plutusCoreWire)
        assertContentEquals(plutusCoreWire, golden.encode().toByteArray())
        assertContentEquals(plutusCoreWire, Cbor.encodeToByteArray(golden.toDataItem()))
        assertTrue(plutusCoreWire.toHexString().startsWith("d8799fd87a9f5820"))
        assertTrue(plutusCoreWire.toHexString().endsWith("d9050080ffff"))

        // Decode with KeepRaw to preserve exact Plutus Core wire bytes for script_data_hash while inspecting AST
        val keepRaw = KeepRaw.decodeFull(plutusCoreWire, CardanoEra.CONWAY) { PlutusData.fromDataItem(it, CardanoEra.CONWAY) }
        assertEquals(golden, keepRaw.value)
        assertContentEquals(plutusCoreWire, keepRaw.rawBytes())

        // Definite-list encoding remains available via explicit indefiniteNonEmptyLists = false
        val definiteWire = golden.encodeToByteArray(indefiniteNonEmptyLists = false)
        assertNotEquals(definiteWire.toHexString(), plutusCoreWire.toHexString())
        val decodedDefinite = PlutusData.decode(definiteWire, CardanoEra.CONWAY)
        assertEquals(golden, decodedDefinite)
        // Decoded definite container retains definite wire form on default re-encode, while toCanonical restores canonical wire
        assertContentEquals(definiteWire, decodedDefinite.encodeToByteArray())
        assertContentEquals(plutusCoreWire, decodedDefinite.toCanonical().encodeToByteArray())
        assertContentEquals(plutusCoreWire, decodedDefinite.encodeCanonicalToByteArray())

        // Text strings, floats, and booleans are forbidden in PlutusData
        for (invalidHex in listOf("63616263", "f5", "f6", "f93c00")) {
            assertFailsWith<CborException> {
                PlutusData.decode(invalidHex.hexToByteArray())
            }
        }
    }

    @Test
    fun `Default PlutusData encoding matches 40 canonical 0x9f_0xff Plutus Core vectors`() {
        val canonicalVectors: List<Pair<PlutusData, String>> =
            buildList {
                // 1..5: Empty and non-empty lists (nested, multi-element, mixed leaf types)
                add(PlutusData.listOf() to "80")
                add(PlutusData.listOf(PlutusData.I(0L)) to "9f00ff")
                add(PlutusData.listOf(PlutusData.I(1L), PlutusData.I(2L), PlutusData.I(3L)) to "9f010203ff")
                add(PlutusData.listOf(PlutusData.listOf(), PlutusData.listOf(PlutusData.I(1L))) to "9f809f01ffff")
                add(PlutusData.listOf(PlutusData.bytesFromHex(""), PlutusData.bytesFromHex("cafe")) to "9f4042cafeff")

                // 6..19: Compact constructors 0..6 (empty -> d87980..d87f80, non-empty -> d8799f..ff..d87f9f..ff)
                for (alt in 0L..6L) {
                    val tagHex = "d8" + (121 + alt.toInt()).toByte().toHexString()
                    add(PlutusData.constrOf(alt) to "${tagHex}80")
                    add(PlutusData.constrOf(alt, PlutusData.I(alt)) to "${tagHex}9f0${alt}ff")
                }

                // 20..31: Extended constructors 7..127 (empty -> 80, non-empty -> 9f..ff)
                for (alt in listOf(7L, 8L, 15L, 64L, 100L, 127L)) {
                    val tagHex = "d9" + "%04x".format(1280 + (alt.toInt() - 7))
                    add(PlutusData.constrOf(alt) to "${tagHex}80")
                    add(PlutusData.constrOf(alt, PlutusData.I(1L), PlutusData.constrOf(0L)) to "${tagHex}9f01d87980ff")
                }

                // 32..37: General Tag 102 constructors (>= 128 through u64 max)
                add(PlutusData.constrOf(128L) to "d86682188080")
                add(PlutusData.constrOf(128L, PlutusData.I(5L)) to "d8668218809f05ff")
                add(PlutusData.constrOf(256L, PlutusData.listOf(), PlutusData.listOf(PlutusData.I(9L))) to "d866821901009f809f09ffff")
                add(PlutusData.constrOf(Long.MAX_VALUE, PlutusData.I(-1L)) to "d866821b7fffffffffffffff9f20ff")
                add(PlutusData.constrUnsigned("18446744073709551615", emptyList()) to "d866821bffffffffffffffff80")
                add(PlutusData.constrUnsigned("18446744073709551615", listOf(PlutusData.I(7L))) to "d866821bffffffffffffffff9f07ff")

                // 38..40: Definite Maps containing canonical non-empty Lists and Constructors
                add(PlutusData.mapOf() to "a0")
                add(
                    PlutusData.mapOf(
                        PlutusData.I(0L) to PlutusData.listOf(PlutusData.I(1L), PlutusData.I(2L)),
                    ) to "a1009f0102ff",
                )
                add(
                    PlutusData.mapOf(
                        PlutusData.constrOf(0L, PlutusData.I(1L)) to PlutusData.constrOf(1L),
                        PlutusData.listOf(PlutusData.bytesFromHex("aa")) to PlutusData.I(-10L),
                    ) to "a2d8799f01ffd87a809f41aaff29",
                )
            }

        assertEquals(40, canonicalVectors.size)
        for ((index, pair) in canonicalVectors.withIndex()) {
            val (datum, expectedHex) = pair
            assertEquals(expectedHex, datum.encodeToByteArray().toHexString(), "encodeToByteArray mismatch at vector $index")
            assertEquals(expectedHex, datum.encode().toByteArray().toHexString(), "encode() mismatch at vector $index")
            assertEquals(expectedHex, Cbor.encodeToByteArray(datum.toDataItem()).toHexString(), "toDataItem() mismatch at vector $index")
            val streamedSuspend = runBlocking { CborGenerator.toByteArray { datum.writeTo(this) } }
            assertEquals(expectedHex, streamedSuspend.toHexString(), "writeTo() mismatch at vector $index")
        }
    }

    @Test
    fun `Round-trip encoding preserves 109 container wire forms while equality hash and ordering stay semantic`() {
        val wireVectors = ArrayList<String>(109)

        // 1..10: Definite vs indefinite Lists & Maps, mixed nested forms, and Tag 102 compact/indefinite pairs
        wireVectors.addAll(
            listOf(
                "80", // definite empty list
                "9fff", // indefinite empty list
                "8101", // definite 1-element list
                "9f01ff", // indefinite 1-element list
                "a0", // definite empty map
                "bfff", // indefinite empty map
                "a10001", // definite 1-entry map
                "bf0001ff", // indefinite 1-entry map
                "d8799f8101ff", // Constr 0 with indefinite fields containing definite inner list
                "d879819f01ff", // Constr 0 with definite fields containing indefinite inner list
            ),
        )

        // 11..38: Compact Constr 0..6 across 4 wire forms each (7 * 4 = 28):
        //   compact+definite-nonempty, Tag102-def-outer+def-empty, Tag102-indef-outer+def-empty, Tag102-indef-outer+def-nonempty
        for (alt in 0..6) {
            val compactTag = "d8" + (121 + alt).toByte().toHexString()
            val discHex = "0$alt"
            wireVectors.add("${compactTag}8101")
            wireVectors.add("d86682${discHex}80")
            wireVectors.add("d8669f${discHex}80ff")
            wireVectors.add("d8669f${discHex}8101ff")
        }

        // 39..78: Extended Constr (10 alternatives in 7..127 * 4 wire forms = 40):
        //   extended+definite-nonempty, Tag102-def-outer+def-empty, Tag102-indef-outer+def-empty, Tag102-indef-outer+indef-nonempty
        for (alt in listOf(7, 8, 12, 23, 24, 32, 64, 99, 126, 127)) {
            val extTag = "d9" + "%04x".format(1280 + (alt - 7))
            val discHex = if (alt < 24) "%02x".format(alt) else "18%02x".format(alt)
            wireVectors.add("${extTag}8102")
            wireVectors.add("d86682${discHex}80")
            wireVectors.add("d8669f${discHex}80ff")
            wireVectors.add("d8669f${discHex}9f02ffff")
        }

        // 79..102: General Tag 102 Constr (>= 128) across 6 discriminators * 4 outer/inner combinations (24)
        for (discHex in listOf("1880", "18ff", "190100", "190579", "1a00010000", "1bffffffffffffffff")) {
            wireVectors.add("d86682${discHex}9fff") // def outer + indef empty fields
            wireVectors.add("d86682${discHex}8101") // def outer + def non-empty fields
            wireVectors.add("d8669f${discHex}80ff") // indef outer + def empty fields
            wireVectors.add("d8669f${discHex}8101ff") // indef outer + def non-empty fields
        }

        // 103..109: Deeply mixed nested Map / List / Constr wire combinations (7)
        wireVectors.addAll(
            listOf(
                "bf81009fffff", // indef map { [0]: [_ ] }
                "a19fffbf0102ff", // def map { [_ ]: {_ 1: 2} }
                "9fbf008101ffd86682009fffff", // indef list [ {_ 0: [1]}, 102([0, [_ ]]) ]
                "82bf0001ffd8669f018102ff", // def list [ {_ 0: 1}, 102([_ 1, [2]]) ]
                "d8669f00bf018102ffff", // fails if fields is map -> keep valid: 102([_ 0, [ {_ 1: [2]} ]]) -> d8669f0081bf018102ffff
            ).dropLast(1) +
                listOf(
                    "d8669f0081bf018102ffff", // 102([_ 0, [ {_ 1: [2]} ]])
                    "bf008101009f02ffff", // indef map with duplicate key 0 and mixed list values
                    "d90500829fffbf0380ff", // extended Constr 7 with definite fields [ [_ ], {_ 3: []} ]
                ),
        )

        assertEquals(109, wireVectors.size)
        val itemDecoderConfig =
            CborDecoderConfig(
                duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL,
                validateBignumTags = false,
            )
        val itemEncoderConfig = CborEncoderConfig(allowDuplicateMapKeys = true)

        for ((index, hex) in wireVectors.withIndex()) {
            val raw = hex.hexToByteArray()

            // 1. Direct blocking decode -> encodeToByteArray & encode()
            val decoded = PlutusData.decode(raw)
            assertEquals(hex, decoded.encodeToByteArray().toHexString(), "encodeToByteArray wire mismatch at $index ($hex)")
            assertEquals(hex, decoded.encode().toByteArray().toHexString(), "encode() wire mismatch at $index ($hex)")

            // 2. Suspend streaming readFrom -> writeTo
            val suspendRoundTrip =
                runBlocking {
                    val parser = CborParser.fromBytes(raw, config = itemDecoderConfig)
                    val ast = PlutusData.readFrom(parser)
                    CborGenerator.toByteArray(config = itemEncoderConfig) { ast.writeTo(this) }
                }
            assertEquals(hex, suspendRoundTrip.toHexString(), "readFrom/writeTo wire mismatch at $index ($hex)")

            // 3. CborDataItem tree fromDataItem -> toDataItem
            val treeAst = PlutusData.fromDataItem(Cbor.decodeFull(raw, itemDecoderConfig))
            val treeRoundTrip = CborGenerator.toByteArray(config = itemEncoderConfig) { treeAst.writeToBlocking(this) }
            assertEquals(hex, treeRoundTrip.toHexString(), "fromDataItem wire mismatch at $index ($hex)")
            assertEquals(
                hex,
                Cbor.encodeToByteArray(treeAst.toDataItem(), itemEncoderConfig).toHexString(),
                "toDataItem wire mismatch at $index ($hex)",
            )

            // 4. Semantic equality, hashCode, and compareTo ignore wire-encoding flags
            val canonical = decoded.toCanonical()
            assertEquals(canonical, decoded, "Semantic equals must ignore wire flags at $index ($hex)")
            assertEquals(canonical.hashCode(), decoded.hashCode(), "Semantic hashCode must ignore wire flags at $index ($hex)")
            assertEquals(0, decoded.compareTo(canonical), "Semantic compareTo must ignore wire flags at $index ($hex)")
            assertContentEquals(canonical.encodeToByteArray(), decoded.encodeCanonicalToByteArray())
        }
    }

    @Test
    fun `Indefinite Tag 102 and Conway bounded_bytes bignums decode across all eras and ledger models`() {
        val vectors: List<Pair<String, PlutusData>> =
            listOf(
                "d8669f0080ff" to PlutusData.constrOf(0L),
                "d8669f18808101ff" to PlutusData.constrOf(128L, PlutusData.I(1L)),
                "c240" to PlutusData.I(0L),
                "c24100" to PlutusData.I(0L),
                "c34100" to PlutusData.I(-1L),
                "c24101" to PlutusData.I(1L),
                "c249000000000000000001" to PlutusData.I(1L),
                "c25f41014102ff" to PlutusData.I(0x0102L),
                "c35f41014102ff" to PlutusData.I(-0x0103L),
            )

        for ((hex, expected) in vectors) {
            val raw = hex.hexToByteArray()

            // 1. PlutusData.decode and CardanoCbor.decodePlutusData across Plutus-supporting eras (and rejected pre-Alonzo)
            for (era in CardanoEra.entries) {
                if (era.supportsPlutus) {
                    assertEquals(expected, PlutusData.decode(raw, era), "PlutusData.decode failed for $hex in $era")
                    assertEquals(expected, CardanoCbor(era).decodePlutusData(raw), "CardanoCbor.decodePlutusData failed for $hex in $era")
                } else {
                    assertFailsWith<CborException>("Expected pre-Alonzo PlutusData.decode rejection in $era") {
                        PlutusData.decode(raw, era)
                    }
                    assertFailsWith<CborException>("Expected pre-Alonzo CardanoCbor.decodePlutusData rejection in $era") {
                        CardanoCbor(era).decodePlutusData(raw)
                    }
                }
            }

            // 2. DatumOption.Inline ([1, #6.24(h'<raw>')]) in Babbage, Conway, and Dijkstra
            val inlineOptionItem =
                CborArray(
                    mutableListOf(
                        CborInteger(1L),
                        KeepRaw.encodeTag24(raw),
                    ),
                )
            val inlineOptionWire = Cbor.encodeToByteArray(inlineOptionItem)
            for (era in listOf(CardanoEra.BABBAGE, CardanoEra.CONWAY, CardanoEra.DIJKSTRA)) {
                val decodedOpt = DatumOption.fromDataItem(Cbor.decodeFull(inlineOptionWire, era.decoderConfig), era) as DatumOption.Inline
                assertEquals(expected, decodedOpt.data.value, "DatumOption.Inline failed for $hex in $era")
                assertContentEquals(raw, decodedOpt.data.rawBytes())
            }

            // 3. CardanoRedeemer and CardanoWitnessSet across Alonzo, Babbage, Conway, and Dijkstra
            val flatRedeemerArray =
                CborArray(
                    mutableListOf(
                        CborArray(
                            mutableListOf(
                                Cbor.decodeFull("00".hexToByteArray()),
                                CborInteger(0L),
                                Cbor.decodeFull(raw, CardanoEra.CONWAY.decoderConfig),
                                CborArray(mutableListOf(CborInteger(100L), CborInteger(200L))),
                            ),
                        ),
                    ),
                )
            for (era in listOf(CardanoEra.ALONZO, CardanoEra.BABBAGE, CardanoEra.CONWAY)) {
                val redeemers = CardanoRedeemer.decodeRedeemers(flatRedeemerArray, era)
                assertEquals(expected, redeemers.single().data, "Flat CardanoRedeemer failed for $hex in $era")
            }

            val mapRedeemers =
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborArray(mutableListOf(CborInteger(0L), CborInteger(0L))) to
                            CborArray(
                                mutableListOf(
                                    Cbor.decodeFull(raw, CardanoEra.DIJKSTRA.decoderConfig),
                                    CborArray(mutableListOf(CborInteger(100L), CborInteger(200L))),
                                ),
                            ),
                    ),
                )
            for (era in listOf(CardanoEra.CONWAY, CardanoEra.DIJKSTRA)) {
                val redeemers = CardanoRedeemer.decodeRedeemers(mapRedeemers, era)
                assertEquals(expected, redeemers.single().data, "Map CardanoRedeemer failed for $hex in $era")

                val witnessSetWire =
                    Cbor.encodeToByteArray(
                        CborMap(
                            linkedMapOf<CborDataItem, CborDataItem>(
                                CborInteger(4L) to
                                    CborArray(
                                        mutableListOf(Cbor.decodeFull(raw, era.decoderConfig)),
                                        tag = CborTag(CborSet.SET_TAG),
                                    ),
                                CborInteger(5L) to mapRedeemers,
                            ),
                        ),
                    )
                val ws = CardanoWitnessSet.decode(witnessSetWire, era)
                assertEquals(expected, ws.plutusData!!.toList().single(), "CardanoWitnessSet plutusData failed for $hex in $era")
                assertEquals(expected, ws.redeemers.single().data, "CardanoWitnessSet redeemers failed for $hex in $era")
            }

            // 4. Full DijkstraTransaction with inline datum, witness datum, and guarding redeemer
            val dijkstraBody =
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(0L) to
                            CborArray(
                                mutableListOf(CardanoTxInput(ByteArray(32), 0L).toDataItem()),
                                tag = CborTag(CborSet.SET_TAG),
                            ),
                        CborInteger(1L) to
                            CborArray(
                                mutableListOf(
                                    CborMap(
                                        linkedMapOf<CborDataItem, CborDataItem>(
                                            CborInteger(0L) to CborByteString(ByteArray(29).apply { this[0] = 0x60.toByte() }),
                                            CborInteger(1L) to CborInteger(2_000_000L),
                                            CborInteger(2L) to inlineOptionItem,
                                        ),
                                    ),
                                ),
                            ),
                        CborInteger(2L) to CborInteger(200_000L),
                    ),
                )
            val dijkstraWitness =
                CborMap(
                    linkedMapOf<CborDataItem, CborDataItem>(
                        CborInteger(4L) to
                            CborArray(
                                mutableListOf(Cbor.decodeFull(raw, CardanoEra.DIJKSTRA.decoderConfig)),
                                tag = CborTag(CborSet.SET_TAG),
                            ),
                        CborInteger(5L) to mapRedeemers,
                    ),
                )
            val dijkstraTxBytes =
                Cbor.encodeToByteArray(
                    CborArray(
                        mutableListOf(
                            dijkstraBody,
                            dijkstraWitness,
                            CborSimpleValue(true),
                            CborSimpleValue(CborSimpleValueType.NULL),
                        ),
                    ),
                )
            val decodedTx = DijkstraTransaction.decodeMempoolTransaction(dijkstraTxBytes).value
            val inlineDatum = (decodedTx.body.value.outputs.single().datumOption as DatumOption.Inline).data.value
            assertEquals(expected, inlineDatum, "DijkstraTransaction inline datum failed for $hex")
            assertEquals(expected, decodedTx.witnessSet.plutusData!!.toList().single(), "DijkstraTransaction witness datum failed for $hex")
            assertEquals(expected, decodedTx.witnessSet.redeemers.single().data, "DijkstraTransaction redeemer failed for $hex")
        }
    }

    @Test
    fun `fromDataItem preserves cursor-advanced CborByteString bytes and enforces 64-byte limit on shifted cursors and chunkWriterFlow`() {
        // 1. Cursor-advanced valid 32-byte CborByteString preserves all 32 bytes without truncation
        val full32 = ByteArray(32) { (it + 1).toByte() }
        val shiftedValid = CborByteString(full32)
        shiftedValid.longByteBuffer.position(20L)
        assertEquals(12L, shiftedValid.longByteBuffer.remaining())
        val decodedBytes = PlutusData.fromDataItem(shiftedValid) as PlutusData.Bytes
        assertContentEquals(full32, decodedBytes.toByteArray())

        // 2. Cursor-advanced 65-byte definite CborByteString (untagged and Tag 2 bignum) still rejects > 64 bytes
        val over64 = ByteArray(65) { 0x11 }
        val shiftedInvalidBytes = CborByteString(over64)
        shiftedInvalidBytes.longByteBuffer.position(60L)
        assertEquals(5L, shiftedInvalidBytes.longByteBuffer.remaining())
        assertFailsWith<CborException> {
            PlutusData.fromDataItem(shiftedInvalidBytes)
        }

        val shiftedInvalidBignum = CborByteString(over64, tag = CborTag(CborBignum.UNSIGNED_TAG))
        shiftedInvalidBignum.longByteBuffer.position(64L)
        assertEquals(1L, shiftedInvalidBignum.longByteBuffer.remaining())
        assertFailsWith<CborException> {
            PlutusData.fromDataItem(shiftedInvalidBignum)
        }

        // 3. Streaming chunkWriterFlow with <= 64-byte chunks succeeds and concatenates full bytes
        val chunkA = ByteArray(64) { (0x20 + (it % 16)).toByte() }
        val chunkB = byteArrayOf(0x7a, 0x7b, 0x7c)
        val validFlowByteString =
            CborByteString(
                chunked = true,
                chunkWriterFlow = flowOf(CborByteString(chunkA), CborByteString(chunkB)),
            )
        val fromFlow = PlutusData.fromDataItem(validFlowByteString) as PlutusData.Bytes
        assertContentEquals(chunkA + chunkB, fromFlow.toByteArray())

        // 4. Streaming chunkWriterFlow with a 65-byte chunk (even with shifted cursor) throws CborException
        val badChunk = CborByteString(ByteArray(65) { 0x33 }).also { it.longByteBuffer.position(50L) }
        val invalidFlowByteString =
            CborByteString(
                chunked = true,
                chunkWriterFlow = flowOf(CborByteString(byteArrayOf(1, 2)), badChunk),
            )
        assertFailsWith<CborException> {
            PlutusData.fromDataItem(invalidFlowByteString)
        }

        val invalidFlowBignum =
            CborByteString(
                tag = CborTag(CborBignum.UNSIGNED_TAG),
                chunked = true,
                chunkWriterFlow = flowOf(CborByteString(ByteArray(65) { 0x01 })),
            )
        assertFailsWith<CborException> {
            PlutusData.fromDataItem(invalidFlowBignum)
        }
    }

    @Test
    fun `Iterative traversals handle Constr List and Map trees at depth 5000 without StackOverflowError`() {
        val depth = 5_000
        // Each PlutusData.Constr level encodes as a CBOR tag + 1 (or 2 for Tag 102) CBOR arrays
        val deepDecoderConfig =
            CborDecoderConfig(
                duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL,
                validateBignumTags = false,
                streamConstraints = CborStreamConstraints(maxNestingDepth = depth * 2 + 200),
            )

        fun buildDeepConstr(leafValue: Long): PlutusData {
            var node: PlutusData = PlutusData.I(leafValue)
            for (i in 0 until depth) {
                node = PlutusData.Constr((i % 130).toLong(), listOf(node))
            }
            return node
        }

        fun buildDeepList(leafValue: Long): PlutusData {
            var node: PlutusData = PlutusData.I(leafValue)
            repeat(depth) {
                node = PlutusData.List(listOf(node))
            }
            return node
        }

        fun buildDeepMap(leafValue: Long): PlutusData {
            var node: PlutusData = PlutusData.I(leafValue)
            for (i in 0 until depth) {
                node = PlutusData.Map(listOf(PlutusData.I(i.toLong()) to node))
            }
            return node
        }

        for ((kind, pair) in listOf(
            "Constr" to (buildDeepConstr(1L) to buildDeepConstr(2L)),
            "List" to (buildDeepList(1L) to buildDeepList(2L)),
            "Map" to (buildDeepMap(1L) to buildDeepMap(2L)),
        )) {
            val (treeA, treeB) = pair
            val treeACopy =
                when (kind) {
                    "Constr" -> buildDeepConstr(1L)
                    "List" -> buildDeepList(1L)
                    else -> buildDeepMap(1L)
                }
            assertNotSame(treeA, treeACopy)

            // equals, hashCode, compareTo, toString, toCanonical
            assertEquals(treeA, treeACopy, "Deep $kind equals failed")
            assertNotEquals(treeA, treeB, "Deep $kind inequality failed")
            assertEquals(treeA.hashCode(), treeACopy.hashCode(), "Deep $kind hashCode failed")
            assertTrue(treeA < treeB, "Deep $kind compareTo failed")
            assertTrue(treeB > treeA, "Deep $kind reverse compareTo failed")
            assertEquals(0, treeA.compareTo(treeACopy), "Deep $kind equal compareTo failed")
            assertTrue(treeA.toString().isNotEmpty(), "Deep $kind toString failed")
            assertEquals(treeA, treeA.toCanonical(), "Deep $kind toCanonical failed")

            // toDataItem & fromDataItem
            val dataItem = treeA.toDataItem()
            val fromItem = PlutusData.fromDataItem(dataItem)
            assertEquals(treeA, fromItem, "Deep $kind fromDataItem/toDataItem failed")

            // encodeToByteArray & decode
            val cborBytes = treeA.encodeToByteArray()
            val decodedCbor = PlutusData.decode(cborBytes, deepDecoderConfig)
            assertEquals(treeA, decodedCbor, "Deep $kind CBOR round-trip failed")

            // toJson & fromJson
            val json = treeA.toJson()
            val decodedJson = PlutusData.fromJson(json)
            assertEquals(treeA, decodedJson, "Deep $kind JSON round-trip failed")
        }
    }

    @Test
    fun `Comparable orders Constr lt Map lt List lt Int lt Bytes with unsigned u64 alternatives and unsigned bytes`() {
        val orderedSamples =
            listOf(
                PlutusData.constrOf(0L),
                PlutusData.constrOf(0L, PlutusData.I(1L)),
                PlutusData.constrOf(0L, PlutusData.I(2L)),
                PlutusData.constrOf(0L, PlutusData.I(2L), PlutusData.I(0L)),
                PlutusData.constrOf(6L),
                PlutusData.constrOf(7L),
                PlutusData.constrOf(127L),
                PlutusData.constrOf(128L),
                PlutusData.constrOf(Long.MAX_VALUE),
                PlutusData.constrUnsigned("9223372036854775808", emptyList()), // 2^63 (negative signed Long bits)
                PlutusData.constrUnsigned("18446744073709551615", emptyList()), // 2^64 - 1
                PlutusData.mapOf(),
                PlutusData.mapOf(PlutusData.I(0L) to PlutusData.I(1L)),
                PlutusData.mapOf(PlutusData.I(0L) to PlutusData.I(2L)),
                PlutusData.mapOf(PlutusData.I(0L) to PlutusData.I(2L), PlutusData.I(1L) to PlutusData.I(0L)),
                PlutusData.mapOf(PlutusData.I(1L) to PlutusData.I(0L)),
                PlutusData.listOf(),
                PlutusData.listOf(PlutusData.I(0L)),
                PlutusData.listOf(PlutusData.I(0L), PlutusData.I(1L)),
                PlutusData.listOf(PlutusData.I(1L)),
                PlutusData.I(BigInteger.ONE.shiftLeft(100).negate()),
                PlutusData.I(-1L),
                PlutusData.I(0L),
                PlutusData.I(1L),
                PlutusData.I(BigInteger.ONE.shiftLeft(100)),
                PlutusData.bytesFromHex(""),
                PlutusData.bytesFromHex("00"),
                PlutusData.bytesFromHex("0100"),
                PlutusData.bytesFromHex("02"),
                PlutusData.bytesFromHex("7f"),
                PlutusData.bytesFromHex("80"), // unsigned 0x80 > 0x7f
                PlutusData.bytesFromHex("ff"),
            )

        for (i in orderedSamples.indices) {
            assertEquals(0, orderedSamples[i].compareTo(orderedSamples[i]))
            for (j in i + 1 until orderedSamples.size) {
                assertTrue(
                    orderedSamples[i] < orderedSamples[j],
                    "Expected [$i]=${orderedSamples[i]} < [$j]=${orderedSamples[j]}",
                )
                assertTrue(
                    orderedSamples[j] > orderedSamples[i],
                    "Expected [$j]=${orderedSamples[j]} > [$i]=${orderedSamples[i]}",
                )
            }
        }
        assertEquals(orderedSamples, orderedSamples.reversed().sorted())
    }

    @Test
    fun `Detailed JSON codecs round-trip all variants key orders pretty output duplicate map keys and reject invalid inputs`() {
        val bigPos = BigInteger("340282366920938463463374607431768211456789")
        val bigNeg = bigPos.negate()
        val complex =
            PlutusData.constrUnsigned(
                "18446744073709551615",
                listOf(
                    PlutusData.constrOf(0L),
                    PlutusData.Map(
                        listOf(
                            PlutusData.I(1L) to PlutusData.bytesFromHex("deadbeef"),
                            PlutusData.I(1L) to PlutusData.bytesFromHex(""),
                        ),
                    ),
                    PlutusData.listOf(PlutusData.I(bigPos), PlutusData.I(bigNeg), PlutusData.listOf()),
                ),
            )

        val compactJson = complex.toJson()
        val prettyJson = complex.toJson(pretty = true)
        assertTrue('\n' !in compactJson)
        assertTrue('\n' in prettyJson)
        assertEquals(complex, PlutusData.fromJson(compactJson))
        assertEquals(complex, PlutusData.fromJson(prettyJson))

        // Reversed key order in Constr ("fields" before "constructor") and Map entry ("v" before "k"), plus uppercase & escaped hex
        val alternateOrderJson =
            """
            {
              "fields": [
                {
                  "map": [
                    { "v": { "bytes": "CAFE\u0062\u0061" }, "k": { "int": -0 } }
                  ]
                },
                { "fields": [], "constructor": 7 }
              ],
              "constructor": 128
            }
            """.trimIndent()
        val expectedAlt =
            PlutusData.constrOf(
                128L,
                PlutusData.mapOf(PlutusData.I(0L) to PlutusData.bytesFromHex("cafeba")),
                PlutusData.constrOf(7L),
            )
        assertEquals(expectedAlt, PlutusData.fromJson(alternateOrderJson))
        // Freshly parsed JSON nodes use canonical Plutus Core wire defaults
        assertEquals("d8668218809fa10043cafebad9050080ff", PlutusData.fromJson(alternateOrderJson).encodeToByteArray().toHexString())

        // maxNestingDepth enforcement
        assertEquals(PlutusData.I(5L), PlutusData.fromJson("""{"int":5}""", maxNestingDepth = 0))
        assertFailsWith<CborException> {
            PlutusData.fromJson("""{"list":[{"int":5}]}""", maxNestingDepth = 0)
        }
        assertEquals(PlutusData.listOf(PlutusData.I(5L)), PlutusData.fromJson("""{"list":[{"int":5}]}""", maxNestingDepth = 1))
        assertFailsWith<CborException> {
            PlutusData.fromJson("""{"list":[{"list":[]}]}""", maxNestingDepth = 1)
        }

        // Invalid detailed-schema JSON inputs must fail with CborException
        for (badJson in listOf(
            "",
            "{}",
            "[]",
            "null",
            """{"unknown":1}""",
            """{"int":"42"}""",
            """{"int":1.5}""",
            """{"int":1e3}""",
            """{"int":01}""",
            """{"int":+1}""",
            """{"int":1,"extra":2}""",
            """{"bytes":"abc"}""", // odd hex length
            """{"bytes":"zzzz"}""", // invalid hex chars
            """{"bytes":123}""",
            """{"constructor":-1,"fields":[]}""",
            """{"constructor":18446744073709551616,"fields":[]}""", // 2^64 overflow
            """{"constructor":0}""", // missing fields
            """{"fields":[]}""", // missing constructor
            """{"constructor":0,"fields":[],"extra":1}""",
            """{"map":[{"k":{"int":1}}]}""", // missing v
            """{"map":[{"k":{"int":1},"k":{"int":2}}]}""", // duplicate k
            """{"map":[{"k":{"int":1},"v":{"int":2},"extra":3}]}""",
            """{"list":[{"int":1},]}""", // trailing comma
            """{"int":1} {"int":2}""", // trailing value
        )) {
            assertFailsWith<CborException>("Expected JSON failure for: $badJson") {
                PlutusData.fromJson(badJson)
            }
        }
    }
}
