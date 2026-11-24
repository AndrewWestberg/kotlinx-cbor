import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedArtifactResult
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.process.CommandLineArgumentProvider
import java.io.File

abstract class PublishingTestArgumentProvider : CommandLineArgumentProvider {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val corePomFile: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val coreMainJar: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val coreSourcesJar: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val coreJavadocJar: RegularFileProperty

    @get:InputFiles
    @get:Classpath
    abstract val coreRuntimeClasspath: ConfigurableFileCollection

    @get:Input
    abstract val coreRuntimeCoordinates: ListProperty<String>

    @get:Internal
    abstract val coreRuntimeArtifacts: SetProperty<ResolvedArtifactResult>

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val cardanoPomFile: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val cardanoMainJar: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val cardanoSourcesJar: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val cardanoJavadocJar: RegularFileProperty

    @get:InputFiles
    @get:Classpath
    abstract val cardanoRuntimeClasspath: ConfigurableFileCollection

    @get:Input
    abstract val cardanoRuntimeCoordinates: ListProperty<String>

    @get:Internal
    abstract val cardanoRuntimeArtifacts: SetProperty<ResolvedArtifactResult>

    @get:InputFiles
    @get:Classpath
    abstract val kotlinCompilerClasspath: ConfigurableFileCollection

    override fun asArguments(): Iterable<String> {
        val coreArtifactEntries = artifactEntries(coreRuntimeArtifacts.get())
        val cardanoArtifactEntries =
            listOf("kotlinx.cbor:kotlinx-cbor:${Versions.PROJECT}=${coreMainJar.get().asFile.absolutePath}") +
                artifactEntries(cardanoRuntimeArtifacts.get())
        return listOf(
            "-Dkotlinx.cbor.pomFile=${corePomFile.get().asFile.absolutePath}",
            "-Dkotlinx.cbor.mainJar=${coreMainJar.get().asFile.absolutePath}",
            "-Dkotlinx.cbor.sourcesJar=${coreSourcesJar.get().asFile.absolutePath}",
            "-Dkotlinx.cbor.javadocJar=${coreJavadocJar.get().asFile.absolutePath}",
            "-Dkotlinx.cbor.resolvedArtifacts=${coreArtifactEntries.joinToString("|")}",
            "-Dkotlinx.cbor.cardano.pomFile=${cardanoPomFile.get().asFile.absolutePath}",
            "-Dkotlinx.cbor.cardano.mainJar=${cardanoMainJar.get().asFile.absolutePath}",
            "-Dkotlinx.cbor.cardano.sourcesJar=${cardanoSourcesJar.get().asFile.absolutePath}",
            "-Dkotlinx.cbor.cardano.javadocJar=${cardanoJavadocJar.get().asFile.absolutePath}",
            "-Dkotlinx.cbor.cardano.resolvedArtifacts=${cardanoArtifactEntries.distinct().joinToString("|")}",
            "-Dkotlinx.cbor.kotlinCompilerClasspath=${kotlinCompilerClasspath.files.joinToString(
                File.pathSeparator,
            ) { it.absolutePath }}",
        )
    }

    companion object {
        fun moduleCoordinates(artifacts: Set<ResolvedArtifactResult>): List<String> =
            artifacts.mapNotNull { artifact ->
                val id = artifact.id.componentIdentifier as? ModuleComponentIdentifier
                id?.let { "${it.group}:${it.module}:${it.version}" }
            }

        fun cardanoModuleCoordinates(artifacts: Set<ResolvedArtifactResult>): List<String> =
            (listOf("kotlinx.cbor:kotlinx-cbor:${Versions.PROJECT}") + moduleCoordinates(artifacts)).distinct()

        private fun artifactEntries(artifacts: Set<ResolvedArtifactResult>): List<String> =
            artifacts.mapNotNull { artifact ->
                val id = artifact.id.componentIdentifier as? ModuleComponentIdentifier
                id?.let { "${it.group}:${it.module}:${it.version}=${artifact.file.absolutePath}" }
            }
    }
}
