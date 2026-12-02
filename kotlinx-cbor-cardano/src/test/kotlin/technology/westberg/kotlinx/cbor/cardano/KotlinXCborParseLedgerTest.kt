package technology.westberg.kotlinx.cbor.cardano

import com.google.common.truth.Truth.assertThat
import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborBytePipe
import technology.westberg.kotlinx.cbor.CborChannel
import technology.westberg.kotlinx.cbor.CborDecoderConfig
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.CborParser
import technology.westberg.kotlinx.cbor.CborTokenType
import technology.westberg.kotlinx.cbor.MapKeyTracking
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.decodeEmbeddedCbor
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.opentest4j.TestAbortedException
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.TimeUnit

class KotlinXCborParseLedgerTest {
    internal data class LedgerStreamSummary(
        val elementCount: Long,
        val firstElementInt: BigInteger?,
        val secondArrayFirstEmbeddedBytes: Long?,
        val bytesConsumed: Long,
    )

    @Tag("ledger")
    @Timeout(value = 5, unit = TimeUnit.MINUTES)
    @Test
    fun `test parse ledger guild`(): Unit =
        runBlocking {
            val path = resolveLedgerPath("guild")
            val summary = streamLedgerSummary(path, inspectEmbeddedFirstBlock = true)
            assertThat(summary.elementCount).isEqualTo(2L)
            assertThat(summary.firstElementInt).isEqualTo(4.toBigInteger())
            assertThat(summary.secondArrayFirstEmbeddedBytes).isEqualTo(59_304_292L)

            val ledger = readLedger("guild")
            assertThat(ledger.size).isEqualTo(2)
            assertThat((ledger[0] as CborInteger).value).isEqualTo(4.toBigInteger())
            val embedded = (ledger[1] as CborArray)[0] as CborByteString
            val size = embedded.byteLength
            assertThat(size).isEqualTo(59_304_292L)
            val pipe = CborBytePipe(BOUNDED_PIPE_BYTES)
            val parser = CborParser(pipe, CborDecoderConfig(mapKeyTracking = MapKeyTracking.NONE))
            coroutineScope {
                launch {
                    pipe.write(embedded.toLongByteBuffer())
                    pipe.close()
                }
                assertThat(parser.nextToken()).isEqualTo(CborTokenType.START_ARRAY)
                parser.skipChildren()
                assertThat(parser.nextToken()).isNull()
            }
            assertThat(parser.streamOffset).isEqualTo(size)

            val inner = embedded.decodeEmbeddedCbor(requireTag = false)
            assertThat(inner).isInstanceOf(CborArray::class.java)
            assertThat(inner.encodedSize()).isEqualTo(size.toULong())

            // Also verify synchronous zero-pipe Cbor.decodeFull over guild snapshot when present
            val guildBytes = Files.readAllBytes(path)
            val syncDecoded = Cbor.decodeFull(guildBytes, CborDecoderConfig(mapKeyTracking = MapKeyTracking.NONE)) as CborArray
            assertThat(syncDecoded.size).isEqualTo(2)
            assertThat(syncDecoded.encodedSize()).isEqualTo(guildBytes.size.toULong())
        }

    @Tag("ledger")
    @Timeout(value = 5, unit = TimeUnit.MINUTES)
    @Test
    fun `test parse ledger preprod`(): Unit =
        runBlocking {
            val summary = streamLedgerSummary(resolveLedgerPath("preprod"))
            assertThat(summary.elementCount).isEqualTo(7L)
            assertThat(summary.firstElementInt).isEqualTo(133.toBigInteger())
        }

    @Tag("ledger")
    @Tag("mainnet")
    @Timeout(value = 20, unit = TimeUnit.MINUTES)
    @Test
    fun `test parse ledger mainnet`(): Unit =
        runBlocking {
            val summary = streamLedgerSummary(resolveLedgerPath("mainnet"))
            assertThat(summary.elementCount).isEqualTo(7L)
            assertThat(summary.firstElementInt).isEqualTo(475.toBigInteger())
        }

    @Test
    fun `test resolveLedgerPath defaults to src test resources when property is unset or blank`() {
        withLedgerDirProperty(null) {
            assertThat(resolveLedgerPath("guild")).isEqualTo(Path.of("src/test/resources/guild.cbor"))
        }
        withLedgerDirProperty("") {
            assertThat(resolveLedgerPath("preprod")).isEqualTo(Path.of("src/test/resources/preprod.cbor"))
        }
        withLedgerDirProperty("   ") {
            assertThat(resolveLedgerPath("mainnet.cbor")).isEqualTo(Path.of("src/test/resources/mainnet.cbor"))
        }
    }

    @Test
    fun `test resolveLedgerPath uses configured kotlinx cbor ledgerDir property`() {
        withLedgerDirProperty("/tmp/custom-ledgers") {
            assertThat(resolveLedgerPath("guild")).isEqualTo(Path.of("/tmp/custom-ledgers/guild.cbor"))
        }
        withLedgerDirProperty("  custom/ledgers  ") {
            assertThat(resolveLedgerPath("preprod.cbor")).isEqualTo(Path.of("custom/ledgers/preprod.cbor"))
        }
    }

    @Test
    fun `test readLedger skips via JUnit assumption when snapshot is missing or a directory`(
        @TempDir tempDir: Path
    ) {
        assertThrows<TestAbortedException> {
            runBlocking {
                readLedger("guild", tempDir.toString())
            }
        }

        Files.createDirectory(tempDir.resolve("guild.cbor"))
        assertThrows<TestAbortedException> {
            runBlocking {
                readLedger("guild", tempDir.toString())
            }
        }
    }

    @Test
    fun `test readLedger fails on empty or truncated ledger file`(
        @TempDir tempDir: Path
    ) {
        Files.write(tempDir.resolve("empty.cbor"), byteArrayOf())
        assertThrows<CborException> {
            runBlocking {
                readLedger("empty", tempDir.toString())
            }
        }

        Files.write(tempDir.resolve("truncated.cbor"), byteArrayOf(0x82.toByte(), 0x04))
        assertThrows<CborException> {
            runBlocking {
                readLedger("truncated", tempDir.toString())
            }
        }
    }

    @Test
    fun `test readLedger parses valid ledger snapshot from custom ledgerDir`(
        @TempDir tempDir: Path
    ) {
        Files.write(tempDir.resolve("sample.cbor"), byteArrayOf(0x82.toByte(), 0x04, 0x18, 0x2a))
        withLedgerDirProperty(tempDir.toString()) {
            runBlocking {
                val ledger = readLedger("sample")
                assertThat(ledger.size).isEqualTo(2)
                assertThat((ledger[0] as CborInteger).value).isEqualTo(4.toBigInteger())
                assertThat((ledger[1] as CborInteger).value).isEqualTo(42.toBigInteger())
            }
        }

        // Also verify embedded ledger byte string (both definite and chunked) unwraps without a second CborChannel
        val innerArray = CborArray(mutableListOf(CborInteger(100), CborInteger(200)))
        val innerBytes = Cbor.encodeToByteArray(innerArray)
        val chunkedEmbedded =
            CborByteString(
                chunked = true,
                chunks =
                    mutableListOf(
                        CborByteString(LongByteBuffer.wrap(innerBytes.copyOfRange(0, 2))),
                        CborByteString(LongByteBuffer.wrap(innerBytes.copyOfRange(2, innerBytes.size))),
                    ),
            )
        val syntheticEnvelope = CborArray(mutableListOf(CborInteger(4), CborArray(mutableListOf(chunkedEmbedded))))
        Files.write(tempDir.resolve("embedded-sample.cbor"), Cbor.encodeToByteArray(syntheticEnvelope))
        withLedgerDirProperty(tempDir.toString()) {
            runBlocking {
                val parsed = readLedger("embedded-sample")
                val embedded = (parsed[1] as CborArray)[0] as CborByteString
                assertThat(embedded.byteLength).isEqualTo(innerBytes.size.toLong())
                val unwrapped = embedded.decodeEmbeddedCbor(requireTag = false)
                assertThat(unwrapped).isEqualTo(innerArray)
            }
        }
    }

    @Test
    fun `test readLedger rejects trailing bytes via readFull and wakes blocked writer without deadlock`(
        @TempDir tempDir: Path,
    ) {
        val validPrefix = byteArrayOf(0x82.toByte(), 0x04, 0x18, 0x2a)
        val trailing = ByteArray((BOUNDED_PIPE_BYTES * 4).toInt()) { 0xef.toByte() }
        val payloadWithTrailing = validPrefix + trailing
        Files.write(tempDir.resolve("trailing.cbor"), payloadWithTrailing)

        assertThrows<CborException> {
            runBlocking {
                withTimeout(5_000L) {
                    readLedger("trailing", tempDir.toString())
                }
            }
        }
    }

    @Test
    fun `test synchronous Cbor decodeFull throughput on ledger-shaped CBOR snapshot`() {
        val blockCount = 64
        val txsPerBlock = 32
        val blocks = ArrayList<CborByteString>(blockCount)
        for (b in 0 until blockCount) {
            val txs = ArrayList<CborArray>(txsPerBlock)
            for (t in 0 until txsPerBlock) {
                val txHash = ByteArray(32) { ((b * 31 + t + it) and 0xff).toByte() }
                txs.add(
                    CborArray(
                        mutableListOf(
                            CborInteger((b * txsPerBlock + t).toLong()),
                            CborByteString(LongByteBuffer.wrap(txHash)),
                            CborInteger(2_000_000L + t),
                        ),
                    ),
                )
            }
            val blockBytes = Cbor.encodeToByteArray(CborArray(txs.toMutableList()))
            blocks.add(CborByteString(LongByteBuffer.wrap(blockBytes)))
        }
        val snapshotBytes =
            Cbor.encodeToByteArray(
                CborArray(
                    mutableListOf(
                        CborInteger(4L),
                        CborArray(blocks.toMutableList()),
                    ),
                ),
            )

        val config = CborDecoderConfig(mapKeyTracking = MapKeyTracking.NONE)
        // Warmup
        repeat(3) {
            val warm = Cbor.decodeFull(snapshotBytes, config) as CborArray
            assertThat(warm.size).isEqualTo(2)
        }

        val iterations = 10
        val startNanos = System.nanoTime()
        repeat(iterations) {
            val ledger = Cbor.decodeFull(snapshotBytes, config) as CborArray
            assertThat(ledger.size).isEqualTo(2)
            assertThat(ledger.encodedSize()).isEqualTo(snapshotBytes.size.toULong())
            val firstBlock = (ledger[1] as CborArray)[0] as CborByteString
            val decodedFirstBlock = firstBlock.decodeEmbeddedCbor(config = config, requireTag = false) as CborArray
            assertThat(decodedFirstBlock.size).isEqualTo(txsPerBlock)
        }
        val elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L
        assertThat(elapsedMillis).isLessThan(10_000L)
    }

    internal suspend fun readLedger(
        name: String,
        ledgerDir: String? = System.getProperty(LEDGER_DIR_PROPERTY)
    ): CborArray =
        readLedger(resolveLedgerPath(name, ledgerDir))

    internal suspend fun readLedger(path: Path): CborArray {
        Assumptions.assumeTrue(
            Files.isRegularFile(path),
            "Skipping ledger test because snapshot file was not found: $path"
        )
        val fileSize = Files.size(path)
        val channel = CborChannel(BOUNDED_PIPE_BYTES)
        val ledger =
            coroutineScope {
                launch {
                    FileChannel.open(path, StandardOpenOption.READ).use { fc ->
                        val chunk = ByteBuffer.allocate(BOUNDED_PIPE_BYTES.toInt())
                        while (true) {
                            chunk.clear()
                            val n = fc.read(chunk)
                            if (n < 0) break
                            if (n > 0) {
                                chunk.flip()
                                try {
                                    channel.write(chunk)
                                } catch (_: CborException) {
                                    break
                                }
                            }
                        }
                    }
                    channel.close()
                }
                channel.readFull() as CborArray
            }
        assertThat(ledger.encodedSize()).isEqualTo(fileSize.toULong())
        return ledger
    }

    internal suspend fun streamLedgerSummary(
        path: Path,
        inspectEmbeddedFirstBlock: Boolean = false,
    ): LedgerStreamSummary {
        Assumptions.assumeTrue(
            Files.isRegularFile(path),
            "Skipping ledger test because snapshot file was not found: $path"
        )
        val fileSize = Files.size(path)
        val pipe = CborBytePipe(BOUNDED_PIPE_BYTES)
        val parser = CborParser(pipe, CborDecoderConfig(mapKeyTracking = MapKeyTracking.NONE))
        return coroutineScope {
            launch {
                FileChannel.open(path, StandardOpenOption.READ).use { fc ->
                    val chunk = ByteBuffer.allocate(BOUNDED_PIPE_BYTES.toInt())
                    while (true) {
                        chunk.clear()
                        val n = fc.read(chunk)
                        if (n < 0) break
                        if (n > 0) {
                            chunk.flip()
                            pipe.write(chunk)
                        }
                    }
                }
                pipe.close()
            }

            val rootTok =
                parser.nextToken()
                    ?: throw CborException("Empty ledger CBOR stream: $path", offset = 0L, containerPath = "$")
            if (rootTok != CborTokenType.START_ARRAY) {
                throw CborException("Expected ledger root array, got $rootTok", offset = parser.currentOffset)
            }

            var elementCount = 0L
            var firstInt: BigInteger? = null
            var embeddedFirstBlockLen: Long? = null

            while (true) {
                var tok = parser.nextToken() ?: throw CborException("Truncated ledger root array: $path")
                if (tok == CborTokenType.END_ARRAY) break
                while (tok == CborTokenType.TAG) {
                    tok = parser.nextToken() ?: throw CborException("Truncated tagged ledger element: $path")
                }
                when {
                    elementCount == 0L && (tok == CborTokenType.UNSIGNED_INTEGER || tok == CborTokenType.NEGATIVE_INTEGER) -> {
                        firstInt = parser.bigIntegerValue
                    }
                    elementCount == 1L && inspectEmbeddedFirstBlock && tok == CborTokenType.START_ARRAY -> {
                        var innerTok = parser.nextToken() ?: throw CborException("Truncated inner array")
                        if (innerTok != CborTokenType.END_ARRAY) {
                            while (innerTok == CborTokenType.TAG) {
                                innerTok = parser.nextToken() ?: throw CborException("Truncated inner tag")
                            }
                            if (innerTok == CborTokenType.BYTE_STRING) {
                                embeddedFirstBlockLen = parser.remainingPayloadBytes
                            }
                            parser.skipChildren()
                            // Drain remaining elements of element[1] array
                            while (parser.nestingDepth > 1) {
                                val remTok = parser.nextToken() ?: throw CborException("Truncated inner array")
                                if (remTok != CborTokenType.END_ARRAY) {
                                    parser.skipChildren()
                                }
                            }
                        }
                    }
                    else -> parser.skipChildren()
                }
                elementCount++
            }
            assertThat(parser.nextToken()).isNull()
            assertThat(parser.streamOffset).isEqualTo(fileSize)
            LedgerStreamSummary(
                elementCount = elementCount,
                firstElementInt = firstInt,
                secondArrayFirstEmbeddedBytes = embeddedFirstBlockLen,
                bytesConsumed = parser.streamOffset,
            )
        }
    }

    private fun <T> withLedgerDirProperty(
        value: String?,
        block: () -> T
    ): T {
        val previous = System.getProperty(LEDGER_DIR_PROPERTY)
        try {
            if (value == null) {
                System.clearProperty(LEDGER_DIR_PROPERTY)
            } else {
                System.setProperty(LEDGER_DIR_PROPERTY, value)
            }
            return block()
        } finally {
            if (previous == null) {
                System.clearProperty(LEDGER_DIR_PROPERTY)
            } else {
                System.setProperty(LEDGER_DIR_PROPERTY, previous)
            }
        }
    }

    companion object {
        internal const val LEDGER_DIR_PROPERTY = "kotlinx.cbor.ledgerDir"
        private const val BOUNDED_PIPE_BYTES = 16_384L
        private val DEFAULT_LEDGER_DIR = Path.of("src/test/resources")

        internal fun resolveLedgerPath(
            name: String,
            ledgerDir: String? = System.getProperty(LEDGER_DIR_PROPERTY)
        ): Path {
            val fileName = if (name.endsWith(".cbor")) name else "$name.cbor"
            val baseDir =
                ledgerDir
                    ?.trim()
                    ?.takeIf(String::isNotEmpty)
                    ?.let(Path::of)
                    ?: DEFAULT_LEDGER_DIR
            return baseDir.resolve(fileName)
        }
    }
}
