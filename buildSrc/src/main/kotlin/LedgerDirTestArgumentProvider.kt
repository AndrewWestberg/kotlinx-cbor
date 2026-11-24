import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.process.CommandLineArgumentProvider

abstract class LedgerDirTestArgumentProvider : CommandLineArgumentProvider {
    @get:Internal
    abstract val ledgerDir: DirectoryProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val ledgerFiles: ConfigurableFileCollection

    @get:Optional
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val fixturesChecksums: RegularFileProperty

    override fun asArguments(): Iterable<String> = listOf("-Dkotlinx.cbor.ledgerDir=${ledgerDir.get().asFile.absolutePath}")
}
