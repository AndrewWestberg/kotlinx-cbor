import com.github.benmanes.gradle.versions.updates.DependencyUpdatesTask
import org.hibernate.build.publish.auth.maven.MavenRepoAuthPlugin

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

    id("maven-publish")
    id("signing")
    id("org.hibernate.build.maven-repo-auth") version Dependencies.MavenRepoAuthPlugin.VERSION apply false
}

if (!project.hasProperty("isGithubActions")) {
    // only use this plugin if we're running locally, not on github.
    apply<MavenRepoAuthPlugin>()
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

    testImplementation(TestDependencies.Kotlintest.CORE)
    testImplementation(TestDependencies.Junit.PARAMS)
    testImplementation(TestDependencies.Kotest.JUNIT5)
    testImplementation(TestDependencies.Kotest.PROPERTY)
    testImplementation(TestDependencies.Google.TRUTH)
}

// The comparison library is opt-in and never enters the published/runtime main classpath.
val benchmark by sourceSets.creating
configurations[benchmark.implementationConfigurationName].extendsFrom(configurations["implementation"])
configurations[benchmark.runtimeOnlyConfigurationName].extendsFrom(configurations["runtimeOnly"])
dependencies {
    add(benchmark.implementationConfigurationName, sourceSets["main"].output)
    providers.gradleProperty("cbortreeJar").orNull?.let {
        add(benchmark.implementationConfigurationName, files(it))
        add(benchmark.implementationConfigurationName, "it.unimi.dsi:fastutil:8.5.19")
        add(benchmark.implementationConfigurationName, "org.json:json:20260814")
    }
}

tasks.named("compileBenchmarkKotlin") {
    doFirst {
        val jar = providers.gradleProperty("cbortreeJar").orNull
        require(jar != null && file(jar).isFile) {
            "Benchmark requires -PcbortreeJar=/path/to/cbortree.jar (comparison-only dependency)"
        }
    }
}

tasks.register<JavaExec>("cborBenchmark") {
    group = "benchmark"
    description = "Compare CborChannel and an optional local cbortree jar on identical CBOR inputs"
    classpath = benchmark.runtimeClasspath
    mainClass.set("kotlinx.cbor.benchmark.CborBenchmarkKt")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
    jvmArgs("-Xms2g", "-Xmx2g")
    providers.gradleProperty("benchmarkJvmArgs").orNull?.let { jvmArgs(it.split(' ').filter(String::isNotBlank)) }
    providers.gradleProperty("benchmarkArgs").orNull?.let { args(it.split(' ').filter(String::isNotBlank)) }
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

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile> {
    kotlinOptions {
        freeCompilerArgs =
            listOf(
                "-Xjsr305=strict",
                "-opt-in=kotlin.RequiresOptIn",
                "-opt-in=kotlin.ExperimentalStdlibApi",
            )
        jvmTarget = "21"
    }
}

tasks.test {
    useJUnitPlatform()
}

tasks.withType<Test> {
    maxHeapSize = "8g"
}

kotlin {
    jvmToolchain(21)
}

tasks {

    val sourcesJar by registering(Jar::class) {
        archiveClassifier.set("sources")
        dependsOn("classes")
        from(sourceSets["main"].allSource)
    }

    val javadocJar by registering(Jar::class) {
        archiveClassifier.set("javadoc")
        dependsOn("javadoc")
        from("${layout.buildDirectory}/javadoc")
    }

    artifacts {
        archives(javadocJar)
        archives(sourcesJar)
    }

    assemble {
        dependsOn("sourcesJar", "javadocJar")
    }
}

publishing {
    repositories {
        maven {
            name = "ossrh"
            val releasesRepoUrl = "https://s01.oss.sonatype.org/service/local/staging/deploy/maven2/"
            val snapshotsRepoUrl = "https://s01.oss.sonatype.org/content/repositories/snapshots/"
            if (project.hasProperty("release")) {
                setUrl(releasesRepoUrl)
            } else {
                setUrl(snapshotsRepoUrl)
            }
        }
    }
    publications {
        create<MavenPublication>("mavenKotlin") {
            from(components["kotlin"])
            artifact(tasks["sourcesJar"])
            artifact(tasks["javadocJar"])

            pom {
                groupId = "kotlinx.cbor"
                artifactId = "kotlinx-cbor"

                name.set("KotlinX Cbor")
                description.set("Kotlin Cbor implementation")
                url.set("https://github.com/AndrewWestberg/kotlinx-cbor")
                licenses {
                    license {
                        name.set("Apache 2.0")
                        url.set("https://github.com/AndrewWestberg/kotlinx-cbor/blob/master/LICENSE")
                    }
                }
                developers {
                    developer {
                        id.set("AndrewWestberg")
                        name.set("Andrew Westberg")
                        email.set("andrewwestberg@gmail.com")
                    }
                }
                scm {
                    connection.set("scm:git:git://github.com/AndrewWestberg/kotlinx-cbor.git")
                    developerConnection.set("scm:git:ssh://github.com/AndrewWestberg/kotlinx-cbor.git")
                    url.set("https://github.com/AndrewWestberg/kotlinx-cbor")
                }
            }
        }
    }
}

signing {
    useGpgCmd()
    sign(publishing.publications["mavenKotlin"])
}
