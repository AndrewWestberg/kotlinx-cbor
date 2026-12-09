package technology.westberg.kotlinx.cbor.cardano.dsl

import org.junit.jupiter.api.Test
import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.cardano.CardanoCbor
import technology.westberg.kotlinx.cbor.cardano.CardanoEra
import technology.westberg.kotlinx.cbor.cardano.PlutusData
import technology.westberg.kotlinx.cbor.cardano.ledger.AccountBalanceInterval
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoCredential
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoNativeScript
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoTxBody
import technology.westberg.kotlinx.cbor.cardano.ledger.DatumOption
import technology.westberg.kotlinx.cbor.dsl.cborArray
import technology.westberg.kotlinx.cbor.dsl.cborMap
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborTag
import java.math.BigInteger
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CardanoDslTest {
    private val sampleTxHashHex = "11".repeat(32)
    private val secondTxHashHex = "22".repeat(32)
    private val sampleKeyHashHex = "aa".repeat(28)
    private val sampleScriptHashHex = "bb".repeat(28)
    private val sampleAddressHex = "00" + "cc".repeat(56)
    private val sampleDatumHashHex = "dd".repeat(32)
    private val sampleScriptDataHashHex = "ee".repeat(32)
    private val sampleRewardAccountHex = "e0" + "ab".repeat(28)

    @Test
    fun `plutusData DSL round-trips constructors over 64-byte chunked bytes duplicate map keys and bignums`() {
        val longPayload = ByteArray(150) { idx -> (idx and 0xff).toByte() }
        val bigInt = BigInteger.ONE.shiftLeft(96).subtract(BigInteger.valueOf(13L))
        val sharedLeaf = PlutusData.Int(777L)

        val built =
            plutusData {
                constr(0L) {
                    int(42)
                    int(-99L)
                    int(bigInt)
                    bytes(longPayload)
                    bytes("hello-plutus")
                    hexBytes("deadbeef")
                    add(sharedLeaf)
                    add(sharedLeaf)
                    constr(9L) {
                        bytes("utf8-via-bytes")
                        bytes(byteArrayOf(1, 2, 3))
                        int(BigInteger.valueOf(12345L))
                    }
                    constr(200uL) {
                        int(1)
                    }
                    constr(ULong.MAX_VALUE) {
                        int(2)
                    }
                    list {
                        int(10)
                        int(20)
                    }
                    map {
                        put(PlutusData.Bytes("dup".encodeToByteArray()), PlutusData.Int(1L))
                        entry({ bytes("dup") }, { int(2) })
                        entry({ constr(1L) { int(5) } }, { list { hexBytes("cafe") } })
                    }
                }
            }

        // Non-canonical encoding preserves duplicate Plutus map keys and insertion order
        val nonCanonicalBytes = built.encodeToByteArray(canonical = false)
        val decodedNonCanonical = CardanoCbor.DIJKSTRA.decodePlutusData(nonCanonicalBytes)
        assertEquals(built, decodedNonCanonical)

        val rootConstr = assertIs<PlutusData.Constr>(decodedNonCanonical)
        assertEquals(0L, rootConstr.alternative)
        assertEquals(13, rootConstr.fields.size)
        assertContentEquals(longPayload, (rootConstr.fields[3] as PlutusData.Bytes).toByteArray())
        // Verify >64-byte PlutusData.Bytes encoded as chunked indefinite-length byte string on wire
        val chunkedOnlyBytes = plutusData { bytes(longPayload) }.encodeToByteArray(canonical = true)
        assertEquals(0x5f.toByte(), chunkedOnlyBytes.first())
        assertEquals(0xff.toByte(), chunkedOnlyBytes.last())

        // Verify sharedLeaf added twice via unaryPlus while +int(-99L) was deduplicated to 1 entry
        assertEquals(sharedLeaf, rootConstr.fields[6])
        assertEquals(sharedLeaf, rootConstr.fields[7])
        assertEquals(ULong.MAX_VALUE, (rootConstr.fields[10] as PlutusData.Constr).ulongAlternative)

        val decodedMap = assertIs<PlutusData.Map>(rootConstr.fields[12])
        assertEquals(3, decodedMap.entries.size)
        assertEquals(PlutusData.Int(1L), decodedMap.entries[0].second)
        assertEquals(PlutusData.Int(2L), decodedMap.entries[1].second)

        // Canonical Plutus Core encoding uses indefinite 0x9f for non-empty lists, 0x80 for empty lists,
        // and preserves PlutusData.Map association-list entry order
        val nonEmptyListBytes =
            plutusData {
                list {
                    int(10)
                    int(20)
                }
            }.encodeToByteArray(canonical = true)
        assertEquals(0x9f.toByte(), nonEmptyListBytes.first())
        assertEquals(0xff.toByte(), nonEmptyListBytes.last())
        val definiteListBytes =
            plutusData {
                list {
                    int(10)
                    int(20)
                }
            }.encodeToByteArray(canonical = false)
        assertEquals(0x82.toByte(), definiteListBytes.first())
        assertContentEquals(byteArrayOf(0x80.toByte()), plutusData { list {} }.encodeToByteArray(canonical = true))

        val orderedDatum =
            plutusData {
                map {
                    entry({ bytes("zzzz") }, { int(1) })
                    entry({ bytes("a") }, { int(2) })
                }
            }
        val canonicalBytes = orderedDatum.encodeToByteArray(canonical = true)
        val decodedCanonical = assertIs<PlutusData.Map>(CardanoCbor.CONWAY.decodePlutusData(canonicalBytes))
        assertEquals(PlutusData.Bytes("zzzz".encodeToByteArray()), decodedCanonical.entries[0].first)
        assertEquals(PlutusData.Bytes("a".encodeToByteArray()), decodedCanonical.entries[1].first)
    }

    @Test
    fun `nativeScript DSL round-trips Allegra through Dijkstra variants including requireGuard`() {
        val preBuiltLeaf = CardanoNativeScript.PubKey(ByteArray(28) { 0x55 })
        val conwayScript =
            nativeScript {
                allOf {
                    sig(sampleKeyHashHex)
                    anyOf {
                        add(preBuiltLeaf)
                        nOfK(1) {
                            sig(ByteArray(28) { 0x33 })
                            invalidBefore(100_000uL)
                        }
                    }
                    invalidHereafter(500_000L)
                }
            }

        val conwayItem = conwayScript.toDataItem()
        assertEquals(conwayScript, CardanoNativeScript.fromDataItem(conwayItem, CardanoEra.CONWAY))

        val dijkstraScript =
            nativeScript {
                allOf {
                    requireGuard(CardanoCredential.KeyHash(ByteArray(28) { 0x12 }))
                    requireKeyGuard(sampleKeyHashHex)
                    requireScriptGuard(sampleScriptHashHex)
                }
            }
        val dijkstraItem = dijkstraScript.toDataItem()
        assertEquals(dijkstraScript, CardanoNativeScript.fromDataItem(dijkstraItem, CardanoEra.DIJKSTRA))
        assertFailsWith<CborException> {
            CardanoNativeScript.fromDataItem(dijkstraItem, CardanoEra.CONWAY)
        }
    }

    @Test
    fun `cardanoTxBody DSL round-trips Conway transaction body with outputs datums scriptRef and multiAsset`() {
        val refScriptAst =
            cborArray {
                add(0)
                add(nativeScript { sig(sampleKeyHashHex) }.toDataItem())
            }

        val txBody =
            cardanoTxBody(CardanoEra.CONWAY) {
                inputs {
                    input(sampleTxHashHex, 0u)
                    input(secondTxHashHex, 2L)
                }
                output(sampleAddressHex, 5_000_000uL) {
                    inlineDatum {
                        constr(0L) {
                            int(123)
                            hexBytes("cafe")
                        }
                    }
                    scriptRef { refScriptAst }
                    multiAsset {
                        policy(sampleScriptHashHex) {
                            asset("HOSKY", 1_000_000uL)
                            hexAsset("deadbeef", 42L)
                        }
                    }
                }
                output(sampleAddressHex, 2_000_000L) {
                    datumHash(sampleDatumHashHex)
                }
                fee(200_000uL)
                ttl(99_000_000uL)
                validityIntervalStart(98_000_000L)
                scriptDataHash(sampleScriptDataHashHex)
                collateralInputs {
                    input(sampleTxHashHex, 1u)
                }
                referenceInputs {
                    input(secondTxHashHex, 3uL)
                }
                requiredSigners {
                    signer(sampleKeyHashHex)
                }
                currentTreasuryValue(50_000_000_000L)
                treasuryDonation(1_000_000uL)
                governanceThreshold(2L, 3L)
                rawField(15L, CborInteger(1L))
            }

        assertTrue(txBody.inputs.hasTag258)
        val encoded = txBody.encodeToByteArray()
        val decodedKeepRaw = CardanoTxBody.decodeKeepRaw(encoded, CardanoEra.CONWAY)
        assertContentEquals(encoded, decodedKeepRaw.rawBytes())

        val decoded = decodedKeepRaw.value
        assertEquals(2, decoded.inputs.size)
        assertTrue(decoded.inputs.hasTag258)
        assertEquals(2, decoded.outputs.size)
        assertEquals(200_000uL, decoded.feeU64)
        assertEquals(99_000_000uL, decoded.ttlU64)
        assertEquals(98_000_000uL, decoded.validityIntervalStartU64)
        assertContentEquals(
            ByteArray(32) { 0xee.toByte() },
            decoded.scriptDataHash(),
        )
        assertEquals(1, decoded.collateralInputs?.size)
        assertEquals(1, decoded.referenceInputs?.size)
        assertEquals(setOf(sampleKeyHashHex), decoded.requiredSigners?.toSet())
        assertEquals(50_000_000_000uL, decoded.currentTreasuryValueU64)
        assertEquals(1_000_000uL, decoded.treasuryDonationU64)
        assertEquals(unitInterval(2L, 3L), decoded.governanceThreshold)
        assertEquals(CborInteger(1L), decoded.rawFields[15L])

        val out0 = decoded.outputs[0]
        val inline = assertIs<DatumOption.Inline>(out0.datumOption)
        assertEquals(
            plutusData {
                constr(0L) {
                    int(123)
                    hexBytes("cafe")
                }
            },
            inline.data.value,
        )
        assertEquals(refScriptAst, out0.scriptRef?.value)
        assertNotNull(out0.multiAsset)

        val out1 = decoded.outputs[1]
        val hashOpt = assertIs<DatumOption.Hash>(out1.datumOption)
        assertContentEquals(ByteArray(32) { 0xdd.toByte() }, hashOpt.hash())
    }

    @Test
    fun `cardanoTxBody DSL round-trips Dijkstra transaction body with guards subTransactions and balance intervals`() {
        // Minimal Dijkstra sub_transaction = [ sub_tx_body, witness_set, auxiliary_data / nil ]
        val subTxBytes =
            CardanoCbor.DIJKSTRA.encodeToByteArray(
                cborArray {
                    add(
                        cborMap(canonical = false) {
                            putArray(0L, tag = CborTag(258L)) {
                                array {
                                    bytes(ByteArray(32) { 0x44 })
                                    int(0)
                                }
                            }
                            putArray(1L) {}
                        },
                    )
                    add(cborMap(canonical = false) {})
                    addNull()
                },
            )

        val secondRewardHex = "e0" + "cd".repeat(28)
        val dijkstraBody =
            cardanoTxBody(CardanoEra.DIJKSTRA) {
                // Dijkstra permits empty top-level inputs when subTransactions are present
                output(sampleAddressHex, 3_000_000uL)
                fee(150_000uL)
                guards {
                    keyHash(sampleKeyHashHex)
                    scriptHash(sampleScriptHashHex)
                }
                subTransactions {
                    subTransaction(subTxBytes)
                }
                requiredTopLevelGuards {
                    keyHash(sampleKeyHashHex)
                    guard(CardanoCredential.ScriptHash(ByteArray(28) { 0xbb.toByte() })) {
                        constr(0L) { int(7) }
                    }
                }
                directDeposits {
                    deposit(sampleRewardAccountHex, 5_000_000L)
                }
                accountBalanceIntervals {
                    bothBounds(sampleRewardAccountHex, 1_000_000L, 10_000_000L)
                    exact(secondRewardHex, 2_500_000L)
                }
                startingAccountBalanceIntervals {
                    lowerBound(sampleRewardAccountHex, 500_000L)
                    upperBound(secondRewardHex, 9_000_000L)
                }
            }

        assertTrue(dijkstraBody.inputs.isEmpty())
        val wire = dijkstraBody.encodeToByteArray()
        val decoded = CardanoTxBody.decodeKeepRaw(wire, CardanoEra.DIJKSTRA).value

        assertTrue(decoded.inputs.isEmpty())
        assertEquals(2, decoded.guards?.size)
        assertEquals(1, decoded.subTransactions?.size)
        assertEquals(2, decoded.requiredTopLevelGuards?.size)
        assertNull(decoded.requiredTopLevelGuards?.get(CardanoCredential.KeyHash(ByteArray(28) { 0xaa.toByte() })))
        assertEquals(
            plutusData { constr(0L) { int(7) } },
            decoded.requiredTopLevelGuards?.get(CardanoCredential.ScriptHash(ByteArray(28) { 0xbb.toByte() })),
        )
        assertEquals(BigInteger.valueOf(5_000_000L), decoded.directDeposits?.get(sampleRewardAccountHex))
        assertEquals(
            AccountBalanceInterval.BothBounds(1_000_000L, 10_000_000L),
            decoded.accountBalanceIntervals?.get(sampleRewardAccountHex),
        )
        assertEquals(
            AccountBalanceInterval.Exact(2_500_000L),
            decoded.accountBalanceIntervals?.get(secondRewardHex),
        )
        assertEquals(
            AccountBalanceInterval.LowerBound(500_000L),
            decoded.startingAccountBalanceIntervals?.get(sampleRewardAccountHex),
        )
        assertEquals(
            AccountBalanceInterval.UpperBound(9_000_000L),
            decoded.startingAccountBalanceIntervals?.get(secondRewardHex),
        )

        // Conway must reject empty inputs and Dijkstra-only builders
        assertFailsWith<CborException> {
            cardanoTxBody(CardanoEra.CONWAY) {
                output(sampleAddressHex, 1_000_000uL)
                fee(100_000uL)
            }
        }
        assertFailsWith<CborException> {
            cardanoTxBody(CardanoEra.CONWAY) {
                inputs { input(sampleTxHashHex, 0u) }
                guards { keyHash(sampleKeyHashHex) }
            }
        }
    }

    @Test
    fun `wrapper helpers keepRaw cborSet and rational intervals preserve invariants`() {
        val rawCustom = keepRaw("payload") { it.encodeToByteArray() }
        assertEquals("payload", rawCustom.value)
        assertContentEquals("payload".encodeToByteArray(), rawCustom.rawBytes())

        // Non-canonical width integer slice (0x18 0x01 for 1) is preserved by keepRaw(CborDataItem)
        val nonMinimalOneBytes = byteArrayOf(0x18, 0x01)
        val decodedNonMinimal = Cbor.DEFAULT.decodeFull(nonMinimalOneBytes)
        val preserved = keepRaw(decodedNonMinimal)
        assertContentEquals(nonMinimalOneBytes, preserved.rawBytes())

        val taggedSet =
            cborSet(tag258 = true) {
                add(10L)
                add(20L)
            }
        assertTrue(taggedSet.hasTag258)
        assertEquals(listOf(10L, 20L), taggedSet.toList())

        val untaggedSet =
            cborSet(tag258 = false) {
                add("x")
            }
        assertFalse(untaggedSet.hasTag258)
        assertFailsWith<CborException> {
            cborSet {
                add(1)
                add(1)
            }
        }

        val ui = unitInterval(2L, 4L)
        assertEquals(BigInteger.ONE, ui.numerator)
        assertEquals(BigInteger.TWO, ui.denominator)
        assertFailsWith<CborException> { unitInterval(5L, 4L) }

        val nni = nonNegativeInterval(0L, 5L)
        assertEquals(BigInteger.ZERO, nni.numerator)
        assertEquals(BigInteger.ONE, nni.denominator)

        val pi = positiveInterval(BigInteger.valueOf(9L), BigInteger.valueOf(3L))
        assertEquals(BigInteger.valueOf(3L), pi.numerator)
        assertEquals(BigInteger.ONE, pi.denominator)
        assertFailsWith<CborException> { positiveInterval(0L, 3L) }

        // Legacy Alonzo output encodes as [address, amount, datum_hash] array
        val alonzoBody =
            cardanoTxBody(CardanoEra.ALONZO) {
                inputs { input(sampleTxHashHex, 0u) }
                output(sampleAddressHex, 1_500_000uL) {
                    datumHash(sampleDatumHashHex)
                }
                fee(170_000uL)
            }
        assertFalse(alonzoBody.inputs.hasTag258)
        val alonzoDecoded = CardanoTxBody.decodeKeepRaw(alonzoBody.encodeToByteArray(), CardanoEra.ALONZO).value
        assertEquals(1_500_000uL, alonzoDecoded.outputs[0].lovelaceU64)
        assertIs<DatumOption.Hash>(alonzoDecoded.outputs[0].datumOption)
    }

    @Test
    fun `cardanoTxBody and nativeScript DSL preserve full uint64 BigInteger coins and slots and reject invalid bounds with CborException`() {
        val highCoin1 = BigInteger("9223372036854775809") // 0x8000000000000001
        val highCoin2 = BigInteger("9223372036854775810") // 0x8000000000000002
        val highCoin3 = BigInteger("9223372036854775811") // 0x8000000000000003
        val highCoin4 = BigInteger("9223372036854775812") // 0x8000000000000004
        val highSlot5 = BigInteger("9223372036854775813") // 0x8000000000000005
        val highSlot6 = BigInteger("9223372036854775814") // 0x8000000000000006
        val maxU64 = BigInteger("18446744073709551615")

        val highSlotScript =
            nativeScript {
                allOf {
                    invalidBefore(highSlot5)
                    invalidHereafter(highSlot6)
                }
            }
        val roundTrippedScript = CardanoNativeScript.fromDataItem(highSlotScript.toDataItem(), CardanoEra.CONWAY)
        assertEquals(highSlotScript, roundTrippedScript)

        val body =
            cardanoTxBody(CardanoEra.CONWAY) {
                inputs { input(sampleTxHashHex, 0xffff_ffffu) }
                output(sampleAddressHex, highCoin1)
                output(ByteArray(29) { 0x61 }, maxU64)
                fee(highCoin2)
                ttl(highSlot5)
                validityIntervalStart(highSlot6)
                currentTreasuryValue(highCoin3)
                treasuryDonation(highCoin4)
            }
        val decoded = CardanoTxBody.decodeKeepRaw(body.encodeToByteArray(), CardanoEra.CONWAY).value
        assertEquals(highCoin1, decoded.outputs[0].lovelace)
        assertEquals(maxU64, decoded.outputs[1].lovelace)
        assertEquals(highCoin2, decoded.fee)
        assertEquals(highSlot5, decoded.ttlValue)
        assertEquals(highSlot6, decoded.validityIntervalStartValue)
        assertEquals(highCoin3, decoded.currentTreasuryValue)
        assertEquals(highCoin4, decoded.treasuryDonation)
        assertFailsWith<CborException> { decoded.feeExactLong() }
        assertFailsWith<CborException> { decoded.outputs[0].lovelaceExactLong() }
        assertFailsWith<CborException> { decoded.ttlExactLong() }

        val overMax = BigInteger.ONE.shiftLeft(64)
        assertFailsWith<CborException> {
            cardanoTxBody(CardanoEra.CONWAY) {
                inputs { input(sampleTxHashHex, 0u) }
                output(sampleAddressHex, -1L)
            }
        }
        assertFailsWith<CborException> {
            cardanoTxBody(CardanoEra.CONWAY) {
                inputs { input(sampleTxHashHex, 0u) }
                output(sampleAddressHex, overMax)
            }
        }
        assertFailsWith<CborException> {
            cardanoTxBody(CardanoEra.CONWAY) {
                inputs { input(sampleTxHashHex, 0u) }
                fee(-1L)
            }
        }
        assertFailsWith<CborException> {
            cardanoTxBody(CardanoEra.CONWAY) {
                inputs { input(sampleTxHashHex, 0u) }
                treasuryDonation(BigInteger.ZERO)
            }
        }
        assertEquals(ULong.MAX_VALUE, nativeScript { invalidBefore(-1L) }.let { (it as CardanoNativeScript.InvalidBefore).slotU64 })
        assertFailsWith<CborException> {
            nativeScript { invalidBefore(BigInteger.valueOf(-1L)) }
        }
        assertFailsWith<CborException> {
            nativeScript { invalidHereafter(overMax) }
        }
    }

    @Test
    fun `plutusData DSL supports BigInteger unsigned 64-bit constructor alternatives`() {
        val maxU64 = BigInteger("18446744073709551615")
        val built =
            plutusData {
                constr(maxU64) {
                    constr(BigInteger.valueOf(128L)) {
                        int(7)
                    }
                }
            }
        val root = assertIs<PlutusData.Constr>(CardanoCbor.CONWAY.decodePlutusData(built.encodeToByteArray()))
        assertEquals(maxU64, root.bigIntegerAlternative)
        assertEquals(ULong.MAX_VALUE, root.ulongAlternative)
        val child = assertIs<PlutusData.Constr>(root.fields.single())
        assertEquals(BigInteger.valueOf(128L), child.bigIntegerAlternative)
    }

    @Test
    fun `standalone plutusData and nativeScript value blocks inside builders never mutate enclosing builders`() {
        val plutusList =
            plutusData {
                list {
                    val localNode = plutusData { int(999) }
                    val localMap =
                        plutusData {
                            map {
                                entry({ bytes("local") }, { int(1) })
                            }
                        }
                    assertEquals(PlutusData.Int(999L), localNode)
                    assertEquals(1, (localMap as PlutusData.Map).entries.size)
                    int(42)
                }
            }
        assertEquals(listOf(PlutusData.Int(42L)), assertIs<PlutusData.List>(plutusList).items)

        val script =
            nativeScript {
                allOf {
                    val localScript = nativeScript { sig(sampleKeyHashHex) }
                    assertIs<CardanoNativeScript.PubKey>(localScript)
                    sig(sampleKeyHashHex)
                }
            }
        assertEquals(1, assertIs<CardanoNativeScript.All>(script).scripts.size)
    }
}
