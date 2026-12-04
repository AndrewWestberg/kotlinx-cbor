package technology.westberg.kotlinx.cbor.samples;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import technology.westberg.kotlinx.cbor.Cbor;
import technology.westberg.kotlinx.cbor.CborEncoderConfig;
import technology.westberg.kotlinx.cbor.CborException;
import technology.westberg.kotlinx.cbor.CborGenerator;
import technology.westberg.kotlinx.cbor.CborParser;
import technology.westberg.kotlinx.cbor.CborTokenType;
import technology.westberg.kotlinx.cbor.canonical.CanonicalMap;
import technology.westberg.kotlinx.cbor.model.CborByteString;
import technology.westberg.kotlinx.cbor.model.CborDataItem;
import technology.westberg.kotlinx.cbor.model.CborDateTime;
import technology.westberg.kotlinx.cbor.model.CborEmbedded;
import technology.westberg.kotlinx.cbor.model.CborInteger;
import technology.westberg.kotlinx.cbor.model.CborMap;
import technology.westberg.kotlinx.cbor.model.CborRational;
import technology.westberg.kotlinx.cbor.model.CborTag;
import technology.westberg.kotlinx.cbor.model.CborTags;
import technology.westberg.kotlinx.cbor.model.CborTextString;
import technology.westberg.kotlinx.cbor.model.CborUri;

public final class CoreJavaSample {
    private CoreJavaSample() {}

    public static void main(String[] args) throws CborException {
        CanonicalMap canonical = new CanonicalMap();
        canonical.put(new CborTextString("count"), new CborInteger(99L));
        canonical.put(new CborInteger(7L), CborUri.encode(URI.create("https://example.com")));

        byte[] encoded = Cbor.CORE_DETERMINISTIC.encodeToByteArray(new CborMap(canonical));
        CborMap decoded = (CborMap) Cbor.CORE_DETERMINISTIC.decodeFull(encoded);
        if (decoded.getInt("count") != 99) {
            throw new AssertionError("Unexpected count");
        }

        Instant timestamp = Instant.parse("2026-01-01T00:00:00Z");
        CborDataItem taggedTime =
            CborTags.withOuterTag(CborDateTime.encodeStandardDateTime(timestamp), CborTag.SELF_DESCRIBED_CBOR);
        if (!CborTags.allTags(taggedTime).equals(List.of(CborTag.SELF_DESCRIBED_CBOR, CborTag.STANDARD_DATE_TIME))) {
            throw new AssertionError("Unexpected tag chain");
        }

        CborRational rational = new CborRational(2L, 5L);
        CborByteString embedded = CborEmbedded.encode(rational.toDataItem());
        if (!CborRational.fromDataItem(CborEmbedded.decode(embedded)).equals(rational)) {
            throw new AssertionError("Embedded rational round-trip failed");
        }

        ByteArrayOutputStream streamOut = new ByteArrayOutputStream();
        try (CborGenerator gen = CborGenerator.toOutputStream(streamOut, CborEncoderConfig.DEFAULT)) {
            gen.writeStartArrayBlocking(1L);
            gen.writeLongBlocking(42L);
            gen.writeEndArrayBlocking();
        }
        try (CborParser parser = CborParser.fromBytes(streamOut.toByteArray())) {
            if (parser.nextTokenBlocking() != CborTokenType.START_ARRAY ||
                parser.nextTokenBlocking() != CborTokenType.UNSIGNED_INTEGER ||
                parser.getLongValue() != 42L) {
                throw new AssertionError("Unexpected streamed tokens");
            }
        }
    }
}
