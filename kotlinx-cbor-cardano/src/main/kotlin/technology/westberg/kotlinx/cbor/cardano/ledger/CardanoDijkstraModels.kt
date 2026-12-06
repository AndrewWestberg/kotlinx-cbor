package technology.westberg.kotlinx.cbor.cardano.ledger

import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborDecoderConfig
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.CborGenerator
import technology.westberg.kotlinx.cbor.CborParser
import technology.westberg.kotlinx.cbor.CborStreamConstraints
import technology.westberg.kotlinx.cbor.DuplicateMapKeyPolicy
import technology.westberg.kotlinx.cbor.MapKeyTracking
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.cardano.CardanoEra
import technology.westberg.kotlinx.cbor.cardano.CborItemCodec
import technology.westberg.kotlinx.cbor.cardano.CborOrderedMap
import technology.westberg.kotlinx.cbor.cardano.CborSet
import technology.westberg.kotlinx.cbor.cardano.KeepRaw
import technology.westberg.kotlinx.cbor.cardano.PlutusData
import technology.westberg.kotlinx.cbor.cardano.StreamingCborItemCodec
import technology.westberg.kotlinx.cbor.cardano.UnitInterval
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMajorType
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborSimpleValue
import technology.westberg.kotlinx.cbor.model.CborSimpleValueType
import technology.westberg.kotlinx.cbor.model.CborTag
import java.math.BigInteger
import java.util.Collections

/**
 * Dijkstra `eb_references_announcement = [eb_hash : hash32, eb_size : uint .size 4]` in `header_body`,
 * plus helpers for `eb_references = nonempty_omap<hash32, uint .size 4>`.
 *
 * @constructor Creates an endorsement-block references announcement, defensively copying `ebHash`.
 * @param ebHash 32-byte endorsement-block hash (defensively copied).
 * @property ebSize Endorsement-block size in bytes fitting in an unsigned 32-bit integer (`0` through `4_294_967_295`).
 * @throws CborException If `ebHash.size != 32`.
 * @throws IllegalArgumentException If [ebSize] is outside the unsigned 32-bit range `0` through `4_294_967_295`.
 */
public class EbReferencesAnnouncement
    @Throws(CborException::class)
    constructor(
        ebHash: ByteArray,
        public val ebSize: Long,
    ) {
        private val hashBytes = ebHash.copyOf()

        init {
            checkHashSize(hashBytes, 32, "EbReferencesAnnouncement.ebHash")
            require(ebSize in 0L..MAX_UINT32) {
                "EbReferencesAnnouncement.ebSize must fit in uint32 (0..$MAX_UINT32), got $ebSize"
            }
        }

        /**
         * Returns a defensive copy of the 32-byte endorsement-block hash.
         *
         * @return Fresh copy of the 32-byte endorsement-block hash.
         */
        public fun ebHash(): ByteArray = hashBytes.copyOf()

        /**
         * Returns the lowercase hexadecimal encoding of the 32-byte endorsement-block hash.
         *
         * @return 64-character lowercase hexadecimal hash string.
         */
        public fun ebHashHex(): String = hashBytes.toHexString()

        /**
         * Converts this announcement into its canonical 2-element CBOR array `[eb_hash, eb_size]`.
         *
         * @return CBOR array representing this announcement.
         */
        public fun toDataItem(): CborArray =
            CborArray(
                mutableListOf(
                    CborByteString(LongByteBuffer.wrap(hashBytes.copyOf())),
                    CborInteger(ebSize),
                ),
            )

        /**
         * Compares this announcement to [other] by [ebHash] bytes and [ebSize].
         *
         * @param other Object to compare against.
         * @return `true` if [other] is an [EbReferencesAnnouncement] with identical hash bytes and size, or `false` otherwise.
         */
        override fun equals(other: Any?): Boolean =
            this === other ||
                (other is EbReferencesAnnouncement && ebSize == other.ebSize && hashBytes.contentEquals(other.hashBytes))

        /**
         * Computes a hash code consistent with [equals] from the endorsement-block hash bytes and [ebSize].
         *
         * @return Hash code for this [EbReferencesAnnouncement].
         */
        override fun hashCode(): Int = 31 * hashBytes.contentHashCode() + ebSize.hashCode()

        /**
         * Returns a string representation containing [ebHashHex] and [ebSize].
         *
         * @return Human-readable representation of this [EbReferencesAnnouncement].
         */
        override fun toString(): String = "EbReferencesAnnouncement(ebHash=${ebHashHex()}, ebSize=$ebSize)"

        /** Factory, decoding, and encoding helpers for [EbReferencesAnnouncement] and `eb_references`. */
        public companion object {
            /**
             * Decodes a 2-element `[eb_hash, eb_size]` CBOR array into an [EbReferencesAnnouncement].
             *
             * @param item Parsed 2-element CBOR array containing a 32-byte hash and an unsigned 32-bit size.
             * @return Decoded [EbReferencesAnnouncement].
             * @throws CborException If [item] does not match `[hash32, uint32]`.
             */
            @JvmStatic
            @Throws(CborException::class)
            public fun fromDataItem(item: CborDataItem): EbReferencesAnnouncement {
                val arr = requireArray(item, "EbReferencesAnnouncement", minSize = 2, maxSize = 2)
                val hash = requireBytes(arr[0], "EbReferencesAnnouncement.ebHash", expectedSize = 32)
                val size = requireUint32(arr[1], "EbReferencesAnnouncement.ebSize")
                return EbReferencesAnnouncement(hash, size)
            }

            /**
             * Decodes a complete Dijkstra `eb_references = nonempty_omap<hash32, uint .size 4>` map from [bytes],
             * preserving exact wire entry order and rejecting empty maps or duplicate transaction hashes.
             *
             * @param bytes Complete CBOR-encoded `eb_references` map bytes.
             * @param era Era preset supplying default decoder configuration (defaults to [CardanoEra.DIJKSTRA]).
             * @return Ordered map of lowercase hex 32-byte transaction hashes to unsigned 32-bit sizes.
             * @throws CborException If [bytes] is empty, malformed, has trailing data, contains duplicate keys,
             * or has invalid hash or uint32 size entries.
             */
            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun decodeEbReferences(
                bytes: ByteArray,
                era: CardanoEra = CardanoEra.DIJKSTRA,
            ): CborOrderedMap<String, Long> = CardanoStreamDecoders.decodeEbReferences(bytes, era.decoderConfig)

            /**
             * Decodes a complete Dijkstra `eb_references` map from [bytes] under explicit [config] and [maxMessageBytes],
             * preserving wire entry order and enforcing non-empty, duplicate-free map semantics.
             *
             * @param bytes Complete CBOR-encoded `eb_references` map bytes.
             * @param config Custom [CborDecoderConfig] governing parsing (duplicate map keys are always rejected).
             * @param maxMessageBytes Maximum permitted message size in bytes.
             * @return Ordered map of lowercase hex 32-byte transaction hashes to unsigned 32-bit sizes.
             * @throws CborException If [bytes] exceeds [maxMessageBytes], is malformed, has trailing data,
             * is empty, or contains duplicate keys or invalid entries.
             */
            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun decodeEbReferences(
                bytes: ByteArray,
                config: CborDecoderConfig,
                maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
            ): CborOrderedMap<String, Long> = CardanoStreamDecoders.decodeEbReferences(bytes, config, maxMessageBytes)

            /**
             * Decodes a complete Dijkstra `eb_references` map from [bytes] using [config], which overrides
             * `era.decoderConfig`.
             *
             * @param bytes Complete CBOR-encoded `eb_references` map bytes.
             * @param era Era parameter retained for overload parity; [config] overrides `era.decoderConfig`.
             * @param config Explicit [CborDecoderConfig] used to decode [bytes] (overrides `era.decoderConfig`).
             * @return Ordered map of lowercase hex 32-byte transaction hashes to unsigned 32-bit sizes.
             * @throws CborException If [bytes] is malformed, has trailing data, is empty, or contains duplicate keys or invalid entries.
             */
            @JvmStatic
            @Throws(CborException::class)
            public fun decodeEbReferences(
                bytes: ByteArray,
                era: CardanoEra,
                config: CborDecoderConfig,
            ): CborOrderedMap<String, Long> = CardanoStreamDecoders.decodeEbReferences(bytes, config)

            /**
             * Decodes a complete Dijkstra `eb_references` map from [buffer] under [era] decoder defaults,
             * advancing the buffer position to its limit.
             *
             * @param buffer Readable buffer containing a complete CBOR-encoded `eb_references` map.
             * @param era Era preset supplying default decoder configuration (defaults to [CardanoEra.DIJKSTRA]).
             * @return Ordered map of lowercase hex 32-byte transaction hashes to unsigned 32-bit sizes.
             * @throws CborException If [buffer] is malformed, has trailing data, is empty, or contains duplicate keys or invalid entries.
             */
            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun decodeEbReferences(
                buffer: LongByteBuffer,
                era: CardanoEra = CardanoEra.DIJKSTRA,
            ): CborOrderedMap<String, Long> = CardanoStreamDecoders.decodeEbReferences(buffer, era.decoderConfig)

            /**
             * Decodes a complete Dijkstra `eb_references` map from [buffer] under explicit [config] and [maxMessageBytes],
             * advancing the buffer position to its limit.
             *
             * @param buffer Readable buffer containing a complete CBOR-encoded `eb_references` map.
             * @param config Custom [CborDecoderConfig] governing parsing (duplicate map keys are always rejected).
             * @param maxMessageBytes Maximum permitted message size in bytes.
             * @return Ordered map of lowercase hex 32-byte transaction hashes to unsigned 32-bit sizes.
             * @throws CborException If [buffer] exceeds [maxMessageBytes], is malformed, has trailing data,
             * is empty, or contains duplicate keys or invalid entries.
             */
            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun decodeEbReferences(
                buffer: LongByteBuffer,
                config: CborDecoderConfig,
                maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
            ): CborOrderedMap<String, Long> = CardanoStreamDecoders.decodeEbReferences(buffer, config, maxMessageBytes)

            /**
             * Decodes a complete Dijkstra `eb_references` map from [buffer] using [config], which overrides
             * `era.decoderConfig`, advancing the buffer position to its limit.
             *
             * @param buffer Readable buffer containing a complete CBOR-encoded `eb_references` map.
             * @param era Era parameter retained for overload parity; [config] overrides `era.decoderConfig`.
             * @param config Explicit [CborDecoderConfig] used to decode [buffer] (overrides `era.decoderConfig`).
             * @return Ordered map of lowercase hex 32-byte transaction hashes to unsigned 32-bit sizes.
             * @throws CborException If [buffer] is malformed, has trailing data, is empty, or contains duplicate keys or invalid entries.
             */
            @JvmStatic
            @Throws(CborException::class)
            public fun decodeEbReferences(
                buffer: LongByteBuffer,
                era: CardanoEra,
                config: CborDecoderConfig,
            ): CborOrderedMap<String, Long> = CardanoStreamDecoders.decodeEbReferences(buffer, config)

            /**
             * Decodes the first Dijkstra `eb_references` map from [bytes] under [era] decoder defaults,
             * ignoring any trailing bytes after the map.
             *
             * @param bytes CBOR bytes starting with an `eb_references` map.
             * @param era Era preset supplying default decoder configuration (defaults to [CardanoEra.DIJKSTRA]).
             * @return Ordered map of lowercase hex 32-byte transaction hashes to unsigned 32-bit sizes.
             * @throws CborException If the leading map is malformed, empty, or contains duplicate keys or invalid entries.
             */
            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun decodeFirstEbReferences(
                bytes: ByteArray,
                era: CardanoEra = CardanoEra.DIJKSTRA,
            ): CborOrderedMap<String, Long> =
                CardanoStreamDecoders.decodeEbReferences(bytes, era.decoderConfig, requireFullInput = false)

            /**
             * Decodes the first Dijkstra `eb_references` map from [bytes] under explicit [config] and [maxMessageBytes],
             * ignoring any trailing bytes after the map.
             *
             * @param bytes CBOR bytes starting with an `eb_references` map.
             * @param config Custom [CborDecoderConfig] governing parsing (duplicate map keys are always rejected).
             * @param maxMessageBytes Maximum permitted message size in bytes.
             * @return Ordered map of lowercase hex 32-byte transaction hashes to unsigned 32-bit sizes.
             * @throws CborException If the leading map exceeds [maxMessageBytes], is malformed, empty,
             * or contains duplicate keys or invalid entries.
             */
            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun decodeFirstEbReferences(
                bytes: ByteArray,
                config: CborDecoderConfig,
                maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
            ): CborOrderedMap<String, Long> =
                CardanoStreamDecoders.decodeEbReferences(bytes, config, maxMessageBytes, requireFullInput = false)

            /**
             * Decodes the first Dijkstra `eb_references` map from [bytes] using [config], which overrides
             * `era.decoderConfig`, ignoring any trailing bytes after the map.
             *
             * @param bytes CBOR bytes starting with an `eb_references` map.
             * @param era Era parameter retained for overload parity; [config] overrides `era.decoderConfig`.
             * @param config Explicit [CborDecoderConfig] used to decode [bytes] (overrides `era.decoderConfig`).
             * @return Ordered map of lowercase hex 32-byte transaction hashes to unsigned 32-bit sizes.
             * @throws CborException If the leading map is malformed, empty, or contains duplicate keys or invalid entries.
             */
            @JvmStatic
            @Throws(CborException::class)
            public fun decodeFirstEbReferences(
                bytes: ByteArray,
                era: CardanoEra,
                config: CborDecoderConfig,
            ): CborOrderedMap<String, Long> =
                CardanoStreamDecoders.decodeEbReferences(bytes, config, requireFullInput = false)

            /**
             * Decodes the first Dijkstra `eb_references` map from [buffer] under [era] decoder defaults,
             * advancing the buffer position past the consumed map while leaving trailing bytes unread.
             *
             * @param buffer Readable buffer starting with an `eb_references` map.
             * @param era Era preset supplying default decoder configuration (defaults to [CardanoEra.DIJKSTRA]).
             * @return Ordered map of lowercase hex 32-byte transaction hashes to unsigned 32-bit sizes.
             * @throws CborException If the leading map is malformed, empty, or contains duplicate keys or invalid entries.
             */
            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun decodeFirstEbReferences(
                buffer: LongByteBuffer,
                era: CardanoEra = CardanoEra.DIJKSTRA,
            ): CborOrderedMap<String, Long> =
                CardanoStreamDecoders.decodeEbReferences(buffer, era.decoderConfig, requireFullInput = false)

            /**
             * Decodes the first Dijkstra `eb_references` map from [buffer] under explicit [config] and [maxMessageBytes],
             * advancing the buffer position past the consumed map while leaving trailing bytes unread.
             *
             * @param buffer Readable buffer starting with an `eb_references` map.
             * @param config Custom [CborDecoderConfig] governing parsing (duplicate map keys are always rejected).
             * @param maxMessageBytes Maximum permitted message size in bytes.
             * @return Ordered map of lowercase hex 32-byte transaction hashes to unsigned 32-bit sizes.
             * @throws CborException If the leading map exceeds [maxMessageBytes], is malformed, empty,
             * or contains duplicate keys or invalid entries.
             */
            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun decodeFirstEbReferences(
                buffer: LongByteBuffer,
                config: CborDecoderConfig,
                maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
            ): CborOrderedMap<String, Long> =
                CardanoStreamDecoders.decodeEbReferences(buffer, config, maxMessageBytes, requireFullInput = false)

            /**
             * Decodes the first Dijkstra `eb_references` map from [buffer] using [config], which overrides
             * `era.decoderConfig`, advancing the buffer position past the consumed map.
             *
             * @param buffer Readable buffer starting with an `eb_references` map.
             * @param era Era parameter retained for overload parity; [config] overrides `era.decoderConfig`.
             * @param config Explicit [CborDecoderConfig] used to decode [buffer] (overrides `era.decoderConfig`).
             * @return Ordered map of lowercase hex 32-byte transaction hashes to unsigned 32-bit sizes.
             * @throws CborException If the leading map is malformed, empty, or contains duplicate keys or invalid entries.
             */
            @JvmStatic
            @Throws(CborException::class)
            public fun decodeFirstEbReferences(
                buffer: LongByteBuffer,
                era: CardanoEra,
                config: CborDecoderConfig,
            ): CborOrderedMap<String, Long> =
                CardanoStreamDecoders.decodeEbReferences(buffer, config, requireFullInput = false)

            /**
             * Encodes Dijkstra `eb_references = nonempty_omap<hash32, uint .size 4>` while strictly
             * preserving entry order on the wire.
             *
             * @param references Non-empty ordered map of hex-encoded 32-byte transaction hashes to unsigned 32-bit sizes.
             * @return CBOR-encoded `eb_references` byte array.
             * @throws IllegalArgumentException If any key in [references] is not a valid even-length hexadecimal string.
             * @throws CborException If [references] is empty, any decoded key is not 32 bytes, or any size is outside
             * the unsigned 32-bit range `0` through `4_294_967_295`.
             */
            @JvmStatic
            @Throws(CborException::class)
            public fun encodeEbReferences(references: CborOrderedMap<String, Long>): ByteArray {
                if (references.isEmpty()) {
                    throw CborException("Dijkstra eb_references (nonempty_omap) must not be empty")
                }
                return references.encodeToByteArray(
                    { txHashHex ->
                        val raw = txHashHex.hexToByteArray()
                        checkHashSize(raw, 32, "eb_references.txHash")
                        CborByteString(LongByteBuffer.wrap(raw))
                    },
                    { txSize ->
                        if (txSize !in 0L..MAX_UINT32) {
                            throw CborException("eb_references.txSize must fit in uint32 (0..$MAX_UINT32), got $txSize")
                        }
                        CborInteger(txSize)
                    },
                )
            }
        }
    }

/**
 * Cardano `credential = [0, addr_keyhash // 1, script_hash]`, used across stake credentials,
 * governance credentials, native `script_require_guard` (`(6, credential)`), and Dijkstra `guards`.
 */
public sealed class CardanoCredential {
    /** Discriminator tag (`0` for [KeyHash], `1` for [ScriptHash]). */
    public abstract val tag: Int

    /**
     * Returns a defensive copy of the 28-byte credential hash.
     *
     * @return Fresh copy of the 28-byte hash.
     */
    public abstract fun hash(): ByteArray

    @JvmSynthetic
    internal abstract fun internalHashBytes(): ByteArray

    /**
     * Returns the lowercase hexadecimal encoding of the 28-byte credential hash.
     *
     * @return 56-character lowercase hexadecimal hash string.
     */
    public fun hashHex(): String = internalHashBytes().toHexString()

    /**
     * Converts this credential into its canonical 2-element CBOR array `[tag, hash28]`.
     *
     * @return CBOR array representing this credential.
     */
    public fun toDataItem(): CborArray =
        CborArray(
            mutableListOf(
                CborInteger(tag.toLong()),
                CborByteString(LongByteBuffer.wrap(hash())),
            ),
        )

    /**
     * Verification key hash credential `[0, addr_keyhash]`.
     */
    public class KeyHash private constructor(
        private val hashBytes: ByteArray,
        @Suppress("UNUSED_PARAMETER")
        trustedMarker: Boolean,
    ) : CardanoCredential() {
        /**
         * Creates a key-hash credential from a 28-byte `addr_keyhash`.
         *
         * @param hash 28-byte verification key hash (defensively copied).
         * @throws CborException If `hash.size != 28`.
         */
        @Throws(CborException::class)
        public constructor(hash: ByteArray) : this(hash.copyOf(), true)

        init {
            checkHashSize(hashBytes, 28, "CardanoCredential.KeyHash")
        }

        /** Always returns `0` (`addr_keyhash` discriminator). */
        override val tag: Int
            get() = 0

        /**
         * Returns a defensive copy of the 28-byte verification key hash.
         *
         * @return Fresh copy of the 28-byte key hash.
         */
        override fun hash(): ByteArray = hashBytes.copyOf()

        @JvmSynthetic
        override fun internalHashBytes(): ByteArray = hashBytes

        /**
         * Compares this key-hash credential to [other] by [hash] byte content.
         *
         * @param other Object to compare against.
         * @return `true` if [other] is a [KeyHash] with identical 28-byte hash contents, or `false` otherwise.
         */
        override fun equals(other: Any?): Boolean =
            this === other || (other is KeyHash && hashBytes.contentEquals(other.hashBytes))

        /**
         * Computes a hash code consistent with [equals] over the key-hash discriminator and 28-byte hash content.
         *
         * @return Hash code for this [KeyHash].
         */
        override fun hashCode(): Int = 31 * 0 + hashBytes.contentHashCode()

        /**
         * Returns a string representation containing the lowercase hex [hashHex].
         *
         * @return Human-readable representation of this [KeyHash].
         */
        override fun toString(): String = "CardanoCredential.KeyHash(${hashBytes.toHexString()})"

        internal companion object {
            @JvmSynthetic
            internal fun trusted(ownedHash: ByteArray): KeyHash = KeyHash(ownedHash, true)
        }
    }

    /**
     * Script hash credential `[1, script_hash]`.
     */
    public class ScriptHash private constructor(
        private val hashBytes: ByteArray,
        @Suppress("UNUSED_PARAMETER")
        trustedMarker: Boolean,
    ) : CardanoCredential() {
        /**
         * Creates a script-hash credential from a 28-byte `script_hash`.
         *
         * @param hash 28-byte script hash (defensively copied).
         * @throws CborException If `hash.size != 28`.
         */
        @Throws(CborException::class)
        public constructor(hash: ByteArray) : this(hash.copyOf(), true)

        init {
            checkHashSize(hashBytes, 28, "CardanoCredential.ScriptHash")
        }

        /** Always returns `1` (`script_hash` discriminator). */
        override val tag: Int
            get() = 1

        /**
         * Returns a defensive copy of the 28-byte script hash.
         *
         * @return Fresh copy of the 28-byte script hash.
         */
        override fun hash(): ByteArray = hashBytes.copyOf()

        @JvmSynthetic
        override fun internalHashBytes(): ByteArray = hashBytes

        /**
         * Compares this script-hash credential to [other] by [hash] byte content.
         *
         * @param other Object to compare against.
         * @return `true` if [other] is a [ScriptHash] with identical 28-byte hash contents, or `false` otherwise.
         */
        override fun equals(other: Any?): Boolean =
            this === other || (other is ScriptHash && hashBytes.contentEquals(other.hashBytes))

        /**
         * Computes a hash code consistent with [equals] over the script-hash discriminator and 28-byte hash content.
         *
         * @return Hash code for this [ScriptHash].
         */
        override fun hashCode(): Int = 31 * 1 + hashBytes.contentHashCode()

        /**
         * Returns a string representation containing the lowercase hex [hashHex].
         *
         * @return Human-readable representation of this [ScriptHash].
         */
        override fun toString(): String = "CardanoCredential.ScriptHash(${hashBytes.toHexString()})"

        internal companion object {
            @JvmSynthetic
            internal fun trusted(ownedHash: ByteArray): ScriptHash = ScriptHash(ownedHash, true)
        }
    }

    /** Factory and decoding helpers for [CardanoCredential]. */
    public companion object {
        /**
         * Decodes a 2-element `[0, addr_keyhash]` or `[1, script_hash]` CBOR array into a [CardanoCredential].
         *
         * @param item Parsed 2-element CBOR array representing a credential.
         * @return Decoded [KeyHash] or [ScriptHash].
         * @throws CborException If [item] is not a 2-element array, uses an unknown tag, or has a hash length other than 28 bytes.
         */
        @JvmStatic
        @Throws(CborException::class)
        public fun fromDataItem(item: CborDataItem): CardanoCredential {
            val arr = requireArray(item, "CardanoCredential", minSize = 2, maxSize = 2)
            return when (requireBoundedInt(arr[0], 0, 1, "CardanoCredential.kind")) {
                0 -> KeyHash.trusted(requireBytes(arr[1], "CardanoCredential.addrKeyHash", expectedSize = 28))
                else -> ScriptHash.trusted(requireBytes(arr[1], "CardanoCredential.scriptHash", expectedSize = 28))
            }
        }
    }
}

/**
 * Dijkstra `account_balance_interval` CDDL model used by `transaction_body` keys `26` and `27`.
 *
 * Supported variants match `dijkstra.cddl`:
 * - [Exact]: `coin`
 * - [LowerBound]: `[inclusive_lower_bound : coin, nil]`
 * - [UpperBound]: `[nil, exclusive_upper_bound : coin]`
 * - [BothBounds]: `[inclusive_lower_bound : coin, exclusive_upper_bound : coin]`
 *
 * Rejects `[nil, nil]` per `dijkstra.cddl` and `Cardano.Ledger.Dijkstra.Scripts`.
 */
public sealed class AccountBalanceInterval {
    /**
     * Converts this interval into its canonical CBOR representation (unsigned integer for [Exact] or 2-element array).
     *
     * @return CBOR data item representing this interval.
     */
    public abstract fun toDataItem(): CborDataItem

    /**
     * Exact reward-account balance constraint encoded directly as a `coin` unsigned 64-bit integer.
     *
     * @constructor Creates an exact balance constraint from a [BigInteger] coin value in `0` through `2^64 - 1`.
     * @property coin Exact required account balance in lovelace (`0` through `2^64 - 1`).
     * @throws CborException If [coin] is negative or exceeds `2^64 - 1`.
     */
    public class Exact
        @Throws(CborException::class)
        constructor(
            public val coin: BigInteger,
        ) : AccountBalanceInterval() {
            init {
                validateCoin(coin, "AccountBalanceInterval.Exact")
            }

            /**
             * Creates an exact balance constraint from a non-negative `Long` lovelace value.
             *
             * @param coin Non-negative lovelace balance.
             * @throws CborException If `coin < 0`.
             */
            @Throws(CborException::class)
            public constructor(coin: Long) : this(nonNegativeLongToBigInt(coin, "AccountBalanceInterval.Exact"))

            /**
             * Converts this exact balance constraint to a [CborInteger].
             *
             * @return Unsigned CBOR integer for [coin].
             */
            override fun toDataItem(): CborDataItem = CborInteger(coin)

            /**
             * Compares this exact balance constraint to [other] by [coin].
             *
             * @param other Object to compare against.
             * @return `true` if [other] is an [Exact] with equal [coin], or `false` otherwise.
             */
            override fun equals(other: Any?): Boolean = this === other || (other is Exact && coin == other.coin)

            /**
             * Computes a hash code from [coin].
             *
             * @return Hash code for this [Exact].
             */
            override fun hashCode(): Int = coin.hashCode()

            /**
             * Returns a string representation containing [coin].
             *
             * @return Human-readable representation of this [Exact].
             */
            override fun toString(): String = "AccountBalanceInterval.Exact($coin)"
        }

    /**
     * Lower-bounded reward-account balance constraint `[inclusive_lower_bound : coin, nil]`.
     *
     * @constructor Creates a lower-bound constraint from a [BigInteger] coin value in `0` through `2^64 - 1`.
     * @property inclusiveLower Inclusive lower balance bound in lovelace (`0` through `2^64 - 1`).
     * @throws CborException If [inclusiveLower] is negative or exceeds `2^64 - 1`.
     */
    public class LowerBound
        @Throws(CborException::class)
        constructor(
            public val inclusiveLower: BigInteger,
        ) : AccountBalanceInterval() {
            init {
                validateCoin(inclusiveLower, "AccountBalanceInterval.LowerBound")
            }

            /**
             * Creates a lower-bound constraint from a non-negative `Long` lovelace value.
             *
             * @param inclusiveLower Non-negative inclusive lower bound in lovelace.
             * @throws CborException If `inclusiveLower < 0`.
             */
            @Throws(CborException::class)
            public constructor(inclusiveLower: Long) : this(nonNegativeLongToBigInt(inclusiveLower, "AccountBalanceInterval.LowerBound"))

            /**
             * Converts this lower-bound constraint to `[inclusiveLower, nil]`.
             *
             * @return 2-element [CborArray] with `nil` as the upper bound.
             */
            override fun toDataItem(): CborDataItem =
                CborArray(mutableListOf(CborInteger(inclusiveLower), CborSimpleValue.NULL))

            /**
             * Compares this lower-bound constraint to [other] by [inclusiveLower].
             *
             * @param other Object to compare against.
             * @return `true` if [other] is a [LowerBound] with equal [inclusiveLower], or `false` otherwise.
             */
            override fun equals(other: Any?): Boolean =
                this === other || (other is LowerBound && inclusiveLower == other.inclusiveLower)

            /**
             * Computes a hash code consistent with [equals] from [inclusiveLower].
             *
             * @return Hash code for this [LowerBound].
             */
            override fun hashCode(): Int = 31 * 1 + inclusiveLower.hashCode()

            /**
             * Returns a string representation containing [inclusiveLower].
             *
             * @return Human-readable representation of this [LowerBound].
             */
            override fun toString(): String = "AccountBalanceInterval.LowerBound($inclusiveLower)"
        }

    /**
     * Upper-bounded reward-account balance constraint `[nil, exclusive_upper_bound : coin]`.
     *
     * @constructor Creates an upper-bound constraint from a [BigInteger] coin value in `0` through `2^64 - 1`.
     * @property exclusiveUpper Exclusive upper balance bound in lovelace (`0` through `2^64 - 1`).
     * @throws CborException If [exclusiveUpper] is negative or exceeds `2^64 - 1`.
     */
    public class UpperBound
        @Throws(CborException::class)
        constructor(
            public val exclusiveUpper: BigInteger,
        ) : AccountBalanceInterval() {
            init {
                validateCoin(exclusiveUpper, "AccountBalanceInterval.UpperBound")
            }

            /**
             * Creates an upper-bound constraint from a non-negative `Long` lovelace value.
             *
             * @param exclusiveUpper Non-negative exclusive upper bound in lovelace.
             * @throws CborException If `exclusiveUpper < 0`.
             */
            @Throws(CborException::class)
            public constructor(exclusiveUpper: Long) : this(nonNegativeLongToBigInt(exclusiveUpper, "AccountBalanceInterval.UpperBound"))

            /**
             * Converts this upper-bound constraint to `[nil, exclusiveUpper]`.
             *
             * @return 2-element [CborArray] with `nil` as the lower bound.
             */
            override fun toDataItem(): CborDataItem =
                CborArray(mutableListOf(CborSimpleValue.NULL, CborInteger(exclusiveUpper)))

            /**
             * Compares this upper-bound constraint to [other] by [exclusiveUpper].
             *
             * @param other Object to compare against.
             * @return `true` if [other] is an [UpperBound] with equal [exclusiveUpper], or `false` otherwise.
             */
            override fun equals(other: Any?): Boolean =
                this === other || (other is UpperBound && exclusiveUpper == other.exclusiveUpper)

            /**
             * Computes a hash code consistent with [equals] from [exclusiveUpper].
             *
             * @return Hash code for this [UpperBound].
             */
            override fun hashCode(): Int = 31 * 2 + exclusiveUpper.hashCode()

            /**
             * Returns a string representation containing [exclusiveUpper].
             *
             * @return Human-readable representation of this [UpperBound].
             */
            override fun toString(): String = "AccountBalanceInterval.UpperBound($exclusiveUpper)"
        }

    /**
     * Two-sided reward-account balance interval `[inclusive_lower_bound : coin, exclusive_upper_bound : coin]`.
     *
     * @constructor Creates a two-sided interval from [BigInteger] coin values in `0` through `2^64 - 1`.
     * @property inclusiveLower Inclusive lower balance bound in lovelace (`0` through `2^64 - 1`).
     * @property exclusiveUpper Exclusive upper balance bound in lovelace (`0` through `2^64 - 1`).
     * @throws CborException If [inclusiveLower] or [exclusiveUpper] is negative or exceeds `2^64 - 1`.
     */
    public class BothBounds
        @Throws(CborException::class)
        constructor(
            public val inclusiveLower: BigInteger,
            public val exclusiveUpper: BigInteger,
        ) : AccountBalanceInterval() {
            init {
                validateCoin(inclusiveLower, "AccountBalanceInterval.BothBounds.lower")
                validateCoin(exclusiveUpper, "AccountBalanceInterval.BothBounds.upper")
            }

            /**
             * Creates a two-sided interval from non-negative `Long` lovelace values.
             *
             * @param inclusiveLower Non-negative inclusive lower bound in lovelace.
             * @param exclusiveUpper Non-negative exclusive upper bound in lovelace.
             * @throws CborException If either bound is negative.
             */
            @Throws(CborException::class)
            public constructor(
                inclusiveLower: Long,
                exclusiveUpper: Long,
            ) : this(
                nonNegativeLongToBigInt(inclusiveLower, "AccountBalanceInterval.BothBounds.lower"),
                nonNegativeLongToBigInt(exclusiveUpper, "AccountBalanceInterval.BothBounds.upper"),
            )

            /**
             * Converts this two-sided interval to `[inclusiveLower, exclusiveUpper]`.
             *
             * @return 2-element [CborArray] containing both coin bounds.
             */
            override fun toDataItem(): CborDataItem =
                CborArray(mutableListOf(CborInteger(inclusiveLower), CborInteger(exclusiveUpper)))

            /**
             * Compares this two-sided interval to [other] by [inclusiveLower] and [exclusiveUpper].
             *
             * @param other Object to compare against.
             * @return `true` if [other] is a [BothBounds] with equal bounds, or `false` otherwise.
             */
            override fun equals(other: Any?): Boolean =
                this === other ||
                    (other is BothBounds && inclusiveLower == other.inclusiveLower && exclusiveUpper == other.exclusiveUpper)

            /**
             * Computes a hash code consistent with [equals] from [inclusiveLower] and [exclusiveUpper].
             *
             * @return Hash code for this [BothBounds].
             */
            override fun hashCode(): Int = 31 * inclusiveLower.hashCode() + exclusiveUpper.hashCode()

            /**
             * Returns a string representation showing the half-open interval `[inclusiveLower, exclusiveUpper)`.
             *
             * @return Human-readable representation of this [BothBounds].
             */
            override fun toString(): String = "AccountBalanceInterval.BothBounds([$inclusiveLower, $exclusiveUpper))"
        }

    /** Factory and decoding helpers for [AccountBalanceInterval]. */
    public companion object {
        /**
         * Decodes an `account_balance_interval` [CborDataItem] into [Exact], [LowerBound], [UpperBound], or [BothBounds].
         *
         * @param item Parsed CBOR unsigned integer or 2-element bound array.
         * @return Decoded [AccountBalanceInterval].
         * @throws CborException If [item] is `[nil, nil]` or does not match a valid `account_balance_interval` encoding.
         */
        @JvmStatic
        @Throws(CborException::class)
        public fun fromDataItem(item: CborDataItem): AccountBalanceInterval {
            if (item is CborInteger && item.tag == null) {
                return Exact(requireCoinBigInt(item, "AccountBalanceInterval.exact"))
            }
            val arr = requireArray(item, "AccountBalanceInterval", minSize = 2, maxSize = 2)
            val lower = if (isCborNull(arr[0])) null else requireCoinBigInt(arr[0], "AccountBalanceInterval.lower")
            val upper = if (isCborNull(arr[1])) null else requireCoinBigInt(arr[1], "AccountBalanceInterval.upper")
            return when {
                lower != null && upper != null -> BothBounds(lower, upper)
                lower != null -> LowerBound(lower)
                upper != null -> UpperBound(upper)
                else -> throw CborException("AccountBalanceInterval bounds cannot both be nil")
            }
        }

        private fun validateCoin(
            coin: BigInteger,
            context: String,
        ) {
            if (coin < BigInteger.ZERO || coin > CborInteger.MAX_VALUE) {
                throw CborException("$context must be in 0..2^64-1, got $coin")
            }
        }

        private fun nonNegativeLongToBigInt(
            coin: Long,
            context: String,
        ): BigInteger {
            if (coin < 0L) throw CborException("$context must be non-negative, got $coin")
            return BigInteger.valueOf(coin)
        }
    }
}

/**
 * Cardano Plutus script language version (`language` tags `0` through `3` in `dijkstra.cddl`).
 *
 * @property languageId Wire integer language identifier (`0` for V1 through `3` for V4).
 * @property scriptHashPrefixByte Domain-separation prefix byte prepended when hashing scripts of this version.
 * @property introducedInEra Earliest [CardanoEra] in which this Plutus language version is valid.
 */
public enum class PlutusLanguage(
    public val languageId: Int,
    public val scriptHashPrefixByte: Byte,
    public val introducedInEra: CardanoEra,
) {
    /** Plutus V1 (`language = 0`, hash prefix `0x01`), introduced in [CardanoEra.ALONZO]. */
    PLUTUS_V1(0, 0x01, CardanoEra.ALONZO),

    /** Plutus V2 (`language = 1`, hash prefix `0x02`), introduced in [CardanoEra.BABBAGE]. */
    PLUTUS_V2(1, 0x02, CardanoEra.BABBAGE),

    /** Plutus V3 (`language = 2`, hash prefix `0x03`), introduced in [CardanoEra.CONWAY]. */
    PLUTUS_V3(2, 0x03, CardanoEra.CONWAY),

    /** Plutus V4 (`language = 3`, hash prefix `0x04`), introduced in [CardanoEra.DIJKSTRA]. */
    PLUTUS_V4(3, 0x04, CardanoEra.DIJKSTRA), ;

    /** Lookup helpers for [PlutusLanguage]. */
    public companion object {
        /**
         * Resolves a wire `language` integer ID (`0` through `3`) to its [PlutusLanguage], verifying it is
         * supported in [era].
         *
         * @param languageId Wire Plutus language identifier (`0` through `3`).
         * @param era Target ledger era to validate language availability against (defaults to [CardanoEra.DIJKSTRA]).
         * @return Matching [PlutusLanguage].
         * @throws CborException If [languageId] is unknown or not supported in [era].
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun fromLanguageId(
            languageId: Int,
            era: CardanoEra = CardanoEra.DIJKSTRA,
        ): PlutusLanguage {
            val lang =
                entries.firstOrNull { it.languageId == languageId }
                    ?: throw CborException("Unknown Plutus language ID: $languageId")
            if (era < lang.introducedInEra) {
                throw CborException("$lang (languageId=$languageId) is not supported in $era (introduced in ${lang.introducedInEra})")
            }
            return lang
        }
    }
}

/**
 * Cardano native script AST (`native_script` in `dijkstra.cddl`), supporting Allegra through Conway
 * variants `0` through `5` plus Dijkstra's 7th variant `script_require_guard = (6, credential)`.
 */
public sealed class CardanoNativeScript private constructor(
    @get:JvmSynthetic
    internal val outerChunkedFlag: Boolean,
    @get:JvmSynthetic
    internal val scriptsChunkedFlag: Boolean,
) {
    /**
     * Converts this native script AST into a slice-locked lazy CBOR array backed by exact wire bytes,
     * preserving indefinite-length framing when decoded from an indefinite-length CBOR array.
     *
     * Child `CborDataItem` nodes materialize on demand only if inspected or mutated, allowing
     * [Cbor][technology.westberg.kotlinx.cbor.Cbor] and [CardanoCbor][technology.westberg.kotlinx.cbor.cardano.CardanoCbor]
     * encoders to splice the raw wire bytes directly without intermediate AST allocation.
     *
     * @return Slice-locked CBOR array representing this native script.
     */
    public abstract fun toDataItem(): CborArray

    /**
     * Encodes this [CardanoNativeScript] directly to canonical CBOR bytes using an exact-length two-pass
     * iterative writer without allocating intermediate [CborArray] trees or cloning 28-byte hashes.
     *
     * @return Canonical CBOR-encoded native script byte array.
     * @throws CborException If the encoded payload exceeds `Int.MAX_VALUE` bytes.
     */
    @Throws(CborException::class)
    public fun encodeToByteArray(): ByteArray = encodeNativeScriptToByteArray(this)

    /**
     * Encodes this [CardanoNativeScript] directly into [buffer] without flipping its cursor, or allocates a
     * new readable [LongByteBuffer] when [buffer] is `null`.
     *
     * Uses an exact-length two-pass iterative writer without allocating intermediate [CborArray] trees or
     * cloning 28-byte hashes.
     *
     * @param buffer Optional destination buffer to append to, or `null` to allocate a new readable buffer.
     * @return Destination [buffer] (with advanced position) or newly allocated readable [LongByteBuffer].
     * @throws UnsupportedOperationException If [buffer] is read-only.
     * @throws CborException If [buffer] has insufficient remaining space.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public fun encode(buffer: LongByteBuffer? = null): LongByteBuffer = encodeNativeScriptToBuffer(this, buffer)

    /**
     * Synchronously streams this [CardanoNativeScript] directly into [generator] iteratively without
     * allocating intermediate [CborArray] trees or cloning 28-byte hashes.
     *
     * @param generator Destination streaming CBOR generator.
     * @throws CborException If writing CBOR tokens fails.
     */
    @Throws(CborException::class)
    public fun writeToBlocking(generator: CborGenerator) {
        writeNativeScriptBlockingIterative(this, generator)
    }

    /**
     * Streams this [CardanoNativeScript] directly into [generator] iteratively without allocating
     * intermediate [CborArray] trees or cloning 28-byte hashes.
     *
     * @param generator Destination streaming CBOR generator.
     * @throws CborException If writing CBOR tokens fails.
     */
    @Throws(CborException::class)
    public suspend fun writeTo(generator: CborGenerator) {
        writeNativeScriptSuspendIterative(this, generator)
    }

    /**
     * Signature requirement script `script_pubkey = (0, addr_keyhash)`.
     */
    public class PubKey private constructor(
        private val hashBytes: ByteArray,
        outerChunked: Boolean,
        @Suppress("UNUSED_PARAMETER")
        trustedMarker: Boolean,
    ) : CardanoNativeScript(outerChunked, false) {
        /**
         * Creates a `script_pubkey` native script requiring a signature for the 28-byte `keyHash`.
         *
         * @param keyHash 28-byte verification key hash (defensively copied).
         * @throws CborException If `keyHash.size != 28`.
         */
        @Throws(CborException::class)
        public constructor(keyHash: ByteArray) : this(keyHash.copyOf(), false, true)

        init {
            checkHashSize(hashBytes, 28, "CardanoNativeScript.PubKey")
        }

        /**
         * Returns a defensive copy of the 28-byte verification key hash.
         *
         * @return Fresh copy of the 28-byte key hash.
         */
        public fun keyHash(): ByteArray = hashBytes.copyOf()

        @JvmSynthetic
        internal fun internalKeyHashBytes(): ByteArray = hashBytes

        /**
         * Converts this script to a slice-locked `[0, keyHash]` CBOR array.
         *
         * @return 2-element slice-locked CBOR array representing `script_pubkey`.
         */
        override fun toDataItem(): CborArray = toSliceLockedDataItem(this)

        /**
         * Compares this `script_pubkey` node to [other] by `keyHash` byte content.
         *
         * @param other Object to compare against.
         * @return `true` if [other] is a [PubKey] with identical 28-byte key hash contents, or `false` otherwise.
         */
        override fun equals(other: Any?): Boolean =
            this === other || (other is PubKey && hashBytes.contentEquals(other.hashBytes))

        /**
         * Computes a content hash code over the 28-byte verification key hash.
         *
         * @return Hash code for this [PubKey].
         */
        override fun hashCode(): Int = hashBytes.contentHashCode()

        internal companion object {
            @JvmSynthetic
            internal fun trusted(
                ownedKeyHash: ByteArray,
                outerChunked: Boolean = false,
            ): PubKey = PubKey(ownedKeyHash, outerChunked, true)
        }
    }

    /**
     * Conjunction script `script_all = (1, [ * native_script ])` requiring all child `scripts` to succeed.
     *
     * @property scripts Immutable list of child native scripts that must all be satisfied.
     */
    public class All private constructor(
        public val scripts: List<CardanoNativeScript>,
        outerChunked: Boolean,
        scriptsChunked: Boolean,
        @Suppress("UNUSED_PARAMETER")
        trustedMarker: Boolean,
    ) : CardanoNativeScript(outerChunked, scriptsChunked) {
        /**
         * Creates a `script_all` conjunction script, defensively copying `scripts`.
         *
         * @param scripts Child native scripts that must all be satisfied.
         */
        public constructor(scripts: List<CardanoNativeScript>) : this(scripts.toList(), false, false, true)

        /**
         * Iteratively converts this `script_all` AST into a slice-locked `[1, [ * native_script ]]` CBOR array.
         *
         * @return Slice-locked CBOR array representing `script_all`.
         */
        override fun toDataItem(): CborArray = toSliceLockedDataItem(this)

        /**
         * Iteratively compares this `script_all` AST to [other] for structural equality over `scripts`.
         *
         * @param other Object to compare against.
         * @return `true` if [other] is an [All] with structurally equal child `scripts`, or `false` otherwise.
         */
        override fun equals(other: Any?): Boolean =
            this === other || (other is All && nativeScriptEqualsIterative(this, other))

        /**
         * Iteratively computes a hash code consistent with [equals] over this [All] script and its child `scripts`.
         *
         * @return Hash code for this [All].
         */
        override fun hashCode(): Int = nativeScriptHashCodeIterative(this)

        internal companion object {
            @JvmSynthetic
            internal fun trusted(
                ownedScripts: List<CardanoNativeScript>,
                outerChunked: Boolean = false,
                scriptsChunked: Boolean = false,
            ): All = All(ownedScripts, outerChunked, scriptsChunked, true)
        }
    }

    /**
     * Disjunction script `script_any = (2, [ * native_script ])` requiring at least one child script to succeed.
     *
     * @property scripts Immutable list of child native scripts of which at least one must be satisfied.
     */
    public class AnyScript private constructor(
        public val scripts: List<CardanoNativeScript>,
        outerChunked: Boolean,
        scriptsChunked: Boolean,
        @Suppress("UNUSED_PARAMETER")
        trustedMarker: Boolean,
    ) : CardanoNativeScript(outerChunked, scriptsChunked) {
        /**
         * Creates a `script_any` disjunction script, defensively copying `scripts`.
         *
         * @param scripts Child native scripts of which at least one must be satisfied.
         */
        public constructor(scripts: List<CardanoNativeScript>) : this(scripts.toList(), false, false, true)

        /**
         * Iteratively converts this `script_any` AST into a slice-locked `[2, [ * native_script ]]` CBOR array.
         *
         * @return Slice-locked CBOR array representing `script_any`.
         */
        override fun toDataItem(): CborArray = toSliceLockedDataItem(this)

        /**
         * Iteratively compares this `script_any` AST to [other] for structural equality over `scripts`.
         *
         * @param other Object to compare against.
         * @return `true` if [other] is an [AnyScript] with structurally equal child `scripts`, or `false` otherwise.
         */
        override fun equals(other: Any?): Boolean =
            this === other || (other is AnyScript && nativeScriptEqualsIterative(this, other))

        /**
         * Iteratively computes a hash code consistent with [equals] over this [AnyScript] and its child `scripts`.
         *
         * @return Hash code for this [AnyScript].
         */
        override fun hashCode(): Int = nativeScriptHashCodeIterative(this)

        internal companion object {
            @JvmSynthetic
            internal fun trusted(
                ownedScripts: List<CardanoNativeScript>,
                outerChunked: Boolean = false,
                scriptsChunked: Boolean = false,
            ): AnyScript = AnyScript(ownedScripts, outerChunked, scriptsChunked, true)
        }
    }

    /**
     * Threshold script `script_n_of_k = (3, n : int64, [ * native_script ])` requiring at least [requiredCount]
     * child scripts to succeed.
     *
     * @property requiredCount Signed 64-bit minimum number of child scripts that must be satisfied (`n`).
     * @property scripts Immutable list of candidate child native scripts.
     */
    public class NOfK private constructor(
        public val requiredCount: Long,
        public val scripts: List<CardanoNativeScript>,
        outerChunked: Boolean,
        scriptsChunked: Boolean,
        @Suppress("UNUSED_PARAMETER")
        trustedMarker: Boolean,
    ) : CardanoNativeScript(outerChunked, scriptsChunked) {
        /**
         * Creates a `script_n_of_k` threshold script, defensively copying `scripts`.
         *
         * @param requiredCount Signed 64-bit threshold `n` of child scripts required to succeed.
         * @param scripts Candidate child native scripts.
         */
        public constructor(
            requiredCount: Long,
            scripts: List<CardanoNativeScript>,
        ) : this(requiredCount, scripts.toList(), false, false, true)

        /**
         * Iteratively converts this `script_n_of_k` AST into a slice-locked `[3, requiredCount, [ * native_script ]]` CBOR array.
         *
         * @return Slice-locked CBOR array representing `script_n_of_k`.
         */
        override fun toDataItem(): CborArray = toSliceLockedDataItem(this)

        /**
         * Iteratively compares this `script_n_of_k` AST to [other] by [requiredCount] and child [scripts].
         *
         * @param other Object to compare against.
         * @return `true` if [other] is an [NOfK] with equal [requiredCount] and structurally equal [scripts], or `false` otherwise.
         */
        override fun equals(other: Any?): Boolean =
            this === other || (other is NOfK && nativeScriptEqualsIterative(this, other))

        /**
         * Iteratively computes a hash code consistent with [equals] over [requiredCount] and child [scripts].
         *
         * @return Hash code for this [NOfK].
         */
        override fun hashCode(): Int = nativeScriptHashCodeIterative(this)

        internal companion object {
            @JvmSynthetic
            internal fun trusted(
                requiredCount: Long,
                ownedScripts: List<CardanoNativeScript>,
                outerChunked: Boolean = false,
                scriptsChunked: Boolean = false,
            ): NOfK = NOfK(requiredCount, ownedScripts, outerChunked, scriptsChunked, true)
        }
    }

    /**
     * Timelock lower-bound script `script_invalid_before = (4, slot)`.
     *
     * @property slot Raw 64-bit representation of the slot bound (use [slotValue] or [slotU64] for full unsigned `0..2^64 - 1` access,
     * or [slotExactLong] for checked signed `Long` extraction).
     */
    public class InvalidBefore private constructor(
        public val slot: Long,
        outerChunked: Boolean,
        @Suppress("UNUSED_PARAMETER")
        trustedMarker: Boolean,
    ) : CardanoNativeScript(outerChunked, false) {
        /**
         * Creates a `script_invalid_before` timelock from raw 64-bit `slot` bits (two's-complement unsigned `uint64`).
         *
         * @param slot Raw 64-bit representation of the slot bound.
         */
        public constructor(slot: Long) : this(slot, false, true)

        /**
         * Creates a `script_invalid_before` timelock from a validated unsigned 64-bit `slot` (`0` through `2^64 - 1`).
         *
         * @param slot Unsigned 64-bit lower slot bound (`0` through `2^64 - 1`).
         * @throws CborException If `slot` is negative or exceeds `2^64 - 1`.
         */
        @Throws(CborException::class)
        public constructor(slot: BigInteger) : this(
            validateUint64BigInt(slot, "CardanoNativeScript.InvalidBefore.slot").toLong(),
            false,
            true,
        )

        /** Lossless unsigned 64-bit [BigInteger] view of [slot] spanning `0` through `2^64 - 1`. */
        public val slotValue: BigInteger
            get() = ulongToBigInteger(slotU64)

        /** Unsigned 64-bit view of [slot] spanning `0` through `2^64 - 1`. */
        @get:JvmName("getSlotU64")
        public val slotU64: ULong
            get() = slot.toULong()

        /**
         * Returns the unsigned slot bound as a non-negative signed [Long] when it fits in `0..Long.MAX_VALUE`.
         *
         * @return Exact non-negative `Long` slot bound.
         * @throws CborException If the unsigned slot exceeds `Long.MAX_VALUE`.
         */
        @Throws(CborException::class)
        public fun slotExactLong(): Long = uint64ExactLong(slotValue, "CardanoNativeScript.InvalidBefore.slot")

        /**
         * Converts this timelock script to a slice-locked `[4, slotU64]` CBOR array.
         *
         * Always encodes the slot using CBOR major type `0` (`POSITIVE_INTEGER`) across `0..2^64 - 1`.
         *
         * @return 2-element slice-locked CBOR array representing `script_invalid_before`.
         */
        override fun toDataItem(): CborArray = toSliceLockedDataItem(this)

        /**
         * Compares this `script_invalid_before` timelock to [other] by [slot].
         *
         * @param other Object to compare against.
         * @return `true` if [other] is an [InvalidBefore] with equal [slot], or `false` otherwise.
         */
        override fun equals(other: Any?): Boolean = this === other || (other is InvalidBefore && slot == other.slot)

        /**
         * Computes a hash code consistent with [equals] from the variant tag and [slot].
         *
         * @return Hash code for this [InvalidBefore].
         */
        override fun hashCode(): Int = 31 * 4 + slot.hashCode()

        /**
         * Companion object for [InvalidBefore] providing a Kotlin-only `@JvmSynthetic` unsigned [ULong]
         * factory operator.
         */
        public companion object {
            /**
             * Kotlin-only (`@JvmSynthetic`) factory creating an [InvalidBefore] script with an unsigned 64-bit [slot].
             *
             * @param slot Unsigned 64-bit lower slot bound.
             * @return Newly constructed [InvalidBefore].
             */
            @JvmSynthetic
            public operator fun invoke(slot: ULong): InvalidBefore = InvalidBefore(slot.toLong())

            @JvmSynthetic
            internal fun trusted(
                slot: Long,
                outerChunked: Boolean = false,
            ): InvalidBefore = InvalidBefore(slot, outerChunked, true)
        }
    }

    /**
     * Timelock upper-bound script `script_invalid_hereafter = (5, slot)`.
     *
     * @property slot Raw 64-bit representation of the slot bound (use [slotValue] or [slotU64] for full unsigned `0..2^64 - 1` access,
     * or [slotExactLong] for checked signed `Long` extraction).
     */
    public class InvalidHereafter private constructor(
        public val slot: Long,
        outerChunked: Boolean,
        @Suppress("UNUSED_PARAMETER")
        trustedMarker: Boolean,
    ) : CardanoNativeScript(outerChunked, false) {
        /**
         * Creates a `script_invalid_hereafter` timelock from raw 64-bit `slot` bits (two's-complement unsigned `uint64`).
         *
         * @param slot Raw 64-bit representation of the slot bound.
         */
        public constructor(slot: Long) : this(slot, false, true)

        /**
         * Creates a `script_invalid_hereafter` timelock from a validated unsigned 64-bit `slot` (`0` through `2^64 - 1`).
         *
         * @param slot Unsigned 64-bit upper slot bound (`0` through `2^64 - 1`).
         * @throws CborException If `slot` is negative or exceeds `2^64 - 1`.
         */
        @Throws(CborException::class)
        public constructor(slot: BigInteger) : this(
            validateUint64BigInt(slot, "CardanoNativeScript.InvalidHereafter.slot").toLong(),
            false,
            true,
        )

        /** Lossless unsigned 64-bit [BigInteger] view of [slot] spanning `0` through `2^64 - 1`. */
        public val slotValue: BigInteger
            get() = ulongToBigInteger(slotU64)

        /** Unsigned 64-bit view of [slot] spanning `0` through `2^64 - 1`. */
        @get:JvmName("getSlotU64")
        public val slotU64: ULong
            get() = slot.toULong()

        /**
         * Returns the unsigned slot bound as a non-negative signed [Long] when it fits in `0..Long.MAX_VALUE`.
         *
         * @return Exact non-negative `Long` slot bound.
         * @throws CborException If the unsigned slot exceeds `Long.MAX_VALUE`.
         */
        @Throws(CborException::class)
        public fun slotExactLong(): Long = uint64ExactLong(slotValue, "CardanoNativeScript.InvalidHereafter.slot")

        /**
         * Converts this timelock script to a slice-locked `[5, slotU64]` CBOR array.
         *
         * Always encodes the slot using CBOR major type `0` (`POSITIVE_INTEGER`) across `0..2^64 - 1`.
         *
         * @return 2-element slice-locked CBOR array representing `script_invalid_hereafter`.
         */
        override fun toDataItem(): CborArray = toSliceLockedDataItem(this)

        /**
         * Compares this `script_invalid_hereafter` timelock to [other] by [slot].
         *
         * @param other Object to compare against.
         * @return `true` if [other] is an [InvalidHereafter] with equal [slot], or `false` otherwise.
         */
        override fun equals(other: Any?): Boolean = this === other || (other is InvalidHereafter && slot == other.slot)

        /**
         * Computes a hash code consistent with [equals] from the variant tag and [slot].
         *
         * @return Hash code for this [InvalidHereafter].
         */
        override fun hashCode(): Int = 31 * 5 + slot.hashCode()

        /**
         * Companion object for [InvalidHereafter] providing a Kotlin-only `@JvmSynthetic` unsigned [ULong]
         * factory operator.
         */
        public companion object {
            /**
             * Kotlin-only (`@JvmSynthetic`) factory creating an [InvalidHereafter] script with an unsigned 64-bit [slot].
             *
             * @param slot Unsigned 64-bit upper slot bound.
             * @return Newly constructed [InvalidHereafter].
             */
            @JvmSynthetic
            public operator fun invoke(slot: ULong): InvalidHereafter = InvalidHereafter(slot.toLong())

            @JvmSynthetic
            internal fun trusted(
                slot: Long,
                outerChunked: Boolean = false,
            ): InvalidHereafter = InvalidHereafter(slot, outerChunked, true)
        }
    }

    /**
     * Dijkstra `script_require_guard = (6, credential)`.
     *
     * @property credential Guard [CardanoCredential] required by this script.
     */
    public class RequireGuard private constructor(
        public val credential: CardanoCredential,
        outerChunked: Boolean,
        @Suppress("UNUSED_PARAMETER")
        trustedMarker: Boolean,
    ) : CardanoNativeScript(outerChunked, false) {
        /**
         * Creates a `script_require_guard` native script requiring `credential` to guard the transaction.
         *
         * @param credential Guard [CardanoCredential] required by this script.
         */
        public constructor(credential: CardanoCredential) : this(credential, false, true)

        /**
         * Converts this guard script to a slice-locked `[6, credential]` CBOR array.
         *
         * @return 2-element slice-locked CBOR array representing `script_require_guard`.
         */
        override fun toDataItem(): CborArray = toSliceLockedDataItem(this)

        /**
         * Compares this `script_require_guard` node to [other] by [credential].
         *
         * @param other Object to compare against.
         * @return `true` if [other] is a [RequireGuard] with equal [credential], or `false` otherwise.
         */
        override fun equals(other: Any?): Boolean = this === other || (other is RequireGuard && credential == other.credential)

        /**
         * Computes a hash code consistent with [equals] from the variant tag and [credential].
         *
         * @return Hash code for this [RequireGuard].
         */
        override fun hashCode(): Int = 31 * 6 + credential.hashCode()

        internal companion object {
            @JvmSynthetic
            internal fun trusted(
                credential: CardanoCredential,
                outerChunked: Boolean = false,
            ): RequireGuard = RequireGuard(credential, outerChunked, true)
        }
    }

    /** Factory, streaming codecs, and iterative decoding helpers for [CardanoNativeScript]. */
    public companion object {
        private const val MAX_POOLED_ENCODE_STACK: Int = 16_384
        private const val BUFFER_STAGE_BYTES: Int = 4096

        private val NATIVE_SCRIPT_LAZY_DATA_ITEM_CONFIG: CborDecoderConfig =
            CborDecoderConfig(
                duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL,
                allowIndefiniteLength = true,
                validateBignumTags = false,
                maxNestingDepth = Int.MAX_VALUE,
                mapKeyTracking = MapKeyTracking.NONE,
                streamConstraints = CborStreamConstraints.UNBOUNDED,
            )

        private class NativeScriptStreamingCodec(
            private val boundEra: CardanoEra?,
        ) : StreamingCborItemCodec<CardanoNativeScript> {
            override fun decode(item: CborDataItem): CardanoNativeScript =
                fromDataItem(item, boundEra ?: CardanoEra.DIJKSTRA)

            override fun encode(value: CardanoNativeScript): CborDataItem = value.toDataItem()

            override fun streamingDecoderConfig(
                base: CborDecoderConfig,
                maxMessageBytes: Long,
            ): CborDecoderConfig = KeepRaw.constrainMaxMessageBytes(base, maxMessageBytes)

            override fun readStreamingBlocking(
                parser: CborParser,
                eraOverride: CardanoEra?,
            ): CardanoNativeScript = readFromBlocking(parser, boundEra ?: eraOverride ?: CardanoEra.DIJKSTRA)

            override fun encodeDirectToByteArray(
                value: CardanoNativeScript,
                era: CardanoEra,
            ): ByteArray = value.encodeToByteArray()
        }

        private val ERA_CODECS: Array<CborItemCodec<CardanoNativeScript>> =
            Array(CardanoEra.entries.size) { ordinal -> NativeScriptStreamingCodec(CardanoEra.entries[ordinal]) }

        /**
         * Shared streaming [CborItemCodec] for [CardanoNativeScript] that decodes tokens directly via
         * [CborParser] (honoring the caller's era when dispatched through [KeepRaw] or
         * [CardanoCbor][technology.westberg.kotlinx.cbor.cardano.CardanoCbor] and defaulting to
         * [CardanoEra.DIJKSTRA] otherwise) and encodes canonical wire bytes directly without intermediate
         * [CborArray] allocation.
         */
        @JvmField
        public val CODEC: CborItemCodec<CardanoNativeScript> = NativeScriptStreamingCodec(null)

        /**
         * Returns a streaming [CborItemCodec] for [CardanoNativeScript] bound to [era].
         *
         * @param era Target Cardano ledger era governing variant availability (such as tag `6` [RequireGuard]).
         * @return Preallocated streaming [CborItemCodec] for [CardanoNativeScript].
         */
        @JvmStatic
        public fun codecFor(era: CardanoEra): CborItemCodec<CardanoNativeScript> = ERA_CODECS[era.ordinal]

        private class DecodeFrame(
            val kind: Int,
            val requiredCount: Long,
            val outerChunked: Boolean,
            val scriptsChunked: Boolean,
            val rawChildren: CborArray,
            val decodedChildren: ArrayList<CardanoNativeScript>,
            var nextIndex: Int = 0,
        )

        private class HashFrame(
            val kind: Int,
            val requiredCount: Long,
            val children: List<CardanoNativeScript>,
            var nextIndex: Int = 0,
            var listHash: Int = 1,
        )

        private class NativeScriptEncodeScratch {
            var inUse: Boolean = false
            var lists: Array<List<CardanoNativeScript>?> = arrayOfNulls(64)
            var nextIndices: IntArray = IntArray(64)
            var closeFlags: IntArray = IntArray(64)
            val stageBuf: ByteArray = ByteArray(BUFFER_STAGE_BYTES)

            fun push(
                depth: Int,
                children: List<CardanoNativeScript>,
                nextIndex: Int,
                closeMask: Int = 0,
            ): Int {
                if (depth == lists.size) {
                    val newCap = lists.size * 2
                    lists = lists.copyOf(newCap)
                    nextIndices = nextIndices.copyOf(newCap)
                    closeFlags = closeFlags.copyOf(newCap)
                }
                lists[depth] = children
                nextIndices[depth] = nextIndex
                closeFlags[depth] = closeMask
                return depth + 1
            }

            fun release(usedDepth: Int) {
                if (usedDepth > 0) {
                    java.util.Arrays.fill(lists, 0, usedDepth, null)
                }
                if (lists.size > MAX_POOLED_ENCODE_STACK) {
                    lists = arrayOfNulls(64)
                    nextIndices = IntArray(64)
                    closeFlags = IntArray(64)
                }
                inUse = false
            }
        }

        private val ENCODE_SCRATCH_POOL: ThreadLocal<NativeScriptEncodeScratch> =
            ThreadLocal.withInitial { NativeScriptEncodeScratch() }

        private fun acquireEncodeScratch(): NativeScriptEncodeScratch {
            val candidate = ENCODE_SCRATCH_POOL.get()
            val scratch = if (!candidate.inUse) candidate else NativeScriptEncodeScratch()
            scratch.inUse = true
            return scratch
        }

        /**
         * Decodes a complete `native_script` payload directly from [bytes] via [CborParser] under [era] rules
         * without allocating intermediate [CborArray] trees.
         *
         * @param bytes Complete CBOR-encoded `native_script` bytes.
         * @param era Target ledger era governing variant availability (defaults to [CardanoEra.DIJKSTRA]).
         * @return Decoded [CardanoNativeScript].
         * @throws CborException If [bytes] is malformed, has trailing bytes, exceeds limits, or violates [era] rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decode(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.DIJKSTRA,
        ): CardanoNativeScript = CardanoStreamDecoders.decodeNativeScriptBytes(bytes, era)

        /**
         * Decodes a complete `native_script` payload directly from [bytes] under explicit [config], [era],
         * and [maxMessageBytes].
         *
         * @param bytes Complete CBOR-encoded `native_script` bytes.
         * @param config Custom [CborDecoderConfig] governing CBOR token parsing.
         * @param era Target ledger era governing variant availability (defaults to [CardanoEra.DIJKSTRA]).
         * @param maxMessageBytes Maximum permitted message size in bytes (must be `>= 0`).
         * @return Decoded [CardanoNativeScript].
         * @throws IllegalArgumentException If [maxMessageBytes] is negative.
         * @throws CborException If [bytes] exceeds [maxMessageBytes], is malformed, has trailing bytes, or violates [era] rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decode(
            bytes: ByteArray,
            config: CborDecoderConfig,
            era: CardanoEra = CardanoEra.DIJKSTRA,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): CardanoNativeScript = CardanoStreamDecoders.decodeNativeScriptBytes(bytes, era, config, maxMessageBytes)

        /**
         * Decodes a complete `native_script` payload directly from [buffer] under [era] rules, advancing
         * `buffer.position()` to `buffer.limit()` and restoring the cursor on failure.
         *
         * @param buffer Readable buffer containing a complete CBOR-encoded `native_script`.
         * @param era Target ledger era governing variant availability (defaults to [CardanoEra.DIJKSTRA]).
         * @return Decoded [CardanoNativeScript].
         * @throws CborException If [buffer] is malformed, has trailing bytes, exceeds limits, or violates [era] rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decode(
            buffer: LongByteBuffer,
            era: CardanoEra = CardanoEra.DIJKSTRA,
        ): CardanoNativeScript = CardanoStreamDecoders.decodeNativeScriptBuffer(buffer, era)

        /**
         * Decodes a complete `native_script` payload directly from [buffer] under explicit [config], [era],
         * and [maxMessageBytes], advancing `buffer.position()` to `buffer.limit()` and restoring the cursor on failure.
         *
         * @param buffer Readable buffer containing a complete CBOR-encoded `native_script`.
         * @param config Custom [CborDecoderConfig] governing CBOR token parsing.
         * @param era Target ledger era governing variant availability (defaults to [CardanoEra.DIJKSTRA]).
         * @param maxMessageBytes Maximum permitted message size in bytes (must be `>= 0`).
         * @return Decoded [CardanoNativeScript].
         * @throws IllegalArgumentException If [maxMessageBytes] is negative.
         * @throws CborException If [buffer] exceeds [maxMessageBytes], is malformed, has trailing bytes, or violates [era] rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decode(
            buffer: LongByteBuffer,
            config: CborDecoderConfig,
            era: CardanoEra = CardanoEra.DIJKSTRA,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): CardanoNativeScript = CardanoStreamDecoders.decodeNativeScriptBuffer(buffer, era, config, maxMessageBytes)

        /**
         * Decodes the first `native_script` item from [bytes] under [era] rules, ignoring trailing bytes.
         *
         * @param bytes CBOR bytes starting with an encoded `native_script`.
         * @param era Target ledger era governing variant availability (defaults to [CardanoEra.DIJKSTRA]).
         * @return Decoded [CardanoNativeScript].
         * @throws CborException If the leading item is malformed, exceeds limits, or violates [era] rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirst(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.DIJKSTRA,
        ): CardanoNativeScript = CardanoStreamDecoders.decodeNativeScriptBytes(bytes, era, requireFullInput = false)

        /**
         * Decodes the first `native_script` item from [bytes] under explicit [config], [era], and [maxMessageBytes],
         * ignoring trailing bytes.
         *
         * @param bytes CBOR bytes starting with an encoded `native_script`.
         * @param config Custom [CborDecoderConfig] governing CBOR token parsing.
         * @param era Target ledger era governing variant availability (defaults to [CardanoEra.DIJKSTRA]).
         * @param maxMessageBytes Maximum permitted item size in bytes (must be `>= 0`).
         * @return Decoded [CardanoNativeScript].
         * @throws IllegalArgumentException If [maxMessageBytes] is negative.
         * @throws CborException If the leading item exceeds [maxMessageBytes], is malformed, or violates [era] rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirst(
            bytes: ByteArray,
            config: CborDecoderConfig,
            era: CardanoEra = CardanoEra.DIJKSTRA,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): CardanoNativeScript =
            CardanoStreamDecoders.decodeNativeScriptBytes(bytes, era, config, maxMessageBytes, requireFullInput = false)

        /**
         * Decodes the first `native_script` item from [buffer] under [era] rules, advancing `buffer.position()`
         * past the consumed script while leaving trailing bytes unread.
         *
         * @param buffer Readable buffer starting with an encoded `native_script`.
         * @param era Target ledger era governing variant availability (defaults to [CardanoEra.DIJKSTRA]).
         * @return Decoded [CardanoNativeScript].
         * @throws CborException If the leading item is malformed, exceeds limits, or violates [era] rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirst(
            buffer: LongByteBuffer,
            era: CardanoEra = CardanoEra.DIJKSTRA,
        ): CardanoNativeScript = CardanoStreamDecoders.decodeNativeScriptBuffer(buffer, era, requireFullInput = false)

        /**
         * Decodes the first `native_script` item from [buffer] under explicit [config], [era], and [maxMessageBytes],
         * advancing `buffer.position()` past the consumed script while leaving trailing bytes unread.
         *
         * @param buffer Readable buffer starting with an encoded `native_script`.
         * @param config Custom [CborDecoderConfig] governing CBOR token parsing.
         * @param era Target ledger era governing variant availability (defaults to [CardanoEra.DIJKSTRA]).
         * @param maxMessageBytes Maximum permitted item size in bytes (must be `>= 0`).
         * @return Decoded [CardanoNativeScript].
         * @throws IllegalArgumentException If [maxMessageBytes] is negative.
         * @throws CborException If the leading item exceeds [maxMessageBytes], is malformed, or violates [era] rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirst(
            buffer: LongByteBuffer,
            config: CborDecoderConfig,
            era: CardanoEra = CardanoEra.DIJKSTRA,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): CardanoNativeScript =
            CardanoStreamDecoders.decodeNativeScriptBuffer(buffer, era, config, maxMessageBytes, requireFullInput = false)

        /**
         * Decodes a complete `native_script` payload from [bytes] under [era] rules while retaining the exact
         * wire slice in [KeepRaw].
         *
         * @param bytes Complete CBOR-encoded `native_script` bytes.
         * @param era Target ledger era governing variant availability (defaults to [CardanoEra.DIJKSTRA]).
         * @return [KeepRaw] holding the decoded [CardanoNativeScript] and a defensive copy of [bytes].
         * @throws CborException If [bytes] is malformed, has trailing bytes, exceeds limits, or violates [era] rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeKeepRaw(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.DIJKSTRA,
        ): KeepRaw<CardanoNativeScript> = KeepRaw.decodeFull(bytes, era, codecFor(era))

        /**
         * Decodes a complete `native_script` payload from [bytes] under explicit [config], [era], and
         * [maxMessageBytes], retaining the exact wire slice in [KeepRaw].
         *
         * @param bytes Complete CBOR-encoded `native_script` bytes.
         * @param config Custom [CborDecoderConfig] governing CBOR token parsing.
         * @param era Target ledger era governing variant availability (defaults to [CardanoEra.DIJKSTRA]).
         * @param maxMessageBytes Maximum permitted payload size in bytes (must be `>= 0`).
         * @return [KeepRaw] holding the decoded [CardanoNativeScript] and a defensive copy of [bytes].
         * @throws IllegalArgumentException If [maxMessageBytes] is negative.
         * @throws CborException If [bytes] exceeds [maxMessageBytes], is malformed, has trailing bytes, or violates [era] rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeKeepRaw(
            bytes: ByteArray,
            config: CborDecoderConfig,
            era: CardanoEra = CardanoEra.DIJKSTRA,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): KeepRaw<CardanoNativeScript> = KeepRaw.decodeFull(bytes, config, maxMessageBytes, codecFor(era))

        /**
         * Decodes a complete `native_script` payload from [buffer] under [era] rules while retaining the exact
         * consumed wire slice in [KeepRaw].
         *
         * @param buffer Readable buffer containing a complete CBOR-encoded `native_script`.
         * @param era Target ledger era governing variant availability (defaults to [CardanoEra.DIJKSTRA]).
         * @return [KeepRaw] holding the decoded [CardanoNativeScript] and the consumed wire bytes.
         * @throws CborException If [buffer] is malformed, has trailing bytes, exceeds limits or `Int.MAX_VALUE`, or violates [era] rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeKeepRaw(
            buffer: LongByteBuffer,
            era: CardanoEra = CardanoEra.DIJKSTRA,
        ): KeepRaw<CardanoNativeScript> = KeepRaw.decodeFull(buffer, era, codecFor(era))

        /**
         * Decodes a complete `native_script` payload from [buffer] under explicit [config], [era], and
         * [maxMessageBytes], retaining the exact consumed wire slice in [KeepRaw].
         *
         * @param buffer Readable buffer containing a complete CBOR-encoded `native_script`.
         * @param config Custom [CborDecoderConfig] governing CBOR token parsing.
         * @param era Target ledger era governing variant availability (defaults to [CardanoEra.DIJKSTRA]).
         * @param maxMessageBytes Maximum permitted payload size in bytes (must be `>= 0`).
         * @return [KeepRaw] holding the decoded [CardanoNativeScript] and the consumed wire bytes.
         * @throws IllegalArgumentException If [maxMessageBytes] is negative.
         * @throws CborException If [buffer] exceeds [maxMessageBytes] or `Int.MAX_VALUE`, is malformed, has trailing bytes, or violates [era] rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeKeepRaw(
            buffer: LongByteBuffer,
            config: CborDecoderConfig,
            era: CardanoEra = CardanoEra.DIJKSTRA,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): KeepRaw<CardanoNativeScript> = KeepRaw.decodeFull(buffer, config, maxMessageBytes, codecFor(era))

        /**
         * Decodes the first `native_script` item from [bytes] under [era] rules, ignoring trailing bytes and
         * retaining the consumed prefix in [KeepRaw].
         *
         * @param bytes CBOR bytes starting with an encoded `native_script`.
         * @param era Target ledger era governing variant availability (defaults to [CardanoEra.DIJKSTRA]).
         * @return [KeepRaw] holding the decoded [CardanoNativeScript] and the consumed wire prefix.
         * @throws CborException If the leading item is malformed, exceeds limits, or violates [era] rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirstKeepRaw(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.DIJKSTRA,
        ): KeepRaw<CardanoNativeScript> = KeepRaw.decodeFirst(bytes, era, codecFor(era))

        /**
         * Decodes the first `native_script` item from [bytes] under explicit [config], [era], and [maxMessageBytes],
         * ignoring trailing bytes and retaining the consumed prefix in [KeepRaw].
         *
         * @param bytes CBOR bytes starting with an encoded `native_script`.
         * @param config Custom [CborDecoderConfig] governing CBOR token parsing.
         * @param era Target ledger era governing variant availability (defaults to [CardanoEra.DIJKSTRA]).
         * @param maxMessageBytes Maximum permitted item size in bytes (must be `>= 0`).
         * @return [KeepRaw] holding the decoded [CardanoNativeScript] and the consumed wire prefix.
         * @throws IllegalArgumentException If [maxMessageBytes] is negative.
         * @throws CborException If the leading item exceeds [maxMessageBytes] or `Int.MAX_VALUE`, is malformed, or violates [era] rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirstKeepRaw(
            bytes: ByteArray,
            config: CborDecoderConfig,
            era: CardanoEra = CardanoEra.DIJKSTRA,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): KeepRaw<CardanoNativeScript> = KeepRaw.decodeFirst(bytes, config, maxMessageBytes, codecFor(era))

        /**
         * Decodes the first `native_script` item from [buffer] under [era] rules, advancing `buffer.position()`
         * past the consumed script and retaining the consumed slice in [KeepRaw].
         *
         * @param buffer Readable buffer starting with an encoded `native_script`.
         * @param era Target ledger era governing variant availability (defaults to [CardanoEra.DIJKSTRA]).
         * @return [KeepRaw] holding the decoded [CardanoNativeScript] and the consumed wire slice.
         * @throws CborException If the leading item is malformed, exceeds limits or `Int.MAX_VALUE`, or violates [era] rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirstKeepRaw(
            buffer: LongByteBuffer,
            era: CardanoEra = CardanoEra.DIJKSTRA,
        ): KeepRaw<CardanoNativeScript> = KeepRaw.decodeFirst(buffer, era, codecFor(era))

        /**
         * Decodes the first `native_script` item from [buffer] under explicit [config], [era], and [maxMessageBytes],
         * advancing `buffer.position()` past the consumed script and retaining the consumed slice in [KeepRaw].
         *
         * @param buffer Readable buffer starting with an encoded `native_script`.
         * @param config Custom [CborDecoderConfig] governing CBOR token parsing.
         * @param era Target ledger era governing variant availability (defaults to [CardanoEra.DIJKSTRA]).
         * @param maxMessageBytes Maximum permitted item size in bytes (must be `>= 0`).
         * @return [KeepRaw] holding the decoded [CardanoNativeScript] and the consumed wire slice.
         * @throws IllegalArgumentException If [maxMessageBytes] is negative.
         * @throws CborException If the leading item exceeds [maxMessageBytes] or `Int.MAX_VALUE`, is malformed, or violates [era] rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirstKeepRaw(
            buffer: LongByteBuffer,
            config: CborDecoderConfig,
            era: CardanoEra = CardanoEra.DIJKSTRA,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): KeepRaw<CardanoNativeScript> = KeepRaw.decodeFirst(buffer, config, maxMessageBytes, codecFor(era))

        /**
         * Synchronously reads the next [CardanoNativeScript] item from [parser] as a streaming token sequence
         * under [era] rules without building intermediate [CborArray] trees.
         *
         * @param parser Streaming CBOR token parser positioned before a `native_script` item.
         * @param era Target ledger era governing variant availability (defaults to [CardanoEra.DIJKSTRA]).
         * @return Decoded [CardanoNativeScript].
         * @throws CborException If the token stream is empty, truncated, malformed, or violates [era] rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun readFromBlocking(
            parser: CborParser,
            era: CardanoEra = CardanoEra.DIJKSTRA,
        ): CardanoNativeScript = CardanoStreamDecoders.readNativeScriptFromBlocking(parser, era)

        /**
         * Reads the next [CardanoNativeScript] item from [parser] as a streaming token sequence under [era]
         * rules without building intermediate [CborArray] trees.
         *
         * @param parser Streaming CBOR token parser positioned before a `native_script` item.
         * @param era Target ledger era governing variant availability (defaults to [CardanoEra.DIJKSTRA]).
         * @return Decoded [CardanoNativeScript].
         * @throws CborException If the token stream is empty, truncated, malformed, or violates [era] rules.
         */
        @Throws(CborException::class)
        public suspend fun readFrom(
            parser: CborParser,
            era: CardanoEra = CardanoEra.DIJKSTRA,
        ): CardanoNativeScript = CardanoStreamDecoders.readNativeScriptFromSuspend(parser, era)

        @JvmSynthetic
        internal fun trustedRequireGuard(
            credential: CardanoCredential,
            outerChunked: Boolean = false,
        ): RequireGuard = RequireGuard.trusted(credential, outerChunked)

        /**
         * Iteratively decodes a `native_script` [CborDataItem] under [era] rules without recursion stack overflow.
         *
         * Rejects Allegra timelock scripts (`4` and `5`) when [era] precedes [CardanoEra.ALLEGRA], enforces
         * unsigned `script_n_of_k` thresholds before [CardanoEra.DIJKSTRA], and rejects Dijkstra's tag `6`
         * ([RequireGuard]) when [era] precedes [CardanoEra.DIJKSTRA].
         *
         * @param item Parsed CBOR array representing a `native_script`.
         * @param era Target ledger era governing variant availability (defaults to [CardanoEra.DIJKSTRA]).
         * @return Decoded [CardanoNativeScript].
         * @throws CborException If [item] has an invalid tag, arity, or field encoding for [era].
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun fromDataItem(
            item: CborDataItem,
            era: CardanoEra = CardanoEra.DIJKSTRA,
        ): CardanoNativeScript {
            if (Cbor.isRawSliceLocked(item)) {
                val raw = Cbor.encodeToByteArray(item)
                return decode(raw, NATIVE_SCRIPT_LAZY_DATA_ITEM_CONFIG, era, Long.MAX_VALUE)
            }
            val stack = ArrayDeque<DecodeFrame>()
            var current: CborDataItem = item
            while (true) {
                val arr = requireArray(current, "CardanoNativeScript", minSize = 2, maxSize = 3)
                val outerChunked = arr.chunked
                val tag = requireBoundedInt(arr[0], 0, 6, "CardanoNativeScript.tag")
                var completed: CardanoNativeScript =
                    when (tag) {
                        0 -> {
                            requireArity(arr, 2, "script_pubkey")
                            PubKey.trusted(requireBytes(arr[1], "script_pubkey.addrKeyHash", expectedSize = 28), outerChunked)
                        }
                        1 -> {
                            requireArity(arr, 2, "script_all")
                            val rawChildren = requireArray(arr[1], "script_all.scripts")
                            val childrenChunked = rawChildren.chunked
                            if (rawChildren.isEmpty()) {
                                All.trusted(emptyList(), outerChunked, childrenChunked)
                            } else {
                                stack.addLast(
                                    DecodeFrame(
                                        kind = 1,
                                        requiredCount = 0L,
                                        outerChunked = outerChunked,
                                        scriptsChunked = childrenChunked,
                                        rawChildren = rawChildren,
                                        decodedChildren = ArrayList(rawChildren.size),
                                        nextIndex = 1,
                                    ),
                                )
                                current = rawChildren[0]
                                continue
                            }
                        }
                        2 -> {
                            requireArity(arr, 2, "script_any")
                            val rawChildren = requireArray(arr[1], "script_any.scripts")
                            val childrenChunked = rawChildren.chunked
                            if (rawChildren.isEmpty()) {
                                AnyScript.trusted(emptyList(), outerChunked, childrenChunked)
                            } else {
                                stack.addLast(
                                    DecodeFrame(
                                        kind = 2,
                                        requiredCount = 0L,
                                        outerChunked = outerChunked,
                                        scriptsChunked = childrenChunked,
                                        rawChildren = rawChildren,
                                        decodedChildren = ArrayList(rawChildren.size),
                                        nextIndex = 1,
                                    ),
                                )
                                current = rawChildren[0]
                                continue
                            }
                        }
                        3 -> {
                            requireArity(arr, 3, "script_n_of_k")
                            val nItem = arr[1] as? CborInteger ?: throw CborException("script_n_of_k.n must be int64, got ${arr[1].majorType}")
                            if (nItem.tag != null) {
                                throw CborException("script_n_of_k.n expected untagged int64, got tag=${nItem.tag}")
                            }
                            val nVal = nItem.value
                            if (era < CardanoEra.DIJKSTRA && (nItem.majorType != CborMajorType.POSITIVE_INTEGER || nVal < BigInteger.ZERO)) {
                                throw CborException("script_n_of_k.n must be non-negative uint in $era, got $nVal")
                            }
                            if (nVal < BigInteger.valueOf(Long.MIN_VALUE) || nVal > BigInteger.valueOf(Long.MAX_VALUE)) {
                                throw CborException("script_n_of_k.n must fit in signed int64, got $nVal")
                            }
                            val rawChildren = requireArray(arr[2], "script_n_of_k.scripts")
                            val childrenChunked = rawChildren.chunked
                            if (rawChildren.isEmpty()) {
                                NOfK.trusted(nVal.toLong(), emptyList(), outerChunked, childrenChunked)
                            } else {
                                stack.addLast(
                                    DecodeFrame(
                                        kind = 3,
                                        requiredCount = nVal.toLong(),
                                        outerChunked = outerChunked,
                                        scriptsChunked = childrenChunked,
                                        rawChildren = rawChildren,
                                        decodedChildren = ArrayList(rawChildren.size),
                                        nextIndex = 1,
                                    ),
                                )
                                current = rawChildren[0]
                                continue
                            }
                        }
                        4 -> {
                            if (era < CardanoEra.ALLEGRA) {
                                throw CborException("script_invalid_before (tag 4) requires ALLEGRA or later era, got $era")
                            }
                            requireArity(arr, 2, "script_invalid_before")
                            InvalidBefore.trusted(requireUint(arr[1], "script_invalid_before.slot"), outerChunked)
                        }
                        5 -> {
                            if (era < CardanoEra.ALLEGRA) {
                                throw CborException("script_invalid_hereafter (tag 5) requires ALLEGRA or later era, got $era")
                            }
                            requireArity(arr, 2, "script_invalid_hereafter")
                            InvalidHereafter.trusted(requireUint(arr[1], "script_invalid_hereafter.slot"), outerChunked)
                        }
                        6 -> {
                            if (era < CardanoEra.DIJKSTRA) {
                                throw CborException("script_require_guard (tag 6) requires DIJKSTRA era, got $era")
                            }
                            requireArity(arr, 2, "script_require_guard")
                            trustedRequireGuard(CardanoCredential.fromDataItem(arr[1]), outerChunked)
                        }
                        else -> throw CborException("Invalid CardanoNativeScript tag $tag")
                    }

                while (true) {
                    if (stack.isEmpty()) return completed
                    val parent = stack.last()
                    parent.decodedChildren.add(completed)
                    if (parent.nextIndex < parent.rawChildren.size) {
                        current = parent.rawChildren[parent.nextIndex++]
                        break
                    }
                    stack.removeLast()
                    completed =
                        when (parent.kind) {
                            1 -> All.trusted(parent.decodedChildren, parent.outerChunked, parent.scriptsChunked)
                            2 -> AnyScript.trusted(parent.decodedChildren, parent.outerChunked, parent.scriptsChunked)
                            else -> NOfK.trusted(parent.requiredCount, parent.decodedChildren, parent.outerChunked, parent.scriptsChunked)
                        }
                }
            }
        }

        @JvmSynthetic
        internal fun toSliceLockedDataItem(root: CardanoNativeScript): CborArray =
            Cbor.decodeLazyFull(
                encodeNativeScriptToByteArray(root),
                NATIVE_SCRIPT_LAZY_DATA_ITEM_CONFIG,
                preserveAstFidelity = true,
            ) as CborArray

        @JvmSynthetic
        internal fun encodeNativeScriptToByteArray(root: CardanoNativeScript): ByteArray {
            val scratch = acquireEncodeScratch()
            var maxDepthUsed = 0
            try {
                val totalLong = computeEncodedLengthIterative(root, scratch).also { maxDepthUsed = it.second }.first
                if (totalLong > Int.MAX_VALUE.toLong()) {
                    throw CborException("Encoded CardanoNativeScript length ($totalLong bytes) exceeds ByteArray capacity (${Int.MAX_VALUE})")
                }
                val out = ByteArray(totalLong.toInt())
                val writtenDepth = writeEncodedBytesIterative(root, out, scratch)
                if (writtenDepth > maxDepthUsed) maxDepthUsed = writtenDepth
                return out
            } finally {
                scratch.release(maxDepthUsed)
            }
        }

        @JvmSynthetic
        internal fun encodeNativeScriptToBuffer(
            root: CardanoNativeScript,
            buffer: LongByteBuffer?,
        ): LongByteBuffer {
            if (buffer == null) {
                return LongByteBuffer.wrap(encodeNativeScriptToByteArray(root))
            }
            if (buffer.isReadOnly) {
                throw UnsupportedOperationException("Target LongByteBuffer is read-only")
            }
            buffer.validateCursorBounds()
            val scratch = acquireEncodeScratch()
            var maxDepthUsed = 0
            try {
                val (totalBytes, lenDepth) = computeEncodedLengthIterative(root, scratch)
                maxDepthUsed = lenDepth
                if (buffer.remaining() < totalBytes) {
                    throw CborException(
                        "Insufficient space in destination LongByteBuffer for CardanoNativeScript: need $totalBytes bytes, remaining ${buffer.remaining()}",
                    )
                }
                val streamDepth = streamEncodedBytesToBufferIterative(root, buffer, scratch)
                if (streamDepth > maxDepthUsed) maxDepthUsed = streamDepth
                return buffer
            } finally {
                scratch.release(maxDepthUsed)
            }
        }

        private fun computeEncodedLengthIterative(
            root: CardanoNativeScript,
            scratch: NativeScriptEncodeScratch,
        ): Pair<Long, Int> {
            var total = 0L
            var depth = 0
            var maxDepth = 0
            var current: CardanoNativeScript = root
            while (true) {
                val outerExtra = if (current.outerChunkedFlag) 1L else 0L
                val children: List<CardanoNativeScript>? =
                    when (current) {
                        is PubKey -> {
                            total += 32L + outerExtra
                            null
                        }
                        is RequireGuard -> {
                            total += 34L + outerExtra
                            null
                        }
                        is InvalidBefore -> {
                            total += 2L + outerExtra + cborUintSize(current.slot)
                            null
                        }
                        is InvalidHereafter -> {
                            total += 2L + outerExtra + cborUintSize(current.slot)
                            null
                        }
                        is All -> {
                            val list = current.scripts
                            val innerHdr = if (current.scriptsChunkedFlag) 2L else cborUintSize(list.size.toLong()).toLong()
                            total += 2L + outerExtra + innerHdr
                            list
                        }
                        is AnyScript -> {
                            val list = current.scripts
                            val innerHdr = if (current.scriptsChunkedFlag) 2L else cborUintSize(list.size.toLong()).toLong()
                            total += 2L + outerExtra + innerHdr
                            list
                        }
                        is NOfK -> {
                            val list = current.scripts
                            val innerHdr = if (current.scriptsChunkedFlag) 2L else cborUintSize(list.size.toLong()).toLong()
                            total += 2L + outerExtra + cborInt64Size(current.requiredCount) + innerHdr
                            list
                        }
                    }
                if (children != null && children.isNotEmpty()) {
                    if (children.size > 1) {
                        depth = scratch.push(depth, children, 1)
                        if (depth > maxDepth) maxDepth = depth
                    }
                    current = children[0]
                    continue
                }
                if (depth == 0) return total to maxDepth
                val top = depth - 1
                val parentList = scratch.lists[top]!!
                val nextIdx = scratch.nextIndices[top]
                current = parentList[nextIdx]
                if (nextIdx + 1 < parentList.size) {
                    scratch.nextIndices[top] = nextIdx + 1
                } else {
                    scratch.lists[top] = null
                    depth = top
                }
            }
        }

        private fun writeEncodedBytesIterative(
            root: CardanoNativeScript,
            out: ByteArray,
            scratch: NativeScriptEncodeScratch,
        ): Int {
            var pos = 0
            var depth = 0
            var maxDepth = 0
            var current: CardanoNativeScript = root
            while (true) {
                pos = writeNodeBytesStep(current, out, pos)
                val children = nodeChildrenOrNull(current)
                if (children != null && children.isNotEmpty()) {
                    val closeMask =
                        (if (current.scriptsChunkedFlag) 1 else 0) or
                            (if (current.outerChunkedFlag) 2 else 0)
                    if (children.size > 1 || closeMask != 0) {
                        depth = scratch.push(depth, children, 1, closeMask)
                        if (depth > maxDepth) maxDepth = depth
                    }
                    current = children[0]
                    continue
                }
                while (true) {
                    if (depth == 0) return maxDepth
                    val top = depth - 1
                    val parentList = scratch.lists[top]!!
                    val nextIdx = scratch.nextIndices[top]
                    if (nextIdx < parentList.size) {
                        scratch.nextIndices[top] = nextIdx + 1
                        current = parentList[nextIdx]
                        break
                    }
                    val closeMask = scratch.closeFlags[top]
                    scratch.lists[top] = null
                    depth = top
                    if ((closeMask and 1) != 0) out[pos++] = 0xff.toByte()
                    if ((closeMask and 2) != 0) out[pos++] = 0xff.toByte()
                }
            }
        }

        private fun streamEncodedBytesToBufferIterative(
            root: CardanoNativeScript,
            buffer: LongByteBuffer,
            scratch: NativeScriptEncodeScratch,
        ): Int {
            val stage = scratch.stageBuf
            var stagePos = 0
            var depth = 0
            var maxDepth = 0
            var current: CardanoNativeScript = root
            while (true) {
                if (stagePos > stage.size - 64) {
                    buffer.put(stage, 0, stagePos)
                    stagePos = 0
                }
                stagePos = writeNodeBytesStep(current, stage, stagePos)
                val children = nodeChildrenOrNull(current)
                if (children != null && children.isNotEmpty()) {
                    val closeMask =
                        (if (current.scriptsChunkedFlag) 1 else 0) or
                            (if (current.outerChunkedFlag) 2 else 0)
                    if (children.size > 1 || closeMask != 0) {
                        depth = scratch.push(depth, children, 1, closeMask)
                        if (depth > maxDepth) maxDepth = depth
                    }
                    current = children[0]
                    continue
                }
                while (true) {
                    if (depth == 0) {
                        if (stagePos > 0) {
                            buffer.put(stage, 0, stagePos)
                        }
                        return maxDepth
                    }
                    val top = depth - 1
                    val parentList = scratch.lists[top]!!
                    val nextIdx = scratch.nextIndices[top]
                    if (nextIdx < parentList.size) {
                        scratch.nextIndices[top] = nextIdx + 1
                        current = parentList[nextIdx]
                        break
                    }
                    val closeMask = scratch.closeFlags[top]
                    scratch.lists[top] = null
                    depth = top
                    if (closeMask != 0) {
                        if (stagePos > stage.size - 2) {
                            buffer.put(stage, 0, stagePos)
                            stagePos = 0
                        }
                        if ((closeMask and 1) != 0) stage[stagePos++] = 0xff.toByte()
                        if ((closeMask and 2) != 0) stage[stagePos++] = 0xff.toByte()
                    }
                }
            }
        }

        private fun nodeChildrenOrNull(node: CardanoNativeScript): List<CardanoNativeScript>? =
            when (node) {
                is All -> node.scripts
                is AnyScript -> node.scripts
                is NOfK -> node.scripts
                else -> null
            }

        private fun writeNodeBytesStep(
            node: CardanoNativeScript,
            out: ByteArray,
            pos: Int,
        ): Int =
            when (node) {
                is PubKey -> {
                    out[pos] = if (node.outerChunkedFlag) 0x9f.toByte() else 0x82.toByte()
                    out[pos + 1] = 0x00
                    out[pos + 2] = 0x58
                    out[pos + 3] = 0x1c
                    System.arraycopy(node.internalKeyHashBytes(), 0, out, pos + 4, 28)
                    var end = pos + 32
                    if (node.outerChunkedFlag) out[end++] = 0xff.toByte()
                    end
                }
                is RequireGuard -> {
                    val cred = node.credential
                    out[pos] = if (node.outerChunkedFlag) 0x9f.toByte() else 0x82.toByte()
                    out[pos + 1] = 0x06
                    out[pos + 2] = 0x82.toByte()
                    out[pos + 3] = cred.tag.toByte()
                    out[pos + 4] = 0x58
                    out[pos + 5] = 0x1c
                    System.arraycopy(cred.internalHashBytes(), 0, out, pos + 6, 28)
                    var end = pos + 34
                    if (node.outerChunkedFlag) out[end++] = 0xff.toByte()
                    end
                }
                is InvalidBefore -> {
                    out[pos] = if (node.outerChunkedFlag) 0x9f.toByte() else 0x82.toByte()
                    out[pos + 1] = 0x04
                    var end = putCborHeader(out, pos + 2, 0x00, node.slot)
                    if (node.outerChunkedFlag) out[end++] = 0xff.toByte()
                    end
                }
                is InvalidHereafter -> {
                    out[pos] = if (node.outerChunkedFlag) 0x9f.toByte() else 0x82.toByte()
                    out[pos + 1] = 0x05
                    var end = putCborHeader(out, pos + 2, 0x00, node.slot)
                    if (node.outerChunkedFlag) out[end++] = 0xff.toByte()
                    end
                }
                is All -> {
                    out[pos] = if (node.outerChunkedFlag) 0x9f.toByte() else 0x82.toByte()
                    out[pos + 1] = 0x01
                    var end =
                        if (node.scriptsChunkedFlag) {
                            out[pos + 2] = 0x9f.toByte()
                            pos + 3
                        } else {
                            putCborHeader(out, pos + 2, 0x80, node.scripts.size.toLong())
                        }
                    if (node.scripts.isEmpty()) {
                        if (node.scriptsChunkedFlag) out[end++] = 0xff.toByte()
                        if (node.outerChunkedFlag) out[end++] = 0xff.toByte()
                    }
                    end
                }
                is AnyScript -> {
                    out[pos] = if (node.outerChunkedFlag) 0x9f.toByte() else 0x82.toByte()
                    out[pos + 1] = 0x02
                    var end =
                        if (node.scriptsChunkedFlag) {
                            out[pos + 2] = 0x9f.toByte()
                            pos + 3
                        } else {
                            putCborHeader(out, pos + 2, 0x80, node.scripts.size.toLong())
                        }
                    if (node.scripts.isEmpty()) {
                        if (node.scriptsChunkedFlag) out[end++] = 0xff.toByte()
                        if (node.outerChunkedFlag) out[end++] = 0xff.toByte()
                    }
                    end
                }
                is NOfK -> {
                    out[pos] = if (node.outerChunkedFlag) 0x9f.toByte() else 0x83.toByte()
                    out[pos + 1] = 0x03
                    val afterReq = putCborInt64(out, pos + 2, node.requiredCount)
                    var end =
                        if (node.scriptsChunkedFlag) {
                            out[afterReq] = 0x9f.toByte()
                            afterReq + 1
                        } else {
                            putCborHeader(out, afterReq, 0x80, node.scripts.size.toLong())
                        }
                    if (node.scripts.isEmpty()) {
                        if (node.scriptsChunkedFlag) out[end++] = 0xff.toByte()
                        if (node.outerChunkedFlag) out[end++] = 0xff.toByte()
                    }
                    end
                }
            }

        private fun cborUintSize(unsignedBits: Long): Int =
            when {
                unsignedBits < 0L -> 9
                unsignedBits < 24L -> 1
                unsignedBits <= 0xffL -> 2
                unsignedBits <= 0xffffL -> 3
                unsignedBits <= 0xffff_ffffL -> 5
                else -> 9
            }

        private fun cborInt64Size(value: Long): Int =
            if (value >= 0L) cborUintSize(value) else cborUintSize(value.inv())

        private fun putCborInt64(
            out: ByteArray,
            pos: Int,
            value: Long,
        ): Int =
            if (value >= 0L) {
                putCborHeader(out, pos, 0x00, value)
            } else {
                putCborHeader(out, pos, 0x20, value.inv())
            }

        private fun putCborHeader(
            out: ByteArray,
            pos: Int,
            majorBits: Int,
            unsignedBits: Long,
        ): Int =
            when {
                unsignedBits in 0L..23L -> {
                    out[pos] = (majorBits or unsignedBits.toInt()).toByte()
                    pos + 1
                }
                unsignedBits in 24L..0xffL -> {
                    out[pos] = (majorBits or 24).toByte()
                    out[pos + 1] = unsignedBits.toByte()
                    pos + 2
                }
                unsignedBits in 0x100L..0xffffL -> {
                    out[pos] = (majorBits or 25).toByte()
                    val v = unsignedBits.toInt()
                    out[pos + 1] = (v ushr 8).toByte()
                    out[pos + 2] = v.toByte()
                    pos + 3
                }
                unsignedBits in 0x1_0000L..0xffff_ffffL -> {
                    out[pos] = (majorBits or 26).toByte()
                    val v = unsignedBits.toInt()
                    out[pos + 1] = (v ushr 24).toByte()
                    out[pos + 2] = (v ushr 16).toByte()
                    out[pos + 3] = (v ushr 8).toByte()
                    out[pos + 4] = v.toByte()
                    pos + 5
                }
                else -> {
                    out[pos] = (majorBits or 27).toByte()
                    out[pos + 1] = (unsignedBits ushr 56).toByte()
                    out[pos + 2] = (unsignedBits ushr 48).toByte()
                    out[pos + 3] = (unsignedBits ushr 40).toByte()
                    out[pos + 4] = (unsignedBits ushr 32).toByte()
                    out[pos + 5] = (unsignedBits ushr 24).toByte()
                    out[pos + 6] = (unsignedBits ushr 16).toByte()
                    out[pos + 7] = (unsignedBits ushr 8).toByte()
                    out[pos + 8] = unsignedBits.toByte()
                    pos + 9
                }
            }

        private fun writeNativeScriptBlockingIterative(
            root: CardanoNativeScript,
            generator: CborGenerator,
        ) {
            val scratch = acquireEncodeScratch()
            var depth = 0
            var maxDepth = 0
            try {
                var current: CardanoNativeScript = root
                while (true) {
                    val children: List<CardanoNativeScript>? =
                        when (current) {
                            is PubKey -> {
                                generator.writeStartArrayBlocking(2L)
                                generator.writeIntBlocking(0)
                                generator.writeByteStringBlocking(current.internalKeyHashBytes())
                                generator.writeEndArrayBlocking()
                                null
                            }
                            is RequireGuard -> {
                                val cred = current.credential
                                generator.writeStartArrayBlocking(2L)
                                generator.writeIntBlocking(6)
                                generator.writeStartArrayBlocking(2L)
                                generator.writeIntBlocking(cred.tag)
                                generator.writeByteStringBlocking(cred.internalHashBytes())
                                generator.writeEndArrayBlocking()
                                generator.writeEndArrayBlocking()
                                null
                            }
                            is InvalidBefore -> {
                                generator.writeStartArrayBlocking(2L)
                                generator.writeIntBlocking(4)
                                generator.writeUnsignedLongBlocking(current.slot)
                                generator.writeEndArrayBlocking()
                                null
                            }
                            is InvalidHereafter -> {
                                generator.writeStartArrayBlocking(2L)
                                generator.writeIntBlocking(5)
                                generator.writeUnsignedLongBlocking(current.slot)
                                generator.writeEndArrayBlocking()
                                null
                            }
                            is All -> {
                                val list = current.scripts
                                generator.writeStartArrayBlocking(2L)
                                generator.writeIntBlocking(1)
                                generator.writeStartArrayBlocking(list.size.toLong())
                                if (list.isEmpty()) {
                                    generator.writeEndArrayBlocking()
                                    generator.writeEndArrayBlocking()
                                    null
                                } else {
                                    list
                                }
                            }
                            is AnyScript -> {
                                val list = current.scripts
                                generator.writeStartArrayBlocking(2L)
                                generator.writeIntBlocking(2)
                                generator.writeStartArrayBlocking(list.size.toLong())
                                if (list.isEmpty()) {
                                    generator.writeEndArrayBlocking()
                                    generator.writeEndArrayBlocking()
                                    null
                                } else {
                                    list
                                }
                            }
                            is NOfK -> {
                                val list = current.scripts
                                generator.writeStartArrayBlocking(3L)
                                generator.writeIntBlocking(3)
                                generator.writeLongBlocking(current.requiredCount)
                                generator.writeStartArrayBlocking(list.size.toLong())
                                if (list.isEmpty()) {
                                    generator.writeEndArrayBlocking()
                                    generator.writeEndArrayBlocking()
                                    null
                                } else {
                                    list
                                }
                            }
                        }
                    if (children != null) {
                        depth = scratch.push(depth, children, 1)
                        if (depth > maxDepth) maxDepth = depth
                        current = children[0]
                        continue
                    }
                    while (true) {
                        if (depth == 0) return
                        val top = depth - 1
                        val parentList = scratch.lists[top]!!
                        val nextIdx = scratch.nextIndices[top]
                        if (nextIdx < parentList.size) {
                            scratch.nextIndices[top] = nextIdx + 1
                            current = parentList[nextIdx]
                            break
                        }
                        scratch.lists[top] = null
                        depth = top
                        generator.writeEndArrayBlocking()
                        generator.writeEndArrayBlocking()
                    }
                }
            } finally {
                scratch.release(maxDepth)
            }
        }

        private suspend fun writeNativeScriptSuspendIterative(
            root: CardanoNativeScript,
            generator: CborGenerator,
        ) {
            val scratch = NativeScriptEncodeScratch()
            var depth = 0
            var current: CardanoNativeScript = root
            while (true) {
                val children: List<CardanoNativeScript>? =
                    when (current) {
                        is PubKey -> {
                            generator.writeStartArray(2L)
                            generator.writeInt(0)
                            generator.writeByteString(current.internalKeyHashBytes())
                            generator.writeEndArray()
                            null
                        }
                        is RequireGuard -> {
                            val cred = current.credential
                            generator.writeStartArray(2L)
                            generator.writeInt(6)
                            generator.writeStartArray(2L)
                            generator.writeInt(cred.tag)
                            generator.writeByteString(cred.internalHashBytes())
                            generator.writeEndArray()
                            generator.writeEndArray()
                            null
                        }
                        is InvalidBefore -> {
                            generator.writeStartArray(2L)
                            generator.writeInt(4)
                            generator.writeUnsignedLong(current.slot)
                            generator.writeEndArray()
                            null
                        }
                        is InvalidHereafter -> {
                            generator.writeStartArray(2L)
                            generator.writeInt(5)
                            generator.writeUnsignedLong(current.slot)
                            generator.writeEndArray()
                            null
                        }
                        is All -> {
                            val list = current.scripts
                            generator.writeStartArray(2L)
                            generator.writeInt(1)
                            generator.writeStartArray(list.size.toLong())
                            if (list.isEmpty()) {
                                generator.writeEndArray()
                                generator.writeEndArray()
                                null
                            } else {
                                list
                            }
                        }
                        is AnyScript -> {
                            val list = current.scripts
                            generator.writeStartArray(2L)
                            generator.writeInt(2)
                            generator.writeStartArray(list.size.toLong())
                            if (list.isEmpty()) {
                                generator.writeEndArray()
                                generator.writeEndArray()
                                null
                            } else {
                                list
                            }
                        }
                        is NOfK -> {
                            val list = current.scripts
                            generator.writeStartArray(3L)
                            generator.writeInt(3)
                            generator.writeLong(current.requiredCount)
                            generator.writeStartArray(list.size.toLong())
                            if (list.isEmpty()) {
                                generator.writeEndArray()
                                generator.writeEndArray()
                                null
                            } else {
                                list
                            }
                        }
                    }
                if (children != null) {
                    depth = scratch.push(depth, children, 1)
                    current = children[0]
                    continue
                }
                while (true) {
                    if (depth == 0) return
                    val top = depth - 1
                    val parentList = scratch.lists[top]!!
                    val nextIdx = scratch.nextIndices[top]
                    if (nextIdx < parentList.size) {
                        scratch.nextIndices[top] = nextIdx + 1
                        current = parentList[nextIdx]
                        break
                    }
                    scratch.lists[top] = null
                    depth = top
                    generator.writeEndArray()
                    generator.writeEndArray()
                }
            }
        }

        @JvmSynthetic
        internal fun nativeScriptEqualsIterative(
            left: CardanoNativeScript,
            right: CardanoNativeScript,
        ): Boolean {
            val stack = ArrayDeque<Pair<CardanoNativeScript, CardanoNativeScript>>()
            stack.addLast(left to right)
            while (stack.isNotEmpty()) {
                val (a, b) = stack.removeLast()
                if (a === b) continue
                when {
                    a is All && b is All -> {
                        if (a.scripts.size != b.scripts.size) return false
                        for (i in a.scripts.lastIndex downTo 0) {
                            stack.addLast(a.scripts[i] to b.scripts[i])
                        }
                    }
                    a is AnyScript && b is AnyScript -> {
                        if (a.scripts.size != b.scripts.size) return false
                        for (i in a.scripts.lastIndex downTo 0) {
                            stack.addLast(a.scripts[i] to b.scripts[i])
                        }
                    }
                    a is NOfK && b is NOfK -> {
                        if (a.requiredCount != b.requiredCount || a.scripts.size != b.scripts.size) return false
                        for (i in a.scripts.lastIndex downTo 0) {
                            stack.addLast(a.scripts[i] to b.scripts[i])
                        }
                    }
                    a is PubKey || a is InvalidBefore || a is InvalidHereafter || a is RequireGuard -> {
                        if (a != b) return false
                    }
                    else -> return false
                }
            }
            return true
        }

        @JvmSynthetic
        internal fun nativeScriptHashCodeIterative(root: CardanoNativeScript): Int {
            val stack = ArrayDeque<HashFrame>()
            var current: CardanoNativeScript = root
            while (true) {
                var completedHash: Int =
                    when (current) {
                        is All -> {
                            if (current.scripts.isEmpty()) {
                                31 * 1 + 1
                            } else {
                                stack.addLast(HashFrame(1, 0L, current.scripts, nextIndex = 1))
                                current = current.scripts[0]
                                continue
                            }
                        }
                        is AnyScript -> {
                            if (current.scripts.isEmpty()) {
                                31 * 2 + 1
                            } else {
                                stack.addLast(HashFrame(2, 0L, current.scripts, nextIndex = 1))
                                current = current.scripts[0]
                                continue
                            }
                        }
                        is NOfK -> {
                            if (current.scripts.isEmpty()) {
                                31 * current.requiredCount.hashCode() + 1
                            } else {
                                stack.addLast(HashFrame(3, current.requiredCount, current.scripts, nextIndex = 1))
                                current = current.scripts[0]
                                continue
                            }
                        }
                        is PubKey,
                        is InvalidBefore,
                        is InvalidHereafter,
                        is RequireGuard,
                        -> current.hashCode()
                    }

                while (true) {
                    if (stack.isEmpty()) return completedHash
                    val parent = stack.last()
                    parent.listHash = 31 * parent.listHash + completedHash
                    if (parent.nextIndex < parent.children.size) {
                        current = parent.children[parent.nextIndex++]
                        break
                    }
                    stack.removeLast()
                    completedHash =
                        when (parent.kind) {
                            1 -> 31 * 1 + parent.listHash
                            2 -> 31 * 2 + parent.listHash
                            else -> 31 * parent.requiredCount.hashCode() + parent.listHash
                        }
                }
            }
        }

        private fun requireArity(
            arr: CborArray,
            expected: Int,
            context: String,
        ) {
            if (arr.size != expected) {
                throw CborException("$context expected $expected elements, got ${arr.size}")
            }
        }
    }
}

/**
 * Multi-era Cardano `script` union combining tag `0` (`native_script`) and tags `1` through `4`
 * (`plutus_v1_script` through `plutus_v4_script`), used inside `script_ref = #6.24(bytes .cbor script)`.
 */
public sealed class CardanoScript {
    /**
     * Converts this script into its canonical 2-element CBOR array `[tag, payload]`.
     *
     * @return CBOR array representing this script.
     */
    public abstract fun toDataItem(): CborArray

    /**
     * Native script variant `[0, native_script]`.
     *
     * @constructor Creates a native script wrapper around [script].
     * @property script Underlying [CardanoNativeScript] AST.
     */
    public class Native(
        public val script: CardanoNativeScript,
    ) : CardanoScript() {
        /**
         * Converts this native script wrapper to `[0, script]`.
         *
         * @return 2-element CBOR array representing a native script.
         */
        override fun toDataItem(): CborArray = CborArray(mutableListOf(CborInteger(0), script.toDataItem()))

        /**
         * Compares this native script wrapper to [other] by [script].
         *
         * @param other Object to compare against.
         * @return `true` if [other] is a [Native] wrapping an equal [script], or `false` otherwise.
         */
        override fun equals(other: Any?): Boolean = this === other || (other is Native && script == other.script)

        /**
         * Computes a hash code from [script].
         *
         * @return Hash code for this [Native].
         */
        override fun hashCode(): Int = script.hashCode()
    }

    /**
     * Plutus script variant `[languageId + 1, script_bytes]` covering Plutus V1 through V4.
     *
     * @constructor Creates a Plutus script wrapper, defensively copying `scriptBytes`.
     * @property language [PlutusLanguage] version (`PLUTUS_V1` through `PLUTUS_V4`).
     * @param scriptBytes Raw CBOR-wrapped flat Plutus program bytes (defensively copied).
     */
    public class Plutus(
        public val language: PlutusLanguage,
        scriptBytes: ByteArray,
    ) : CardanoScript() {
        private val rawScriptBytes = scriptBytes.copyOf()

        /**
         * Returns a defensive copy of the raw Plutus script bytes.
         *
         * @return Fresh copy of the Plutus script bytes.
         */
        public fun scriptBytes(): ByteArray = rawScriptBytes.copyOf()

        /**
         * Converts this Plutus script to `[language.languageId + 1, scriptBytes]`.
         *
         * @return 2-element CBOR array representing this Plutus script.
         */
        override fun toDataItem(): CborArray =
            CborArray(
                mutableListOf(
                    CborInteger((language.languageId + 1).toLong()),
                    CborByteString(LongByteBuffer.wrap(rawScriptBytes.copyOf())),
                ),
            )

        /**
         * Compares this Plutus script wrapper to [other] by [language] and [scriptBytes] content.
         *
         * @param other Object to compare against.
         * @return `true` if [other] is a [Plutus] with equal [language] and identical script bytes, or `false` otherwise.
         */
        override fun equals(other: Any?): Boolean =
            this === other || (other is Plutus && language == other.language && rawScriptBytes.contentEquals(other.rawScriptBytes))

        /**
         * Computes a hash code consistent with [equals] from [language] and the raw Plutus script bytes.
         *
         * @return Hash code for this [Plutus].
         */
        override fun hashCode(): Int = 31 * language.hashCode() + rawScriptBytes.contentHashCode()
    }

    /** Factory and decoding helpers for [CardanoScript]. */
    public companion object {
        /**
         * Decodes a CBOR Tag 24 (`#6.24(bytes .cbor script)`) reference script item under [era] rules,
         * retaining the exact embedded script bytes in [KeepRaw].
         *
         * @param item Parsed Tag 24 CBOR byte string embedding a `script`.
         * @param era Target ledger era governing supported script variants (defaults to [CardanoEra.DIJKSTRA]).
         * @return Decoded [CardanoScript] wrapped in [KeepRaw].
         * @throws CborException If [item] is not a valid Tag 24 `script_ref` or contains a script unsupported in [era].
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeScriptRefTag24(
            item: CborDataItem,
            era: CardanoEra = CardanoEra.DIJKSTRA,
        ): KeepRaw<CardanoScript> = CardanoStreamDecoders.decodeScriptRefTag24SinglePass(item, era)

        /**
         * Decodes an unwrapped 2-element `script` [CborDataItem] under [era] rules.
         *
         * @param item Parsed 2-element CBOR array `[0, native_script]` or `[1..4, plutus_bytes]`.
         * @param era Target ledger era governing supported script variants (defaults to [CardanoEra.DIJKSTRA]).
         * @return Decoded [Native] or [Plutus] script.
         * @throws CborException If [item] has an unknown tag, invalid payload, or a script version disallowed in [era].
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun fromDataItem(
            item: CborDataItem,
            era: CardanoEra = CardanoEra.DIJKSTRA,
        ): CardanoScript {
            val arr = requireArray(item, "CardanoScript", minSize = 2, maxSize = 2)
            return when (val tag = requireBoundedInt(arr[0], 0, 4, "CardanoScript.tag")) {
                0 -> Native(CardanoNativeScript.fromDataItem(arr[1], era))
                else -> {
                    val lang = PlutusLanguage.fromLanguageId(tag - 1, era)
                    Plutus(lang, requireBytes(arr[1], "CardanoScript.${lang.name}"))
                }
            }
        }
    }
}

/**
 * Cardano `redeemer_tag` enumerating tags `0` through `5` in Conway and `0` through `6` in Dijkstra
 * (adding `6 = guarding`).
 *
 * @property tagId Wire integer redeemer tag identifier (`0` through `6`).
 */
public enum class RedeemerTag(
    public val tagId: Int,
) {
    /** Spending a script-locked UTxO input (`redeemer_tag = 0`). */
    SPEND(0),

    /** Minting or burning native tokens under a policy script (`redeemer_tag = 1`). */
    MINT(1),

    /** Authorizing a stake or governance certificate (`redeemer_tag = 2`). */
    CERT(2),

    /** Withdrawing staking rewards from a script-controlled reward account (`redeemer_tag = 3`). */
    REWARD(3),

    /** Casting a Conway or Dijkstra governance vote (`redeemer_tag = 4`, Conway and later). */
    VOTING(4),

    /** Submitting a Conway or Dijkstra governance proposal (`redeemer_tag = 5`, Conway and later). */
    PROPOSING(5),

    /** Executing a Dijkstra guard script (`redeemer_tag = 6`, Dijkstra only). */
    GUARDING(6), ;

    /** Lookup helpers for [RedeemerTag]. */
    public companion object {
        /**
         * Resolves a wire `redeemer_tag` integer (`0` through `6`) to its [RedeemerTag], validating that the tag
         * is permitted in [era].
         *
         * @param tagId Wire redeemer tag integer (`0` through `6`).
         * @param era Target ledger era to validate tag availability against (defaults to [CardanoEra.DIJKSTRA]).
         * @return Matching [RedeemerTag].
         * @throws CborException If [tagId] is unknown or disallowed in [era] (for example, [RedeemerTag.VOTING]/[RedeemerTag.PROPOSING]
         * before Conway or [RedeemerTag.GUARDING] before Dijkstra).
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun fromTagId(
            tagId: Int,
            era: CardanoEra = CardanoEra.DIJKSTRA,
        ): RedeemerTag {
            val tag =
                entries.firstOrNull { it.tagId == tagId }
                    ?: throw CborException("Unknown redeemer_tag: $tagId")
            if (tag == GUARDING && era < CardanoEra.DIJKSTRA) {
                throw CborException("RedeemerTag.GUARDING (6) requires DIJKSTRA era, got $era")
            }
            if ((tag == VOTING || tag == PROPOSING) && era < CardanoEra.CONWAY) {
                throw CborException("$tag (${tag.tagId}) requires CONWAY or later era, got $era")
            }
            return tag
        }
    }
}

/**
 * Plutus execution units `ex_units` pairing non-negative memory and CPU step budgets (`0` through `Long.MAX_VALUE`).
 *
 * @constructor Creates an [ExUnits] budget after validating that both [mem] and [steps] are non-negative.
 * @property mem Non-negative memory execution unit budget (`0` through `Long.MAX_VALUE`).
 * @property steps Non-negative CPU step execution unit budget (`0` through `Long.MAX_VALUE`).
 * @throws IllegalArgumentException If `mem < 0` or `steps < 0`.
 */
public data class ExUnits(
    val mem: Long,
    val steps: Long,
) {
    init {
        require(mem >= 0L) { "ExUnits.mem must be >= 0, got $mem" }
        require(steps >= 0L) { "ExUnits.steps must be >= 0, got $steps" }
    }

    /**
     * Converts this execution budget into its canonical 2-element CBOR array `[mem, steps]`.
     *
     * @return CBOR array `[mem, steps]`.
     */
    public fun toDataItem(): CborArray = CborArray(mutableListOf(CborInteger(mem), CborInteger(steps)))

    /** Factory and decoding helpers for [ExUnits]. */
    public companion object {
        /**
         * Decodes a 2-element `[mem, steps]` CBOR array into [ExUnits].
         *
         * @param item Parsed 2-element CBOR array containing two non-negative `int64` values.
         * @return Decoded [ExUnits].
         * @throws CborException If [item] is not a 2-element array or either budget exceeds `Long.MAX_VALUE` or is negative.
         */
        @JvmStatic
        @Throws(CborException::class)
        public fun fromDataItem(item: CborDataItem): ExUnits {
            val arr = requireArray(item, "ExUnits", minSize = 2, maxSize = 2)
            val mem = requireInt64NonNegative(arr[0], "ExUnits.mem")
            val steps = requireInt64NonNegative(arr[1], "ExUnits.steps")
            return ExUnits(mem, steps)
        }
    }
}

/**
 * Single Plutus redeemer entry `(tag, index) -> (data, ex_units)`.
 *
 * @constructor Creates a [CardanoRedeemer] after verifying that [index] fits in an unsigned 32-bit integer.
 * @property tag [RedeemerTag] identifying the script purpose.
 * @property index Unsigned 32-bit pointer index (`0` through `4_294_967_295`) within the tagged collection.
 * @property data Decoded [PlutusData] argument passed to the script.
 * @property exUnits Plutus execution unit budget ([ExUnits]) for this redeemer.
 * @throws IllegalArgumentException If [index] is outside the unsigned 32-bit range `0` through `4_294_967_295`.
 */
public data class CardanoRedeemer(
    val tag: RedeemerTag,
    val index: Long,
    val data: PlutusData,
    val exUnits: ExUnits,
) {
    init {
        require(index in 0L..MAX_UINT32) { "CardanoRedeemer.index must fit in uint32, got $index" }
    }

    /** Factory and decoding helpers for [CardanoRedeemer]. */
    public companion object {
        /**
         * Decodes a `redeemers` [CborDataItem] under [era] wire-format and validation rules.
         *
         * Era-specific encoding rules:
         * - [CardanoEra.DIJKSTRA]: strictly requires non-empty map format `{ + [tag, index] => [data, ex_units] }`
         *   (flat array format was removed in `dijkstra.cddl`, and `tag = 6` guarding is enabled).
         * - [CardanoEra.CONWAY]: accepts non-empty map format or non-empty flat array `[ + [tag, index, data, ex_units] ]`.
         * - [CardanoEra.ALONZO] through [CardanoEra.BABBAGE]: accepts flat array `[ * [tag, index, data, ex_units] ]`.
         *
         * @param item Parsed CBOR map or array representing `redeemers`.
         * @param era Target ledger era rules (defaults to [CardanoEra.DIJKSTRA]).
         * @return Decoded list of [CardanoRedeemer] entries in wire order.
         * @throws CborException If [item] uses a format disallowed in [era], is empty where non-empty is required,
         * contains duplicate `(tag, index)` keys in map format, or has invalid redeemer entries.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeRedeemers(
            item: CborDataItem,
            era: CardanoEra = CardanoEra.DIJKSTRA,
        ): List<CardanoRedeemer> = decodeRedeemersWithRaw(item, era).first

        @JvmSynthetic
        internal fun decodeRedeemersWithRaw(
            item: CborDataItem,
            era: CardanoEra = CardanoEra.DIJKSTRA,
        ): Pair<List<CardanoRedeemer>, List<KeepRaw<CardanoRedeemer>>> {
            if (item.tag != null) {
                throw CborException("Unexpected CBOR tag #${item.tag!!.ulongValue} on redeemers")
            }
            return when (item) {
                is CborMap -> {
                    val map = requireMap(item, "$era redeemers")
                    if (era < CardanoEra.CONWAY) {
                        throw CborException("Map-encoded redeemers require CONWAY or DIJKSTRA era, got $era")
                    }
                    requireNoDuplicateMapEntriesForEra(map, era, "redeemers")
                    if (map.isEmpty()) {
                        throw CborException("$era redeemers map must be non-empty")
                    }
                    val seenPointers = HashSet<Pair<RedeemerTag, Long>>(map.size)
                    val decoded = ArrayList<CardanoRedeemer>(map.size)
                    val rawList = ArrayList<KeepRaw<CardanoRedeemer>>(map.size)
                    for ((keyItem, valItem) in map.entryPairs) {
                        requireNoDuplicateMapKeysDeepForEra(keyItem, era, "redeemer_key")
                        val keyArr = requireArray(keyItem, "redeemer_key", minSize = 2, maxSize = 2)
                        val rTag = RedeemerTag.fromTagId(requireBoundedInt(keyArr[0], 0, 6, "redeemer.tag"), era)
                        val rIdx = requireUint32(keyArr[1], "redeemer.index")
                        if (!seenPointers.add(rTag to rIdx)) {
                            throw CborException("Duplicate redeemer pointer ($rTag, $rIdx) in $era redeemers map")
                        }
                        val kr =
                            KeepRaw.fromDataItem(valItem, era) { v ->
                                val valArr = requireArray(v, "redeemer_value", minSize = 2, maxSize = 2)
                                val pData = PlutusData.fromDataItem(valArr[0], era)
                                requireNoDuplicateMapKeysDeepForEra(valArr[1], era, "redeemer.ex_units")
                                val units = ExUnits.fromDataItem(valArr[1])
                                CardanoRedeemer(rTag, rIdx, pData, units)
                            }
                        decoded.add(kr.value)
                        rawList.add(kr)
                    }
                    decoded to rawList
                }
                is CborArray -> {
                    val arrItem = requireArray(item, "$era redeemers")
                    if (era >= CardanoEra.DIJKSTRA) {
                        throw CborException("Dijkstra redeemers must use map format; flat array format was removed in dijkstra.cddl")
                    }
                    if (era == CardanoEra.CONWAY && arrItem.isEmpty()) {
                        throw CborException("Conway redeemers array must be non-empty")
                    }
                    val decoded = ArrayList<CardanoRedeemer>(arrItem.size)
                    val rawList = ArrayList<KeepRaw<CardanoRedeemer>>(arrItem.size)
                    for (elem in arrItem) {
                        val kr =
                            KeepRaw.fromDataItem(elem, era) { e ->
                                val arr = requireArray(e, "redeemer", minSize = 4, maxSize = 4)
                                val rTag = RedeemerTag.fromTagId(requireBoundedInt(arr[0], 0, 6, "redeemer.tag"), era)
                                val rIdx = requireUint32(arr[1], "redeemer.index")
                                val pData = PlutusData.fromDataItem(arr[2], era)
                                val units = ExUnits.fromDataItem(arr[3])
                                CardanoRedeemer(rTag, rIdx, pData, units)
                            }
                        decoded.add(kr.value)
                        rawList.add(kr)
                    }
                    decoded to rawList
                }
                else -> throw CborException("Expected CBOR map or array for redeemers, got ${item.majorType}")
            }
        }
    }
}

/**
 * Era-aware `transaction_witness_set` model and decoder supporting Shelley through Dijkstra witness sets.
 *
 * Handles era-specific collection rules including Conway `nonempty_list` wire duplicates on keys `0, 1, 2, 4`
 * (regardless of `#6.258`), Dijkstra key `8 : nonempty_set<plutus_v4_script>`, map-only `redeemers` with
 * `guarding`, and strict `nonempty_set` duplicate rejection in Dijkstra across keys `0, 1, 2, 3, 4, 6, 7, 8`.
 * In Conway (and earlier eras permitting duplicates), keys `1` ([nativeScripts]) and `4` ([plutusData]) are
 * deduplicated into [CborSet] preserving first-seen order, whereas keys `0` ([vkeyWitnessCount]) and `2`
 * ([bootstrapWitnessCount]) preserve the raw wire element counts including duplicates.
 *
 * @constructor Creates a decoded transaction witness set for [era].
 * @property era Cardano ledger era under which this witness set was decoded or constructed.
 * @property vkeyWitnessCount Count of verification-key witnesses in key `0` (preserves raw wire duplicate counts in pre-Dijkstra eras).
 * @property nativeScripts Optional set of native scripts in key `1` (deduplicated into [CborSet] in pre-Dijkstra eras), or `null` when key `1` is absent.
 * @property bootstrapWitnessCount Count of Byron bootstrap witnesses in key `2` (preserves raw wire duplicate counts in pre-Dijkstra eras).
 * @property plutusV1Scripts Optional set of Plutus V1 script byte strings in key `3`, or `null` when absent.
 * @property plutusData Optional set of witness [PlutusData] datums in key `4` (deduplicated into [CborSet] in pre-Dijkstra eras), or `null` when absent.
 * @property redeemers Ordered list of decoded [CardanoRedeemer] entries from key `5` (empty when absent).
 * @property plutusV2Scripts Optional set of Plutus V2 script byte strings in key `6`, or `null` when absent.
 * @property plutusV3Scripts Optional set of Plutus V3 script byte strings in key `7` (Conway and later), or `null` when absent.
 * @property plutusV4Scripts Optional set of Plutus V4 script byte strings in key `8` (Dijkstra only), or `null` when absent.
 * @property rawNativeScripts Wire-order list of [KeepRaw]-wrapped native scripts from key `1`, retaining exact wire bytes.
 * @property rawPlutusData Wire-order list of [KeepRaw]-wrapped witness datums from key `4`, retaining wire-distinct encodings (such as `01`, `1801`, and `c24101`).
 * @property rawRedeemers Wire-order list of [KeepRaw]-wrapped redeemers from key `5`, retaining exact wire bytes.
 */
public class CardanoWitnessSet private constructor(
    public val era: CardanoEra,
    public val vkeyWitnessCount: Int,
    public val nativeScripts: CborSet<CardanoNativeScript>?,
    public val bootstrapWitnessCount: Int,
    public val plutusV1Scripts: CborSet<PlutusData.Bytes>?,
    public val plutusData: CborSet<PlutusData>?,
    public val redeemers: List<CardanoRedeemer>,
    public val plutusV2Scripts: CborSet<PlutusData.Bytes>?,
    public val plutusV3Scripts: CborSet<PlutusData.Bytes>?,
    public val plutusV4Scripts: CborSet<PlutusData.Bytes>?,
    public val rawNativeScripts: List<KeepRaw<CardanoNativeScript>>,
    public val rawPlutusData: List<KeepRaw<PlutusData>>,
    public val rawRedeemers: List<KeepRaw<CardanoRedeemer>>,
    @Suppress("UNUSED_PARAMETER")
    trustedMarker: Boolean,
) {
    /**
     * Creates a decoded transaction witness set for `era`.
     *
     * @param era Cardano ledger era under which this witness set was decoded or constructed.
     * @param vkeyWitnessCount Count of verification-key witnesses in key `0`.
     * @param nativeScripts Optional set of native scripts in key `1`, or `null` when absent.
     * @param bootstrapWitnessCount Count of Byron bootstrap witnesses in key `2`.
     * @param plutusV1Scripts Optional set of Plutus V1 script byte strings in key `3`, or `null` when absent.
     * @param plutusData Optional set of witness [PlutusData] datums in key `4`, or `null` when absent.
     * @param redeemers Ordered list of decoded [CardanoRedeemer] entries from key `5` (empty when absent).
     * @param plutusV2Scripts Optional set of Plutus V2 script byte strings in key `6`, or `null` when absent.
     * @param plutusV3Scripts Optional set of Plutus V3 script byte strings in key `7`, or `null` when absent.
     * @param plutusV4Scripts Optional set of Plutus V4 script byte strings in key `8`, or `null` when absent.
     */
    @JvmOverloads
    public constructor(
        era: CardanoEra,
        vkeyWitnessCount: Int = 0,
        nativeScripts: CborSet<CardanoNativeScript>? = null,
        bootstrapWitnessCount: Int = 0,
        plutusV1Scripts: CborSet<PlutusData.Bytes>? = null,
        plutusData: CborSet<PlutusData>? = null,
        redeemers: List<CardanoRedeemer> = emptyList(),
        plutusV2Scripts: CborSet<PlutusData.Bytes>? = null,
        plutusV3Scripts: CborSet<PlutusData.Bytes>? = null,
        plutusV4Scripts: CborSet<PlutusData.Bytes>? = null,
    ) : this(
        era = era,
        vkeyWitnessCount = vkeyWitnessCount,
        nativeScripts = nativeScripts,
        bootstrapWitnessCount = bootstrapWitnessCount,
        plutusV1Scripts = plutusV1Scripts,
        plutusData = plutusData,
        redeemers = redeemers.toList(),
        plutusV2Scripts = plutusV2Scripts,
        plutusV3Scripts = plutusV3Scripts,
        plutusV4Scripts = plutusV4Scripts,
        rawNativeScripts = emptyList(),
        rawPlutusData = emptyList(),
        rawRedeemers = emptyList(),
        trustedMarker = true,
    )

    /**
     * Creates a decoded transaction witness set for `era` including retained [KeepRaw] witness slices.
     *
     * @param era Cardano ledger era under which this witness set was decoded or constructed.
     * @param vkeyWitnessCount Count of verification-key witnesses in key `0`.
     * @param nativeScripts Optional set of native scripts in key `1`, or `null` when absent.
     * @param bootstrapWitnessCount Count of Byron bootstrap witnesses in key `2`.
     * @param plutusV1Scripts Optional set of Plutus V1 script byte strings in key `3`, or `null` when absent.
     * @param plutusData Optional set of witness [PlutusData] datums in key `4`, or `null` when absent.
     * @param redeemers Ordered list of decoded [CardanoRedeemer] entries from key `5`.
     * @param plutusV2Scripts Optional set of Plutus V2 script byte strings in key `6`, or `null` when absent.
     * @param plutusV3Scripts Optional set of Plutus V3 script byte strings in key `7`, or `null` when absent.
     * @param plutusV4Scripts Optional set of Plutus V4 script byte strings in key `8`, or `null` when absent.
     * @param rawNativeScripts Wire-order list of [KeepRaw]-wrapped native scripts from key `1`.
     * @param rawPlutusData Wire-order list of [KeepRaw]-wrapped witness datums from key `4`.
     * @param rawRedeemers Wire-order list of [KeepRaw]-wrapped redeemers from key `5`.
     */
    public constructor(
        era: CardanoEra,
        vkeyWitnessCount: Int,
        nativeScripts: CborSet<CardanoNativeScript>?,
        bootstrapWitnessCount: Int,
        plutusV1Scripts: CborSet<PlutusData.Bytes>?,
        plutusData: CborSet<PlutusData>?,
        redeemers: List<CardanoRedeemer>,
        plutusV2Scripts: CborSet<PlutusData.Bytes>?,
        plutusV3Scripts: CborSet<PlutusData.Bytes>?,
        plutusV4Scripts: CborSet<PlutusData.Bytes>?,
        rawNativeScripts: List<KeepRaw<CardanoNativeScript>>,
        rawPlutusData: List<KeepRaw<PlutusData>>,
        rawRedeemers: List<KeepRaw<CardanoRedeemer>>,
    ) : this(
        era = era,
        vkeyWitnessCount = vkeyWitnessCount,
        nativeScripts = nativeScripts,
        bootstrapWitnessCount = bootstrapWitnessCount,
        plutusV1Scripts = plutusV1Scripts,
        plutusData = plutusData,
        redeemers = redeemers.toList(),
        plutusV2Scripts = plutusV2Scripts,
        plutusV3Scripts = plutusV3Scripts,
        plutusV4Scripts = plutusV4Scripts,
        rawNativeScripts = rawNativeScripts.toList(),
        rawPlutusData = rawPlutusData.toList(),
        rawRedeemers = rawRedeemers.toList(),
        trustedMarker = true,
    )

    /**
     * Compares this witness set to [other] across [era], witness counts, script sets, datums, redeemers, and raw witness slices.
     *
     * @param other Object to compare against.
     * @return `true` if [other] is a [CardanoWitnessSet] with equal fields, or `false` otherwise.
     */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CardanoWitnessSet) return false
        return era == other.era &&
            vkeyWitnessCount == other.vkeyWitnessCount &&
            nativeScripts == other.nativeScripts &&
            bootstrapWitnessCount == other.bootstrapWitnessCount &&
            plutusV1Scripts == other.plutusV1Scripts &&
            plutusData == other.plutusData &&
            redeemers == other.redeemers &&
            plutusV2Scripts == other.plutusV2Scripts &&
            plutusV3Scripts == other.plutusV3Scripts &&
            plutusV4Scripts == other.plutusV4Scripts &&
            rawNativeScripts == other.rawNativeScripts &&
            rawPlutusData == other.rawPlutusData &&
            rawRedeemers == other.rawRedeemers
    }

    /**
     * Computes a hash code consistent with [equals] over all [CardanoWitnessSet] fields.
     *
     * @return Hash code for this [CardanoWitnessSet].
     */
    override fun hashCode(): Int {
        var result = era.hashCode()
        result = 31 * result + vkeyWitnessCount
        result = 31 * result + (nativeScripts?.hashCode() ?: 0)
        result = 31 * result + bootstrapWitnessCount
        result = 31 * result + (plutusV1Scripts?.hashCode() ?: 0)
        result = 31 * result + (plutusData?.hashCode() ?: 0)
        result = 31 * result + redeemers.hashCode()
        result = 31 * result + (plutusV2Scripts?.hashCode() ?: 0)
        result = 31 * result + (plutusV3Scripts?.hashCode() ?: 0)
        result = 31 * result + (plutusV4Scripts?.hashCode() ?: 0)
        result = 31 * result + rawNativeScripts.hashCode()
        result = 31 * result + rawPlutusData.hashCode()
        result = 31 * result + rawRedeemers.hashCode()
        return result
    }

    /** Factory and decoding helpers for [CardanoWitnessSet]. */
    public companion object {
        @JvmSynthetic
        internal fun trusted(
            era: CardanoEra,
            vkeyWitnessCount: Int,
            nativeScripts: CborSet<CardanoNativeScript>?,
            bootstrapWitnessCount: Int,
            plutusV1Scripts: CborSet<PlutusData.Bytes>?,
            plutusData: CborSet<PlutusData>?,
            redeemers: List<CardanoRedeemer>,
            plutusV2Scripts: CborSet<PlutusData.Bytes>?,
            plutusV3Scripts: CborSet<PlutusData.Bytes>?,
            plutusV4Scripts: CborSet<PlutusData.Bytes>?,
            rawNativeScripts: List<KeepRaw<CardanoNativeScript>>,
            rawPlutusData: List<KeepRaw<PlutusData>>,
            rawRedeemers: List<KeepRaw<CardanoRedeemer>>,
        ): CardanoWitnessSet =
            CardanoWitnessSet(
                era = era,
                vkeyWitnessCount = vkeyWitnessCount,
                nativeScripts = nativeScripts,
                bootstrapWitnessCount = bootstrapWitnessCount,
                plutusV1Scripts = plutusV1Scripts,
                plutusData = plutusData,
                redeemers = redeemers,
                plutusV2Scripts = plutusV2Scripts,
                plutusV3Scripts = plutusV3Scripts,
                plutusV4Scripts = plutusV4Scripts,
                rawNativeScripts = rawNativeScripts,
                rawPlutusData = rawPlutusData,
                rawRedeemers = rawRedeemers,
                trustedMarker = true,
            )

        /**
         * Decodes a complete `transaction_witness_set` map from [bytes] under [era] rules.
         *
         * @param bytes Complete CBOR-encoded witness set map bytes.
         * @param era Target ledger era rules (defaults to [CardanoEra.DIJKSTRA]).
         * @return Decoded [CardanoWitnessSet].
         * @throws CborException If [bytes] is malformed, has trailing data, or violates [era] witness set rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decode(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.DIJKSTRA,
        ): CardanoWitnessSet = CardanoStreamDecoders.decodeWitnessSetBytes(bytes, era)

        /**
         * Decodes a complete `transaction_witness_set` map from [bytes] under explicit [config], [era], and [maxMessageBytes].
         *
         * @param bytes Complete CBOR-encoded witness set map bytes.
         * @param config Custom [CborDecoderConfig] overriding era default decoder settings.
         * @param era Target ledger era rules (defaults to [CardanoEra.DIJKSTRA]).
         * @param maxMessageBytes Maximum permitted message size in bytes.
         * @return Decoded [CardanoWitnessSet].
         * @throws CborException If [bytes] exceeds [maxMessageBytes], is malformed, has trailing data,
         * or violates [era] witness set rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decode(
            bytes: ByteArray,
            config: CborDecoderConfig,
            era: CardanoEra = CardanoEra.DIJKSTRA,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): CardanoWitnessSet = CardanoStreamDecoders.decodeWitnessSetBytes(bytes, era, config, maxMessageBytes)

        /**
         * Decodes a complete `transaction_witness_set` map from [bytes] under [era] semantic rules and custom [config].
         *
         * @param bytes Complete CBOR-encoded witness set map bytes.
         * @param era Target ledger era rules.
         * @param config Custom [CborDecoderConfig] overriding era default decoder settings.
         * @return Decoded [CardanoWitnessSet].
         * @throws CborException If [bytes] is malformed, has trailing data, or violates [era] witness set rules.
         */
        @JvmStatic
        @Throws(CborException::class)
        public fun decode(
            bytes: ByteArray,
            era: CardanoEra,
            config: CborDecoderConfig,
        ): CardanoWitnessSet = CardanoStreamDecoders.decodeWitnessSetBytes(bytes, era, config)

        /**
         * Decodes a complete `transaction_witness_set` map from [buffer] under [era] rules, advancing the
         * buffer position to its limit.
         *
         * @param buffer Readable buffer containing a complete CBOR-encoded witness set map.
         * @param era Target ledger era rules (defaults to [CardanoEra.DIJKSTRA]).
         * @return Decoded [CardanoWitnessSet].
         * @throws CborException If [buffer] is malformed, has trailing data, or violates [era] witness set rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decode(
            buffer: LongByteBuffer,
            era: CardanoEra = CardanoEra.DIJKSTRA,
        ): CardanoWitnessSet = CardanoStreamDecoders.decodeWitnessSetBuffer(buffer, era)

        /**
         * Decodes a complete `transaction_witness_set` map from [buffer] under explicit [config], [era], and
         * [maxMessageBytes], advancing the buffer position to its limit.
         *
         * @param buffer Readable buffer containing a complete CBOR-encoded witness set map.
         * @param config Custom [CborDecoderConfig] overriding era default decoder settings.
         * @param era Target ledger era rules (defaults to [CardanoEra.DIJKSTRA]).
         * @param maxMessageBytes Maximum permitted message size in bytes.
         * @return Decoded [CardanoWitnessSet].
         * @throws CborException If [buffer] exceeds [maxMessageBytes], is malformed, has trailing data,
         * or violates [era] witness set rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decode(
            buffer: LongByteBuffer,
            config: CborDecoderConfig,
            era: CardanoEra = CardanoEra.DIJKSTRA,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): CardanoWitnessSet = CardanoStreamDecoders.decodeWitnessSetBuffer(buffer, era, config, maxMessageBytes)

        /**
         * Decodes a complete `transaction_witness_set` map from [buffer] under [era] semantic rules and custom [config],
         * advancing the buffer position to its limit.
         *
         * @param buffer Readable buffer containing a complete CBOR-encoded witness set map.
         * @param era Target ledger era rules.
         * @param config Custom [CborDecoderConfig] overriding era default decoder settings.
         * @return Decoded [CardanoWitnessSet].
         * @throws CborException If [buffer] is malformed, has trailing data, or violates [era] witness set rules.
         */
        @JvmStatic
        @Throws(CborException::class)
        public fun decode(
            buffer: LongByteBuffer,
            era: CardanoEra,
            config: CborDecoderConfig,
        ): CardanoWitnessSet = CardanoStreamDecoders.decodeWitnessSetBuffer(buffer, era, config)

        /**
         * Decodes the first `transaction_witness_set` map from [bytes] under [era] rules, ignoring trailing bytes.
         *
         * @param bytes CBOR bytes starting with an encoded witness set map.
         * @param era Target ledger era rules (defaults to [CardanoEra.DIJKSTRA]).
         * @return Decoded [CardanoWitnessSet].
         * @throws CborException If the leading witness set is malformed or violates [era] witness set rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirst(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.DIJKSTRA,
        ): CardanoWitnessSet = CardanoStreamDecoders.decodeWitnessSetBytes(bytes, era, requireFullInput = false)

        /**
         * Decodes the first `transaction_witness_set` map from [bytes] under explicit [config], [era], and
         * [maxMessageBytes], ignoring trailing bytes.
         *
         * @param bytes CBOR bytes starting with an encoded witness set map.
         * @param config Custom [CborDecoderConfig] overriding era default decoder settings.
         * @param era Target ledger era rules (defaults to [CardanoEra.DIJKSTRA]).
         * @param maxMessageBytes Maximum permitted message size in bytes.
         * @return Decoded [CardanoWitnessSet].
         * @throws CborException If the leading witness set exceeds [maxMessageBytes], is malformed,
         * or violates [era] witness set rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirst(
            bytes: ByteArray,
            config: CborDecoderConfig,
            era: CardanoEra = CardanoEra.DIJKSTRA,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): CardanoWitnessSet =
            CardanoStreamDecoders.decodeWitnessSetBytes(bytes, era, config, maxMessageBytes, requireFullInput = false)

        /**
         * Decodes the first `transaction_witness_set` map from [bytes] under [era] semantic rules and custom [config],
         * ignoring trailing bytes.
         *
         * @param bytes CBOR bytes starting with an encoded witness set map.
         * @param era Target ledger era rules.
         * @param config Custom [CborDecoderConfig] overriding era default decoder settings.
         * @return Decoded [CardanoWitnessSet].
         * @throws CborException If the leading witness set is malformed or violates [era] witness set rules.
         */
        @JvmStatic
        @Throws(CborException::class)
        public fun decodeFirst(
            bytes: ByteArray,
            era: CardanoEra,
            config: CborDecoderConfig,
        ): CardanoWitnessSet = CardanoStreamDecoders.decodeWitnessSetBytes(bytes, era, config, requireFullInput = false)

        /**
         * Decodes the first `transaction_witness_set` map from [buffer] under [era] rules, advancing the buffer
         * position past the consumed map while leaving trailing bytes unread.
         *
         * @param buffer Readable buffer starting with an encoded witness set map.
         * @param era Target ledger era rules (defaults to [CardanoEra.DIJKSTRA]).
         * @return Decoded [CardanoWitnessSet].
         * @throws CborException If the leading witness set is malformed or violates [era] witness set rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirst(
            buffer: LongByteBuffer,
            era: CardanoEra = CardanoEra.DIJKSTRA,
        ): CardanoWitnessSet = CardanoStreamDecoders.decodeWitnessSetBuffer(buffer, era, requireFullInput = false)

        /**
         * Decodes the first `transaction_witness_set` map from [buffer] under explicit [config], [era], and
         * [maxMessageBytes], advancing the buffer position past the consumed map.
         *
         * @param buffer Readable buffer starting with an encoded witness set map.
         * @param config Custom [CborDecoderConfig] overriding era default decoder settings.
         * @param era Target ledger era rules (defaults to [CardanoEra.DIJKSTRA]).
         * @param maxMessageBytes Maximum permitted message size in bytes.
         * @return Decoded [CardanoWitnessSet].
         * @throws CborException If the leading witness set exceeds [maxMessageBytes], is malformed,
         * or violates [era] witness set rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirst(
            buffer: LongByteBuffer,
            config: CborDecoderConfig,
            era: CardanoEra = CardanoEra.DIJKSTRA,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): CardanoWitnessSet =
            CardanoStreamDecoders.decodeWitnessSetBuffer(buffer, era, config, maxMessageBytes, requireFullInput = false)

        /**
         * Decodes the first `transaction_witness_set` map from [buffer] under [era] semantic rules and custom [config],
         * advancing the buffer position past the consumed map.
         *
         * @param buffer Readable buffer starting with an encoded witness set map.
         * @param era Target ledger era rules.
         * @param config Custom [CborDecoderConfig] overriding era default decoder settings.
         * @return Decoded [CardanoWitnessSet].
         * @throws CborException If the leading witness set is malformed or violates [era] witness set rules.
         */
        @JvmStatic
        @Throws(CborException::class)
        public fun decodeFirst(
            buffer: LongByteBuffer,
            era: CardanoEra,
            config: CborDecoderConfig,
        ): CardanoWitnessSet = CardanoStreamDecoders.decodeWitnessSetBuffer(buffer, era, config, requireFullInput = false)

        /**
         * Decodes a parsed `transaction_witness_set` [CborDataItem] under [era] rules.
         *
         * Enforces Conway `nonempty_list` handling (deduplicating keys `1` and `4` into [CborSet] while preserving
         * raw wire duplicate counts on keys `0` and `2`), Dijkstra `nonempty_set` duplicate rejection across all set
         * keys, and era gates on Plutus V3 (key `7`) and Plutus V4 (key `8`).
         *
         * @param item Parsed CBOR map representing `transaction_witness_set`.
         * @param era Target ledger era rules (defaults to [CardanoEra.DIJKSTRA]).
         * @return Decoded [CardanoWitnessSet].
         * @throws CborException If [item] is not a CBOR map or violates [era] witness set constraints.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun fromDataItem(
            item: CborDataItem,
            era: CardanoEra = CardanoEra.DIJKSTRA,
        ): CardanoWitnessSet {
            val map = requireMap(item, "$era transaction_witness_set")
            val dupPolicy = era.decoderConfig.duplicateMapKeyPolicy
            requireNoDuplicateMapEntriesForEra(map, era, "transaction_witness_set")
            for ((k, v) in map.entryPairs) {
                if (k.tag != null) {
                    throw CborException("Unexpected CBOR tag #${k.tag!!.ulongValue} on $era transaction_witness_set key")
                }
                if (dupPolicy == DuplicateMapKeyPolicy.REJECT) {
                    requireNoDuplicateMapKeysDeepForEra(k, era, "transaction_witness_set.key")
                }
                CardanoLedgerValidation.validateAstLedgerTagsRecursively(
                    k,
                    "$era transaction_witness_set.key",
                    allowSetTag258 = era.allowSetTag258,
                )
                val isPlutusWitnessField =
                    k is CborInteger &&
                        k.majorType == CborMajorType.POSITIVE_INTEGER &&
                        (k.ulongValue == 4uL || k.ulongValue == 5uL)
                if (!isPlutusWitnessField && dupPolicy == DuplicateMapKeyPolicy.REJECT) {
                    requireNoDuplicateMapKeysDeepForEra(v, era, "transaction_witness_set[$k]")
                }
            }
            val enforceNonEmpty = era >= CardanoEra.CONWAY

            val vkeyWitsCount =
                map[CborInteger(0)]?.let { raw ->
                    CardanoStreamDecoders.countVKeyWitnessesFromItem(raw, era, enforceNonEmpty)
                } ?: 0
            val nativePair =
                map[CborInteger(1)]?.let { raw ->
                    decodeWitnessSetOrListKeepRaw(raw, era, enforceNonEmpty) { elem ->
                        CardanoNativeScript.fromDataItem(elem, era)
                    }
                }
            val bootstrapWitsCount =
                map[CborInteger(2)]?.let { raw ->
                    CardanoStreamDecoders.countBootstrapWitnessesFromItem(raw, era, enforceNonEmpty)
                } ?: 0
            val v1Scripts =
                map[CborInteger(3)]?.let { raw ->
                    CborSet.fromDataItem(raw, era, nonEmpty = enforceNonEmpty) { PlutusData.Bytes(requireBytes(it, "plutus_v1_script")) }
                }
            val datumPair =
                map[CborInteger(4)]?.let { raw ->
                    decodeWitnessSetOrListKeepRaw(raw, era, enforceNonEmpty) { elem ->
                        PlutusData.fromDataItem(elem, era)
                    }
                }
            val (redeemers, rawRedeemers) =
                map[CborInteger(5)]?.let { CardanoRedeemer.decodeRedeemersWithRaw(it, era) }
                    ?: (emptyList<CardanoRedeemer>() to emptyList())
            val v2Scripts =
                map[CborInteger(6)]?.let { raw ->
                    CborSet.fromDataItem(raw, era, nonEmpty = enforceNonEmpty) { PlutusData.Bytes(requireBytes(it, "plutus_v2_script")) }
                }
            val v3Scripts =
                map[CborInteger(7)]?.let { raw ->
                    if (era < CardanoEra.CONWAY) {
                        throw CborException("plutus_v3_script witness (key 7) requires CONWAY or later era, got $era")
                    }
                    CborSet.fromDataItem(raw, era, nonEmpty = enforceNonEmpty) { PlutusData.Bytes(requireBytes(it, "plutus_v3_script")) }
                }
            val v4Scripts =
                map[CborInteger(8)]?.let { raw ->
                    if (era < CardanoEra.DIJKSTRA) {
                        throw CborException("plutus_v4_script witness (key 8) requires DIJKSTRA era, got $era")
                    }
                    CborSet.fromDataItem(raw, era, nonEmpty = true) { PlutusData.Bytes(requireBytes(it, "plutus_v4_script")) }
                }

            return trusted(
                era = era,
                vkeyWitnessCount = vkeyWitsCount,
                nativeScripts = nativePair?.first,
                bootstrapWitnessCount = bootstrapWitsCount,
                plutusV1Scripts = v1Scripts,
                plutusData = datumPair?.first,
                redeemers = redeemers,
                plutusV2Scripts = v2Scripts,
                plutusV3Scripts = v3Scripts,
                plutusV4Scripts = v4Scripts,
                rawNativeScripts = nativePair?.second ?: emptyList(),
                rawPlutusData = datumPair?.second ?: emptyList(),
                rawRedeemers = rawRedeemers,
            )
        }

        private fun <T> decodeWitnessSetOrListKeepRaw(
            item: CborDataItem,
            era: CardanoEra,
            nonEmpty: Boolean,
            decoder: (CborDataItem) -> T,
        ): Pair<CborSet<T>, List<KeepRaw<T>>> {
            val isDijkstra = era >= CardanoEra.DIJKSTRA
            val tag = item.tag
            val hasTag258 =
                if (tag != null) {
                    if (tag.ulongValue != CborSet.SET_TAG.toULong() || tag.tag != null) {
                        throw CborException("Expected CBOR Tag 258 (#6.258) on $era witness list, got tag=$tag")
                    }
                    if (!era.allowSetTag258) {
                        throw CborException("Cardano era $era forbids CBOR Tag 258 (#6.258) on witness list")
                    }
                    true
                } else {
                    if (isDijkstra && era.requireSetTag258) {
                        throw CborException("Cardano era $era requires CBOR Tag 258 (#6.258) on CborSet")
                    }
                    false
                }
            val arr =
                requireArray(
                    item,
                    if (isDijkstra) "$era CborSet" else "$era witness list",
                    allowedTag = CborSet.SET_TAG.toULong(),
                )
            if (nonEmpty && arr.isEmpty()) {
                if (isDijkstra) {
                    throw CborException("Cardano non-empty CborSet (#6.258([+ T])) must not be empty")
                }
                throw CborException("$era witness nonempty_list must not be empty")
            }
            val rawList = ArrayList<KeepRaw<T>>(arr.size)
            val seenKeepRaw = if (isDijkstra && era.rejectDuplicateSetElements) HashSet<KeepRaw<T>>(arr.size) else null
            val dedupValues = LinkedHashSet<T>(arr.size)
            for (elem in arr) {
                val kr = KeepRaw.fromDataItem(elem, era) { decoder(it) }
                if (seenKeepRaw != null && !seenKeepRaw.add(kr)) {
                    throw CborException("Duplicate element in $era CborSet: $kr")
                }
                rawList.add(kr)
                dedupValues.add(kr.value)
            }
            return CborSet.create(dedupValues, hasTag258 = hasTag258) to rawList
        }
    }
}

/**
 * Cardano `auxiliary_data` supporting Shelley raw `metadata`, Allegra `auxiliary_data_array`,
 * and Alonzo through Dijkstra `#6.259` `auxiliary_data_map` (including key `5 : [* plutus_v4_script]` in Dijkstra).
 *
 * @constructor Creates a decoded [CardanoAuxiliaryData] payload.
 * @property metadata Optional transaction metadata [CborMap], or `null` when absent.
 * @property nativeScripts List of auxiliary [CardanoNativeScript] definitions (empty when absent).
 * @property plutusV1ScriptCount Count of Plutus V1 scripts in `auxiliary_data_map` key `2`.
 * @property plutusV2ScriptCount Count of Plutus V2 scripts in `auxiliary_data_map` key `3`.
 * @property plutusV3ScriptCount Count of Plutus V3 scripts in `auxiliary_data_map` key `4` (Conway and later).
 * @property plutusV4ScriptCount Count of Plutus V4 scripts in `auxiliary_data_map` key `5` (Dijkstra only).
 * @property rawNativeScripts Wire-order list of [KeepRaw]-wrapped auxiliary [CardanoNativeScript] definitions (empty when absent).
 */
public class CardanoAuxiliaryData private constructor(
    public val metadata: CborMap?,
    public val nativeScripts: List<CardanoNativeScript>,
    public val plutusV1ScriptCount: Int,
    public val plutusV2ScriptCount: Int,
    public val plutusV3ScriptCount: Int,
    public val plutusV4ScriptCount: Int,
    public val rawNativeScripts: List<KeepRaw<CardanoNativeScript>>,
    @Suppress("UNUSED_PARAMETER")
    trustedMarker: Boolean,
) {
    /**
     * Creates a decoded [CardanoAuxiliaryData] payload.
     *
     * @param metadata Optional transaction metadata [CborMap], or `null` when absent.
     * @param nativeScripts List of auxiliary [CardanoNativeScript] definitions (empty when absent).
     * @param plutusV1ScriptCount Count of Plutus V1 scripts in `auxiliary_data_map` key `2`.
     * @param plutusV2ScriptCount Count of Plutus V2 scripts in `auxiliary_data_map` key `3`.
     * @param plutusV3ScriptCount Count of Plutus V3 scripts in `auxiliary_data_map` key `4`.
     * @param plutusV4ScriptCount Count of Plutus V4 scripts in `auxiliary_data_map` key `5`.
     */
    @JvmOverloads
    public constructor(
        metadata: CborMap?,
        nativeScripts: List<CardanoNativeScript> = emptyList(),
        plutusV1ScriptCount: Int = 0,
        plutusV2ScriptCount: Int = 0,
        plutusV3ScriptCount: Int = 0,
        plutusV4ScriptCount: Int = 0,
    ) : this(
        metadata = metadata,
        nativeScripts = nativeScripts.toList(),
        plutusV1ScriptCount = plutusV1ScriptCount,
        plutusV2ScriptCount = plutusV2ScriptCount,
        plutusV3ScriptCount = plutusV3ScriptCount,
        plutusV4ScriptCount = plutusV4ScriptCount,
        rawNativeScripts = emptyList(),
        trustedMarker = true,
    )

    /**
     * Creates a decoded [CardanoAuxiliaryData] payload including retained [KeepRaw] native script slices.
     *
     * @param metadata Optional transaction metadata [CborMap], or `null` when absent.
     * @param nativeScripts List of auxiliary [CardanoNativeScript] definitions.
     * @param plutusV1ScriptCount Count of Plutus V1 scripts in `auxiliary_data_map` key `2`.
     * @param plutusV2ScriptCount Count of Plutus V2 scripts in `auxiliary_data_map` key `3`.
     * @param plutusV3ScriptCount Count of Plutus V3 scripts in `auxiliary_data_map` key `4`.
     * @param plutusV4ScriptCount Count of Plutus V4 scripts in `auxiliary_data_map` key `5`.
     * @param rawNativeScripts Wire-order list of [KeepRaw]-wrapped auxiliary [CardanoNativeScript] definitions.
     */
    public constructor(
        metadata: CborMap?,
        nativeScripts: List<CardanoNativeScript>,
        plutusV1ScriptCount: Int,
        plutusV2ScriptCount: Int,
        plutusV3ScriptCount: Int,
        plutusV4ScriptCount: Int,
        rawNativeScripts: List<KeepRaw<CardanoNativeScript>>,
    ) : this(
        metadata = metadata,
        nativeScripts = nativeScripts.toList(),
        plutusV1ScriptCount = plutusV1ScriptCount,
        plutusV2ScriptCount = plutusV2ScriptCount,
        plutusV3ScriptCount = plutusV3ScriptCount,
        plutusV4ScriptCount = plutusV4ScriptCount,
        rawNativeScripts = rawNativeScripts.toList(),
        trustedMarker = true,
    )

    /**
     * Compares this auxiliary data payload to [other] by [metadata], [nativeScripts], Plutus script counts, and [rawNativeScripts].
     *
     * @param other Object to compare against.
     * @return `true` if [other] is a [CardanoAuxiliaryData] with equal fields, or `false` otherwise.
     */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CardanoAuxiliaryData) return false
        return metadata == other.metadata &&
            nativeScripts == other.nativeScripts &&
            plutusV1ScriptCount == other.plutusV1ScriptCount &&
            plutusV2ScriptCount == other.plutusV2ScriptCount &&
            plutusV3ScriptCount == other.plutusV3ScriptCount &&
            plutusV4ScriptCount == other.plutusV4ScriptCount &&
            rawNativeScripts == other.rawNativeScripts
    }

    /**
     * Computes a hash code consistent with [equals] over all [CardanoAuxiliaryData] fields.
     *
     * @return Hash code for this [CardanoAuxiliaryData].
     */
    override fun hashCode(): Int {
        var result = metadata?.hashCode() ?: 0
        result = 31 * result + nativeScripts.hashCode()
        result = 31 * result + plutusV1ScriptCount
        result = 31 * result + plutusV2ScriptCount
        result = 31 * result + plutusV3ScriptCount
        result = 31 * result + plutusV4ScriptCount
        result = 31 * result + rawNativeScripts.hashCode()
        return result
    }

    /** Constants and decoding helpers for [CardanoAuxiliaryData]. */
    public companion object {
        /** CBOR Tag `259` (`#6.259`) marking an Alonzo through Dijkstra `auxiliary_data_map`. */
        public const val AUXILIARY_DATA_MAP_TAG: Long = CborTag.EXPLICIT_MAP

        @JvmSynthetic
        internal fun trusted(
            metadata: CborMap?,
            nativeScripts: List<CardanoNativeScript>,
            plutusV1ScriptCount: Int,
            plutusV2ScriptCount: Int,
            plutusV3ScriptCount: Int,
            plutusV4ScriptCount: Int,
            rawNativeScripts: List<KeepRaw<CardanoNativeScript>>,
        ): CardanoAuxiliaryData =
            CardanoAuxiliaryData(
                metadata = metadata,
                nativeScripts = nativeScripts,
                plutusV1ScriptCount = plutusV1ScriptCount,
                plutusV2ScriptCount = plutusV2ScriptCount,
                plutusV3ScriptCount = plutusV3ScriptCount,
                plutusV4ScriptCount = plutusV4ScriptCount,
                rawNativeScripts = rawNativeScripts,
                trustedMarker = true,
            )

        /**
         * Decodes a Shelley `metadata` map, Allegra `auxiliary_data_array`, or Alonzo through Dijkstra
         * `#6.259` `auxiliary_data_map` [CborDataItem] under [era] rules.
         *
         * @param item Parsed CBOR map, 2-element array, or Tag 259 map representing `auxiliary_data`.
         * @param era Target ledger era governing script version keys (defaults to [CardanoEra.DIJKSTRA]).
         * @return Decoded [CardanoAuxiliaryData].
         * @throws CborException If [item] has an unexpected tag, invalid structure, or era-disallowed Plutus script keys.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun fromDataItem(
            item: CborDataItem,
            era: CardanoEra = CardanoEra.DIJKSTRA,
        ): CardanoAuxiliaryData {
            val dupPolicy = era.decoderConfig.duplicateMapKeyPolicy
            val tag = item.tag
            if (tag != null) {
                if (tag.ulongValue != AUXILIARY_DATA_MAP_TAG.toULong() || tag.tag != null) {
                    throw CborException("Unexpected CBOR tag on auxiliary_data: $tag (expected #6.259)")
                }
                if (era < CardanoEra.ALONZO) {
                    throw CborException("auxiliary_data_map (#6.259) requires ALONZO or later era, got $era")
                }
                val map = item as? CborMap ?: throw CborException("auxiliary_data_map (#6.259) must wrap a CBOR map")
                requireNoDuplicateMapKeysDeepForEra(map, era, "auxiliary_data_map")
                for ((k, _) in map.entryPairs) {
                    if (k.tag != null) {
                        throw CborException("Unexpected CBOR tag #${k.tag!!.ulongValue} on auxiliary_data_map key")
                    }
                    CardanoLedgerValidation.validateAstLedgerTagsRecursively(
                        k,
                        "auxiliary_data_map.key",
                        allowSetTag258 = era.allowSetTag258,
                    )
                }
                val meta =
                    map[CborInteger(0)]?.let {
                        val rawMeta = requireMap(it, "auxiliary_data_map.metadata")
                        Cbor.detachRawSlice(rawMeta)
                    }
                val (native, rawNative) =
                    map[CborInteger(1)]?.let { arr ->
                        decodeAuxNativeScripts(arr, era, "auxiliary_data_map.native_scripts")
                    } ?: (emptyList<CardanoNativeScript>() to emptyList())
                val v1 = countByteScripts(map[CborInteger(2)], "auxiliary_data_map.plutus_v1_scripts")
                val v2 = countByteScripts(map[CborInteger(3)], "auxiliary_data_map.plutus_v2_scripts")
                val v3 =
                    map[CborInteger(4)]?.let {
                        if (era < CardanoEra.CONWAY) throw CborException("auxiliary_data_map key 4 (Plutus V3) requires CONWAY+")
                        countByteScripts(it, "auxiliary_data_map.plutus_v3_scripts")
                    } ?: 0
                val v4 =
                    map[CborInteger(5)]?.let {
                        if (era < CardanoEra.DIJKSTRA) throw CborException("auxiliary_data_map key 5 (Plutus V4) requires DIJKSTRA")
                        countByteScripts(it, "auxiliary_data_map.plutus_v4_scripts")
                    } ?: 0
                return trusted(meta, native, v1, v2, v3, v4, rawNative)
            }
            return when (item) {
                is CborMap -> {
                    requireNoDuplicateMapKeysDeepForEra(item, era, "auxiliary_data.metadata")
                    trusted(Cbor.detachRawSlice(item), emptyList(), 0, 0, 0, 0, emptyList())
                }
                is CborArray -> {
                    if (era < CardanoEra.ALLEGRA) {
                        throw CborException("auxiliary_data_array requires ALLEGRA or later era, got $era")
                    }
                    val arr = requireArray(item, "auxiliary_data_array", minSize = 2, maxSize = 2)
                    requireNoDuplicateMapKeysDeepForEra(arr, era, "auxiliary_data_array")
                    val meta =
                        if (isCborNull(arr[0])) {
                            null
                        } else {
                            val rawMeta = requireMap(arr[0], "auxiliary_data_array[0]")
                            Cbor.detachRawSlice(rawMeta)
                        }
                    val (native, rawNative) = decodeAuxNativeScripts(arr[1], era, "auxiliary_data_array[1]")
                    trusted(meta, native, 0, 0, 0, 0, rawNative)
                }
                else -> throw CborException("Invalid auxiliary_data CBOR type: ${item.majorType}")
            }
        }

        private fun decodeAuxNativeScripts(
            arrItem: CborDataItem,
            era: CardanoEra,
            context: String,
        ): Pair<List<CardanoNativeScript>, List<KeepRaw<CardanoNativeScript>>> {
            val arr = requireArray(arrItem, context)
            if (arr.isEmpty()) return emptyList<CardanoNativeScript>() to emptyList()
            val scripts = ArrayList<CardanoNativeScript>(arr.size)
            val rawScripts = ArrayList<KeepRaw<CardanoNativeScript>>(arr.size)
            for (elem in arr) {
                val kr = KeepRaw.fromDataItem(elem, era) { CardanoNativeScript.fromDataItem(it, era) }
                scripts.add(kr.value)
                rawScripts.add(kr)
            }
            return scripts to rawScripts
        }

        private fun countByteScripts(
            item: CborDataItem?,
            context: String,
        ): Int {
            if (item == null) return 0
            val arr = requireArray(item, context)
            for (elem in arr) {
                if (elem.tag != null) {
                    throw CborException("Unexpected CBOR tag #${elem.tag!!.ulongValue} on $context")
                }
                CardanoStreamDecoders.requireByteStringLength(elem, context, expectedSize = null)
            }
            return arr.size
        }
    }
}

/**
 * Dijkstra `sub_transaction_body` CDDL map model enforcing that top-level-only fields
 * (`2` fee, `13/16/17` collateral, `23` nested `sub_transactions`, `27` `starting_account_balance_intervals`)
 * are absent while supporting `guards`, `required_top_level_guards`, `direct_deposits`, and `account_balance_intervals`.
 *
 * @property inputs Set of transaction inputs spent by this sub-transaction (key `0`; may be empty).
 * @property outputs Ordered list of outputs produced by this sub-transaction (key `1`).
 * @property ttl Optional upper validity slot bound (key `3`; use [ttlU64] for unsigned 64-bit access).
 * @property validityIntervalStart Optional lower validity slot bound (key `8`; use [validityIntervalStartU64] for unsigned 64-bit access).
 * @property guards Optional set of required guard credentials (key `14`).
 * @property networkId Optional network identifier (`0` testnet or `1` mainnet, key `15`), or `null` when absent.
 * @property referenceInputs Optional non-empty set of reference UTxO inputs (key `18`).
 * @property currentTreasuryValue Optional current treasury value in lovelace (key `21`; see [currentTreasuryValueU64]).
 * @property treasuryDonation Optional positive treasury donation in lovelace (key `22`; see [treasuryDonationU64]).
 * @property governanceThreshold Optional `update_committee` governance quorum [UnitInterval] extracted from `proposal[2][4]` under key `20`, when present.
 * @property mint Optional typed [CardanoMint] multi-asset mint/burn map decoded from key `9`, or `null` when absent.
 * @property proposalProcedures Ordered list of typed [CardanoProposalProcedure] entries decoded from key `20` (empty when absent).
 * @property requiredTopLevelGuards Optional map of required top-level guard credentials to optional [PlutusData] (key `24`).
 * @property directDeposits Optional map of lowercase hex reward accounts to lovelace deposit amounts (key `25`).
 * @property accountBalanceIntervals Optional map of lowercase hex reward accounts to ending [AccountBalanceInterval] constraints (key `26`).
 */
public class DijkstraSubTxBody private constructor(
    public val inputs: CborSet<CardanoTxInput>,
    public val outputs: List<CardanoTxOutput>,
    public val ttl: Long?,
    public val validityIntervalStart: Long?,
    private val scriptDataHashBytes: ByteArray?,
    public val guards: CborSet<CardanoCredential>?,
    public val networkId: Int?,
    public val referenceInputs: CborSet<CardanoTxInput>?,
    public val currentTreasuryValue: BigInteger?,
    public val treasuryDonation: BigInteger?,
    public val governanceThreshold: UnitInterval?,
    public val mint: CardanoMint?,
    public val proposalProcedures: List<CardanoProposalProcedure>,
    public val requiredTopLevelGuards: Map<CardanoCredential, PlutusData?>?,
    public val directDeposits: Map<String, BigInteger>?,
    public val accountBalanceIntervals: Map<String, AccountBalanceInterval>?,
    /** Unmodifiable view of all integer-keyed CBOR entries present in the `sub_transaction_body` map. */
    public val rawFields: Map<Long, CborDataItem>,
    @Suppress("UNUSED_PARAMETER")
    trustedMarker: Boolean,
) {
    /**
     * Creates a [DijkstraSubTxBody], defensively copying `scriptDataHash` and wrapping `rawFields` in an unmodifiable map.
     *
     * @param inputs Sub-transaction inputs (key `0`).
     * @param outputs Sub-transaction outputs (key `1`).
     * @param ttl Optional time-to-live slot (key `3`).
     * @param validityIntervalStart Optional validity interval start slot (key `8`).
     * @param scriptDataHash Optional 32-byte script data integrity hash (key `11`, defensively copied).
     * @param guards Optional guard credential set (key `14`).
     * @param networkId Optional network ID (`0` or `1`, key `15`).
     * @param referenceInputs Optional reference input set (key `18`).
     * @param currentTreasuryValue Optional current treasury value in lovelace (`0` through `2^64 - 1`, key `21`).
     * @param treasuryDonation Optional positive treasury donation in lovelace (`1` through `2^64 - 1`, key `22`).
     * @param governanceThreshold Optional governance proposal [UnitInterval] threshold.
     * @param requiredTopLevelGuards Optional required top-level guards map (key `24`).
     * @param directDeposits Optional direct deposits map (key `25`).
     * @param accountBalanceIntervals Optional ending account balance intervals map (key `26`).
     * @param rawFields Integer-keyed raw CBOR entries from the `sub_transaction_body` map (defaults to empty).
     * @throws CborException If `networkId` is outside `0..1`, or any coin value is outside its valid unsigned 64-bit range.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public constructor(
        inputs: CborSet<CardanoTxInput>,
        outputs: List<CardanoTxOutput>,
        ttl: Long? = null,
        validityIntervalStart: Long? = null,
        scriptDataHash: ByteArray? = null,
        guards: CborSet<CardanoCredential>? = null,
        networkId: Int? = null,
        referenceInputs: CborSet<CardanoTxInput>? = null,
        currentTreasuryValue: BigInteger? = null,
        treasuryDonation: BigInteger? = null,
        governanceThreshold: UnitInterval? = null,
        requiredTopLevelGuards: Map<CardanoCredential, PlutusData?>? = null,
        directDeposits: Map<String, BigInteger>? = null,
        accountBalanceIntervals: Map<String, AccountBalanceInterval>? = null,
        rawFields: Map<Long, CborDataItem> = emptyMap(),
    ) : this(
        inputs = inputs,
        outputs = outputs,
        ttl = ttl,
        validityIntervalStart = validityIntervalStart,
        scriptDataHashBytes = scriptDataHash?.copyOf(),
        guards = guards,
        networkId =
            networkId?.also {
                if (it != 0 && it != 1) {
                    throw CborException("DijkstraSubTxBody.networkId expected 0 or 1, got $it")
                }
            },
        referenceInputs = referenceInputs,
        currentTreasuryValue =
            currentTreasuryValue?.also {
                validateUint64BigInt(it, "DijkstraSubTxBody.currentTreasuryValue")
            },
        treasuryDonation =
            treasuryDonation?.also {
                validatePositiveCoinBigInt(it, "DijkstraSubTxBody.treasuryDonation")
            },
        governanceThreshold = governanceThreshold,
        mint = null,
        proposalProcedures = emptyList(),
        requiredTopLevelGuards = requiredTopLevelGuards,
        directDeposits = validateDirectDepositsMap(directDeposits, "DijkstraSubTxBody.directDeposits"),
        accountBalanceIntervals = accountBalanceIntervals,
        rawFields = if (rawFields.isEmpty()) emptyMap() else Collections.unmodifiableMap(LinkedHashMap(rawFields)),
        trustedMarker = true,
    )

    /**
     * Creates a [DijkstraSubTxBody] including typed `mint` and `proposalProcedures`.
     *
     * @param inputs Sub-transaction inputs (key `0`).
     * @param outputs Sub-transaction outputs (key `1`).
     * @param ttl Optional time-to-live slot (key `3`).
     * @param validityIntervalStart Optional validity interval start slot (key `8`).
     * @param scriptDataHash Optional 32-byte script data integrity hash (key `11`, defensively copied).
     * @param guards Optional guard credential set (key `14`).
     * @param networkId Optional network ID (`0` or `1`, key `15`).
     * @param referenceInputs Optional reference input set (key `18`).
     * @param currentTreasuryValue Optional current treasury value in lovelace (key `21`).
     * @param treasuryDonation Optional positive treasury donation in lovelace (key `22`).
     * @param governanceThreshold Optional governance proposal [UnitInterval] threshold.
     * @param mint Optional typed [CardanoMint] multi-asset mint/burn map (key `9`).
     * @param proposalProcedures Ordered list of typed [CardanoProposalProcedure] entries (key `20`).
     * @param requiredTopLevelGuards Optional required top-level guards map (key `24`).
     * @param directDeposits Optional direct deposits map (key `25`).
     * @param accountBalanceIntervals Optional ending account balance intervals map (key `26`).
     * @param rawFields Integer-keyed raw CBOR entries from the `sub_transaction_body` map.
     * @throws CborException If `networkId` is outside `0..1`, or any coin value is outside its valid unsigned 64-bit range.
     */
    @Throws(CborException::class)
    public constructor(
        inputs: CborSet<CardanoTxInput>,
        outputs: List<CardanoTxOutput>,
        ttl: Long?,
        validityIntervalStart: Long?,
        scriptDataHash: ByteArray?,
        guards: CborSet<CardanoCredential>?,
        networkId: Int?,
        referenceInputs: CborSet<CardanoTxInput>?,
        currentTreasuryValue: BigInteger?,
        treasuryDonation: BigInteger?,
        governanceThreshold: UnitInterval?,
        mint: CardanoMint?,
        proposalProcedures: List<CardanoProposalProcedure>,
        requiredTopLevelGuards: Map<CardanoCredential, PlutusData?>?,
        directDeposits: Map<String, BigInteger>?,
        accountBalanceIntervals: Map<String, AccountBalanceInterval>?,
        rawFields: Map<Long, CborDataItem>,
    ) : this(
        inputs = inputs,
        outputs = outputs,
        ttl = ttl,
        validityIntervalStart = validityIntervalStart,
        scriptDataHashBytes = scriptDataHash?.copyOf(),
        guards = guards,
        networkId =
            networkId?.also {
                if (it != 0 && it != 1) {
                    throw CborException("DijkstraSubTxBody.networkId expected 0 or 1, got $it")
                }
            },
        referenceInputs = referenceInputs,
        currentTreasuryValue =
            currentTreasuryValue?.also {
                validateUint64BigInt(it, "DijkstraSubTxBody.currentTreasuryValue")
            },
        treasuryDonation =
            treasuryDonation?.also {
                validatePositiveCoinBigInt(it, "DijkstraSubTxBody.treasuryDonation")
            },
        governanceThreshold = governanceThreshold ?: proposalProcedures.firstNotNullOfOrNull { it.committeeThreshold },
        mint = mint,
        proposalProcedures = proposalProcedures.toList(),
        requiredTopLevelGuards = requiredTopLevelGuards,
        directDeposits = validateDirectDepositsMap(directDeposits, "DijkstraSubTxBody.directDeposits"),
        accountBalanceIntervals = accountBalanceIntervals,
        rawFields = if (rawFields.isEmpty()) emptyMap() else Collections.unmodifiableMap(LinkedHashMap(rawFields)),
        trustedMarker = true,
    )

    /** Lossless unsigned 64-bit [BigInteger] view of [ttl] spanning `0` through `2^64 - 1`, or `null` when [ttl] is absent. */
    public val ttlValue: BigInteger?
        get() = ttlU64?.let { ulongToBigInteger(it) }

    /** Unsigned 64-bit view of [ttl] spanning `0` through `2^64 - 1`, or `null` when [ttl] is absent. */
    @get:JvmName("getTtlU64")
    public val ttlU64: ULong?
        get() = ttl?.toULong()

    /**
     * Lossless unsigned 64-bit [BigInteger] view of [validityIntervalStart] spanning `0` through `2^64 - 1`,
     * or `null` when absent.
     */
    public val validityIntervalStartValue: BigInteger?
        get() = validityIntervalStartU64?.let { ulongToBigInteger(it) }

    /**
     * Unsigned 64-bit view of [validityIntervalStart] spanning `0` through `2^64 - 1`, or `null` when absent.
     */
    @get:JvmName("getValidityIntervalStartU64")
    public val validityIntervalStartU64: ULong?
        get() = validityIntervalStart?.toULong()

    /**
     * Unsigned 64-bit view of [currentTreasuryValue] spanning `0` through `2^64 - 1`, or `null` when absent.
     *
     * Converts [currentTreasuryValue] via its low 64 bits (`toLong().toULong()`) for CBOR `uint64` coin values.
     */
    @get:JvmName("getCurrentTreasuryValueU64")
    public val currentTreasuryValueU64: ULong?
        get() = currentTreasuryValue?.toLong()?.toULong()

    /**
     * Unsigned 64-bit view of [treasuryDonation] spanning `1` through `2^64 - 1`, or `null` when absent.
     *
     * Converts [treasuryDonation] via its low 64 bits (`toLong().toULong()`) for CBOR `positive_coin` values.
     */
    @get:JvmName("getTreasuryDonationU64")
    public val treasuryDonationU64: ULong?
        get() = treasuryDonation?.toLong()?.toULong()

    /**
     * Returns [ttl] as a non-negative signed [Long] when present and within `0..Long.MAX_VALUE`, or `null` when absent.
     *
     * @return Exact non-negative `Long` TTL slot, or `null`.
     * @throws CborException If [ttl] exceeds `Long.MAX_VALUE`.
     */
    @Throws(CborException::class)
    public fun ttlExactLong(): Long? = ttlValue?.let { uint64ExactLong(it, "DijkstraSubTxBody.ttl") }

    /**
     * Returns [validityIntervalStart] as a non-negative signed [Long] when present and within `0..Long.MAX_VALUE`,
     * or `null` when absent.
     *
     * @return Exact non-negative `Long` validity interval start slot, or `null`.
     * @throws CborException If [validityIntervalStart] exceeds `Long.MAX_VALUE`.
     */
    @Throws(CborException::class)
    public fun validityIntervalStartExactLong(): Long? =
        validityIntervalStartValue?.let { uint64ExactLong(it, "DijkstraSubTxBody.validityIntervalStart") }

    /**
     * Returns [currentTreasuryValue] as a signed [Long] when present and within `0..Long.MAX_VALUE`, or `null` when absent.
     *
     * @return Exact non-negative `Long` current treasury value in lovelace, or `null`.
     * @throws CborException If [currentTreasuryValue] exceeds `Long.MAX_VALUE`.
     */
    @Throws(CborException::class)
    public fun currentTreasuryValueExactLong(): Long? =
        currentTreasuryValue?.let { uint64ExactLong(it, "DijkstraSubTxBody.currentTreasuryValue") }

    /**
     * Returns [treasuryDonation] as a positive signed [Long] when present and within `1..Long.MAX_VALUE`,
     * or `null` when absent.
     *
     * @return Exact positive `Long` treasury donation in lovelace, or `null`.
     * @throws CborException If [treasuryDonation] exceeds `Long.MAX_VALUE`.
     */
    @Throws(CborException::class)
    public fun treasuryDonationExactLong(): Long? =
        treasuryDonation?.let { uint64ExactLong(it, "DijkstraSubTxBody.treasuryDonation") }

    /**
     * Returns a defensive copy of the 32-byte `script_data_hash` (key `11`), or `null` when absent.
     *
     * @return Fresh copy of the script data hash bytes, or `null`.
     */
    public fun scriptDataHash(): ByteArray? = scriptDataHashBytes?.copyOf()

    /**
     * Compares this sub-transaction body to [other] across all modeled fields, [scriptDataHash] bytes, and [rawFields].
     *
     * @param other Object to compare against.
     * @return `true` if [other] is a [DijkstraSubTxBody] with equal fields and script data hash bytes, or `false` otherwise.
     */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DijkstraSubTxBody) return false
        val scriptHashMatches =
            when {
                scriptDataHashBytes == null && other.scriptDataHashBytes == null -> true
                scriptDataHashBytes != null && other.scriptDataHashBytes != null ->
                    scriptDataHashBytes.contentEquals(other.scriptDataHashBytes)
                else -> false
            }
        return inputs == other.inputs &&
            outputs == other.outputs &&
            ttl == other.ttl &&
            validityIntervalStart == other.validityIntervalStart &&
            scriptHashMatches &&
            guards == other.guards &&
            networkId == other.networkId &&
            referenceInputs == other.referenceInputs &&
            currentTreasuryValue == other.currentTreasuryValue &&
            treasuryDonation == other.treasuryDonation &&
            governanceThreshold == other.governanceThreshold &&
            mint == other.mint &&
            proposalProcedures == other.proposalProcedures &&
            requiredTopLevelGuards == other.requiredTopLevelGuards &&
            directDeposits == other.directDeposits &&
            accountBalanceIntervals == other.accountBalanceIntervals &&
            rawFields == other.rawFields
    }

    /**
     * Computes a hash code consistent with [equals] over all [DijkstraSubTxBody] fields, script data hash bytes, and [rawFields].
     *
     * @return Hash code for this [DijkstraSubTxBody].
     */
    override fun hashCode(): Int {
        var result = inputs.hashCode()
        result = 31 * result + outputs.hashCode()
        result = 31 * result + (ttl?.hashCode() ?: 0)
        result = 31 * result + (validityIntervalStart?.hashCode() ?: 0)
        result = 31 * result + (scriptDataHashBytes?.contentHashCode() ?: 0)
        result = 31 * result + (guards?.hashCode() ?: 0)
        result = 31 * result + (networkId ?: 0)
        result = 31 * result + (referenceInputs?.hashCode() ?: 0)
        result = 31 * result + (currentTreasuryValue?.hashCode() ?: 0)
        result = 31 * result + (treasuryDonation?.hashCode() ?: 0)
        result = 31 * result + (governanceThreshold?.hashCode() ?: 0)
        result = 31 * result + (mint?.hashCode() ?: 0)
        result = 31 * result + proposalProcedures.hashCode()
        result = 31 * result + (requiredTopLevelGuards?.hashCode() ?: 0)
        result = 31 * result + (directDeposits?.hashCode() ?: 0)
        result = 31 * result + (accountBalanceIntervals?.hashCode() ?: 0)
        result = 31 * result + rawFields.hashCode()
        return result
    }

    /** Factory and decoding helpers for [DijkstraSubTxBody]. */
    public companion object {
        private val FORBIDDEN_TOP_LEVEL_KEYS = setOf(2L, 13L, 16L, 17L, 23L, 27L)

        @JvmSynthetic
        internal fun isForbiddenTopLevelKey(key: Long): Boolean =
            key == 2L || key == 13L || key == 16L || key == 17L || key == 23L || key == 27L

        @JvmSynthetic
        internal fun trusted(
            inputs: CborSet<CardanoTxInput>,
            outputs: List<CardanoTxOutput>,
            ttl: Long?,
            validityIntervalStart: Long?,
            scriptDataHashBytes: ByteArray?,
            guards: CborSet<CardanoCredential>?,
            networkId: Int?,
            referenceInputs: CborSet<CardanoTxInput>?,
            currentTreasuryValue: BigInteger?,
            treasuryDonation: BigInteger?,
            governanceThreshold: UnitInterval?,
            requiredTopLevelGuards: Map<CardanoCredential, PlutusData?>?,
            directDeposits: Map<String, BigInteger>?,
            accountBalanceIntervals: Map<String, AccountBalanceInterval>?,
            rawFields: Map<Long, CborDataItem>,
            mint: CardanoMint? = null,
            proposalProcedures: List<CardanoProposalProcedure> = emptyList(),
        ): DijkstraSubTxBody =
            DijkstraSubTxBody(
                inputs = inputs,
                outputs = outputs,
                ttl = ttl,
                validityIntervalStart = validityIntervalStart,
                scriptDataHashBytes = scriptDataHashBytes,
                guards = guards,
                networkId = networkId,
                referenceInputs = referenceInputs,
                currentTreasuryValue = currentTreasuryValue,
                treasuryDonation = treasuryDonation,
                governanceThreshold = governanceThreshold,
                mint = mint,
                proposalProcedures = proposalProcedures,
                requiredTopLevelGuards = requiredTopLevelGuards,
                directDeposits = directDeposits,
                accountBalanceIntervals = accountBalanceIntervals,
                rawFields = rawFields,
                trustedMarker = true,
            )

        /**
         * Decodes a Dijkstra `sub_transaction_body` CBOR map into a [DijkstraSubTxBody].
         *
         * Rejects top-level-only transaction body keys (`2`, `13`, `16`, `17`, `23`, `27`).
         *
         * @param item Parsed CBOR map representing `sub_transaction_body`.
         * @return Decoded [DijkstraSubTxBody].
         * @throws CborException If [item] is not a CBOR map, contains forbidden top-level keys,
         * is missing required keys `0` or `1`, or has invalid field encodings.
         */
        @JvmStatic
        @Throws(CborException::class)
        public fun fromDataItem(item: CborDataItem): DijkstraSubTxBody {
            val era = CardanoEra.DIJKSTRA
            val dupPolicy = era.decoderConfig.duplicateMapKeyPolicy
            val map = requireMap(item, "Dijkstra sub_transaction_body")
            requireNoDuplicateMapEntriesForEra(map, era, "sub_transaction_body")
            for ((k, v) in map.entryPairs) {
                if (k.tag != null) {
                    throw CborException("Unexpected CBOR tag #${k.tag!!.ulongValue} on sub_transaction_body key")
                }
                requireNoDuplicateMapKeysDeepForEra(k, era, "sub_transaction_body.key")
                CardanoLedgerValidation.validateAstLedgerTagsRecursively(
                    k,
                    "Dijkstra sub_transaction_body.key",
                    allowSetTag258 = true,
                )
                val isKnownPositiveKey =
                    k is CborInteger &&
                        k.majorType == CborMajorType.POSITIVE_INTEGER &&
                        k.ulongValue <= 26uL
                val isKey24 = isKnownPositiveKey && k.ulongValue == 24uL
                val isPlutusBearingField =
                    isKnownPositiveKey &&
                        (k.ulongValue == 1uL || k.ulongValue == 24uL)
                if (!isPlutusBearingField) {
                    requireNoDuplicateMapKeysDeepForEra(v, era, "sub_transaction_body[$k]")
                }
                if (!isKey24 && isKnownPositiveKey) {
                    CardanoLedgerValidation.validateAstLedgerTagsRecursively(
                        v,
                        "Dijkstra sub_transaction_body",
                        allowSetTag258 = true,
                    )
                }
            }
            for (forbiddenKey in FORBIDDEN_TOP_LEVEL_KEYS) {
                if (map.containsKey(CborInteger(forbiddenKey))) {
                    throw CborException("Dijkstra sub_transaction_body forbids top-level key $forbiddenKey")
                }
            }
            val inputsItem = map[CborInteger(0)] ?: throw CborException("sub_transaction_body missing required key 0 (inputs)")
            val outputsItem = map[CborInteger(1)] ?: throw CborException("sub_transaction_body missing required key 1 (outputs)")

            val inputs = CborSet.fromDataItem(inputsItem, era, nonEmpty = false) { CardanoTxInput.fromDataItem(it) }
            val outputs = requireArray(outputsItem, "sub_transaction_body.outputs").map { CardanoTxOutput.fromDataItem(it, era) }
            val ttl = map[CborInteger(3)]?.let { requireUint(it, "sub_transaction_body.ttl") }
            map[CborInteger(5)]?.let {
                CardanoLedgerValidation.validateWithdrawalsFromItem(it, dupPolicy, "sub_transaction_body.withdrawals")
            }
            val validityStart = map[CborInteger(8)]?.let { requireUint(it, "sub_transaction_body.validity_interval_start") }
            val mint = map[CborInteger(9)]?.let { CardanoMint.fromDataItem(it, era) }
            val scriptDataHash = map[CborInteger(11)]?.let { requireBytes(it, "sub_transaction_body.script_data_hash", 32) }
            val guards = map[CborInteger(14)]?.let { decodeDijkstraGuards(it, era).first }
            val networkId =
                map[CborInteger(15)]?.let {
                    requireBoundedInt(it, 0, 1, "sub_transaction_body.network_id")
                }
            val refInputs =
                map[CborInteger(18)]?.let {
                    CborSet.fromDataItem(it, era, nonEmpty = true) { elem -> CardanoTxInput.fromDataItem(elem) }
                }
            map[CborInteger(19)]?.let {
                CardanoLedgerValidation.validateVotingProceduresFromItem(it, dupPolicy, "sub_transaction_body.voting_procedures")
            }
            val proposalProcedures =
                map[CborInteger(20)]?.let {
                    CardanoLedgerValidation.decodeProposalProceduresListFromItem(it, era, "sub_transaction_body.proposal_procedures")
                } ?: emptyList()
            val govThreshold = proposalProcedures.firstNotNullOfOrNull { it.committeeThreshold }
            val currentTreasury = map[CborInteger(21)]?.let { requireCoinBigInt(it, "sub_transaction_body.current_treasury_value") }
            val treasuryDonation = map[CborInteger(22)]?.let { requirePositiveCoinBigInt(it, "sub_transaction_body.treasury_donation") }
            val reqTopGuards = map[CborInteger(24)]?.let { decodeRequiredTopLevelGuards(it, era) }
            val directDeposits = map[CborInteger(25)]?.let { decodeDirectDeposits(it) }
            val balanceIntervals = map[CborInteger(26)]?.let { decodeAccountBalanceIntervals(it, "sub_transaction_body.account_balance_intervals") }

            return DijkstraSubTxBody(
                inputs = inputs,
                outputs = outputs,
                ttl = ttl,
                validityIntervalStart = validityStart,
                scriptDataHashBytes = scriptDataHash,
                guards = guards,
                networkId = networkId,
                referenceInputs = refInputs,
                currentTreasuryValue = currentTreasury,
                treasuryDonation = treasuryDonation,
                governanceThreshold = govThreshold,
                mint = mint,
                proposalProcedures = proposalProcedures,
                requiredTopLevelGuards = reqTopGuards,
                directDeposits = directDeposits,
                accountBalanceIntervals = balanceIntervals,
                rawFields = extractRawFields(map, era, plutusBodyFields = true),
                trustedMarker = true,
            )
        }
    }
}

/**
 * Dijkstra `sub_transaction = [sub_transaction_body, transaction_witness_set, auxiliary_data / nil]`.
 *
 * @constructor Creates a decoded Dijkstra sub-transaction retaining exact wire slices for [body] and [auxiliaryData].
 * @property body Decoded [DijkstraSubTxBody] wrapped in [KeepRaw] to preserve its exact wire bytes.
 * @property witnessSet Decoded Dijkstra [CardanoWitnessSet].
 * @property auxiliaryData Optional auxiliary data wrapped in [KeepRaw], or `null` when `nil`.
 */
public class DijkstraSubTransaction(
    public val body: KeepRaw<DijkstraSubTxBody>,
    public val witnessSet: CardanoWitnessSet,
    public val auxiliaryData: KeepRaw<CardanoAuxiliaryData>?,
) {
    /**
     * Compares this sub-transaction to [other] by [body], [witnessSet], and [auxiliaryData].
     *
     * @param other Object to compare against.
     * @return `true` if [other] is a [DijkstraSubTransaction] with equal fields, or `false` otherwise.
     */
    override fun equals(other: Any?): Boolean =
        this === other ||
            (
                other is DijkstraSubTransaction &&
                    body == other.body &&
                    witnessSet == other.witnessSet &&
                    auxiliaryData == other.auxiliaryData
            )

    /**
     * Computes a hash code consistent with [equals] from [body], [witnessSet], and [auxiliaryData].
     *
     * @return Hash code for this [DijkstraSubTransaction].
     */
    override fun hashCode(): Int {
        var result = body.hashCode()
        result = 31 * result + witnessSet.hashCode()
        result = 31 * result + (auxiliaryData?.hashCode() ?: 0)
        return result
    }

    /** Factory and decoding helpers for [DijkstraSubTransaction]. */
    public companion object {
        /**
         * Decodes a 3-element Dijkstra `sub_transaction` CBOR array.
         *
         * @param item Parsed 3-element CBOR array `[sub_transaction_body, transaction_witness_set, auxiliary_data / nil]`.
         * @return Decoded [DijkstraSubTransaction].
         * @throws CborException If [item] does not match the 3-element `sub_transaction` layout or fails nested validation.
         */
        @JvmStatic
        @Throws(CborException::class)
        public fun fromDataItem(item: CborDataItem): DijkstraSubTransaction {
            val arr = requireArray(item, "DijkstraSubTransaction", minSize = 3, maxSize = 3)
            val era = CardanoEra.DIJKSTRA
            val bodyKeepRaw = KeepRaw.fromDataItem(arr[0], era) { DijkstraSubTxBody.fromDataItem(it) }
            val wits = CardanoWitnessSet.fromDataItem(arr[1], era)
            val aux =
                if (isCborNull(arr[2])) {
                    null
                } else {
                    KeepRaw.fromDataItem(arr[2], era) { CardanoAuxiliaryData.fromDataItem(it, era) }
                }
            return DijkstraSubTransaction(bodyKeepRaw, wits, aux)
        }
    }
}

/**
 * Dijkstra `leios_certificate` pairing a signers bitfield (`0` through `8192` bytes) with a 48-byte signature.
 *
 * @constructor Creates a [LeiosCertificate], defensively copying both byte arrays and validating size bounds.
 * @param signersBitfield Signers bitfield byte array of length `0` through [MAX_SIGNERS_BYTES] (`8192`, defensively copied).
 * @param signature Aggregate signature byte array of exact length [SIGNATURE_BYTES] (`48`, defensively copied).
 * @throws CborException If `signersBitfield.size > MAX_SIGNERS_BYTES` or `signature.size != SIGNATURE_BYTES`.
 */
public class LeiosCertificate
    @Throws(CborException::class)
    constructor(
        signersBitfield: ByteArray,
        signature: ByteArray,
    ) {
        private val signersBytes = signersBitfield.copyOf()
        private val signatureBytes = signature.copyOf()

        init {
            if (signersBytes.size > MAX_SIGNERS_BYTES) {
                throw CborException("LeiosCertificate.signers exceeds $MAX_SIGNERS_BYTES bytes: ${signersBytes.size}")
            }
            checkHashSize(signatureBytes, SIGNATURE_BYTES, "LeiosCertificate.signature")
        }

        /**
         * Returns a defensive copy of the signers bitfield bytes.
         *
         * @return Fresh copy of the signers bitfield bytes.
         */
        public fun signersBitfield(): ByteArray = signersBytes.copyOf()

        /**
         * Returns a defensive copy of the 48-byte aggregate signature.
         *
         * @return Fresh copy of the 48-byte signature bytes.
         */
        public fun signature(): ByteArray = signatureBytes.copyOf()

        /**
         * Converts this certificate into its canonical 2-element CBOR array `[signers, signature]`.
         *
         * @return 2-element CBOR array representing `leios_certificate`.
         */
        public fun toDataItem(): CborArray =
            CborArray(
                mutableListOf(
                    CborByteString(LongByteBuffer.wrap(signersBytes.copyOf())),
                    CborByteString(LongByteBuffer.wrap(signatureBytes.copyOf())),
                ),
            )

        /**
         * Compares this Leios certificate to [other] by [signersBitfield] and [signature] byte contents.
         *
         * @param other Object to compare against.
         * @return `true` if [other] is a [LeiosCertificate] with identical bitfield and signature bytes, or `false` otherwise.
         */
        override fun equals(other: Any?): Boolean =
            this === other ||
                (
                    other is LeiosCertificate &&
                        signersBytes.contentEquals(other.signersBytes) &&
                        signatureBytes.contentEquals(other.signatureBytes)
                )

        /**
         * Computes a hash code consistent with [equals] over the signers bitfield and aggregate signature bytes.
         *
         * @return Hash code for this [LeiosCertificate].
         */
        override fun hashCode(): Int = 31 * signersBytes.contentHashCode() + signatureBytes.contentHashCode()

        /** Size constants and decoding helpers for [LeiosCertificate]. */
        public companion object {
            /** Maximum permitted byte length (`8192`) for the signers bitfield in `leios_certificate`. */
            public const val MAX_SIGNERS_BYTES: Int = 8192

            /** Required byte length (`48`) for the aggregate signature in `leios_certificate`. */
            public const val SIGNATURE_BYTES: Int = 48

            /**
             * Decodes a 2-element `[signers, signature]` CBOR array into a [LeiosCertificate].
             *
             * @param item Parsed 2-element CBOR array representing `leios_certificate`.
             * @return Decoded [LeiosCertificate].
             * @throws CborException If [item] is not a 2-element array or either byte string violates length limits.
             */
            @JvmStatic
            @Throws(CborException::class)
            public fun fromDataItem(item: CborDataItem): LeiosCertificate {
                val arr = requireArray(item, "LeiosCertificate", minSize = 2, maxSize = 2)
                val signers = requireBytes(arr[0], "LeiosCertificate.signers")
                if (signers.size > MAX_SIGNERS_BYTES) {
                    throw CborException("LeiosCertificate.signers expected 0..$MAX_SIGNERS_BYTES bytes, got ${signers.size}")
                }
                val sig = requireBytes(arr[1], "LeiosCertificate.signature", expectedSize = SIGNATURE_BYTES)
                return LeiosCertificate(signers, sig)
            }
        }
    }

/**
 * Dijkstra top-level transaction supporting both `block_transaction` and `mempool_transaction` wire layouts.
 *
 * Supported `dijkstra.cddl` wire encodings:
 * - `block_transaction = [transaction_body, transaction_witness_set, auxiliary_data / nil, bool]`
 *   (trailing `is_valid` boolean at index 3, set by the block producer; may be `true` or `false`).
 * - `mempool_transaction`: `[transaction_body, transaction_witness_set, auxiliary_data / nil]` or
 *   `[transaction_body, transaction_witness_set, true, auxiliary_data / nil]`
 *   (3-element preferred encoding without `is_valid`, or legacy 4-element encoding where `is_valid` must be `true`).
 *
 * @constructor Creates a decoded Dijkstra top-level transaction.
 * @property body Decoded [CardanoTxBody] wrapped in [KeepRaw] to preserve its exact wire bytes.
 * @property witnessSet Decoded Dijkstra [CardanoWitnessSet].
 * @property auxiliaryData Optional auxiliary data wrapped in [KeepRaw], or `null` when `nil`.
 * @property isValid Phase-2 script validation flag (always `true` for mempool transactions).
 */
public class DijkstraTransaction(
    public val body: KeepRaw<CardanoTxBody>,
    public val witnessSet: CardanoWitnessSet,
    public val auxiliaryData: KeepRaw<CardanoAuxiliaryData>?,
    public val isValid: Boolean,
) {
    /**
     * Converts this Dijkstra transaction into the era-unified [CardanoTransaction] representation with
     * [CardanoEra.DIJKSTRA].
     *
     * @return Equivalent [CardanoTransaction] sharing the same [KeepRaw] wire slices.
     */
    public fun toCardanoTransaction(): CardanoTransaction =
        CardanoTransaction(
            era = CardanoEra.DIJKSTRA,
            body = body,
            witnessSet = witnessSet,
            auxiliaryData = auxiliaryData,
            isValid = isValid,
        )

    /**
     * Compares this Dijkstra transaction to [other] by [body], [witnessSet], [auxiliaryData], and [isValid].
     *
     * @param other Object to compare against.
     * @return `true` if [other] is a [DijkstraTransaction] with equal fields, or `false` otherwise.
     */
    override fun equals(other: Any?): Boolean =
        this === other ||
            (
                other is DijkstraTransaction &&
                    body == other.body &&
                    witnessSet == other.witnessSet &&
                    auxiliaryData == other.auxiliaryData &&
                    isValid == other.isValid
            )

    /**
     * Computes a hash code consistent with [equals] from [body], [witnessSet], [auxiliaryData], and [isValid].
     *
     * @return Hash code for this [DijkstraTransaction].
     */
    override fun hashCode(): Int {
        var result = body.hashCode()
        result = 31 * result + witnessSet.hashCode()
        result = 31 * result + (auxiliaryData?.hashCode() ?: 0)
        result = 31 * result + isValid.hashCode()
        return result
    }

    /** Factory and decoding helpers for Dijkstra `block_transaction` and `mempool_transaction` payloads. */
    public companion object {
        /**
         * Decodes a complete Dijkstra `block_transaction` (`[body, wits, aux / nil, is_valid]`) from [bytes],
         * retaining the exact wire slice in [KeepRaw].
         *
         * @param bytes Complete CBOR-encoded `block_transaction` bytes.
         * @return Decoded [DijkstraTransaction] wrapped in [KeepRaw].
         * @throws CborException If [bytes] is malformed, has trailing data, or violates Dijkstra `block_transaction` rules.
         */
        @JvmStatic
        @Throws(CborException::class)
        public fun decodeBlockTransaction(bytes: ByteArray): KeepRaw<DijkstraTransaction> =
            CardanoStreamDecoders.decodeDijkstraBlockTransactionKeepRaw(bytes)

        /**
         * Decodes a complete Dijkstra `block_transaction` from [bytes] under explicit [config] and [maxMessageBytes],
         * retaining the exact wire slice in [KeepRaw].
         *
         * @param bytes Complete CBOR-encoded `block_transaction` bytes.
         * @param config Custom [CborDecoderConfig] overriding Dijkstra default decoder settings.
         * @param maxMessageBytes Maximum permitted message size in bytes.
         * @return Decoded [DijkstraTransaction] wrapped in [KeepRaw].
         * @throws CborException If [bytes] exceeds [maxMessageBytes], is malformed, has trailing data,
         * or violates Dijkstra `block_transaction` rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeBlockTransaction(
            bytes: ByteArray,
            config: CborDecoderConfig,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): KeepRaw<DijkstraTransaction> =
            CardanoStreamDecoders.decodeDijkstraBlockTransactionKeepRaw(bytes, config, maxMessageBytes)

        /**
         * Decodes a complete Dijkstra `block_transaction` from [buffer], advancing the buffer position to its limit
         * and retaining the exact wire slice in [KeepRaw].
         *
         * @param buffer Readable buffer containing a complete CBOR-encoded `block_transaction`.
         * @return Decoded [DijkstraTransaction] wrapped in [KeepRaw].
         * @throws CborException If [buffer] is malformed, has trailing data, or violates Dijkstra `block_transaction` rules.
         */
        @JvmStatic
        @Throws(CborException::class)
        public fun decodeBlockTransaction(buffer: LongByteBuffer): KeepRaw<DijkstraTransaction> =
            CardanoStreamDecoders.decodeDijkstraBlockTransactionKeepRaw(buffer)

        /**
         * Decodes a complete Dijkstra `block_transaction` from [buffer] under explicit [config] and [maxMessageBytes],
         * advancing the buffer position to its limit and retaining the exact wire slice in [KeepRaw].
         *
         * @param buffer Readable buffer containing a complete CBOR-encoded `block_transaction`.
         * @param config Custom [CborDecoderConfig] overriding Dijkstra default decoder settings.
         * @param maxMessageBytes Maximum permitted message size in bytes.
         * @return Decoded [DijkstraTransaction] wrapped in [KeepRaw].
         * @throws CborException If [buffer] exceeds [maxMessageBytes], is malformed, has trailing data,
         * or violates Dijkstra `block_transaction` rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeBlockTransaction(
            buffer: LongByteBuffer,
            config: CborDecoderConfig,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): KeepRaw<DijkstraTransaction> =
            CardanoStreamDecoders.decodeDijkstraBlockTransactionKeepRaw(buffer, config, maxMessageBytes)

        /**
         * Decodes the first Dijkstra `block_transaction` from [bytes], ignoring any trailing bytes and retaining
         * the exact consumed wire slice in [KeepRaw].
         *
         * @param bytes CBOR bytes starting with an encoded `block_transaction`.
         * @return Decoded [DijkstraTransaction] wrapped in [KeepRaw].
         * @throws CborException If the leading transaction is malformed or violates Dijkstra `block_transaction` rules.
         */
        @JvmStatic
        @Throws(CborException::class)
        public fun decodeFirstBlockTransaction(bytes: ByteArray): KeepRaw<DijkstraTransaction> =
            CardanoStreamDecoders.decodeDijkstraBlockTransactionKeepRaw(bytes, requireFullInput = false)

        /**
         * Decodes the first Dijkstra `block_transaction` from [bytes] under explicit [config] and [maxMessageBytes],
         * ignoring any trailing bytes and retaining the exact consumed wire slice in [KeepRaw].
         *
         * @param bytes CBOR bytes starting with an encoded `block_transaction`.
         * @param config Custom [CborDecoderConfig] overriding Dijkstra default decoder settings.
         * @param maxMessageBytes Maximum permitted message size in bytes.
         * @return Decoded [DijkstraTransaction] wrapped in [KeepRaw].
         * @throws CborException If the leading transaction exceeds [maxMessageBytes], is malformed,
         * or violates Dijkstra `block_transaction` rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirstBlockTransaction(
            bytes: ByteArray,
            config: CborDecoderConfig,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): KeepRaw<DijkstraTransaction> =
            CardanoStreamDecoders.decodeDijkstraBlockTransactionKeepRaw(
                bytes = bytes,
                config = config,
                maxMessageBytes = maxMessageBytes,
                requireFullInput = false,
            )

        /**
         * Decodes the first Dijkstra `block_transaction` from [buffer], advancing the buffer position past the
         * consumed transaction while leaving trailing bytes unread.
         *
         * @param buffer Readable buffer starting with an encoded `block_transaction`.
         * @return Decoded [DijkstraTransaction] wrapped in [KeepRaw].
         * @throws CborException If the leading transaction is malformed or violates Dijkstra `block_transaction` rules.
         */
        @JvmStatic
        @Throws(CborException::class)
        public fun decodeFirstBlockTransaction(buffer: LongByteBuffer): KeepRaw<DijkstraTransaction> =
            CardanoStreamDecoders.decodeDijkstraBlockTransactionKeepRaw(buffer, requireFullInput = false)

        /**
         * Decodes the first Dijkstra `block_transaction` from [buffer] under explicit [config] and [maxMessageBytes],
         * advancing the buffer position past the consumed transaction while leaving trailing bytes unread.
         *
         * @param buffer Readable buffer starting with an encoded `block_transaction`.
         * @param config Custom [CborDecoderConfig] overriding Dijkstra default decoder settings.
         * @param maxMessageBytes Maximum permitted message size in bytes.
         * @return Decoded [DijkstraTransaction] wrapped in [KeepRaw].
         * @throws CborException If the leading transaction exceeds [maxMessageBytes], is malformed,
         * or violates Dijkstra `block_transaction` rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirstBlockTransaction(
            buffer: LongByteBuffer,
            config: CborDecoderConfig,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): KeepRaw<DijkstraTransaction> =
            CardanoStreamDecoders.decodeDijkstraBlockTransactionKeepRaw(
                buffer = buffer,
                config = config,
                maxMessageBytes = maxMessageBytes,
                requireFullInput = false,
            )

        /**
         * Decodes a parsed 4-element Dijkstra `block_transaction` [CborDataItem] (`[body, wits, aux / nil, is_valid]`).
         *
         * @param item Parsed 4-element CBOR array representing `block_transaction`.
         * @return Decoded [DijkstraTransaction].
         * @throws CborException If [item] does not have 4 elements, lacks a trailing boolean, or fails nested validation.
         */
        @JvmStatic
        @Throws(CborException::class)
        public fun fromBlockDataItem(item: CborDataItem): DijkstraTransaction {
            val era = CardanoEra.DIJKSTRA
            val arr = requireArray(item, "Dijkstra block_transaction", minSize = 4, maxSize = 4)
            val body = KeepRaw.fromDataItem(arr[0], era) { CardanoTxBody.fromDataItem(it, era) }
            val wits = CardanoWitnessSet.fromDataItem(arr[1], era)
            val aux =
                if (isCborNull(arr[2])) {
                    null
                } else {
                    KeepRaw.fromDataItem(arr[2], era) { CardanoAuxiliaryData.fromDataItem(it, era) }
                }
            val isValid = requireBool(arr[3], "Dijkstra block_transaction.isValid")
            return DijkstraTransaction(body, wits, aux, isValid)
        }

        /**
         * Decodes a complete Dijkstra `mempool_transaction` (`[body, wits, aux / nil]` or `[body, wits, true, aux / nil]`)
         * from [bytes], retaining the exact wire slice in [KeepRaw].
         *
         * @param bytes Complete CBOR-encoded `mempool_transaction` bytes.
         * @return Decoded [DijkstraTransaction] wrapped in [KeepRaw] with [DijkstraTransaction.isValid] equal to `true`.
         * @throws CborException If [bytes] is malformed, has trailing data, sets `is_valid` to `false`,
         * or violates Dijkstra `mempool_transaction` rules.
         */
        @JvmStatic
        @Throws(CborException::class)
        public fun decodeMempoolTransaction(bytes: ByteArray): KeepRaw<DijkstraTransaction> =
            CardanoStreamDecoders.decodeDijkstraMempoolTransactionKeepRaw(bytes)

        /**
         * Decodes a complete Dijkstra `mempool_transaction` from [bytes] under explicit [config] and [maxMessageBytes],
         * retaining the exact wire slice in [KeepRaw].
         *
         * @param bytes Complete CBOR-encoded `mempool_transaction` bytes.
         * @param config Custom [CborDecoderConfig] overriding Dijkstra default decoder settings.
         * @param maxMessageBytes Maximum permitted message size in bytes.
         * @return Decoded [DijkstraTransaction] wrapped in [KeepRaw] with [DijkstraTransaction.isValid] equal to `true`.
         * @throws CborException If [bytes] exceeds [maxMessageBytes], is malformed, has trailing data,
         * sets `is_valid` to `false`, or violates Dijkstra `mempool_transaction` rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeMempoolTransaction(
            bytes: ByteArray,
            config: CborDecoderConfig,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): KeepRaw<DijkstraTransaction> =
            CardanoStreamDecoders.decodeDijkstraMempoolTransactionKeepRaw(bytes, config, maxMessageBytes)

        /**
         * Decodes a complete Dijkstra `mempool_transaction` from [buffer], advancing the buffer position to its limit
         * and retaining the exact wire slice in [KeepRaw].
         *
         * @param buffer Readable buffer containing a complete CBOR-encoded `mempool_transaction`.
         * @return Decoded [DijkstraTransaction] wrapped in [KeepRaw] with [DijkstraTransaction.isValid] equal to `true`.
         * @throws CborException If [buffer] is malformed, has trailing data, sets `is_valid` to `false`,
         * or violates Dijkstra `mempool_transaction` rules.
         */
        @JvmStatic
        @Throws(CborException::class)
        public fun decodeMempoolTransaction(buffer: LongByteBuffer): KeepRaw<DijkstraTransaction> =
            CardanoStreamDecoders.decodeDijkstraMempoolTransactionKeepRaw(buffer)

        /**
         * Decodes a complete Dijkstra `mempool_transaction` from [buffer] under explicit [config] and [maxMessageBytes],
         * advancing the buffer position to its limit and retaining the exact wire slice in [KeepRaw].
         *
         * @param buffer Readable buffer containing a complete CBOR-encoded `mempool_transaction`.
         * @param config Custom [CborDecoderConfig] overriding Dijkstra default decoder settings.
         * @param maxMessageBytes Maximum permitted message size in bytes.
         * @return Decoded [DijkstraTransaction] wrapped in [KeepRaw] with [DijkstraTransaction.isValid] equal to `true`.
         * @throws CborException If [buffer] exceeds [maxMessageBytes], is malformed, has trailing data,
         * sets `is_valid` to `false`, or violates Dijkstra `mempool_transaction` rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeMempoolTransaction(
            buffer: LongByteBuffer,
            config: CborDecoderConfig,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): KeepRaw<DijkstraTransaction> =
            CardanoStreamDecoders.decodeDijkstraMempoolTransactionKeepRaw(buffer, config, maxMessageBytes)

        /**
         * Decodes the first Dijkstra `mempool_transaction` from [bytes], ignoring any trailing bytes and retaining
         * the exact consumed wire slice in [KeepRaw].
         *
         * @param bytes CBOR bytes starting with an encoded `mempool_transaction`.
         * @return Decoded [DijkstraTransaction] wrapped in [KeepRaw] with [DijkstraTransaction.isValid] equal to `true`.
         * @throws CborException If the leading transaction is malformed, sets `is_valid` to `false`,
         * or violates Dijkstra `mempool_transaction` rules.
         */
        @JvmStatic
        @Throws(CborException::class)
        public fun decodeFirstMempoolTransaction(bytes: ByteArray): KeepRaw<DijkstraTransaction> =
            CardanoStreamDecoders.decodeDijkstraMempoolTransactionKeepRaw(bytes, requireFullInput = false)

        /**
         * Decodes the first Dijkstra `mempool_transaction` from [bytes] under explicit [config] and [maxMessageBytes],
         * ignoring any trailing bytes and retaining the exact consumed wire slice in [KeepRaw].
         *
         * @param bytes CBOR bytes starting with an encoded `mempool_transaction`.
         * @param config Custom [CborDecoderConfig] overriding Dijkstra default decoder settings.
         * @param maxMessageBytes Maximum permitted message size in bytes.
         * @return Decoded [DijkstraTransaction] wrapped in [KeepRaw] with [DijkstraTransaction.isValid] equal to `true`.
         * @throws CborException If the leading transaction exceeds [maxMessageBytes], is malformed,
         * sets `is_valid` to `false`, or violates Dijkstra `mempool_transaction` rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirstMempoolTransaction(
            bytes: ByteArray,
            config: CborDecoderConfig,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): KeepRaw<DijkstraTransaction> =
            CardanoStreamDecoders.decodeDijkstraMempoolTransactionKeepRaw(
                bytes = bytes,
                config = config,
                maxMessageBytes = maxMessageBytes,
                requireFullInput = false,
            )

        /**
         * Decodes the first Dijkstra `mempool_transaction` from [buffer], advancing the buffer position past the
         * consumed transaction while leaving trailing bytes unread.
         *
         * @param buffer Readable buffer starting with an encoded `mempool_transaction`.
         * @return Decoded [DijkstraTransaction] wrapped in [KeepRaw] with [DijkstraTransaction.isValid] equal to `true`.
         * @throws CborException If the leading transaction is malformed, sets `is_valid` to `false`,
         * or violates Dijkstra `mempool_transaction` rules.
         */
        @JvmStatic
        @Throws(CborException::class)
        public fun decodeFirstMempoolTransaction(buffer: LongByteBuffer): KeepRaw<DijkstraTransaction> =
            CardanoStreamDecoders.decodeDijkstraMempoolTransactionKeepRaw(buffer, requireFullInput = false)

        /**
         * Decodes the first Dijkstra `mempool_transaction` from [buffer] under explicit [config] and [maxMessageBytes],
         * advancing the buffer position past the consumed transaction while leaving trailing bytes unread.
         *
         * @param buffer Readable buffer starting with an encoded `mempool_transaction`.
         * @param config Custom [CborDecoderConfig] overriding Dijkstra default decoder settings.
         * @param maxMessageBytes Maximum permitted message size in bytes.
         * @return Decoded [DijkstraTransaction] wrapped in [KeepRaw] with [DijkstraTransaction.isValid] equal to `true`.
         * @throws CborException If the leading transaction exceeds [maxMessageBytes], is malformed,
         * sets `is_valid` to `false`, or violates Dijkstra `mempool_transaction` rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirstMempoolTransaction(
            buffer: LongByteBuffer,
            config: CborDecoderConfig,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): KeepRaw<DijkstraTransaction> =
            CardanoStreamDecoders.decodeDijkstraMempoolTransactionKeepRaw(
                buffer = buffer,
                config = config,
                maxMessageBytes = maxMessageBytes,
                requireFullInput = false,
            )

        /**
         * Decodes a parsed 3- or 4-element Dijkstra `mempool_transaction` [CborDataItem], rejecting `is_valid = false`.
         *
         * @param item Parsed 3-element `[body, wits, aux / nil]` or 4-element `[body, wits, true, aux / nil]` CBOR array.
         * @return Decoded [DijkstraTransaction] with [DijkstraTransaction.isValid] equal to `true`.
         * @throws CborException If [item] has an invalid arity, contains `is_valid = false`, places a non-null simple
         * value at index 2 of a 3-element tuple, or fails nested validation.
         */
        @JvmStatic
        @Throws(CborException::class)
        public fun fromMempoolDataItem(item: CborDataItem): DijkstraTransaction {
            val era = CardanoEra.DIJKSTRA
            val arr = requireArray(item, "Dijkstra mempool_transaction", minSize = 3, maxSize = 4)
            val body = KeepRaw.fromDataItem(arr[0], era) { CardanoTxBody.fromDataItem(it, era) }
            val wits = CardanoWitnessSet.fromDataItem(arr[1], era)
            val auxItem =
                if (arr.size == 3) {
                    // Reject 3-element `[body, wits, bool]` where auxiliary_data slot was mistakenly given a bool
                    if (arr[2] is CborSimpleValue && (arr[2] as CborSimpleValue).cborSimpleValueType != CborSimpleValueType.NULL) {
                        throw CborException("Dijkstra 3-element mempool_transaction expects auxiliary_data/nil at index 2, got ${arr[2]}")
                    }
                    arr[2]
                } else {
                    val flag = requireBool(arr[2], "Dijkstra mempool_transaction.isValid")
                    if (!flag) {
                        throw CborException("Value `false` is not allowed for `is_valid` in Dijkstra mempool_transaction")
                    }
                    arr[3]
                }
            val aux =
                if (isCborNull(auxItem)) {
                    null
                } else {
                    KeepRaw.fromDataItem(auxItem, era) { CardanoAuxiliaryData.fromDataItem(it, era) }
                }
            return DijkstraTransaction(body, wits, aux, isValid = true)
        }
    }
}

/**
 * Dijkstra `block_body = [transactions : [* block_transaction], leios_certificate / nil, peras_certificate / nil]`.
 *
 * @constructor Creates a decoded Dijkstra block body, defensively copying `perasCertificate`.
 * @property transactions Ordered list of wire-preserving [DijkstraTransaction] entries in the block.
 * @property leiosCertificate Optional [LeiosCertificate], or `null` when absent.
 * @param perasCertificate Optional raw Peras certificate bytes, or `null` when absent (defensively copied).
 */
public class DijkstraBlockBody(
    public val transactions: List<KeepRaw<DijkstraTransaction>>,
    public val leiosCertificate: LeiosCertificate?,
    perasCertificate: ByteArray?,
) {
    private val perasCertBytes = perasCertificate?.copyOf()

    /**
     * Returns a defensive copy of the raw Peras certificate bytes, or `null` when absent.
     *
     * @return Fresh copy of the Peras certificate bytes, or `null`.
     */
    public fun perasCertificate(): ByteArray? = perasCertBytes?.copyOf()

    /**
     * Compares this block body to [other] by [transactions], [leiosCertificate], and [perasCertificate] bytes.
     *
     * @param other Object to compare against.
     * @return `true` if [other] is a [DijkstraBlockBody] with equal fields and Peras certificate bytes, or `false` otherwise.
     */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DijkstraBlockBody) return false
        val perasMatches =
            when {
                perasCertBytes == null && other.perasCertBytes == null -> true
                perasCertBytes != null && other.perasCertBytes != null -> perasCertBytes.contentEquals(other.perasCertBytes)
                else -> false
            }
        return transactions == other.transactions &&
            leiosCertificate == other.leiosCertificate &&
            perasMatches
    }

    /**
     * Computes a hash code consistent with [equals] from [transactions], [leiosCertificate], and Peras certificate bytes.
     *
     * @return Hash code for this [DijkstraBlockBody].
     */
    override fun hashCode(): Int {
        var result = transactions.hashCode()
        result = 31 * result + (leiosCertificate?.hashCode() ?: 0)
        result = 31 * result + (perasCertBytes?.contentHashCode() ?: 0)
        return result
    }

    /** Factory and decoding helpers for [DijkstraBlockBody]. */
    public companion object {
        /**
         * Decodes a 3-element Dijkstra `block_body` CBOR array.
         *
         * @param item Parsed 3-element CBOR array `[transactions, leios_certificate / nil, peras_certificate / nil]`.
         * @return Decoded [DijkstraBlockBody].
         * @throws CborException If [item] does not have 3 elements or fails transaction or certificate validation.
         */
        @JvmStatic
        @Throws(CborException::class)
        public fun fromDataItem(item: CborDataItem): DijkstraBlockBody {
            val era = CardanoEra.DIJKSTRA
            val arr = requireArray(item, "Dijkstra block_body", minSize = 3, maxSize = 3)
            val txsArr = requireArray(arr[0], "Dijkstra block_body.transactions")
            val txs =
                txsArr.map { txItem ->
                    KeepRaw.fromDataItem(txItem, era) { DijkstraTransaction.fromBlockDataItem(it) }
                }
            val leios = if (isCborNull(arr[1])) null else LeiosCertificate.fromDataItem(arr[1])
            val peras = if (isCborNull(arr[2])) null else requireBytes(arr[2], "Dijkstra block_body.perasCertificate")
            return DijkstraBlockBody(txs, leios, peras)
        }
    }
}

/**
 * Dijkstra `block = [header, block_body]`, supporting both raw `[header, block_body]` wire payloads
 * and HardForkCombinator `[8, block]` block envelopes.
 *
 * @constructor Creates a decoded Dijkstra block retaining the exact wire slice of [header].
 * @property header Decoded [ShelleyFamilyBlockHeader] wrapped in [KeepRaw] to preserve its exact wire bytes.
 * @property blockBody Decoded [DijkstraBlockBody] containing block transactions and optional Leios/Peras certificates.
 */
public class DijkstraBlock(
    public val header: KeepRaw<ShelleyFamilyBlockHeader>,
    public val blockBody: DijkstraBlockBody,
) {
    /**
     * Compares this Dijkstra block to [other] by [header] and [blockBody].
     *
     * @param other Object to compare against.
     * @return `true` if [other] is a [DijkstraBlock] with equal [header] and [blockBody], or `false` otherwise.
     */
    override fun equals(other: Any?): Boolean =
        this === other || (other is DijkstraBlock && header == other.header && blockBody == other.blockBody)

    /**
     * Computes a hash code consistent with [equals] from [header] and [blockBody].
     *
     * @return Hash code for this [DijkstraBlock].
     */
    override fun hashCode(): Int = 31 * header.hashCode() + blockBody.hashCode()

    /** Constants and decoding helpers for [DijkstraBlock]. */
    public companion object {
        /** HardForkCombinator block wrapper tag (`8`) identifying a Dijkstra block envelope `[8, block]`. */
        public const val HFC_BLOCK_TAG: Int = 8

        /**
         * Decodes a complete Dijkstra block (or `[8, block]` HFC envelope) from [bytes], retaining the exact
         * wire slice in [KeepRaw].
         *
         * @param bytes Complete CBOR-encoded Dijkstra block or HFC envelope bytes.
         * @return Decoded [DijkstraBlock] wrapped in [KeepRaw].
         * @throws CborException If [bytes] is malformed, has trailing data, uses a non-Dijkstra HFC tag,
         * or fails block validation.
         */
        @JvmStatic
        @Throws(CborException::class)
        public fun decode(bytes: ByteArray): KeepRaw<DijkstraBlock> =
            decode(bytes, CardanoEra.DIJKSTRA.readerDecoderConfig)

        /**
         * Decodes a complete Dijkstra block (or `[8, block]` HFC envelope) from [bytes] under explicit [config]
         * and [maxMessageBytes], retaining the exact wire slice in [KeepRaw].
         *
         * @param bytes Complete CBOR-encoded Dijkstra block or HFC envelope bytes.
         * @param config Custom [CborDecoderConfig] overriding Dijkstra default decoder settings.
         * @param maxMessageBytes Maximum permitted message size in bytes.
         * @return Decoded [DijkstraBlock] wrapped in [KeepRaw].
         * @throws CborException If [bytes] exceeds [maxMessageBytes], is malformed, has trailing data,
         * or fails block validation.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decode(
            bytes: ByteArray,
            config: CborDecoderConfig,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): KeepRaw<DijkstraBlock> = CardanoStreamDecoders.decodeDijkstraBlockKeepRaw(bytes, config, maxMessageBytes)

        /**
         * Decodes a complete Dijkstra block (or `[8, block]` HFC envelope) from [buffer], advancing the buffer
         * position to its limit and retaining the exact wire slice in [KeepRaw].
         *
         * @param buffer Readable buffer containing a complete CBOR-encoded Dijkstra block or HFC envelope.
         * @return Decoded [DijkstraBlock] wrapped in [KeepRaw].
         * @throws CborException If [buffer] is malformed, has trailing data, uses a non-Dijkstra HFC tag,
         * or fails block validation.
         */
        @JvmStatic
        @Throws(CborException::class)
        public fun decode(buffer: LongByteBuffer): KeepRaw<DijkstraBlock> =
            decode(buffer, CardanoEra.DIJKSTRA.readerDecoderConfig)

        /**
         * Decodes a complete Dijkstra block (or `[8, block]` HFC envelope) from [buffer] under explicit [config]
         * and [maxMessageBytes], advancing the buffer position to its limit and retaining the exact wire slice in [KeepRaw].
         *
         * @param buffer Readable buffer containing a complete CBOR-encoded Dijkstra block or HFC envelope.
         * @param config Custom [CborDecoderConfig] overriding Dijkstra default decoder settings.
         * @param maxMessageBytes Maximum permitted message size in bytes.
         * @return Decoded [DijkstraBlock] wrapped in [KeepRaw].
         * @throws CborException If [buffer] exceeds [maxMessageBytes], is malformed, has trailing data,
         * or fails block validation.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decode(
            buffer: LongByteBuffer,
            config: CborDecoderConfig,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): KeepRaw<DijkstraBlock> = CardanoStreamDecoders.decodeDijkstraBlockKeepRaw(buffer, config, maxMessageBytes)

        /**
         * Decodes the first Dijkstra block (or `[8, block]` HFC envelope) from [bytes], ignoring any trailing bytes
         * and retaining the exact consumed wire slice in [KeepRaw].
         *
         * @param bytes CBOR bytes starting with an encoded Dijkstra block or HFC envelope.
         * @return Decoded [DijkstraBlock] wrapped in [KeepRaw].
         * @throws CborException If the leading block is malformed, uses a non-Dijkstra HFC tag, or fails block validation.
         */
        @JvmStatic
        @Throws(CborException::class)
        public fun decodeFirst(bytes: ByteArray): KeepRaw<DijkstraBlock> =
            decodeFirst(bytes, CardanoEra.DIJKSTRA.readerDecoderConfig)

        /**
         * Decodes the first Dijkstra block (or `[8, block]` HFC envelope) from [bytes] under explicit [config]
         * and [maxMessageBytes], ignoring any trailing bytes and retaining the exact consumed wire slice in [KeepRaw].
         *
         * @param bytes CBOR bytes starting with an encoded Dijkstra block or HFC envelope.
         * @param config Custom [CborDecoderConfig] overriding Dijkstra default decoder settings.
         * @param maxMessageBytes Maximum permitted message size in bytes.
         * @return Decoded [DijkstraBlock] wrapped in [KeepRaw].
         * @throws CborException If the leading block exceeds [maxMessageBytes], is malformed, or fails block validation.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirst(
            bytes: ByteArray,
            config: CborDecoderConfig,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): KeepRaw<DijkstraBlock> =
            CardanoStreamDecoders.decodeDijkstraBlockKeepRaw(bytes, config, maxMessageBytes, requireFullInput = false)

        /**
         * Decodes the first Dijkstra block (or `[8, block]` HFC envelope) from [buffer], advancing the buffer
         * position past the consumed block while leaving trailing bytes unread.
         *
         * @param buffer Readable buffer starting with an encoded Dijkstra block or HFC envelope.
         * @return Decoded [DijkstraBlock] wrapped in [KeepRaw].
         * @throws CborException If the leading block is malformed, uses a non-Dijkstra HFC tag, or fails block validation.
         */
        @JvmStatic
        @Throws(CborException::class)
        public fun decodeFirst(buffer: LongByteBuffer): KeepRaw<DijkstraBlock> =
            decodeFirst(buffer, CardanoEra.DIJKSTRA.readerDecoderConfig)

        /**
         * Decodes the first Dijkstra block (or `[8, block]` HFC envelope) from [buffer] under explicit [config]
         * and [maxMessageBytes], advancing the buffer position past the consumed block.
         *
         * @param buffer Readable buffer starting with an encoded Dijkstra block or HFC envelope.
         * @param config Custom [CborDecoderConfig] overriding Dijkstra default decoder settings.
         * @param maxMessageBytes Maximum permitted message size in bytes.
         * @return Decoded [DijkstraBlock] wrapped in [KeepRaw].
         * @throws CborException If the leading block exceeds [maxMessageBytes], is malformed, or fails block validation.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirst(
            buffer: LongByteBuffer,
            config: CborDecoderConfig,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): KeepRaw<DijkstraBlock> =
            CardanoStreamDecoders.decodeDijkstraBlockKeepRaw(buffer, config, maxMessageBytes, requireFullInput = false)

        /**
         * Decodes a parsed Dijkstra `[header, block_body]` or HFC `[8, block]` (optionally `#6.24`-wrapped) [CborDataItem].
         *
         * @param item Parsed 2-element CBOR array representing a Dijkstra block or `[8, block]` HFC envelope.
         * @return Decoded [DijkstraBlock].
         * @throws CborException If [item] has an invalid arity, uses an HFC tag other than [HFC_BLOCK_TAG],
         * or fails header or block-body validation.
         */
        @JvmStatic
        @Throws(CborException::class)
        public fun fromDataItem(item: CborDataItem): DijkstraBlock {
            val era = CardanoEra.DIJKSTRA
            val arr = requireArray(item, "DijkstraBlock", minSize = 2, maxSize = 2)
            if (arr[0] is CborInteger) {
                val tagEra = CardanoTransactionReader.parseHfcTagEra(arr[0], "DijkstraBlock.hfcTag")
                if (tagEra != era) {
                    throw CborException("Expected Dijkstra HFC block tag $HFC_BLOCK_TAG, got $tagEra (${arr[0]})")
                }
                val inner = CardanoTransactionReader.unwrapTag24IfPresent(arr[1], era)
                return decodeUnwrappedDataItem(inner)
            }
            return decodeUnwrappedDataItem(arr)
        }

        private fun decodeUnwrappedDataItem(item: CborDataItem): DijkstraBlock {
            val era = CardanoEra.DIJKSTRA
            val arr = requireArray(item, "DijkstraBlock", minSize = 2, maxSize = 2)
            val header = KeepRaw.fromDataItem(arr[0], era) { ShelleyFamilyBlockHeader.fromDataItem(it, era) }
            val body = DijkstraBlockBody.fromDataItem(arr[1])
            return DijkstraBlock(header, body)
        }
    }
}

@JvmSynthetic
internal fun decodeDijkstraGuards(
    item: CborDataItem,
    era: CardanoEra,
): Pair<CborSet<CardanoCredential>, CborSet<String>?> {
    val array = requireArray(item, "guards", allowedTag = CborSet.SET_TAG.toULong())
    if (array.isEmpty()) {
        throw CborException("$era guards must be non-empty")
    }
    val firstIsCredential = array[0] is CborArray
    return if (firstIsCredential) {
        val creds =
            CborSet.fromDataItem(item, era, nonEmpty = true) { elem ->
                if (elem !is CborArray) {
                    throw CborException("Dijkstra guards cannot mix credential tuples and raw addr_keyhash byte strings")
                }
                CardanoCredential.fromDataItem(elem)
            }
        creds to null
    } else {
        val credSet = LinkedHashSet<CardanoCredential>(array.size)
        val keyHashes =
            CborSet.fromDataItem(item, era, nonEmpty = true) { elem ->
                if (elem is CborArray) {
                    throw CborException("Dijkstra guards cannot mix raw addr_keyhash byte strings and credential tuples")
                }
                val hashBytes = requireBytes(elem, "guards.addrKeyHash", expectedSize = 28)
                credSet.add(CardanoCredential.KeyHash.trusted(hashBytes))
                hashBytes.toHexString()
            }
        CborSet.create(credSet, hasTag258 = keyHashes.hasTag258) to keyHashes
    }
}

@JvmSynthetic
internal fun decodeRequiredTopLevelGuards(
    item: CborDataItem,
    era: CardanoEra,
): Map<CardanoCredential, PlutusData?> {
    val map = requireMap(item, "required_top_level_guards")
    requireNoDuplicateMapEntriesForEra(map, era, "required_top_level_guards")
    if (map.isEmpty()) {
        throw CborException("Dijkstra required_top_level_guards ({+ credential => plutus_data / nil}) must be non-empty")
    }
    val out = LinkedHashMap<CardanoCredential, PlutusData?>(map.size)
    for ((k, v) in map.entryPairs) {
        requireNoDuplicateMapKeysDeepForEra(k, era, "required_top_level_guards.credential")
        val cred = CardanoCredential.fromDataItem(k)
        if (out.containsKey(cred)) {
            throw CborException("Duplicate credential in required_top_level_guards: $cred")
        }
        out[cred] = if (isCborNull(v)) null else PlutusData.fromDataItem(v, era)
    }
    return out
}

@JvmSynthetic
internal fun decodeDirectDeposits(item: CborDataItem): Map<String, BigInteger> {
    val map = requireMap(item, "direct_deposits")
    requireNoDuplicateMapKeysDeepForEra(map, CardanoEra.DIJKSTRA, "direct_deposits")
    if (map.isEmpty()) {
        throw CborException("Dijkstra direct_deposits ({+ reward_account => coin}) must be non-empty")
    }
    val out = LinkedHashMap<String, BigInteger>(map.size)
    for ((k, v) in map.entryPairs) {
        val rewardAccountHex = CardanoLedgerValidation.requireRewardAccount(k, "direct_deposits.rewardAccount").toHexString()
        if (out.containsKey(rewardAccountHex)) {
            throw CborException("Duplicate reward_account in direct_deposits: $rewardAccountHex")
        }
        out[rewardAccountHex] = requireCoinBigInt(v, "direct_deposits.coin")
    }
    return out
}

@JvmSynthetic
internal fun decodeAccountBalanceIntervals(
    item: CborDataItem,
    context: String,
): Map<String, AccountBalanceInterval> {
    val map = requireMap(item, context)
    requireNoDuplicateMapKeysDeepForEra(map, CardanoEra.DIJKSTRA, context)
    if (map.isEmpty()) {
        throw CborException("Dijkstra $context ({+ reward_account => account_balance_interval}) must be non-empty")
    }
    val out = LinkedHashMap<String, AccountBalanceInterval>(map.size)
    for ((k, v) in map.entryPairs) {
        val rewardAccountHex = CardanoLedgerValidation.requireRewardAccount(k, "$context.rewardAccount").toHexString()
        if (out.containsKey(rewardAccountHex)) {
            throw CborException("Duplicate reward_account in $context: $rewardAccountHex")
        }
        out[rewardAccountHex] = AccountBalanceInterval.fromDataItem(v)
    }
    return out
}
