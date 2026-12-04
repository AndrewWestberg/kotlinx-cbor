package technology.westberg.kotlinx.cbor.cardano;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import technology.westberg.kotlinx.cbor.CanonicalMode;
import technology.westberg.kotlinx.cbor.Cbor;
import technology.westberg.kotlinx.cbor.CborEncoderConfig;
import technology.westberg.kotlinx.cbor.CborException;
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer;
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoCredential;
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoTransaction;
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoTransactionReader;
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoTxBody;
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoTxInput;
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoWitnessSet;
import technology.westberg.kotlinx.cbor.cardano.ledger.DijkstraBlock;
import technology.westberg.kotlinx.cbor.cardano.ledger.DijkstraTransaction;
import technology.westberg.kotlinx.cbor.cardano.ledger.EbReferencesAnnouncement;
import technology.westberg.kotlinx.cbor.cardano.ledger.ExUnits;
import technology.westberg.kotlinx.cbor.cardano.ledger.LeiosCertificate;
import technology.westberg.kotlinx.cbor.model.CborArray;
import technology.westberg.kotlinx.cbor.model.CborByteString;
import technology.westberg.kotlinx.cbor.model.CborDataItem;
import technology.westberg.kotlinx.cbor.model.CborInteger;
import technology.westberg.kotlinx.cbor.model.CborMap;
import technology.westberg.kotlinx.cbor.model.CborSimpleValue;
import technology.westberg.kotlinx.cbor.model.CborTag;

public class PlutusSubtreeKeyTrackingJavaTest {
    private static byte[] hex(String hex) {
        return HexFormat.of().parseHex(hex);
    }

    private static byte[] bytesOfLen(int len, int seed) {
        byte[] out = new byte[len];
        for (int i = 0; i < len; i++) {
            out[i] = (byte) ((seed + i * 7) & 0xff);
        }
        return out;
    }

    private static CborByteString cborBytes(byte[] bytes) {
        return new CborByteString(LongByteBuffer.wrap(bytes));
    }

    private static CborDataItem buildPraosHeaderItem(long protoMajor) {
        CborArray vrfResult = new CborArray(List.of(cborBytes(bytesOfLen(64, 70)), cborBytes(bytesOfLen(80, 71))));
        CborArray opCert =
                new CborArray(
                        List.of(
                                cborBytes(bytesOfLen(32, 72)),
                                new CborInteger(12L),
                                new CborInteger(290L),
                                cborBytes(bytesOfLen(64, 73))));
        CborArray protoVersion = new CborArray(List.of(new CborInteger(protoMajor), new CborInteger(0L)));
        CborArray body =
                new CborArray(
                        List.of(
                                new CborInteger(10_500_000L),
                                new CborInteger(135_000_000L),
                                cborBytes(bytesOfLen(32, 74)),
                                cborBytes(bytesOfLen(32, 75)),
                                cborBytes(bytesOfLen(32, 76)),
                                vrfResult,
                                new CborInteger(16384L),
                                cborBytes(bytesOfLen(32, 77)),
                                opCert,
                                protoVersion));
        return new CborArray(List.of(body, cborBytes(bytesOfLen(448, 80))));
    }

    private static CborDataItem buildDijkstraHeaderItem() throws CborException {
        CborArray vrfResult = new CborArray(List.of(cborBytes(bytesOfLen(64, 11)), cborBytes(bytesOfLen(80, 12))));
        CborArray opCert =
                new CborArray(
                        List.of(
                                cborBytes(bytesOfLen(32, 13)),
                                new CborInteger(15L),
                                new CborInteger(420L),
                                cborBytes(bytesOfLen(64, 14))));
        CborArray versionInfo = new CborArray(List.of(new CborInteger(12L), new CborInteger(0x6e6f6465L)));
        CborDataItem ebField = new EbReferencesAnnouncement(bytesOfLen(32, 201), 4096L).toDataItem();
        CborArray body =
                new CborArray(
                        List.of(
                                new CborInteger(14_000_000L),
                                new CborInteger(190_000_000L),
                                cborBytes(bytesOfLen(32, 15)),
                                cborBytes(bytesOfLen(32, 16)),
                                cborBytes(bytesOfLen(32, 17)),
                                vrfResult,
                                new CborInteger(32768L),
                                cborBytes(bytesOfLen(32, 18)),
                                opCert,
                                versionInfo,
                                CborSimpleValue.TRUE,
                                ebField));
        return new CborArray(List.of(body, cborBytes(bytesOfLen(448, 19))));
    }

    @Test
    public void verifyJava21PlutusDuplicateMapKeyProofHarness() throws CborException {
        CborEncoderConfig rawEncConfig =
                new CborEncoderConfig(
                        CanonicalMode.NONE, false, false, false, true, false, false, true);

        byte[] dupMapA = hex("a2010a0114");
        byte[] dupMapB = hex("a20118630114");

        PlutusData parsedMapA = PlutusData.decode(dupMapA, CardanoEra.CONWAY);
        PlutusData parsedMapB = PlutusData.decode(dupMapB, CardanoEra.CONWAY);
        assertEquals(2, ((PlutusData.Map) parsedMapA).getEntries().size());
        assertEquals(2, ((PlutusData.Map) parsedMapB).getEntries().size());

        // Conway witness set with [dupMapA, dupMapB] in Tag 258 set + map redeemer with dupMapA
        CborArray taggedPlutusSet =
                new CborArray(
                        List.of(parsedMapA.toDataItem(), parsedMapB.toDataItem()),
                        new CborTag(CborSet.SET_TAG),
                        false);
        Map<CborDataItem, CborDataItem> conwayRedeemerEntries = new LinkedHashMap<>();
        conwayRedeemerEntries.put(
                new CborArray(List.of(new CborInteger(0L), new CborInteger(0L))),
                new CborArray(List.of(parsedMapA.toDataItem(), new ExUnits(10_000L, 25_000L).toDataItem())));
        Map<CborDataItem, CborDataItem> conwayWitsEntries = new LinkedHashMap<>();
        conwayWitsEntries.put(new CborInteger(4L), taggedPlutusSet);
        conwayWitsEntries.put(new CborInteger(5L), new CborMap(conwayRedeemerEntries));
        CborMap conwayWitsItem = new CborMap(conwayWitsEntries);
        byte[] dupWits = Cbor.encodeToByteArray(conwayWitsItem, rawEncConfig);

        CardanoTxInput txIn = new CardanoTxInput(bytesOfLen(32, 1), 0L);
        Map<CborDataItem, CborDataItem> txOutEntries = new LinkedHashMap<>();
        txOutEntries.put(new CborInteger(0L), cborBytes(bytesOfLen(57, 2)));
        txOutEntries.put(new CborInteger(1L), new CborInteger(2_000_000L));
        txOutEntries.put(
                new CborInteger(2L),
                new CborArray(List.of(new CborInteger(1L), KeepRaw.encodeTag24(dupMapA))));
        CborMap txOutItem = new CborMap(txOutEntries);

        Map<CborDataItem, CborDataItem> conwayBodyEntries = new LinkedHashMap<>();
        conwayBodyEntries.put(
                new CborInteger(0L),
                new CborArray(List.of(txIn.toDataItem()), new CborTag(CborSet.SET_TAG), false));
        conwayBodyEntries.put(new CborInteger(1L), new CborArray(List.of(txOutItem)));
        conwayBodyEntries.put(new CborInteger(2L), new CborInteger(200_000L));
        CborMap conwayBodyItem = new CborMap(conwayBodyEntries);

        CborArray conwayTxItem =
                new CborArray(List.of(conwayBodyItem, conwayWitsItem, CborSimpleValue.TRUE, CborSimpleValue.NULL));
        byte[] conwayTx = Cbor.encodeToByteArray(conwayTxItem, rawEncConfig);

        CborArray conwayUnwrappedBlock =
                new CborArray(
                        List.of(
                                buildPraosHeaderItem(10L),
                                new CborArray(List.of(conwayBodyItem)),
                                new CborArray(List.of(conwayWitsItem)),
                                new CborMap(),
                                new CborArray(List.of())));
        byte[] dupConwayBlock =
                Cbor.encodeToByteArray(
                        new CborArray(List.of(new CborInteger(7L), conwayUnwrappedBlock)), rawEncConfig);

        // Dijkstra body with key 24 required_top_level_guards containing dupMapA, witness set, tx, and block
        CardanoCredential guardCred = new CardanoCredential.KeyHash(bytesOfLen(28, 10));
        Map<CborDataItem, CborDataItem> guardsEntries = new LinkedHashMap<>();
        guardsEntries.put(guardCred.toDataItem(), parsedMapA.toDataItem());
        Map<CborDataItem, CborDataItem> dijkstraBodyEntries = new LinkedHashMap<>(conwayBodyEntries);
        dijkstraBodyEntries.put(new CborInteger(24L), new CborMap(guardsEntries));
        CborMap dijkstraBodyItem = new CborMap(dijkstraBodyEntries);
        byte[] dupDijkstraBody = Cbor.encodeToByteArray(dijkstraBodyItem, rawEncConfig);

        Map<CborDataItem, CborDataItem> dijkstraRedeemerEntries = new LinkedHashMap<>();
        dijkstraRedeemerEntries.put(
                new CborArray(List.of(new CborInteger(6L), new CborInteger(0L))),
                new CborArray(List.of(parsedMapB.toDataItem(), new ExUnits(10_000L, 25_000L).toDataItem())));
        Map<CborDataItem, CborDataItem> dijkstraWitsEntries = new LinkedHashMap<>();
        dijkstraWitsEntries.put(new CborInteger(4L), taggedPlutusSet);
        dijkstraWitsEntries.put(new CborInteger(5L), new CborMap(dijkstraRedeemerEntries));
        CborMap dijkstraWitsItem = new CborMap(dijkstraWitsEntries);

        CborArray dijkstraTxItem =
                new CborArray(List.of(dijkstraBodyItem, dijkstraWitsItem, CborSimpleValue.NULL, CborSimpleValue.TRUE));
        byte[] dupDijkstraTx = Cbor.encodeToByteArray(dijkstraTxItem, rawEncConfig);

        CborArray dijkstraBlockBody =
                new CborArray(
                        List.of(
                                new CborArray(List.of(dijkstraTxItem)),
                                new LeiosCertificate(bytesOfLen(128, 70), bytesOfLen(48, 71)).toDataItem(),
                                cborBytes(bytesOfLen(96, 72))));
        byte[] dupDijkstraBlock =
                Cbor.encodeToByteArray(
                        new CborArray(List.of(buildDijkstraHeaderItem(), dijkstraBlockBody)), rawEncConfig);

        // Babbage transaction with untagged set [dupMapA, dupMapB] (both ending in 1 -> 20)
        Map<CborDataItem, CborDataItem> babbageBodyEntries = new LinkedHashMap<>();
        babbageBodyEntries.put(new CborInteger(0L), new CborArray(List.of(txIn.toDataItem())));
        babbageBodyEntries.put(new CborInteger(1L), new CborArray(List.of(txOutItem)));
        babbageBodyEntries.put(new CborInteger(2L), new CborInteger(200_000L));
        Map<CborDataItem, CborDataItem> babbageWitsEntries = new LinkedHashMap<>();
        babbageWitsEntries.put(
                new CborInteger(4L),
                new CborArray(List.of(parsedMapA.toDataItem(), parsedMapB.toDataItem())));
        CborArray babbageTxItem =
                new CborArray(
                        List.of(
                                new CborMap(babbageBodyEntries),
                                new CborMap(babbageWitsEntries),
                                CborSimpleValue.TRUE,
                                CborSimpleValue.NULL));
        byte[] babbageTxBytes = Cbor.encodeToByteArray(babbageTxItem, rawEncConfig);
        CardanoCbor babbageCodec = CardanoCbor.BABBAGE;

        // Exact acceptance proof check lines:
        CardanoWitnessSet decodedWits = CardanoWitnessSet.decode(dupWits, CardanoEra.CONWAY);
        List<CardanoTransaction> conwayBlockTxs = CardanoTransactionReader.decodeBlockTransactions(dupConwayBlock);
        KeepRaw<CardanoTransaction> decodedConwayTx = CardanoTransaction.decode(conwayTx, CardanoEra.CONWAY);
        KeepRaw<CardanoTxBody> decodedDijkstraBody = CardanoTxBody.decodeKeepRaw(dupDijkstraBody, CardanoEra.DIJKSTRA);
        KeepRaw<DijkstraTransaction> decodedDijkstraTx = DijkstraTransaction.decodeBlockTransaction(dupDijkstraTx);
        KeepRaw<DijkstraBlock> decodedDijkstraBlock = DijkstraBlock.decode(dupDijkstraBlock);
        KeepRaw<CardanoTransaction> babbageKeepRawTx = babbageCodec.decodeKeepRaw(
            babbageTxBytes,
            item -> CardanoTransaction.fromDataItem(item, CardanoEra.BABBAGE)
        );
        assert babbageKeepRawTx.getValue().getWitnessSet().getPlutusData().size() == 2;

        assertEquals(2, decodedWits.getPlutusData().size());
        assertEquals(List.of(parsedMapA, parsedMapB), decodedWits.getPlutusData().stream().toList());
        assertEquals(1, conwayBlockTxs.size());
        assertEquals(2, conwayBlockTxs.getFirst().getWitnessSet().getPlutusData().size());
        assertEquals(2, decodedConwayTx.getValue().getWitnessSet().getPlutusData().size());
        assertNotNull(decodedDijkstraBody.getValue().getRequiredTopLevelGuards());
        assertEquals(parsedMapA, decodedDijkstraBody.getValue().getRequiredTopLevelGuards().get(guardCred));
        assertNotNull(decodedDijkstraBody.getValue().getRawFields().get(24L));
        assertEquals(2, decodedDijkstraTx.getValue().getWitnessSet().getPlutusData().size());
        assertEquals(
                2,
                decodedDijkstraBlock
                        .getValue()
                        .getBlockBody()
                        .getTransactions()
                        .getFirst()
                        .getValue()
                        .getWitnessSet()
                        .getPlutusData()
                        .size());
        assertEquals(2, babbageKeepRawTx.getValue().getWitnessSet().getPlutusData().size());
        assertEquals(
                List.of(parsedMapA, parsedMapB),
                babbageKeepRawTx.getValue().getWitnessSet().getPlutusData().stream().toList());

        // Non-Plutus duplicate keys in Conway and Dijkstra still throw CborException
        assertThrows(CborException.class, () -> CardanoCbor.CONWAY.decodeFull(dupMapA));
        assertThrows(CborException.class, () -> CardanoCbor.DIJKSTRA.decodeFull(dupMapA));
        CborMap dupTopLevelLedgerBody =
                CborMap.fromEntries(
                        List.of(
                                new kotlin.Pair<>(
                                        new CborInteger(0L),
                                        new CborArray(List.of(txIn.toDataItem()), new CborTag(CborSet.SET_TAG), false)),
                                new kotlin.Pair<>(new CborInteger(1L), new CborArray(List.of(txOutItem))),
                                new kotlin.Pair<>(new CborInteger(2L), new CborInteger(100_000L)),
                                new kotlin.Pair<>(new CborInteger(2L), new CborInteger(200_000L))));
        byte[] dupTopLevelLedgerBodyBytes = Cbor.encodeToByteArray(dupTopLevelLedgerBody, rawEncConfig);
        assertThrows(
                CborException.class,
                () -> CardanoTxBody.decodeKeepRaw(dupTopLevelLedgerBodyBytes, CardanoEra.CONWAY));
        assertThrows(
                CborException.class,
                () -> CardanoTxBody.decodeKeepRaw(dupTopLevelLedgerBodyBytes, CardanoEra.DIJKSTRA));
    }
}
