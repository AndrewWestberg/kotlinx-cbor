import com.github.benmanes.gradle.versions.updates.DependencyUpdatesTask

buildscript {
    repositories {
        mavenCentral()
        maven {
            name = "jitpack.io"
            url = uri("https://jitpack.io")
        }
    }
}

plugins {
    `java-library`
    id(Dependencies.VersionsPlugin.ID) version Dependencies.VersionsPlugin.VERSION
    id(Dependencies.KtlintPlugin.ID) version Dependencies.KtlintPlugin.VERSION
    kotlin(Dependencies.KotlinPlugin.JVM_ID) version Dependencies.KotlinPlugin.VERSION
}

group = "kotlinx.cbor"
version = "0.1.0-SNAPSHOT"

ktlint {
    version.set(Dependencies.KtLint.VERSION)
}

repositories {
    mavenCentral()
    maven {
        name = "jitpack.io"
        url = uri("https://jitpack.io")
    }
}

dependencies {
    implementation(Dependencies.Coroutines.CORE)
    implementation(Dependencies.Coroutines.JDK8)
    implementation(Dependencies.KotlinX.Io.CORE)
    testImplementation("org.jetbrains.kotlin:kotlin-test")
}

tasks.withType<DependencyUpdatesTask> {
    // Example 1: reject all non stable versions
    rejectVersionIf {
        isNonStable(candidate.version)
    }

    // Example 2: disallow release candidates as upgradable versions from stable versions
    rejectVersionIf {
        isNonStable(candidate.version) && !isNonStable(currentVersion)
    }

    // Example 3: using the full syntax
    resolutionStrategy {
        componentSelection {
            all {
                if (isNonStable(candidate.version) && !isNonStable(currentVersion)) {
                    reject("Release candidate")
                }
            }
        }
    }
}

fun isNonStable(version: String): Boolean {
    val stableKeyword = listOf("RELEASE", "FINAL", "GA").any { version.uppercase().contains(it) }
    val regex = "^[0-9,.v-]+(-r)?$".toRegex()
    val isStable = stableKeyword || regex.matches(version)
    return isStable.not()
}

tasks.test {
    useJUnitPlatform()
}
kotlin {
    jvmToolchain(21)
}
