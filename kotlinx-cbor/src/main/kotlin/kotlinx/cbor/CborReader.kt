package kotlinx.cbor

import kotlinx.cbor.model.CborDataItem
import kotlinx.cbor.model.CborTag
import java.lang.foreign.MemorySegment

/**
 * Thin internal adapter delegating in-memory segment reads directly to [CborParser]'s zero-pipe
 * slice engine without duplicating wire scanning or validation logic.
 */
internal class CborReader private constructor(
    rawInput: Any,
    private var pendingTag: CborTag?,
    private val baseOffset: Long,
    private val config: CborDecoderConfig,
) {
    private var input: MemorySegment = rawInput as MemorySegment

    @get:JvmSynthetic
    var position: Long = 0L
        private set

    @get:JvmSynthetic
    internal val streamPosition: Long
        get() = baseOffset + position

    @JvmSynthetic
    fun updateInput(input: MemorySegment) {
        this.input = input
    }

    internal class Incomplete : RuntimeException(null, null, false, false)

    @JvmSynthetic
    fun read(): CborDataItem {
        val startPos = position
        val slice = input.asSlice(startPos, input.byteSize() - startPos)
        val result =
            CborSliceParsers.tryReadOrThrowIncomplete(
                segment = slice,
                baseOffset = baseOffset + startPos,
                config = config,
                pendingTag = pendingTag,
                onIncomplete = { throw Incomplete() },
            )
        pendingTag = null
        position = startPos + result.bytesConsumed
        return result.item
    }

    companion object {
        @JvmSynthetic
        internal operator fun invoke(
            input: MemorySegment,
            pendingTag: CborTag? = null,
            baseOffset: Long = 0L,
            config: CborDecoderConfig = CborDecoderConfig.DEFAULT,
        ): CborReader = CborReader(input, pendingTag, baseOffset, config)
    }
}
