package technology.westberg.kotlinx.cbor.cardano.dsl

import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborEncoderConfig
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.cardano.CardanoCbor
import technology.westberg.kotlinx.cbor.cardano.CardanoEra
import technology.westberg.kotlinx.cbor.cardano.CborSet
import technology.westberg.kotlinx.cbor.cardano.KeepRaw
import technology.westberg.kotlinx.cbor.cardano.NonNegativeInterval
import technology.westberg.kotlinx.cbor.cardano.PositiveInterval
import technology.westberg.kotlinx.cbor.cardano.UnitInterval
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoTxBody
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoTxOutput
import technology.westberg.kotlinx.cbor.cardano.ledger.DatumOption
import technology.westberg.kotlinx.cbor.dsl.CborDsl
import technology.westberg.kotlinx.cbor.dsl.cborMap
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborSimpleValue
import technology.westberg.kotlinx.cbor.model.CborTag
import technology.westberg.kotlinx.cbor.model.CborTextString
import java.math.BigInteger

/**
 * Wraps [value] together with the CBOR wire bytes produced by [encoder] in a [KeepRaw] envelope.
 *
 * @param T Domain value type.
 * @param value Domain value to retain alongside its encoded CBOR wire bytes.
 * @param encoder Function serializing [value] into CBOR wire bytes.
 * @return [KeepRaw] retaining [value] and a defensive copy of the bytes produced by [encoder].
 */
public fun <T> keepRaw(
    value: T,
    encoder: (T) -> ByteArray,
): KeepRaw<T> = KeepRaw.unsafeFromRawBytes(value, encoder(value))

/**
 * Wraps [item] in a [KeepRaw] envelope, preserving its locked wire slice when available via [Cbor.rawBytesOrNull]
 * or encoding it with [config] when constructed in memory.
 *
 * @param item [CborDataItem] to wrap.
 * @param config Fallback [CborEncoderConfig] applied when [item] has no attached wire slice.
 * @return [KeepRaw] retaining [item] and its CBOR wire bytes.
 * @throws CborException If encoding an in-memory [item] under [config] fails.
 */
@JvmOverloads
@Throws(CborException::class)
public fun keepRaw(
    item: CborDataItem,
    config: CborEncoderConfig = CborEncoderConfig.DEFAULT,
): KeepRaw<CborDataItem> {
    val bytes = Cbor.rawBytesOrNull(item) ?: Cbor.encodeToByteArray(item, config)
    return KeepRaw.unsafeFromRawBytes(item, bytes)
}

/**
 * Imperative `@CborDsl`-scoped builder for constructing an ordered duplicate-rejecting [CborSet] inside [cborSet].
 *
 * Prevents nested `cborSet { ... }` blocks from invoking mutators on enclosing CBOR or Cardano builders.
 *
 * @param T Set element type.
 */
@CborDsl
public class CborSetBuilder<T> internal constructor() {
    private val elements: MutableList<T> = mutableListOf()

    /**
     * Appends [element] to the set being built.
     *
     * @param element Element to append.
     */
    public fun add(element: T) {
        elements.add(element)
    }

    /**
     * Appends all [elements] to the set being built.
     *
     * @param elements Sequence of elements to append.
     */
    public fun addAll(elements: Iterable<T>) {
        this.elements.addAll(elements)
    }

    internal fun build(tag258: Boolean): CborSet<T> =
        CborSet.of(elements, nonEmpty = false, rejectDuplicates = true, hasTag258 = tag258)
}

/**
 * Builds an ordered duplicate-rejecting [CborSet] populated by mutating a `@CborDsl`-scoped [CborSetBuilder] inside [block].
 *
 * @param T Set element type.
 * @param tag258 Whether [CborSet.hasTag258] (`#6.258`) is set on the returned [CborSet].
 * @param block Scoped builder lambda appending unique elements in desired wire order.
 * @return Constructed [CborSet].
 * @throws CborException If [block] appends duplicate elements.
 */
@JvmOverloads
@Throws(CborException::class)
public fun <T> cborSet(
    tag258: Boolean = true,
    block: CborSetBuilder<T>.() -> Unit,
): CborSet<T> {
    val builder = CborSetBuilder<T>()
    builder.block()
    return builder.build(tag258 = tag258)
}

/**
 * Creates a strict reduced [UnitInterval] (`#6.30([uint, uint])`) enforcing `0 <= numerator <= denominator`.
 *
 * @param numerator Non-negative rational numerator (`<= denominator`).
 * @param denominator Positive rational denominator (`> 0`).
 * @return Reduced [UnitInterval].
 * @throws CborException If [numerator] is negative, [denominator] is non-positive, or `numerator > denominator`.
 */
@Throws(CborException::class)
public fun unitInterval(
    numerator: Long,
    denominator: Long,
): UnitInterval = UnitInterval(numerator, denominator)

/**
 * Creates a strict reduced [UnitInterval] (`#6.30([uint, uint])`) from unsigned 64-bit [BigInteger] bounds.
 *
 * @param numerator Non-negative rational numerator (`0 <= numerator <= denominator <= 2^64 - 1`).
 * @param denominator Positive rational denominator (`1 <= denominator <= 2^64 - 1`).
 * @return Reduced [UnitInterval].
 * @throws CborException If bounds are violated or `numerator > denominator`.
 */
@Throws(CborException::class)
public fun unitInterval(
    numerator: BigInteger,
    denominator: BigInteger,
): UnitInterval = UnitInterval(numerator, denominator)

/**
 * Creates a reduced [NonNegativeInterval] (`#6.30([uint, positive_int])`) from signed 64-bit bounds.
 *
 * @param numerator Non-negative rational numerator (`>= 0`).
 * @param denominator Positive rational denominator (`> 0`).
 * @return Reduced [NonNegativeInterval].
 * @throws CborException If [numerator] is negative or [denominator] is non-positive.
 */
@Throws(CborException::class)
public fun nonNegativeInterval(
    numerator: Long,
    denominator: Long,
): NonNegativeInterval = NonNegativeInterval(numerator, denominator)

/**
 * Creates a reduced [NonNegativeInterval] (`#6.30([uint, positive_int])`) from unsigned 64-bit [BigInteger] bounds.
 *
 * @param numerator Non-negative rational numerator (`0 <= numerator <= 2^64 - 1`).
 * @param denominator Positive rational denominator (`1 <= denominator <= 2^64 - 1`).
 * @return Reduced [NonNegativeInterval].
 * @throws CborException If bounds are violated.
 */
@Throws(CborException::class)
public fun nonNegativeInterval(
    numerator: BigInteger,
    denominator: BigInteger,
): NonNegativeInterval = NonNegativeInterval(numerator, denominator)

/**
 * Creates a reduced [PositiveInterval] (`#6.30([positive_int, positive_int])`) from positive signed 64-bit bounds.
 *
 * @param numerator Positive rational numerator (`> 0`).
 * @param denominator Positive rational denominator (`> 0`).
 * @return Reduced [PositiveInterval].
 * @throws CborException If [numerator] or [denominator] is non-positive.
 */
@Throws(CborException::class)
public fun positiveInterval(
    numerator: Long,
    denominator: Long,
): PositiveInterval = PositiveInterval(numerator, denominator)

/**
 * Creates a reduced [PositiveInterval] (`#6.30([positive_int, positive_int])`) from positive unsigned 64-bit [BigInteger] bounds.
 *
 * @param numerator Positive rational numerator (`1 <= numerator <= 2^64 - 1`).
 * @param denominator Positive rational denominator (`1 <= denominator <= 2^64 - 1`).
 * @return Reduced [PositiveInterval].
 * @throws CborException If bounds are violated.
 */
@Throws(CborException::class)
public fun positiveInterval(
    numerator: BigInteger,
    denominator: BigInteger,
): PositiveInterval = PositiveInterval(numerator, denominator)

/**
 * Converts this [CardanoTxOutput] into its era-appropriate CBOR representation:
 * a legacy 2- or 3-element array `[address, amount, datum_hash?]` for [CardanoEra.SHELLEY] through
 * [CardanoEra.ALONZO] (when no post-Alonzo fields or `rawFields` are present), or a Babbage+ integer-keyed
 * map `{0: address, 1: amount, 2?: datum_option, 3?: script_ref}` for [CardanoEra.BABBAGE] through [CardanoEra.DIJKSTRA].
 *
 * @param era Target ledger era governing transaction output wire representation (defaults to [CardanoEra.CONWAY]).
 * @return [CborDataItem] representing this transaction output.
 * @throws CborException If this output contains post-Alonzo fields incompatible with [era].
 */
@JvmOverloads
@Throws(CborException::class)
public fun CardanoTxOutput.toDataItem(era: CardanoEra = CardanoEra.CONWAY): CborDataItem {
    val multiAssetMap = multiAsset ?: typedMultiAsset?.toCborMap()
    val amountItem: CborDataItem =
        if (multiAssetMap != null) {
            if (era < CardanoEra.MARY) {
                throw CborException("Transaction output multiAsset requires MARY or later era, got $era")
            }
            CborArray(mutableListOf(CborInteger(lovelace), multiAssetMap))
        } else {
            CborInteger(lovelace)
        }
    val datum = datumOption
    val ref = scriptRef
    if (era <= CardanoEra.ALONZO && ref == null && datum !is DatumOption.Inline && rawFields.isEmpty()) {
        if (era < CardanoEra.ALONZO && datum != null) {
            throw CborException("Transaction output datumHash requires ALONZO or later era, got $era")
        }
        val items = mutableListOf<CborDataItem>(CborByteString(LongByteBuffer.wrap(address())), amountItem)
        if (datum is DatumOption.Hash) {
            items.add(CborByteString(LongByteBuffer.wrap(datum.hash())))
        }
        return CborArray(items)
    }
    if (era <= CardanoEra.ALONZO && (ref != null || datum is DatumOption.Inline)) {
        throw CborException("Inline datum and scriptRef require BABBAGE or later era, got $era")
    }
    return cborMap(canonical = false) {
        for ((k, v) in rawFields) {
            if (k != 0L && k != 1L && k != 2L && k != 3L) {
                put(k, v)
            }
        }
        put(0L, CborByteString(LongByteBuffer.wrap(address())))
        put(1L, amountItem)
        when (datum) {
            is DatumOption.Hash ->
                put(
                    2L,
                    CborArray(
                        mutableListOf(
                            CborInteger(0L),
                            CborByteString(LongByteBuffer.wrap(datum.hash())),
                        ),
                    ),
                )
            is DatumOption.Inline ->
                put(
                    2L,
                    CborArray(
                        mutableListOf(
                            CborInteger(1L),
                            datum.data.toEmbeddedCborTag24(),
                        ),
                    ),
                )
            null -> Unit
        }
        if (ref != null) {
            put(3L, ref.toEmbeddedCborTag24())
        }
    }
}

private val DIJKSTRA_BODY_KEYS: Set<Long> = setOf(23L, 24L, 25L, 26L, 27L)
private val MODELED_BODY_KEYS: Set<Long> =
    setOf(0L, 1L, 2L, 3L, 8L, 11L, 13L, 14L, 18L, 21L, 22L, 23L, 24L, 25L, 26L, 27L)

/**
 * Converts this [CardanoTxBody] into its era-appropriate CBOR representation (`transaction_body` integer-keyed map
 * for [CardanoEra.SHELLEY] through [CardanoEra.DIJKSTRA], or 3-element Byron array `[inputs, outputs, {}]` for [CardanoEra.BYRON]).
 *
 * @param era Target ledger era governing `CborSet` Tag `258` framing, output encoding, and Dijkstra-only field checks (defaults to [CardanoTxBody.era]).
 * @return [CborDataItem] representing this transaction body.
 * @throws CborException If [era] forbids fields populated on this [CardanoTxBody] or if CBOR conversion fails.
 */
@OptIn(ExperimentalStdlibApi::class)
@JvmOverloads
@Throws(CborException::class)
public fun CardanoTxBody.toDataItem(era: CardanoEra = this.era): CborDataItem {
    if (era == CardanoEra.BYRON) {
        if (inputs.isEmpty()) {
            throw CborException("Byron transaction inputs must not be empty")
        }
        val byronInputs =
            CborArray(
                inputs.mapTo(ArrayList<CborDataItem>(inputs.size)) { inp ->
                    val ptrBytes = Cbor.encodeToByteArray(inp.toDataItem(), CardanoEra.BYRON.encoderConfig)
                    CborArray(mutableListOf<CborDataItem>(CborInteger(0L), KeepRaw.encodeTag24(ptrBytes)))
                },
            )
        val byronOutputs =
            CborArray(
                outputs.mapTo(ArrayList<CborDataItem>(outputs.size)) { out ->
                    val addrItem = Cbor.decodeFull(out.address(), CardanoEra.BYRON.decoderConfig)
                    CborArray(mutableListOf<CborDataItem>(addrItem, CborInteger(out.lovelace)))
                },
            )
        return CborArray(mutableListOf<CborDataItem>(byronInputs, byronOutputs, CborMap()))
    }

    if (era < CardanoEra.DIJKSTRA) {
        if (
            subTransactions != null ||
            requiredTopLevelGuards != null ||
            directDeposits != null ||
            accountBalanceIntervals != null ||
            startingAccountBalanceIntervals != null ||
            DIJKSTRA_BODY_KEYS.any { rawFields.containsKey(it) }
        ) {
            throw CborException("Dijkstra-only transaction_body fields (keys 23..27) require DIJKSTRA era, got $era")
        }
    }
    if (era == CardanoEra.CONWAY && inputs.isEmpty()) {
        throw CborException("CONWAY transaction_body inputs (key 0) must not be empty")
    }

    val orderedEntries = LinkedHashMap<Long, CborDataItem>()
    for ((k, v) in rawFields) {
        if (k !in MODELED_BODY_KEYS) {
            orderedEntries[k] = v
        }
    }

    orderedEntries[0L] =
        inputs.toDataItem(era, includeTag258 = inputs.hasTag258 && era.allowSetTag258) { it.toDataItem() }
    orderedEntries[1L] = CborArray(outputs.mapTo(ArrayList(outputs.size)) { it.toDataItem(era) })
    orderedEntries[2L] = CborInteger(fee)
    ttlValue?.let { orderedEntries[3L] = CborInteger(it) }
    validityIntervalStartValue?.let { orderedEntries[8L] = CborInteger(it) }
    if (mint != null && !orderedEntries.containsKey(9L)) {
        if (era < CardanoEra.MARY) {
            throw CborException("transaction_body.mint (key 9) requires MARY or later era, got $era")
        }
        orderedEntries[9L] = mint!!.toCborMap()
    }
    scriptDataHash()?.let { orderedEntries[11L] = CborByteString(LongByteBuffer.wrap(it)) }
    collateralInputs?.let { set ->
        orderedEntries[13L] =
            set.toDataItem(era, includeTag258 = set.hasTag258 && era.allowSetTag258) { it.toDataItem() }
    }
    val bodyGuards = guards
    val bodySigners = requiredSigners
    if (era >= CardanoEra.DIJKSTRA && bodyGuards != null && bodySigners == null) {
        orderedEntries[14L] =
            bodyGuards.toDataItem(era, includeTag258 = bodyGuards.hasTag258) { it.toDataItem() }
    } else if (bodySigners != null) {
        orderedEntries[14L] =
            bodySigners.toDataItem(era, includeTag258 = bodySigners.hasTag258 && era.allowSetTag258) { hex ->
                CborByteString(LongByteBuffer.wrap(hex.hexToByteArray()))
            }
    } else if (bodyGuards != null) {
        if (era < CardanoEra.DIJKSTRA) {
            throw CborException("Credential guards under transaction_body key 14 require DIJKSTRA era, got $era")
        }
        orderedEntries[14L] =
            bodyGuards.toDataItem(era, includeTag258 = bodyGuards.hasTag258) { it.toDataItem() }
    }
    referenceInputs?.let { set ->
        orderedEntries[18L] =
            set.toDataItem(era, includeTag258 = set.hasTag258 && era.allowSetTag258) { it.toDataItem() }
    }
    if (!orderedEntries.containsKey(20L)) {
        if (proposalProcedures.isNotEmpty()) {
            if (era < CardanoEra.CONWAY) {
                throw CborException("transaction_body.proposal_procedures (key 20) requires CONWAY or later era, got $era")
            }
            orderedEntries[20L] =
                CborArray(
                    proposalProcedures.mapTo(ArrayList(proposalProcedures.size)) { it.toDataItem() },
                    if (era.allowSetTag258) CborTag(CborSet.SET_TAG) else null,
                    false,
                    false,
                )
        } else if (governanceThreshold != null) {
            if (era < CardanoEra.CONWAY) {
                throw CborException("transaction_body.proposal_procedures (key 20) requires CONWAY or later era, got $era")
            }
            val govAction =
                CborArray(
                    mutableListOf(
                        CborInteger(4L),
                        CborSimpleValue.NULL,
                        CborArray(mutableListOf(), CborTag(CborSet.SET_TAG), false, false),
                        CborMap(),
                        governanceThreshold!!.toDataItem(),
                    ),
                )
            val anchor =
                CborArray(
                    mutableListOf(
                        CborTextString(""),
                        CborByteString(LongByteBuffer.wrap(ByteArray(32))),
                    ),
                )
            val fallbackRewardAccount = ByteArray(29).also { it[0] = 0xe0.toByte() }
            val proposal =
                CborArray(
                    mutableListOf(
                        CborInteger(0L),
                        CborByteString(LongByteBuffer.wrap(fallbackRewardAccount)),
                        govAction,
                        anchor,
                    ),
                )
            orderedEntries[20L] =
                CborArray(
                    mutableListOf<CborDataItem>(proposal),
                    if (era.allowSetTag258) CborTag(CborSet.SET_TAG) else null,
                    false,
                    false,
                )
        }
    }
    currentTreasuryValue?.let { orderedEntries[21L] = CborInteger(it) }
    treasuryDonation?.let { donation ->
        if (donation <= BigInteger.ZERO) {
            throw CborException("transaction_body.treasury_donation (key 22) must be strictly positive (> 0)")
        }
        orderedEntries[22L] = CborInteger(donation)
    }
    subTransactions?.let { subs ->
        orderedEntries[23L] =
            subs.toDataItem(era, includeTag258 = subs.hasTag258) { subKeepRaw ->
                subKeepRaw.toDataItem(era)
            }
    }
    requiredTopLevelGuards?.let { reqGuards ->
        if (reqGuards.isEmpty()) {
            throw CborException("Dijkstra required_top_level_guards (key 24) must be non-empty")
        }
        orderedEntries[24L] =
            cborMap(canonical = false) {
                for ((cred, data) in reqGuards) {
                    put(cred.toDataItem(), data?.toDataItem() ?: CborSimpleValue.NULL)
                }
            }
    }
    directDeposits?.let { deposits ->
        if (deposits.isEmpty()) {
            throw CborException("Dijkstra direct_deposits (key 25) must be non-empty")
        }
        orderedEntries[25L] =
            cborMap(canonical = false) {
                for ((rewardHex, coin) in deposits) {
                    put(CborByteString(LongByteBuffer.wrap(rewardHex.hexToByteArray())), CborInteger(coin))
                }
            }
    }
    accountBalanceIntervals?.let { intervals ->
        if (intervals.isEmpty()) {
            throw CborException("Dijkstra account_balance_intervals (key 26) must be non-empty")
        }
        orderedEntries[26L] =
            cborMap(canonical = false) {
                for ((rewardHex, interval) in intervals) {
                    put(CborByteString(LongByteBuffer.wrap(rewardHex.hexToByteArray())), interval.toDataItem())
                }
            }
    }
    startingAccountBalanceIntervals?.let { intervals ->
        if (intervals.isEmpty()) {
            throw CborException("Dijkstra starting_account_balance_intervals (key 27) must be non-empty")
        }
        orderedEntries[27L] =
            cborMap(canonical = false) {
                for ((rewardHex, interval) in intervals) {
                    put(CborByteString(LongByteBuffer.wrap(rewardHex.hexToByteArray())), interval.toDataItem())
                }
            }
    }

    val sortedKeys = orderedEntries.keys.sorted()
    return cborMap(canonical = false) {
        for (key in sortedKeys) {
            put(key, orderedEntries.getValue(key))
        }
    }
}

/**
 * Encodes this [CardanoTxBody] into CBOR bytes under [era] rules using [CardanoCbor].
 *
 * @param era Target ledger era supplying [CardanoCbor] configuration and `transaction_body` framing rules (defaults to [CardanoTxBody.era]).
 * @return Serialized CBOR byte array for this transaction body.
 * @throws CborException If [toDataItem] or CBOR serialization fails under [era] rules.
 */
@JvmOverloads
@Throws(CborException::class)
public fun CardanoTxBody.encodeToByteArray(era: CardanoEra = this.era): ByteArray =
    CardanoCbor(era).encodeToByteArray(toDataItem(era))
