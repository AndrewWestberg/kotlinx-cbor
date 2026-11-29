import org.gradle.api.provider.Provider
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.api.tasks.testing.logging.TestLogEvent
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import org.jlleitschuh.gradle.ktlint.tasks.BaseKtLintCheckTask
import org.jlleitschuh.gradle.ktlint.tasks.GenerateReportsTask
import org.jlleitschuh.gradle.ktlint.tasks.KtLintCheckTask
import java.time.Duration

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
val stagedTargetsFile: File? =
    ktlintStagedTargetsFileProvider
        .orNull
        ?.trim()
        ?.takeIf(String::isNotEmpty)
        ?.let { rawPath ->
            val candidate = File(rawPath)
            val baseFile = if (candidate.isAbsolute) candidate else repoRootDir.resolve(rawPath)
            baseFile.absoluteFile.normalize()
        }

val versionsSource =
    providers
        .fileContents(layout.projectDirectory.file("src/main/kotlin/Versions.kt"))
        .asText

fun versionFromSource(
    sourceProvider: Provider<String>,
    constantName: String,
): Provider<String> =
    sourceProvider.map { source ->
        Regex("""const val ${Regex.escape(constantName)}\s*=\s*"([^"]+)"""")
            .find(source)
            ?.groupValues
            ?.get(1)
            ?: error("Missing $constantName in buildSrc/src/main/kotlin/Versions.kt")
    }

val junitVersion = versionFromSource(versionsSource, "JUNIT")
val kotestVersion = versionFromSource(versionsSource, "KOTEST")
val truthVersion = versionFromSource(versionsSource, "TRUTH")

ktlint {
    version.set(versionFromSource(versionsSource, "KTLINT"))
}

dependencies {
    testImplementation(kotlin("test"))
    testImplementation(junitVersion.map { "org.junit.jupiter:junit-jupiter:$it" })
    testImplementation(kotestVersion.map { "io.kotest:kotest-runner-junit5:$it" })
    testImplementation(kotestVersion.map { "io.kotest:kotest-property:$it" })
    testImplementation(truthVersion.map { "com.google.truth:truth:$it" })
    testRuntimeOnly(junitVersion.map { "org.junit.platform:junit-platform-launcher:$it" })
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
    val targetsFile = stagedTargetsFile
    val stagedDir = stagedRootDir
    val rootDirFile = repoRootDir
    if (targetsFile != null) {
        val matchRoot = stagedDir ?: rootDirFile
        val stagedTargetsPath = targetsFile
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
                if (relPath == null || (!relPath.endsWith(".kt") && !relPath.endsWith(".kts"))) {
                    false
                } else {
                    require(stagedTargetsPath.isFile) {
                        "Missing ktlintStagedTargetsFile: ${stagedTargetsPath.absolutePath}"
                    }
                    val targetPaths =
                        stagedTargetsPath
                            .readBytes()
                            .toString(Charsets.UTF_8)
                            .split('\u0000')
                            .map { it.replace('\\', '/').removePrefix("./").trimStart('/') }
                            .filter(String::isNotEmpty)
                            .toHashSet()
                    "*" in targetPaths || relPath in targetPaths
                }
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

tasks.validatePlugins {
    enableStricterValidation.set(true)
    failOnWarning.set(true)
}

val testTimeoutMinutes = providers.gradleProperty("testTimeoutMinutes").map(String::toLong)
val junitDefaultTimeout = providers.systemProperty("junit.jupiter.execution.timeout.default")
val junitLifecycleTimeout = providers.systemProperty("junit.jupiter.execution.timeout.lifecycle.method.default")
val junitTimeoutMode = providers.systemProperty("junit.jupiter.execution.timeout.mode")
val kotestTimeoutMillis = providers.systemProperty("kotest.framework.timeout")

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    maxHeapSize = "2g"
    timeout.set(testTimeoutMinutes.map(Duration::ofMinutes).orElse(Duration.ofMinutes(15)))
    systemProperty("junit.platform.discovery.issue.severity.critical", "WARNING")
    systemProperty("junit.jupiter.execution.timeout.default", junitDefaultTimeout.getOrElse("1m"))
    systemProperty("junit.jupiter.execution.timeout.lifecycle.method.default", junitLifecycleTimeout.getOrElse("1m"))
    junitTimeoutMode.orNull?.let { mode ->
        systemProperty("junit.jupiter.execution.timeout.mode", mode)
    }
    systemProperty("kotest.framework.timeout", kotestTimeoutMillis.getOrElse("60000"))
    testLogging {
        events(TestLogEvent.FAILED)
        exceptionFormat = TestExceptionFormat.FULL
        showExceptions = true
        showCauses = true
        showStackTraces = true
    }
}

tasks.withType<KotlinCompile>().configureEach {
    compilerOptions {
        allWarningsAsErrors.set(true)
    }
}
