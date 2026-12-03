# kotlinx-cbor

A high-performance, RFC 8949-compliant CBOR streaming and buffer codec for Kotlin and Java 21+, with an opt-in Cardano ledger and Plutus Data extension module.

## Highlights

- **Full RFC 8949 & RFC 8742 Support**: Definite and indefinite-length containers, chunked byte/text strings, semantic tags (`0`/`1` date-time, `2`/`3` bignums, `24` embedded CBOR, `30` rationals, `32` URIs, `55799` self-described CBOR), shortest IEEE 754 float narrowing, configurable duplicate-key policies, and CBOR Sequences.
- **Deterministic & Canonical Encoding**: Built-in presets for **Core Deterministic** (RFC 8949 §4.2.1) and **Length-First Canonical** (RFC 7049 / Cardano) map ordering via `Cbor.CORE_DETERMINISTIC`, `Cbor.LENGTH_FIRST_CANONICAL`, and `CanonicalMap`.
- **>2 GiB Ready**: Backed by `LongByteBuffer` and `LongCircularByteBuffer` so multi-gigabyte CBOR inputs (such as full Cardano mainnet ledger snapshots) parse and stream without JVM `ByteArray` size limits.
- **Zero-Copy & Streaming**: Bounded pull parser (`CborParser`), streaming encoder (`CborGenerator`), bounded byte pipe (`CborBytePipe`), coroutine-native `CborChannel`, selective subtree materialization, and wire-lossless slice retention (`Cbor.rawBytesOrNull`, `KeepRaw<T>`).
- **Two-Way Diagnostic Notation (EDN)**: Human-readable inspection, debugging, and fixture authoring via `CborDiagnosticNotation` (`cbor -> diag` and `diag -> cbor`).
- **First-Class Java 21 API**: Strict Kotlin Explicit API mode, ABI compatibility tracking, checked `CborException` (`IOException`), `@JvmStatic` / `@JvmOverloads` factories, and automated `javac --release 21` consumer verification without requiring `--enable-preview`.
- **Opt-In Cardano Module**: Era presets (`BYRON` through `DIJKSTRA`), `PlutusData` (with 64-byte chunking and detailed Plutus JSON), `KeepRaw<T>`, `CborSet` (Tag 258), `CborOrderedMap`, rational intervals (Tag 30), and multi-era/Dijkstra ledger models.

## Modules

| Module | Maven Coordinates | Root Package | Dependencies |
| --- | --- | --- | --- |
| **`:kotlinx-cbor`** | `technology.westberg:kotlinx-cbor` | `technology.westberg.kotlinx.cbor` | `kotlinx-coroutines-core`, `kotlin-stdlib` |
| **`:kotlinx-cbor-dsl`** | `technology.westberg:kotlinx-cbor-dsl` | `technology.westberg.kotlinx.cbor.dsl` | `:kotlinx-cbor`, `kotlin-stdlib` |
| **`:kotlinx-cbor-cardano`** | `technology.westberg:kotlinx-cbor-cardano` | `technology.westberg.kotlinx.cbor.cardano` | `:kotlinx-cbor`, `kotlin-stdlib` |
| **`:kotlinx-cbor-cardano-dsl`** | `technology.westberg:kotlinx-cbor-cardano-dsl` | `technology.westberg.kotlinx.cbor.cardano.dsl` | `:kotlinx-cbor-cardano`, `:kotlinx-cbor-dsl`, `kotlin-stdlib` |

`:kotlinx-cbor` and `:kotlinx-cbor-dsl` contain zero Cardano-specific domain types. `:kotlinx-cbor-dsl` exposes `:kotlinx-cbor` as an `api` dependency, and `:kotlinx-cbor-cardano-dsl` exposes both `:kotlinx-cbor-cardano` and `:kotlinx-cbor-dsl` as `api` dependencies.

## Installation

Requires **Java 21+** (`jvmTarget = 21`).

### Gradle (Kotlin DSL)

```kotlin
dependencies {
    // Core RFC 8949 CBOR codec
    implementation("technology.westberg:kotlinx-cbor:<version>")

    // Optional: Idiomatic Kotlin CBOR DSL (brings in kotlinx-cbor transitively)
    implementation("technology.westberg:kotlinx-cbor-dsl:<version>")

    // Optional: Cardano ledger, CDDL primitives, and Plutus Data (brings in kotlinx-cbor transitively)
    implementation("technology.westberg:kotlinx-cbor-cardano:<version>")

    // Optional: Idiomatic Kotlin DSL for Cardano & Plutus Data (brings in cardano + dsl transitively)
    implementation("technology.westberg:kotlinx-cbor-cardano-dsl:<version>")
}
```

### Maven

```xml
<dependency>
  <groupId>technology.westberg</groupId>
  <artifactId>kotlinx-cbor</artifactId>
  <version>${kotlinx-cbor.version}</version>
</dependency>

<!-- Optional Kotlin CBOR DSL -->
<dependency>
  <groupId>technology.westberg</groupId>
  <artifactId>kotlinx-cbor-dsl</artifactId>
  <version>${kotlinx-cbor.version}</version>
</dependency>

<!-- Optional Cardano module -->
<dependency>
  <groupId>technology.westberg</groupId>
  <artifactId>kotlinx-cbor-cardano</artifactId>
  <version>${kotlinx-cbor.version}</version>
</dependency>

<!-- Optional Kotlin Cardano DSL -->
<dependency>
  <groupId>technology.westberg</groupId>
  <artifactId>kotlinx-cbor-cardano-dsl</artifactId>
  <version>${kotlinx-cbor.version}</version>
</dependency>
```

## Quick Start

### Core CBOR & Kotlin DSL (`:kotlinx-cbor-dsl`)

```kotlin
import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.dsl.cborBytes
import technology.westberg.kotlinx.cbor.dsl.cborMap
import technology.westberg.kotlinx.cbor.dsl.encodeToByteArray
import technology.westberg.kotlinx.cbor.model.CborMap

val item = cborMap {
    "name" to "kotlinx-cbor"
    "version" to 1
    "tags" to array {
        +"rfc8949"
        +"streaming"
    }
}

// Encode & decode with default or deterministic codecs
val bytes: ByteArray = item.encodeToByteArray(Cbor.CORE_DETERMINISTIC)
val decoded = Cbor.CORE_DETERMINISTIC.decodeFull(bytes) as CborMap
println(decoded.getString("name")) // kotlinx-cbor

// Zero-AST streaming generation via CborGenerator
val streamedBytes: ByteArray = cborBytes {
    map {
        "name" to "kotlinx-cbor"
        "version" to 1
    }
}

// Decode first item from a prefix or a full RFC 8742 CBOR sequence
val first = Cbor.decodeFirst(bytes)
val sequence = Cbor.decodeSequence(bytes + streamedBytes)
```

### Two-Way Diagnostic Notation

```kotlin
import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.model.CborDiagnosticNotation

val parsed = Cbor.parseDiagnostic("""{"a": 1, "b": h'deadbeef', "c": [true, null]}""")
val wireBytes = Cbor.CORE_DETERMINISTIC.encodeToByteArray(parsed)
val diag = Cbor.formatDiagnostic(Cbor.decodeFull(wireBytes))

// Direct EDN -> CBOR bytes and RFC 8742 sequences
val embeddedBytes = CborDiagnosticNotation.parseToByteArray("""24(<< "IETF" >>)""")
val items = CborDiagnosticNotation.parseSequence("1, 'hello', b64'AQID'")
```

### Streaming Parser & Generator

```kotlin
import technology.westberg.kotlinx.cbor.CborDecoderConfig
import technology.westberg.kotlinx.cbor.CborEncoderConfig
import technology.westberg.kotlinx.cbor.CborGenerator
import technology.westberg.kotlinx.cbor.CborParser
import technology.westberg.kotlinx.cbor.CborTokenType
import java.io.ByteArrayOutputStream

// Stream encoding directly to an OutputStream
val out = ByteArrayOutputStream()
CborGenerator.toOutputStream(out, CborEncoderConfig.DEFAULT).use { gen ->
    gen.writeStartArrayBlocking(2L)
    gen.writeTextStringBlocking("slot")
    gen.writeLongBlocking(42L)
    gen.writeEndArrayBlocking()
}

// Zero-copy pull parsing without allocating a full tree
CborParser.fromBytes(out.toByteArray(), CborDecoderConfig.DEFAULT).use { parser ->
    check(parser.nextTokenBlocking() == CborTokenType.START_ARRAY)
    check(parser.nextTokenBlocking() == CborTokenType.TEXT_STRING)
    val label = parser.readTextBlocking() // "slot"
    check(parser.nextTokenBlocking() == CborTokenType.UNSIGNED_INTEGER)
    val slot = parser.longValue // 42L
    check(parser.nextTokenBlocking() == CborTokenType.END_ARRAY)
}
```

For asynchronous/coroutine pipelines over bounded memory, pair `CborBytePipe` with `CborParser` / `CborGenerator` suspending methods, or use `CborChannel` for buffered read/write and `Flow<LongByteBuffer>` streaming.

### Java 21 Usage

```java
import technology.westberg.kotlinx.cbor.Cbor;
import technology.westberg.kotlinx.cbor.CborException;
import technology.westberg.kotlinx.cbor.canonical.CanonicalMap;
import technology.westberg.kotlinx.cbor.model.CborInteger;
import technology.westberg.kotlinx.cbor.model.CborMap;
import technology.westberg.kotlinx.cbor.model.CborTextString;

public final class Example {
    public static void main(String[] args) throws CborException {
        CborMap map = new CborMap();
        map.put("count", 99);
        map.put(7L, true);

        byte[] encoded = Cbor.CORE_DETERMINISTIC.encodeToByteArray(map);
        CborMap decoded = (CborMap) Cbor.CORE_DETERMINISTIC.decodeFull(encoded);
        int count = decoded.getInt("count");

        CanonicalMap canonical = new CanonicalMap();
        canonical.put(new CborTextString("b"), new CborInteger(2L));
        canonical.put(new CborTextString("a"), new CborInteger(1L));
    }
}
```

### Cardano Extension (`:kotlinx-cbor-cardano`)

```kotlin
import technology.westberg.kotlinx.cbor.cardano.CardanoCbor
import technology.westberg.kotlinx.cbor.cardano.CardanoEra
import technology.westberg.kotlinx.cbor.cardano.CborOrderedMap
import technology.westberg.kotlinx.cbor.cardano.CborSet
import technology.westberg.kotlinx.cbor.cardano.PlutusData
import technology.westberg.kotlinx.cbor.cardano.UnitInterval
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoTransactionReader

// PlutusData with automatic 64-byte chunking and detailed Plutus JSON support
val datum = PlutusData.constrOf(
    0L,
    PlutusData.I(42L),
    PlutusData.bytesOf(byteArrayOf(1, 2, 3)),
)
val datumCbor = datum.encodeToByteArray()
val datumDecoded = CardanoCbor.CONWAY.decodePlutusData(datumCbor)
val datumJson = datum.toJson(pretty = true)

// Exact wire-byte preservation (KeepRaw) for external hashing (e.g., Blake2b-256)
val rawTx = CardanoTransactionReader.decode(txCborBytes, CardanoEra.CONWAY)
val exactTxBodyBytes: ByteArray = rawTx.value.body.rawBytes()

// Era-aware Tag 258 sets, nonempty_omap, and Tag 30 unit intervals
val set = CborSet.of(listOf(10L, 20L))
val ordered = CborOrderedMap.ofNonEmpty(listOf("b" to 1L, "a" to 2L))
val interval = UnitInterval.of(1L, 2L)
```

Available era presets on `CardanoEra` and `CardanoCbor`: `BYRON`, `SHELLEY`, `ALLEGRA`, `MARY`, `ALONZO`, `BABBAGE`, `CONWAY`, and `DIJKSTRA` (including Dijkstra sub-transactions, guards, Plutus V4, and Leios/Peras blocks).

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

# Run full verification (buildSrc checks, unit tests, Java/Kotlin packaging tests, ABI check, Dokka, staged Maven checks)
./gradlew :buildSrc:check check -PisGithubActions --build-cache --configuration-cache --continue

# Formatting & line-ending checks
./gradlew ktlintCheck :buildSrc:ktlintCheck -PisGithubActions --build-cache --configuration-cache
./gradlew ktlintFormat :buildSrc:ktlintFormat

# ABI compatibility verification & baseline updates
./gradlew checkKotlinAbi -PisGithubActions --build-cache --configuration-cache
./gradlew updateKotlinAbi -PisGithubActions

# Dedicated Cardano ledger snapshot tests (guild & preprod; add -PmainnetFixture for mainnet)
./gradlew ledgerTest -PisGithubActions --build-cache --configuration-cache --continue
./gradlew ledgerTest -PisGithubActions -PledgerDir=/path/to/ledgers --configuration-cache --continue
```

### API Documentation (Dokka & Javadoc)

All public APIs in `:kotlinx-cbor` and `:kotlinx-cbor-cardano` are enforced with Dokka `reportUndocumented = true` and `failOnWarning = true` across both HTML and Javadoc publications:

```bash
# Generate aggregated multi-module Dokka HTML into build/dokka/html/index.html
./gradlew dokkaGeneratePublicationHtml -PisGithubActions --build-cache --configuration-cache

# Generate per-module Javadoc JARs (kotlinx-cbor and kotlinx-cbor-cardano)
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
