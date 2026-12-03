# Module kotlinx-cbor-dsl

Idiomatic Kotlin DSL module for constructing, tagging, inspecting, and streaming RFC 8949 CBOR data (exposing `:kotlinx-cbor` as an `api` dependency).

Provides `@CborDsl`-scoped AST builders ([cborArray][technology.westberg.kotlinx.cbor.dsl.cborArray], [cborMap][technology.westberg.kotlinx.cbor.dsl.cborMap], [cborTagged][technology.westberg.kotlinx.cbor.dsl.cborTagged]), concise `to` map entries and unary `+` array elements, semantic scalar and tag helpers (`hex`, `base64`, `dateTime`, `uri`, `bignum`, `rational`, `float16`, `float32`, `embedded`), `CborDataItem` extensions, and zero-AST streaming generation via [cborBytes][technology.westberg.kotlinx.cbor.dsl.cborBytes] and [writeCbor][technology.westberg.kotlinx.cbor.dsl.writeCbor].

`:kotlinx-cbor-dsl` contains zero Cardano-specific types, zero cryptographic hashing, and zero generic JSON serialization.

# Package technology.westberg.kotlinx.cbor.dsl

Kotlin-first builders, semantic scalar factories, and streaming writers for RFC 8949 CBOR.

- **Scope isolation**: [CborDsl][technology.westberg.kotlinx.cbor.dsl.CborDsl] (`@DslMarker`) prevents nested array, map, tag, and stream builder lambdas from accidentally mutating enclosing builders.
- **Map & array AST builders**: [CborMapBuilder][technology.westberg.kotlinx.cbor.dsl.CborMapBuilder] (canonical by default via `CanonicalSortOrder.CORE_DETERMINISTIC`, with `CanonicalSortOrder.LENGTH_FIRST`, non-canonical insertion-ordered, and indefinite-length `chunked` modes) supports `key to value` infix entries, `put` / `set` / `putUnsignedKey` parity, and nested `array`, `map`, `tagged`, and Tag 24 `embedded` helpers. [CborArrayBuilder][technology.westberg.kotlinx.cbor.dsl.CborArrayBuilder] supports unary `+` element insertion alongside `add` / `addAll` / `addArray` / `addMap`.
- **Scalar & semantic tag helpers**: [CborValueScope][technology.westberg.kotlinx.cbor.dsl.CborValueScope] and top-level helpers construct `nullValue`, `undefinedValue`, `hex`, `base64`, `dateTime` (Tags 0 and 1), `uri` (Tag 32), `bignum` (Tags 2 and 3), `rational` (Tag 30), `float16`, `float32`, and outer-to-inner [tag][technology.westberg.kotlinx.cbor.dsl.tag] chains.
- **Zero-AST streaming**: [cborBytes][technology.westberg.kotlinx.cbor.dsl.cborBytes], [writeCbor][technology.westberg.kotlinx.cbor.dsl.writeCbor], [CborStreamWriter][technology.westberg.kotlinx.cbor.dsl.CborStreamWriter], and [CborStreamMapWriter][technology.westberg.kotlinx.cbor.dsl.CborStreamMapWriter] emit CBOR tokens directly through `CborGenerator` without allocating intermediate `CborDataItem` trees.
