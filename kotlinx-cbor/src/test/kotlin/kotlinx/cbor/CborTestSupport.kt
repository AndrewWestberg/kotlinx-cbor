package kotlinx.cbor

import kotlinx.cbor.buffer.LongByteBuffer
import kotlinx.cbor.model.CborDataItem
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlin.test.assertEquals
import kotlin.test.assertTrue

internal fun LongByteBuffer.hex(): String =
    buildString {
        while (hasRemaining()) append(get().toHexString())
    }

internal inline fun <reified T : CborDataItem> CborChannel.assertChannelDecode(
    arguments: Pair<String, T>,
    crossinline assertDecoded: suspend (expectedValue: T, readerResult: T) -> Unit,
): Unit =
    runBlocking {
        val (hex, expectedValue) = arguments
        val writerAsync =
            async {
                val bytes = hex.hexToByteArray()
                val buffer = LongByteBuffer.wrap(bytes)
                write(buffer)
            }
        val readerAsync = async { asCborDataItemFlow().first() }

        val deferreds = awaitAll(readerAsync, writerAsync)
        assertTrue(deferreds[0] is T, "Expected ${T::class.simpleName}, got ${deferreds[0]}")
        assertTrue(deferreds[1] is Unit, "Expected Unit, got ${deferreds[1]}")
        val readerResult = deferreds[0] as T
        assertDecoded(expectedValue, readerResult)
        assertEquals(readPos, writePos, "Expected readPos to equal writePos")
    }

internal fun CborChannel.assertChannelEncode(
    arguments: Pair<String, CborDataItem>,
    buffer: LongByteBuffer? = null,
    skipWhen: (String) -> Boolean = { false },
): Unit =
    runBlocking {
        val (expectedHex, value) = arguments
        if (skipWhen(expectedHex)) {
            return@runBlocking
        }

        val readerAsync = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { asByteBufferFlow().first() }
        val readerAsync2 = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { asCborDataItemFlow().first() }
        val writerAsync = async { write(value, buffer) }

        val deferreds = awaitAll(readerAsync, writerAsync, readerAsync2)
        assertTrue(deferreds[0] is LongByteBuffer, "Expected LongByteBuffer, got ${deferreds[0]}")
        assertTrue(deferreds[1] is Unit, "Expected Unit, got ${deferreds[1]}")
        val encodedHex = (deferreds[0] as LongByteBuffer).hex()
        assertEquals(expectedHex, encodedHex, "Expected $expectedHex, got $encodedHex")
        assertEquals(readPos, writePos, "Expected readPos to equal writePos")
    }
