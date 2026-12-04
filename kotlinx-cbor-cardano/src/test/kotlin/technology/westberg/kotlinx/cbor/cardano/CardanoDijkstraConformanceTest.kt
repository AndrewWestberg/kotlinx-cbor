package technology.westberg.kotlinx.cbor.cardano

import com.sun.management.ThreadMXBean
import technology.westberg.kotlinx.cbor.CanonicalSortOrder
import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborBytePipe
import technology.westberg.kotlinx.cbor.CborEncoderConfig
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.CborGenerator
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.canonical.CanonicalMap
import technology.westberg.kotlinx.cbor.cardano.ledger.*
import technology.westberg.kotlinx.cbor.dsl.cborMap
import technology.westberg.kotlinx.cbor.model.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.lang.management.ManagementFactory
import java.math.BigInteger
import kotlin.test.*

class CardanoDijkstraConformanceTest {
    private fun hash32(seed: Int): ByteArray = ByteArray(32) { ((seed * 31 + it) and 0xff).toByte() }

    private fun hash28(seed: Int): ByteArray = ByteArray(28) { ((seed * 17 + it) and 0xff).toByte() }

    private fun bytesOfLen(
        len: Int,
        seed: Int,
    ): ByteArray = ByteArray(len) { ((seed + it * 7) and 0xff).toByte() }

    private fun cborBytes(bytes: ByteArray): CborByteString = CborByteString(LongByteBuffer.wrap(bytes))

    private fun buildDijkstraHeaderCbor(
        blockNo: Long = 14_000_000L,
        slot: Long = 190_000_000L,
        highestMajorVersion: Long = 12L,
        softwareTag: Long = 0x6e6f6465L,
        containsLeiosCert: Boolean = true,
        ebAnnouncement: EbReferencesAnnouncement? = EbReferencesAnnouncement(hash32(201), 4096L),
    ): ByteArray {
        val vrfResult = CborArray(mutableListOf(cborBytes(bytesOfLen(64, 11)), cborBytes(bytesOfLen(80, 12))))
        val opCert =
            CborArray(
                mutableListOf(
                    cborBytes(hash32(13)),
                    CborInteger(15),
                    CborInteger(420),
                    cborBytes(bytesOfLen(64, 14)),
                ),
            )
        val versionInfo = CborArray(mutableListOf(CborInteger(highestMajorVersion), CborInteger(softwareTag)))
        val ebField: CborDataItem = ebAnnouncement?.toDataItem() ?: CborSimpleValue.NULL
        val body =
            CborArray(
                mutableListOf(
                    CborInteger(blockNo),
                    CborInteger(slot),
                    cborBytes(hash32(15)),
                    cborBytes(hash32(16)),
                    cborBytes(hash32(17)),
                    vrfResult,
                    CborInteger(32768),
                    cborBytes(hash32(18)),
                    opCert,
                    versionInfo,
                    if (containsLeiosCert) CborSimpleValue.TRUE else CborSimpleValue.FALSE,
                    ebField,
                ),
            )
        val header = CborArray(mutableListOf(body, cborBytes(bytesOfLen(448, 19))))
        return Cbor.encodeToByteArray(header)
    }

    @Test
    fun `CardanoEra DIJKSTRA preset and CborSet support dijkstra_cddl tagged and untagged sets while rejecting duplicates`() {
        assertEquals(7, CardanoEra.DIJKSTRA.eraId)
        assertEquals(CardanoEra.DIJKSTRA, CardanoEra.fromEraId(7))
        assertEquals(4, CardanoEra.DIJKSTRA.maxPlutusVersion)
        assertTrue(CardanoEra.DIJKSTRA.supportsPlutus)
        assertFalse(CardanoEra.DIJKSTRA.requireSetTag258)
        assertTrue(CardanoEra.DIJKSTRA.encodeSetTag258)
        assertTrue(CardanoEra.DIJKSTRA.rejectDuplicateSetElements)
        assertTrue(CardanoEra.DIJKSTRA.enforceStrictUnitInterval)
        assertEquals(CardanoEra.DIJKSTRA, CardanoCbor.DIJKSTRA.era)

        // dijkstra.cddl: `set<a0> = #6.258([* a0]) / [* a0]`
        val untaggedSetBytes = "820a14".hexToByteArray()
        val decodedUntagged =
            CardanoCbor.DIJKSTRA.decodeNonEmptySet(untaggedSetBytes) { (it as CborInteger).value.toLong() }
        assertFalse(decodedUntagged.hasTag258)
        assertEquals(listOf(10L, 20L), decodedUntagged.toList())

        // Re-encoding in DIJKSTRA emits canonical #6.258 by default
        val reEncoded = decodedUntagged.encodeToByteArray(CardanoEra.DIJKSTRA) { CborInteger(it) }
        assertEquals("d90102820a14", reEncoded.toHexString())

        // Duplicates are rejected in BOTH #6.258 and untagged arrays in DIJKSTRA
        assertFailsWith<CborException> {
            CardanoCbor.DIJKSTRA.decodeSet("820a0a".hexToByteArray(), nonEmpty = false) { (it as CborInteger).value.toLong() }
        }
        assertFailsWith<CborException> {
            CardanoCbor.DIJKSTRA.decodeSet("d90102820a180a".hexToByteArray(), nonEmpty = false) { (it as CborInteger).value.toLong() }
        }
        // Empty set rejected when nonEmpty = true
        assertFailsWith<CborException> {
            CardanoCbor.DIJKSTRA.decodeNonEmptySet("80".hexToByteArray()) { (it as CborInteger).value.toLong() }
        }

        // KeepRaw Tag 24 in DIJKSTRA accepts chunked byte strings (cardano-ledger-binary natVersion @12), whereas CONWAY rejects
        val chunkedTag24 = "d8185f41014102ff".hexToByteArray() // #6.24(_ h'01' h'02'), inner invalid if 2 items, so use 2-byte int 0x18 0x2a:
        val validChunkedTag24 = "d8185f4118412aff".hexToByteArray()
        assertFailsWith<CborException> {
            KeepRaw.decodeTag24(validChunkedTag24, CardanoEra.CONWAY) { (it as CborInteger).value.toLong() }
        }
        val dijkstraTag24 = KeepRaw.decodeTag24(validChunkedTag24, CardanoEra.DIJKSTRA) { (it as CborInteger).value.toLong() }
        assertEquals(42L, dijkstraTag24.value)
        assertEquals("182a", dijkstraTag24.rawHex())
    }

    @Test
    fun `CborOrderedMap and EbReferences preserve exact wire entry order without canonical key sorting`() {
        // Construct hashes where hashA > hashB lexicographically so LENGTH_FIRST_CANONICAL would flip their order!
        val txHashHigh = ("ff" + "11".repeat(31))
        val txHashLow = ("00" + "22".repeat(31))
        val ebRefs =
            CborOrderedMap.ofNonEmpty(
                listOf(
                    txHashHigh to 1200L,
                    txHashLow to 450L,
                ),
            )
        val wire = EbReferencesAnnouncement.encodeEbReferences(ebRefs)
        // Verify `txHashHigh` appears BEFORE `txHashLow` on the wire (order preserved!)
        val highIdx = wire.toHexString().indexOf(txHashHigh)
        val lowIdx = wire.toHexString().indexOf(txHashLow)
        assertTrue(highIdx in 0..<lowIdx, "Expected CborOrderedMap to preserve insertion order: ${wire.toHexString()}")

        val decoded = EbReferencesAnnouncement.decodeEbReferences(wire)
        assertEquals(listOf(txHashHigh to 1200L, txHashLow to 450L), decoded.toEntryList())

        // Empty map and duplicate keys are rejected
        assertFailsWith<CborException> {
            EbReferencesAnnouncement.decodeEbReferences("a0".hexToByteArray())
        }
        val dupWire = ("a25820${txHashLow}015820${txHashLow}02").hexToByteArray()
        assertFailsWith<CborException> {
            EbReferencesAnnouncement.decodeEbReferences(dupWire)
        }
    }

    @Test
    fun `NonNegativeInterval and PositiveInterval validate Tag 30 bounds for Dijkstra protocol parameters`() {
        // nonnegative_interval allows 0 numerator and values > 1
        val zeroNonNeg = NonNegativeInterval.of(0L, 100L)
        assertEquals(zeroNonNeg, CardanoCbor.DIJKSTRA.decodeNonNegativeInterval(zeroNonNeg.encodeToByteArray()))
        val gtOneNonNeg = NonNegativeInterval.of(15L, 4L)
        assertEquals(gtOneNonNeg, CardanoCbor.DIJKSTRA.decodeNonNegativeInterval(gtOneNonNeg.encodeToByteArray()))
        assertFailsWith<CborException> { NonNegativeInterval.of(1L, 0L) }

        // positive_interval (refScript cost multiplier, Peras healing factor) requires numerator >= 1 and denominator >= 1
        val posInterval = PositiveInterval.of(12L, 10L)
        assertEquals(6L.toBigInteger(), posInterval.numerator)
        assertEquals(5L.toBigInteger(), posInterval.denominator)
        assertEquals("d81e820605", posInterval.encodeToByteArray().toHexString())
        assertEquals(posInterval, CardanoCbor.DIJKSTRA.decodePositiveInterval(posInterval.encodeToByteArray()))
        assertFailsWith<CborException> { PositiveInterval.of(0L, 10L) }
        assertFailsWith<CborException> { CardanoCbor.DIJKSTRA.decodePositiveInterval("d81e82000a".hexToByteArray()) }
        assertFailsWith<CborException> { CardanoCbor.DIJKSTRA.decodePositiveInterval("d81e820100".hexToByteArray()) }
    }

    @Test
    fun `MultiEraHeaderEnvelope decodes Dijkstra 12-field header_body with Leios flag and EB announcement`() {
        val expectedEb = EbReferencesAnnouncement(hash32(77), 16_384L)
        val headerBytes =
            buildDijkstraHeaderCbor(
                blockNo = 15_123_456L,
                slot = 210_000_000L,
                highestMajorVersion = 12L,
                softwareTag = 0xdeadbeefL,
                containsLeiosCert = true,
                ebAnnouncement = expectedEb,
            )
        val envBytes = Cbor.encodeToByteArray(CborArray(mutableListOf(CborInteger(7), KeepRaw.encodeTag24(headerBytes))))
        val decoded = MultiEraHeaderEnvelope.decode(envBytes)
        assertEquals(CardanoEra.DIJKSTRA, decoded.era)
        assertContentEquals(headerBytes, decoded.header.rawBytes())

        val header = assertIs<ShelleyFamilyBlockHeader>(decoded.header.value)
        val body = header.headerBody.value
        assertEquals(15_123_456L, body.blockNumber)
        assertEquals(210_000_000L, body.slot)
        assertEquals(12, body.protocolMajor)
        assertEquals(0xdeadbeefL, body.softwareTag)
        assertEquals(true, body.containsLeiosCert)
        assertEquals(expectedEb, body.ebReferencesAnnouncement)

        // Header without EB announcement (`nil` at index 11) also decodes cleanly
        val noEbHeaderBytes = buildDijkstraHeaderCbor(containsLeiosCert = false, ebAnnouncement = null)
        val noEbHeader =
            ShelleyFamilyBlockHeader.fromDataItem(
                CardanoCbor.DIJKSTRA.decodeFull(noEbHeaderBytes),
                CardanoEra.DIJKSTRA,
            )
        assertEquals(false, noEbHeader.headerBody.value.containsLeiosCert)
        assertNull(noEbHeader.headerBody.value.ebReferencesAnnouncement)

        // Conway 10-field header must be rejected when decoded as DIJKSTRA, and 12-field Dijkstra header rejected as CONWAY
        assertFailsWith<CborException> {
            ShelleyFamilyBlockHeader.fromDataItem(CardanoCbor.CONWAY.decodeFull(headerBytes), CardanoEra.CONWAY)
        }
    }

    @Test
    fun `Dijkstra transaction_body supports guards sub_transactions direct_deposits and account_balance_intervals`() {
        val guardCredKey = CardanoCredential.KeyHash(hash28(1))
        val guardCredScript = CardanoCredential.ScriptHash(hash28(2))
        val rewardAcct1 = bytesOfLen(29, 3).apply { this[0] = 0xe1.toByte() }
        val rewardAcct2 = bytesOfLen(29, 4).apply { this[0] = 0xe1.toByte() }
        val rewardAcct3 = bytesOfLen(29, 5).apply { this[0] = 0xe1.toByte() }
        val rewardAcct4 = bytesOfLen(29, 6).apply { this[0] = 0xe1.toByte() }

        // Sub-transaction spending 1 input, guarding with a credential, and setting direct_deposits + account_balance_intervals
        val subTxIn = CardanoTxInput(hash32(31), 0L)
        val subTxOut =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to cborBytes(bytesOfLen(57, 32)),
                    CborInteger(1) to CborInteger(3_000_000L),
                    CborInteger(3) to
                        KeepRaw.encodeTag24(
                            Cbor.encodeToByteArray(CardanoScript.Plutus(PlutusLanguage.PLUTUS_V4, bytesOfLen(40, 33)).toDataItem()),
                        ),
                ),
            )
        val subTxBodyMap =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to CborArray(mutableListOf(subTxIn.toDataItem())), // untagged set valid in Dijkstra!
                    CborInteger(1) to CborArray(mutableListOf(subTxOut)),
                    CborInteger(14) to CborSet.of(listOf(guardCredScript)).toDataItem { it.toDataItem() },
                    CborInteger(15) to CborInteger(1L),
                    CborInteger(24) to
                        CborMap(
                            linkedMapOf<CborDataItem, CborDataItem>(
                                guardCredKey.toDataItem() to PlutusData.I(77L).toDataItem(),
                            ),
                        ),
                    CborInteger(25) to CborMap(linkedMapOf<CborDataItem, CborDataItem>(cborBytes(rewardAcct1) to CborInteger(500_000L))),
                    CborInteger(26) to
                        CborMap(
                            linkedMapOf<CborDataItem, CborDataItem>(
                                cborBytes(rewardAcct1) to AccountBalanceInterval.Exact(1_000_000L).toDataItem(),
                            ),
                        ),
                ),
            )
        val subWitnessMap =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(1) to
                        CborSet.of(listOf(CardanoNativeScript.RequireGuard(guardCredScript))).toDataItem { it.toDataItem() },
                    CborInteger(5) to
                        CborMap(
                            linkedMapOf<CborDataItem, CborDataItem>(
                                CborArray(mutableListOf(CborInteger(6), CborInteger(0))) to
                                    CborArray(mutableListOf(PlutusData.I(1L).toDataItem(), ExUnits(10_000L, 50_000L).toDataItem())),
                            ),
                        ),
                    CborInteger(8) to CborSet.of(listOf(bytesOfLen(36, 34))).toDataItem { cborBytes(it) },
                ),
            )
        val subTxItem = CborArray(mutableListOf(subTxBodyMap, subWitnessMap, CborSimpleValue.NULL))
        val subTxRawBytes = Cbor.encodeToByteArray(subTxItem)

        // Top-level Dijkstra transaction_body with empty direct inputs (`0: []`), sub_transactions (`23`),
        // credential guards (`14`), required_top_level_guards (`24`), direct_deposits (`25`),
        // account_balance_intervals (`26`), and starting_account_balance_intervals (`27`)
        val topOut =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to cborBytes(bytesOfLen(57, 40)),
                    CborInteger(1) to CborInteger(2_000_000L),
                ),
            )
        val topBodyMap =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to CborArray(mutableListOf()), // empty set<transaction_input> allowed in Dijkstra!
                    CborInteger(1) to CborArray(mutableListOf(topOut)),
                    CborInteger(2) to CborInteger(250_000L),
                    CborInteger(14) to CborSet.of(listOf(guardCredKey, guardCredScript)).toDataItem { it.toDataItem() },
                    CborInteger(22) to CborInteger(1_000_000L),
                    CborInteger(23) to CborArray(mutableListOf(Cbor.decodeFull(subTxRawBytes)), tag = CborTag(CborSet.SET_TAG)),
                    CborInteger(24) to
                        CborMap(
                            linkedMapOf<CborDataItem, CborDataItem>(
                                guardCredKey.toDataItem() to PlutusData.I(77L).toDataItem(),
                                guardCredScript.toDataItem() to CborSimpleValue.NULL,
                            ),
                        ),
                    CborInteger(25) to CborMap(linkedMapOf<CborDataItem, CborDataItem>(cborBytes(rewardAcct2) to CborInteger(2_500_000L))),
                    CborInteger(26) to
                        CborMap(
                            linkedMapOf<CborDataItem, CborDataItem>(
                                cborBytes(rewardAcct1) to AccountBalanceInterval.LowerBound(100L).toDataItem(),
                                cborBytes(rewardAcct2) to AccountBalanceInterval.UpperBound(900L).toDataItem(),
                                cborBytes(rewardAcct3) to AccountBalanceInterval.BothBounds(100L, 900L).toDataItem(),
                                cborBytes(rewardAcct4) to AccountBalanceInterval.Exact(500L).toDataItem(),
                            ),
                        ),
                    CborInteger(27) to
                        CborMap(
                            linkedMapOf<CborDataItem, CborDataItem>(
                                cborBytes(rewardAcct1) to AccountBalanceInterval.Exact(0L).toDataItem(),
                            ),
                        ),
                ),
            )
        val topBodyBytes = Cbor.encodeToByteArray(topBodyMap)
        val decodedTop = CardanoTxBody.decodeKeepRaw(topBodyBytes, CardanoEra.DIJKSTRA)
        assertContentEquals(topBodyBytes, decodedTop.rawBytes())

        val top = decodedTop.value
        assertEquals(CardanoEra.DIJKSTRA, top.era)
        assertTrue(top.inputs.isEmpty())
        assertEquals(listOf(guardCredKey, guardCredScript), top.guards?.toList())
        assertNull(top.requiredSigners)
        assertEquals(2, top.requiredTopLevelGuards?.size)
        assertEquals(PlutusData.I(77L), top.requiredTopLevelGuards?.get(guardCredKey))
        assertNull(top.requiredTopLevelGuards?.get(guardCredScript))
        assertEquals(BigInteger.valueOf(2_500_000L), top.directDeposits?.get(rewardAcct2.toHexString()))
        assertEquals(4, top.accountBalanceIntervals?.size)
        assertEquals(AccountBalanceInterval.BothBounds(100L, 900L), top.accountBalanceIntervals?.get(rewardAcct3.toHexString()))
        assertEquals(1, top.startingAccountBalanceIntervals?.size)

        val subKeepRaw = top.subTransactions!!.single()
        assertContentEquals(subTxRawBytes, subKeepRaw.rawBytes())
        val sub = subKeepRaw.value
        assertEquals(1, sub.body.value.inputs.size)
        assertEquals(listOf(guardCredScript), sub.body.value.guards?.toList())
        assertEquals(1, sub.witnessSet.plutusV4Scripts?.size)
        assertEquals(RedeemerTag.GUARDING, sub.witnessSet.redeemers.single().tag)

        // Plutus V4 script_ref decodes in DIJKSTRA and fails in CONWAY
        val scriptRefKeepRaw = sub.body.value.outputs.single().scriptRef!!
        val parsedScript = CardanoScript.decodeScriptRefTag24(scriptRefKeepRaw.toEmbeddedCborTag24(), CardanoEra.DIJKSTRA).value
        assertEquals(PlutusLanguage.PLUTUS_V4, assertIs<CardanoScript.Plutus>(parsedScript).language)
        assertFailsWith<CborException> {
            CardanoScript.decodeScriptRefTag24(scriptRefKeepRaw.toEmbeddedCborTag24(), CardanoEra.CONWAY)
        }

        // Conway rejects Dijkstra keys 23..27
        assertFailsWith<CborException> {
            CardanoTxBody.decodeKeepRaw(topBodyBytes, CardanoEra.CONWAY)
        }

        // `[nil, nil]` AccountBalanceInterval is invalid in Dijkstra
        assertFailsWith<CborException> {
            AccountBalanceInterval.fromDataItem(CborArray(mutableListOf(CborSimpleValue.NULL, CborSimpleValue.NULL)))
        }

        // Sub-transaction body rejects top-level fee key 2
        val illegalSubBody =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to CborArray(mutableListOf(subTxIn.toDataItem())),
                    CborInteger(1) to CborArray(mutableListOf(topOut)),
                    CborInteger(2) to CborInteger(100_000L),
                ),
            )
        assertFailsWith<CborException> {
            DijkstraSubTxBody.fromDataItem(illegalSubBody)
        }

        // Mixing raw addr_keyhash and credential tuples in Dijkstra guards is rejected
        val mixedGuardsBody =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to CborArray(mutableListOf()),
                    CborInteger(1) to CborArray(mutableListOf(topOut)),
                    CborInteger(2) to CborInteger(100_000L),
                    CborInteger(14) to CborArray(mutableListOf(cborBytes(hash28(9)), guardCredScript.toDataItem())),
                ),
            )
        assertFailsWith<CborException> {
            CardanoTxBody.fromDataItem(mixedGuardsBody, CardanoEra.DIJKSTRA)
        }
    }

    @Test
    fun `Dijkstra witness_set auxiliary_data mempool_transaction block_transaction and DijkstraBlock enforce CDDL rules`() {
        // Flat array redeemers: valid in Conway, strictly rejected in Dijkstra!
        val flatRedeemers =
            CborArray(
                mutableListOf(
                    CborArray(
                        mutableListOf(
                            CborInteger(0),
                            CborInteger(0),
                            PlutusData.I(1L).toDataItem(),
                            ExUnits(100L, 200L).toDataItem(),
                        ),
                    ),
                ),
            )
        assertEquals(1, CardanoRedeemer.decodeRedeemers(flatRedeemers, CardanoEra.CONWAY).size)
        assertFailsWith<CborException> {
            CardanoRedeemer.decodeRedeemers(flatRedeemers, CardanoEra.DIJKSTRA)
        }

        // RedeemerTag.GUARDING (6) rejected in Conway, accepted in Dijkstra
        val guardingMapRedeemers =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborArray(mutableListOf(CborInteger(6), CborInteger(0))) to
                        CborArray(mutableListOf(PlutusData.I(0L).toDataItem(), ExUnits(10L, 20L).toDataItem())),
                ),
            )
        assertFailsWith<CborException> {
            CardanoRedeemer.decodeRedeemers(guardingMapRedeemers, CardanoEra.CONWAY)
        }
        assertEquals(RedeemerTag.GUARDING, CardanoRedeemer.decodeRedeemers(guardingMapRedeemers, CardanoEra.DIJKSTRA).single().tag)

        // Auxiliary data map (#6.259) with Plutus V4 scripts at key 5
        val auxMap =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to CborMap(linkedMapOf(CborInteger(674) to CborTextString("Dijkstra ready"))),
                    CborInteger(5) to CborArray(mutableListOf(cborBytes(bytesOfLen(24, 50)))),
                ),
                tag = CborTag(CborTag.EXPLICIT_MAP),
            )
        assertFailsWith<CborException> {
            CardanoAuxiliaryData.fromDataItem(auxMap, CardanoEra.CONWAY)
        }
        val parsedAux = CardanoAuxiliaryData.fromDataItem(auxMap, CardanoEra.DIJKSTRA)
        assertEquals(1, parsedAux.plutusV4ScriptCount)

        // Minimal Dijkstra tx body + witness set for mempool vs block transaction layout checks
        val txIn = CardanoTxInput(hash32(60), 0L)
        val txOut =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to cborBytes(bytesOfLen(29, 61).apply { this[0] = 0x61.toByte() }),
                    CborInteger(1) to CborInteger(1_500_000L),
                ),
            )
        val bodyItem =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    CborInteger(0) to CborSet.of(listOf(txIn)).toDataItem { it.toDataItem() },
                    CborInteger(1) to CborArray(mutableListOf(txOut)),
                    CborInteger(2) to CborInteger(170_000L),
                ),
            )
        val witsItem = CborMap()

        // 1. Preferred 3-element mempool_transaction: `[body, wits, aux/nil]`
        val mempool3Bytes = Cbor.encodeToByteArray(CborArray(mutableListOf(bodyItem, witsItem, auxMap)))
        val decodedMempool3 = DijkstraTransaction.decodeMempoolTransaction(mempool3Bytes)
        assertTrue(decodedMempool3.value.isValid)
        assertEquals(1, decodedMempool3.value.auxiliaryData?.value?.plutusV4ScriptCount)

        // 2. Backwards-compatible 4-element mempool_transaction: `[body, wits, true, aux/nil]`
        val mempool4TrueBytes = Cbor.encodeToByteArray(CborArray(mutableListOf(bodyItem, witsItem, CborSimpleValue.TRUE, CborSimpleValue.NULL)))
        assertTrue(DijkstraTransaction.decodeMempoolTransaction(mempool4TrueBytes).value.isValid)

        // 3. `false` is strictly forbidden in Dijkstra mempool_transaction!
        val mempool4FalseBytes = Cbor.encodeToByteArray(CborArray(mutableListOf(bodyItem, witsItem, CborSimpleValue.FALSE, CborSimpleValue.NULL)))
        assertFailsWith<CborException> {
            DijkstraTransaction.decodeMempoolTransaction(mempool4FalseBytes)
        }

        // 4. `block_transaction = [body, wits, aux/nil, bool]` carries trailing `is_valid` (both true and false allowed)
        val blockTxValidItem = CborArray(mutableListOf(bodyItem, witsItem, auxMap, CborSimpleValue.TRUE))
        val blockTxInvalidItem = CborArray(mutableListOf(bodyItem, witsItem, CborSimpleValue.NULL, CborSimpleValue.FALSE))
        assertTrue(DijkstraTransaction.fromBlockDataItem(blockTxValidItem).isValid)
        assertFalse(DijkstraTransaction.fromBlockDataItem(blockTxInvalidItem).isValid)

        // 5. Full Dijkstra `block = [header, [transactions, leios_certificate, peras_certificate]]`
        val headerItem = Cbor.decodeFull(buildDijkstraHeaderCbor())
        val leiosCert = LeiosCertificate(bytesOfLen(128, 70), bytesOfLen(48, 71))
        val perasCert = bytesOfLen(96, 72)
        val blockBodyItem =
            CborArray(
                mutableListOf(
                    CborArray(mutableListOf(blockTxValidItem, blockTxInvalidItem)),
                    leiosCert.toDataItem(),
                    cborBytes(perasCert),
                ),
            )
        val blockBytes = Cbor.encodeToByteArray(CborArray(mutableListOf(headerItem, blockBodyItem)))
        val decodedBlock = DijkstraBlock.decode(blockBytes)
        assertContentEquals(blockBytes, decodedBlock.rawBytes())
        assertEquals(2, decodedBlock.value.blockBody.transactions.size)
        assertEquals(leiosCert, decodedBlock.value.blockBody.leiosCertificate)
        assertContentEquals(perasCert, decodedBlock.value.blockBody.perasCertificate())
    }

    @Test
    fun `CardanoCbor CONWAY and DIJKSTRA stream clean CanonicalMap UTxO and Plutus Constr keys without scratch re-sorting and match all encoders`() {
        val conway = CardanoCbor(CardanoEra.CONWAY)
        val dijkstra = CardanoCbor(CardanoEra.DIJKSTRA)

        // Build pre-sorted LENGTH_FIRST CanonicalMap with UTxO [txHash, ix], Plutus Constr, tagged scalars, and nested CanonicalMap keys
        val utxoAndConstrMap =
            cborMap(sortOrder = CanonicalSortOrder.LENGTH_FIRST) {
                for (i in 0 until 250) {
                    val utxoKey = CborArray(mutableListOf<CborDataItem>(cborBytes(hash32(i + 1)), CborInteger((i and 3).toLong())))
                    val constrVal =
                        CborArray(
                            mutableListOf<CborDataItem>(
                                cborBytes(hash28(i + 1)),
                                CborInteger((i * 1_000_000L) + 42L),
                            ),
                            tag = CborTag(121),
                        )
                    put(utxoKey, constrVal)
                }
                put(
                    CborArray(
                        mutableListOf<CborDataItem>(
                            CborInteger(9),
                            CborArray(mutableListOf<CborDataItem>(cborBytes(hash28(99)), CborInteger(7))),
                        ),
                        tag = CborTag(102),
                    ),
                    cborMap(sortOrder = CanonicalSortOrder.LENGTH_FIRST) {
                        put("ada", 5_000_000L)
                        put("token", 123L)
                    },
                )
            }

        val conwayBytes = conway.encodeToByteArray(utxoAndConstrMap)
        val dijkstraBytes = dijkstra.encodeToByteArray(utxoAndConstrMap)
        val lengthFirstBytes = Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(utxoAndConstrMap)
        val defaultBytes = Cbor.DEFAULT.encodeToByteArray(utxoAndConstrMap)
        val genSyncOut = ByteArrayOutputStream(conwayBytes.size)
        CborGenerator(genSyncOut, CborEncoderConfig.LENGTH_FIRST_CANONICAL).use { gen ->
            gen.writeDataItemBlocking(utxoAndConstrMap)
        }
        val genAsyncBytes =
            runBlocking {
                val pipe = CborBytePipe()
                val writerJob =
                    launch {
                        CborGenerator(pipe, CborEncoderConfig.LENGTH_FIRST_CANONICAL, closePipeOnClose = true).use { gen ->
                            gen.writeDataItem(utxoAndConstrMap)
                        }
                    }
                val out = ByteArrayOutputStream(conwayBytes.size)
                val buf = ByteArray(2048)
                while (true) {
                    val n = pipe.readAvailable(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
                writerJob.join()
                out.toByteArray()
            }

        assertContentEquals(lengthFirstBytes, conwayBytes)
        assertContentEquals(lengthFirstBytes, dijkstraBytes)
        assertContentEquals(lengthFirstBytes, defaultBytes)
        assertContentEquals(lengthFirstBytes, genSyncOut.toByteArray())
        assertContentEquals(lengthFirstBytes, genAsyncBytes)

        // Also verify CORE_DETERMINISTIC parity across CoreDeterministic CanonicalMap, Cbor.DEFAULT, Cbor.CORE_DETERMINISTIC, and CborGenerator
        val coreMap = CborMap(CanonicalMap(CanonicalSortOrder.CORE_DETERMINISTIC).apply { putAll(utxoAndConstrMap) })
        val coreDirectBytes = Cbor.CORE_DETERMINISTIC.encodeToByteArray(coreMap)
        val coreDefaultBytes = Cbor.DEFAULT.encodeToByteArray(coreMap)
        val coreGenOut = ByteArrayOutputStream(coreDirectBytes.size)
        CborGenerator(coreGenOut, CborEncoderConfig.CORE_DETERMINISTIC).use { gen ->
            gen.writeDataItemBlocking(coreMap)
        }
        assertContentEquals(coreDirectBytes, coreDefaultBytes)
        assertContentEquals(coreDirectBytes, coreGenOut.toByteArray())

        // Verify CardanoCbor CONWAY and DIJKSTRA allocate only the output ByteArray + tiny context (no CanonicalScratch key re-encoding)
        repeat(50) {
            conway.encodeToByteArray(utxoAndConstrMap)
            dijkstra.encodeToByteArray(utxoAndConstrMap)
        }
        val mxBean = ManagementFactory.getThreadMXBean() as? ThreadMXBean
        if (mxBean != null && mxBean.isThreadAllocatedMemorySupported) {
            mxBean.isThreadAllocatedMemoryEnabled = true
            val tid = Thread.currentThread().threadId()
            val before = mxBean.getThreadAllocatedBytes(tid)
            val encoded = dijkstra.encodeToByteArray(utxoAndConstrMap)
            val overhead = (mxBean.getThreadAllocatedBytes(tid) - before) - encoded.size
            assertTrue(
                overhead < 512L,
                "Expected clean CanonicalMap encode in CardanoCbor.DIJKSTRA to stream directly without CanonicalScratch allocation, got overhead=$overhead bytes",
            )
        }

        // Verify in-place composite key mutation after insertion triggers fallback re-sorting and duplicate rejection in CONWAY & DIJKSTRA
        val mutableUtxo1 = CborArray(mutableListOf<CborDataItem>(cborBytes(hash32(10)), CborInteger(0)))
        val mutableUtxo2 = CborArray(mutableListOf<CborDataItem>(cborBytes(hash32(10)), CborInteger(1)))
        val mutatedLedgerMap =
            CanonicalMap(CanonicalSortOrder.LENGTH_FIRST).apply {
                put(mutableUtxo1, CborInteger(100))
                put(mutableUtxo2, CborInteger(200))
            }
        mutableUtxo1[1] = CborInteger(500) // 2-byte uint now sorts AFTER 1-byte uint in LENGTH_FIRST!
        val expectedMutatedPlain =
            CborMap(
                linkedMapOf<CborDataItem, CborDataItem>(
                    mutableUtxo2 to CborInteger(200),
                    mutableUtxo1 to CborInteger(100),
                ),
            )
        assertContentEquals(conway.encodeToByteArray(expectedMutatedPlain), conway.encodeToByteArray(CborMap(mutatedLedgerMap)))
        assertContentEquals(dijkstra.encodeToByteArray(expectedMutatedPlain), dijkstra.encodeToByteArray(CborMap(mutatedLedgerMap)))

        mutableUtxo1[1] = CborInteger(1) // now collides with mutableUtxo2!
        assertFailsWith<CborException> { conway.encodeToByteArray(CborMap(mutatedLedgerMap)) }
        assertFailsWith<CborException> { dijkstra.encodeToByteArray(CborMap(mutatedLedgerMap)) }
    }
}
