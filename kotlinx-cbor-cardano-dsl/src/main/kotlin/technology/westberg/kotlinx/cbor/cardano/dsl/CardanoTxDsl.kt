package technology.westberg.kotlinx.cbor.cardano.dsl

import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.cardano.CardanoEra
import technology.westberg.kotlinx.cbor.cardano.CborSet
import technology.westberg.kotlinx.cbor.cardano.KeepRaw
import technology.westberg.kotlinx.cbor.cardano.PlutusData
import technology.westberg.kotlinx.cbor.cardano.UnitInterval
import technology.westberg.kotlinx.cbor.cardano.ledger.AccountBalanceInterval
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoCredential
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoTxBody
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoTxInput
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoTxOutput
import technology.westberg.kotlinx.cbor.cardano.ledger.DatumOption
import technology.westberg.kotlinx.cbor.cardano.ledger.DijkstraSubTransaction
import technology.westberg.kotlinx.cbor.dsl.CborDsl
import technology.westberg.kotlinx.cbor.dsl.cborMap
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import java.math.BigInteger

/**
 * Builds an era-aware [CardanoTxBody] using a `@CborDsl`-scoped [CardanoTxBodyBuilder] block.
 *
 * @param era Target Cardano ledger era (defaults to [CardanoEra.CONWAY]).
 * @param block Scoped builder lambda populating inputs, outputs, fee, and optional era fields.
 * @return Constructed [CardanoTxBody].
 * @throws CborException If any hash length, coin range, set constraint, or era rule is violated.
 */
@JvmOverloads
@Throws(CborException::class)
public fun cardanoTxBody(
    era: CardanoEra = CardanoEra.CONWAY,
    block: CardanoTxBodyBuilder.() -> Unit,
): CardanoTxBody {
    val builder = CardanoTxBodyBuilder(era)
    builder.block()
    return builder.build()
}

/**
 * `@CborDsl`-scoped builder for a [CborSet] of [CardanoTxInput] entries (`inputs`, `collateralInputs`, `referenceInputs`).
 */
@CborDsl
public class CardanoTxInputSetBuilder internal constructor() {
    private val entries: MutableList<CardanoTxInput> = mutableListOf()

    /**
     * Adds an existing [CardanoTxInput] to the set.
     *
     * @param txInput [CardanoTxInput] to append.
     */
    public fun input(txInput: CardanoTxInput) {
        entries.add(txInput)
    }

    /**
     * Adds a [CardanoTxInput] from a 32-byte [txId] and unsigned 32-bit output [index] (`0..4_294_967_295`).
     *
     * @param txId 32-byte transaction hash.
     * @param index Unsigned 32-bit output index (`0` through `4_294_967_295`).
     * @throws CborException If `txId.size != 32` or [index] is outside `0..4_294_967_295`.
     */
    @Throws(CborException::class)
    public fun input(
        txId: ByteArray,
        index: Long,
    ) {
        entries.add(CardanoTxInput(txId, index))
    }

    /**
     * Adds a [CardanoTxInput] from a 32-byte [txId] and unsigned 32-bit output [index] (`0..4_294_967_295`).
     *
     * @param txId 32-byte transaction hash.
     * @param index Unsigned 32-bit output index (`0u` through `4_294_967_295u`).
     * @throws CborException If `txId.size != 32` or [index] exceeds `4_294_967_295u`.
     */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun input(
        txId: ByteArray,
        index: ULong,
    ) {
        entries.add(CardanoTxInput(txId, index))
    }

    /**
     * Adds a [CardanoTxInput] from a 64-character hex [txIdHex] and unsigned 32-bit output [index].
     *
     * @param txIdHex 64-character hexadecimal transaction hash.
     * @param index Unsigned 32-bit output index.
     * @throws IllegalArgumentException If [txIdHex] is not valid hexadecimal.
     * @throws CborException If the decoded hash is not 32 bytes.
     */
    @OptIn(ExperimentalStdlibApi::class)
    @JvmSynthetic
    @Throws(CborException::class)
    public fun input(
        txIdHex: String,
        index: UInt,
    ) {
        entries.add(CardanoTxInput(txIdHex.hexToByteArray(), index.toULong()))
    }

    /**
     * Adds a [CardanoTxInput] from a 64-character hex [txIdHex] and unsigned 32-bit output [index] (`0..4_294_967_295`).
     *
     * @param txIdHex 64-character hexadecimal transaction hash.
     * @param index Unsigned 32-bit output index (`0u` through `4_294_967_295u`).
     * @throws IllegalArgumentException If [txIdHex] is not valid hexadecimal.
     * @throws CborException If the decoded hash is not 32 bytes or [index] exceeds `4_294_967_295u`.
     */
    @OptIn(ExperimentalStdlibApi::class)
    @JvmSynthetic
    @Throws(CborException::class)
    public fun input(
        txIdHex: String,
        index: ULong,
    ) {
        entries.add(CardanoTxInput(txIdHex.hexToByteArray(), index))
    }

    /**
     * Adds a [CardanoTxInput] from a 64-character hex [txIdHex] and unsigned 32-bit output [index] (`0..4_294_967_295`).
     *
     * @param txIdHex 64-character hexadecimal transaction hash.
     * @param index Unsigned 32-bit output index (`0` through `4_294_967_295`).
     * @throws IllegalArgumentException If [txIdHex] is not valid hexadecimal.
     * @throws CborException If the decoded hash is not 32 bytes or [index] is outside `0..4_294_967_295`.
     */
    @OptIn(ExperimentalStdlibApi::class)
    @Throws(CborException::class)
    public fun input(
        txIdHex: String,
        index: Long,
    ) {
        entries.add(CardanoTxInput(txIdHex.hexToByteArray(), index))
    }

    internal fun build(
        era: CardanoEra,
        nonEmpty: Boolean,
        tag258: Boolean,
    ): CborSet<CardanoTxInput> =
        CborSet.of(
            elements = entries,
            nonEmpty = nonEmpty,
            rejectDuplicates = era.rejectDuplicateSetElements,
            hasTag258 = tag258,
        )
}

/**
 * `@CborDsl`-scoped builder for a single policy's asset map inside [CardanoMultiAssetBuilder.policy].
 */
@CborDsl
public class CardanoPolicyAssetsBuilder internal constructor() {
    private val assets: LinkedHashMap<ByteArrayKey, BigInteger> = LinkedHashMap()

    /**
     * Associates raw [assetNameBytes] (`0..32` bytes) with token [quantity].
     *
     * @param assetNameBytes Asset name bytes (`0` through `32` bytes).
     * @param quantity Token quantity (`BigInteger`).
     * @throws CborException If `assetNameBytes.size > 32` or [quantity] is zero.
     */
    @Throws(CborException::class)
    public fun asset(
        assetNameBytes: ByteArray,
        quantity: BigInteger,
    ) {
        if (assetNameBytes.size > 32) {
            throw CborException("Cardano asset_name must be at most 32 bytes, got ${assetNameBytes.size}")
        }
        if (quantity == BigInteger.ZERO) {
            throw CborException("Cardano multi-asset quantity must be non-zero")
        }
        assets[ByteArrayKey(assetNameBytes.copyOf())] = quantity
    }

    /**
     * Associates raw [assetNameBytes] (`0..32` bytes) with signed 64-bit token [quantity].
     *
     * @param assetNameBytes Asset name bytes (`0` through `32` bytes).
     * @param quantity Non-zero signed 64-bit token quantity.
     * @throws CborException If `assetNameBytes.size > 32` or `quantity == 0L`.
     */
    @Throws(CborException::class)
    public fun asset(
        assetNameBytes: ByteArray,
        quantity: Long,
    ): Unit = asset(assetNameBytes, BigInteger.valueOf(quantity))

    /**
     * Associatesraw [assetNameBytes] (`0..32` bytes) with unsigned 64-bit token [quantity].
     *
     * @param assetNameBytes Asset name bytes (`0` through `32` bytes).
     * @param quantity Positive unsigned 64-bit token quantity.
     * @throws CborException If `assetNameBytes.size > 32` or `quantity == 0uL`.
     */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun asset(
        assetNameBytes: ByteArray,
        quantity: ULong,
    ): Unit = asset(assetNameBytes, BigInteger(quantity.toString()))

    /**
     * Associates UTF-8 [assetNameUtf8] (`0..32` UTF-8 bytes) with token [quantity].
     *
     * @param assetNameUtf8 UTF-8 asset name.
     * @param quantity Token quantity (`BigInteger`).
     * @throws CborException If the UTF-8 encoding exceeds 32 bytes or [quantity] is zero.
     */
    @Throws(CborException::class)
    public fun asset(
        assetNameUtf8: String,
        quantity: BigInteger,
    ): Unit = asset(assetNameUtf8.encodeToByteArray(), quantity)

    /**
     * Associates UTF-8 [assetNameUtf8] (`0..32` UTF-8 bytes) with signed 64-bit token [quantity].
     *
     * @param assetNameUtf8 UTF-8 asset name.
     * @param quantity Non-zero signed 64-bit token quantity.
     * @throws CborException If the UTF-8 encoding exceeds 32 bytes or `quantity == 0L`.
     */
    @Throws(CborException::class)
    public fun asset(
        assetNameUtf8: String,
        quantity: Long,
    ): Unit = asset(assetNameUtf8.encodeToByteArray(), BigInteger.valueOf(quantity))

    /**
     * Associates UTF-8 [assetNameUtf8] (`0..32` UTF-8 bytes) with unsigned 64-bit token [quantity].
     *
     * @param assetNameUtf8 UTF-8 asset name.
     * @param quantity Positive unsigned 64-bit token quantity.
     * @throws CborException If the UTF-8 encoding exceeds 32 bytes or `quantity == 0uL`.
     */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun asset(
        assetNameUtf8: String,
        quantity: ULong,
    ): Unit = asset(assetNameUtf8.encodeToByteArray(), BigInteger(quantity.toString()))

    /**
     * Associates hex-encoded [assetNameHex] (`0..64` hex characters) with signed 64-bit token [quantity].
     *
     * @param assetNameHex Even-length hexadecimal asset name.
     * @param quantity Non-zero signed 64-bit token quantity.
     * @throws IllegalArgumentException If [assetNameHex] is not valid hexadecimal.
     * @throws CborException If the decoded asset name exceeds 32 bytes or `quantity == 0L`.
     */
    @OptIn(ExperimentalStdlibApi::class)
    @Throws(CborException::class)
    public fun hexAsset(
        assetNameHex: String,
        quantity: Long,
    ): Unit = asset(assetNameHex.hexToByteArray(), quantity)

    internal fun build(): CborMap {
        if (assets.isEmpty()) {
            throw CborException("Cardano multi-asset policy map must contain at least one asset")
        }
        val stagedAssets = assets
        return cborMap {
            for ((nameKey, qty) in stagedAssets) {
                put(CborByteString(LongByteBuffer.wrap(nameKey.bytes)), CborInteger.fromBigInteger(qty))
            }
        }
    }
}

/**
 * `@CborDsl`-scoped builder for a Cardano `multiasset` CBOR map (`{ policy_id => { asset_name => coin } }`).
 */
@CborDsl
public class CardanoMultiAssetBuilder internal constructor() {
    private val policies: LinkedHashMap<ByteArrayKey, CborMap> = LinkedHashMap()

    /**
     * Defines assets under a 28-byte [policyId] script hash.
     *
     * @param policyId 28-byte minting policy script hash.
     * @param block Builder lambda adding assets and quantities under [policyId].
     * @throws CborException If `policyId.size != 28` or no assets are added.
     */
    @Throws(CborException::class)
    public fun policy(
        policyId: ByteArray,
        block: CardanoPolicyAssetsBuilder.() -> Unit,
    ) {
        if (policyId.size != 28) {
            throw CborException("Cardano policy_id must be 28 bytes, got ${policyId.size}")
        }
        val builder = CardanoPolicyAssetsBuilder()
        builder.block()
        policies[ByteArrayKey(policyId.copyOf())] = builder.build()
    }

    /**
     * Defines assets under a 56-character hexadecimal [policyIdHex] script hash.
     *
     * @param policyIdHex 56-character hexadecimal minting policy script hash.
     * @param block Builder lambda adding assets and quantities under [policyIdHex].
     * @throws IllegalArgumentException If [policyIdHex] is not valid hexadecimal.
     * @throws CborException If the decoded policy ID is not 28 bytes or no assets are added.
     */
    @OptIn(ExperimentalStdlibApi::class)
    @Throws(CborException::class)
    public fun policy(
        policyIdHex: String,
        block: CardanoPolicyAssetsBuilder.() -> Unit,
    ): Unit = policy(policyIdHex.hexToByteArray(), block)

    internal fun build(): CborMap {
        if (policies.isEmpty()) {
            throw CborException("Cardano multi-asset map must contain at least one policy")
        }
        val stagedPolicies = policies
        return cborMap {
            for ((policyKey, assetMap) in stagedPolicies) {
                put(CborByteString(LongByteBuffer.wrap(policyKey.bytes)), assetMap)
            }
        }
    }
}

private class ByteArrayKey(val bytes: ByteArray) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is ByteArrayKey && bytes.contentEquals(other.bytes))

    override fun hashCode(): Int = bytes.contentHashCode()
}

/**
 * Dedicated `@CborDsl` scope for [CardanoTxOutputBuilder.scriptRef] lambdas, preventing nested reference-script
 * blocks from implicitly invoking mutators on enclosing [CardanoTxOutputBuilder] or [CardanoTxBodyBuilder] scopes.
 */
@CborDsl
public class CardanoScriptRefScope internal constructor() {
    internal companion object {
        internal val INSTANCE: CardanoScriptRefScope = CardanoScriptRefScope()
    }
}

/**
 * `@CborDsl`-scoped builder for a [CardanoTxOutput] inside [CardanoTxBodyBuilder.output].
 */
@CborDsl
public class CardanoTxOutputBuilder internal constructor(
    private val era: CardanoEra,
    private val addressBytes: ByteArray,
    private val lovelaceValue: BigInteger,
) {
    private var datumOptionValue: DatumOption? = null
    private var scriptRefValue: KeepRaw<CborDataItem>? = null
    private var multiAssetValue: CborMap? = null
    private val rawFieldsMap: LinkedHashMap<Long, CborDataItem> = LinkedHashMap()

    /**
     * Attaches a 32-byte [DatumOption.Hash] to this output.
     *
     * @param hash 32-byte datum hash.
     * @throws CborException If `hash.size != 32`.
     */
    @Throws(CborException::class)
    public fun datumHash(hash: ByteArray) {
        datumOptionValue = DatumOption.Hash(hash)
    }

    /**
     * Attaches a 64-character hex [DatumOption.Hash] to this output.
     *
     * @param hex 64-character hexadecimal datum hash.
     * @throws IllegalArgumentException If [hex] is not valid hexadecimal.
     * @throws CborException If the decoded hash is not 32 bytes.
     */
    @OptIn(ExperimentalStdlibApi::class)
    @Throws(CborException::class)
    public fun datumHash(hex: String) {
        datumOptionValue = DatumOption.Hash(hex.hexToByteArray())
    }

    /**
     * Attaches an inline [PlutusData] datum ([DatumOption.Inline]) built via [block].
     *
     * @param block [PlutusDataScope] builder lambda producing the inline datum.
     * @throws CborException If encoding the [PlutusData] fails.
     */
    @Throws(CborException::class)
    public fun inlineDatum(block: PlutusDataScope.() -> PlutusData) {
        inlineDatum(plutusData(block))
    }

    /**
     * Attaches a pre-built [PlutusData] value as an inline datum ([DatumOption.Inline]), retaining its canonical Plutus CBOR bytes.
     *
     * @param data [PlutusData] value to attach inline.
     * @throws CborException If encoding [data] fails.
     */
    @Throws(CborException::class)
    public fun inlineDatum(data: PlutusData) {
        datumOptionValue = DatumOption.Inline(KeepRaw.unsafeFromRawBytes(data, data.encodeCanonicalToByteArray()))
    }

    /**
     * Attaches a Tag `24` reference script [item] wrapped in [KeepRaw].
     *
     * @param item CBOR representation of the reference script (`[script_tag, script_body]`).
     * @throws CborException If encoding [item] under the builder's era fails.
     */
    @Throws(CborException::class)
    public fun scriptRef(item: CborDataItem) {
        scriptRefValue = KeepRaw.of(item, era) { it }
    }

    /**
     * Attaches a Tag `24` reference script produced by [block] inside a dedicated `@CborDsl` [CardanoScriptRefScope],
     * wrapped in [KeepRaw].
     *
     * @param block Scoped lambda returning the CBOR representation of the reference script.
     * @throws CborException If encoding the script item under the builder's era fails.
     */
    @Throws(CborException::class)
    public fun scriptRef(block: CardanoScriptRefScope.() -> CborDataItem) {
        scriptRef(CardanoScriptRefScope.INSTANCE.block())
    }

    /**
     * Populates the output's `multiasset` token bundle using [CardanoMultiAssetBuilder].
     *
     * @param block Scoped builder lambda defining policies and asset quantities.
     * @throws CborException If any policy ID, asset name, or quantity is invalid.
     */
    @Throws(CborException::class)
    public fun multiAsset(block: CardanoMultiAssetBuilder.() -> Unit) {
        val builder = CardanoMultiAssetBuilder()
        builder.block()
        multiAssetValue = builder.build()
    }

    /**
     * Sets a pre-built [CborMap] as the output's `multiasset` token bundle.
     *
     * @param map Multi-asset CBOR map.
     */
    public fun multiAsset(map: CborMap) {
        multiAssetValue = map
    }

    /**
     * Adds an unmodeled integer-keyed CBOR entry to this post-Alonzo map output.
     *
     * @param key Integer map key.
     * @param value CBOR value associated with [key].
     */
    public fun rawField(
        key: Long,
        value: CborDataItem,
    ) {
        rawFieldsMap[key] = value
    }

    internal fun build(): CardanoTxOutput {
        val seed =
            CardanoTxOutput(
                address = addressBytes,
                lovelace = lovelaceValue,
                datumOption = datumOptionValue,
                scriptRef = scriptRefValue,
                multiAsset = multiAssetValue,
                rawFields = rawFieldsMap,
            )
        val wireItem = seed.toDataItem(era)
        if (wireItem !is CborMap) {
            return seed
        }
        val completeRaw = LinkedHashMap<Long, CborDataItem>(wireItem.size)
        for ((k, v) in wireItem) {
            completeRaw[(k as CborInteger).longValueExact()] = v
        }
        return CardanoTxOutput(
            address = addressBytes,
            lovelace = lovelaceValue,
            datumOption = datumOptionValue,
            scriptRef = scriptRefValue,
            multiAsset = multiAssetValue,
            rawFields = completeRaw,
        )
    }
}

/**
 * `@CborDsl`-scoped builder for `required_signers` (`set<addr_keyhash>`, key `14`).
 */
@CborDsl
public class CardanoRequiredSignersBuilder internal constructor() {
    private val signers: MutableList<String> = mutableListOf()

    /**
     * Adds a 28-byte verification key hash to `required_signers`.
     *
     * @param keyHash 28-byte `addr_keyhash`.
     * @throws CborException If `keyHash.size != 28`.
     */
    @OptIn(ExperimentalStdlibApi::class)
    @Throws(CborException::class)
    public fun signer(keyHash: ByteArray) {
        if (keyHash.size != 28) {
            throw CborException("Required signer addr_keyhash must be 28 bytes, got ${keyHash.size}")
        }
        signers.add(keyHash.toHexString())
    }

    /**
     * Adds a 56-character hex verification key hash to `required_signers`.
     *
     * @param keyHashHex 56-character hexadecimal `addr_keyhash`.
     * @throws IllegalArgumentException If [keyHashHex] is not valid hexadecimal.
     * @throws CborException If the decoded hash is not 28 bytes.
     */
    @OptIn(ExperimentalStdlibApi::class)
    @Throws(CborException::class)
    public fun signer(keyHashHex: String): Unit = signer(keyHashHex.hexToByteArray())

    internal fun build(
        era: CardanoEra,
        tag258: Boolean,
    ): CborSet<String> =
        CborSet.of(
            elements = signers,
            nonEmpty = era >= CardanoEra.CONWAY,
            rejectDuplicates = era.rejectDuplicateSetElements,
            hasTag258 = tag258,
        )
}

/**
 * `@CborDsl`-scoped builder for Dijkstra `guards` (`nonempty_oset<credential>`, key `14`).
 */
@CborDsl
public class CardanoGuardsBuilder internal constructor() {
    private val credentials: MutableList<CardanoCredential> = mutableListOf()

    /** Adds [credential] to the Dijkstra `guards` set. */
    public fun guard(credential: CardanoCredential) {
        credentials.add(credential)
    }

    /** Adds a 28-byte verification key hash credential (`[0, addr_keyhash]`) to `guards`. */
    @Throws(CborException::class)
    public fun keyHash(hash: ByteArray) {
        credentials.add(CardanoCredential.KeyHash(hash))
    }

    /** Adds a 56-character hex verification key hash credential (`[0, addr_keyhash]`) to `guards`. */
    @OptIn(ExperimentalStdlibApi::class)
    @Throws(CborException::class)
    public fun keyHash(hashHex: String) {
        credentials.add(CardanoCredential.KeyHash(hashHex.hexToByteArray()))
    }

    /** Adds a 28-byte script hash credential (`[1, script_hash]`) to `guards`. */
    @Throws(CborException::class)
    public fun scriptHash(hash: ByteArray) {
        credentials.add(CardanoCredential.ScriptHash(hash))
    }

    /** Adds a 56-character hex script hash credential (`[1, script_hash]`) to `guards`. */
    @OptIn(ExperimentalStdlibApi::class)
    @Throws(CborException::class)
    public fun scriptHash(hashHex: String) {
        credentials.add(CardanoCredential.ScriptHash(hashHex.hexToByteArray()))
    }

    internal fun build(tag258: Boolean): CborSet<CardanoCredential> =
        CborSet.of(elements = credentials, nonEmpty = true, rejectDuplicates = true, hasTag258 = tag258)
}

/**
 * `@CborDsl`-scoped builder for Dijkstra `sub_transactions` (key `23`).
 */
@CborDsl
public class DijkstraSubTransactionsBuilder internal constructor() {
    private val items: MutableList<KeepRaw<DijkstraSubTransaction>> = mutableListOf()

    /** Adds a wire-slice-preserving [DijkstraSubTransaction] to `sub_transactions`. */
    public fun subTransaction(entry: KeepRaw<DijkstraSubTransaction>) {
        items.add(entry)
    }

    /** Decodes and retains a [DijkstraSubTransaction] from its complete CBOR [rawBytes]. */
    @Throws(CborException::class)
    public fun subTransaction(rawBytes: ByteArray) {
        items.add(KeepRaw.decodeFull(rawBytes, CardanoEra.DIJKSTRA) { DijkstraSubTransaction.fromDataItem(it) })
    }

    internal fun build(tag258: Boolean): CborSet<KeepRaw<DijkstraSubTransaction>> =
        CborSet.of(elements = items, nonEmpty = true, rejectDuplicates = true, hasTag258 = tag258)
}

/**
 * `@CborDsl`-scoped builder for Dijkstra `required_top_level_guards` (`{+ credential => plutus_data / nil}`, key `24`).
 */
@CborDsl
public class RequiredTopLevelGuardsBuilder internal constructor() {
    private val entries: LinkedHashMap<CardanoCredential, PlutusData?> = LinkedHashMap()

    /**
     * Associates [credential] with optional [datum] (`null` encodes as CBOR `nil`).
     *
     * @param credential Guard [CardanoCredential].
     * @param datum Optional [PlutusData] datum, or `null` for `nil`.
     * @throws CborException If [credential] was already added.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public fun guard(
        credential: CardanoCredential,
        datum: PlutusData? = null,
    ) {
        if (entries.containsKey(credential)) {
            throw CborException("Duplicate credential in required_top_level_guards: $credential")
        }
        entries[credential] = datum
    }

    /** Associates [credential] with a [PlutusData] datum built via [datumBlock]. */
    @Throws(CborException::class)
    public fun guard(
        credential: CardanoCredential,
        datumBlock: PlutusDataScope.() -> PlutusData,
    ) {
        guard(credential, plutusData(datumBlock))
    }

    /** Associates a 56-character hex key-hash credential with optional [datum]. */
    @OptIn(ExperimentalStdlibApi::class)
    @JvmOverloads
    @Throws(CborException::class)
    public fun keyHash(
        hashHex: String,
        datum: PlutusData? = null,
    ) {
        guard(CardanoCredential.KeyHash(hashHex.hexToByteArray()), datum)
    }

    /** Associates a 56-character hex script-hash credential with optional [datum]. */
    @OptIn(ExperimentalStdlibApi::class)
    @JvmOverloads
    @Throws(CborException::class)
    public fun scriptHash(
        hashHex: String,
        datum: PlutusData? = null,
    ) {
        guard(CardanoCredential.ScriptHash(hashHex.hexToByteArray()), datum)
    }

    internal fun build(): Map<CardanoCredential, PlutusData?> {
        if (entries.isEmpty()) {
            throw CborException("Dijkstra required_top_level_guards (key 24) must contain at least one entry")
        }
        return LinkedHashMap(entries)
    }
}

/**
 * `@CborDsl`-scoped builder for Dijkstra `direct_deposits` (`{+ reward_account => coin}`, key `25`).
 */
@CborDsl
public class DirectDepositsBuilder internal constructor() {
    private val entries: LinkedHashMap<String, BigInteger> = LinkedHashMap()

    /**
     * Records a direct deposit of [coin] lovelace into [rewardAccount] (`29`-byte reward account or raw byte key).
     *
     * @param rewardAccount Raw reward account bytes.
     * @param coin Non-negative lovelace deposit amount (`0..2^64 - 1`).
     * @throws CborException If [coin] is out of unsigned 64-bit bounds or [rewardAccount] is duplicated.
     */
    @OptIn(ExperimentalStdlibApi::class)
    @Throws(CborException::class)
    public fun deposit(
        rewardAccount: ByteArray,
        coin: BigInteger,
    ) {
        if (coin < BigInteger.ZERO || coin > CborInteger.MAX_VALUE) {
            throw CborException("direct_deposits coin must be in 0..2^64-1, got $coin")
        }
        val hex = rewardAccount.toHexString()
        if (entries.containsKey(hex)) {
            throw CborException("Duplicate reward_account in direct_deposits: $hex")
        }
        entries[hex] = coin
    }

    /** Records a direct deposit of non-negative signed 64-bit [lovelace] into [rewardAccount]. */
    @Throws(CborException::class)
    public fun deposit(
        rewardAccount: ByteArray,
        lovelace: Long,
    ) {
        if (lovelace < 0L) {
            throw CborException("direct_deposits lovelace must be non-negative, got $lovelace")
        }
        deposit(rewardAccount, BigInteger.valueOf(lovelace))
    }

    /** Records a direct deposit of non-negative signed 64-bit [lovelace] into hex-encoded [rewardAccountHex]. */
    @OptIn(ExperimentalStdlibApi::class)
    @Throws(CborException::class)
    public fun deposit(
        rewardAccountHex: String,
        lovelace: Long,
    ): Unit = deposit(rewardAccountHex.hexToByteArray(), lovelace)

    /** Records a direct deposit of [coin] lovelace into hex-encoded [rewardAccountHex]. */
    @OptIn(ExperimentalStdlibApi::class)
    @Throws(CborException::class)
    public fun deposit(
        rewardAccountHex: String,
        coin: BigInteger,
    ): Unit = deposit(rewardAccountHex.hexToByteArray(), coin)

    internal fun build(): Map<String, BigInteger> {
        if (entries.isEmpty()) {
            throw CborException("Dijkstra direct_deposits (key 25) must contain at least one entry")
        }
        return LinkedHashMap(entries)
    }
}

/**
 * `@CborDsl`-scoped builder for Dijkstra `account_balance_intervals` (key `26`) and
 * `starting_account_balance_intervals` (key `27`).
 */
@CborDsl
public class AccountBalanceIntervalsBuilder internal constructor() {
    private val entries: LinkedHashMap<String, AccountBalanceInterval> = LinkedHashMap()

    /** Associates raw [rewardAccount] bytes with [interval]. */
    @OptIn(ExperimentalStdlibApi::class)
    @Throws(CborException::class)
    public fun interval(
        rewardAccount: ByteArray,
        interval: AccountBalanceInterval,
    ) {
        val hex = rewardAccount.toHexString()
        if (entries.containsKey(hex)) {
            throw CborException("Duplicate reward_account in account_balance_intervals: $hex")
        }
        entries[hex] = interval
    }

    /** Associates hex-encoded [rewardAccountHex] with [interval]. */
    @OptIn(ExperimentalStdlibApi::class)
    @Throws(CborException::class)
    public fun interval(
        rewardAccountHex: String,
        interval: AccountBalanceInterval,
    ): Unit = interval(rewardAccountHex.hexToByteArray(), interval)

    /** Associates hex-encoded [rewardAccountHex] with an [AccountBalanceInterval.Exact] balance in lovelace. */
    @Throws(CborException::class)
    public fun exact(
        rewardAccountHex: String,
        lovelace: Long,
    ): Unit = interval(rewardAccountHex, AccountBalanceInterval.Exact(lovelace))

    /** Associates hex-encoded [rewardAccountHex] with an [AccountBalanceInterval.LowerBound] in lovelace. */
    @Throws(CborException::class)
    public fun lowerBound(
        rewardAccountHex: String,
        inclusiveLower: Long,
    ): Unit = interval(rewardAccountHex, AccountBalanceInterval.LowerBound(inclusiveLower))

    /** Associates hex-encoded [rewardAccountHex] with an [AccountBalanceInterval.UpperBound] in lovelace. */
    @Throws(CborException::class)
    public fun upperBound(
        rewardAccountHex: String,
        exclusiveUpper: Long,
    ): Unit = interval(rewardAccountHex, AccountBalanceInterval.UpperBound(exclusiveUpper))

    /** Associates hex-encoded [rewardAccountHex] with an [AccountBalanceInterval.BothBounds] in lovelace. */
    @Throws(CborException::class)
    public fun bothBounds(
        rewardAccountHex: String,
        inclusiveLower: Long,
        exclusiveUpper: Long,
    ): Unit = interval(rewardAccountHex, AccountBalanceInterval.BothBounds(inclusiveLower, exclusiveUpper))

    internal fun build(): Map<String, AccountBalanceInterval> {
        if (entries.isEmpty()) {
            throw CborException("Dijkstra account_balance_intervals map must contain at least one entry")
        }
        return LinkedHashMap(entries)
    }
}

/**
 * `@CborDsl`-scoped builder for constructing an era-aware [CardanoTxBody] across Byron, Shelley,
 * Allegra, Mary, Alonzo, Babbage, Conway, and Dijkstra eras.
 *
 * @property era Target Cardano ledger era for this transaction body.
 */
@CborDsl
public class CardanoTxBodyBuilder internal constructor(
    public val era: CardanoEra,
) {
    private var inputsSet: CborSet<CardanoTxInput>? = null
    private val outputsList: MutableList<CardanoTxOutput> = mutableListOf()
    private var feeValue: BigInteger = BigInteger.ZERO
    private var ttlBits: Long? = null
    private var validityIntervalStartBits: Long? = null
    private var scriptDataHashBytes: ByteArray? = null
    private var collateralInputsSet: CborSet<CardanoTxInput>? = null
    private var requiredSignersSet: CborSet<String>? = null
    private var referenceInputsSet: CborSet<CardanoTxInput>? = null
    private var currentTreasuryValue: BigInteger? = null
    private var treasuryDonationValue: BigInteger? = null
    private var governanceThresholdValue: UnitInterval? = null
    private var guardsSet: CborSet<CardanoCredential>? = null
    private var subTransactionsSet: CborSet<KeepRaw<DijkstraSubTransaction>>? = null
    private var requiredTopLevelGuardsMap: Map<CardanoCredential, PlutusData?>? = null
    private var directDepositsMap: Map<String, BigInteger>? = null
    private var accountBalanceIntervalsMap: Map<String, AccountBalanceInterval>? = null
    private var startingAccountBalanceIntervalsMap: Map<String, AccountBalanceInterval>? = null
    private val rawFieldsMap: LinkedHashMap<Long, CborDataItem> = LinkedHashMap()

    /**
     * Populates `inputs` (key `0`) with era-appropriate `tag258` framing (`era.encodeSetTag258` by default).
     *
     * @param tag258 Whether to mark the constructed [CborSet] with CBOR Tag `258` (`#6.258`).
     * @param block Scoped builder lambda adding [CardanoTxInput] entries.
     * @throws CborException If duplicate inputs are added in a strict era or Conway/Byron inputs are empty.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public fun inputs(
        tag258: Boolean = era.encodeSetTag258,
        block: CardanoTxInputSetBuilder.() -> Unit,
    ) {
        val builder = CardanoTxInputSetBuilder()
        builder.block()
        val nonEmpty = era == CardanoEra.CONWAY || era == CardanoEra.BYRON
        inputsSet = builder.build(era = era, nonEmpty = nonEmpty, tag258 = tag258)
    }

    /**
     * Appends a pre-built [CardanoTxOutput] to `outputs` (key `1`).
     *
     * @param txOutput [CardanoTxOutput] to append.
     */
    public fun output(txOutput: CardanoTxOutput) {
        outputsList.add(txOutput)
    }

    /**
     * Appends a [CardanoTxOutput] paying unsigned 64-bit [lovelace] (`0..2^64 - 1`) to [address], optionally configured by [block].
     *
     * @param address Raw Cardano address bytes.
     * @param lovelace Unsigned 64-bit coin amount in lovelace (`0` through `2^64 - 1`).
     * @param block Optional builder lambda attaching datum, reference script, or multi-asset bundle.
     * @throws CborException If [lovelace] is outside `0..2^64 - 1` or any nested output field is invalid.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public fun output(
        address: ByteArray,
        lovelace: BigInteger,
        block: CardanoTxOutputBuilder.() -> Unit = {},
    ) {
        val validated = dslValidateCoinBigInt(lovelace, "CardanoTxOutput.lovelace")
        val builder = CardanoTxOutputBuilder(era, address.copyOf(), validated)
        builder.block()
        outputsList.add(builder.build())
    }

    /**
     * Appends a [CardanoTxOutput] paying unsigned 64-bit [lovelace] to [address], optionally configured by [block].
     *
     * @param address Raw Cardano address bytes.
     * @param lovelace Unsigned 64-bit coin amount in lovelace.
     * @param block Optional builder lambda attaching datum, reference script, or multi-asset bundle.
     * @throws CborException If any nested output field is invalid.
     */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun output(
        address: ByteArray,
        lovelace: ULong,
        block: CardanoTxOutputBuilder.() -> Unit = {},
    ): Unit = output(address, dslUlongToBigInt(lovelace), block)

    /**
     * Appends a [CardanoTxOutput] paying non-negative signed 64-bit [lovelace] to [address], optionally configured by [block].
     *
     * @param address Raw Cardano address bytes.
     * @param lovelace Non-negative coin amount in lovelace (`0..Long.MAX_VALUE`).
     * @param block Optional builder lambda attaching datum, reference script, or multi-asset bundle.
     * @throws CborException If [lovelace] is negative or any nested output field is invalid.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public fun output(
        address: ByteArray,
        lovelace: Long,
        block: CardanoTxOutputBuilder.() -> Unit = {},
    ) {
        if (lovelace < 0L) {
            throw CborException("CardanoTxOutput lovelace must be non-negative, got $lovelace")
        }
        output(address, BigInteger.valueOf(lovelace), block)
    }

    /**
     * Appends a [CardanoTxOutput] paying unsigned 64-bit [lovelace] (`0..2^64 - 1`) to hex-encoded [addressHex],
     * optionally configured by [block].
     *
     * @param addressHex Even-length hexadecimal Cardano address bytes.
     * @param lovelace Unsigned 64-bit coin amount in lovelace (`0` through `2^64 - 1`).
     * @param block Optional builder lambda attaching datum, reference script, or multi-asset bundle.
     * @throws IllegalArgumentException If [addressHex] is not valid hexadecimal.
     * @throws CborException If [lovelace] is outside `0..2^64 - 1` or any nested output field is invalid.
     */
    @OptIn(ExperimentalStdlibApi::class)
    @JvmOverloads
    @Throws(CborException::class)
    public fun output(
        addressHex: String,
        lovelace: BigInteger,
        block: CardanoTxOutputBuilder.() -> Unit = {},
    ): Unit = output(addressHex.hexToByteArray(), lovelace, block)

    /**
     * Appends a [CardanoTxOutput] paying unsigned 64-bit [lovelace] to hex-encoded [addressHex], optionally configured by [block].
     *
     * @param addressHex Even-length hexadecimal Cardano address bytes.
     * @param lovelace Unsigned 64-bit coin amount in lovelace.
     * @param block Optional builder lambda attaching datum, reference script, or multi-asset bundle.
     * @throws IllegalArgumentException If [addressHex] is not valid hexadecimal.
     * @throws CborException If any nested output field is invalid.
     */
    @OptIn(ExperimentalStdlibApi::class)
    @JvmSynthetic
    @Throws(CborException::class)
    public fun output(
        addressHex: String,
        lovelace: ULong,
        block: CardanoTxOutputBuilder.() -> Unit = {},
    ): Unit = output(addressHex.hexToByteArray(), lovelace, block)

    /**
     * Appends a [CardanoTxOutput] paying non-negative signed 64-bit [lovelace] to hex-encoded [addressHex], optionally configured by [block].
     *
     * @param addressHex Even-length hexadecimal Cardano address bytes.
     * @param lovelace Non-negative coin amount in lovelace (`0..Long.MAX_VALUE`).
     * @param block Optional builder lambda attaching datum, reference script, or multi-asset bundle.
     * @throws IllegalArgumentException If [addressHex] is not valid hexadecimal.
     * @throws CborException If [lovelace] is negative or any nested output field is invalid.
     */
    @OptIn(ExperimentalStdlibApi::class)
    @JvmOverloads
    @Throws(CborException::class)
    public fun output(
        addressHex: String,
        lovelace: Long,
        block: CardanoTxOutputBuilder.() -> Unit = {},
    ): Unit = output(addressHex.hexToByteArray(), lovelace, block)

    /**
     * Sets the transaction `fee` in unsigned 64-bit [lovelace] (`0..2^64 - 1`, key `2`).
     *
     * @param lovelace Unsigned 64-bit fee in lovelace (`0` through `2^64 - 1`).
     * @throws CborException If [lovelace] is negative or exceeds `2^64 - 1`.
     */
    @Throws(CborException::class)
    public fun fee(lovelace: BigInteger) {
        feeValue = dslValidateCoinBigInt(lovelace, "Transaction fee")
    }

    /**
     * Sets the transaction `fee` in unsigned 64-bit [lovelace] (key `2`).
     *
     * @param lovelace Unsigned 64-bit fee in lovelace.
     */
    @JvmSynthetic
    public fun fee(lovelace: ULong) {
        feeValue = dslUlongToBigInt(lovelace)
    }

    /**
     * Sets the transaction `fee` in non-negative signed 64-bit [lovelace] (key `2`).
     *
     * @param lovelace Non-negative fee in lovelace (`0..Long.MAX_VALUE`).
     * @throws CborException If [lovelace] is negative.
     */
    @Throws(CborException::class)
    public fun fee(lovelace: Long) {
        if (lovelace < 0L) {
            throw CborException("Transaction fee must be non-negative, got $lovelace")
        }
        feeValue = BigInteger.valueOf(lovelace)
    }

    /**
     * Sets the upper validity `ttl` slot (key `3`) from unsigned 64-bit [slot] (`0..2^64 - 1`).
     *
     * @param slot Unsigned 64-bit time-to-live slot number (`0` through `2^64 - 1`).
     * @throws CborException If [slot] is negative or exceeds `2^64 - 1`.
     */
    @Throws(CborException::class)
    public fun ttl(slot: BigInteger) {
        ttlBits = dslValidateCoinBigInt(slot, "Transaction ttl slot").toLong()
    }

    /**
     * Sets the upper validity `ttl` slot (key `3`) from unsigned 64-bit [slot].
     *
     * @param slot Unsigned 64-bit time-to-live slot number.
     */
    @JvmSynthetic
    public fun ttl(slot: ULong) {
        ttlBits = slot.toLong()
    }

    /**
     * Sets the upper validity `ttl` slot (key `3`) from non-negative signed 64-bit [slot].
     *
     * @param slot Non-negative time-to-live slot number (`0..Long.MAX_VALUE`).
     * @throws CborException If [slot] is negative.
     */
    @Throws(CborException::class)
    public fun ttl(slot: Long) {
        if (slot < 0L) {
            throw CborException("Transaction ttl slot must be non-negative, got $slot")
        }
        ttlBits = slot
    }

    /**
     * Sets `validity_interval_start` (key `8`) from unsigned 64-bit [slot] (`0..2^64 - 1`).
     *
     * @param slot Unsigned 64-bit validity start slot number (`0` through `2^64 - 1`).
     * @throws CborException If [slot] is negative or exceeds `2^64 - 1`.
     */
    @Throws(CborException::class)
    public fun validityIntervalStart(slot: BigInteger) {
        validityIntervalStartBits = dslValidateCoinBigInt(slot, "Transaction validityIntervalStart slot").toLong()
    }

    /**
     * Sets `validity_interval_start` (key `8`) from unsigned 64-bit [slot].
     *
     * @param slot Unsigned 64-bit validity start slot number.
     */
    @JvmSynthetic
    public fun validityIntervalStart(slot: ULong) {
        validityIntervalStartBits = slot.toLong()
    }

    /**
     * Sets `validity_interval_start` (key `8`) from non-negative signed 64-bit [slot].
     *
     * @param slot Non-negative validity start slot number (`0..Long.MAX_VALUE`).
     * @throws CborException If [slot] is negative.
     */
    @Throws(CborException::class)
    public fun validityIntervalStart(slot: Long) {
        if (slot < 0L) {
            throw CborException("Transaction validityIntervalStart slot must be non-negative, got $slot")
        }
        validityIntervalStartBits = slot
    }

    /**
     * Sets the 32-byte `script_data_hash` (key `11`).
     *
     * @param hash 32-byte script data integrity hash.
     * @throws CborException If `hash.size != 32`.
     */
    @Throws(CborException::class)
    public fun scriptDataHash(hash: ByteArray) {
        if (hash.size != 32) {
            throw CborException("script_data_hash must be 32 bytes, got ${hash.size}")
        }
        scriptDataHashBytes = hash.copyOf()
    }

    /**
     * Sets the 32-byte `script_data_hash` (key `11`) from a 64-character hexadecimal string [hex].
     *
     * @param hex 64-character hexadecimal script data integrity hash.
     * @throws IllegalArgumentException If [hex] is not valid hexadecimal.
     * @throws CborException If the decoded hash is not 32 bytes.
     */
    @OptIn(ExperimentalStdlibApi::class)
    @Throws(CborException::class)
    public fun scriptDataHash(hex: String): Unit = scriptDataHash(hex.hexToByteArray())

    /**
     * Populates `collateral` inputs (key `13`).
     *
     * @param tag258 Whether to mark the set with CBOR Tag `258` (`era.encodeSetTag258` by default).
     * @param block Scoped builder lambda adding collateral [CardanoTxInput] entries.
     * @throws CborException If duplicate inputs are added or Conway+/Dijkstra non-empty set rules are violated.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public fun collateralInputs(
        tag258: Boolean = era.encodeSetTag258,
        block: CardanoTxInputSetBuilder.() -> Unit,
    ) {
        val builder = CardanoTxInputSetBuilder()
        builder.block()
        collateralInputsSet = builder.build(era = era, nonEmpty = era >= CardanoEra.CONWAY, tag258 = tag258)
    }

    /**
     * Populates `reference_inputs` (key `18`).
     *
     * @param tag258 Whether to mark the set with CBOR Tag `258` (`era.encodeSetTag258` by default).
     * @param block Scoped builder lambda adding reference [CardanoTxInput] entries.
     * @throws CborException If duplicate inputs are added or Conway+/Dijkstra non-empty set rules are violated.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public fun referenceInputs(
        tag258: Boolean = era.encodeSetTag258,
        block: CardanoTxInputSetBuilder.() -> Unit,
    ) {
        val builder = CardanoTxInputSetBuilder()
        builder.block()
        referenceInputsSet = builder.build(era = era, nonEmpty = era >= CardanoEra.CONWAY, tag258 = tag258)
    }

    /**
     * Populates `required_signers` (`set<addr_keyhash>`, key `14`).
     *
     * @param tag258 Whether to mark the set with CBOR Tag `258` (`era.encodeSetTag258` by default).
     * @param block Scoped builder lambda adding 28-byte verification key hashes.
     * @throws CborException If any key hash is not 28 bytes or set constraints are violated.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public fun requiredSigners(
        tag258: Boolean = era.encodeSetTag258,
        block: CardanoRequiredSignersBuilder.() -> Unit,
    ) {
        val builder = CardanoRequiredSignersBuilder()
        builder.block()
        requiredSignersSet = builder.build(era = era, tag258 = tag258)
    }

    /**
     * Sets `current_treasury_value` (key `21`) in unsigned 64-bit [lovelace] (`0..2^64 - 1`).
     *
     * @param lovelace Unsigned 64-bit current treasury value in lovelace (`0` through `2^64 - 1`).
     * @throws CborException If [lovelace] is negative or exceeds `2^64 - 1`.
     */
    @Throws(CborException::class)
    public fun currentTreasuryValue(lovelace: BigInteger) {
        currentTreasuryValue = dslValidateCoinBigInt(lovelace, "currentTreasuryValue")
    }

    /**
     * Sets `current_treasury_value` (key `21`) in non-negative signed 64-bit [lovelace].
     *
     * @param lovelace Non-negative current treasury value in lovelace (`0..Long.MAX_VALUE`).
     * @throws CborException If [lovelace] is negative.
     */
    @Throws(CborException::class)
    public fun currentTreasuryValue(lovelace: Long) {
        if (lovelace < 0L) {
            throw CborException("currentTreasuryValue must be non-negative, got $lovelace")
        }
        currentTreasuryValue = BigInteger.valueOf(lovelace)
    }

    /**
     * Sets `current_treasury_value` (key `21`) in unsigned 64-bit [lovelace].
     *
     * @param lovelace Unsigned 64-bit current treasury value in lovelace.
     */
    @JvmSynthetic
    public fun currentTreasuryValue(lovelace: ULong) {
        currentTreasuryValue = dslUlongToBigInt(lovelace)
    }

    /**
     * Sets `treasury_donation` (key `22`) in positive unsigned 64-bit [lovelace] (`1..2^64 - 1`).
     *
     * @param lovelace Positive unsigned 64-bit treasury donation in lovelace (`1` through `2^64 - 1`).
     * @throws CborException If [lovelace] is non-positive or exceeds `2^64 - 1`.
     */
    @Throws(CborException::class)
    public fun treasuryDonation(lovelace: BigInteger) {
        if (lovelace <= BigInteger.ZERO || lovelace > CborInteger.MAX_VALUE) {
            throw CborException("treasuryDonation must be in 1..2^64-1, got $lovelace")
        }
        treasuryDonationValue = lovelace
    }

    /**
     * Sets `treasury_donation` (key `22`) in positive signed 64-bit [lovelace].
     *
     * @param lovelace Positive treasury donation in lovelace (`1..Long.MAX_VALUE`).
     * @throws CborException If [lovelace] is non-positive.
     */
    @Throws(CborException::class)
    public fun treasuryDonation(lovelace: Long) {
        if (lovelace <= 0L) {
            throw CborException("treasuryDonation must be strictly positive (> 0), got $lovelace")
        }
        treasuryDonationValue = BigInteger.valueOf(lovelace)
    }

    /**
     * Sets `treasury_donation` (key `22`) in positive unsigned 64-bit [lovelace].
     *
     * @param lovelace Positive unsigned 64-bit treasury donation in lovelace (`> 0u`).
     * @throws CborException If `lovelace == 0uL`.
     */
    @JvmSynthetic
    @Throws(CborException::class)
    public fun treasuryDonation(lovelace: ULong) {
        if (lovelace == 0uL) {
            throw CborException("treasuryDonation must be strictly positive (> 0)")
        }
        treasuryDonationValue = dslUlongToBigInt(lovelace)
    }

    /**
     * Sets the governance proposal [UnitInterval] threshold (`num / den`) under key `20`.
     *
     * @param num Non-negative numerator.
     * @param den Positive denominator.
     * @throws CborException If `num / den` violates [era]'s [UnitInterval] rules.
     */
    @Throws(CborException::class)
    public fun governanceThreshold(
        num: Long,
        den: Long,
    ) {
        governanceThresholdValue = UnitInterval.of(num, den, era)
    }

    /**
     * Sets the governance proposal [UnitInterval] threshold directly.
     *
     * @param threshold Pre-built [UnitInterval].
     */
    public fun governanceThreshold(threshold: UnitInterval) {
        governanceThresholdValue = threshold
    }

    /**
     * Populates Dijkstra `guards` (`nonempty_oset<credential>`, key `14`).
     *
     * @param tag258 Whether to mark the set with CBOR Tag `258` (`era.encodeSetTag258` by default).
     * @param block Scoped builder lambda adding guard credentials.
     * @throws CborException If [era] is earlier than [CardanoEra.DIJKSTRA], the set is empty, or duplicates are added.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public fun guards(
        tag258: Boolean = era.encodeSetTag258,
        block: CardanoGuardsBuilder.() -> Unit,
    ) {
        if (era < CardanoEra.DIJKSTRA) {
            throw CborException("Dijkstra guards (key 14 credential set) requires DIJKSTRA era, got $era")
        }
        val builder = CardanoGuardsBuilder()
        builder.block()
        guardsSet = builder.build(tag258 = tag258)
    }

    /**
     * Populates Dijkstra `sub_transactions` (key `23`).
     *
     * @param tag258 Whether to mark the set with CBOR Tag `258` (`era.encodeSetTag258` by default).
     * @param block Scoped builder lambda adding [DijkstraSubTransaction] entries.
     * @throws CborException If [era] is earlier than [CardanoEra.DIJKSTRA], the set is empty, or duplicates are added.
     */
    @JvmOverloads
    @Throws(CborException::class)
    public fun subTransactions(
        tag258: Boolean = era.encodeSetTag258,
        block: DijkstraSubTransactionsBuilder.() -> Unit,
    ) {
        if (era < CardanoEra.DIJKSTRA) {
            throw CborException("Dijkstra sub_transactions (key 23) requires DIJKSTRA era, got $era")
        }
        val builder = DijkstraSubTransactionsBuilder()
        builder.block()
        subTransactionsSet = builder.build(tag258 = tag258)
    }

    /**
     * Populates Dijkstra `required_top_level_guards` (`{+ credential => plutus_data / nil}`, key `24`).
     *
     * @param block Scoped builder lambda adding guard credential entries.
     * @throws CborException If [era] is earlier than [CardanoEra.DIJKSTRA], the map is empty, or duplicate credentials are added.
     */
    @Throws(CborException::class)
    public fun requiredTopLevelGuards(block: RequiredTopLevelGuardsBuilder.() -> Unit) {
        if (era < CardanoEra.DIJKSTRA) {
            throw CborException("Dijkstra required_top_level_guards (key 24) requires DIJKSTRA era, got $era")
        }
        val builder = RequiredTopLevelGuardsBuilder()
        builder.block()
        requiredTopLevelGuardsMap = builder.build()
    }

    /**
     * Populates Dijkstra `direct_deposits` (`{+ reward_account => coin}`, key `25`).
     *
     * @param block Scoped builder lambda adding reward account deposit entries.
     * @throws CborException If [era] is earlier than [CardanoEra.DIJKSTRA], the map is empty, or duplicate accounts are added.
     */
    @Throws(CborException::class)
    public fun directDeposits(block: DirectDepositsBuilder.() -> Unit) {
        if (era < CardanoEra.DIJKSTRA) {
            throw CborException("Dijkstra direct_deposits (key 25) requires DIJKSTRA era, got $era")
        }
        val builder = DirectDepositsBuilder()
        builder.block()
        directDepositsMap = builder.build()
    }

    /**
     * Populates Dijkstra `account_balance_intervals` (`{+ reward_account => account_balance_interval}`, key `26`).
     *
     * @param block Scoped builder lambda adding ending balance constraints.
     * @throws CborException If [era] is earlier than [CardanoEra.DIJKSTRA], the map is empty, or duplicate accounts are added.
     */
    @Throws(CborException::class)
    public fun accountBalanceIntervals(block: AccountBalanceIntervalsBuilder.() -> Unit) {
        if (era < CardanoEra.DIJKSTRA) {
            throw CborException("Dijkstra account_balance_intervals (key 26) requires DIJKSTRA era, got $era")
        }
        val builder = AccountBalanceIntervalsBuilder()
        builder.block()
        accountBalanceIntervalsMap = builder.build()
    }

    /**
     * Populates Dijkstra `starting_account_balance_intervals` (`{+ reward_account => account_balance_interval}`, key `27`).
     *
     * @param block Scoped builder lambda adding starting balance constraints.
     * @throws CborException If [era] is earlier than [CardanoEra.DIJKSTRA], the map is empty, or duplicate accounts are added.
     */
    @Throws(CborException::class)
    public fun startingAccountBalanceIntervals(block: AccountBalanceIntervalsBuilder.() -> Unit) {
        if (era < CardanoEra.DIJKSTRA) {
            throw CborException("Dijkstra starting_account_balance_intervals (key 27) requires DIJKSTRA era, got $era")
        }
        val builder = AccountBalanceIntervalsBuilder()
        builder.block()
        startingAccountBalanceIntervalsMap = builder.build()
    }

    /**
     * Inserts a custom integer-keyed CBOR entry into [CardanoTxBody.rawFields] (such as `mint` `9` or `network_id` `15`).
     *
     * @param key Integer `transaction_body` map key.
     * @param value CBOR data item associated with [key].
     */
    public fun rawField(
        key: Long,
        value: CborDataItem,
    ) {
        rawFieldsMap[key] = value
    }

    internal fun build(): CardanoTxBody {
        val resolvedInputs =
            inputsSet
                ?: CborSet.of(
                    elements = emptyList(),
                    nonEmpty = era == CardanoEra.CONWAY || era == CardanoEra.BYRON,
                    rejectDuplicates = era.rejectDuplicateSetElements,
                    hasTag258 = era.encodeSetTag258,
                )
        val seedBody =
            CardanoTxBody(
                era = era,
                inputs = resolvedInputs,
                outputs = outputsList.toList(),
                fee = feeValue,
                ttl = ttlBits,
                validityIntervalStart = validityIntervalStartBits,
                scriptDataHash = scriptDataHashBytes,
                collateralInputs = collateralInputsSet,
                requiredSigners = requiredSignersSet,
                referenceInputs = referenceInputsSet,
                currentTreasuryValue = currentTreasuryValue,
                treasuryDonation = treasuryDonationValue,
                governanceThreshold = governanceThresholdValue,
                guards = guardsSet,
                subTransactions = subTransactionsSet,
                requiredTopLevelGuards = requiredTopLevelGuardsMap,
                directDeposits = directDepositsMap,
                accountBalanceIntervals = accountBalanceIntervalsMap,
                startingAccountBalanceIntervals = startingAccountBalanceIntervalsMap,
                rawFields = rawFieldsMap,
            )
        if (era == CardanoEra.BYRON) {
            return seedBody
        }
        val wireMap = seedBody.toDataItem(era) as CborMap
        val completeRawFields = LinkedHashMap<Long, CborDataItem>(wireMap.size)
        for ((k, v) in wireMap) {
            val intKey = (k as CborInteger).longValueExact()
            completeRawFields[intKey] = v
        }
        return CardanoTxBody(
            era = era,
            inputs = resolvedInputs,
            outputs = outputsList.toList(),
            fee = feeValue,
            ttl = ttlBits,
            validityIntervalStart = validityIntervalStartBits,
            scriptDataHash = scriptDataHashBytes,
            collateralInputs = collateralInputsSet,
            requiredSigners = requiredSignersSet,
            referenceInputs = referenceInputsSet,
            currentTreasuryValue = currentTreasuryValue,
            treasuryDonation = treasuryDonationValue,
            governanceThreshold = governanceThresholdValue,
            guards = guardsSet,
            subTransactions = subTransactionsSet,
            requiredTopLevelGuards = requiredTopLevelGuardsMap,
            directDeposits = directDepositsMap,
            accountBalanceIntervals = accountBalanceIntervalsMap,
            startingAccountBalanceIntervals = startingAccountBalanceIntervalsMap,
            rawFields = completeRawFields,
        )
    }
}

private fun dslUlongToBigInt(u64: ULong): BigInteger =
    if (u64 <= Long.MAX_VALUE.toULong()) {
        BigInteger.valueOf(u64.toLong())
    } else {
        BigInteger.valueOf(u64.toLong() and Long.MAX_VALUE).setBit(63)
    }

private fun dslValidateCoinBigInt(
    value: BigInteger,
    context: String,
): BigInteger {
    if (value < BigInteger.ZERO || value > CborInteger.MAX_VALUE) {
        throw CborException("$context must be in 0..2^64-1, got $value")
    }
    return value
}
