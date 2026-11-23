pluginManagement {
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
rootProject.name = "kotlinx-cbor-root"
include(":kotlinx-cbor", ":kotlinx-cbor-cardano")
