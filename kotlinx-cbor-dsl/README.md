# `:kotlinx-cbor-dsl`

Idiomatic `@CborDsl` AST and zero-AST streaming builders for [`:kotlinx-cbor`](../kotlinx-cbor/README.md).

`:kotlinx-cbor-dsl` exposes `:kotlinx-cbor` as an `api` dependency and contains **zero** Cardano-specific domain types. For Cardano Plutus Data, native script, and transaction body DSLs, see [../kotlinx-cbor-cardano-dsl/README.md](../kotlinx-cbor-cardano-dsl/README.md).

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
    // Brings in technology.westberg:kotlinx-cbor transitively
    implementation("technology.westberg:kotlinx-cbor-dsl:0.2.0-SNAPSHOT")
}
```

### Maven

```xml
<dependency>
  <groupId>technology.westberg</groupId>
  <artifactId>kotlinx-cbor-dsl</artifactId>
  <version>0.2.0-SNAPSHOT</version>
</dependency>
```

## Packages

| Package | Summary |
| --- | --- |
| `technology.westberg.kotlinx.cbor.dsl` | `@CborDsl`-scoped imperative AST builders (`cborArray`, `cborMap`), pure value/tag scopes (`cborValue`, `cborTagged`, `cborEmbedded`), semantic scalar/tag factories (`dateTime`, `bignum`, `rational`, `uri`, `hex`, `base64`, `float16`, `float32`, `tag`), encoding extensions (`CborDataItem.encodeToByteArray`), and zero-AST streaming writers (`cborBytes`, `LongByteBuffer.writeCbor`). |

## Usage Examples

### `@CborDsl` AST Builders & Semantic Value Factories (Kotlin)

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

### Zero-AST Streaming Generation (`cborBytes` & `LongByteBuffer.writeCbor`) (Kotlin)

When container lengths are known ahead of time, `map(size) { ... }` and `array(size) { ... }` stream directly onto `CborGenerator` with zero intermediate staging:

<!-- sample: kotlinx-cbor-dsl/src/samples/kotlin/technology/westberg/kotlinx/cbor/dsl/samples/StreamingDslSample.kt -->
```kotlin
import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborEncoderConfig
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.dsl.cborBytes
import technology.westberg.kotlinx.cbor.dsl.writeCbor
import technology.westberg.kotlinx.cbor.model.CborMap

fun main() {
    val streamedBytes =
        cborBytes(CborEncoderConfig.CORE_DETERMINISTIC) {
            map(2) {
                put("service", "indexer")
                putArray("slots", 3) {
                    int(100L)
                    int(101L)
                    int(102L)
                }
            }
        }

    val buffer = LongByteBuffer.allocate(64L)
    buffer.writeCbor(CborEncoderConfig.CORE_DETERMINISTIC) {
        map(1) {
            put("ok", true)
        }
    }

    val first = Cbor.CORE_DETERMINISTIC.decodeFull(streamedBytes) as CborMap
    val second = Cbor.CORE_DETERMINISTIC.decodeFull(buffer) as CborMap
    check(first.getString("service") == "indexer" && second.getBoolean("ok"))
}
```

### Java 21 Interop

Java 21 callers can use the static value factory helpers on `CborValueFactoriesKt` alongside `:kotlinx-cbor` model and canonical map APIs:

<!-- sample: kotlinx-cbor-dsl/src/samples/java/technology/westberg/kotlinx/cbor/dsl/samples/DslJavaSample.java -->
```java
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
```
