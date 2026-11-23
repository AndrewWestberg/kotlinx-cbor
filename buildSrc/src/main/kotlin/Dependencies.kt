object Dependencies {
    object VersionsPlugin {
        const val ID = "io.github.ben-manes.versions"
    }

    object KtlintPlugin {
        const val ID = "org.jlleitschuh.gradle.ktlint"
    }

    object Signing {
        const val PGP = "org.bouncycastle:bcpg-jdk18on:${Versions.BOUNCY_CASTLE}"
        const val PKIX = "org.bouncycastle:bcpkix-jdk18on:${Versions.BOUNCY_CASTLE}"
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
