package technology.westberg.kotlinx.cbor.cardano.samples;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import technology.westberg.kotlinx.cbor.Cbor;
import technology.westberg.kotlinx.cbor.CborException;
import technology.westberg.kotlinx.cbor.cardano.CardanoCbor;
import technology.westberg.kotlinx.cbor.cardano.CardanoEra;
import technology.westberg.kotlinx.cbor.cardano.CborItemDecoder;
import technology.westberg.kotlinx.cbor.cardano.CborItemEncoder;
import technology.westberg.kotlinx.cbor.cardano.CborSet;
import technology.westberg.kotlinx.cbor.cardano.KeepRaw;
import technology.westberg.kotlinx.cbor.cardano.PlutusData;
import technology.westberg.kotlinx.cbor.cardano.UnitInterval;
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoTxInput;

public final class CardanoJavaSample {
    private CardanoJavaSample() {}

    public static void main(String[] args) throws CborException {
        PlutusData datum =
            PlutusData.constrOf(
                0L,
                PlutusData.I(BigInteger.valueOf(42L)),
                PlutusData.bytesOf(new byte[] {1, 2, 3})
            );
        byte[] datumBytes = datum.encodeToByteArray();
        PlutusData roundTripped = CardanoCbor.CONWAY.decodePlutusData(datumBytes);
        if (!datum.equals(roundTripped) || !datum.equals(PlutusData.fromJson(datum.toJson()))) {
            throw new AssertionError("PlutusData round-trip failed");
        }

        KeepRaw<PlutusData> rawTag24 =
            KeepRaw.decodeTag24(
                Cbor.DEFAULT.encodeToByteArray(KeepRaw.encodeTag24(datumBytes)),
                CardanoEra.CONWAY,
                item -> PlutusData.fromDataItem(item, CardanoEra.CONWAY)
            );
        if (!Arrays.equals(datumBytes, rawTag24.rawBytes())) {
            throw new AssertionError("KeepRaw Tag 24 slice mismatch");
        }

        CborItemEncoder<CardanoTxInput> encoder = CardanoTxInput::toDataItem;
        CborItemDecoder<CardanoTxInput> decoder = CardanoTxInput::fromDataItem;
        CardanoTxInput txInput = new CardanoTxInput(new byte[32], 1L);
        CborSet<CardanoTxInput> inputSet = CborSet.of(List.of(txInput));
        CborSet<CardanoTxInput> decodedSet =
            CardanoCbor.DIJKSTRA.decodeSet(inputSet.encodeToByteArray(encoder), decoder);
        UnitInterval threshold = CardanoCbor.CONWAY.decodeUnitInterval(UnitInterval.of(2L, 3L).encodeToByteArray());
        if (!decodedSet.toList().equals(List.of(txInput)) || threshold.getNumerator().longValueExact() != 2L) {
            throw new AssertionError("Cardano set or interval round-trip failed");
        }
    }
}
