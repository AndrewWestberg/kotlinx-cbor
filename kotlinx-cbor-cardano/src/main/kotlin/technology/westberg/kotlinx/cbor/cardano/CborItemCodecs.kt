package technology.westberg.kotlinx.cbor.cardano

import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.model.CborDataItem

/**
 * Checked-exception functional interface for decoding a [CborDataItem] into a domain value [T],
 * enabling Java 21 lambdas and method references (such as `PlutusData::fromDataItem`) to throw
 * [CborException] directly without unchecked wrapper boilerplate.
 *
 * @param T Decoded domain value type.
 */
@FunctionalInterface
public fun interface CborItemDecoder<out T> {
    /**
     * Decodes [item] into a domain value of type [T].
     *
     * @param item CBOR data item to decode.
     * @return Decoded domain value.
     * @throws CborException If [item] does not match the expected CBOR structure or domain constraints.
     */
    @Throws(CborException::class)
    public fun decode(item: CborDataItem): T
}

/**
 * Checked-exception functional interface for encoding a domain value [T] into a [CborDataItem],
 * enabling Java 21 lambdas and method references to throw [CborException] directly.
 *
 * @param T Domain value type to encode.
 */
@FunctionalInterface
public fun interface CborItemEncoder<in T> {
    /**
     * Encodes [value] into a [CborDataItem].
     *
     * @param value Domain value to encode.
     * @return Encoded CBOR data item.
     * @throws CborException If [value] cannot be encoded into a valid CBOR data item.
     */
    @Throws(CborException::class)
    public fun encode(value: T): CborDataItem
}
