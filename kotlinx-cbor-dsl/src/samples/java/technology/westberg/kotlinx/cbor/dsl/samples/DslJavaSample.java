package technology.westberg.kotlinx.cbor.dsl.samples;

import java.time.Instant;
import technology.westberg.kotlinx.cbor.Cbor;
import technology.westberg.kotlinx.cbor.CborException;
import technology.westberg.kotlinx.cbor.dsl.CborValueFactoriesKt;
import technology.westberg.kotlinx.cbor.model.CborByteString;
import technology.westberg.kotlinx.cbor.model.CborDataItem;
import technology.westberg.kotlinx.cbor.model.CborDateTime;
import technology.westberg.kotlinx.cbor.model.CborMap;

public final class DslJavaSample {
    private DslJavaSample() {}

    public static void main(String[] args) throws CborException {
        CborByteString payload = CborValueFactoriesKt.hex("deadbeef");
        CborDataItem created = CborValueFactoriesKt.dateTime(Instant.parse("2026-01-01T00:00:00Z"));

        CborMap map = new CborMap();
        map.put("payload", payload);
        map.put("created", created);

        byte[] encoded = Cbor.CORE_DETERMINISTIC.encodeToByteArray(map);
        CborMap decoded = (CborMap) Cbor.CORE_DETERMINISTIC.decodeFull(encoded);
        if (decoded.getBytes("payload").length != 4) {
            throw new AssertionError("Expected 4-byte payload");
        }
        if (!CborDateTime.decodeInstant(decoded.get("created")).equals(Instant.parse("2026-01-01T00:00:00Z"))) {
            throw new AssertionError("Unexpected timestamp");
        }
    }
}
