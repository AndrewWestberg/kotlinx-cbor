# kotlinx-cbor

A high-performance, RFC 8949-compliant CBOR streaming and buffer codec for Kotlin and Java 21+, with idiomatic Kotlin DSLs and opt-in Cardano ledger and Plutus Data extension modules.

## Modules

- **`kotlinx-cbor`** (`technology.westberg:kotlinx-cbor`): General-purpose RFC 8949 and RFC 8742 CBOR codec, pull parser, push generator, bounded async streaming (`CborBytePipe`, `CborChannel`), >2 GiB `LongByteBuffer` abstractions, canonical deterministic maps, and two-way Extended Diagnostic Notation (EDN). Contains zero Cardano-specific types.
- **`kotlinx-cbor-dsl`** (`technology.westberg:kotlinx-cbor-dsl`): Idiomatic `@CborDsl` Kotlin builders (`cborMap`, `cborArray`, `cborTagged`, `cborEmbedded`), `key to value` and unary `+` ergonomics, semantic scalar factories (`hex`, `base64`, `dateTime`, `uri`, `bignum`, `rational`, `float16`, `float32`), and zero-AST streaming generation (`cborBytes`, `writeCbor`).
- **`kotlinx-cbor-cardano`** (`technology.westberg:kotlinx-cbor-cardano`): Opt-in Cardano extension (`api` dependency on `:kotlinx-cbor`) providing era presets (`BYRON` through `DIJKSTRA`), `KeepRaw<T>`, `PlutusData`, Tag 258 `CborSet`, `CborOrderedMap`, Tag 30 intervals, and multi-era / Dijkstra / Leios / Peras ledger models.
- **`kotlinx-cbor-cardano-dsl`** (`technology.westberg:kotlinx-cbor-cardano-dsl`): Idiomatic `@CardanoCborDsl` Kotlin builders (`plutusData`, `nativeScript`, `cardanoTxBody`) and era-aware wrapper helpers (`keepRaw`, `cborSet`, `unitInterval`, `nonNegativeInterval`, `positiveInterval`).

## Scope Boundaries

- **CBOR parsing & encoding only**: Cryptographic hashing (such as Blake2b-256 digests) is out of scope; hash `KeepRaw.rawBytes()` / `KeepRaw.rawSlice` or `Cbor.rawBytesOrNull(...)` externally.
- **No Ouroboros networking**: Node-to-Node (N2N) and Node-to-Client (N2C) networking and multiplexing are out of scope.
- **No generic JSON or untyped object-graph serialization**: Human-readable inspection and fixture authoring use two-way CBOR Diagnostic Notation (`CborDiagnosticNotation`). Only `PlutusData` implements Cardano's detailed Plutus JSON schema.

## Requirements

Requires **Java 21+** (`jvmTarget = 21`) with no `--enable-preview` flag required by consumers.
