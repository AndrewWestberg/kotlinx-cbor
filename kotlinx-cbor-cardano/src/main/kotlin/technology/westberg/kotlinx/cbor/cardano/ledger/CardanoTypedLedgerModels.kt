package technology.westberg.kotlinx.cbor.cardano.ledger

import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.cardano.CardanoEra
import technology.westberg.kotlinx.cbor.cardano.UnitInterval
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborTextString
import java.math.BigInteger

/**
 * Typed Cardano `multiasset<positive_coin>` value map for transaction outputs (`Mary` through `Dijkstra`),
 * matching Pallas `Multiasset<PositiveCoin>` and Bloxbean `MultiAsset`.
 *
 * Maps 28-byte lowercase hexadecimal policy IDs (`56` hex characters) to non-empty inner maps of
 * `0..32`-byte lowercase hexadecimal asset names (`0..64` hex characters) and strictly positive
 * unsigned 64-bit quantities (`1` through `2^64 - 1`).
 *
 * @property policies Unmodifiable outer and inner maps from lowercase hex policy ID to lowercase hex asset name and positive token quantity.
 */
public class CardanoMultiAsset private constructor(
    public val policies: Map<String, Map<String, BigInteger>>,
    @Suppress("UNUSED_PARAMETER")
    trustedMarker: Boolean,
) {
    /**
     * Creates a validated [CardanoMultiAsset] from a map of hexadecimal policy IDs to hexadecimal asset-name quantities.
     *
     * An empty outer `policies` map is permitted (matching `Mary` through `Conway` ledger decoding where an empty
     * `{}` multi-asset map may appear on-chain); every present policy entry must map to a non-empty asset map with
     * strictly positive quantities.
     *
     * @param policies Map of 28-byte hex policy IDs to non-empty maps of `0..32`-byte hex asset names and `positive_coin` (`1..2^64 - 1`) quantities.
     * @throws CborException If any inner asset map is empty, any hex key has an invalid byte length or characters, or any quantity is outside `1..2^64 - 1`.
     */
    @Throws(CborException::class)
    public constructor(
        policies: Map<String, Map<String, BigInteger>>,
    ) : this(CardanoLedgerValidation.normalizeAndValidateMultiAssetPolicies(policies), true)

    /** Number of distinct minting policy IDs in [policies]. */
    public val size: Int
        get() = policies.size

    /**
     * Returns the unmodifiable set of 28-byte lowercase hexadecimal policy IDs in wire/insertion order.
     *
     * @return Unmodifiable set of lowercase hex policy IDs.
     */
    public fun policyIds(): Set<String> = policies.keys

    /**
     * Looks up the unmodifiable asset-name-to-quantity map for [policyIdHex] (case-insensitive).
     *
     * @param policyIdHex 28-byte hexadecimal policy ID.
     * @return Unmodifiable map of lowercase hex asset names to quantities, or `null` if absent.
     */
    public fun assets(policyIdHex: String): Map<String, BigInteger>? =
        policies[CardanoLedgerValidation.lowercaseAsciiHexIfNeeded(policyIdHex)]

    /**
     * Looks up the token quantity for [policyIdHex] and [assetNameHex] (case-insensitive).
     *
     * @param policyIdHex 28-byte hexadecimal policy ID.
     * @param assetNameHex `0..32`-byte hexadecimal asset name.
     * @return Positive token quantity, or `null` if the policy or asset is absent.
     */
    public fun getQuantity(
        policyIdHex: String,
        assetNameHex: String,
    ): BigInteger? =
        assets(policyIdHex)?.get(CardanoLedgerValidation.lowercaseAsciiHexIfNeeded(assetNameHex))

    /**
     * Looks up the token quantity for raw [policyId] (`28` bytes) and [assetName] (`0..32` bytes).
     *
     * @param policyId Raw 28-byte policy ID.
     * @param assetName Raw `0..32`-byte asset name.
     * @return Positive token quantity, or `null` if the policy or asset is absent.
     */
    public fun getQuantity(
        policyId: ByteArray,
        assetName: ByteArray,
    ): BigInteger? =
        policies[CardanoLedgerValidation.fastHexLower(policyId)]
            ?.get(CardanoLedgerValidation.fastHexLower(assetName))

    /**
     * Converts this multi-asset bundle into an untagged [CborMap] preserving policy and asset insertion order.
     *
     * @return Newly constructed [CborMap] encoding `{ + policy_id => { + asset_name => positive_coin } }`.
     */
    public fun toCborMap(): CborMap {
        val outer = LinkedHashMap<CborDataItem, CborDataItem>(policies.size)
        for ((policyHex, innerMap) in policies) {
            val inner = LinkedHashMap<CborDataItem, CborDataItem>(innerMap.size)
            for ((assetHex, qty) in innerMap) {
                inner[CborByteString(LongByteBuffer.wrap(assetHex.hexToByteArray()))] = CborInteger(qty)
            }
            outer[CborByteString(LongByteBuffer.wrap(policyHex.hexToByteArray()))] = CborMap(inner)
        }
        return CborMap(outer)
    }

    /**
     * Converts this multi-asset bundle into its CBOR [CborDataItem] representation ([toCborMap]).
     *
     * @return [CborMap] representing this multi-asset bundle.
     */
    public fun toDataItem(): CborMap = toCborMap()

    /**
     * Compares this [CardanoMultiAsset] to [other] by [policies] equality.
     *
     * @param other Object to compare against.
     * @return `true` if [other] is a [CardanoMultiAsset] with equal [policies], or `false` otherwise.
     */
    override fun equals(other: Any?): Boolean =
        this === other || (other is CardanoMultiAsset && policies == other.policies)

    /**
     * Computes a hash code consistent with [equals] from [policies].
     *
     * @return Hash code for this [CardanoMultiAsset].
     */
    override fun hashCode(): Int = policies.hashCode()

    /**
     * Returns a human-readable summary of this [CardanoMultiAsset].
     *
     * @return String representation containing [policies].
     */
    override fun toString(): String = "CardanoMultiAsset(policies=$policies)"

    /** Factory and CBOR decoding helpers for [CardanoMultiAsset]. */
    public companion object {
        @JvmSynthetic
        internal fun trusted(ownedPolicies: Map<String, Map<String, BigInteger>>): CardanoMultiAsset =
            CardanoMultiAsset(ownedPolicies, true)

        /**
         * Decodes a parsed `multiasset<positive_coin>` [CborDataItem] under [era] ledger rules.
         *
         * Follows `cardano-ledger-mary` `decodeMultiAsset` semantics:
         * - `Mary` through `Babbage`: permits empty outer maps, prunes empty inner maps and `0` quantities.
         * - `Conway`: permits an empty outer map `{}` while rejecting empty inner maps and `0` quantities.
         * - `Dijkstra`: rejects empty outer maps, empty inner maps, and `0` quantities.
         *
         * @param item Untagged CBOR map representing `multiasset<positive_coin>`.
         * @param era Target ledger era governing emptiness, zero-pruning, and duplicate map-key handling (defaults to [CardanoEra.CONWAY]).
         * @return Decoded [CardanoMultiAsset].
         * @throws CborException If [item] is tagged, violates [era] emptiness or zero-quantity rules, has non-28-byte policy IDs,
         * `> 32`-byte asset names, negative or non-`uint64` quantities, or duplicate keys when [era] rejects duplicates.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun fromDataItem(
            item: CborDataItem,
            era: CardanoEra = CardanoEra.CONWAY,
        ): CardanoMultiAsset = CardanoLedgerValidation.decodeMultiAssetFromItem(item, era.decoderConfig.duplicateMapKeyPolicy, era).second

        /**
         * Streams and validates a complete `multiasset<positive_coin>` CBOR payload from [bytes] under [era] rules
         * (empty outer maps permitted in `Mary` through `Conway` and rejected in `Dijkstra`; empty inner maps and
         * `0` quantities pruned in `Mary` through `Babbage` and rejected from `Conway` onward).
         *
         * @param bytes Complete CBOR-encoded `multiasset<positive_coin>` map bytes.
         * @param era Target ledger era governing emptiness, zero-pruning, and duplicate map-key handling (defaults to [CardanoEra.CONWAY]).
         * @return Decoded [CardanoMultiAsset].
         * @throws CborException If [bytes] is malformed, has trailing bytes, or violates [era] `multiasset<positive_coin>` rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decode(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.CONWAY,
        ): CardanoMultiAsset = CardanoLedgerValidation.decodeMultiAssetBytes(bytes, era)

        /**
         * Streams and validates a complete `multiasset<positive_coin>` CBOR payload from [buffer] under [era] rules
         * (empty outer maps permitted in `Mary` through `Conway` and rejected in `Dijkstra`; empty inner maps and
         * `0` quantities pruned in `Mary` through `Babbage` and rejected from `Conway` onward),
         * advancing `buffer.position()` to `buffer.limit()`.
         *
         * @param buffer Readable buffer containing a complete CBOR-encoded `multiasset<positive_coin>` map.
         * @param era Target ledger era governing emptiness, zero-pruning, and duplicate map-key handling (defaults to [CardanoEra.CONWAY]).
         * @return Decoded [CardanoMultiAsset].
         * @throws CborException If [buffer] is malformed, has trailing bytes, or violates [era] `multiasset<positive_coin>` rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decode(
            buffer: LongByteBuffer,
            era: CardanoEra = CardanoEra.CONWAY,
        ): CardanoMultiAsset = CardanoLedgerValidation.decodeMultiAssetBuffer(buffer, era)
    }
}

/**
 * Typed Cardano `mint = multiasset<nonZeroInt64>` model (`Mary` through `Dijkstra`, `transaction_body` key `9`),
 * matching Pallas `Mint = Multiasset<NonZeroInt>`.
 *
 * Maps 28-byte lowercase hexadecimal policy IDs (`56` hex characters) to non-empty inner maps of
 * `0..32`-byte lowercase hexadecimal asset names (`0..64` hex characters) and non-zero signed 64-bit
 * `Long` mint (positive) or burn (negative) quantities.
 *
 * @property policies Unmodifiable outer and inner maps from lowercase hex policy ID to lowercase hex asset name and non-zero `int64` quantity.
 */
public class CardanoMint private constructor(
    public val policies: Map<String, Map<String, Long>>,
    @Suppress("UNUSED_PARAMETER")
    trustedMarker: Boolean,
) {
    /**
     * Creates a validated [CardanoMint] from a map of hexadecimal policy IDs to hexadecimal asset-name signed quantities.
     *
     * An empty outer `policies` map is permitted (matching `Mary` through `Conway` ledger decoding where an empty
     * `{}` mint map may appear on-chain); every present policy entry must map to a non-empty asset map with
     * non-zero quantities.
     *
     * @param policies Map of 28-byte hex policy IDs to non-empty maps of `0..32`-byte hex asset names and non-zero `Long` quantities.
     * @throws CborException If any inner asset map is empty, any hex key has an invalid byte length or characters, or any quantity is `0L`.
     */
    @Throws(CborException::class)
    public constructor(
        policies: Map<String, Map<String, Long>>,
    ) : this(CardanoLedgerValidation.normalizeAndValidateMintPolicies(policies), true)

    /** Number of distinct minting policy IDs in [policies]. */
    public val size: Int
        get() = policies.size

    /**
     * Returns the unmodifiable set of 28-byte lowercase hexadecimal policy IDs in wire/insertion order.
     *
     * @return Unmodifiable set of lowercase hex policy IDs.
     */
    public fun policyIds(): Set<String> = policies.keys

    /**
     * Looks up the unmodifiable asset-name-to-signed-quantity map for [policyIdHex] (case-insensitive).
     *
     * @param policyIdHex 28-byte hexadecimal policy ID.
     * @return Unmodifiable map of lowercase hex asset names to non-zero signed `Long` quantities, or `null` if absent.
     */
    public fun assets(policyIdHex: String): Map<String, Long>? =
        policies[CardanoLedgerValidation.lowercaseAsciiHexIfNeeded(policyIdHex)]

    /**
     * Looks up the signed mint/burn quantity for [policyIdHex] and [assetNameHex] (case-insensitive).
     *
     * @param policyIdHex 28-byte hexadecimal policy ID.
     * @param assetNameHex `0..32`-byte hexadecimal asset name.
     * @return Non-zero signed 64-bit quantity, or `null` if the policy or asset is absent.
     */
    public fun getQuantity(
        policyIdHex: String,
        assetNameHex: String,
    ): Long? =
        assets(policyIdHex)?.get(CardanoLedgerValidation.lowercaseAsciiHexIfNeeded(assetNameHex))

    /**
     * Looks up the signed mint/burn quantity for raw [policyId] (`28` bytes) and [assetName] (`0..32` bytes).
     *
     * @param policyId Raw 28-byte policy ID.
     * @param assetName Raw `0..32`-byte asset name.
     * @return Non-zero signed 64-bit quantity, or `null` if the policy or asset is absent.
     */
    public fun getQuantity(
        policyId: ByteArray,
        assetName: ByteArray,
    ): Long? =
        policies[CardanoLedgerValidation.fastHexLower(policyId)]
            ?.get(CardanoLedgerValidation.fastHexLower(assetName))

    /**
     * Converts this mint bundle into an untagged [CborMap] preserving policy and asset insertion order.
     *
     * @return Newly constructed [CborMap] encoding `{ + policy_id => { + asset_name => nonZeroInt64 } }`.
     */
    public fun toCborMap(): CborMap {
        val outer = LinkedHashMap<CborDataItem, CborDataItem>(policies.size)
        for ((policyHex, innerMap) in policies) {
            val inner = LinkedHashMap<CborDataItem, CborDataItem>(innerMap.size)
            for ((assetHex, qty) in innerMap) {
                inner[CborByteString(LongByteBuffer.wrap(assetHex.hexToByteArray()))] = CborInteger(qty)
            }
            outer[CborByteString(LongByteBuffer.wrap(policyHex.hexToByteArray()))] = CborMap(inner)
        }
        return CborMap(outer)
    }

    /**
     * Converts this mint bundle into its CBOR [CborDataItem] representation ([toCborMap]).
     *
     * @return [CborMap] representing this mint bundle.
     */
    public fun toDataItem(): CborMap = toCborMap()

    /**
     * Compares this [CardanoMint] to [other] by [policies] equality.
     *
     * @param other Object to compare against.
     * @return `true` if [other] is a [CardanoMint] with equal [policies], or `false` otherwise.
     */
    override fun equals(other: Any?): Boolean =
        this === other || (other is CardanoMint && policies == other.policies)

    /**
     * Computes a hash code consistent with [equals] from [policies].
     *
     * @return Hash code for this [CardanoMint].
     */
    override fun hashCode(): Int = policies.hashCode()

    /**
     * Returns a human-readable summary of this [CardanoMint].
     *
     * @return String representation containing [policies].
     */
    override fun toString(): String = "CardanoMint(policies=$policies)"

    /** Factory and CBOR decoding helpers for [CardanoMint]. */
    public companion object {
        @JvmSynthetic
        internal fun trusted(ownedPolicies: Map<String, Map<String, Long>>): CardanoMint =
            CardanoMint(ownedPolicies, true)

        /**
         * Decodes a parsed `mint = multiasset<nonZeroInt64>` [CborDataItem] under [era] ledger rules.
         *
         * Follows `cardano-ledger-mary` `decodeMultiAsset` semantics:
         * - `Mary` through `Babbage`: permits empty outer maps, prunes empty inner maps and `0` quantities.
         * - `Conway`: permits an empty outer map `{}` while rejecting empty inner maps and `0` quantities.
         * - `Dijkstra`: rejects empty outer maps, empty inner maps, and `0` quantities.
         *
         * @param item Untagged CBOR map representing `mint`.
         * @param era Target ledger era governing emptiness, zero-pruning, and duplicate map-key handling (defaults to [CardanoEra.CONWAY]).
         * @return Decoded [CardanoMint].
         * @throws CborException If [item] is tagged, violates [era] emptiness or zero-quantity rules, has non-28-byte policy IDs,
         * `> 32`-byte asset names, out-of-range `int64` quantities, or duplicate keys when [era] rejects duplicates.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun fromDataItem(
            item: CborDataItem,
            era: CardanoEra = CardanoEra.CONWAY,
        ): CardanoMint = CardanoLedgerValidation.decodeMintFromItem(item, era.decoderConfig.duplicateMapKeyPolicy, era)

        /**
         * Streams and validates a complete `mint` CBOR payload from [bytes] under [era] rules
         * (empty outer maps permitted in `Mary` through `Conway` and rejected in `Dijkstra`; empty inner maps and
         * `0` quantities pruned in `Mary` through `Babbage` and rejected from `Conway` onward).
         *
         * @param bytes Complete CBOR-encoded `mint` map bytes.
         * @param era Target ledger era governing emptiness, zero-pruning, and duplicate map-key handling (defaults to [CardanoEra.CONWAY]).
         * @return Decoded [CardanoMint].
         * @throws CborException If [bytes] is malformed, has trailing bytes, or violates [era] `mint` rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decode(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.CONWAY,
        ): CardanoMint = CardanoLedgerValidation.decodeMintBytes(bytes, era)

        /**
         * Streams and validates a complete `mint` CBOR payload from [buffer] under [era] rules
         * (empty outer maps permitted in `Mary` through `Conway` and rejected in `Dijkstra`; empty inner maps and
         * `0` quantities pruned in `Mary` through `Babbage` and rejected from `Conway` onward),
         * advancing `buffer.position()` to `buffer.limit()`.
         *
         * @param buffer Readable buffer containing a complete CBOR-encoded `mint` map.
         * @param era Target ledger era governing emptiness, zero-pruning, and duplicate map-key handling (defaults to [CardanoEra.CONWAY]).
         * @return Decoded [CardanoMint].
         * @throws CborException If [buffer] is malformed, has trailing bytes, or violates [era] `mint` rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decode(
            buffer: LongByteBuffer,
            era: CardanoEra = CardanoEra.CONWAY,
        ): CardanoMint = CardanoLedgerValidation.decodeMintBuffer(buffer, era)
    }
}

/**
 * Typed Conway and Dijkstra governance `proposal_procedure = [deposit, reward_account, gov_action, anchor]`
 * model (`conway.cddl:L174-L216`, `transaction_body` key `20`), matching Pallas `ProposalProcedure`.
 *
 * Validates all 7 Conway/Dijkstra `gov_action` variants (`0` parameter change, `1` hard-fork initiation,
 * `2` treasury withdrawals, `3` no confidence, `4` update committee, `5` new constitution, `6` info action)
 * and extracts [committeeThreshold] at `gov_action[4]` (`proposal[2][4]`) for `update_committee` actions.
 *
 * @property deposit Raw 64-bit bits of the proposal deposit in lovelace (use [depositU64] or [depositBigInteger] for unsigned `uint64` range).
 * @property rewardAccountHex Lowercase 58-hex-character encoding of the 29-byte deposit-return `reward_account`.
 * @property govActionTag Governance action discriminant tag (`0` through `6`).
 * @property govAction Detached CBOR array representing `gov_action`.
 * @property committeeThreshold Quorum [UnitInterval] extracted from `gov_action[4]` when [govActionTag] is `4` (`update_committee`), or `null` otherwise.
 * @property anchorUrl Governance metadata anchor URL (`0` through `128` UTF-8 bytes).
 * @property anchorDataHashHex Lowercase 64-hex-character encoding of the 32-byte anchor data hash.
 */
public class CardanoProposalProcedure private constructor(
    public val deposit: Long,
    private val rewardAccountBytes: ByteArray,
    public val rewardAccountHex: String,
    public val govActionTag: Int,
    public val govAction: CborArray,
    public val committeeThreshold: UnitInterval?,
    public val anchorUrl: String,
    private val anchorDataHashBytes: ByteArray,
    public val anchorDataHashHex: String,
    @Suppress("UNUSED_PARAMETER")
    trustedMarker: Boolean,
) {
    /**
     * Creates a validated [CardanoProposalProcedure].
     *
     * @param deposit Raw 64-bit bits of the unsigned `uint64` lovelace deposit.
     * @param rewardAccount 29-byte deposit-return `reward_account` (defensively copied).
     * @param govAction CBOR array representing `gov_action` (validated under [CardanoEra.CONWAY] rules).
     * @param anchorUrl Anchor URL string (`0..128` UTF-8 bytes).
     * @param anchorDataHash 32-byte anchor metadata hash (defensively copied).
     * @throws CborException If `rewardAccount` is not 29 bytes, `anchorUrl` exceeds 128 UTF-8 bytes,
     * `anchorDataHash` is not 32 bytes, or `govAction` violates Conway/Dijkstra `gov_action` rules.
     */
    @Throws(CborException::class)
    public constructor(
        deposit: Long,
        rewardAccount: ByteArray,
        govAction: CborArray,
        anchorUrl: String,
        anchorDataHash: ByteArray,
    ) : this(
        deposit = deposit,
        rewardAccountBytes = rewardAccount.copyOf().also { CardanoLedgerValidation.validateRewardAccount(it, "CardanoProposalProcedure.rewardAccount") },
        rewardAccountHex = CardanoLedgerValidation.fastHexLower(rewardAccount),
        govActionTag = CardanoLedgerValidation.validateGovActionArray(govAction, CardanoEra.CONWAY).first,
        govAction = CardanoLedgerValidation.detachGovAction(govAction),
        committeeThreshold = CardanoLedgerValidation.validateGovActionArray(govAction, CardanoEra.CONWAY).second,
        anchorUrl = anchorUrl.also { CardanoLedgerValidation.validateAnchorUrl(it, "CardanoProposalProcedure.anchorUrl") },
        anchorDataHashBytes = anchorDataHash.copyOf().also { checkHashSize(it, 32, "CardanoProposalProcedure.anchorDataHash") },
        anchorDataHashHex = CardanoLedgerValidation.fastHexLower(anchorDataHash),
        trustedMarker = true,
    )

    /** Unsigned 64-bit view of [deposit] spanning `0` through `2^64 - 1`. */
    @get:JvmName("getDepositU64")
    public val depositU64: ULong
        get() = deposit.toULong()

    /** Arbitrary-precision unsigned `BigInteger` view of [deposit] spanning `0` through `2^64 - 1`. */
    public val depositBigInteger: BigInteger
        get() = CardanoLedgerValidation.ulongToBigInteger(deposit.toULong())

    /**
     * Returns a defensive copy of the 29-byte deposit-return `reward_account`.
     *
     * @return Fresh copy of the 29-byte reward account.
     */
    public fun rewardAccount(): ByteArray = rewardAccountBytes.copyOf()

    /**
     * Returns a defensive copy of the 32-byte governance anchor metadata hash.
     *
     * @return Fresh copy of the 32-byte anchor data hash.
     */
    public fun anchorDataHash(): ByteArray = anchorDataHashBytes.copyOf()

    /**
     * Converts this governance proposal procedure into its canonical 4-element CBOR array
     * `[deposit, reward_account, gov_action, [anchor_url, anchor_data_hash]]`.
     *
     * @return 4-element [CborArray] representing `proposal_procedure`.
     */
    public fun toDataItem(): CborArray =
        CborArray(
            mutableListOf(
                CborInteger(depositU64),
                CborByteString(LongByteBuffer.wrap(rewardAccountBytes.copyOf())),
                CardanoLedgerValidation.detachGovAction(govAction),
                CborArray(
                    mutableListOf(
                        CborTextString(anchorUrl),
                        CborByteString(LongByteBuffer.wrap(anchorDataHashBytes.copyOf())),
                    ),
                ),
            ),
        )

    /**
     * Compares this [CardanoProposalProcedure] to [other] across deposit, reward account, governance action, and anchor fields.
     *
     * @param other Object to compare against.
     * @return `true` if [other] is a [CardanoProposalProcedure] with equal fields, or `false` otherwise.
     */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CardanoProposalProcedure) return false
        return deposit == other.deposit &&
            rewardAccountBytes.contentEquals(other.rewardAccountBytes) &&
            govActionTag == other.govActionTag &&
            govAction == other.govAction &&
            committeeThreshold == other.committeeThreshold &&
            anchorUrl == other.anchorUrl &&
            anchorDataHashBytes.contentEquals(other.anchorDataHashBytes)
    }

    /**
     * Computes a hash code consistent with [equals] over all [CardanoProposalProcedure] fields.
     *
     * @return Hash code for this [CardanoProposalProcedure].
     */
    override fun hashCode(): Int {
        var result = deposit.hashCode()
        result = 31 * result + rewardAccountBytes.contentHashCode()
        result = 31 * result + govActionTag
        result = 31 * result + govAction.hashCode()
        result = 31 * result + (committeeThreshold?.hashCode() ?: 0)
        result = 31 * result + anchorUrl.hashCode()
        result = 31 * result + anchorDataHashBytes.contentHashCode()
        return result
    }

    /**
     * Returns a human-readable summary of this [CardanoProposalProcedure].
     *
     * @return Summary string with deposit, reward account, action tag, threshold, and anchor URL.
     */
    override fun toString(): String =
        "CardanoProposalProcedure(deposit=$depositU64, rewardAccount=$rewardAccountHex, govActionTag=$govActionTag, " +
            "committeeThreshold=$committeeThreshold, anchorUrl=$anchorUrl)"

    /** Factory and CBOR decoding helpers for [CardanoProposalProcedure]. */
    public companion object {
        /** Governance action tag `0`: `parameter_change_action`. */
        public const val ACTION_PARAMETER_CHANGE: Int = 0

        /** Governance action tag `1`: `hard_fork_initiation_action`. */
        public const val ACTION_HARD_FORK_INITIATION: Int = 1

        /** Governance action tag `2`: `treasury_withdrawals_action`. */
        public const val ACTION_TREASURY_WITHDRAWALS: Int = 2

        /** Governance action tag `3`: `no_confidence`. */
        public const val ACTION_NO_CONFIDENCE: Int = 3

        /** Governance action tag `4`: `update_committee`. */
        public const val ACTION_UPDATE_COMMITTEE: Int = 4

        /** Governance action tag `5`: `new_constitution`. */
        public const val ACTION_NEW_CONSTITUTION: Int = 5

        /** Governance action tag `6`: `info_action`. */
        public const val ACTION_INFO: Int = 6

        @JvmSynthetic
        internal fun trusted(
            deposit: Long,
            ownedRewardAccount: ByteArray,
            govActionTag: Int,
            detachedGovAction: CborArray,
            committeeThreshold: UnitInterval?,
            anchorUrl: String,
            ownedAnchorHash: ByteArray,
        ): CardanoProposalProcedure =
            CardanoProposalProcedure(
                deposit = deposit,
                rewardAccountBytes = ownedRewardAccount,
                rewardAccountHex = CardanoLedgerValidation.fastHexLower(ownedRewardAccount),
                govActionTag = govActionTag,
                govAction = detachedGovAction,
                committeeThreshold = committeeThreshold,
                anchorUrl = anchorUrl,
                anchorDataHashBytes = ownedAnchorHash,
                anchorDataHashHex = CardanoLedgerValidation.fastHexLower(ownedAnchorHash),
                trustedMarker = true,
            )

        /**
         * Decodes a parsed 4-element `proposal_procedure` [CborDataItem] under [era] rules (`CONWAY` or `DIJKSTRA`).
         *
         * @param item Untagged 4-element CBOR array `[deposit, reward_account, gov_action, anchor]`.
         * @param era Target ledger era governing `unit_interval`, set, and map validation (defaults to [CardanoEra.CONWAY]).
         * @return Decoded [CardanoProposalProcedure].
         * @throws CborException If [item] is not a valid Conway/Dijkstra `proposal_procedure`.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun fromDataItem(
            item: CborDataItem,
            era: CardanoEra = CardanoEra.CONWAY,
        ): CardanoProposalProcedure = CardanoLedgerValidation.decodeProposalProcedureFromItem(item, era)

        /**
         * Streams and validates a complete `proposal_procedure` CBOR payload from [bytes] under [era] rules.
         *
         * @param bytes Complete CBOR-encoded `proposal_procedure` bytes.
         * @param era Target ledger era governing validation (defaults to [CardanoEra.CONWAY]).
         * @return Decoded [CardanoProposalProcedure].
         * @throws CborException If [bytes] is malformed, has trailing bytes, or violates `proposal_procedure` rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decode(
            bytes: ByteArray,
            era: CardanoEra = CardanoEra.CONWAY,
        ): CardanoProposalProcedure = CardanoLedgerValidation.decodeProposalProcedureBytes(bytes, era)

        /**
         * Streams and validates a complete `proposal_procedure` CBOR payload from [buffer] under [era] rules,
         * advancing `buffer.position()` to `buffer.limit()`.
         *
         * @param buffer Readable buffer containing a complete CBOR-encoded `proposal_procedure`.
         * @param era Target ledger era governing validation (defaults to [CardanoEra.CONWAY]).
         * @return Decoded [CardanoProposalProcedure].
         * @throws CborException If [buffer] is malformed, has trailing bytes, or violates `proposal_procedure` rules.
         */
        @JvmStatic
        @JvmOverloads
        @Throws(CborException::class)
        public fun decode(
            buffer: LongByteBuffer,
            era: CardanoEra = CardanoEra.CONWAY,
        ): CardanoProposalProcedure = CardanoLedgerValidation.decodeProposalProcedureBuffer(buffer, era)
    }
}
