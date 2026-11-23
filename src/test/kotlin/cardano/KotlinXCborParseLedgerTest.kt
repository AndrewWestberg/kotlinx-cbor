package cardano

import com.google.common.truth.Truth.assertThat
import kotlinx.cbor.CborChannel
import kotlinx.cbor.CborException
import kotlinx.cbor.buffer.LongByteBuffer.Companion.asLongByteBuffer
import kotlinx.cbor.model.CborArray
import kotlinx.cbor.model.CborByteString
import kotlinx.cbor.model.CborInteger
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.opentest4j.TestAbortedException
import java.lang.foreign.Arena
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path

class KotlinXCborParseLedgerTest {
    @Tag("ledger")
    @Test
    fun `test parse ledger guild`() =
        runBlocking {
            val ledger = readLedger("guild")
            assertThat(ledger.size).isEqualTo(2)
            assertThat((ledger[0] as CborInteger).value).isEqualTo(4.toBigInteger())
            val embedded = ((ledger[1] as CborArray)[0] as CborByteString).longByteBuffer
            val size = embedded.remaining()
            assertThat(size).isEqualTo(59_304_292L)
            val channel = CborChannel(size)
            channel.write(embedded)
            channel.close()
            val inner = channel.read()
            assertThat(inner).isInstanceOf(CborArray::class.java)
            assertThat(inner.encodedSize()).isEqualTo(size.toULong())
        }

    @Tag("ledger")
    @Test
    fun `test parse ledger preprod`() =
        runBlocking {
            val ledger = readLedger("preprod")
            assertThat(ledger.size).isEqualTo(7)
            assertThat((ledger[0] as CborInteger).value).isEqualTo(133.toBigInteger())
        }

    @Tag("ledger")
    @Tag("mainnet")
    @Test
    fun `test parse ledger mainnet`() =
        runBlocking {
            val ledger = readLedger("mainnet")
            assertThat(ledger.size).isEqualTo(7)
            assertThat((ledger[0] as CborInteger).value).isEqualTo(475.toBigInteger())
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
        return Arena.ofShared().use { arena ->
            FileChannel.open(path).use { file ->
                val size = file.size()
                val input = file.map(FileChannel.MapMode.READ_ONLY, 0, size, arena)
                val channel = CborChannel(maxOf(size, 1L))
                channel.write(input.asLongByteBuffer())
                channel.close()
                val ledger = channel.read() as CborArray
                assertThat(ledger.encodedSize()).isEqualTo(size.toULong())
                ledger
            }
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
