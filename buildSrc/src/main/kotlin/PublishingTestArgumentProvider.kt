import org.gradle.api.Transformer
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedArtifactResult
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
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
    abstract val pomFile: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val mainJar: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val sourcesJar: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val javadocJar: RegularFileProperty

    @get:InputFiles
    @get:Classpath
    abstract val runtimeClasspath: ConfigurableFileCollection

    @get:Input
    abstract val runtimeCoordinates: ListProperty<String>

    @get:Internal
    abstract val runtimeArtifacts: SetProperty<ResolvedArtifactResult>

    @get:Input
    abstract val projectGroup: Property<String>

    @get:Input
    abstract val projectVersion: Property<String>

    @get:Input
    abstract val coroutinesVersion: Property<String>

    @get:Input
    abstract val kotlinVersion: Property<String>

    @get:InputFiles
    @get:Classpath
    abstract val kotlinCompilerClasspath: ConfigurableFileCollection

    override fun asArguments(): Iterable<String> {
        val entries =
            artifactEntries(
                artifacts = runtimeArtifacts.get(),
                projectGroup = projectGroup.get(),
                projectVersion = projectVersion.get(),
            )
        return listOf(
            "-Dkotlinx.cbor.pomFile=${pomFile.get().asFile.absolutePath}",
            "-Dkotlinx.cbor.mainJar=${mainJar.get().asFile.absolutePath}",
            "-Dkotlinx.cbor.sourcesJar=${sourcesJar.get().asFile.absolutePath}",
            "-Dkotlinx.cbor.javadocJar=${javadocJar.get().asFile.absolutePath}",
            "-Dkotlinx.cbor.projectGroup=${projectGroup.get()}",
            "-Dkotlinx.cbor.projectVersion=${projectVersion.get()}",
            "-Dkotlinx.cbor.coroutinesVersion=${coroutinesVersion.get()}",
            "-Dkotlinx.cbor.kotlinVersion=${kotlinVersion.get()}",
            "-Dkotlinx.cbor.resolvedArtifacts=${entries.joinToString("|")}",
            "-Dkotlinx.cbor.kotlinCompilerClasspath=${kotlinCompilerClasspath.files.joinToString(
                File.pathSeparator,
            ) { it.absolutePath }}",
        )
    }

    companion object {
        fun coordinateOf(
            artifact: ResolvedArtifactResult,
            projectGroup: String,
            projectVersion: String,
        ): String? =
            when (val id = artifact.id.componentIdentifier) {
                is ModuleComponentIdentifier -> "${id.group}:${id.module}:${id.version}"
                is ProjectComponentIdentifier -> "$projectGroup:${id.projectName}:$projectVersion"
                else -> null
            }

        fun moduleCoordinates(
            artifacts: Set<ResolvedArtifactResult>,
            projectGroup: String,
            projectVersion: String,
        ): List<String> =
            artifacts
                .mapNotNull { coordinateOf(it, projectGroup, projectVersion) }
                .distinct()

        fun moduleCoordinatesTransformer(
            projectGroup: String,
            projectVersion: String,
        ): Transformer<List<String>, Set<ResolvedArtifactResult>> =
            Transformer { artifacts ->
                moduleCoordinates(artifacts, projectGroup, projectVersion)
            }

        private fun artifactEntries(
            artifacts: Set<ResolvedArtifactResult>,
            projectGroup: String,
            projectVersion: String,
        ): List<String> =
            artifacts
                .mapNotNull { artifact ->
                    coordinateOf(artifact, projectGroup, projectVersion)?.let { coord ->
                        coord to artifact.file.absolutePath
                    }
                }.groupBy({ it.first }, { it.second })
                .map { (coord, paths) ->
                    "$coord=${paths.distinct().joinToString(File.pathSeparator)}"
                }
    }
}
