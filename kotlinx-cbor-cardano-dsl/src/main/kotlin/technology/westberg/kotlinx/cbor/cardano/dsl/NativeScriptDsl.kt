package technology.westberg.kotlinx.cbor.cardano.dsl

import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoCredential
import technology.westberg.kotlinx.cbor.cardano.ledger.CardanoNativeScript
import technology.westberg.kotlinx.cbor.dsl.CborDsl
import java.math.BigInteger

/**
 * Builds a [CardanoNativeScript] AST inside a pure `@CborDsl`-scoped [NativeScriptScope] block.
 *
 * Supports Allegra through Conway native script variants (`0..5`) as well as Dijkstra's
 * `script_require_guard` (`(6, credential)`).
 *
 * @param block Pure value factory lambda returning the root [CardanoNativeScript].
 * @return Constructed [CardanoNativeScript].
 */
public fun nativeScript(block: NativeScriptScope.() -> CardanoNativeScript): CardanoNativeScript =
    NativeScriptScope.INSTANCE.block()

/**
 * Pure `@CborDsl` value factory scope for constructing standalone [CardanoNativeScript] variants
 * without mutating any enclosing script list builder.
 */
@CborDsl
public class NativeScriptScope internal constructor() {
    /**
     * Creates a `script_pubkey = (0, addr_keyhash)` native script from a 28-byte verification key hash.
     *
     * @param keyHash 28-byte verification key hash.
     * @return [CardanoNativeScript.PubKey] requiring a signature for [keyHash].
     * @throws CborException If `keyHash.size != 28`.
     */
    @Throws(CborException::class)
    public fun sig(keyHash: ByteArray): CardanoNativeScript.PubKey = CardanoNativeScript.PubKey(keyHash)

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
    public fun sig(keyHashHex: String): CardanoNativeScript.PubKey =
        CardanoNativeScript.PubKey(keyHashHex.hexToByteArray())

    /**
     * Creates a `script_all = (1, [ * native_script ])` conjunction script from child scripts added in [block].
     *
     * @param block Scoped list builder lambda populating child scripts.
     * @return [CardanoNativeScript.All] requiring all child scripts to succeed.
     */
    public fun allOf(block: NativeScriptListBuilder.() -> Unit): CardanoNativeScript.All {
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
    public fun anyOf(block: NativeScriptListBuilder.() -> Unit): CardanoNativeScript.AnyScript {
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
    public fun nOfK(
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
    public fun nOfK(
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
    public fun invalidBefore(slot: BigInteger): CardanoNativeScript.InvalidBefore = CardanoNativeScript.InvalidBefore(slot)

    /**
     * Creates a `script_invalid_before = (4, slot)` timelock lower bound from an unsigned 64-bit [slot].
     *
     * @param slot Unsigned 64-bit lower slot bound.
     * @return [CardanoNativeScript.InvalidBefore] timelock script.
     */
    @JvmSynthetic
    public fun invalidBefore(slot: ULong): CardanoNativeScript.InvalidBefore = CardanoNativeScript.InvalidBefore(slot)

    /**
     * Creates a `script_invalid_before = (4, slot)` timelock lower bound from raw 64-bit [slot] bits.
     *
     * @param slot Non-negative (or raw unsigned 64-bit) lower slot bound.
     * @return [CardanoNativeScript.InvalidBefore] timelock script.
     */
    public fun invalidBefore(slot: Long): CardanoNativeScript.InvalidBefore = CardanoNativeScript.InvalidBefore(slot)

    /**
     * Creates a `script_invalid_hereafter = (5, slot)` timelock upper bound from a validated unsigned 64-bit [slot] (`0..2^64 - 1`).
     *
     * @param slot Unsigned 64-bit upper slot bound (`0` through `2^64 - 1`).
     * @return [CardanoNativeScript.InvalidHereafter] timelock script.
     * @throws CborException If [slot] is negative or exceeds `2^64 - 1`.
     */
    @Throws(CborException::class)
    public fun invalidHereafter(slot: BigInteger): CardanoNativeScript.InvalidHereafter =
        CardanoNativeScript.InvalidHereafter(slot)

    /**
     * Creates a `script_invalid_hereafter = (5, slot)` timelock upper bound from an unsigned 64-bit [slot].
     *
     * @param slot Unsigned 64-bit upper slot bound.
     * @return [CardanoNativeScript.InvalidHereafter] timelock script.
     */
    @JvmSynthetic
    public fun invalidHereafter(slot: ULong): CardanoNativeScript.InvalidHereafter =
        CardanoNativeScript.InvalidHereafter(slot)

    /**
     * Creates a `script_invalid_hereafter = (5, slot)` timelock upper bound from raw 64-bit [slot] bits.
     *
     * @param slot Non-negative (or raw unsigned 64-bit) upper slot bound.
     * @return [CardanoNativeScript.InvalidHereafter] timelock script.
     */
    public fun invalidHereafter(slot: Long): CardanoNativeScript.InvalidHereafter =
        CardanoNativeScript.InvalidHereafter(slot)

    /**
     * Creates a Dijkstra `script_require_guard = (6, credential)` native script requiring [credential].
     *
     * @param credential Required guard [CardanoCredential] (`KeyHash` or `ScriptHash`).
     * @return [CardanoNativeScript.RequireGuard] script node.
     */
    public fun requireGuard(credential: CardanoCredential): CardanoNativeScript.RequireGuard =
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
    public fun requireKeyGuard(keyHashHex: String): CardanoNativeScript.RequireGuard =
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
    public fun requireScriptGuard(scriptHashHex: String): CardanoNativeScript.RequireGuard =
        requireGuard(CardanoCredential.ScriptHash(scriptHashHex.hexToByteArray()))

    internal companion object {
        internal val INSTANCE: NativeScriptScope = NativeScriptScope()
    }
}

/**
 * Imperative `@CborDsl` child-list builder for [NativeScriptScope.allOf], [NativeScriptScope.anyOf], and [NativeScriptScope.nOfK].
 *
 * Every method returns [Unit] and appends directly to this script list (`sig`, `allOf`, `anyOf`, `nOfK`,
 * `invalidBefore`, `invalidHereafter`, `requireGuard`, `requireKeyGuard`, `requireScriptGuard`, `add`, `addAll`).
 * To construct reusable standalone scripts without mutating this list, use top-level [nativeScript].
 */
@CborDsl
public class NativeScriptListBuilder internal constructor() {
    private val scripts: ArrayList<CardanoNativeScript> = ArrayList()

    /**
     * Appends an existing [script] to this native script list.
     *
     * @param script Child [CardanoNativeScript] to append.
     */
    public fun add(script: CardanoNativeScript) {
        scripts.add(script)
    }

    /**
     * Appends all [scripts] to this native script list.
     *
     * @param scripts Sequence of child [CardanoNativeScript] instances to append.
     */
    public fun addAll(scripts: Iterable<CardanoNativeScript>) {
        this.scripts.addAll(scripts)
    }

    /** Appends a `script_pubkey` native script for 28-byte [keyHash]. */
    @Throws(CborException::class)
    public fun sig(keyHash: ByteArray) {
        scripts.add(NativeScriptScope.INSTANCE.sig(keyHash))
    }

    /** Appends a `script_pubkey` native script for 56-character hex [keyHashHex]. */
    @Throws(CborException::class)
    public fun sig(keyHashHex: String) {
        scripts.add(NativeScriptScope.INSTANCE.sig(keyHashHex))
    }

    /** Appends a nested `script_all` conjunction script populated by [block]. */
    public fun allOf(block: NativeScriptListBuilder.() -> Unit) {
        scripts.add(NativeScriptScope.INSTANCE.allOf(block))
    }

    /** Appends a nested `script_any` disjunction script populated by [block]. */
    public fun anyOf(block: NativeScriptListBuilder.() -> Unit) {
        scripts.add(NativeScriptScope.INSTANCE.anyOf(block))
    }

    /** Appends a nested `script_n_of_k` threshold script requiring at least [required] child scripts. */
    public fun nOfK(
        required: Int,
        block: NativeScriptListBuilder.() -> Unit,
    ) {
        scripts.add(NativeScriptScope.INSTANCE.nOfK(required, block))
    }

    /** Appends a nested `script_n_of_k` threshold script requiring at least [required] child scripts. */
    public fun nOfK(
        required: Long,
        block: NativeScriptListBuilder.() -> Unit,
    ) {
        scripts.add(NativeScriptScope.INSTANCE.nOfK(required, block))
    }

    /** Appends a `script_invalid_before` timelock lower bound for unsigned 64-bit [slot]. */
    @Throws(CborException::class)
    public fun invalidBefore(slot: BigInteger) {
        scripts.add(NativeScriptScope.INSTANCE.invalidBefore(slot))
    }

    /** Appends a `script_invalid_before` timelock lower bound for unsigned 64-bit [slot]. */
    @JvmSynthetic
    public fun invalidBefore(slot: ULong) {
        scripts.add(NativeScriptScope.INSTANCE.invalidBefore(slot))
    }

    /** Appends a `script_invalid_before` timelock lower bound for raw 64-bit [slot] bits. */
    public fun invalidBefore(slot: Long) {
        scripts.add(NativeScriptScope.INSTANCE.invalidBefore(slot))
    }

    /** Appends a `script_invalid_hereafter` timelock upper bound for unsigned 64-bit [slot]. */
    @Throws(CborException::class)
    public fun invalidHereafter(slot: BigInteger) {
        scripts.add(NativeScriptScope.INSTANCE.invalidHereafter(slot))
    }

    /** Appends a `script_invalid_hereafter` timelock upper bound for unsigned 64-bit [slot]. */
    @JvmSynthetic
    public fun invalidHereafter(slot: ULong) {
        scripts.add(NativeScriptScope.INSTANCE.invalidHereafter(slot))
    }

    /** Appends a `script_invalid_hereafter` timelock upper bound for raw 64-bit [slot] bits. */
    public fun invalidHereafter(slot: Long) {
        scripts.add(NativeScriptScope.INSTANCE.invalidHereafter(slot))
    }

    /** Appends a Dijkstra `script_require_guard` native script requiring [credential]. */
    public fun requireGuard(credential: CardanoCredential) {
        scripts.add(NativeScriptScope.INSTANCE.requireGuard(credential))
    }

    /** Appends a Dijkstra `script_require_guard` native script requiring key-hash [keyHashHex]. */
    @Throws(CborException::class)
    public fun requireKeyGuard(keyHashHex: String) {
        scripts.add(NativeScriptScope.INSTANCE.requireKeyGuard(keyHashHex))
    }

    /** Appends a Dijkstra `script_require_guard` native script requiring script-hash [scriptHashHex]. */
    @Throws(CborException::class)
    public fun requireScriptGuard(scriptHashHex: String) {
        scripts.add(NativeScriptScope.INSTANCE.requireScriptGuard(scriptHashHex))
    }

    @JvmSynthetic
    internal fun build(): List<CardanoNativeScript> = scripts
}
