import org.gradle.api.GradleException
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class InstallGitHookTaskTest {
    @Test
    fun `valid hook script installs with executable permissions`(
        @TempDir tempDir: Path,
    ) {
        val root = tempDir.toFile()
        val binDir = CheckScriptsAndWorkflowsTaskTest.createIsolatedShellBinDir(root.resolve("bin"))
        val validContent =
            """
            #!/usr/bin/env bash
            set -euo pipefail
            exit 0
            """.trimIndent() + "\n"
        val hookSource = CheckScriptsAndWorkflowsTaskTest.writeTextFile(root.resolve("scripts/git-pre-commit.sh"), validContent)
        val hookTarget = root.resolve(".git/hooks/pre-commit")
        root.resolve(".git").mkdirs()

        runInstallTask(root = root, hookSource = hookSource, hookTarget = hookTarget, pathEnv = binDir.absolutePath)

        assertTrue(hookTarget.isFile)
        assertTrue(hookTarget.canExecute())
        assertEquals(validContent, hookTarget.readText(Charsets.UTF_8))
    }

    @Test
    fun `broken hook script fails installation and preserves existing pre-commit hook`(
        @TempDir tempDir: Path,
    ) {
        val root = tempDir.toFile()
        val binDir = CheckScriptsAndWorkflowsTaskTest.createIsolatedShellBinDir(root.resolve("bin"))
        val existingWorkingHookContent =
            """
            #!/usr/bin/env bash
            set -euo pipefail
            echo "existing working pre-commit hook"
            """.trimIndent() + "\n"
        val hookTarget =
            CheckScriptsAndWorkflowsTaskTest.writeExecutableScript(
                root.resolve(".git/hooks/pre-commit"),
                existingWorkingHookContent,
            )

        val brokenSourceContent =
            """
            #!/usr/bin/env bash
            set -euo pipefail
            if [[ "broken" == "syntax" ; then
                exit 1
            fi
            """.trimIndent() + "\n"
        val hookSource =
            CheckScriptsAndWorkflowsTaskTest.writeTextFile(
                root.resolve("scripts/git-pre-commit.sh"),
                brokenSourceContent,
            )

        val error =
            assertFailsWith<GradleException> {
                runInstallTask(
                    root = root,
                    hookSource = hookSource,
                    hookTarget = hookTarget,
                    pathEnv = binDir.absolutePath,
                )
            }
        assertTrue(error.message.orEmpty().contains("scripts/git-pre-commit.sh"))
        assertEquals(existingWorkingHookContent, hookTarget.readText(Charsets.UTF_8))
        assertTrue(hookTarget.canExecute())
    }

    @Test
    fun `broken hook script on fresh repository does not create target hook and shellcheck errors block overwrite`(
        @TempDir tempDir: Path,
    ) {
        val root = tempDir.toFile()
        val binDir = CheckScriptsAndWorkflowsTaskTest.createIsolatedShellBinDir(root.resolve("bin"))
        root.resolve(".git/hooks").mkdirs()
        val freshTarget = root.resolve(".git/hooks/pre-commit")
        val brokenSource =
            CheckScriptsAndWorkflowsTaskTest.writeTextFile(
                root.resolve("scripts/git-pre-commit.sh"),
                "#!/usr/bin/env bash\nfor x in a b; do echo \"${'$'}x\"\n",
            )

        assertFailsWith<GradleException> {
            runInstallTask(root = root, hookSource = brokenSource, hookTarget = freshTarget, pathEnv = binDir.absolutePath)
        }
        assertFalse(freshTarget.exists())

        val existingHookContent = "#!/usr/bin/env bash\nexit 0\n"
        CheckScriptsAndWorkflowsTaskTest.writeExecutableScript(freshTarget, existingHookContent)
        val validSyntaxButLintFailingSource =
            CheckScriptsAndWorkflowsTaskTest.writeTextFile(
                root.resolve("scripts/git-pre-commit.sh"),
                "#!/usr/bin/env bash\necho \"lint warning\"\n",
            )
        CheckScriptsAndWorkflowsTaskTest.writeExecutableScript(
            binDir.resolve("shellcheck"),
            """
            #!/bin/sh
            if [ "${'$'}1" = "--version" ]; then
                echo "version: 0.99.0"
                exit 0
            fi
            echo "${'$'}2:2:1: warning: simulated shellcheck error [SC9999]"
            exit 1
            """.trimIndent() + "\n",
        )

        val lintFailure =
            assertFailsWith<GradleException> {
                runInstallTask(
                    root = root,
                    hookSource = validSyntaxButLintFailingSource,
                    hookTarget = freshTarget,
                    pathEnv = binDir.absolutePath,
                )
            }
        assertTrue(lintFailure.message.orEmpty().contains("SC9999"))
        assertEquals(existingHookContent, freshTarget.readText(Charsets.UTF_8))
    }

    private fun runInstallTask(
        root: File,
        hookSource: File,
        hookTarget: File,
        pathEnv: String,
    ) {
        val project = ProjectBuilder.builder().withProjectDir(root).build()
        val task =
            project.tasks
                .register("installHookUnderTest", InstallGitHookTask::class.java) {
                    hookScript.set(hookSource)
                    targetHook.set(hookTarget)
                    rootDirectory.set(root)
                    environmentPath.set(pathEnv)
                    shellcheckIdentity.set(ScriptAndWorkflowValidators.resolveShellcheckIdentity(pathEnv))
                }.get()
        task.install()
    }
}
