package technology.westberg.kotlinx.cbor.cardano

import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.model.CborDataItem

/**
 * Checked-exception functional interface for decoding a [CborDataItem] into a domain value [T],
 * enabling Java 21 lambdas and method references (such as `PlutusData::fromDataItem`) to throw
 * [CborException] directly without unchecked wrapper boilerplate.
 */
@FunctionalInterface
public fun interface CborItemDecoder<out T> {
    @Throws(CborException::class)
    public fun decode(item: CborDataItem): T
}

/**
 * Checked-exception functional interface for encoding a domain value [T] into a [CborDataItem],
 * enabling Java 21 lambdas and method references to throw [CborException] directly.
 */
@FunctionalInterface
public fun interface CborItemEncoder<in T> {
    @Throws(CborException::class)
    public fun encode(value: T): CborDataItem
}
