import org.gradle.api.GradleException
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CheckScriptsAndWorkflowsTaskTest {
    @Test
    fun `repository scripts workflows and dependabot config pass validation`(
        @TempDir tempDir: Path,
    ) {
        val repoRoot = File(System.getProperty("user.dir")).parentFile.absoluteFile.normalize()
        assertTrue(repoRoot.resolve("gradlew").isFile, "Expected repository root at ${repoRoot.absolutePath}")

        val discovered =
            listOf(
                repoRoot.resolve("gradlew"),
                repoRoot.resolve("scripts/fetch-fixtures.sh"),
                repoRoot.resolve("scripts/git-pre-commit.sh"),
                repoRoot.resolve(".github/dependabot.yml"),
                repoRoot.resolve(".github/workflows/dokka-pages.yml"),
                repoRoot.resolve(".github/workflows/ktlint.yml"),
                repoRoot.resolve(".github/workflows/test.yml"),
            )
        val targets = CheckScriptsAndWorkflowsTask.partitionTargets(repoRoot.toPath(), discovered)
        assertEquals(2, targets.bashScripts.size)
        assertEquals(1, targets.posixScripts.size)
        assertEquals(3, targets.workflowFiles.size)
        assertEquals(1, targets.dependabotFiles.size)

        val project = ProjectBuilder.builder().withProjectDir(tempDir.toFile()).build()
        val report = tempDir.resolve("report.txt").toFile()
        val task =
            project.tasks
                .register("checkRepoTargets", CheckScriptsAndWorkflowsTask::class.java) {
                    rootDirectory.set(repoRoot)
                    shellcheckIdentity.set(ScriptAndWorkflowValidators.resolveShellcheckIdentity(System.getenv("PATH")))
                    requireShellcheck.set(false)
                    bashScripts.from(targets.bashScripts)
                    posixScripts.from(targets.posixScripts)
                    workflowFiles.from(targets.workflowFiles)
                    dependabotFiles.from(targets.dependabotFiles)
                    otherGithubYamlFiles.from(targets.otherGithubYamlFiles)
                    reportFile.set(report)
                }.get()

        task.check()
        assertTrue(report.readText().contains("Checked 7 script and workflow files"))
    }

    @Test
    fun `broken bash and posix shell syntax fail with file and line diagnostics`(
        @TempDir tempDir: Path,
    ) {
        val root = tempDir.toFile()
        val binDir = createIsolatedShellBinDir(root.resolve("bin"))
        val brokenBash =
            writeTextFile(
                root.resolve("scripts/fetch-fixtures.sh"),
                """
                #!/usr/bin/env bash
                set -euo pipefail
                if [[ "unclosed" == "x" ]]; then
                    echo "missing fi"
                """.trimIndent() + "\n",
            )
        val errorBash =
            assertFailsWith<GradleException> {
                runCheckTask(
                    root = root,
                    pathEnv = binDir.absolutePath,
                    bashScripts = listOf(brokenBash),
                )
            }
        assertTrue(errorBash.message.orEmpty().contains("scripts/fetch-fixtures.sh"))
        assertTrue(Regex("""\bline \d+|\b\d+:""").containsMatchIn(errorBash.message.orEmpty()))

        val brokenPosix =
            writeTextFile(
                root.resolve("gradlew"),
                """
                #!/bin/sh
                if [ -n "${'$'}JAVA_HOME" ]; then
                    echo "missing fi"
                """.trimIndent() + "\n",
            )
        val errorPosix =
            assertFailsWith<GradleException> {
                runCheckTask(
                    root = root,
                    pathEnv = binDir.absolutePath,
                    posixScripts = listOf(brokenPosix),
                )
            }
        assertTrue(errorPosix.message.orEmpty().contains("gradlew"))
    }

    @Test
    fun `shellcheck runs when present on PATH and respects requireShellcheck when absent`(
        @TempDir tempDir: Path,
    ) {
        val root = tempDir.toFile()
        val script =
            writeTextFile(
                root.resolve("scripts/sample.sh"),
                """
                #!/usr/bin/env bash
                set -euo pipefail
                echo "hello"
                """.trimIndent() + "\n",
            )

        val binWithoutShellcheck = createIsolatedShellBinDir(root.resolve("bin-no-sc"))
        assertEquals("absent", ScriptAndWorkflowValidators.resolveShellcheckIdentity(binWithoutShellcheck.absolutePath))

        runCheckTask(
            root = root,
            pathEnv = binWithoutShellcheck.absolutePath,
            requireShellcheck = false,
            bashScripts = listOf(script),
        )

        val missingError =
            assertFailsWith<GradleException> {
                runCheckTask(
                    root = root,
                    pathEnv = binWithoutShellcheck.absolutePath,
                    requireShellcheck = true,
                    bashScripts = listOf(script),
                )
            }
        assertTrue(missingError.message.orEmpty().contains("shellcheck"))

        val binWithFakeShellcheck = createIsolatedShellBinDir(root.resolve("bin-with-sc"))
        val fakeShellcheck =
            writeExecutableScript(
                binWithFakeShellcheck.resolve("shellcheck"),
                """
                #!/bin/sh
                if [ "${'$'}1" = "--version" ]; then
                    echo "ShellCheck - shell script analysis tool"
                    echo "version: 0.99.0"
                    exit 0
                fi
                target="${'$'}2"
                echo "${'$'}{target}:3:1: warning: synthetic lint failure [SC9999]"
                exit 1
                """.trimIndent() + "\n",
            )
        assertTrue(fakeShellcheck.canExecute())
        assertEquals(
            "shellcheck:0.99.0",
            ScriptAndWorkflowValidators.resolveShellcheckIdentity(binWithFakeShellcheck.absolutePath),
        )

        val lintError =
            assertFailsWith<GradleException> {
                runCheckTask(
                    root = root,
                    pathEnv = binWithFakeShellcheck.absolutePath,
                    requireShellcheck = true,
                    bashScripts = listOf(script),
                )
            }
        assertTrue(lintError.message.orEmpty().contains("scripts/sample.sh:3:1: warning: synthetic lint failure [SC9999]"))
    }

    @Test
    fun `malformed YAML and duplicate keys fail across workflow and dependabot files`(
        @TempDir tempDir: Path,
    ) {
        val root = tempDir.toFile()
        val binDir = createIsolatedShellBinDir(root.resolve("bin"))

        val malformed =
            writeTextFile(
                root.resolve(".github/workflows/broken.yml"),
                """
                name: broken
                on: [push
                jobs: {}
                """.trimIndent() + "\n",
            )
        val malformedError =
            assertFailsWith<GradleException> {
                runCheckTask(root = root, pathEnv = binDir.absolutePath, workflowFiles = listOf(malformed))
            }
        assertTrue(malformedError.message.orEmpty().contains(".github/workflows/broken.yml"))
        assertTrue(malformedError.message.orEmpty().contains("malformed YAML"))

        val duplicateKeys =
            writeTextFile(
                root.resolve(".github/workflows/dup.yml"),
                """
                name: dup
                on: push
                jobs:
                  build:
                    runs-on: ubuntu-latest
                    steps:
                      - run: echo one
                        env:
                          FOO: a
                          FOO: b
                """.trimIndent() + "\n",
            )
        val dupError =
            assertFailsWith<GradleException> {
                runCheckTask(root = root, pathEnv = binDir.absolutePath, workflowFiles = listOf(duplicateKeys))
            }
        assertTrue(dupError.message.orEmpty().contains("duplicate YAML key 'FOO'"))
    }

    @Test
    fun `workflow validator rejects unclosed expressions invalid timeout-minutes and broken needs`(
        @TempDir tempDir: Path,
    ) {
        val root = tempDir.toFile()
        val binDir = createIsolatedShellBinDir(root.resolve("bin"))

        val validWorkflow =
            writeTextFile(
                root.resolve(".github/workflows/valid.yml"),
                """
                name: valid
                on:
                  push:
                    branches:
                      - master
                  schedule:
                    - cron: '0 3 * * 1'
                  workflow_dispatch:
                    inputs:
                      timeout:
                        type: number
                        required: false
                      mode:
                        type: choice
                        options:
                          - fast
                          - full
                permissions:
                  contents: read
                concurrency:
                  group: ${'$'}{{ github.workflow }}-${'$'}{{ format('ok }} ''fine''') }}
                  cancel-in-progress: ${'$'}{{ github.event_name == 'pull_request' }}
                jobs:
                  lint:
                    runs-on: ubuntu-latest
                    timeout-minutes: ${'$'}{{ inputs.timeout }}
                    steps:
                      - id: first
                        uses: actions/checkout@3d3c42e5aac5ba805825da76410c181273ba90b1
                        with:
                          persist-credentials: false
                      - name: check
                        timeout-minutes: 5
                        run: echo "ok"
                  verify:
                    needs: lint
                    uses: ./.github/workflows/reusable.yml
                """.trimIndent() + "\n",
            )
        runCheckTask(root = root, pathEnv = binDir.absolutePath, workflowFiles = listOf(validWorkflow))

        val unclosedExpr =
            writeTextFile(
                root.resolve(".github/workflows/unclosed-expr.yml"),
                """
                name: unclosed
                on: push
                jobs:
                  build:
                    runs-on: ubuntu-latest
                    steps:
                      - run: echo "${'$'}{{ github.ref_name"
                """.trimIndent() + "\n",
            )
        val exprError =
            assertFailsWith<GradleException> {
                runCheckTask(root = root, pathEnv = binDir.absolutePath, workflowFiles = listOf(unclosedExpr))
            }
        assertTrue(exprError.message.orEmpty().contains("unclosed '\${{' expression"))

        val splitBraceExpr =
            writeTextFile(
                root.resolve(".github/workflows/split-brace.yml"),
                """
                name: split
                on: push
                concurrency:
                  group: ${'$'}{{ github.workflow }-${'$'}{{ github.run_id }}
                  cancel-in-progress: false
                jobs:
                  build:
                    runs-on: ubuntu-latest
                    steps:
                      - run: echo "hi"
                """.trimIndent() + "\n",
            )
        val splitError =
            assertFailsWith<GradleException> {
                runCheckTask(root = root, pathEnv = binDir.absolutePath, workflowFiles = listOf(splitBraceExpr))
            }
        assertTrue(splitError.message.orEmpty().contains(".github/workflows/split-brace.yml:4:"))

        val invalidTimeout =
            writeTextFile(
                root.resolve(".github/workflows/bad-timeout.yml"),
                """
                name: timeout
                on: push
                jobs:
                  build:
                    runs-on: ubuntu-latest
                    timeout-minutes: 0
                    steps:
                      - run: echo "hi"
                        timeout-minutes: "10m"
                """.trimIndent() + "\n",
            )
        val timeoutError =
            assertFailsWith<GradleException> {
                runCheckTask(root = root, pathEnv = binDir.absolutePath, workflowFiles = listOf(invalidTimeout))
            }
        assertTrue(timeoutError.message.orEmpty().contains("jobs.build.timeout-minutes"))
        assertTrue(timeoutError.message.orEmpty().contains("jobs.build.steps[0].timeout-minutes"))

        val invalidNeedsAndStep =
            writeTextFile(
                root.resolve(".github/workflows/bad-needs.yml"),
                """
                name: needs
                on:
                  push:
                    branches: [master]
                    branches-ignore: [dev]
                jobs:
                  a:
                    needs: b
                    runs-on: ubuntu-latest
                    steps:
                      - name: missing run and uses
                  b:
                    needs: [a, nonexistent]
                    runs-on: ubuntu-latest
                    steps:
                      - uses: actions/checkout@3d3c42e5aac5ba805825da76410c181273ba90b1
                        run: echo "both"
                """.trimIndent() + "\n",
            )
        val needsError =
            assertFailsWith<GradleException> {
                runCheckTask(root = root, pathEnv = binDir.absolutePath, workflowFiles = listOf(invalidNeedsAndStep))
            }
        val msg = needsError.message.orEmpty()
        assertTrue(msg.contains("cannot specify both 'branches' and 'branches-ignore'"))
        assertTrue(msg.contains("must define either 'uses' or 'run'"))
        assertTrue(msg.contains("cannot define both 'uses' and 'run'"))
        assertTrue(msg.contains("references unknown job 'nonexistent'"))
        assertTrue(msg.contains("circular 'needs' dependency"))
    }

    @Test
    fun `dependabot validator enforces version ecosystem directory and schedule interval`(
        @TempDir tempDir: Path,
    ) {
        val root = tempDir.toFile()
        val binDir = createIsolatedShellBinDir(root.resolve("bin"))

        val validDependabot =
            writeTextFile(
                root.resolve(".github/dependabot.yml"),
                """
                version: 2
                updates:
                  - package-ecosystem: "github-actions"
                    directory: "/"
                    schedule:
                      interval: "weekly"
                      day: "monday"
                      time: "09:00"
                    open-pull-requests-limit: 5
                """.trimIndent() + "\n",
            )
        runCheckTask(root = root, pathEnv = binDir.absolutePath, dependabotFiles = listOf(validDependabot))

        val invalidInterval =
            writeTextFile(
                root.resolve(".github/dependabot-bad-interval.yml"),
                """
                version: 2
                updates:
                  - package-ecosystem: "github-actions"
                    directory: "/"
                    schedule:
                      interval: "hourly"
                """.trimIndent() + "\n",
            )
        val intervalError =
            assertFailsWith<GradleException> {
                runCheckTask(root = root, pathEnv = binDir.absolutePath, dependabotFiles = listOf(invalidInterval))
            }
        assertTrue(intervalError.message.orEmpty().contains("updates[0].schedule.interval"))

        val invalidFields =
            writeTextFile(
                root.resolve(".github/dependabot-bad-fields.yml"),
                """
                version: "2"
                updates:
                  - package-ecosystem: "not-a-real-ecosystem"
                    directory: "relative/path"
                    schedule:
                      interval: "cron"
                """.trimIndent() + "\n",
            )
        val fieldsError =
            assertFailsWith<GradleException> {
                runCheckTask(root = root, pathEnv = binDir.absolutePath, dependabotFiles = listOf(invalidFields))
            }
        val msg = fieldsError.message.orEmpty()
        assertTrue(msg.contains("Dependabot 'version' must be integer 2"))
        assertTrue(msg.contains("updates[0].package-ecosystem"))
        assertTrue(msg.contains("updates[0].directory"))
        assertTrue(msg.contains("updates[0].schedule.cronjob"))
    }

    private fun runCheckTask(
        root: File,
        pathEnv: String,
        requireShellcheck: Boolean = false,
        bashScripts: List<File> = emptyList(),
        posixScripts: List<File> = emptyList(),
        workflowFiles: List<File> = emptyList(),
        dependabotFiles: List<File> = emptyList(),
        otherGithubYamlFiles: List<File> = emptyList(),
    ) {
        val project = ProjectBuilder.builder().withProjectDir(root).build()
        val report = root.resolve("build/reports/checkScriptsAndWorkflows.txt")
        val task =
            project.tasks
                .register("checkScriptsAndWorkflowsTest", CheckScriptsAndWorkflowsTask::class.java) {
                    rootDirectory.set(root)
                    environmentPath.set(pathEnv)
                    shellcheckIdentity.set(ScriptAndWorkflowValidators.resolveShellcheckIdentity(pathEnv))
                    this.requireShellcheck.set(requireShellcheck)
                    this.bashScripts.from(bashScripts)
                    this.posixScripts.from(posixScripts)
                    this.workflowFiles.from(workflowFiles)
                    this.dependabotFiles.from(dependabotFiles)
                    this.otherGithubYamlFiles.from(otherGithubYamlFiles)
                    reportFile.set(report)
                }.get()
        task.check()
    }

    companion object {
        internal fun createIsolatedShellBinDir(binDir: File): File {
            binDir.mkdirs()
            val systemPath = System.getenv("PATH")
            for (tool in listOf("bash", "sh")) {
                val target =
                    ScriptAndWorkflowValidators.findExecutableOnPath(tool, systemPath)
                        ?: error("Missing '$tool' on host PATH")
                val link = binDir.resolve(tool).toPath()
                Files.deleteIfExists(link)
                Files.createSymbolicLink(link, target.toPath())
            }
            return binDir
        }

        internal fun writeTextFile(
            file: File,
            content: String,
        ): File {
            file.parentFile?.mkdirs()
            file.writeText(content, Charsets.UTF_8)
            return file
        }

        internal fun writeExecutableScript(
            file: File,
            content: String,
        ): File {
            writeTextFile(file, content)
            val path = file.toPath()
            if (Files.getFileAttributeView(path, PosixFileAttributeView::class.java) != null) {
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwxr-xr-x"))
            } else {
                file.setExecutable(true, false)
            }
            return file
        }
    }
}
