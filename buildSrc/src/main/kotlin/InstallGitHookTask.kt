import org.gradle.api.DefaultTask
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions

@DisableCachingByDefault(because = "Installs the local Git pre-commit hook outside the project build directory.")
abstract class InstallGitHookTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val hookScript: RegularFileProperty

    @get:OutputFile
    abstract val targetHook: RegularFileProperty

    @TaskAction
    fun install() {
        val sourcePath = hookScript.get().asFile.toPath()
        val targetFile = targetHook.get().asFile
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

    companion object {
        private const val GITDIR_PREFIX = "gitdir:"
        private val HOOK_PERMISSIONS = PosixFilePermissions.fromString("rwxr-xr-x")

        fun resolveTargetHook(projectDir: File): File? {
            val commonGitDir = resolveCommonGitDir(projectDir) ?: return null
            return commonGitDir.resolve("hooks/pre-commit")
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
