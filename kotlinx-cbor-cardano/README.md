# `:kotlinx-cbor-cardano`

Opt-in Cardano CBOR primitives, `PlutusData` (including 64-byte chunking and detailed Plutus JSON), wire-preserving `KeepRaw<T>` slices, era presets (`BYRON` through `DIJKSTRA`), and multi-era ledger readers/models built on [`:kotlinx-cbor`](../kotlinx-cbor/README.md).

For idiomatic `@CardanoCborDsl` builders (`plutusData`, `nativeScript`, `cardanoTxBody`), see [../kotlinx-cbor-cardano-dsl/README.md](../kotlinx-cbor-cardano-dsl/README.md).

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
    implementation("technology.westberg:kotlinx-cbor-cardano:0.2.0-SNAPSHOT")
}
```

### Maven

```xml
<dependency>
  <groupId>technology.westberg</groupId>
  <artifactId>kotlinx-cbor-cardano</artifactId>
  <version>0.2.0-SNAPSHOT</version>
</dependency>
```

## Packages

| Package | Summary |
| --- | --- |
| `technology.westberg.kotlinx.cbor.cardano` | `CardanoEra` and `CardanoCbor` presets (`BYRON`, `SHELLEY`, `ALLEGRA`, `MARY`, `ALONZO`, `BABBAGE`, `CONWAY`, `DIJKSTRA`), `PlutusData`, wire-preserving `KeepRaw<T>` (`rawBytes()`, `rawSlice`, Tag 24 helpers), `CborSet<T>` (Tag 258), `CborOrderedMap<K, V>` (`nonempty_omap`), rational intervals (`UnitInterval`, `NonNegativeInterval`, `PositiveInterval` via Tag 30), and `CborItemEncoder` / `CborItemDecoder`. |
| `technology.westberg.kotlinx.cbor.cardano.ledger` | Multi-era Cardano block, transaction, and ledger-state streaming readers (`CardanoBlockReader`, `CardanoTransactionReader`, `CardanoLedgerStateReader`) and typed ledger models (`CardanoTxBody`, `CardanoTxInput`, `CardanoTxOutput`, `CardanoNativeScript`, governance/certificates, Dijkstra sub-transactions, guards, Plutus V4, and Leios/Peras blocks). |

> **Scope note**: Cryptographic hashing (such as `Blake2b-256` transaction or script digests) is intentionally out of scope. Pass `KeepRaw.rawBytes()` or `KeepRaw.rawSlice` to your preferred hashing library so exact on-wire bytes (including non-canonical or indefinite-length encodings) are hashed losslessly.

## Usage Examples

### `PlutusData`, Era-Aware Sets/Intervals & `KeepRaw` Transaction Slices (Kotlin)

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

### Java 21 Interop

Java 21 callers can use `CardanoCbor.<ERA>`, `PlutusData` static factories, `KeepRaw.decodeTag24`, and SAM-compatible `CborItemEncoder<T>` / `CborItemDecoder<T>` method references directly:

<!-- sample: kotlinx-cbor-cardano/src/samples/java/technology/westberg/kotlinx/cbor/cardano/samples/CardanoJavaSample.java -->
```java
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
```
