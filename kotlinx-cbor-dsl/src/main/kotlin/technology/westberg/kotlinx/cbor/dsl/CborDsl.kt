package technology.westberg.kotlinx.cbor.dsl

/**
 * Scope marker for CBOR AST and streaming builders ([cborArray], [cborMap], [cborTagged], and [cborBytes]),
 * preventing nested builder blocks from accidentally invoking mutators on enclosing builders.
 */
@DslMarker
@Target(AnnotationTarget.CLASS, AnnotationTarget.TYPE)
public annotation class CborDsl
