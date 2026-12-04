package technology.westberg.kotlinx.cbor.cardano.dsl.samples;

import technology.westberg.kotlinx.cbor.CborException;
import technology.westberg.kotlinx.cbor.cardano.CardanoCbor;
import technology.westberg.kotlinx.cbor.cardano.PositiveInterval;
import technology.westberg.kotlinx.cbor.cardano.UnitInterval;
import technology.westberg.kotlinx.cbor.cardano.dsl.CardanoDslHelpersKt;

public final class CardanoDslJavaSample {
    private CardanoDslJavaSample() {}

    public static void main(String[] args) throws CborException {
        UnitInterval quorum = CardanoDslHelpersKt.unitInterval(2L, 4L);
        PositiveInterval executionPrice = CardanoDslHelpersKt.positiveInterval(5L, 2L);

        UnitInterval decodedQuorum = CardanoCbor.CONWAY.decodeUnitInterval(quorum.encodeToByteArray());
        PositiveInterval decodedPrice = CardanoCbor.DIJKSTRA.decodePositiveInterval(executionPrice.encodeToByteArray());
        if (decodedQuorum.getNumerator().longValueExact() != 1L || decodedQuorum.getDenominator().longValueExact() != 2L) {
            throw new AssertionError("Expected reduced 1/2 UnitInterval");
        }
        if (!decodedPrice.equals(executionPrice)) {
            throw new AssertionError("Expected PositiveInterval round-trip");
        }
    }
}
