package technology.westberg.kotlinx.cbor.cardano.ledger

import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborDecoderConfig
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.cardano.CardanoEra
import technology.westberg.kotlinx.cbor.cardano.CborOrderedMap
import technology.westberg.kotlinx.cbor.cardano.CborSet
import technology.westberg.kotlinx.cbor.cardano.KeepRaw
import technology.westberg.kotlinx.cbor.cardano.PlutusData
import technology.westberg.kotlinx.cbor.cardano.UnitInterval
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborSimpleValue
import technology.westberg.kotlinx.cbor.model.CborSimpleValueType
import technology.westberg.kotlinx.cbor.model.CborTag
import java.math.BigInteger
import java.util.Collections

/**
 * Dijkstra `eb_references_announcement = [eb_hash : hash32, eb_size : uint .size 4]` in `header_body`,
 * plus helpers for `eb_references = nonempty_omap<hash32, uint .size 4>`.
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

        public fun ebHash(): ByteArray = hashBytes.copyOf()

        public fun ebHashHex(): String = hashBytes.toHexString()

        public fun toDataItem(): CborArray =
            CborArray(
                mutableListOf(
                    CborByteString(LongByteBuffer.wrap(hashBytes.copyOf())),
                    CborInteger(ebSize),
                ),
            )

        override fun equals(other: Any?): Boolean =
            this === other ||
                (other is EbReferencesAnnouncement && ebSize == other.ebSize && hashBytes.contentEquals(other.hashBytes))

        override fun hashCode(): Int = 31 * hashBytes.contentHashCode() + ebSize.hashCode()

        override fun toString(): String = "EbReferencesAnnouncement(ebHash=${ebHashHex()}, ebSize=$ebSize)"

        public companion object {
            @JvmStatic
            @Throws(CborException::class)
            public fun fromDataItem(item: CborDataItem): EbReferencesAnnouncement {
                val arr = requireArray(item, "EbReferencesAnnouncement", minSize = 2, maxSize = 2)
                val hash = requireBytes(arr[0], "EbReferencesAnnouncement.ebHash", expectedSize = 32)
                val size = requireUint32(arr[1], "EbReferencesAnnouncement.ebSize")
                return EbReferencesAnnouncement(hash, size)
            }

            /**
             * Decodes Dijkstra `eb_references = nonempty_omap<hash32, uint .size 4>`, preserving
             * exact wire entry order and rejecting empty maps or duplicate transaction hashes.
             */
            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun decodeEbReferences(
                bytes: ByteArray,
                era: CardanoEra = CardanoEra.DIJKSTRA,
            ): CborOrderedMap<String, Long> = CardanoStreamDecoders.decodeEbReferences(bytes, era.decoderConfig)

            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun decodeEbReferences(
                bytes: ByteArray,
                config: CborDecoderConfig,
                maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
            ): CborOrderedMap<String, Long> = CardanoStreamDecoders.decodeEbReferences(bytes, config, maxMessageBytes)

            @JvmStatic
            @Throws(CborException::class)
            public fun decodeEbReferences(
                bytes: ByteArray,
                era: CardanoEra,
                config: CborDecoderConfig,
            ): CborOrderedMap<String, Long> = CardanoStreamDecoders.decodeEbReferences(bytes, config)

            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun decodeEbReferences(
                buffer: LongByteBuffer,
                era: CardanoEra = CardanoEra.DIJKSTRA,
            ): CborOrderedMap<String, Long> = CardanoStreamDecoders.decodeEbReferences(buffer, era.decoderConfig)

            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun decodeEbReferences(
                buffer: LongByteBuffer,
                config: CborDecoderConfig,
                maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
            ): CborOrderedMap<String, Long> = CardanoStreamDecoders.decodeEbReferences(buffer, config, maxMessageBytes)

            @JvmStatic
            @Throws(CborException::class)
            public fun decodeEbReferences(
                buffer: LongByteBuffer,
                era: CardanoEra,
                config: CborDecoderConfig,
            ): CborOrderedMap<String, Long> = CardanoStreamDecoders.decodeEbReferences(buffer, config)

            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun decodeFirstEbReferences(
                bytes: ByteArray,
                era: CardanoEra = CardanoEra.DIJKSTRA,
            ): CborOrderedMap<String, Long> =
                CardanoStreamDecoders.decodeEbReferences(bytes, era.decoderConfig, requireFullInput = false)

            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun decodeFirstEbReferences(
                bytes: ByteArray,
                config: CborDecoderConfig,
                maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
            ): CborOrderedMap<String, Long> =
                CardanoStreamDecoders.decodeEbReferences(bytes, config, maxMessageBytes, requireFullInput = false)

            @JvmStatic
            @Throws(CborException::class)
            public fun decodeFirstEbReferences(
                bytes: ByteArray,
                era: CardanoEra,
                config: CborDecoderConfig,
            ): CborOrderedMap<String, Long> =
                CardanoStreamDecoders.decodeEbReferences(bytes, config, requireFullInput = false)

            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun decodeFirstEbReferences(
                buffer: LongByteBuffer,
                era: CardanoEra = CardanoEra.DIJKSTRA,
            ): CborOrderedMap<String, Long> =
                CardanoStreamDecoders.decodeEbReferences(buffer, era.decoderConfig, requireFullInput = false)

            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun decodeFirstEbReferences(
                buffer: LongByteBuffer,
                config: CborDecoderConfig,
                maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
            ): CborOrderedMap<String, Long> =
                CardanoStreamDecoders.decodeEbReferences(buffer, config, maxMessageBytes, requireFullInput = false)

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
    public abstract val tag: Int

    public abstract fun hash(): ByteArray

    public fun hashHex(): String = hash().toHexString()

    public fun toDataItem(): CborArray =
        CborArray(
            mutableListOf(
                CborInteger(tag.toLong()),
                CborByteString(LongByteBuffer.wrap(hash())),
            ),
        )

    public class KeyHash
        @Throws(CborException::class)
        constructor(
            hash: ByteArray,
        ) : CardanoCredential() {
            private val hashBytes = hash.copyOf()

            init {
                checkHashSize(hashBytes, 28, "CardanoCredential.KeyHash")
            }

            override val tag: Int
                get() = 0

            override fun hash(): ByteArray = hashBytes.copyOf()

            override fun equals(other: Any?): Boolean =
                this === other || (other is KeyHash && hashBytes.contentEquals(other.hashBytes))

            override fun hashCode(): Int = 31 * 0 + hashBytes.contentHashCode()

            override fun toString(): String = "CardanoCredential.KeyHash(${hashBytes.toHexString()})"
        }

    public class ScriptHash
        @Throws(CborException::class)
        constructor(
            hash: ByteArray,
        ) : CardanoCredential() {
            private val hashBytes = hash.copyOf()

            init {
                checkHashSize(hashBytes, 28, "CardanoCredential.ScriptHash")
            }

            override val tag: Int
                get() = 1

            override fun hash(): ByteArray = hashBytes.copyOf()

            override fun equals(other: Any?): Boolean =
                this === other || (other is ScriptHash && hashBytes.contentEquals(other.hashBytes))

            override fun hashCode(): Int = 31 * 1 + hashBytes.contentHashCode()

            override fun toString(): String = "CardanoCredential.ScriptHash(${hashBytes.toHexString()})"
        }

    public companion object {
        @JvmStatic
        @Throws(CborException::class)
        public fun fromDataItem(item: CborDataItem): CardanoCredential {
            val arr = requireArray(item, "CardanoCredential", minSize = 2, maxSize = 2)
            return when (val kind = requireUint(arr[0], "CardanoCredential.kind").toInt()) {
                0 -> KeyHash(requireBytes(arr[1], "CardanoCredential.addrKeyHash", expectedSize = 28))
                1 -> ScriptHash(requireBytes(arr[1], "CardanoCredential.scriptHash", expectedSize = 28))
                else -> throw CborException("Invalid CardanoCredential kind $kind (expected 0 or 1)")
            }
        }
    }
}

/**
 * Dijkstra `account_balance_interval` CDDL (`dijkstra.cddl` keys `26` and `27`):
 * - `Exact`: `coin`
 * - `LowerBound`: `[inclusive_lower_bound : coin, nil]`
 * - `UpperBound`: `[nil, exclusive_upper_bound : coin]`
 * - `BothBounds`: `[inclusive_lower_bound : coin, exclusive_upper_bound : coin]`
 *
 * Rejects `[nil, nil]` per `dijkstra.cddl` and `Cardano.Ledger.Dijkstra.Scripts`.
 */
public sealed class AccountBalanceInterval {
    public abstract fun toDataItem(): CborDataItem

    public class Exact
        @Throws(CborException::class)
        constructor(
            public val coin: BigInteger,
        ) : AccountBalanceInterval() {
            init {
                validateCoin(coin, "AccountBalanceInterval.Exact")
            }

            @Throws(CborException::class)
            public constructor(coin: Long) : this(nonNegativeLongToBigInt(coin, "AccountBalanceInterval.Exact"))

            override fun toDataItem(): CborDataItem = CborInteger(coin)

            override fun equals(other: Any?): Boolean = this === other || (other is Exact && coin == other.coin)

            override fun hashCode(): Int = coin.hashCode()

            override fun toString(): String = "AccountBalanceInterval.Exact($coin)"
        }

    public class LowerBound
        @Throws(CborException::class)
        constructor(
            public val inclusiveLower: BigInteger,
        ) : AccountBalanceInterval() {
            init {
                validateCoin(inclusiveLower, "AccountBalanceInterval.LowerBound")
            }

            @Throws(CborException::class)
            public constructor(inclusiveLower: Long) : this(nonNegativeLongToBigInt(inclusiveLower, "AccountBalanceInterval.LowerBound"))

            override fun toDataItem(): CborDataItem =
                CborArray(mutableListOf(CborInteger(inclusiveLower), CborSimpleValue.NULL))

            override fun equals(other: Any?): Boolean =
                this === other || (other is LowerBound && inclusiveLower == other.inclusiveLower)

            override fun hashCode(): Int = 31 * 1 + inclusiveLower.hashCode()

            override fun toString(): String = "AccountBalanceInterval.LowerBound($inclusiveLower)"
        }

    public class UpperBound
        @Throws(CborException::class)
        constructor(
            public val exclusiveUpper: BigInteger,
        ) : AccountBalanceInterval() {
            init {
                validateCoin(exclusiveUpper, "AccountBalanceInterval.UpperBound")
            }

            @Throws(CborException::class)
            public constructor(exclusiveUpper: Long) : this(nonNegativeLongToBigInt(exclusiveUpper, "AccountBalanceInterval.UpperBound"))

            override fun toDataItem(): CborDataItem =
                CborArray(mutableListOf(CborSimpleValue.NULL, CborInteger(exclusiveUpper)))

            override fun equals(other: Any?): Boolean =
                this === other || (other is UpperBound && exclusiveUpper == other.exclusiveUpper)

            override fun hashCode(): Int = 31 * 2 + exclusiveUpper.hashCode()

            override fun toString(): String = "AccountBalanceInterval.UpperBound($exclusiveUpper)"
        }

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

            @Throws(CborException::class)
            public constructor(
                inclusiveLower: Long,
                exclusiveUpper: Long,
            ) : this(
                nonNegativeLongToBigInt(inclusiveLower, "AccountBalanceInterval.BothBounds.lower"),
                nonNegativeLongToBigInt(exclusiveUpper, "AccountBalanceInterval.BothBounds.upper"),
            )

            override fun toDataItem(): CborDataItem =
                CborArray(mutableListOf(CborInteger(inclusiveLower), CborInteger(exclusiveUpper)))

            override fun equals(other: Any?): Boolean =
                this === other ||
                    (other is BothBounds && inclusiveLower == other.inclusiveLower && exclusiveUpper == other.exclusiveUpper)

            override fun hashCode(): Int = 31 * inclusiveLower.hashCode() + exclusiveUpper.hashCode()

            override fun toString(): String = "AccountBalanceInterval.BothBounds([$inclusiveLower, $exclusiveUpper))"
        }

    public companion object {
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
 * Cardano Plutus script language version (`language = 0 .. 3` in `dijkstra.cddl`).
 */
public enum class PlutusLanguage(
    public val languageId: Int,
    public val scriptHashPrefixByte: Byte,
    public val introducedInEra: CardanoEra,
) {
    PLUTUS_V1(0, 0x01, CardanoEra.ALONZO),
    PLUTUS_V2(1, 0x02, CardanoEra.BABBAGE),
    PLUTUS_V3(2, 0x03, CardanoEra.CONWAY),
    PLUTUS_V4(3, 0x04, CardanoEra.DIJKSTRA), ;

    public companion object {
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
 * Cardano native script AST (`native_script` in `dijkstra.cddl`), supporting Allegra..Conway
 * variants `0..5` plus Dijkstra's 7th variant `script_require_guard = (6, credential)`.
 */
public sealed class CardanoNativeScript {
    public abstract fun toDataItem(): CborArray

    public class PubKey private constructor(
        private val hashBytes: ByteArray,
        @Suppress("UNUSED_PARAMETER")
        trustedMarker: Boolean,
    ) : CardanoNativeScript() {
        @Throws(CborException::class)
        public constructor(keyHash: ByteArray) : this(keyHash.copyOf(), true)

        init {
            checkHashSize(hashBytes, 28, "CardanoNativeScript.PubKey")
        }

        public fun keyHash(): ByteArray = hashBytes.copyOf()

        override fun toDataItem(): CborArray =
            CborArray(mutableListOf(CborInteger(0), CborByteString(LongByteBuffer.wrap(hashBytes.copyOf()))))

        override fun equals(other: Any?): Boolean =
            this === other || (other is PubKey && hashBytes.contentEquals(other.hashBytes))

        override fun hashCode(): Int = hashBytes.contentHashCode()

        internal companion object {
            @JvmSynthetic
            internal fun trusted(ownedKeyHash: ByteArray): PubKey = PubKey(ownedKeyHash, true)
        }
    }

    public class All private constructor(
        public val scripts: List<CardanoNativeScript>,
        @Suppress("UNUSED_PARAMETER")
        trustedMarker: Boolean,
    ) : CardanoNativeScript() {
        public constructor(scripts: List<CardanoNativeScript>) : this(scripts.toList(), true)

        override fun toDataItem(): CborArray = encodeNativeScriptIterative(this)

        override fun equals(other: Any?): Boolean =
            this === other || (other is All && nativeScriptEqualsIterative(this, other))

        override fun hashCode(): Int = nativeScriptHashCodeIterative(this)

        internal companion object {
            @JvmSynthetic
            internal fun trusted(ownedScripts: List<CardanoNativeScript>): All = All(ownedScripts, true)
        }
    }

    public class AnyScript private constructor(
        public val scripts: List<CardanoNativeScript>,
        @Suppress("UNUSED_PARAMETER")
        trustedMarker: Boolean,
    ) : CardanoNativeScript() {
        public constructor(scripts: List<CardanoNativeScript>) : this(scripts.toList(), true)

        override fun toDataItem(): CborArray = encodeNativeScriptIterative(this)

        override fun equals(other: Any?): Boolean =
            this === other || (other is AnyScript && nativeScriptEqualsIterative(this, other))

        override fun hashCode(): Int = nativeScriptHashCodeIterative(this)

        internal companion object {
            @JvmSynthetic
            internal fun trusted(ownedScripts: List<CardanoNativeScript>): AnyScript = AnyScript(ownedScripts, true)
        }
    }

    public class NOfK private constructor(
        public val requiredCount: Long,
        public val scripts: List<CardanoNativeScript>,
        @Suppress("UNUSED_PARAMETER")
        trustedMarker: Boolean,
    ) : CardanoNativeScript() {
        public constructor(
            requiredCount: Long,
            scripts: List<CardanoNativeScript>,
        ) : this(requiredCount, scripts.toList(), true)

        override fun toDataItem(): CborArray = encodeNativeScriptIterative(this)

        override fun equals(other: Any?): Boolean =
            this === other || (other is NOfK && nativeScriptEqualsIterative(this, other))

        override fun hashCode(): Int = nativeScriptHashCodeIterative(this)

        internal companion object {
            @JvmSynthetic
            internal fun trusted(
                requiredCount: Long,
                ownedScripts: List<CardanoNativeScript>,
            ): NOfK = NOfK(requiredCount, ownedScripts, true)
        }
    }

    public class InvalidBefore(
        public val slot: Long,
    ) : CardanoNativeScript() {
        /** Unsigned 64-bit view of [slot] (`0..2^64-1`). */
        @get:JvmName("getSlotU64")
        public val slotU64: ULong
            get() = slot.toULong()

        override fun toDataItem(): CborArray = CborArray(mutableListOf(CborInteger(4), CborInteger(slotU64)))

        override fun equals(other: Any?): Boolean = this === other || (other is InvalidBefore && slot == other.slot)

        override fun hashCode(): Int = 31 * 4 + slot.hashCode()

        public companion object {
            @JvmSynthetic
            public operator fun invoke(slot: ULong): InvalidBefore = InvalidBefore(slot.toLong())
        }
    }

    public class InvalidHereafter(
        public val slot: Long,
    ) : CardanoNativeScript() {
        /** Unsigned 64-bit view of [slot] (`0..2^64-1`). */
        @get:JvmName("getSlotU64")
        public val slotU64: ULong
            get() = slot.toULong()

        override fun toDataItem(): CborArray = CborArray(mutableListOf(CborInteger(5), CborInteger(slotU64)))

        override fun equals(other: Any?): Boolean = this === other || (other is InvalidHereafter && slot == other.slot)

        override fun hashCode(): Int = 31 * 5 + slot.hashCode()

        public companion object {
            @JvmSynthetic
            public operator fun invoke(slot: ULong): InvalidHereafter = InvalidHereafter(slot.toLong())
        }
    }

    /**
     * Dijkstra `script_require_guard = (6, credential)`.
     */
    public class RequireGuard(
        public val credential: CardanoCredential,
    ) : CardanoNativeScript() {
        override fun toDataItem(): CborArray = CborArray(mutableListOf(CborInteger(6), credential.toDataItem()))

        override fun equals(other: Any?): Boolean = this === other || (other is RequireGuard && credential == other.credential)

        override fun hashCode(): Int = 31 * 6 + credential.hashCode()
    }

    public companion object {
        private class DecodeFrame(
            val kind: Int,
            val requiredCount: Long,
            val rawChildren: CborArray,
            val decodedChildren: ArrayList<CardanoNativeScript>,
            var nextIndex: Int = 0,
        )

        private class EncodeFrame(
            val kind: Int,
            val requiredCount: Long,
            val children: List<CardanoNativeScript>,
            val encodedChildren: MutableList<CborDataItem>,
            var nextIndex: Int = 0,
        )

        private class HashFrame(
            val kind: Int,
            val requiredCount: Long,
            val children: List<CardanoNativeScript>,
            var nextIndex: Int = 0,
            var listHash: Int = 1,
        )

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun fromDataItem(
            item: CborDataItem,
            era: CardanoEra = CardanoEra.DIJKSTRA,
        ): CardanoNativeScript {
            val stack = ArrayDeque<DecodeFrame>()
            var current: CborDataItem = item
            while (true) {
                val arr = requireArray(current, "CardanoNativeScript", minSize = 2, maxSize = 3)
                val tag = requireUint(arr[0], "CardanoNativeScript.tag").toInt()
                var completed: CardanoNativeScript =
                    when (tag) {
                        0 -> {
                            requireArity(arr, 2, "script_pubkey")
                            PubKey(requireBytes(arr[1], "script_pubkey.addrKeyHash", expectedSize = 28))
                        }
                        1 -> {
                            requireArity(arr, 2, "script_all")
                            val rawChildren = requireArray(arr[1], "script_all.scripts")
                            if (rawChildren.isEmpty()) {
                                All(emptyList())
                            } else {
                                stack.addLast(DecodeFrame(1, 0L, rawChildren, ArrayList(rawChildren.size), nextIndex = 1))
                                current = rawChildren[0]
                                continue
                            }
                        }
                        2 -> {
                            requireArity(arr, 2, "script_any")
                            val rawChildren = requireArray(arr[1], "script_any.scripts")
                            if (rawChildren.isEmpty()) {
                                AnyScript(emptyList())
                            } else {
                                stack.addLast(DecodeFrame(2, 0L, rawChildren, ArrayList(rawChildren.size), nextIndex = 1))
                                current = rawChildren[0]
                                continue
                            }
                        }
                        3 -> {
                            requireArity(arr, 3, "script_n_of_k")
                            val nItem = arr[1] as? CborInteger ?: throw CborException("script_n_of_k.n must be int64, got ${arr[1].majorType}")
                            val nVal = nItem.value
                            if (nVal < BigInteger.valueOf(Long.MIN_VALUE) || nVal > BigInteger.valueOf(Long.MAX_VALUE)) {
                                throw CborException("script_n_of_k.n must fit in signed int64, got $nVal")
                            }
                            val rawChildren = requireArray(arr[2], "script_n_of_k.scripts")
                            if (rawChildren.isEmpty()) {
                                NOfK(nVal.toLong(), emptyList())
                            } else {
                                stack.addLast(DecodeFrame(3, nVal.toLong(), rawChildren, ArrayList(rawChildren.size), nextIndex = 1))
                                current = rawChildren[0]
                                continue
                            }
                        }
                        4 -> {
                            requireArity(arr, 2, "script_invalid_before")
                            InvalidBefore(requireUint(arr[1], "script_invalid_before.slot"))
                        }
                        5 -> {
                            requireArity(arr, 2, "script_invalid_hereafter")
                            InvalidHereafter(requireUint(arr[1], "script_invalid_hereafter.slot"))
                        }
                        6 -> {
                            if (era < CardanoEra.DIJKSTRA) {
                                throw CborException("script_require_guard (tag 6) requires DIJKSTRA era, got $era")
                            }
                            requireArity(arr, 2, "script_require_guard")
                            RequireGuard(CardanoCredential.fromDataItem(arr[1]))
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
                            1 -> All(parent.decodedChildren)
                            2 -> AnyScript(parent.decodedChildren)
                            else -> NOfK(parent.requiredCount, parent.decodedChildren)
                        }
                }
            }
        }

        @JvmSynthetic
        internal fun encodeNativeScriptIterative(root: CardanoNativeScript): CborArray {
            val stack = ArrayDeque<EncodeFrame>()
            var current: CardanoNativeScript = root
            while (true) {
                var completed: CborArray =
                    when (current) {
                        is All -> {
                            if (current.scripts.isEmpty()) {
                                CborArray(mutableListOf(CborInteger(1), CborArray()))
                            } else {
                                stack.addLast(EncodeFrame(1, 0L, current.scripts, ArrayList(current.scripts.size), nextIndex = 1))
                                current = current.scripts[0]
                                continue
                            }
                        }
                        is AnyScript -> {
                            if (current.scripts.isEmpty()) {
                                CborArray(mutableListOf(CborInteger(2), CborArray()))
                            } else {
                                stack.addLast(EncodeFrame(2, 0L, current.scripts, ArrayList(current.scripts.size), nextIndex = 1))
                                current = current.scripts[0]
                                continue
                            }
                        }
                        is NOfK -> {
                            if (current.scripts.isEmpty()) {
                                CborArray(mutableListOf(CborInteger(3), CborInteger(current.requiredCount), CborArray()))
                            } else {
                                stack.addLast(
                                    EncodeFrame(3, current.requiredCount, current.scripts, ArrayList(current.scripts.size), nextIndex = 1),
                                )
                                current = current.scripts[0]
                                continue
                            }
                        }
                        is PubKey,
                        is InvalidBefore,
                        is InvalidHereafter,
                        is RequireGuard,
                        -> current.toDataItem()
                    }

                while (true) {
                    if (stack.isEmpty()) return completed
                    val parent = stack.last()
                    parent.encodedChildren.add(completed)
                    if (parent.nextIndex < parent.children.size) {
                        current = parent.children[parent.nextIndex++]
                        break
                    }
                    stack.removeLast()
                    completed =
                        when (parent.kind) {
                            1 -> CborArray(mutableListOf(CborInteger(1), CborArray(parent.encodedChildren)))
                            2 -> CborArray(mutableListOf(CborInteger(2), CborArray(parent.encodedChildren)))
                            else ->
                                CborArray(
                                    mutableListOf(
                                        CborInteger(3),
                                        CborInteger(parent.requiredCount),
                                        CborArray(parent.encodedChildren),
                                    ),
                                )
                        }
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
 * Multi-era Cardano `script` union (`script = [0, native_script // 1..4, plutus_v1..v4_script]`),
 * used inside `script_ref = #6.24(bytes .cbor script)`.
 */
public sealed class CardanoScript {
    public abstract fun toDataItem(): CborArray

    public class Native(
        public val script: CardanoNativeScript,
    ) : CardanoScript() {
        override fun toDataItem(): CborArray = CborArray(mutableListOf(CborInteger(0), script.toDataItem()))

        override fun equals(other: Any?): Boolean = this === other || (other is Native && script == other.script)

        override fun hashCode(): Int = script.hashCode()
    }

    public class Plutus(
        public val language: PlutusLanguage,
        scriptBytes: ByteArray,
    ) : CardanoScript() {
        private val rawScriptBytes = scriptBytes.copyOf()

        public fun scriptBytes(): ByteArray = rawScriptBytes.copyOf()

        override fun toDataItem(): CborArray =
            CborArray(
                mutableListOf(
                    CborInteger((language.languageId + 1).toLong()),
                    CborByteString(LongByteBuffer.wrap(rawScriptBytes.copyOf())),
                ),
            )

        override fun equals(other: Any?): Boolean =
            this === other || (other is Plutus && language == other.language && rawScriptBytes.contentEquals(other.rawScriptBytes))

        override fun hashCode(): Int = 31 * language.hashCode() + rawScriptBytes.contentHashCode()
    }

    public companion object {
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeScriptRefTag24(
            item: CborDataItem,
            era: CardanoEra = CardanoEra.DIJKSTRA,
        ): KeepRaw<CardanoScript> = CardanoStreamDecoders.decodeScriptRefTag24SinglePass(item, era)

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun fromDataItem(
            item: CborDataItem,
            era: CardanoEra = CardanoEra.DIJKSTRA,
        ): CardanoScript {
            val arr = requireArray(item, "CardanoScript", minSize = 2, maxSize = 2)
            return when (val tag = requireUint(arr[0], "CardanoScript.tag").toInt()) {
                0 -> Native(CardanoNativeScript.fromDataItem(arr[1], era))
                in 1..4 -> {
                    val lang = PlutusLanguage.fromLanguageId(tag - 1, era)
                    Plutus(lang, requireBytes(arr[1], "CardanoScript.${lang.name}"))
                }
                else -> throw CborException("Invalid CardanoScript tag $tag (expected 0..4)")
            }
        }
    }
}

/**
 * Cardano `redeemer_tag` (`0..5` in Conway; `0..6` in Dijkstra adding `6 = guarding`).
 */
public enum class RedeemerTag(
    public val tagId: Int,
) {
    SPEND(0),
    MINT(1),
    CERT(2),
    REWARD(3),
    VOTING(4),
    PROPOSING(5),
    GUARDING(6), ;

    public companion object {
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
 * Plutus execution units `ex_units = [mem : 0 .. max_int64, steps : 0 .. max_int64]`.
 */
public data class ExUnits(
    val mem: Long,
    val steps: Long,
) {
    init {
        require(mem >= 0L) { "ExUnits.mem must be >= 0, got $mem" }
        require(steps >= 0L) { "ExUnits.steps must be >= 0, got $steps" }
    }

    public fun toDataItem(): CborArray = CborArray(mutableListOf(CborInteger(mem), CborInteger(steps)))

    public companion object {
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

    public companion object {
        /**
         * Decodes `redeemers` under [era] rules:
         * - `DIJKSTRA`: strictly requires non-empty map format `{ + [tag, index] => [data, ex_units] }`
         *   (flat array format was removed in `dijkstra.cddl`, and `tag = 6` guarding is enabled).
         * - `CONWAY`: accepts non-empty map format or non-empty flat array `[ + [tag, index, data, ex_units] ]`.
         * - `ALONZO..BABBAGE`: accepts flat array `[ * [tag, index, data, ex_units] ]`.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeRedeemers(
            item: CborDataItem,
            era: CardanoEra = CardanoEra.DIJKSTRA,
        ): List<CardanoRedeemer> =
            when (item) {
                is CborMap -> {
                    if (era < CardanoEra.CONWAY) {
                        throw CborException("Map-encoded redeemers require CONWAY or DIJKSTRA era, got $era")
                    }
                    if (item.isEmpty()) {
                        throw CborException("$era redeemers map must be non-empty")
                    }
                    val seenPointers = HashSet<Pair<RedeemerTag, Long>>(item.size)
                    item.entries.map { (keyItem, valItem) ->
                        val keyArr = requireArray(keyItem, "redeemer_key", minSize = 2, maxSize = 2)
                        val rTag = RedeemerTag.fromTagId(requireUint(keyArr[0], "redeemer.tag").toInt(), era)
                        val rIdx = requireUint32(keyArr[1], "redeemer.index")
                        if (!seenPointers.add(rTag to rIdx)) {
                            throw CborException("Duplicate redeemer pointer ($rTag, $rIdx) in $era redeemers map")
                        }
                        val valArr = requireArray(valItem, "redeemer_value", minSize = 2, maxSize = 2)
                        val pData = PlutusData.fromDataItem(valArr[0], era)
                        val units = ExUnits.fromDataItem(valArr[1])
                        CardanoRedeemer(rTag, rIdx, pData, units)
                    }
                }
                is CborArray -> {
                    if (era >= CardanoEra.DIJKSTRA) {
                        throw CborException("Dijkstra redeemers must use map format; flat array format was removed in dijkstra.cddl")
                    }
                    if (era == CardanoEra.CONWAY && item.isEmpty()) {
                        throw CborException("Conway redeemers array must be non-empty")
                    }
                    item.map { elem ->
                        val arr = requireArray(elem, "redeemer", minSize = 4, maxSize = 4)
                        val rTag = RedeemerTag.fromTagId(requireUint(arr[0], "redeemer.tag").toInt(), era)
                        val rIdx = requireUint32(arr[1], "redeemer.index")
                        val pData = PlutusData.fromDataItem(arr[2], era)
                        val units = ExUnits.fromDataItem(arr[3])
                        CardanoRedeemer(rTag, rIdx, pData, units)
                    }
                }
                else -> throw CborException("Expected CBOR map or array for redeemers, got ${item.majorType}")
            }
    }
}

/**
 * Era-aware `transaction_witness_set` decoder supporting Shelley..Dijkstra witness sets
 * (including Conway `nonempty_list` duplicate witnesses on keys `0, 1, 2, 4` regardless of `#6.258`,
 * Dijkstra key `8 : nonempty_set<plutus_v4_script>`, map-only `redeemers` with `guarding`,
 * and `nonempty_set` enforcement in Dijkstra across keys `0, 1, 2, 3, 4, 6, 7, 8`).
 */
public class CardanoWitnessSet
    @JvmOverloads
    constructor(
        public val era: CardanoEra,
        public val vkeyWitnessCount: Int = 0,
        public val nativeScripts: CborSet<CardanoNativeScript>? = null,
        public val bootstrapWitnessCount: Int = 0,
        public val plutusV1Scripts: CborSet<PlutusData.Bytes>? = null,
        public val plutusData: CborSet<PlutusData>? = null,
        public val redeemers: List<CardanoRedeemer> = emptyList(),
        public val plutusV2Scripts: CborSet<PlutusData.Bytes>? = null,
        public val plutusV3Scripts: CborSet<PlutusData.Bytes>? = null,
        public val plutusV4Scripts: CborSet<PlutusData.Bytes>? = null,
    ) {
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
                plutusV4Scripts == other.plutusV4Scripts
        }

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
            return result
        }

        public companion object {
            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun decode(
                bytes: ByteArray,
                era: CardanoEra = CardanoEra.DIJKSTRA,
            ): CardanoWitnessSet = CardanoStreamDecoders.decodeWitnessSetBytes(bytes, era)

            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun decode(
                bytes: ByteArray,
                config: CborDecoderConfig,
                era: CardanoEra = CardanoEra.DIJKSTRA,
                maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
            ): CardanoWitnessSet = CardanoStreamDecoders.decodeWitnessSetBytes(bytes, era, config, maxMessageBytes)

            @JvmStatic
            @Throws(CborException::class)
            public fun decode(
                bytes: ByteArray,
                era: CardanoEra,
                config: CborDecoderConfig,
            ): CardanoWitnessSet = CardanoStreamDecoders.decodeWitnessSetBytes(bytes, era, config)

            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun decode(
                buffer: LongByteBuffer,
                era: CardanoEra = CardanoEra.DIJKSTRA,
            ): CardanoWitnessSet = CardanoStreamDecoders.decodeWitnessSetBuffer(buffer, era)

            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun decode(
                buffer: LongByteBuffer,
                config: CborDecoderConfig,
                era: CardanoEra = CardanoEra.DIJKSTRA,
                maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
            ): CardanoWitnessSet = CardanoStreamDecoders.decodeWitnessSetBuffer(buffer, era, config, maxMessageBytes)

            @JvmStatic
            @Throws(CborException::class)
            public fun decode(
                buffer: LongByteBuffer,
                era: CardanoEra,
                config: CborDecoderConfig,
            ): CardanoWitnessSet = CardanoStreamDecoders.decodeWitnessSetBuffer(buffer, era, config)

            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun decodeFirst(
                bytes: ByteArray,
                era: CardanoEra = CardanoEra.DIJKSTRA,
            ): CardanoWitnessSet = CardanoStreamDecoders.decodeWitnessSetBytes(bytes, era, requireFullInput = false)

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

            @JvmStatic
            @Throws(CborException::class)
            public fun decodeFirst(
                bytes: ByteArray,
                era: CardanoEra,
                config: CborDecoderConfig,
            ): CardanoWitnessSet = CardanoStreamDecoders.decodeWitnessSetBytes(bytes, era, config, requireFullInput = false)

            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun decodeFirst(
                buffer: LongByteBuffer,
                era: CardanoEra = CardanoEra.DIJKSTRA,
            ): CardanoWitnessSet = CardanoStreamDecoders.decodeWitnessSetBuffer(buffer, era, requireFullInput = false)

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

            @JvmStatic
            @Throws(CborException::class)
            public fun decodeFirst(
                buffer: LongByteBuffer,
                era: CardanoEra,
                config: CborDecoderConfig,
            ): CardanoWitnessSet = CardanoStreamDecoders.decodeWitnessSetBuffer(buffer, era, config, requireFullInput = false)

            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun fromDataItem(
                item: CborDataItem,
                era: CardanoEra = CardanoEra.DIJKSTRA,
            ): CardanoWitnessSet {
                val map =
                    item as? CborMap
                        ?: throw CborException("$era transaction_witness_set must be a CBOR map, got ${item.majorType}")
                val enforceNonEmpty = era >= CardanoEra.CONWAY

                val vkeyWitsCount =
                    map[CborInteger(0)]?.let { raw ->
                        CardanoStreamDecoders.countVKeyWitnessesFromItem(raw, era, enforceNonEmpty)
                    } ?: 0
                val nativeScripts =
                    map[CborInteger(1)]?.let { raw ->
                        decodeWitnessSetOrList(raw, era, enforceNonEmpty) { elem ->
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
                val datums =
                    map[CborInteger(4)]?.let { raw ->
                        decodeWitnessSetOrList(raw, era, enforceNonEmpty) { elem ->
                            PlutusData.fromDataItem(elem, era)
                        }
                    }
                val redeemers = map[CborInteger(5)]?.let { CardanoRedeemer.decodeRedeemers(it, era) } ?: emptyList()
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

                return CardanoWitnessSet(
                    era = era,
                    vkeyWitnessCount = vkeyWitsCount,
                    nativeScripts = nativeScripts,
                    bootstrapWitnessCount = bootstrapWitsCount,
                    plutusV1Scripts = v1Scripts,
                    plutusData = datums,
                    redeemers = redeemers,
                    plutusV2Scripts = v2Scripts,
                    plutusV3Scripts = v3Scripts,
                    plutusV4Scripts = v4Scripts,
                )
            }

            private fun <T> decodeWitnessSetOrList(
                item: CborDataItem,
                era: CardanoEra,
                nonEmpty: Boolean,
                decoder: (CborDataItem) -> T,
            ): CborSet<T> {
                if (era >= CardanoEra.DIJKSTRA) {
                    return CborSet.fromDataItem(item, era, nonEmpty = nonEmpty) { decoder(it) }
                }
                val (elements, hasTag258) = decodeWitnessList(item, era, nonEmpty, decoder)
                return CborSet.create(LinkedHashSet(elements), hasTag258 = hasTag258)
            }

            private fun <T> decodeWitnessList(
                item: CborDataItem,
                era: CardanoEra,
                nonEmpty: Boolean,
                decoder: (CborDataItem) -> T,
            ): Pair<List<T>, Boolean> {
                // In Dijkstra CDDL, witness keys 0, 1, 2, 4 are `nonempty_set<a0> = #6.258([+ a0]) / [+ a0]` (no duplicates).
                // In Conway CDDL, keys 0, 1, 2, 4 are `nonempty_list<a0> = #6.258([+ a0]) / [+ a0]` (duplicates allowed
                // regardless of whether #6.258 is present or absent).
                // In Shelley..Babbage, witness lists are untagged `[* a0]` (Tag 258 forbidden, duplicates allowed).
                if (era >= CardanoEra.DIJKSTRA) {
                    val set = CborSet.fromDataItem(item, era, nonEmpty = nonEmpty) { decoder(it) }
                    return set.toList() to set.hasTag258
                }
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
                        false
                    }
                val arr = requireArray(item, "$era witness list")
                if (nonEmpty && arr.isEmpty()) {
                    throw CborException("$era witness nonempty_list must not be empty")
                }
                return arr.map(decoder) to hasTag258
            }
        }
    }

/**
 * Cardano `auxiliary_data` supporting Shelley raw `metadata`, Allegra `auxiliary_data_array`,
 * and Alonzo..Dijkstra `#6.259` `auxiliary_data_map` (including key `5 : [* plutus_v4_script]` in Dijkstra).
 */
public class CardanoAuxiliaryData
    @JvmOverloads
    constructor(
        public val metadata: CborMap?,
        public val nativeScripts: List<CardanoNativeScript> = emptyList(),
        public val plutusV1ScriptCount: Int = 0,
        public val plutusV2ScriptCount: Int = 0,
        public val plutusV3ScriptCount: Int = 0,
        public val plutusV4ScriptCount: Int = 0,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is CardanoAuxiliaryData) return false
            return metadata == other.metadata &&
                nativeScripts == other.nativeScripts &&
                plutusV1ScriptCount == other.plutusV1ScriptCount &&
                plutusV2ScriptCount == other.plutusV2ScriptCount &&
                plutusV3ScriptCount == other.plutusV3ScriptCount &&
                plutusV4ScriptCount == other.plutusV4ScriptCount
        }

        override fun hashCode(): Int {
            var result = metadata?.hashCode() ?: 0
            result = 31 * result + nativeScripts.hashCode()
            result = 31 * result + plutusV1ScriptCount
            result = 31 * result + plutusV2ScriptCount
            result = 31 * result + plutusV3ScriptCount
            result = 31 * result + plutusV4ScriptCount
            return result
        }

        public companion object {
            public const val AUXILIARY_DATA_MAP_TAG: Long = CborTag.EXPLICIT_MAP

            @JvmStatic
            @JvmOverloads
            @Throws(CborException::class)
            public fun fromDataItem(
                item: CborDataItem,
                era: CardanoEra = CardanoEra.DIJKSTRA,
            ): CardanoAuxiliaryData {
                val tag = item.tag
                if (tag != null) {
                    if (tag.ulongValue != AUXILIARY_DATA_MAP_TAG.toULong() || tag.tag != null) {
                        throw CborException("Unexpected CBOR tag on auxiliary_data: $tag (expected #6.259)")
                    }
                    val map = item as? CborMap ?: throw CborException("auxiliary_data_map (#6.259) must wrap a CBOR map")
                    val meta =
                        map[CborInteger(0)]?.let {
                            val rawMeta = it as? CborMap ?: throw CborException("auxiliary_data_map.metadata must be a map")
                            Cbor.detachRawSlice(rawMeta)
                        }
                    val native =
                        map[CborInteger(1)]?.let { arr ->
                            requireArray(arr, "auxiliary_data_map.native_scripts").map { CardanoNativeScript.fromDataItem(it, era) }
                        } ?: emptyList()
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
                    return CardanoAuxiliaryData(meta, native, v1, v2, v3, v4)
                }
                return when (item) {
                    is CborMap -> CardanoAuxiliaryData(metadata = Cbor.detachRawSlice(item))
                    is CborArray -> {
                        val arr = requireArray(item, "auxiliary_data_array", minSize = 2, maxSize = 2)
                        val meta =
                            if (isCborNull(arr[0])) {
                                null
                            } else {
                                val rawMeta = arr[0] as? CborMap ?: throw CborException("auxiliary_data_array[0] must be metadata map or nil")
                                Cbor.detachRawSlice(rawMeta)
                            }
                        val native = requireArray(arr[1], "auxiliary_data_array[1]").map { CardanoNativeScript.fromDataItem(it, era) }
                        CardanoAuxiliaryData(metadata = meta, nativeScripts = native)
                    }
                    else -> throw CborException("Invalid auxiliary_data CBOR type: ${item.majorType}")
                }
            }

            private fun countByteScripts(
                item: CborDataItem?,
                context: String,
            ): Int {
                if (item == null) return 0
                val arr = requireArray(item, context)
                for (elem in arr) {
                    CardanoStreamDecoders.requireByteStringLength(elem, context, expectedSize = null)
                }
                return arr.size
            }
        }
    }

/**
 * Dijkstra `sub_transaction_body` (`dijkstra.cddl` lines 832–852), enforcing that top-level-only fields
 * (`2` fee, `13/16/17` collateral, `23` nested `sub_transactions`, `27` `starting_account_balance_intervals`)
 * are absent while supporting `guards`, `required_top_level_guards`, `direct_deposits`, and `account_balance_intervals`.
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
    public val requiredTopLevelGuards: Map<CardanoCredential, PlutusData?>?,
    public val directDeposits: Map<String, BigInteger>?,
    public val accountBalanceIntervals: Map<String, AccountBalanceInterval>?,
    /** Unmodifiable view of all integer-keyed CBOR entries present in the `sub_transaction_body` map. */
    public val rawFields: Map<Long, CborDataItem>,
    @Suppress("UNUSED_PARAMETER")
    trustedMarker: Boolean,
) {
    @JvmOverloads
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
        networkId = networkId,
        referenceInputs = referenceInputs,
        currentTreasuryValue = currentTreasuryValue,
        treasuryDonation = treasuryDonation,
        governanceThreshold = governanceThreshold,
        requiredTopLevelGuards = requiredTopLevelGuards,
        directDeposits = directDeposits,
        accountBalanceIntervals = accountBalanceIntervals,
        rawFields = if (rawFields.isEmpty()) emptyMap() else Collections.unmodifiableMap(LinkedHashMap(rawFields)),
        trustedMarker = true,
    )

    /** Unsigned 64-bit view of [ttl] (`0..2^64-1`). */
    @get:JvmName("getTtlU64")
    public val ttlU64: ULong?
        get() = ttl?.toULong()

    /** Unsigned 64-bit view of [validityIntervalStart] (`0..2^64-1`). */
    @get:JvmName("getValidityIntervalStartU64")
    public val validityIntervalStartU64: ULong?
        get() = validityIntervalStart?.toULong()

    /** Unsigned 64-bit view of [currentTreasuryValue] (`0..2^64-1`). */
    @get:JvmName("getCurrentTreasuryValueU64")
    public val currentTreasuryValueU64: ULong?
        get() = currentTreasuryValue?.toLong()?.toULong()

    /** Unsigned 64-bit view of [treasuryDonation] (`1..2^64-1`). */
    @get:JvmName("getTreasuryDonationU64")
    public val treasuryDonationU64: ULong?
        get() = treasuryDonation?.toLong()?.toULong()

    public fun scriptDataHash(): ByteArray? = scriptDataHashBytes?.copyOf()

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
            requiredTopLevelGuards == other.requiredTopLevelGuards &&
            directDeposits == other.directDeposits &&
            accountBalanceIntervals == other.accountBalanceIntervals &&
            rawFields == other.rawFields
    }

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
        result = 31 * result + (requiredTopLevelGuards?.hashCode() ?: 0)
        result = 31 * result + (directDeposits?.hashCode() ?: 0)
        result = 31 * result + (accountBalanceIntervals?.hashCode() ?: 0)
        result = 31 * result + rawFields.hashCode()
        return result
    }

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
                requiredTopLevelGuards = requiredTopLevelGuards,
                directDeposits = directDeposits,
                accountBalanceIntervals = accountBalanceIntervals,
                rawFields = rawFields,
                trustedMarker = true,
            )

        @JvmStatic
        @Throws(CborException::class)
        public fun fromDataItem(item: CborDataItem): DijkstraSubTxBody {
            val map =
                item as? CborMap
                    ?: throw CborException("Dijkstra sub_transaction_body must be a CBOR map, got ${item.majorType}")
            for (forbiddenKey in FORBIDDEN_TOP_LEVEL_KEYS) {
                if (map.containsKey(CborInteger(forbiddenKey))) {
                    throw CborException("Dijkstra sub_transaction_body forbids top-level key $forbiddenKey")
                }
            }
            val era = CardanoEra.DIJKSTRA
            val inputsItem = map[CborInteger(0)] ?: throw CborException("sub_transaction_body missing required key 0 (inputs)")
            val outputsItem = map[CborInteger(1)] ?: throw CborException("sub_transaction_body missing required key 1 (outputs)")

            val inputs = CborSet.fromDataItem(inputsItem, era, nonEmpty = false) { CardanoTxInput.fromDataItem(it) }
            val outputs = requireArray(outputsItem, "sub_transaction_body.outputs").map { CardanoTxOutput.fromDataItem(it, era) }
            val ttl = map[CborInteger(3)]?.let { requireUint(it, "sub_transaction_body.ttl") }
            val validityStart = map[CborInteger(8)]?.let { requireUint(it, "sub_transaction_body.validity_interval_start") }
            val scriptDataHash = map[CborInteger(11)]?.let { requireBytes(it, "sub_transaction_body.script_data_hash", 32) }
            val guards = map[CborInteger(14)]?.let { decodeDijkstraGuards(it, era).first }
            val networkId =
                map[CborInteger(15)]?.let {
                    val net = requireUint(it, "sub_transaction_body.network_id").toInt()
                    if (net != 0 && net != 1) throw CborException("Invalid network_id $net (expected 0 or 1)")
                    net
                }
            val refInputs =
                map[CborInteger(18)]?.let {
                    CborSet.fromDataItem(it, era, nonEmpty = true) { elem -> CardanoTxInput.fromDataItem(elem) }
                }
            val govThreshold =
                (map[CborInteger(20)] as? CborArray)
                    ?.firstOrNull()
                    ?.let { proposal -> (proposal as? CborArray)?.getOrNull(2) }
                    ?.takeIf { it.tag?.ulongValue == CborTag.RATIONAL.toULong() }
                    ?.let { UnitInterval.fromDataItem(it, era) }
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
                requiredTopLevelGuards = reqTopGuards,
                directDeposits = directDeposits,
                accountBalanceIntervals = balanceIntervals,
                rawFields = extractRawFields(map),
                trustedMarker = true,
            )
        }
    }
}

/**
 * Dijkstra `sub_transaction = [sub_transaction_body, transaction_witness_set, auxiliary_data / nil]`.
 */
public class DijkstraSubTransaction(
    public val body: KeepRaw<DijkstraSubTxBody>,
    public val witnessSet: CardanoWitnessSet,
    public val auxiliaryData: KeepRaw<CardanoAuxiliaryData>?,
) {
    override fun equals(other: Any?): Boolean =
        this === other ||
            (
                other is DijkstraSubTransaction &&
                    body == other.body &&
                    witnessSet == other.witnessSet &&
                    auxiliaryData == other.auxiliaryData
            )

    override fun hashCode(): Int {
        var result = body.hashCode()
        result = 31 * result + witnessSet.hashCode()
        result = 31 * result + (auxiliaryData?.hashCode() ?: 0)
        return result
    }

    public companion object {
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
 * Dijkstra `leios_certificate = [signers : bytes .size (0 .. 8192), signature : bytes .size 48]`.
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

        public fun signersBitfield(): ByteArray = signersBytes.copyOf()

        public fun signature(): ByteArray = signatureBytes.copyOf()

        public fun toDataItem(): CborArray =
            CborArray(
                mutableListOf(
                    CborByteString(LongByteBuffer.wrap(signersBytes.copyOf())),
                    CborByteString(LongByteBuffer.wrap(signatureBytes.copyOf())),
                ),
            )

        override fun equals(other: Any?): Boolean =
            this === other ||
                (
                    other is LeiosCertificate &&
                        signersBytes.contentEquals(other.signersBytes) &&
                        signatureBytes.contentEquals(other.signatureBytes)
                )

        override fun hashCode(): Int = 31 * signersBytes.contentHashCode() + signatureBytes.contentHashCode()

        public companion object {
            public const val MAX_SIGNERS_BYTES: Int = 8192
            public const val SIGNATURE_BYTES: Int = 48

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
 * Dijkstra top-level transaction supporting both `dijkstra.cddl` wire layouts:
 * - `block_transaction = [transaction_body, transaction_witness_set, auxiliary_data / nil, bool]`
 *   (trailing `is_valid` boolean at index 3, set by the block producer; may be `true` or `false`).
 * - `mempool_transaction = [transaction_body, transaction_witness_set, auxiliary_data / nil]
 *   / [transaction_body, transaction_witness_set, true, auxiliary_data / nil]`
 *   (3-element preferred encoding without `is_valid`, or legacy 4-element encoding where `is_valid` MUST be `true`).
 */
public class DijkstraTransaction(
    public val body: KeepRaw<CardanoTxBody>,
    public val witnessSet: CardanoWitnessSet,
    public val auxiliaryData: KeepRaw<CardanoAuxiliaryData>?,
    public val isValid: Boolean,
) {
    public fun toCardanoTransaction(): CardanoTransaction =
        CardanoTransaction(
            era = CardanoEra.DIJKSTRA,
            body = body,
            witnessSet = witnessSet,
            auxiliaryData = auxiliaryData,
            isValid = isValid,
        )

    override fun equals(other: Any?): Boolean =
        this === other ||
            (
                other is DijkstraTransaction &&
                    body == other.body &&
                    witnessSet == other.witnessSet &&
                    auxiliaryData == other.auxiliaryData &&
                    isValid == other.isValid
            )

    override fun hashCode(): Int {
        var result = body.hashCode()
        result = 31 * result + witnessSet.hashCode()
        result = 31 * result + (auxiliaryData?.hashCode() ?: 0)
        result = 31 * result + isValid.hashCode()
        return result
    }

    public companion object {
        @JvmStatic
        @Throws(CborException::class)
        public fun decodeBlockTransaction(bytes: ByteArray): KeepRaw<DijkstraTransaction> =
            CardanoStreamDecoders.decodeDijkstraBlockTransactionKeepRaw(bytes)

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeBlockTransaction(
            bytes: ByteArray,
            config: CborDecoderConfig,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): KeepRaw<DijkstraTransaction> =
            CardanoStreamDecoders.decodeDijkstraBlockTransactionKeepRaw(bytes, config, maxMessageBytes)

        @JvmStatic
        @Throws(CborException::class)
        public fun decodeBlockTransaction(buffer: LongByteBuffer): KeepRaw<DijkstraTransaction> =
            CardanoStreamDecoders.decodeDijkstraBlockTransactionKeepRaw(buffer)

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeBlockTransaction(
            buffer: LongByteBuffer,
            config: CborDecoderConfig,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): KeepRaw<DijkstraTransaction> =
            CardanoStreamDecoders.decodeDijkstraBlockTransactionKeepRaw(buffer, config, maxMessageBytes)

        @JvmStatic
        @Throws(CborException::class)
        public fun decodeFirstBlockTransaction(bytes: ByteArray): KeepRaw<DijkstraTransaction> =
            CardanoStreamDecoders.decodeDijkstraBlockTransactionKeepRaw(bytes, requireFullInput = false)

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

        @JvmStatic
        @Throws(CborException::class)
        public fun decodeFirstBlockTransaction(buffer: LongByteBuffer): KeepRaw<DijkstraTransaction> =
            CardanoStreamDecoders.decodeDijkstraBlockTransactionKeepRaw(buffer, requireFullInput = false)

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

        @JvmStatic
        @Throws(CborException::class)
        public fun decodeMempoolTransaction(bytes: ByteArray): KeepRaw<DijkstraTransaction> =
            CardanoStreamDecoders.decodeDijkstraMempoolTransactionKeepRaw(bytes)

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeMempoolTransaction(
            bytes: ByteArray,
            config: CborDecoderConfig,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): KeepRaw<DijkstraTransaction> =
            CardanoStreamDecoders.decodeDijkstraMempoolTransactionKeepRaw(bytes, config, maxMessageBytes)

        @JvmStatic
        @Throws(CborException::class)
        public fun decodeMempoolTransaction(buffer: LongByteBuffer): KeepRaw<DijkstraTransaction> =
            CardanoStreamDecoders.decodeDijkstraMempoolTransactionKeepRaw(buffer)

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeMempoolTransaction(
            buffer: LongByteBuffer,
            config: CborDecoderConfig,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): KeepRaw<DijkstraTransaction> =
            CardanoStreamDecoders.decodeDijkstraMempoolTransactionKeepRaw(buffer, config, maxMessageBytes)

        @JvmStatic
        @Throws(CborException::class)
        public fun decodeFirstMempoolTransaction(bytes: ByteArray): KeepRaw<DijkstraTransaction> =
            CardanoStreamDecoders.decodeDijkstraMempoolTransactionKeepRaw(bytes, requireFullInput = false)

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

        @JvmStatic
        @Throws(CborException::class)
        public fun decodeFirstMempoolTransaction(buffer: LongByteBuffer): KeepRaw<DijkstraTransaction> =
            CardanoStreamDecoders.decodeDijkstraMempoolTransactionKeepRaw(buffer, requireFullInput = false)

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
 */
public class DijkstraBlockBody(
    public val transactions: List<KeepRaw<DijkstraTransaction>>,
    public val leiosCertificate: LeiosCertificate?,
    perasCertificate: ByteArray?,
) {
    private val perasCertBytes = perasCertificate?.copyOf()

    public fun perasCertificate(): ByteArray? = perasCertBytes?.copyOf()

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

    override fun hashCode(): Int {
        var result = transactions.hashCode()
        result = 31 * result + (leiosCertificate?.hashCode() ?: 0)
        result = 31 * result + (perasCertBytes?.contentHashCode() ?: 0)
        return result
    }

    public companion object {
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
 */
public class DijkstraBlock(
    public val header: KeepRaw<ShelleyFamilyBlockHeader>,
    public val blockBody: DijkstraBlockBody,
) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is DijkstraBlock && header == other.header && blockBody == other.blockBody)

    override fun hashCode(): Int = 31 * header.hashCode() + blockBody.hashCode()

    public companion object {
        public const val HFC_BLOCK_TAG: Int = 8

        @JvmStatic
        @Throws(CborException::class)
        public fun decode(bytes: ByteArray): KeepRaw<DijkstraBlock> =
            decode(bytes, CardanoEra.DIJKSTRA.readerDecoderConfig)

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decode(
            bytes: ByteArray,
            config: CborDecoderConfig,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): KeepRaw<DijkstraBlock> = CardanoStreamDecoders.decodeDijkstraBlockKeepRaw(bytes, config, maxMessageBytes)

        @JvmStatic
        @Throws(CborException::class)
        public fun decode(buffer: LongByteBuffer): KeepRaw<DijkstraBlock> =
            decode(buffer, CardanoEra.DIJKSTRA.readerDecoderConfig)

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decode(
            buffer: LongByteBuffer,
            config: CborDecoderConfig,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): KeepRaw<DijkstraBlock> = CardanoStreamDecoders.decodeDijkstraBlockKeepRaw(buffer, config, maxMessageBytes)

        @JvmStatic
        @Throws(CborException::class)
        public fun decodeFirst(bytes: ByteArray): KeepRaw<DijkstraBlock> =
            decodeFirst(bytes, CardanoEra.DIJKSTRA.readerDecoderConfig)

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirst(
            bytes: ByteArray,
            config: CborDecoderConfig,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): KeepRaw<DijkstraBlock> =
            CardanoStreamDecoders.decodeDijkstraBlockKeepRaw(bytes, config, maxMessageBytes, requireFullInput = false)

        @JvmStatic
        @Throws(CborException::class)
        public fun decodeFirst(buffer: LongByteBuffer): KeepRaw<DijkstraBlock> =
            decodeFirst(buffer, CardanoEra.DIJKSTRA.readerDecoderConfig)

        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decodeFirst(
            buffer: LongByteBuffer,
            config: CborDecoderConfig,
            maxMessageBytes: Long = config.streamConstraints.maxDocumentBytes,
        ): KeepRaw<DijkstraBlock> =
            CardanoStreamDecoders.decodeDijkstraBlockKeepRaw(buffer, config, maxMessageBytes, requireFullInput = false)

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
    val array = item as? CborArray ?: throw CborException("guards requires a CBOR array, got ${item.majorType}")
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
                credSet.add(CardanoCredential.KeyHash(hashBytes))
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
    val map = item as? CborMap ?: throw CborException("required_top_level_guards must be a CBOR map, got ${item.majorType}")
    if (map.isEmpty()) {
        throw CborException("Dijkstra required_top_level_guards ({+ credential => plutus_data / nil}) must be non-empty")
    }
    val out = LinkedHashMap<CardanoCredential, PlutusData?>(map.size)
    for ((k, v) in map) {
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
    val map = item as? CborMap ?: throw CborException("direct_deposits must be a CBOR map, got ${item.majorType}")
    if (map.isEmpty()) {
        throw CborException("Dijkstra direct_deposits ({+ reward_account => coin}) must be non-empty")
    }
    val out = LinkedHashMap<String, BigInteger>(map.size)
    for ((k, v) in map) {
        val rewardAccountHex = requireBytes(k, "direct_deposits.rewardAccount").toHexString()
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
    val map = item as? CborMap ?: throw CborException("$context must be a CBOR map, got ${item.majorType}")
    if (map.isEmpty()) {
        throw CborException("Dijkstra $context ({+ reward_account => account_balance_interval}) must be non-empty")
    }
    val out = LinkedHashMap<String, AccountBalanceInterval>(map.size)
    for ((k, v) in map) {
        val rewardAccountHex = requireBytes(k, "$context.rewardAccount").toHexString()
        if (out.containsKey(rewardAccountHex)) {
            throw CborException("Duplicate reward_account in $context: $rewardAccountHex")
        }
        out[rewardAccountHex] = AccountBalanceInterval.fromDataItem(v)
    }
    return out
}
