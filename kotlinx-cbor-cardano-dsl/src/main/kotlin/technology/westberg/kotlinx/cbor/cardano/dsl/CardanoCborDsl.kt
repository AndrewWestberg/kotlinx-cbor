package technology.westberg.kotlinx.cbor.cardano.dsl

/**
 * Scope marker for Cardano CBOR builders ([plutusData], [nativeScript], and [cardanoTxBody]),
 * preventing nested builder lambdas from accidentally invoking mutators on enclosing Cardano scopes.
 */
@DslMarker
@Target(AnnotationTarget.CLASS, AnnotationTarget.TYPE)
public annotation class CardanoCborDsl
