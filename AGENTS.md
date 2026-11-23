# AGENTS.md

## Environment & Build Flags

- **JDK**: Java 21 is required (`kotlin { jvmToolchain(Versions.JAVA) }`, matching `.github/workflows/test.yml` and `.github/workflows/ktlint.yml`).
- **`-PisGithubActions`**: Passing `-PisGithubActions` matches the flag used in GitHub Actions workflows and skips auto-installing `.git/hooks/pre-commit` during `compileKotlin`, `check`, and IDE sync in `build.gradle.kts` (historically it also skipped `MavenRepoAuthPlugin` when local `~/.m2/settings.xml` publishing credentials were absent).

## Git Pre-Commit Hook Setup

Local Gradle builds (`compileKotlin`, `check`, and IDE sync via `prepareKotlinBuildScriptModel`) automatically install `.git/hooks/pre-commit` when `.git` is present and `-PisGithubActions` is not passed.

On a fresh clone **before** running the first local build, install the `ktlintCheck` Git pre-commit hook explicitly so commits cannot bypass formatting checks:

```bash
./gradlew addKtlintCheckGitPreCommitHook -PisGithubActions
```

> Note: `.idea/ktlint-plugin.xml` configures the IntelliJ KtLint plugin in `DISTRACT_FREE` mode, so always rely on the pre-commit hook and the Gradle ktlint commands below before committing.

## Linting & Formatting

Formatting rules for `*.kt` and `*.kts` files are configured in `.editorconfig` and enforced by `org.jlleitschuh.gradle.ktlint` (`Versions.KTLINT` in `buildSrc/src/main/kotlin/Versions.kt`). `ktlintCheck` and `ktlintFormat` cover `main`, `test`, `benchmark`, root Gradle `.kts` scripts (`build.gradle.kts`, `settings.gradle.kts`), and `buildSrc` (`*.kt` and `*.kts` via `kotlinScriptAdditionalPaths`).

- **Check formatting locally**:
  ```bash
  ./gradlew ktlintCheck
  ```
- **Check formatting in CI / without pre-commit hook side effects** (matches `.github/workflows/ktlint.yml`):
  ```bash
  ./gradlew ktlintCheck -PisGithubActions
  ```
- **Auto-format Kotlin sources, `buildSrc`, and Gradle `.kts` scripts**:
  ```bash
  ./gradlew ktlintFormat
  ```

## Testing

- **Run unit and property tests** (matches `.github/workflows/test.yml` on pull requests):
  ```bash
  ./gradlew test -PisGithubActions
  ```
