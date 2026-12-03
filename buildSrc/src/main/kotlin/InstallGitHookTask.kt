import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.ProviderFactory
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit

@DisableCachingByDefault(because = "Installs the local Git pre-commit hook outside the project build directory.")
abstract class InstallGitHookTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val hookScript: RegularFileProperty

    @get:Optional
    @get:OutputFile
    abstract val targetHook: RegularFileProperty

    @get:Optional
    @get:Input
    abstract val shellcheckIdentity: Property<String>

    @get:Internal
    abstract val environmentPath: Property<String>

    @get:Internal
    abstract val rootDirectory: DirectoryProperty

    @TaskAction
    fun install() {
        val targetFile = targetHook.orNull?.asFile ?: return
        if (!canInstallTo(targetFile)) {
            return
        }
        val sourceFile = hookScript.get().asFile
        val baseDir = rootDirectory.orNull?.asFile
        val displayPath =
            if (baseDir != null) {
                sourceFile.relativeToOrSelf(baseDir).invariantSeparatorsPath
            } else {
                sourceFile.invariantSeparatorsPath
            }
        val effectivePath = if (environmentPath.isPresent) environmentPath.get() else System.getenv("PATH")
        val violations =
            ScriptAndWorkflowValidators.validateShellScript(
                file = sourceFile,
                displayPath = displayPath,
                dialect = ScriptAndWorkflowValidators.ShellDialect.BASH,
                pathEnv = effectivePath,
                requireShellcheck = false,
            )
        if (violations.isNotEmpty()) {
            throw GradleException(
                buildString {
                    appendLine("Refusing to install invalid Git pre-commit hook '$displayPath':")
                    violations.forEach { appendLine("  - $it") }
                }.trimEnd(),
            )
        }
        val sourcePath = sourceFile.toPath()
        val targetPath = targetFile.toPath()
        targetPath.parent?.let(Files::createDirectories)
        Files.copy(sourcePath, targetPath, StandardCopyOption.REPLACE_EXISTING)
        if (Files.getFileAttributeView(targetPath, PosixFileAttributeView::class.java) != null) {
            Files.setPosixFilePermissions(targetPath, HOOK_PERMISSIONS)
        } else {
            targetFile.setReadable(true, false)
            targetFile.setWritable(true, true)
            targetFile.setExecutable(true, false)
        }
    }

    internal abstract class CanInstallHookValueSource : ValueSource<Boolean, CanInstallHookValueSource.Parameters> {
        interface Parameters : ValueSourceParameters {
            val targetPath: Property<String>
        }

        override fun obtain(): Boolean = canInstallTo(File(parameters.targetPath.get()))
    }

    companion object {
        private const val GITDIR_PREFIX = "gitdir:"
        private const val PRE_COMMIT_HOOK_NAME = "pre-commit"
        private val HOOK_PERMISSIONS = PosixFilePermissions.fromString("rwxr-xr-x")

        fun resolveTargetHook(
            projectDir: File,
            providers: ProviderFactory,
        ): File? {
            val commonGitDir = resolveCommonGitDir(projectDir) ?: return null
            val gitExecutable = findGitExecutable(providers.environmentVariable("PATH").orNull) ?: return null
            val execOutput =
                providers.exec {
                    workingDir = projectDir
                    commandLine(gitExecutable.absolutePath, "config", "--path", "--get", "core.hooksPath")
                    isIgnoreExitValue = true
                }
            val exitCode =
                try {
                    execOutput.result.get().exitValue
                } catch (_: Exception) {
                    return null
                }
            val hooksDir =
                when (exitCode) {
                    1 -> {
                        commonGitDir.resolve("hooks")
                    }

                    0 -> {
                        val rawHooksPath =
                            execOutput.standardOutput.asText
                                .get()
                                .trimEnd('\r', '\n')
                        if (rawHooksPath.isBlank()) {
                            return null
                        }
                        resolvePossiblyRelative(projectDir, rawHooksPath)
                    }

                    else -> {
                        return null
                    }
                }
            val candidateTarget = hooksDir.resolve(PRE_COMMIT_HOOK_NAME)
            val installable =
                providers
                    .of(CanInstallHookValueSource::class.java) {
                        parameters.targetPath.set(candidateTarget.absolutePath)
                    }.get()
            return candidateTarget.takeIf { installable }
        }

        fun resolveTargetHook(projectDir: File): File? {
            val commonGitDir = resolveCommonGitDir(projectDir) ?: return null
            val gitExecutable = findGitExecutable(System.getenv("PATH")) ?: return null
            val hooksDir =
                try {
                    val process =
                        ProcessBuilder(gitExecutable.absolutePath, "config", "--path", "--get", "core.hooksPath")
                            .directory(projectDir)
                            .redirectError(ProcessBuilder.Redirect.DISCARD)
                            .start()
                    val stdout = process.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
                    if (!process.waitFor(10, TimeUnit.SECONDS)) {
                        process.destroyForcibly()
                        return null
                    }
                    when (process.exitValue()) {
                        1 -> {
                            commonGitDir.resolve("hooks")
                        }

                        0 -> {
                            val rawHooksPath = stdout.trimEnd('\r', '\n')
                            if (rawHooksPath.isBlank()) {
                                return null
                            }
                            resolvePossiblyRelative(projectDir, rawHooksPath)
                        }

                        else -> {
                            return null
                        }
                    }
                } catch (_: IOException) {
                    return null
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return null
                }
            return hooksDir.resolve(PRE_COMMIT_HOOK_NAME).takeIf(::canInstallTo)
        }

        fun canInstallTo(targetFile: File): Boolean {
            val targetPath =
                targetFile
                    .toPath()
                    .toAbsolutePath()
                    .normalize()
            val hooksDir = targetPath.parent ?: return false
            var existingAncestor = hooksDir
            while (!Files.exists(existingAncestor, LinkOption.NOFOLLOW_LINKS)) {
                existingAncestor = existingAncestor.parent ?: return false
            }
            if (!Files.isDirectory(existingAncestor) || !Files.isWritable(existingAncestor)) {
                return false
            }
            if (Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isDirectory(targetPath, LinkOption.NOFOLLOW_LINKS) || Files.isDirectory(targetPath)) {
                    return false
                }
                if (!Files.isSymbolicLink(targetPath) && !Files.isRegularFile(targetPath, LinkOption.NOFOLLOW_LINKS)) {
                    return false
                }
                if (!Files.isSymbolicLink(targetPath) && !Files.isWritable(targetPath) && !Files.isWritable(hooksDir)) {
                    return false
                }
            }
            return true
        }

        private fun findGitExecutable(pathEnv: String?): File? {
            if (pathEnv.isNullOrBlank()) {
                return null
            }
            val candidateNames =
                if (File.separatorChar == '\\') {
                    listOf("git.exe", "git.cmd", "git.bat", "git")
                } else {
                    listOf("git")
                }
            for (rawEntry in pathEnv.split(File.pathSeparatorChar)) {
                val entry = rawEntry.trim().trim('"')
                if (entry.isEmpty()) {
                    continue
                }
                val dir = File(entry)
                for (name in candidateNames) {
                    val candidate = dir.resolve(name)
                    if (candidate.isFile && candidate.canExecute()) {
                        return candidate
                    }
                }
            }
            return null
        }

        fun resolveCommonGitDir(projectDir: File): File? {
            val dotGit = projectDir.resolve(".git")
            val gitDir =
                when {
                    dotGit.isDirectory -> {
                        dotGit.normalize()
                    }

                    dotGit.isFile -> {
                        val firstLine =
                            dotGit
                                .useLines { lines -> lines.firstOrNull() }
                                ?.trim()
                                ?: return null
                        if (!firstLine.startsWith(GITDIR_PREFIX)) {
                            return null
                        }
                        val rawGitDir = firstLine.removePrefix(GITDIR_PREFIX).trim()
                        if (rawGitDir.isEmpty()) {
                            return null
                        }
                        resolvePossiblyRelative(dotGit.parentFile ?: projectDir, rawGitDir)
                    }

                    else -> {
                        return null
                    }
                }
            if (!gitDir.isDirectory) {
                return null
            }

            val commonDirFile = gitDir.resolve("commondir")
            val commonGitDir =
                if (commonDirFile.isFile) {
                    val rawCommonDir =
                        commonDirFile
                            .useLines { lines -> lines.firstOrNull() }
                            ?.trim()
                            .orEmpty()
                    if (rawCommonDir.isNotEmpty()) {
                        resolvePossiblyRelative(gitDir, rawCommonDir)
                    } else {
                        gitDir
                    }
                } else {
                    gitDir
                }
            return commonGitDir.takeIf(File::isDirectory)
        }

        private fun resolvePossiblyRelative(
            baseDir: File,
            rawPath: String,
        ): File {
            val candidate = File(rawPath)
            return (if (candidate.isAbsolute) candidate else baseDir.resolve(rawPath)).normalize()
        }
    }
}
