plugins {
    `java-library`
    kotlin(Dependencies.KotlinPlugin.JVM_ID)
    id("signing")
    id(Dependencies.MavenPublishPlugin.ID)
}

dependencies {
    api(Dependencies.Coroutines.CORE)
    testImplementation(project(":kotlinx-cbor-dsl"))
}

// The comparison library is opt-in and never enters the published/runtime main classpath.
val benchmark = sourceSets.create("benchmark")
kotlin.target.compilations
    .getByName("benchmark")
    .associateWith(kotlin.target.compilations.getByName("main"))
configurations[benchmark.implementationConfigurationName].extendsFrom(configurations["implementation"])
configurations[benchmark.runtimeOnlyConfigurationName].extendsFrom(configurations["runtimeOnly"])
dependencies {
    add(benchmark.implementationConfigurationName, sourceSets["main"].output)
    providers.gradleProperty("cbortreeJar").orNull?.let {
        add(benchmark.implementationConfigurationName, rootProject.files(it))
    }
    add(benchmark.implementationConfigurationName, Dependencies.Benchmark.FASTUTIL)
    add(benchmark.implementationConfigurationName, Dependencies.Benchmark.JSON)
}

tasks.named("compileBenchmarkKotlin") {
    val cbortreeJar = providers.gradleProperty("cbortreeJar").orNull?.let(rootProject::file)
    doFirst {
        require(cbortreeJar != null && cbortreeJar.isFile) {
            "Benchmark requires -PcbortreeJar=/path/to/cbortree.jar (comparison-only dependency)"
        }
    }
}

val benchmarkArgs =
    providers
        .gradleProperty("benchmarkArgs")
        .getOrElse("")
        .split(' ')
        .filter(String::isNotBlank)
val benchmarkMode = benchmarkArgs.lastOrNull { it.startsWith("--mode=") }?.substringAfter('=')
val fetchBenchmarkFixture =
    tasks.register<Exec>("fetchBenchmarkFixture") {
        val downloadFixture =
            benchmarkMode in listOf("guild", "preprod", "mainnet") &&
                benchmarkArgs.none { it.startsWith("--file=") }
        workingDir = rootProject.projectDir
        onlyIf { downloadFixture }
        commandLine("bash", "scripts/fetch-fixtures.sh", benchmarkMode.orEmpty())
    }

tasks.register<JavaExec>("cborBenchmark") {
    group = "benchmark"
    description = "Compare CborChannel and an optional local cbortree jar on identical CBOR inputs"
    workingDir = rootProject.projectDir
    dependsOn(fetchBenchmarkFixture)
    classpath = benchmark.runtimeClasspath
    mainClass.set("technology.westberg.kotlinx.cbor.benchmark.CborBenchmarkKt")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(Versions.JAVA)) })
    jvmArgs("-Xms2g", "-Xmx2g")
    providers.gradleProperty("benchmarkJvmArgs").orNull?.let { jvmArgs(it.split(' ').filter(String::isNotBlank)) }
    args(benchmarkArgs)
}

tasks.test {
    useJUnitPlatform()
}

mavenPublishing {
    coordinates("technology.westberg", "kotlinx-cbor", version.toString())
    pom {
        name.set("KotlinX Cbor")
        description.set("Kotlin Cbor implementation")
    }
}
