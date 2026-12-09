# kotlinx-cbor

A high-performance, RFC 8949-compliant CBOR streaming and buffer codec for Kotlin and Java 21+, with idiomatic Kotlin DSLs and an opt-in Cardano ledger and Plutus Data extension.

## Highlights

- **Full RFC 8949 & RFC 8742 Support**: Definite and indefinite-length containers, chunked byte/text strings, semantic tags (`0`/`1` date-time, `2`/`3` bignums, `24` embedded CBOR, `30` rationals, `32` URIs, `55799` self-described CBOR), shortest IEEE 754 float narrowing, configurable duplicate-key policies, and CBOR Sequences.
- **Deterministic & Canonical Encoding**: Built-in presets for **Core Deterministic** (RFC 8949 §4.2.1) and **Length-First Canonical** (RFC 7049 / Cardano) map ordering via `Cbor.CORE_DETERMINISTIC`, `Cbor.LENGTH_FIRST_CANONICAL`, and `CanonicalMap`.
- **>2 GiB Ready**: Backed by `LongByteBuffer` and `LongCircularByteBuffer` so multi-gigabyte CBOR inputs (such as full Cardano mainnet ledger snapshots) parse and stream without JVM `ByteArray` size limits.
- **Zero-Copy & Streaming**: Bounded pull parser (`CborParser`), streaming encoder (`CborGenerator`), bounded byte pipe (`CborBytePipe`), coroutine-native `CborChannel`, selective subtree materialization, and wire-lossless slice retention (`Cbor.rawBytesOrNull`, `KeepRaw<T>`).
- **Two-Way Diagnostic Notation (EDN)**: Human-readable inspection, debugging, and fixture authoring via `CborDiagnosticNotation` (`cbor -> diag` and `diag -> cbor`).
- **First-Class Java 21 API**: Strict Kotlin Explicit API mode, ABI compatibility tracking, checked `CborException` (`IOException`), `@JvmStatic` / `@JvmOverloads` factories, and automated `javac --release 21` consumer verification without requiring `--enable-preview`.
- **Opt-In Cardano Modules**: Era presets (`BYRON` through `DIJKSTRA`), `PlutusData` (with 64-byte chunking and detailed Plutus JSON), `KeepRaw<T>`, `CborSet` (Tag 258), `CborOrderedMap`, rational intervals (Tag 30), multi-era/Dijkstra ledger models, and `@CborDsl` Cardano builders.

## Modules

| Module | Maven Coordinates | Root Package | Guide | Dependencies |
| --- | --- | --- | --- | --- |
| **`:kotlinx-cbor`** | `technology.westberg:kotlinx-cbor` | `technology.westberg.kotlinx.cbor` | [kotlinx-cbor/README.md](kotlinx-cbor/README.md) | `kotlinx-coroutines-core`, `kotlin-stdlib` |
| **`:kotlinx-cbor-dsl`** | `technology.westberg:kotlinx-cbor-dsl` | `technology.westberg.kotlinx.cbor.dsl` | [kotlinx-cbor-dsl/README.md](kotlinx-cbor-dsl/README.md) | `:kotlinx-cbor`, `kotlin-stdlib` |
| **`:kotlinx-cbor-cardano`** | `technology.westberg:kotlinx-cbor-cardano` | `technology.westberg.kotlinx.cbor.cardano` | [kotlinx-cbor-cardano/README.md](kotlinx-cbor-cardano/README.md) | `:kotlinx-cbor`, `kotlin-stdlib` |
| **`:kotlinx-cbor-cardano-dsl`** | `technology.westberg:kotlinx-cbor-cardano-dsl` | `technology.westberg.kotlinx.cbor.cardano.dsl` | [kotlinx-cbor-cardano-dsl/README.md](kotlinx-cbor-cardano-dsl/README.md) | `:kotlinx-cbor-cardano`, `:kotlinx-cbor-dsl`, `kotlin-stdlib` |

`:kotlinx-cbor` and `:kotlinx-cbor-dsl` contain zero Cardano-specific domain types. `:kotlinx-cbor-dsl` exposes `:kotlinx-cbor` as an `api` dependency, and `:kotlinx-cbor-cardano-dsl` exposes both `:kotlinx-cbor-cardano` and `:kotlinx-cbor-dsl` as `api` dependencies.

## Installation

Requires **Java 21+** (`jvmTarget = 21`; no `--enable-preview` flags required).

The current development version is `0.2.0-SNAPSHOT` (latest Maven Central release: `0.1.0`). To test local `0.2.0-SNAPSHOT` artifacts from source without GPG keys, publish unsigned snapshots to `~/.m2/repository` and include `mavenLocal()` in your consumer build:

```bash
./gradlew publishToMavenLocal -PRELEASE_SIGNING_ENABLED=false
```

### Gradle (Kotlin DSL)

<!-- gradle-setup -->
```kotlin
repositories {
    mavenCentral()
    mavenLocal() // Needed when consuming local 0.2.0-SNAPSHOT builds
}

dependencies {
    // Core RFC 8949 CBOR codec
    implementation("technology.westberg:kotlinx-cbor:0.2.0-SNAPSHOT")

    // Optional: Idiomatic Kotlin CBOR DSL (brings in kotlinx-cbor transitively)
    implementation("technology.westberg:kotlinx-cbor-dsl:0.2.0-SNAPSHOT")

    // Optional: Cardano ledger, CDDL primitives, and Plutus Data (brings in kotlinx-cbor transitively)
    implementation("technology.westberg:kotlinx-cbor-cardano:0.2.0-SNAPSHOT")

    // Optional: Idiomatic Kotlin DSL for Cardano & Plutus Data (brings in cardano + dsl transitively)
    implementation("technology.westberg:kotlinx-cbor-cardano-dsl:0.2.0-SNAPSHOT")
}
```

### Maven

```xml
<dependency>
  <groupId>technology.westberg</groupId>
  <artifactId>kotlinx-cbor</artifactId>
  <version>0.2.0-SNAPSHOT</version>
</dependency>

<!-- Optional Kotlin CBOR DSL -->
<dependency>
  <groupId>technology.westberg</groupId>
  <artifactId>kotlinx-cbor-dsl</artifactId>
  <version>0.2.0-SNAPSHOT</version>
</dependency>

<!-- Optional Cardano module -->
<dependency>
  <groupId>technology.westberg</groupId>
  <artifactId>kotlinx-cbor-cardano</artifactId>
  <version>0.2.0-SNAPSHOT</version>
</dependency>

<!-- Optional Kotlin Cardano DSL -->
<dependency>
  <groupId>technology.westberg</groupId>
  <artifactId>kotlinx-cbor-cardano-dsl</artifactId>
  <version>0.2.0-SNAPSHOT</version>
</dependency>
```

## Quick Start

Every Kotlin and Java 21 snippet below is compiled against the public module APIs and executed in CI via `./gradlew runSamples verifyReadmeSamples`.

### Idiomatic Kotlin DSL (`:kotlinx-cbor-dsl`)

<!-- sample: kotlinx-cbor-dsl/src/samples/kotlin/technology/westberg/kotlinx/cbor/dsl/samples/QuickStartDslSample.kt -->
```kotlin
import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.dsl.cborEmbedded
import technology.westberg.kotlinx.cbor.dsl.cborMap
import technology.westberg.kotlinx.cbor.dsl.cborTagged
import technology.westberg.kotlinx.cbor.dsl.dateTime
import technology.westberg.kotlinx.cbor.dsl.encodeToByteArray
import technology.westberg.kotlinx.cbor.dsl.hex
import technology.westberg.kotlinx.cbor.dsl.rational
import technology.westberg.kotlinx.cbor.dsl.uri
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborTag
import technology.westberg.kotlinx.cbor.model.CborTags
import java.time.Instant

fun main() {
    val item =
        cborMap {
            put("name", "kotlinx-cbor")
            put("version", 2)
            put("created", dateTime(Instant.parse("2026-01-01T00:00:00Z")))
            put("homepage", uri("https://github.com/AndrewWestberg/kotlinx-cbor"))
            put("ratio", rational(1L, 3L))
            put("payload", hex("deadbeef"))
            putArray("tags") {
                text("rfc8949")
                text("streaming")
            }
        }

    val selfDescribed =
        cborTagged(CborTag.SELF_DESCRIBED_CBOR) {
            cborEmbedded { item }
        }
    check(CborTags.allTags(selfDescribed) == listOf(CborTag.SELF_DESCRIBED_CBOR, CborTag.ENCODED_CBOR))

    val bytes = item.encodeToByteArray(Cbor.CORE_DETERMINISTIC)
    val decoded = Cbor.CORE_DETERMINISTIC.decodeFull(bytes) as CborMap
    check(decoded.getString("name") == "kotlinx-cbor" && decoded.getInt("version") == 2)
}
```

### Core Model, Canonical Maps & Diagnostic Notation (`:kotlinx-cbor`)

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

### Streaming Parser, Generator & `CborChannel` (`:kotlinx-cbor`)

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

### Java 21 Usage (`:kotlinx-cbor`)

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

### Cardano Extension & DSL (`:kotlinx-cbor-cardano` & `:kotlinx-cbor-cardano-dsl`)

<!-- sample: kotlinx-cbor-cardano/src/samples/kotlin/technology/westberg/kotlinx/cbor/cardano/samples/CardanoCodecSample.kt -->
```kotlin
import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.cardano.CardanoCbor
import technology.westberg.kotlinx.cbor.cardano.CardanoEra
import technology.westberg.kotlinx.cbor.cardano.CborOrderedMap
import technology.westberg.kotlinx.cbor.cardano.CborSet
import technology.westberg.kotlinx.cbor.cardano.PlutusData
import technology.westberg.kotlinx.cbor.cardano.UnitInterval
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoTransactionReader
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoTxInput
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborSimpleValue

fun main() {
    val datum =
        PlutusData.constrOf(
            0L,
            PlutusData.I(42L),
            PlutusData.bytesOf(ByteArray(70) { 0xab.toByte() }),
        )
    val datumCbor = datum.encodeCanonicalToByteArray()
    val datumDecoded = CardanoCbor.CONWAY.decodePlutusData(datumCbor)
    val datumJson = datum.toJson(pretty = true)
    check(datumDecoded == datum && PlutusData.fromJson(datumJson) == datum)

    val set = CborSet.of(listOf(10L, 20L))
    val ordered = CborOrderedMap.ofNonEmpty(listOf("b" to 1L, "a" to 2L))
    val interval = UnitInterval.of(1L, 2L)
    check(CardanoCbor.DIJKSTRA.decodeUnitInterval(interval.encodeToByteArray()) == interval)
    check(set.size == 2 && ordered.size == 2)

    val txBodyMap = CborMap()
    txBodyMap.put(0L, CborArray(mutableListOf(CardanoTxInput(ByteArray(32), 0L).toDataItem())))
    val txOutputMap = CborMap()
    val enterpriseAddr = ByteArray(29) { if (it == 0) 0x61 else 0 }
    txOutputMap.put(0L, CborByteString(LongByteBuffer.wrap(enterpriseAddr)))
    txOutputMap.put(1L, CborInteger(2_000_000L))
    txBodyMap.put(1L, CborArray(mutableListOf(txOutputMap)))
    txBodyMap.put(2L, CborInteger(170_000L))
    val txTuple =
        CborArray(
            mutableListOf(txBodyMap, CborMap(), CborSimpleValue.TRUE, CborSimpleValue.NULL),
        )
    val txCborBytes = Cbor.DEFAULT.encodeToByteArray(txTuple)

    val rawTx = CardanoTransactionReader.decode(txCborBytes, CardanoEra.CONWAY)
    val exactTxBodyBytes = rawTx.value.body.rawBytes()
    check(exactTxBodyBytes.isNotEmpty() && rawTx.value.body.value.feeU64 == 170_000uL)
}
```

Available era presets on `CardanoEra` and `CardanoCbor`: `BYRON`, `SHELLEY`, `ALLEGRA`, `MARY`, `ALONZO`, `BABBAGE`, `CONWAY`, and `DIJKSTRA` (including Dijkstra sub-transactions, guards, Plutus V4, and Leios/Peras blocks). See [kotlinx-cbor-cardano/README.md](kotlinx-cbor-cardano/README.md) and [kotlinx-cbor-cardano-dsl/README.md](kotlinx-cbor-cardano-dsl/README.md) for dedicated Cardano guides.

## Scope Boundaries

`kotlinx-cbor` is intentionally focused on CBOR parsing, encoding, and Cardano CBOR/ledger data models:

- **No cryptographic hashing**: Blake2b-256 or other digests are out of scope; hash `KeepRaw.rawBytes()` / `KeepRaw.rawSlice` externally.
- **No Ouroboros networking**: Node-to-Node (N2N) and Node-to-Client (N2C) networking and multiplexing are out of scope.
- **No generic JSON or untyped object-graph serialization**: Human-readable inspection uses two-way CBOR Diagnostic Notation (`CborDiagnosticNotation`). Only `PlutusData` implements Cardano's detailed Plutus JSON schema.

## Building & Testing

Java 21 is required.

```bash
# Install the tracked ktlint + line-endings Git pre-commit hook on a fresh clone
./gradlew installKtlintGitPreCommitHook

# Run full verification (buildSrc checks, unit tests, README sample execution/sync, packaging tests, ABI check, Dokka, staged Maven checks)
./gradlew :buildSrc:check check -PisGithubActions --build-cache --configuration-cache --continue

# Compile & execute all Kotlin/Java 21 README samples and verify snippet parity directly
./gradlew runSamples verifyReadmeSamples -PisGithubActions --build-cache --configuration-cache

# Formatting & line-ending checks
./gradlew ktlintCheck :buildSrc:ktlintCheck -PisGithubActions --build-cache --configuration-cache
./gradlew ktlintFormat :buildSrc:ktlintFormat

# ABI compatibility verification & baseline updates
./gradlew checkKotlinAbi -PisGithubActions --build-cache --configuration-cache
./gradlew updateKotlinAbi -PisGithubActions

# Dedicated Cardano ledger snapshot tests (guild & preprod; add -PmainnetFixture for 512 MiB heap mainnet verification)
./gradlew ledgerTest -PisGithubActions --build-cache --configuration-cache --continue
./gradlew ledgerTest -PisGithubActions -PledgerDir=/path/to/ledgers --configuration-cache --continue
```

### API Documentation (Dokka & Javadoc)

All public APIs across all four modules are enforced with Dokka `reportUndocumented = true` and `failOnWarning = true` across both HTML and Javadoc publications:

```bash
# Generate aggregated multi-module Dokka HTML into build/dokka/html/index.html
./gradlew dokkaGeneratePublicationHtml -PisGithubActions --build-cache --configuration-cache

# Generate per-module Javadoc JARs across all published modules
./gradlew javadocJar -PisGithubActions --build-cache --configuration-cache
```

### Running Local Benchmarks

Compare `CborChannel`, bounded streaming, `CborParser` token streaming, and an optional local `cbortree` JAR on synthetic and ledger workloads:

```bash
./gradlew -PisGithubActions \
  -PcbortreeJar=../cbortree/build/libs/cbortree-0.5.0-NEWM-SNAPSHOT.jar \
  :kotlinx-cbor:cborBenchmark \
  '-PbenchmarkArgs=--mode=generated --size=10000 --warmup=15 --measurements=9 --iterations=50' \
  '-PbenchmarkJvmArgs=--enable-preview -XX:+UseG1GC'
```

Supported `--mode` values: `generated`, `guild`, `preprod`, `mainnet`, and `file` (with `--file=/path/to/input.cbor`).

## License

Licensed under the [Apache License, Version 2.0](LICENSE).
