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

    object DokkaPlugin {
        const val ID = "org.jetbrains.dokka"
        const val JAVADOC_ID = "org.jetbrains.dokka-javadoc"
    }

    object MavenPublishPlugin {
        const val ID = "com.vanniktech.maven.publish"
    }

    object Coroutines {
        const val CORE = "org.jetbrains.kotlinx:kotlinx-coroutines-core:${Versions.COROUTINES}"
    }

    object Benchmark {
        const val FASTUTIL = "it.unimi.dsi:fastutil:${Versions.FASTUTIL}"
        const val JSON = "org.json:json:${Versions.JSON}"
    }
}
