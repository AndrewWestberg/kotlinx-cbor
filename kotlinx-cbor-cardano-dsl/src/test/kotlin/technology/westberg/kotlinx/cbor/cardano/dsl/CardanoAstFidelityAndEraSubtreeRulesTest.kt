package technology.westberg.kotlinx.cbor.cardano.dsl

import kotlinx.coroutines.runBlocking
import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborDecoderConfig
import technology.westberg.kotlinx.cbor.CborEncoderConfig
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.CborGenerator
import technology.westberg.kotlinx.cbor.CborParser
import technology.westberg.kotlinx.cbor.DuplicateMapKeyPolicy
import technology.westberg.kotlinx.cbor.cardano.CardanoCbor
import technology.westberg.kotlinx.cbor.cardano.CardanoEra
import technology.westberg.kotlinx.cbor.cardano.CborSet
import technology.westberg.kotlinx.cbor.cardano.KeepRaw
import technology.westberg.kotlinx.cbor.cardano.PlutusData
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoTxOutput
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoWitnessSet
import technology.westberg.kotlinx.cbor.cardano.ledger.DatumOption
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborBignum
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborTag
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CardanoAstFidelityAndEraSubtreeRulesTest {
    @Test
    fun `AC1 - 65-byte PlutusData Bytes and 70-byte PlutusData Int toDataItem round-trip in CardanoCbor LENGTH_FIRST_CANONICAL and CborGenerator`(): Unit =
        runBlocking {
            val bytes65 = PlutusData.Bytes(ByteArray(65) { (it + 1).toByte() })
            val int70 = PlutusData.Int(BigInteger(1, ByteArray(70) { ((it % 250) + 1).toByte() }))

            for (plutus in listOf(bytes65, int70)) {
                val expectedWire = plutus.encodeToByteArray()
                val item = plutus.toDataItem()
                assertContentEquals(expectedWire, CardanoCbor.CONWAY.encodeToByteArray(item))
                assertContentEquals(expectedWire, CardanoCbor.DIJKSTRA.encodeToByteArray(item))
                assertContentEquals(expectedWire, Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(item))

                val genBytes =
                    CborGenerator.toByteArray(CborEncoderConfig.LENGTH_FIRST_CANONICAL) {
                        writeDataItemBlocking(item)
                    }
                assertContentEquals(expectedWire, genBytes)

                val genSuspendBytes =
                    CborGenerator(config = CborEncoderConfig.LENGTH_FIRST_CANONICAL).use { gen ->
                        gen.writeDataItem(item)
                        gen.toByteArray()
                    }
                assertContentEquals(expectedWire, genSuspendBytes)

                // Also when detached from root slice lock inside a newly constructed outer container!
                val detachedWrapper = CborArray(mutableListOf(Cbor.detachRawSlice(item)))
                val wrapperBytes = Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(detachedWrapper)
                assertContentEquals(expectedWire, wrapperBytes.copyOfRange(1, wrapperBytes.size))
                assertEquals(plutus, PlutusData.decode(wrapperBytes.copyOfRange(1, wrapperBytes.size)))
            }
        }

    @Test
    fun `AC2 - PlutusData List Constr and Map items retain framing key order and duplicate keys after outer container edits`(): Unit =
        runBlocking {
            val dupPlutusMap =
                PlutusData.Map(
                    listOf(
                        PlutusData.intOf(10) to PlutusData.intOf(1),
                        PlutusData.intOf(2) to PlutusData.intOf(2),
                        PlutusData.intOf(10) to PlutusData.intOf(3),
                    ),
                )
            val bytes65 = PlutusData.Bytes(ByteArray(65) { (it + 5).toByte() })
            val constr = PlutusData.constr(0, listOf(bytes65, dupPlutusMap))
            val outerList = PlutusData.listOf(constr, dupPlutusMap)

            val rootItem = outerList.toDataItem() as CborArray
            assertTrue(Cbor.isRawSliceLocked(rootItem))
            // Mutate outer container: unlocks outer slice while keeping indefinite framing, inner Constr, 64-byte chunks, key order, and duplicate keys!
            rootItem.add(PlutusData.intOf(99).toDataItem())
            assertFalse(Cbor.isRawSliceLocked(rootItem))
            assertTrue(rootItem.preserveIndefiniteFraming)

            // Also mutate a converted PlutusData.Map directly and verify it still retains key order and duplicate keys!
            val mutatedMapItem = dupPlutusMap.toDataItem() as CborMap
            mutatedMapItem[CborInteger(5)] = CborInteger(50)
            assertFalse(Cbor.isRawSliceLocked(mutatedMapItem))
            assertTrue(mutatedMapItem.preserveEntryOrder)
            assertTrue(mutatedMapItem.allowDuplicateKeys)

            for (encoded in listOf(
                CardanoCbor.DIJKSTRA.encodeToByteArray(rootItem),
                Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(rootItem),
            )) {
                assertEquals(0x9f.toByte(), encoded[0])
                assertEquals(0xff.toByte(), encoded.last())
                val roundTripped = PlutusData.decode(encoded, CardanoEra.DIJKSTRA) as PlutusData.List
                assertEquals(3, roundTripped.items.size)
                val rtConstr = roundTripped.items[0] as PlutusData.Constr
                assertEquals(bytes65, rtConstr.fields[0])
                assertEquals(dupPlutusMap.entries, (rtConstr.fields[1] as PlutusData.Map).entries)
                assertEquals(dupPlutusMap.entries, (roundTripped.items[1] as PlutusData.Map).entries)
            }

            val encodedMutatedMap = Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(mutatedMapItem)
            val rtMutatedMap = PlutusData.decode(encodedMutatedMap, CardanoEra.CONWAY) as PlutusData.Map
            assertEquals(
                listOf(
                    PlutusData.intOf(10) to PlutusData.intOf(1),
                    PlutusData.intOf(2) to PlutusData.intOf(2),
                    PlutusData.intOf(10) to PlutusData.intOf(3),
                    PlutusData.intOf(5) to PlutusData.intOf(50),
                ),
                rtMutatedMap.entries,
            )
        }

    @Test
    fun `AC3 - CardanoWitnessSet decode and DatumOption fromDataItem keep duplicate PlutusData Map keys in Alonzo through Dijkstra while rejecting duplicate ledger map keys`() {
        val dupPlutus =
            PlutusData.Map(
                listOf(
                    PlutusData.intOf(1) to PlutusData.intOf(10),
                    PlutusData.intOf(1) to PlutusData.intOf(20),
                ),
            )
        val plutusBytes = dupPlutus.encodeToByteArray()

        for (era in listOf(CardanoEra.ALONZO, CardanoEra.BABBAGE, CardanoEra.CONWAY, CardanoEra.DIJKSTRA)) {
            // 1. CardanoWitnessSet.decode & fromDataItem (including via era.decoderConfig AST)
            val witnessSetItem =
                CborMap(
                    mutableMapOf<CborDataItem, CborDataItem>(
                        CborInteger(4) to CborArray(mutableListOf(dupPlutus.toDataItem())),
                    ),
                )
            val witnessBytes = CardanoCbor.of(era).encodeToByteArray(witnessSetItem)
            val decodedWs = CardanoWitnessSet.decode(witnessBytes, era)
            val wsDatum = decodedWs.plutusData!!.single() as PlutusData.Map
            assertEquals(dupPlutus.entries, wsDatum.entries)

            val fromInMemoryWs = CardanoWitnessSet.fromDataItem(witnessSetItem, era)
            assertEquals(dupPlutus.entries, (fromInMemoryWs.plutusData!!.single() as PlutusData.Map).entries)

            val eagerConfig =
                if (era.decoderConfig.duplicateMapKeyPolicy == DuplicateMapKeyPolicy.REJECT) {
                    era.decoderConfig.copy(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL)
                } else {
                    era.decoderConfig
                }
            val parsedAst = Cbor.decodeFull(witnessBytes, eagerConfig)
            val fromAstWs = CardanoWitnessSet.fromDataItem(parsedAst, era)
            assertEquals(dupPlutus.entries, (fromAstWs.plutusData!!.single() as PlutusData.Map).entries)

            // 2. DatumOption.fromDataItem
            val datumOptionItem =
                CborArray(
                    mutableListOf<CborDataItem>(
                        CborInteger(1),
                        KeepRaw.encodeTag24(plutusBytes),
                    ),
                )
            val datumBytes = CardanoCbor.of(era).encodeToByteArray(datumOptionItem)
            val parsedDatumAst = Cbor.decodeFull(datumBytes, era.decoderConfig)
            val inlineDatum = DatumOption.fromDataItem(parsedDatumAst, era) as DatumOption.Inline
            assertEquals(dupPlutus.entries, (inlineDatum.data.value as PlutusData.Map).entries)
        }

        // Duplicate keys in outer ledger maps are rejected in Conway and Dijkstra
        val duplicateLedgerWitnessMap =
            CborMap.fromEntries(
                listOf(
                    CborInteger(4) to CborArray(mutableListOf(PlutusData.intOf(1).toDataItem())),
                    CborInteger(4) to CborArray(mutableListOf(PlutusData.intOf(2).toDataItem())),
                ),
                preserveEntryOrder = true,
                allowDuplicateKeys = true,
            )
        val dupWitnessBytes = Cbor.DEFAULT.encodeToByteArray(duplicateLedgerWitnessMap)
        for (strictEra in listOf(CardanoEra.CONWAY, CardanoEra.DIJKSTRA)) {
            assertFailsWith<CborException> {
                CardanoWitnessSet.decode(dupWitnessBytes, strictEra)
            }
            val keepAllAst = Cbor.decodeFull(dupWitnessBytes, CborDecoderConfig(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL))
            assertFailsWith<CborException> {
                CardanoWitnessSet.fromDataItem(keepAllAst, strictEra)
            }
        }

        val duplicateTxOutputMap =
            CborMap.fromEntries(
                listOf(
                    CborInteger(0) to CborByteString(ByteArray(29)),
                    CborInteger(0) to CborByteString(ByteArray(29)),
                    CborInteger(1) to CborInteger(1_000_000),
                ),
                preserveEntryOrder = true,
                allowDuplicateKeys = true,
            )
        val dupTxOutBytes = Cbor.DEFAULT.encodeToByteArray(duplicateTxOutputMap)
        for (strictEra in listOf(CardanoEra.CONWAY, CardanoEra.DIJKSTRA)) {
            val keepAllOut = Cbor.decodeFull(dupTxOutBytes, CborDecoderConfig(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL))
            assertFailsWith<CborException> {
                CardanoTxOutput.fromDataItem(keepAllOut, strictEra)
            }
        }
    }

    @Test
    fun `AC4 - PlutusData and CardanoCbor throw CborException for Plutus calls in Byron through Mary`() {
        val sample = PlutusData.intOf(42)
        val sampleBytes = sample.encodeToByteArray()
        val tag24Bytes = Cbor.DEFAULT.encodeToByteArray(KeepRaw.encodeTag24(sampleBytes))
        val item = CborInteger(42)

        for (preAlonzo in listOf(CardanoEra.BYRON, CardanoEra.SHELLEY, CardanoEra.ALLEGRA, CardanoEra.MARY)) {
            assertFailsWith<CborException> { PlutusData.codecFor(preAlonzo) }
            assertFailsWith<CborException> { PlutusData.decode(sampleBytes, preAlonzo) }
            assertFailsWith<CborException> { PlutusData.decodeFirst(sampleBytes, preAlonzo) }
            assertFailsWith<CborException> { PlutusData.decodeKeepRaw(sampleBytes, preAlonzo) }
            assertFailsWith<CborException> { PlutusData.decodeTag24(tag24Bytes, preAlonzo) }
            assertFailsWith<CborException> { PlutusData.fromDataItem(item, preAlonzo) }
            assertFailsWith<CborException> {
                val parser = CborParser.fromBytes(sampleBytes)
                PlutusData.readFromBlocking(parser, preAlonzo)
            }

            val codec = CardanoCbor.of(preAlonzo)
            assertFailsWith<CborException> { codec.decodePlutusData(sampleBytes) }
            assertFailsWith<CborException> { codec.decodeFirstPlutusData(sampleBytes) }
            assertFailsWith<CborException> { codec.encodePlutusData(sample) }
            assertFailsWith<CborException> { codec.encodePlutusData(sample, null, true) }
            assertFailsWith<CborException> { codec.encodePlutusDataToByteArray(sample) }
            assertFailsWith<CborException> { codec.encodePlutusDataToByteArray(sample, false) }
            assertFailsWith<CborException> { KeepRaw.of(sample, preAlonzo, PlutusData.CODEC) }
        }
    }

    @Test
    fun `AC5 and AC6 - KeepRaw preserves 64-byte Plutus chunks locks slices with duplicate entryPairs and enforces definite Tag 24 rules`() {
        val bytes65 = PlutusData.Bytes(ByteArray(65) { (it + 3).toByte() })
        val expectedWire = bytes65.encodeToByteArray()

        // KeepRaw.of with CODEC and custom lambda encoder preserves 64-byte Plutus chunks
        val krCodec = KeepRaw.of(bytes65, CardanoEra.CONWAY, PlutusData.CODEC)
        assertContentEquals(expectedWire, krCodec.rawBytes())
        val krLambda =
            KeepRaw.of(bytes65, CardanoEra.CONWAY) { pd ->
                // Unpreserved in-memory chunked CborByteString still retains its 64-byte chunks via KeepRaw.of!
                val raw = pd.toByteArray()
                CborByteString(
                    chunked = true,
                    chunks =
                        mutableListOf(
                            CborByteString(raw.copyOfRange(0, 64)),
                            CborByteString(raw.copyOfRange(64, 65)),
                        ),
                )
            }
        assertContentEquals(expectedWire, krLambda.rawBytes())

        // KeepRaw.fromDataItem on an unattached in-memory chunked item preserves 64-byte Plutus chunks
        val unattachedInMemory =
            CborBignum.encodeChunked(
                BigInteger(1, ByteArray(70) { ((it % 200) + 1).toByte() }),
                maxChunkBytes = 64,
                preserveChunkedFraming = false,
            )
        val krFromDataItem = KeepRaw.fromDataItem(unattachedInMemory, CardanoEra.CONWAY) { PlutusData.fromDataItem(it, CardanoEra.CONWAY) }
        assertEquals(0xc2.toByte(), krFromDataItem.rawBytes()[0])
        assertEquals(0x5f.toByte(), krFromDataItem.rawBytes()[1])

        // KeepRaw.toDataItem() locks slices while keeping duplicate entryPairs
        val dupWire =
            Cbor.DEFAULT.encodeToByteArray(
                CborMap.fromEntries(
                    listOf(CborInteger(1) to CborInteger(10), CborInteger(1) to CborInteger(20)),
                    preserveEntryOrder = true,
                    allowDuplicateKeys = true,
                ),
            )
        val krDup = KeepRaw.unsafeFromRawBytes("payload", dupWire)
        val lockedDupItem = krDup.toDataItem() as CborMap
        assertTrue(Cbor.isRawSliceLocked(lockedDupItem))
        assertEquals(2, lockedDupItem.entryPairs.size)
        assertContentEquals(dupWire, Cbor.LENGTH_FIRST_CANONICAL.encodeToByteArray(lockedDupItem))

        // AC6: Tag 24 definite byte-string enforcement
        assertTrue(CardanoEra.CONWAY.requireDefiniteTag24Bytes)
        assertFalse(CardanoEra.BABBAGE.requireDefiniteTag24Bytes)
        assertFalse(CardanoEra.DIJKSTRA.requireDefiniteTag24Bytes)

        val innerCbor = Cbor.DEFAULT.encodeToByteArray(CborInteger(7))
        val chunkedTag24 =
            CborByteString(
                tag = CborTag(CborTag.ENCODED_CBOR),
                chunked = true,
                chunks = mutableListOf(CborByteString(innerCbor)),
            )
        val chunkedTag24Wire = Cbor.DEFAULT.encodeToByteArray(chunkedTag24)

        // Rejected when era.requireDefiniteTag24Bytes is true (CONWAY)
        assertFailsWith<CborException> {
            KeepRaw.decodeEmbeddedTag24(chunkedTag24, CardanoEra.CONWAY) { it }
        }
        assertFailsWith<CborException> {
            KeepRaw.decodeTag24(chunkedTag24Wire, CardanoEra.CONWAY) { it }
        }

        // Rejected when config.allowIndefiniteLength is false even in BABBAGE / DIJKSTRA
        val definiteOnlyConfig = CardanoEra.DIJKSTRA.decoderConfig.copy(allowIndefiniteLength = false)
        assertFailsWith<CborException> {
            KeepRaw.decodeEmbeddedTag24(chunkedTag24, definiteOnlyConfig, CardanoEra.DIJKSTRA) { it }
        }
        assertFailsWith<CborException> {
            KeepRaw.decodeTag24(chunkedTag24Wire, definiteOnlyConfig, CardanoEra.BABBAGE) { it }
        }

        // Accepted in BABBAGE and DIJKSTRA when allowIndefiniteLength is true
        assertEquals(CborInteger(7), KeepRaw.decodeEmbeddedTag24(chunkedTag24, CardanoEra.DIJKSTRA) { it }.value)
        assertEquals(CborInteger(7), KeepRaw.decodeTag24(chunkedTag24Wire, CardanoEra.DIJKSTRA) { it }.value)
    }

    @Test
    fun `AC7 - CborSet sorts BYRON elements canonically rejects duplicate encoded items defaults includeTag258 to hasTag258 and checks Tag 258 era rules`() {
        // 1. BYRON sorts canonically (LENGTH_FIRST_CANONICAL: 1-byte 0x0a before 2-byte 0x18 0x18; shorter byte string before longer)
        val unsortedByron = CborSet.of(listOf(300L, 24L, 2L), hasTag258 = true)
        val byronArray = unsortedByron.toDataItem(CardanoEra.BYRON) { CborInteger(it) }
        assertEquals(listOf<CborDataItem>(CborInteger(2), CborInteger(24), CborInteger(300)), byronArray.toList())
        val byronBytes = unsortedByron.encodeToByteArray(CardanoEra.BYRON) { CborInteger(it) }
        val decodedByron = CborSet.decode<Long>(byronBytes, CardanoEra.BYRON) { (it as CborInteger).longValueExact() }
        assertEquals(listOf(2L, 24L, 300L), decodedByron.toList())

        // 2. Rejects duplicate encoded items when era.rejectDuplicateSetElements is true
        val distinctDomainDupEncoded = CborSet.of(listOf("a", "A"), hasTag258 = true)
        for (strictSetEra in listOf(CardanoEra.BYRON, CardanoEra.CONWAY, CardanoEra.DIJKSTRA)) {
            assertFailsWith<CborException> {
                distinctDomainDupEncoded.toDataItem(strictSetEra) { CborInteger(1) }
            }
        }
        // Allowed in Shelley..Babbage where rejectDuplicateSetElements is false
        val babbageEncoded = CborSet.of(listOf("a", "A"), hasTag258 = false).toDataItem(CardanoEra.BABBAGE) { CborInteger(1) }
        assertEquals(2, babbageEncoded.size)

        // 3. No-era toDataItem defaults includeTag258 to hasTag258
        val untaggedSet = CborSet.of(listOf(1L, 2L), hasTag258 = false)
        assertEquals(null, untaggedSet.toDataItem { CborInteger(it) }.tag)
        val taggedSet = CborSet.of(listOf(1L, 2L), hasTag258 = true)
        assertEquals(CborSet.SET_TAG, taggedSet.toDataItem { CborInteger(it) }.tag?.tagNumber)

        // 4. Tag 258 era rules checked on toDataItem(era, includeTag258, ...)
        assertFailsWith<CborException> {
            untaggedSet.toDataItem(CardanoEra.BYRON, includeTag258 = false) { CborInteger(it) }
        }
        for (forbidTagEra in listOf(CardanoEra.SHELLEY, CardanoEra.ALLEGRA, CardanoEra.MARY, CardanoEra.ALONZO, CardanoEra.BABBAGE)) {
            assertFailsWith<CborException> {
                taggedSet.toDataItem(forbidTagEra, includeTag258 = true) { CborInteger(it) }
            }
        }
    }
}
