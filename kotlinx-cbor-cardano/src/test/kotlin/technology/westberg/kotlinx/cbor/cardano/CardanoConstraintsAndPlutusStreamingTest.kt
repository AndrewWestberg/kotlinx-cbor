package technology.westberg.kotlinx.cbor.cardano

import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborBytePipe
import technology.westberg.kotlinx.cbor.CborDecoderConfig
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.CborGenerator
import technology.westberg.kotlinx.cbor.CborParser
import technology.westberg.kotlinx.cbor.CborStreamConstraints
import technology.westberg.kotlinx.cbor.DuplicateMapKeyPolicy
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoTxBody
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoTxInput
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoTxOutput
import technology.westberg.kotlinx.cbor.cardano.ledger.MultiEraHeaderEnvelope
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborTag
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class CardanoConstraintsAndPlutusStreamingTest {
    @Test
    fun `all CardanoEra presets enforce CborStreamConstraints DEFAULT and prevent 5-byte preallocation OOM`() {
        val bstrBomb = "5a10000000".hexToByteArray()
        val tstrBomb = "7a10000000".hexToByteArray()

        for (era in CardanoEra.entries) {
            val constraints = era.decoderConfig.streamConstraints
            assertEquals(CborStreamConstraints.DEFAULT, constraints, "Mismatch on $era")
            assertEquals(1000, constraints.maxNestingDepth)
            assertEquals(65_536, constraints.maxPreallocationBytes)

            val codec = CardanoCbor(era)
            assertFailsWith<CborException> { codec.decodeFull(bstrBomb) }
            assertFailsWith<CborException> { codec.decodeFull(tstrBomb) }
            assertFailsWith<CborException> { PlutusData.decode(bstrBomb, era) }
        }
    }

    @Test
    fun `PlutusData Map preserves duplicate keys and exact entry order across streaming and DataItem codecs`() {
        val dupKey = PlutusData.B("token".encodeToByteArray())
        val nestedDupMap =
            PlutusData.Map(
                listOf(
                    PlutusData.I(1L) to PlutusData.I(10L),
                    PlutusData.I(2L) to PlutusData.I(20L),
                    PlutusData.I(1L) to PlutusData.I(30L),
                ),
            )
        val datumWithDuplicates =
            PlutusData.constrOf(
                0L,
                PlutusData.Map(
                    listOf(
                        dupKey to PlutusData.I(100L),
                        PlutusData.B("other".encodeToByteArray()) to nestedDupMap,
                        dupKey to PlutusData.I(200L),
                        dupKey to PlutusData.listOf(PlutusData.I(-1L), PlutusData.B(ByteArray(70) { it.toByte() })),
                    ),
                ),
            )

        for (indefLists in listOf(false, true)) {
            // 1. encodeToByteArray + decode across Plutus-supporting CardanoEras (and rejected pre-Alonzo)
            val wire = datumWithDuplicates.encodeToByteArray(indefiniteNonEmptyLists = indefLists)
            for (era in CardanoEra.entries) {
                if (!era.supportsPlutus) {
                    assertFailsWith<CborException>("Expected pre-Alonzo rejection in $era") {
                        PlutusData.decode(wire, era)
                    }
                    continue
                }
                val decoded = PlutusData.decode(wire, era)
                assertEquals(datumWithDuplicates, decoded, "Round-trip failed for $era (indef=$indefLists)")
                val topMap = decoded.let { (it as PlutusData.Constr).fields[0] as PlutusData.Map }
                assertEquals(4, topMap.entries.size)
                assertEquals(PlutusData.I(100L), topMap.entries[0].second)
                assertEquals(PlutusData.I(200L), topMap.entries[2].second)
                val innerMap = topMap.entries[1].second as PlutusData.Map
                assertEquals(3, innerMap.entries.size)
            }

            // 2. LongByteBuffer encode + decode
            val encodedBuf = datumWithDuplicates.encode(indefiniteNonEmptyLists = indefLists)
            assertEquals(datumWithDuplicates, PlutusData.decode(encodedBuf))
            assertEquals(0L, encodedBuf.remaining())

            // 3. CardanoCbor.decodePlutusData
            assertEquals(datumWithDuplicates, CardanoCbor.CONWAY.decodePlutusData(wire))

            // 4. toDataItem + fromDataItem preserves duplicate keys via CborMap.fromEntries / entryPairs
            val dataItem = datumWithDuplicates.toDataItem(indefiniteNonEmptyLists = indefLists)
            val mapItem = (dataItem as CborArray)[0] as CborMap
            assertEquals(4, mapItem.entryPairs.size)
            assertEquals(datumWithDuplicates, PlutusData.fromDataItem(dataItem))

            // 5. Cbor.decodeFull with KEEP_ALL -> PlutusData.fromDataItem
            val treeDecoded =
                Cbor.decodeFull(
                    wire,
                    CardanoEra.CONWAY.decoderConfig.copy(duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL),
                )
            assertEquals(datumWithDuplicates, PlutusData.fromDataItem(treeDecoded, CardanoEra.CONWAY))

            // 6. Streaming writeTo / readFrom over a tiny 32-byte CborBytePipe without building CborMap
            runBlocking {
                val pipe = CborBytePipe(32)
                val gen = CborGenerator(pipe, config = technology.westberg.kotlinx.cbor.CborEncoderConfig(allowDuplicateMapKeys = true), closePipeOnClose = true)
                val parser =
                    CborParser(
                        pipe,
                        CardanoEra.CONWAY.decoderConfig.copy(
                            duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL,
                            mapKeyTracking = technology.westberg.kotlinx.cbor.MapKeyTracking.NONE,
                        ),
                    )
                val streamed =
                    coroutineScope {
                        launch {
                            datumWithDuplicates.writeTo(gen, indefiniteNonEmptyLists = indefLists)
                            gen.closeSuspend()
                        }
                        PlutusData.readFrom(parser, CardanoEra.CONWAY)
                    }
                assertEquals(datumWithDuplicates, streamed)
            }
        }

        // Distinct entry order or duplicate count is reflected in equals/hashCode
        val deduplicated =
            PlutusData.Map(
                listOf(
                    PlutusData.I(1L) to PlutusData.I(30L),
                    PlutusData.I(2L) to PlutusData.I(20L),
                ),
            )
        assertNotEquals(nestedDupMap, deduplicated)

        // Trailing bytes after PlutusData are rejected
        val validBytes = PlutusData.I(42L).encodeToByteArray()
        assertFailsWith<CborException> {
            PlutusData.decode(validBytes + byteArrayOf(0x00))
        }
    }

    @Test
    fun `deep PlutusData AST honors default 1000 depth cap and round-trips at depth 3000 when UNBOUNDED`() {
        var deep: PlutusData = PlutusData.I(7L)
        repeat(1500) {
            deep = PlutusData.constrOf(0L, deep)
        }
        val wire = deep.encodeToByteArray()

        // Default maxNestingDepth = 1000 rejects 1500-deep Constr chain
        assertFailsWith<CborException> {
            PlutusData.decode(wire)
        }

        // UNBOUNDED decodes, converts to/from DataItem, and computes equals/hashCode without StackOverflowError
        val unboundedCfg =
            CardanoEra.CONWAY.decoderConfig.copy(streamConstraints = CborStreamConstraints.UNBOUNDED)
        val decoded = PlutusData.decode(wire, unboundedCfg)
        assertEquals(deep, decoded)
        assertEquals(deep.hashCode(), decoded.hashCode())
        assertEquals(deep, PlutusData.fromDataItem(deep.toDataItem()))
    }

    @Test
    fun `KeepRaw CardanoCbor and ledger decoders enforce custom CborDecoderConfig and maxMessageBytes`() {
        // Non-preferred integer width: 24_2 (0x1a00000018 = 5 bytes)
        val nonPreferredBytes = "1a00000018".hexToByteArray()
        val strictPreferredCfg =
            CardanoEra.CONWAY.decoderConfig.copy(requirePreferredSerialization = true)

        // Default Conway accepts non-preferred integer width and retains exact 5-byte slice
        val laxKeepRaw = KeepRaw.decodeFull(nonPreferredBytes, CardanoEra.CONWAY) { (it as CborInteger).value.toLong() }
        assertEquals(24L, laxKeepRaw.value)
        assertContentEquals(nonPreferredBytes, laxKeepRaw.rawBytes())

        // Custom config with requirePreferredSerialization = true rejects non-preferred integer in KeepRaw & CardanoCbor
        assertFailsWith<CborException> {
            KeepRaw.decodeFull(nonPreferredBytes, strictPreferredCfg) { it }
        }
        val strictCardanoCbor = CardanoCbor(era = CardanoEra.CONWAY, decoderConfig = strictPreferredCfg)
        assertFailsWith<CborException> {
            strictCardanoCbor.decodeFull(nonPreferredBytes)
        }
        assertFailsWith<CborException> {
            strictCardanoCbor.decodeKeepRaw(nonPreferredBytes) { it }
        }

        // maxMessageBytes enforcement on KeepRaw (decodeFull, decodeFirst, decodeTag24, decodeEmbeddedTag24, toDataItem)
        assertFailsWith<CborException> {
            KeepRaw.decodeFull(nonPreferredBytes, CardanoEra.CONWAY.decoderConfig, maxMessageBytes = 4L) { it }
        }
        val okKeepRaw =
            KeepRaw.decodeFull(nonPreferredBytes, CardanoEra.CONWAY.decoderConfig, maxMessageBytes = 5L) {
                (it as CborInteger).value.toLong()
            }
        assertEquals(24L, okKeepRaw.value)
        assertFailsWith<CborException> {
            okKeepRaw.toDataItem(CardanoEra.CONWAY.decoderConfig, maxMessageBytes = 4L)
        }

        val seqBytes = (nonPreferredBytes.toHexString() + "01").hexToByteArray()
        assertFailsWith<CborException> {
            KeepRaw.decodeFirst(LongByteBuffer.wrap(seqBytes), CardanoEra.CONWAY.decoderConfig, maxMessageBytes = 4L) { it }
        }
        val seqBuf = LongByteBuffer.wrap(seqBytes)
        val firstOk = KeepRaw.decodeFirst(seqBuf, CardanoEra.CONWAY.decoderConfig, maxMessageBytes = 5L) { (it as CborInteger).value.toLong() }
        assertEquals(24L, firstOk.value)
        assertEquals(1L, seqBuf.remaining())

        // Tag 24 maxMessageBytes and nested depth enforcement
        val tag24Bytes = Cbor.encodeToByteArray(KeepRaw.encodeTag24(nonPreferredBytes))
        assertFailsWith<CborException> {
            KeepRaw.decodeTag24(tag24Bytes, CardanoEra.CONWAY.decoderConfig, CardanoEra.CONWAY, maxMessageBytes = 4L) { it }
        }
        assertFailsWith<CborException> {
            KeepRaw.decodeTag24(tag24Bytes, strictPreferredCfg, CardanoEra.CONWAY) { it }
        }
        val tag24Item = Cbor.decodeFull(tag24Bytes)
        assertFailsWith<CborException> {
            KeepRaw.decodeEmbeddedTag24(tag24Item, CardanoEra.CONWAY.decoderConfig, CardanoEra.CONWAY, maxMessageBytes = 4L) { it }
        }

        // Nested Tag 24 depth propagation through KeepRaw.decodeEmbeddedTag24
        val shallowCfg =
            CardanoEra.CONWAY.decoderConfig.copy(
                streamConstraints = CborStreamConstraints(maxNestingDepth = 6),
            )
        val deepInner = Cbor.encodeToByteArray(Cbor.decodeFull(("81".repeat(5) + "00").hexToByteArray()))
        val wrappedOuter =
            Cbor.encodeToByteArray(
                CborArray(
                    mutableListOf(
                        CborArray(
                            mutableListOf(
                                CborByteString(LongByteBuffer.wrap(deepInner), tag = CborTag(CborTag.ENCODED_CBOR)),
                            ),
                        ),
                    ),
                ),
            )
        val outerParsed = Cbor.decodeFull(wrappedOuter, shallowCfg) as CborArray
        val innerTag24 = (outerParsed[0] as CborArray)[0]
        assertFailsWith<CborException> {
            KeepRaw.decodeEmbeddedTag24(innerTag24, shallowCfg, CardanoEra.CONWAY) { it }
        }

        // CardanoCbor maxMessageBytes enforcement across domain decoders
        val cappedCbor = CardanoCbor(era = CardanoEra.CONWAY, maxMessageBytes = 4L)
        assertFailsWith<CborException> { cappedCbor.decodeFull(nonPreferredBytes) }
        assertFailsWith<CborException> { cappedCbor.decodeFirst(nonPreferredBytes) }
        assertFailsWith<CborException> { cappedCbor.decodeSequence(nonPreferredBytes) }
        assertFailsWith<CborException> { cappedCbor.decodePlutusData(nonPreferredBytes) }
        assertFailsWith<CborException> { cappedCbor.decodeKeepRaw(nonPreferredBytes) { it } }

        // CardanoTxBody.decodeKeepRaw and MultiEraHeaderEnvelope.decode honor custom config & maxMessageBytes
        val txHash = ByteArray(32) { (it + 1).toByte() }
        val addr = ByteArray(29) { 0x61 }
        val txBodyMap =
            CborMap(
                linkedMapOf(
                    CborInteger(0) to CborSet.of(listOf(CardanoTxInput(txHash, 0L))).toDataItem(true) { it.toDataItem() },
                    CborInteger(1) to
                        CborArray(
                            mutableListOf(
                                CborArray(mutableListOf(CborByteString(LongByteBuffer.wrap(addr)), CborInteger(2_000_000L))),
                            ),
                        ),
                    CborInteger(2) to CborInteger(170_000L),
                ),
            )
        val txBodyBytes = Cbor.encodeToByteArray(txBodyMap, CardanoEra.CONWAY.encoderConfig)
        val decodedBody = CardanoTxBody.decodeKeepRaw(txBodyBytes, CardanoEra.CONWAY.decoderConfig, CardanoEra.CONWAY)
        assertEquals(170_000L.toBigInteger(), decodedBody.value.fee)
        assertTrue(txBodyBytes.size > 10)
        assertFailsWith<CborException> {
            CardanoTxBody.decodeKeepRaw(txBodyBytes, CardanoEra.CONWAY.decoderConfig, CardanoEra.CONWAY, maxMessageBytes = 10L)
        }
        assertFailsWith<CborException> {
            MultiEraHeaderEnvelope.decode(txBodyBytes, CardanoEra.BYRON.decoderConfig, maxMessageBytes = 4L)
        }
    }
}
