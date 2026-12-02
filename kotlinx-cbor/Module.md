# Module kotlinx-cbor

General-purpose, RFC 8949-compliant CBOR streaming and buffer codec for Kotlin and Java 21+.

Provides tree-based encoding and decoding ([Cbor][technology.westberg.kotlinx.cbor.Cbor], [CborCodec][technology.westberg.kotlinx.cbor.CborCodec]), zero-copy pull parsing ([CborParser][technology.westberg.kotlinx.cbor.CborParser]), push generation ([CborGenerator][technology.westberg.kotlinx.cbor.CborGenerator]), bounded coroutine streaming ([CborBytePipe][technology.westberg.kotlinx.cbor.CborBytePipe], [CborChannel][technology.westberg.kotlinx.cbor.CborChannel]), 64-bit-indexed buffers ([LongByteBuffer][technology.westberg.kotlinx.cbor.buffer.LongByteBuffer]), RFC 8949 / RFC 7049 deterministic maps ([CanonicalMap][technology.westberg.kotlinx.cbor.canonical.CanonicalMap]), and two-way Extended Diagnostic Notation ([CborDiagnosticNotation][technology.westberg.kotlinx.cbor.model.CborDiagnosticNotation]).

`:kotlinx-cbor` contains zero Cardano-specific types. Cryptographic hashing, networking, and generic JSON serialization are intentionally out of scope.

# Package technology.westberg.kotlinx.cbor

Core CBOR codec entry points, streaming pull parser and push generator, bounded async pipes and channels, configuration presets, and diagnostics.

## Choosing an API

- **One-shot tree codec**: Use [Cbor][technology.westberg.kotlinx.cbor.Cbor] (`DEFAULT`, `CORE_DETERMINISTIC`, `LENGTH_FIRST_CANONICAL`) or construct a reusable [CborCodec][technology.westberg.kotlinx.cbor.CborCodec] via `Cbor.configured(...)` for in-memory `ByteArray`, `ByteBuffer`, and `LongByteBuffer` workloads.
- **Zero-copy pull parsing & push generation**: Use [CborParser][technology.westberg.kotlinx.cbor.CborParser] and [CborGenerator][technology.westberg.kotlinx.cbor.CborGenerator] directly to inspect tokens ([CborTokenType][technology.westberg.kotlinx.cbor.CborTokenType]), skip subtrees, or stream multi-gigabyte inputs without materializing a full object graph. Inspect active nesting state through [CborReadContext][technology.westberg.kotlinx.cbor.CborReadContext] and [CborWriteContext][technology.westberg.kotlinx.cbor.CborWriteContext].
- **Bounded async streaming**: Pair [CborBytePipe][technology.westberg.kotlinx.cbor.CborBytePipe] with `CborParser` / `CborGenerator` suspending methods, or use [CborChannel][technology.westberg.kotlinx.cbor.CborChannel] for bidirectional read/write and `Flow` streaming.

## Configuration, Wire Slices & Java Interoperability

- Configure decoding validation and RFC 8949 §10 DoS limits with [CborDecoderConfig][technology.westberg.kotlinx.cbor.CborDecoderConfig], [CborStreamConstraints][technology.westberg.kotlinx.cbor.CborStreamConstraints], [DuplicateMapKeyPolicy][technology.westberg.kotlinx.cbor.DuplicateMapKeyPolicy], and [MapKeyTracking][technology.westberg.kotlinx.cbor.MapKeyTracking].
- Configure canonical sorting, float narrowing, bignum normalization, and wire-slice retention with [CborEncoderConfig][technology.westberg.kotlinx.cbor.CborEncoderConfig], [CanonicalMode][technology.westberg.kotlinx.cbor.CanonicalMode], and [CanonicalSortOrder][technology.westberg.kotlinx.cbor.CanonicalSortOrder].
- Decoded items retain their exact parsed CBOR bytes for lossless re-encoding and inspection via `Cbor.rawSliceOrNull`, `Cbor.rawBytesOrNull`, `Cbor.lockRawSlice`, and `Cbor.detachRawSlice`; mutating a container invalidates retained slices along its ancestor chain.
- Malformed CBOR and limit violations throw checked [CborException][technology.westberg.kotlinx.cbor.CborException] (`IOException`) with byte offset, offending byte, and container path metadata. Java callers use `*Blocking` parser/generator/pipe methods and `Long`/`Byte` unsigned-bit overloads without coroutines.

# Package technology.westberg.kotlinx.cbor.buffer

64-bit-indexed byte buffers backed by Java 21 Foreign Function & Memory (`MemorySegment`) without exposing `java.lang.foreign` types in the public API.

- [LongByteBuffer][technology.westberg.kotlinx.cbor.buffer.LongByteBuffer]: Big-endian cursor buffer (`position`, `limit`, `capacity`, `mark`) supporting heap `ByteArray` allocations (`allocate` up to `Int.MAX_VALUE`, `wrap`), read-only views (`asReadOnly`), and >2 GiB memory-mapped files (`mapReadOnly`). Unlike `java.nio.ByteBuffer`, `position(Long)` and `limit(Long)` return the previous cursor value, `equals`/`hashCode` compare cursor state and the full backing segment, and `asString` validates UTF-8 and throws `CborException`.
- [MappedLongByteBuffer][technology.westberg.kotlinx.cbor.buffer.MappedLongByteBuffer]: `AutoCloseable` lifecycle handle owning the shared off-heap `Arena` for read-only file mappings; close it after parsing or detaching any retained slices.
- [LongCircularByteBuffer][technology.westberg.kotlinx.cbor.buffer.LongCircularByteBuffer]: Bounded, big-endian, externally synchronized ring buffer (>2 GiB capable with lazy backing allocation) underlying `CborBytePipe`, distinguishing strict `put`/`get`/`readSkip` operations from non-throwing `putAvailable`/`readAvailable` partial transfers.

# Package technology.westberg.kotlinx.cbor.canonical

Deterministic CBOR map storage and key comparators implementing RFC 8949 §4.2.1 (Core Deterministic) and RFC 8949 §4.2.3 / RFC 7049 §3.9 (Length-First Canonical).

- [CanonicalMap][technology.westberg.kotlinx.cbor.canonical.CanonicalMap]: A `TreeMap` subclass defaulting to [CoreDeterministicComparator][technology.westberg.kotlinx.cbor.canonical.CoreDeterministicComparator] (`CanonicalSortOrder.CORE_DETERMINISTIC`), with optional [CanonicalComparator][technology.westberg.kotlinx.cbor.canonical.CanonicalComparator] (`CanonicalSortOrder.LENGTH_FIRST`) or custom comparator ordering.
- **Factory conventions**: `coreDeterministicMapOf` orders keys per RFC 8949 §4.2.1; `canonicalMapOf` and `lengthFirstMapOf` order keys per RFC 7049 §3.9 / RFC 8949 §4.2.3.
- **Normalization rules**: Inserted keys and values are normalized into deterministic form (flattening indefinite containers/strings, narrowing floats, demoting 64-bit bignums, canonicalizing `-0.0` to `+0.0` in keys, stripping non-preferred wire slices unless locked via `Cbor.lockRawSlice`). Non-canonical NaNs, invalid bignums, reserved simple values, and duplicate normalized keys in batch insertions throw `CborException`.

# Package technology.westberg.kotlinx.cbor.model

RFC 8949 CBOR data model hierarchy, semantic tag codecs, wire-header enums, and two-way Extended Diagnostic Notation (EDN).

## Data Model & Wire Fidelity

- Sealed [CborDataItem][technology.westberg.kotlinx.cbor.model.CborDataItem] hierarchy: [CborDiscreteNumber][technology.westberg.kotlinx.cbor.model.CborDiscreteNumber] / [CborInteger][technology.westberg.kotlinx.cbor.model.CborInteger] (major types 0/1), [CborByteString][technology.westberg.kotlinx.cbor.model.CborByteString] (major type 2), [CborTextString][technology.westberg.kotlinx.cbor.model.CborTextString] (major type 3), [CborArray][technology.westberg.kotlinx.cbor.model.CborArray] (major type 4), [CborMap][technology.westberg.kotlinx.cbor.model.CborMap] (major type 5), and [CborOther][technology.westberg.kotlinx.cbor.model.CborOther] ([CborSimpleValue][technology.westberg.kotlinx.cbor.model.CborSimpleValue], [CborFloat][technology.westberg.kotlinx.cbor.model.CborFloat], major type 7).
- [CborTag][technology.westberg.kotlinx.cbor.model.CborTag] (major type 6) lives outside `CborDataItem` so bare tags cannot exist without a target item; nested tags link inner-to-outer via `CborTag.tag` and are inspected outer-to-inner with [CborTags][technology.westberg.kotlinx.cbor.model.CborTags].
- Structural `equals` and `hashCode` are iterative (stack-safe) and compare semantic values independent of integer/float width (`+0.0 == -0.0`, distinct NaN payloads), string chunking, or map order (using multiset entry comparison when duplicate keys are preserved).

## Semantic Tags, Header Enums & Diagnostic Notation

- Built-in semantic tag helpers: [CborDateTime][technology.westberg.kotlinx.cbor.model.CborDateTime] (Tags 0/1), [CborBignum][technology.westberg.kotlinx.cbor.model.CborBignum] (Tags 2/3), [CborEmbedded][technology.westberg.kotlinx.cbor.model.CborEmbedded] (Tag 24), [CborRational][technology.westberg.kotlinx.cbor.model.CborRational] (Tag 30), and [CborUri][technology.westberg.kotlinx.cbor.model.CborUri] (Tag 32).
- Low-level RFC 8949 wire-header enums: [CborMajorType][technology.westberg.kotlinx.cbor.model.CborMajorType], [AdditionalInfo][technology.westberg.kotlinx.cbor.model.AdditionalInfo], [CborOtherType][technology.westberg.kotlinx.cbor.model.CborOtherType], and [CborSimpleValueType][technology.westberg.kotlinx.cbor.model.CborSimpleValueType].
- Two-way diagnostic notation via [CborDiagnosticNotation][technology.westberg.kotlinx.cbor.model.CborDiagnosticNotation]: `toDiagnosticNotation()` defaults to `interpretBignums = true`, whereas `CborDataItem.toDiagnosticString()` defaults to `interpretBignums = false`.

# Package technology.westberg.kotlinx.cbor.ktx

Type-safe Kotlin DSL builders for constructing CBOR arrays and maps.

- Entry points `cborArray(...)` and `cborMap(...)` use `@CborDsl`-annotated [CborArrayBuilder][technology.westberg.kotlinx.cbor.ktx.CborArrayBuilder] and [CborMapBuilder][technology.westberg.kotlinx.cbor.ktx.CborMapBuilder] to prevent accidental outer-scope mutation in nested blocks.
- **Canonical-by-default maps**: `cborMap { ... }` produces a deterministic `CanonicalMap`-backed `CborMap` (`canonical = true`, `CanonicalSortOrder.CORE_DETERMINISTIC`) unless `chunked = true` or `canonical = false` is requested (`canonical = true` with `chunked = true` is rejected).
- Supports `CborDataItem`, `String`, `Int`, `Long`, `UInt`, `ULong`, and Java-friendly `putUnsignedKey(Long, ...)` keys, plus primitive, unsigned, `BigInteger`, `String`, `ByteArray`, `null`/`undefined`, and nested `addArray`/`addMap`/`putArray`/`putMap` values.
