# `:kotlinx-cbor-cardano-dsl`

Idiomatic `@CardanoCborDsl` builders for `PlutusData`, multi-era and Dijkstra native scripts, transaction bodies (`cardanoTxBody`), and Cardano wrapper types, built on [`:kotlinx-cbor-cardano`](../kotlinx-cbor-cardano/README.md) and [`:kotlinx-cbor-dsl`](../kotlinx-cbor-dsl/README.md).

`:kotlinx-cbor-cardano-dsl` re-exports both `:kotlinx-cbor-cardano` and `:kotlinx-cbor-dsl` (and therefore `:kotlinx-cbor`) as `api` dependencies.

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
    // Brings in kotlinx-cbor-cardano, kotlinx-cbor-dsl, and kotlinx-cbor transitively
    implementation("technology.westberg:kotlinx-cbor-cardano-dsl:0.2.0-SNAPSHOT")
}
```

### Maven

```xml
<dependency>
  <groupId>technology.westberg</groupId>
  <artifactId>kotlinx-cbor-cardano-dsl</artifactId>
  <version>0.2.0-SNAPSHOT</version>
</dependency>
```

## Packages

| Package | Summary |
| --- | --- |
| `technology.westberg.kotlinx.cbor.cardano.dsl` | `@CardanoCborDsl`-scoped builders (`plutusData`, `nativeScript`, `cardanoTxBody`), wrapper helpers (`keepRaw`, `cborSet`, `unitInterval`, `nonNegativeInterval`, `positiveInterval`), and `PlutusData` / `CardanoTxBody` conversion and encoding extensions. |

## Usage Examples

### `plutusData`, `nativeScript` & `cardanoTxBody` Builders (Kotlin)

<!-- sample: kotlinx-cbor-cardano-dsl/src/samples/kotlin/technology/westberg/kotlinx/cbor/cardano/dsl/samples/CardanoDslSample.kt -->
```kotlin
import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.cardano.CardanoCbor
import technology.westberg.kotlinx.cbor.cardano.CardanoEra
import technology.westberg.kotlinx.cbor.cardano.dsl.cardanoTxBody
import technology.westberg.kotlinx.cbor.cardano.dsl.cborSet
import technology.westberg.kotlinx.cbor.cardano.dsl.encodeToByteArray
import technology.westberg.kotlinx.cbor.cardano.dsl.nativeScript
import technology.westberg.kotlinx.cbor.cardano.dsl.plutusData
import technology.westberg.kotlinx.cbor.cardano.dsl.toDataItem
import technology.westberg.kotlinx.cbor.cardano.dsl.unitInterval
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoTransactionReader
import technology.westberg.kotlinx.cbor.dsl.cborArray

fun main() {
    val datum =
        plutusData {
            constr(0L) {
                int(42L)
                hexBytes("deadbeef")
            }
        }
    check(CardanoCbor.CONWAY.decodePlutusData(datum.encodeToByteArray(canonical = true)) == datum)

    val guardKeyHex = "11".repeat(28)
    val policy =
        nativeScript {
            allOf {
                sig(guardKeyHex)
                invalidBefore(100_000L)
                requireKeyGuard(guardKeyHex)
            }
        }
    check(policy.toDataItem().size == 2)

    val txBody =
        cardanoTxBody(CardanoEra.CONWAY) {
            inputs {
                input("aa".repeat(32), 0L)
            }
            val enterpriseAddr = ByteArray(29) { if (it == 0) 0x61 else 0 }
            output(enterpriseAddr, 2_000_000L) {
                inlineDatum(datum)
            }
            fee(180_000L)
            ttl(500_000L)
        }
    val txBytes =
        cborArray {
            +txBody.toDataItem()
            +map {}
            +true
            +nullValue
        }.let(Cbor.DEFAULT::encodeToByteArray)

    val decodedTx = CardanoTransactionReader.decode(txBytes, CardanoEra.CONWAY)
    val intervals = cborSet { add(unitInterval(1L, 2L)) }
    check(decodedTx.value.body.value.feeU64 == 180_000uL && intervals.size == 1)
}
```

### Java 21 Interop

Java 21 callers can invoke the static helper factories on `CardanoDslHelpersKt` alongside `:kotlinx-cbor-cardano` codecs:

<!-- sample: kotlinx-cbor-cardano-dsl/src/samples/java/technology/westberg/kotlinx/cbor/cardano/dsl/samples/CardanoDslJavaSample.java -->
```java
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
```
