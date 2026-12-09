package technology.westberg.kotlinx.cbor.cardano.dsl

/**
 * Legacy scope marker for Cardano CBOR builders.
 *
 * All Cardano and CBOR builders now share [technology.westberg.kotlinx.cbor.dsl.CborDsl] so cross-module nesting
 * (such as `cborMap`, `cborSet`, `plutusData`, `nativeScript`, and `cardanoTxBody`) enforces unified receiver isolation.
 */
@Deprecated(
    message = "Use @CborDsl instead so CBOR and Cardano builders share a single @DslMarker scope.",
    replaceWith = ReplaceWith("CborDsl", "technology.westberg.kotlinx.cbor.dsl.CborDsl"),
)
@DslMarker
@Target(AnnotationTarget.CLASS, AnnotationTarget.TYPE)
public annotation class CardanoCborDsl
