import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import org.jlleitschuh.gradle.ktlint.tasks.BaseKtLintCheckTask
import org.jlleitschuh.gradle.ktlint.tasks.GenerateReportsTask

plugins {
    `kotlin-dsl`
    id("org.jlleitschuh.gradle.ktlint")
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

tasks.withType<BaseKtLintCheckTask>().configureEach {
    val internalKtlintGitFilter = providers.gradleProperty("internalKtlintGitFilter")
    inputs.property("internalKtlintGitFilter", internalKtlintGitFilter).optional(true)
    outputs.upToDateWhen { !internalKtlintGitFilter.isPresent }
    doFirst {
        if (internalKtlintGitFilter.isPresent) {
            outputs.files.files
                .filter { it.name.endsWith("_errors.bin") }
                .forEach(File::delete)
        }
    }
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
