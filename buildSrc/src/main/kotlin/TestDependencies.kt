object TestDependencies {
    object Kotest {
        const val VERSION = "5.8.1"

        const val PROPERTY = "io.kotest:kotest-property:$VERSION"
        const val JUNIT5 = "io.kotest:kotest-runner-junit5:$VERSION"
    }

    object Kotlintest {
        const val VERSION = "1.9.23"

        const val CORE = "org.jetbrains.kotlin:kotlin-test:$VERSION"
    }

    object Junit {
        const val VERSION = "5.10.2"

        const val PARAMS = "org.junit.jupiter:junit-jupiter-params:$VERSION"
    }

    object Google {
        const val VERSION = "1.1.3"

        const val TRUTH = "com.google.truth:truth:$VERSION"
    }
}
