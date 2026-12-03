pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
    // Settings plugins resolve before Gradle builds buildSrc.
    val foojay =
        java.util.Properties().apply {
            settingsDir.resolve("buildSrc/foojay.properties").inputStream().use(::load)
        }
    plugins {
        id(foojay.getProperty("id")) version foojay.getProperty("version")
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention")
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
    }
}

rootProject.name = "kotlinx-cbor-root"
include(
    ":kotlinx-cbor",
    ":kotlinx-cbor-dsl",
    ":kotlinx-cbor-cardano",
    ":kotlinx-cbor-cardano-dsl",
)
