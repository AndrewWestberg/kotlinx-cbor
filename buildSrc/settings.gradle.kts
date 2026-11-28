pluginManagement {
    val versionsSource =
        providers
            .fileContents(layout.rootDirectory.file("src/main/kotlin/Versions.kt"))
            .asText
            .get()
    val ktlintPluginVersion =
        Regex("""const val KTLINT_PLUGIN\s*=\s*"([^"]+)"""")
            .find(versionsSource)
            ?.groupValues
            ?.get(1)
            ?: error("Missing KTLINT_PLUGIN in buildSrc/src/main/kotlin/Versions.kt")

    repositories {
        gradlePluginPortal()
        mavenCentral()
    }

    plugins {
        id("org.jlleitschuh.gradle.ktlint") version ktlintPluginVersion
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
    }
}

rootProject.name = "buildSrc"
