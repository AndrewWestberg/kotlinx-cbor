import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import org.jlleitschuh.gradle.ktlint.tasks.BaseKtLintCheckTask
import org.jlleitschuh.gradle.ktlint.tasks.GenerateReportsTask
import org.jlleitschuh.gradle.ktlint.tasks.KtLintCheckTask

plugins {
    `kotlin-dsl`
    id("org.jlleitschuh.gradle.ktlint")
}

val buildSrcProjectDir =
    layout.projectDirectory.asFile.absoluteFile
        .normalize()
val repoRootDir = buildSrcProjectDir.parentFile.absoluteFile.normalize()
val ktlintStagedDirProvider = providers.gradleProperty("ktlintStagedDir")
val ktlintStagedTargetsFileProvider = providers.gradleProperty("ktlintStagedTargetsFile")
val stagedRootDir =
    ktlintStagedDirProvider
        .orNull
        ?.trim()
        ?.takeIf(String::isNotEmpty)
        ?.let { rawPath ->
            val candidate = File(rawPath)
            val baseFile = if (candidate.isAbsolute) candidate else repoRootDir.resolve(rawPath)
            val resolved = baseFile.absoluteFile.normalize()
            require(resolved.isDirectory) {
                "Missing ktlintStagedDir directory: ${resolved.absolutePath}"
            }
            resolved
        }
val stagedTargets: Set<String>? =
    ktlintStagedTargetsFileProvider
        .orNull
        ?.trim()
        ?.takeIf(String::isNotEmpty)
        ?.let { rawPath ->
            val candidate = File(rawPath)
            val baseFile = if (candidate.isAbsolute) candidate else repoRootDir.resolve(rawPath)
            val resolved = baseFile.absoluteFile.normalize()
            require(resolved.isFile) {
                "Missing ktlintStagedTargetsFile: ${resolved.absolutePath}"
            }
            providers
                .fileContents(layout.file(providers.provider { resolved }))
                .asBytes
                .get()
                .toString(Charsets.UTF_8)
                .split('\u0000')
                .map { it.replace('\\', '/').removePrefix("./").trimStart('/') }
                .filter(String::isNotEmpty)
                .toHashSet()
        }

ktlint {
    version.set(
        providers
            .fileContents(layout.projectDirectory.file("src/main/kotlin/Versions.kt"))
            .asText
            .map { versionsSource ->
                Regex("""const val KTLINT\s*=\s*"([^"]+)"""")
                    .find(versionsSource)
                    ?.groupValues
                    ?.get(1)
                    ?: error("Missing KTLINT in buildSrc/src/main/kotlin/Versions.kt")
            },
    )
}

tasks.named("addKtlintCheckGitPreCommitHook") {
    enabled = false
}

tasks.withType<BaseKtLintCheckTask>().configureEach {
    val internalKtlintGitFilter = providers.gradleProperty("internalKtlintGitFilter")
    val stagedDirProp = providers.gradleProperty("ktlintStagedDir")
    val stagedTargetsProp = providers.gradleProperty("ktlintStagedTargetsFile")
    val stagedDir = stagedRootDir
    val isFilteredKtlintRun =
        internalKtlintGitFilter.isPresent ||
            stagedDirProp.isPresent ||
            stagedTargetsProp.isPresent
    inputs.property("internalKtlintGitFilter", internalKtlintGitFilter).optional(true)
    inputs.property("ktlintStagedDir", stagedDirProp).optional(true)
    inputs.property("ktlintStagedTargetsFile", stagedTargetsProp).optional(true)
    if (stagedDir != null) {
        inputs.files(
            fileTree(stagedDir) {
                include(".editorconfig", "**/.editorconfig")
            },
        )
    }
    outputs.upToDateWhen { !isFilteredKtlintRun }
    if (isFilteredKtlintRun) {
        doFirst {
            outputs.files.files
                .filter { it.name.endsWith("_errors.bin") }
                .forEach(File::delete)
        }
    }
}

if (stagedRootDir != null) {
    val currentBuildSrcDir = buildSrcProjectDir
    val stagedBuildSrcDir = stagedRootDir.resolve("buildSrc")
    tasks.named<KtLintCheckTask>("runKtlintCheckOverKotlinScripts") {
        setSource(
            fileTree(stagedBuildSrcDir) {
                include("*.kts")
            },
        )
    }
    kotlin {
        sourceSets.all {
            val kotlinSourceSet = this
            val checkTaskName = "runKtlintCheckOver${kotlinSourceSet.name.replaceFirstChar(Char::uppercaseChar)}SourceSet"
            tasks.named<KtLintCheckTask>(checkTaskName) {
                val rebasedDirs =
                    kotlinSourceSet.kotlin.srcDirs.map { srcDir ->
                        val normalizedSrcDir = srcDir.absoluteFile.normalize()
                        val rel = normalizedSrcDir.relativeToOrNull(currentBuildSrcDir)?.invariantSeparatorsPath
                        if (rel != null) stagedBuildSrcDir.resolve(rel) else normalizedSrcDir
                    }
                setSource(rebasedDirs)
            }
        }
    }
}

tasks.withType<KtLintCheckTask>().configureEach {
    val targetSet = stagedTargets
    val stagedDir = stagedRootDir
    val rootDirFile = repoRootDir
    if (targetSet != null) {
        val matchRoot = stagedDir ?: rootDirFile
        val targetPaths = targetSet
        setIncludes(mutableListOf())
        include { element ->
            if (element.isDirectory) {
                true
            } else {
                val relPath =
                    element.file.absoluteFile
                        .normalize()
                        .relativeToOrNull(matchRoot)
                        ?.invariantSeparatorsPath
                relPath != null &&
                    (relPath.endsWith(".kt") || relPath.endsWith(".kts")) &&
                    relPath in targetPaths
            }
        }
    }
    onlyIf { task -> !(task as BaseKtLintCheckTask).source.isEmpty }
}

tasks.withType<GenerateReportsTask>().configureEach {
    val sourceSetReportTaskPattern = Regex("^ktlint(.+SourceSet)(Check|Format)$")
    val lintTaskName =
        when (name) {
            "ktlintKotlinScriptCheck" -> {
                "runKtlintCheckOverKotlinScripts"
            }

            "ktlintKotlinScriptFormat" -> {
                "runKtlintFormatOverKotlinScripts"
            }

            else -> {
                sourceSetReportTaskPattern.matchEntire(name)?.let { match ->
                    val (sourceSetTarget, lintType) = match.destructured
                    "runKtlint${lintType}Over$sourceSetTarget"
                }
            }
        }
    if (lintTaskName != null) {
        val lintSource = files(tasks.named<BaseKtLintCheckTask>(lintTaskName).map { it.source })
        onlyIf { !lintSource.isEmpty }
    }
}

tasks.withType<KotlinCompile>().configureEach {
    compilerOptions {
        allWarningsAsErrors.set(true)
    }
}
