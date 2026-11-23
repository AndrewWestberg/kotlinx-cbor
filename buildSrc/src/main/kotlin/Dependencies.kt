object Dependencies {
    object VersionsPlugin {
        const val ID = "com.github.ben-manes.versions"
    }

    object KtlintPlugin {
        const val ID = "org.jlleitschuh.gradle.ktlint"
    }

    object MavenRepoAuthPlugin {
        const val ID = "org.hibernate.build.maven-repo-auth"
    }

    object KotlinPlugin {
        const val JVM_ID = "jvm"
    }

    object Coroutines {
        const val CORE = "org.jetbrains.kotlinx:kotlinx-coroutines-core:${Versions.COROUTINES}"
        const val JDK8 = "org.jetbrains.kotlinx:kotlinx-coroutines-jdk8:${Versions.COROUTINES}"
    }

    object Benchmark {
        const val FASTUTIL = "it.unimi.dsi:fastutil:${Versions.FASTUTIL}"
        const val JSON = "org.json:json:${Versions.JSON}"
    }
}
