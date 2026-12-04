# `:kotlinx-cbor`

Core RFC 8949 and RFC 8742 CBOR streaming, >2 GiB buffer, canonical map, semantic tag, and two-way diagnostic notation (`cbor-diag`) codec for Kotlin and Java 21+.

`:kotlinx-cbor` contains **zero** Cardano-specific domain types. For idiomatic Kotlin builder and streaming DSLs, see [../kotlinx-cbor-dsl/README.md](../kotlinx-cbor-dsl/README.md). For Cardano ledger and Plutus Data types, see [../kotlinx-cbor-cardano/README.md](../kotlinx-cbor-cardano/README.md).

## Installation

Requires **Java 21+** (`jvmTarget = 21`; no `--enable-preview` flags required).

To publish and consume unsigned `0.2.0-SNAPSHOT` artifacts locally without GPG signing keys:

```bash
./gradlew publishToMavenLocal -PRELEASE_SIGNING_ENABLED=false
```

### Gradle (Kotlin DSL)

<!-- gradle-setup -->
```kotlin
repositories {
    mavenCentral()
    mavenLocal()
}

dependencies {
    implementation("technology.westberg:kotlinx-cbor:0.2.0-SNAPSHOT")
}
```

### Maven

```xml
<dependency>
  <groupId>technology.westberg</groupId>
  <artifactId>kotlinx-cbor</artifactId>
  <version>0.2.0-SNAPSHOT</version>
</dependency>
```

## Packages

| Package | Summary |
| --- | --- |
| `technology.westberg.kotlinx.cbor` | High-level `Cbor` codecs (`DEFAULT`, `CORE_DETERMINISTIC`, `LENGTH_FIRST_CANONICAL`), pull parser (`CborParser`, `CborTokenType`, `CborBytePipe`), streaming encoder (`CborGenerator`), coroutine-native `CborChannel`, configs (`CborDecoderConfig`, `CborEncoderConfig`), and checked `CborException`. |
| `technology.westberg.kotlinx.cbor.buffer` | 64-bit indexed `LongByteBuffer` and `LongCircularByteBuffer` enabling >2 GiB CBOR inputs and bounded coroutine streaming without JVM `ByteArray` size limits. |
| `technology.westberg.kotlinx.cbor.canonical` | `CanonicalMap`, `CanonicalMapBuilder`, `coreDeterministicMapOf`, and `lengthFirstCanonicalMapOf` for RFC 8949 §4.2.1 Core Deterministic and RFC 7049 Length-First Canonical sorting. |
| `technology.westberg.kotlinx.cbor.model` | `CborDataItem` AST (`CborInteger`, `CborByteString`, `CborTextString`, `CborArray`, `CborMap`, `CborFloat`, `CborSimpleValue`), nested `CborTag` chains (`CborTags`), semantic wrappers (`CborDateTime` Tag 0/1, `CborBignum` Tag 2/3, `CborEmbedded` Tag 24, `CborRational` Tag 30, `CborUri` Tag 32), and two-way `CborDiagnosticNotation`. |

## Usage Examples

### Canonical Maps, Sequences & Diagnostic Notation (Kotlin)

<!-- sample: kotlinx-cbor/src/samples/kotlin/technology/westberg/kotlinx/cbor/samples/CoreModelSample.kt -->
```kotlin
import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.canonical.coreDeterministicMapOf
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborDiagnosticNotation
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborTextString

fun main() {
    val tags = CborArray(mutableListOf<CborDataItem>(CborTextString("rfc8949"), CborTextString("streaming")))
    val canonical =
        coreDeterministicMapOf(
            CborTextString("name") to CborTextString("kotlinx-cbor"),
            CborTextString("version") to CborInteger(2L),
            CborTextString("tags") to tags,
        )
    val document = CborMap(canonical)

    val wireBytes = Cbor.CORE_DETERMINISTIC.encodeToByteArray(document)
    val decoded = Cbor.CORE_DETERMINISTIC.decodeFull(wireBytes) as CborMap
    check(decoded.getString("name") == "kotlinx-cbor")
    check(decoded.getInt("version") == 2)

    val parsedDiag = Cbor.parseDiagnostic("""{"a": 1, "b": h'deadbeef', "c": [true, null]}""")
    val diagBytes = Cbor.CORE_DETERMINISTIC.encodeToByteArray(parsedDiag)
    val formatted = Cbor.formatDiagnostic(Cbor.decodeFull(diagBytes))
    check("deadbeef" in formatted)

    val first = Cbor.decodeFirst(wireBytes + diagBytes)
    val sequence = Cbor.decodeSequence(wireBytes + diagBytes)
    val ednSequence = CborDiagnosticNotation.parseSequence("1, 'hello', b64'AQID'")
    check(first.item == document && sequence.size == 2 && ednSequence.size == 3)
}
```

### Streaming `CborGenerator`, `CborParser` & Coroutine `CborChannel` (Kotlin)

<!-- sample: kotlinx-cbor/src/samples/kotlin/technology/westberg/kotlinx/cbor/samples/StreamingCodecSample.kt -->
```kotlin
import kotlinx.coroutines.runBlocking
import technology.westberg.kotlinx.cbor.CborChannel
import technology.westberg.kotlinx.cbor.CborDecoderConfig
import technology.westberg.kotlinx.cbor.CborEncoderConfig
import technology.westberg.kotlinx.cbor.CborGenerator
import technology.westberg.kotlinx.cbor.CborParser
import technology.westberg.kotlinx.cbor.CborTokenType
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.model.CborArray
import java.io.ByteArrayOutputStream

fun main() =
    runBlocking {
        val out = ByteArrayOutputStream()
        CborGenerator.toOutputStream(out, CborEncoderConfig.DEFAULT).use { gen ->
            gen.writeStartArrayBlocking(2L)
            gen.writeTextStringBlocking("slot")
            gen.writeLongBlocking(42L)
            gen.writeEndArrayBlocking()
        }
        val encoded = out.toByteArray()

        CborParser.fromBytes(encoded, CborDecoderConfig.DEFAULT).use { parser ->
            check(parser.nextTokenBlocking() == CborTokenType.START_ARRAY)
            check(parser.nextTokenBlocking() == CborTokenType.TEXT_STRING)
            check(parser.readTextBlocking() == "slot")
            check(parser.nextTokenBlocking() == CborTokenType.UNSIGNED_INTEGER)
            check(parser.longValue == 42L)
            check(parser.nextTokenBlocking() == CborTokenType.END_ARRAY)
        }

        val channel = CborChannel(256L)
        channel.write(LongByteBuffer.wrap(encoded))
        channel.close()
        val streamed = channel.readFull() as CborArray
        check(streamed.getString(0) == "slot" && streamed.getLong(1) == 42L)
    }
```

### Semantic Tags & Nested Tag Chains (Kotlin)

Note that `CborTag(tagNumber, innerTag)` wraps `innerTag` closer to the enclosed `CborDataItem` (`CborTags.withOuterTag(item, outerTag)` prepends an outer tag cleanly):

<!-- sample: kotlinx-cbor/src/samples/kotlin/technology/westberg/kotlinx/cbor/samples/SemanticTagsSample.kt -->
```kotlin
import technology.westberg.kotlinx.cbor.model.CborDateTime
import technology.westberg.kotlinx.cbor.model.CborEmbedded
import technology.westberg.kotlinx.cbor.model.CborRational
import technology.westberg.kotlinx.cbor.model.CborTag
import technology.westberg.kotlinx.cbor.model.CborTags
import technology.westberg.kotlinx.cbor.model.CborTextString
import technology.westberg.kotlinx.cbor.model.CborUri
import java.net.URI
import java.time.Instant

fun main() {
    val instant = Instant.parse("2026-01-01T00:00:00Z")
    val rfc3339Bytes = CborDateTime.encodeStandardDateTimeToByteArray(instant)
    val epochBytes = CborDateTime.encodeEpochDateTimeToByteArray(instant)
    check(CborDateTime.decodeInstant(rfc3339Bytes) == instant)
    check(CborDateTime.decodeEpochInstant(epochBytes) == instant)

    val endpoint = URI.create("https://example.com/cbor")
    val uriItem = CborUri.encode(endpoint)
    val selfDescribed = CborTags.withOuterTag(uriItem, CborTag.SELF_DESCRIBED_CBOR)
    val explicitChain = CborTextString(endpoint.toString(), CborTag(CborTag.URI, CborTag(CborTag.SELF_DESCRIBED_CBOR)))
    check(selfDescribed == explicitChain)
    check(CborTags.allTags(selfDescribed) == listOf(CborTag.SELF_DESCRIBED_CBOR, CborTag.URI))
    check(CborUri.decode(CborTags.untag(selfDescribed)) == endpoint)

    val rational = CborRational(1L, 3L)
    val embedded = CborEmbedded.encode(rational.toDataItem())
    val decodedRational = CborRational.fromDataItem(CborEmbedded.decode(embedded))
    check(decodedRational == rational)
}
```

### Java 21 Interop

All public factories and streaming methods expose checked `CborException` (`IOException`) and `@JvmStatic` / `@JvmOverloads` entrypoints for standard `javac --release 21` callers:

<!-- sample: kotlinx-cbor/src/samples/java/technology/westberg/kotlinx/cbor/samples/CoreJavaSample.java -->
```java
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
```
