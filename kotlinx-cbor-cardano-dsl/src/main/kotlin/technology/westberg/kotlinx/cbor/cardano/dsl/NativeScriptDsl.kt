package technology.westberg.kotlinx.cbor.cardano.dsl

import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoCredential
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoNativeScript
import java.math.BigInteger

/**
 * Builds a [CardanoNativeScript] AST inside a scoped [NativeScriptScope] block.
 *
 * Supports Allegra through Conway native script variants (`0..5`) as well as Dijkstra's
 * `script_require_guard` (`(6, credential)`).
 *
 * @param block Scoped builder lambda returning the root [CardanoNativeScript].
 * @return Constructed [CardanoNativeScript].
 */
public fun nativeScript(block: NativeScriptScope.() -> CardanoNativeScript): CardanoNativeScript =
    NativeScriptScope.INSTANCE.block()

/**
 * `@CardanoCborDsl` scope providing factory functions for all [CardanoNativeScript] variants.
 */
@CardanoCborDsl
public open class NativeScriptScope internal constructor() {
    /**
     * Creates a `script_pubkey = (0, addr_keyhash)` native script from a 28-byte verification key hash.
     *
     * @param keyHash 28-byte verification key hash.
     * @return [CardanoNativeScript.PubKey] requiring a signature for [keyHash].
     * @throws CborException If `keyHash.size != 28`.
     */
    @Throws(CborException::class)
    public open fun sig(keyHash: ByteArray): CardanoNativeScript.PubKey = CardanoNativeScript.PubKey(keyHash)

    /**
     * Creates a `script_pubkey = (0, addr_keyhash)` native script from a 56-character hexadecimal key hash.
     *
     * @param keyHashHex 56-character hexadecimal string representing a 28-byte verification key hash.
     * @return [CardanoNativeScript.PubKey] requiring a signature for [keyHashHex].
     * @throws IllegalArgumentException If [keyHashHex] is not valid even-length hexadecimal.
     * @throws CborException If the decoded hash is not 28 bytes.
     */
    @OptIn(ExperimentalStdlibApi::class)
    @Throws(CborException::class)
    public open fun sig(keyHashHex: String): CardanoNativeScript.PubKey =
        CardanoNativeScript.PubKey(keyHashHex.hexToByteArray())

    /**
     * Creates a `script_all = (1, [ * native_script ])` conjunction script from child scripts added in [block].
     *
     * @param block Scoped list builder lambda populating child scripts.
     * @return [CardanoNativeScript.All] requiring all child scripts to succeed.
     */
    public open fun allOf(block: NativeScriptListBuilder.() -> Unit): CardanoNativeScript.All {
        val builder = NativeScriptListBuilder()
        builder.block()
        return CardanoNativeScript.All(builder.build())
    }

    /**
     * Creates a `script_any = (2, [ * native_script ])` disjunction script from child scripts added in [block].
     *
     * @param block Scoped list builder lambda populating child scripts.
     * @return [CardanoNativeScript.AnyScript] requiring at least one child script to succeed.
     */
    public open fun anyOf(block: NativeScriptListBuilder.() -> Unit): CardanoNativeScript.AnyScript {
        val builder = NativeScriptListBuilder()
        builder.block()
        return CardanoNativeScript.AnyScript(builder.build())
    }

    /**
     * Creates a `script_n_of_k = (3, n, [ * native_script ])` threshold script requiring at least [required] child scripts.
     *
     * @param required Minimum number of child scripts required to succeed.
     * @param block Scoped list builder lambda populating candidate child scripts.
     * @return [CardanoNativeScript.NOfK] threshold script.
     */
    public open fun nOfK(
        required: Int,
        block: NativeScriptListBuilder.() -> Unit,
    ): CardanoNativeScript.NOfK = nOfK(required.toLong(), block)

    /**
     * Creates a `script_n_of_k = (3, n, [ * native_script ])` threshold script requiring at least [required] child scripts.
     *
     * @param required Signed 64-bit minimum number of child scripts required to succeed.
     * @param block Scoped list builder lambda populating candidate child scripts.
     * @return [CardanoNativeScript.NOfK] threshold script.
     */
    public open fun nOfK(
        required: Long,
        block: NativeScriptListBuilder.() -> Unit,
    ): CardanoNativeScript.NOfK {
        val builder = NativeScriptListBuilder()
        builder.block()
        return CardanoNativeScript.NOfK(required, builder.build())
    }

    /**
     * Creates a `script_invalid_before = (4, slot)` timelock lower bound from a validated unsigned 64-bit [slot] (`0..2^64 - 1`).
     *
     * @param slot Unsigned 64-bit lower slot bound (`0` through `2^64 - 1`).
     * @return [CardanoNativeScript.InvalidBefore] timelock script.
     * @throws CborException If [slot] is negative or exceeds `2^64 - 1`.
     */
    @Throws(CborException::class)
    public open fun invalidBefore(slot: BigInteger): CardanoNativeScript.InvalidBefore = CardanoNativeScript.InvalidBefore(slot)

    /**
     * Creates a `script_invalid_before = (4, slot)` timelock lower bound from an unsigned 64-bit [slot].
     *
     * @param slot Unsigned 64-bit lower slot bound.
     * @return [CardanoNativeScript.InvalidBefore] timelock script.
     */
    @JvmSynthetic
    public open fun invalidBefore(slot: ULong): CardanoNativeScript.InvalidBefore = CardanoNativeScript.InvalidBefore(slot)

    /**
     * Creates a `script_invalid_before = (4, slot)` timelock lower bound from raw 64-bit [slot] bits.
     *
     * @param slot Non-negative (or raw unsigned 64-bit) lower slot bound.
     * @return [CardanoNativeScript.InvalidBefore] timelock script.
     */
    public open fun invalidBefore(slot: Long): CardanoNativeScript.InvalidBefore = CardanoNativeScript.InvalidBefore(slot)

    /**
     * Creates a `script_invalid_hereafter = (5, slot)` timelock upper bound from a validated unsigned 64-bit [slot] (`0..2^64 - 1`).
     *
     * @param slot Unsigned 64-bit upper slot bound (`0` through `2^64 - 1`).
     * @return [CardanoNativeScript.InvalidHereafter] timelock script.
     * @throws CborException If [slot] is negative or exceeds `2^64 - 1`.
     */
    @Throws(CborException::class)
    public open fun invalidHereafter(slot: BigInteger): CardanoNativeScript.InvalidHereafter =
        CardanoNativeScript.InvalidHereafter(slot)

    /**
     * Creates a `script_invalid_hereafter = (5, slot)` timelock upper bound from an unsigned 64-bit [slot].
     *
     * @param slot Unsigned 64-bit upper slot bound.
     * @return [CardanoNativeScript.InvalidHereafter] timelock script.
     */
    @JvmSynthetic
    public open fun invalidHereafter(slot: ULong): CardanoNativeScript.InvalidHereafter =
        CardanoNativeScript.InvalidHereafter(slot)

    /**
     * Creates a `script_invalid_hereafter = (5, slot)` timelock upper bound from raw 64-bit [slot] bits.
     *
     * @param slot Non-negative (or raw unsigned 64-bit) upper slot bound.
     * @return [CardanoNativeScript.InvalidHereafter] timelock script.
     */
    public open fun invalidHereafter(slot: Long): CardanoNativeScript.InvalidHereafter =
        CardanoNativeScript.InvalidHereafter(slot)

    /**
     * Creates a Dijkstra `script_require_guard = (6, credential)` native script requiring [credential].
     *
     * @param credential Required guard [CardanoCredential] (`KeyHash` or `ScriptHash`).
     * @return [CardanoNativeScript.RequireGuard] script node.
     */
    public open fun requireGuard(credential: CardanoCredential): CardanoNativeScript.RequireGuard =
        CardanoNativeScript.RequireGuard(credential)

    /**
     * Creates a Dijkstra `script_require_guard = (6, [0, keyHash])` native script requiring a 28-byte key-hash guard.
     *
     * @param keyHashHex 56-character hexadecimal string for a 28-byte verification key hash.
     * @return [CardanoNativeScript.RequireGuard] wrapping [CardanoCredential.KeyHash].
     * @throws IllegalArgumentException If [keyHashHex] is not valid hexadecimal.
     * @throws CborException If the decoded key hash is not 28 bytes.
     */
    @OptIn(ExperimentalStdlibApi::class)
    @Throws(CborException::class)
    public open fun requireKeyGuard(keyHashHex: String): CardanoNativeScript.RequireGuard =
        requireGuard(CardanoCredential.KeyHash(keyHashHex.hexToByteArray()))

    /**
     * Creates a Dijkstra `script_require_guard = (6, [1, scriptHash])` native script requiring a 28-byte script-hash guard.
     *
     * @param scriptHashHex 56-character hexadecimal string for a 28-byte script hash.
     * @return [CardanoNativeScript.RequireGuard] wrapping [CardanoCredential.ScriptHash].
     * @throws IllegalArgumentException If [scriptHashHex] is not valid hexadecimal.
     * @throws CborException If the decoded script hash is not 28 bytes.
     */
    @OptIn(ExperimentalStdlibApi::class)
    @Throws(CborException::class)
    public open fun requireScriptGuard(scriptHashHex: String): CardanoNativeScript.RequireGuard =
        requireGuard(CardanoCredential.ScriptHash(scriptHashHex.hexToByteArray()))

    internal companion object {
        internal val INSTANCE: NativeScriptScope = NativeScriptScope()
    }
}

/**
 * `@CardanoCborDsl` child-list builder for [NativeScriptScope.allOf], [NativeScriptScope.anyOf], and [NativeScriptScope.nOfK].
 *
 * Calling [sig], [allOf], [anyOf], [nOfK], [invalidBefore], [invalidHereafter], or [requireGuard] inside this scope
 * automatically appends the created [CardanoNativeScript] to the enclosing script list and returns it. Pre-built
 * [CardanoNativeScript] instances can also be appended via [add] or unary `+`.
 */
@CardanoCborDsl
public class NativeScriptListBuilder internal constructor() : NativeScriptScope() {
    private val scripts: ArrayList<CardanoNativeScript> = ArrayList()
    private var lastConstructed: CardanoNativeScript? = null

    private fun <T : CardanoNativeScript> record(script: T): T {
        scripts.add(script)
        lastConstructed = script
        return script
    }

    /**
     * Appends an existing [script] to this native script list.
     *
     * @param script Child [CardanoNativeScript] to append.
     */
    public fun add(script: CardanoNativeScript) {
        lastConstructed = null
        scripts.add(script)
    }

    /**
     * Appends this [CardanoNativeScript] to the enclosing [NativeScriptListBuilder] (avoiding duplicate insertion if invoked on a node just constructed by a builder function in this scope).
     *
     * @return This [CardanoNativeScript].
     */
    public operator fun CardanoNativeScript.unaryPlus(): CardanoNativeScript {
        if (this === lastConstructed) {
            lastConstructed = null
        } else {
            scripts.add(this)
        }
        return this
    }

    override fun sig(keyHash: ByteArray): CardanoNativeScript.PubKey = record(super.sig(keyHash))

    override fun sig(keyHashHex: String): CardanoNativeScript.PubKey = record(super.sig(keyHashHex))

    override fun allOf(block: NativeScriptListBuilder.() -> Unit): CardanoNativeScript.All = record(super.allOf(block))

    override fun anyOf(block: NativeScriptListBuilder.() -> Unit): CardanoNativeScript.AnyScript = record(super.anyOf(block))

    override fun nOfK(
        required: Int,
        block: NativeScriptListBuilder.() -> Unit,
    ): CardanoNativeScript.NOfK = record(super.nOfK(required, block))

    override fun nOfK(
        required: Long,
        block: NativeScriptListBuilder.() -> Unit,
    ): CardanoNativeScript.NOfK = record(super.nOfK(required, block))

    override fun invalidBefore(slot: BigInteger): CardanoNativeScript.InvalidBefore = record(super.invalidBefore(slot))

    @JvmSynthetic
    override fun invalidBefore(slot: ULong): CardanoNativeScript.InvalidBefore = record(super.invalidBefore(slot))

    override fun invalidBefore(slot: Long): CardanoNativeScript.InvalidBefore = record(super.invalidBefore(slot))

    override fun invalidHereafter(slot: BigInteger): CardanoNativeScript.InvalidHereafter = record(super.invalidHereafter(slot))

    @JvmSynthetic
    override fun invalidHereafter(slot: ULong): CardanoNativeScript.InvalidHereafter = record(super.invalidHereafter(slot))

    override fun invalidHereafter(slot: Long): CardanoNativeScript.InvalidHereafter = record(super.invalidHereafter(slot))

    override fun requireGuard(credential: CardanoCredential): CardanoNativeScript.RequireGuard =
        record(super.requireGuard(credential))

    override fun requireKeyGuard(keyHashHex: String): CardanoNativeScript.RequireGuard =
        record(super.requireKeyGuard(keyHashHex))

    override fun requireScriptGuard(scriptHashHex: String): CardanoNativeScript.RequireGuard =
        record(super.requireScriptGuard(scriptHashHex))

    @JvmSynthetic
    internal fun build(): List<CardanoNativeScript> = scripts
}
