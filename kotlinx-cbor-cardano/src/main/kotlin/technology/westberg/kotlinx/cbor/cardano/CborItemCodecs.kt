package technology.westberg.kotlinx.cbor.cardano

import technology.westberg.kotlinx.cbor.CborDecoderConfig
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.CborParser
import technology.westberg.kotlinx.cbor.model.CborDataItem

/**
 * Checked-exception functional interface for decoding a [CborDataItem] into a domain value [T],
 * enabling Java 21 lambdas and method references (such as `PlutusData::fromDataItem`) to throw
 * [CborException] directly without unchecked wrapper boilerplate.
 *
 * When decoding [KeepRaw] or Tag 24 payloads for domain types that provide a streaming codec
 * (such as [PlutusData.CODEC], [PlutusData.codecFor],
 * [CardanoNativeScript.CODEC][technology.westberg.kotlinx.cbor.cardano.ledger.CardanoNativeScript.CODEC], or
 * [CardanoNativeScript.codecFor][technology.westberg.kotlinx.cbor.cardano.ledger.CardanoNativeScript.codecFor]),
 * prefer passing that [CborItemCodec] instead of a `fromDataItem` lambda so [KeepRaw] and [CardanoCbor]
 * stream tokens directly via [CborParser] without allocating intermediate [CborDataItem] trees.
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
 * When wrapping domain values with [KeepRaw.of], passing a streaming [CborItemCodec] such as
 * [PlutusData.CODEC] or
 * [CardanoNativeScript.CODEC][technology.westberg.kotlinx.cbor.cardano.ledger.CardanoNativeScript.CODEC]
 * encodes wire bytes directly without intermediate [CborDataItem] allocation.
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

/**
 * Bidirectional codec combining [CborItemDecoder] and [CborItemEncoder] for a domain value [T].
 *
 * Built-in domain codecs such as [PlutusData.CODEC], [PlutusData.codecFor],
 * [CardanoNativeScript.CODEC][technology.westberg.kotlinx.cbor.cardano.ledger.CardanoNativeScript.CODEC], and
 * [CardanoNativeScript.codecFor][technology.westberg.kotlinx.cbor.cardano.ledger.CardanoNativeScript.codecFor]
 * implement this interface so callers can pass a single codec constant to [KeepRaw] and [CardanoCbor]
 * decode and encode helpers, dispatching directly through streaming [CborParser] and direct byte-array paths.
 *
 * @param T Domain value type.
 */
public interface CborItemCodec<T> :
    CborItemDecoder<T>,
    CborItemEncoder<T>

internal interface StreamingCborItemCodec<T> : CborItemCodec<T> {
    @JvmSynthetic
    fun streamingDecoderConfig(
        base: CborDecoderConfig,
        maxMessageBytes: Long,
    ): CborDecoderConfig

    @JvmSynthetic
    fun readStreamingBlocking(
        parser: CborParser,
        eraOverride: CardanoEra?,
    ): T

    @JvmSynthetic
    fun encodeDirectToByteArray(
        value: T,
        era: CardanoEra,
    ): ByteArray
}
